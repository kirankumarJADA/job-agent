package com.personal.jobagent.automation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.documents.DocumentFactValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A worker that throws after the {@code PRE_SUBMIT_ATTEMPTING} fence (a click or navigation timeout, the
 * confirmation page tearing down the DOM probe, the identity check after an off-origin redirect, a SUBMITTED report
 * the backend could not record) reports FAILED or BLOCKED_ANTI_BOT through worker.js's generic error handler. The
 * click may already have reached the employer, so the attempt must end in {@code RECONCILIATION_REQUIRED}: never
 * FAILED (re-preparable, shown as "no evidence of submission"), never re-queued, never retried by reconcile, and
 * never shown as submitted. Same end state as a worker that died after the fence (stale-lease quarantine).
 */
@SpringBootTest(properties = {
        "spring.flyway.placeholders.remove_seed_dev_account=false",
        "app.discovery.scheduler-enabled=false",
        "app.rate-limit.enabled=false",
        "app.worker-event-token=" + PostFenceWorkerFailureReconciliationIT.WORKER_TOKEN,
        "app.secrets.encryption-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "app.sandbox.allow-local-test-hosts=true",
        "app.automation.universal-enabled=true"
})
@AutoConfigureMockMvc
@Testcontainers
class PostFenceWorkerFailureReconciliationIT {

    static final String WORKER_TOKEN = "post-fence-failure-worker-token";
    private static final UUID SOURCE_ID = UUID.fromString("00000000-0000-7000-8000-00000000f7a4");

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private AutomationPlanRepository planRepository;

    private record SeededPlan(UUID applicationId, UUID planId, String expectedSubmitStep, String targetUrl,
                              MockHttpSession session) {}

    @BeforeEach
    void ensureSource() {
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy)
                values (?, 'GREENHOUSE', 'post-fence-board', 'Post Fence Board', '{}', 'DISCOVERY_ONLY')
                on conflict do nothing
                """, SOURCE_ID);
    }

    @ParameterizedTest
    @CsvSource({
            "UNIVERSAL, FAILED",
            "UNIVERSAL, BLOCKED_ANTI_BOT",
            "GREENHOUSE, FAILED",
            "ASHBY, FAILED",
            "WORKDAY, FAILED"
    })
    void aWorkerErrorReportedAfterThePreSubmitFenceEndsInReconciliationAndIsNeverRetried(String adapter, String outcome)
            throws Exception {
        SeededPlan s = seedApprovedRunningSubmitPass(adapter);

        // The worker crosses the fence (and then clicks submit).
        mvc.perform(post("/api/v1/automation/plans/{id}/steps", s.planId())
                        .header("Authorization", "Bearer " + WORKER_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "index", 99, "stepId", "pre-submit-attempting", "status", "RUNNING",
                                "result", Map.of("phase", "PRE_SUBMIT_ATTEMPTING", "atsPlatform", adapter,
                                        "stepType", s.expectedSubmitStep(), "currentUrl", s.targetUrl())))))
                .andExpect(status().isNoContent());

        // Something throws after the click; worker.js's generic catch reports it exactly like this.
        String error = "locator.click: Timeout 30000ms exceeded.";
        MvcResult completed = mvc.perform(post("/api/v1/automation/plans/{id}/complete", s.planId())
                        .header("Authorization", "Bearer " + WORKER_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "outcome", outcome, "detail", error,
                                "result", List.of(Map.of("type", "PLAN_ERROR", "outcome", outcome,
                                        "message", error, "deadLetter", false))))))
                .andReturn();
        assertThat(completed.getResponse().getStatus()).as("complete body=%s", completed.getResponse().getContentAsString())
                .isEqualTo(422);

        assertThat(planStatus(s.planId())).isEqualTo("RECONCILIATION_REQUIRED");
        assertThat(submitApproved(s.planId())).isFalse();
        Map<?, ?> entry = json.readValue(jdbc.queryForObject(
                "select result->0 from automation_plans where id = ?", String.class, s.planId()), Map.class);
        assertThat(entry.get("type")).isEqualTo("SUBMISSION_RECONCILIATION");
        assertThat(entry.get("reportedOutcome")).isEqualTo(outcome);
        assertThat(jdbc.queryForObject("""
                select count(*) from audit_logs where entity_id = ? and action = 'AUTOMATION_PLAN_RECONCILIATION_REQUIRED'
                """, Integer.class, s.planId())).isEqualTo(1);

        // Nothing can put this attempt back in the queue: no re-prepare requeue, no retry from reconcile.
        assertThat(planRepository.requeueFailedPlan(s.planId())).isFalse();
        mvc.perform(post("/api/v1/automation/plans/{id}/reconcile", s.planId())
                        .with(csrf()).session(s.session())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"post-fence worker failure\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RECONCILIATION_EVIDENCE_INSUFFICIENT"));
        assertThat(planStatus(s.planId())).isEqualTo("RECONCILIATION_REQUIRED");
        assertThat(jdbc.queryForObject("select count(*) from automation_plans where application_id = ?",
                Integer.class, s.applicationId())).isEqualTo(1);

        // Never shown as submitted, and never as "nothing was sent".
        assertThat(applicationStatus(s.applicationId())).isNotEqualTo("APPLICATION_SUBMITTED");
        assertThat(jdbc.queryForObject("select count(*) from submission_evidence where application_id = ?",
                Integer.class, s.applicationId())).isZero();
        mvc.perform(get("/api/v1/applications/{id}/receipt", s.applicationId()).session(s.session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.submitted").value(false))
                .andExpect(jsonPath("$.reconciliation.required").value(true))
                .andExpect(jsonPath("$.failure.failed").value(false));
        mvc.perform(get("/api/v1/applications/{id}/track", s.applicationId()).session(s.session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attention[*].code").value(hasItem("RECONCILIATION_REQUIRED")))
                .andExpect(jsonPath("$.submission.label").value("Submission unconfirmed"))
                .andExpect(jsonPath("$.status").value(not("APPLIED")));
    }

    private SeededPlan seedApprovedRunningSubmitPass(String adapter) throws Exception {
        String tag = adapter.toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 8);
        String email = "post-fence-" + tag + "@example.test";
        UUID userId = UUID.randomUUID();
        UUID profileId = UUID.randomUUID();
        jdbc.update("insert into users (id, email, password_hash, display_name, auth_provider) values (?, ?, ?, ?, 'LOCAL')",
                userId, email, passwordEncoder.encode("PasswordA1!"), "Post Fence " + tag);
        jdbc.update("""
                insert into profiles (id, user_id, headline, work_eligibility)
                values (?, ?, 'Platform Engineer', '{"visaStatus":"SETTLED_OR_CITIZEN","rightToWork":true}'::jsonb)
                """, profileId, userId);
        jdbc.update("""
                insert into preference_sets (
                    id, profile_id, titles, keywords_include, keywords_exclude, required_skills,
                    locations_allowed, remote_types, employment_types, experience_levels,
                    salary_min_gbp, sponsorship_policy, application_mode, scoring_weights, is_active
                ) values (
                    ?, ?, array['Platform Engineer','Software Engineer']::text[], array[]::text[], array[]::text[],
                    array['Java']::text[], array['London','UK']::text[], array['REMOTE','HYBRID']::text[],
                    array['FULL_TIME']::text[], array[]::text[],
                    60000, 'SHOW_ALL', 'ASSISTED', '{}'::jsonb, true
                )
                """, UUID.randomUUID(), profileId);

        String targetUrl = switch (adapter) {
            case "GREENHOUSE" -> "https://boards.greenhouse.io/acme/jobs/" + tag;
            case "ASHBY" -> "https://jobs.ashbyhq.com/ramp/" + tag + "/application";
            case "WORKDAY" -> "https://acme.wd5.myworkdayjobs.com/en-US/Ext/job/" + tag + "/apply";
            default -> "https://careers.acme-" + tag + ".example.com/jobs/" + tag;
        };
        String expectedSubmitStep = switch (adapter) {
            case "GREENHOUSE" -> "REAL_SUBMIT_CLICK";
            case "ASHBY" -> "ASHBY_SUBMIT_CLICK";
            case "WORKDAY" -> "WORKDAY_SUBMIT_CLICK";
            default -> "UNIVERSAL_SUBMIT_CLICK";
        };

        UUID jobId = UUID.randomUUID();
        jdbc.update("""
                insert into jobs (id, source_id, external_id, dedup_key, company_name_raw, title,
                                  location_raw, description_text, skills_extracted, salary_max, status,
                                  content_hash, application_url)
                values (?, ?, ?, ?, 'Post Fence Corp', 'Platform Engineer', 'London',
                        'Build Java services.', '{Java}'::text[], 100000, 'SCORED', ?, ?)
                """, jobId, SOURCE_ID, tag, "dedup-" + tag, "hash-" + tag, targetUrl);
        UUID applicationId = UUID.randomUUID();
        jdbc.update("""
                insert into applications (id, job_id, profile_id, mode, identity_key, status)
                values (?, ?, ?, 'ASSISTED', ?, 'READY_TO_APPLY')
                """, applicationId, jobId, profileId, "identity-" + applicationId);

        byte[] pdf = ("post-fence-cv-" + applicationId).getBytes(StandardCharsets.UTF_8);
        String pdfSha = sha256Hex(pdf);
        UUID fileId = UUID.randomUUID();
        UUID cvVersionId = UUID.randomUUID();
        jdbc.update("insert into files(id, object_key, sha256, content_type, byte_size, purpose, content) values(?,?,?,?,?,?,?)",
                fileId, "cv/" + cvVersionId + ".pdf", pdfSha, "application/pdf", (long) pdf.length, "TAILORED_CV", pdf);
        jdbc.update("""
                insert into cv_versions (id, job_id, application_id, profile_id, kind, title, body_markdown,
                                         claims_validation, approved, profile_revision, profile_snapshot_hash,
                                         content_sha256, immutable, pdf_file_id, created_at)
                values (?, ?, ?, ?, 'TAILORED', 'Tailored CV', 'CV text', '{}', false, 1, 'snap', ?, true, ?, now())
                """, cvVersionId, jobId, applicationId, profileId, pdfSha, fileId);
        jdbc.update("update applications set cv_version_id = ? where id = ?", cvVersionId, applicationId);
        jdbc.update("""
                insert into resume_ats_analyses (id, profile_id, job_id, application_id, input_hash, role, domain,
                    required_skills, preferred_skills, normalized_skills, verified_evidence, gaps, ats_report,
                    cv_version_id, profile_revision, profile_snapshot_hash)
                values (?, ?, ?, ?, ?, 'Engineer', 'Tech', '[]'::jsonb, '[]'::jsonb, '{}'::jsonb,
                        '[]'::jsonb, '[]'::jsonb, ?::jsonb, ?, 1, 'snap')
                """, UUID.randomUUID(), profileId, jobId, applicationId, "hash-" + applicationId,
                json.writeValueAsString(Map.of("validation", Map.of(
                        "passed", true, "validator_version", DocumentFactValidator.VERSION))), cvVersionId);
        jdbc.update("""
                insert into cv_version_reviews (cv_version_id, profile_id, approved, decided_by, content_sha256)
                values (?, ?, true, 'owner', ?)
                on conflict (cv_version_id) do nothing
                """, cvVersionId, profileId, pdfSha);

        UUID planId = UUID.randomUUID();
        Map<String, Object> correlation = Map.of("jobId", jobId.toString(), "applicationId", applicationId.toString());
        Map<String, Object> navigate = Map.of("id", "navigate-application", "type", "NAVIGATE", "policy", "AUTO",
                "params", Map.of("url", targetUrl));
        Map<String, Object> planMap;
        Map<String, Object> preparation;
        switch (adapter) {
            case "GREENHOUSE" -> {
                planMap = Map.of("planType", "GREENHOUSE", "version", 1, "correlation", correlation, "targetUrl", targetUrl,
                        "package", Map.of("planId", planId.toString(), "applicationId", applicationId.toString(),
                                "jobId", jobId.toString(), "expectedUrl", targetUrl,
                                "cv", Map.of("versionId", cvVersionId.toString(), "sha256", pdfSha),
                                "answers", List.of(), "requiredGaps", List.of()),
                        "steps", List.of(navigate, Map.of("id", "validate-form", "type", "VALIDATE", "policy", "AUTO",
                                "params", Map.of())),
                        "safetyContract", "NO_SUBMIT");
                preparation = Map.of("type", "GREENHOUSE_PREP", "planType", "GREENHOUSE");
            }
            case "ASHBY" -> {
                planMap = Map.of("planType", "ASHBY", "version", 1, "correlation", correlation, "targetUrl", targetUrl,
                        "steps", List.of(navigate, Map.of("id", "ashby-apply", "type", "ASHBY_APPLY", "policy", "AUTO",
                                "params", Map.of("identity", Map.of()))),
                        "safetyContract", "NO_SUBMIT");
                preparation = Map.of("type", "ASHBY_OUTCOME", "planType", "ASHBY",
                        "filled", List.of(Map.of("label", "Legal Name")), "requiredGaps", List.of(), "resumeUploadState", "NO_FIELD");
            }
            case "WORKDAY" -> {
                planMap = Map.of("planType", "WORKDAY", "version", 1, "correlation", correlation, "targetUrl", targetUrl,
                        "steps", List.of(navigate, Map.of("id", "workday-apply", "type", "WORKDAY_APPLY", "policy", "AUTO",
                                "params", Map.of("identity", Map.of()))),
                        "safetyContract", "NO_SUBMIT");
                preparation = Map.of("type", "WORKDAY_APPLICATION_OUTCOME", "planType", "WORKDAY",
                        "filled", List.of(Map.of("label", "Legal Name")), "requiredGaps", List.of(), "resumeUploadState", "NO_FIELD");
            }
            default -> {
                planMap = Map.of("planType", "UNIVERSAL", "version", 1, "correlation", correlation, "targetUrl", targetUrl,
                        "package", Map.of("applicationId", applicationId.toString(), "jobId", jobId.toString(),
                                "expectedUrl", targetUrl,
                                "cv", Map.of("versionId", cvVersionId.toString(), "sha256", pdfSha), "answers", List.of()),
                        "steps", List.of(navigate, Map.of("id", "universal-apply", "type", "UNIVERSAL_APPLY", "policy", "AUTO",
                                "params", Map.of())),
                        "safetyContract", "NO_SUBMIT");
                preparation = Map.of("type", "UNIVERSAL_OUTCOME", "planType", "UNIVERSAL",
                        "filled", List.of(Map.of("label", "Name")), "requiredGaps", List.of(), "resumeUploadState", "NO_FIELD");
            }
        }
        jdbc.update("""
                insert into automation_plans (id, application_id, profile_id, target_url, status, plan, result,
                                              submit_approved, heartbeat_at, idempotency_key, created_at, updated_at)
                values (?, ?, ?, ?, 'AWAITING_APPROVAL', ?::jsonb, ?::jsonb, false, now(), ?, now(), now())
                """, planId, applicationId, profileId, targetUrl,
                json.writeValueAsString(planMap), json.writeValueAsString(List.of(preparation)), "post-fence:" + planId);

        MvcResult login = mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"PasswordA1!\"}"))
                .andExpect(status().isOk()).andReturn();
        MockHttpSession session = (MockHttpSession) login.getRequest().getSession(false);

        // The candidate's own approval and queueing, then the worker's claim of the submit pass.
        mvc.perform(post("/api/v1/automation/plans/{id}/approve-submit", planId).with(csrf()).session(session))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/automation/plans/{id}/prepare-submit", planId).with(csrf()).session(session))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/automation/plans/{id}/claim", planId).header("Authorization", "Bearer " + WORKER_TOKEN))
                .andExpect(status().isOk());
        assertThat(planStatus(planId)).isEqualTo("RUNNING");
        assertThat(submitApproved(planId)).isTrue();
        return new SeededPlan(applicationId, planId, expectedSubmitStep, targetUrl, session);
    }

    private String planStatus(UUID planId) {
        return jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId);
    }

    private boolean submitApproved(UUID planId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select submit_approved from automation_plans where id = ?", Boolean.class, planId));
    }

    private String applicationStatus(UUID applicationId) {
        return jdbc.queryForObject("select status from applications where id = ?", String.class, applicationId);
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
