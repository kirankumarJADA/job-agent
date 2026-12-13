package com.personal.jobagent.automation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.discovery.platform.AddressGuard;
import com.personal.jobagent.documents.DocumentFactValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Blocked-state resume on real PostgreSQL 16 + MockMvc: a CAPTCHA or MFA challenge met during the
 * approved submit pass, before the {@code PRE_SUBMIT_ATTEMPTING} fence, hands the plan to the candidate.
 * Once the candidate clears it, {@code POST /api/v1/handoff/{id}/resume} must resume the SAME plan
 * (no new plan, application untouched), drop the never-attempted submit step with its approval, and
 * leave exactly one submission attempt possible after a fresh approval. A plan whose fence was already
 * recorded must still be refused and left exactly as it was.
 */
@SpringBootTest(properties = {
        "spring.flyway.placeholders.remove_seed_dev_account=false",
        "app.discovery.scheduler-enabled=false",
        "app.rate-limit.enabled=false",
        "app.worker-event-token=" + HandoffResumeIT.WORKER_TOKEN,
        "app.secrets.encryption-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "app.sandbox.allow-local-test-hosts=true",
        "app.automation.universal-enabled=true"
})
@AutoConfigureMockMvc
@Testcontainers
class HandoffResumeIT {

    static final String WORKER_TOKEN = "handoff-resume-worker-token";
    private static final UUID GENERIC_SOURCE = UUID.fromString("00000000-0000-7000-8000-00000000ab91");

    @TestConfiguration
    static class OfflineAddressGuardConfig {
        @Bean
        @Primary
        AddressGuard handoffResumeAddressGuard() {
            return new AddressGuard(host -> {
                if ("careers.example.com".equalsIgnoreCase(host)) {
                    return new InetAddress[]{InetAddress.getByName("93.184.216.34")};
                }
                throw new UnknownHostException(host);
            });
        }
    }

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

    private MockHttpSession devSession;
    private UUID devProfileId;

    @BeforeEach
    void setUp() throws Exception {
        MvcResult loginDev = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"dev@example.local\",\"password\":\"DevPassword123!\"}"))
                .andExpect(status().isOk()).andReturn();
        devSession = (MockHttpSession) loginDev.getRequest().getSession(false);
        devProfileId = jdbc.queryForObject(
                "select p.id from profiles p join users u on u.id = p.user_id where u.email = 'dev@example.local'",
                UUID.class);
        // The V002 seed states this candidate requires sponsorship and has no UK right to work. Robin now
        // enforces that (no employer here has sponsor-licence evidence), so this test, which is about
        // handoff and resume, states an unrestricted status, as CrossProcessAutonomousApplyE2EIT does.
        jdbc.update("update profiles set work_eligibility = '{\"rightToWork\":true,\"visaStatus\":\"SETTLED_OR_CITIZEN\"}'::jsonb where id = ?", devProfileId);
        jdbc.update("""
                update profiles set phone = '+44 7700 900077', location = 'London, UK',
                    links = '{"linkedin":"https://linkedin.com/in/dev-candidate"}'::jsonb
                where id = ?
                """, devProfileId);
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy)
                values (?, 'COMPANY_SITE', 'acme-handoff-resume', 'Acme Careers', '{}', 'DISCOVERY_ONLY')
                on conflict (kind, org_identifier) do nothing
                """, GENERIC_SOURCE);
    }

    @Test
    void mfaDuringApprovedSubmitPassBeforeTheFenceResumesTheSamePlanAndAllowsExactlyOneSubmission() throws Exception {
        String targetUrl = "https://careers.example.com/jobs/handoff-pass2-mfa";
        SeededApp seeded = seedReadyApplication("handoff-pass2-mfa", targetUrl);
        UUID planId = approvedSubmitPass(seeded);
        assertThat(submitStepCount(planId)).isEqualTo(1);

        // The worker meets an MFA challenge before the pre-submit fence and hands off (no click, no fence).
        // (worker.js -> handoff.js normalizes UNIVERSAL_MFA_REQUIRED to MFA)
        UUID sessionId = initiateHandoff(planId, seeded.appId(), targetUrl, "MFA");
        assertThat(planStatus(planId)).isEqualTo("HANDOFF_REQUIRED");
        assertThat(fenceCount(planId)).isZero();

        // The candidate clears the challenge on the employer site and asks Robin to resume.
        mvc.perform(post("/api/v1/handoff/{id}/resume", sessionId).with(csrf()).session(devSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.planId").value(planId.toString()))
                .andExpect(jsonPath("$.planStatus").value("PREPARED"));

        // Same plan, same application, nothing submitted, the un-attempted submit step and its approval are gone.
        Map<String, Object> row = jdbc.queryForMap(
                "select status, submit_approved, plan::text as plan from automation_plans where id = ?", planId);
        assertThat(row.get("status")).isEqualTo("PREPARED");
        assertThat(row.get("submit_approved")).isEqualTo(false);
        assertThat(submitStepCount(planId)).isZero();
        assertThat(String.valueOf(row.get("plan"))).doesNotContain("authorizationMode");
        assertThat(jdbc.queryForObject("select count(*) from automation_plans where application_id = ?",
                Integer.class, seeded.appId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from applications where id = ?", String.class, seeded.appId()))
                .isEqualTo("READY_TO_APPLY");
        assertThat(jdbc.queryForObject("select status from automation_handoff_sessions where id = ?",
                String.class, sessionId)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select count(*) from audit_logs where action = 'ATS_HANDOFF_RESUMED' and entity_id = ?",
                Integer.class, planId)).isEqualTo(1);

        // The session is single-use.
        mvc.perform(post("/api/v1/handoff/{id}/resume", sessionId).with(csrf()).session(devSession))
                .andExpect(status().isConflict());

        // Approval gates stay closed: the resumed run cannot be approved, queued or fenced before a fresh review.
        mvc.perform(post("/api/v1/automation/plans/{id}/approve-submit", planId).with(csrf()).session(devSession))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/v1/automation/plans/{id}/prepare-submit", planId).with(csrf()).session(devSession))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/v1/automation/plans/{id}/claim", planId).header("Authorization", "Bearer " + WORKER_TOKEN))
                .andExpect(status().isOk());
        mvc.perform(fenceRequest(planId)).andExpect(status().isConflict());
        assertThat(fenceCount(planId)).isZero();

        // The resumed fill pass ends in review; a fresh approval queues exactly one submit step.
        reportReadyForReview(planId);
        mvc.perform(post("/api/v1/automation/plans/{id}/approve-submit", planId).with(csrf()).session(devSession))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/automation/plans/{id}/prepare-submit", planId).with(csrf()).session(devSession))
                .andExpect(status().isOk());
        assertThat(submitStepCount(planId)).isEqualTo(1);
        mvc.perform(post("/api/v1/automation/plans/{id}/claim", planId).header("Authorization", "Bearer " + WORKER_TOKEN))
                .andExpect(status().isOk());
        mvc.perform(fenceRequest(planId)).andExpect(status().isNoContent());
        mvc.perform(fenceRequest(planId)).andExpect(status().isConflict());
        assertThat(fenceCount(planId)).isEqualTo(1);
        retire(planId);
    }

    @Test
    void handoffAfterThePreSubmitFenceIsRefusedAndLeavesThePlanUntouched() throws Exception {
        String targetUrl = "https://careers.example.com/jobs/handoff-pass2-fenced";
        SeededApp seeded = seedReadyApplication("handoff-pass2-fenced", targetUrl);
        UUID planId = approvedSubmitPass(seeded);
        mvc.perform(fenceRequest(planId)).andExpect(status().isNoContent());

        // (handoff.js normalizes a post-fence BLOCKED_ANTI_BOT stop to EMPLOYER_SECURITY_CHECK)
        UUID sessionId = initiateHandoff(planId, seeded.appId(), targetUrl, "EMPLOYER_SECURITY_CHECK");
        String planBefore = jdbc.queryForObject("select plan::text from automation_plans where id = ?", String.class, planId);

        mvc.perform(post("/api/v1/handoff/{id}/resume", sessionId).with(csrf()).session(devSession))
                .andExpect(status().isConflict());

        assertThat(planStatus(planId)).isEqualTo("HANDOFF_REQUIRED");
        assertThat(jdbc.queryForObject("select plan::text from automation_plans where id = ?", String.class, planId))
                .isEqualTo(planBefore);
        assertThat(submitStepCount(planId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from automation_handoff_sessions where id = ?",
                String.class, sessionId)).isEqualTo("PENDING");
        assertThat(fenceCount(planId)).isEqualTo(1);
        retire(planId);
    }

    @Test
    void documentsThatChangedDuringTheHandoffBlockTheResumeWith409UntilTheCandidateReviewsTheNewVersion() throws Exception {
        String targetUrl = "https://careers.example.com/jobs/handoff-docs-changed";
        SeededApp seeded = seedReadyApplication("handoff-docs-changed", targetUrl);
        UUID planId = approvedSubmitPass(seeded);
        UUID sessionId = initiateHandoff(planId, seeded.appId(), targetUrl, "MFA");

        // While the candidate is on the employer site, the documents move under the plan: the reviewed CV's
        // stored PDF drifts from its recorded checksum, and a newer CV version appears that nobody has reviewed.
        jdbc.update("update files set content = ? where id = (select pdf_file_id from cv_versions where id = ?)",
                "%PDF-1.4\n%% drifted".getBytes(StandardCharsets.UTF_8), seeded.cvVersionId());
        UUID newCvId = seedTailoredCv(seeded.jobId(), seeded.appId(), "handoff-docs-changed-v2", false);
        String planBefore = jdbc.queryForObject("select plan::text from automation_plans where id = ?", String.class, planId);

        // Resume is refused as a conflict that names the blockers, exactly like /automation/plans/{id}/resume.
        mvc.perform(post("/api/v1/handoff/{id}/resume", sessionId).with(csrf()).session(devSession))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EXECUTION_PACKAGE_BLOCKED"))
                .andExpect(jsonPath("$.blockers[*].code").value(org.hamcrest.Matchers.hasItems(
                        "CV_REVIEW_REQUIRED", "CV_ARTIFACT_INTEGRITY_FAILED")))
                .andExpect(jsonPath("$.sessionId").value(sessionId.toString()))
                .andExpect(jsonPath("$.planId").value(planId.toString()));

        // Nothing moved: same plan, still paused for the handoff, unapproved and unfenced, its stored JSON
        // (and its never-attempted submit step) intact; the session is still PENDING; the application untouched.
        Map<String, Object> blocked = jdbc.queryForMap(
                "select status, submit_approved, plan::text as plan from automation_plans where id = ?", planId);
        assertThat(blocked.get("status")).isEqualTo("HANDOFF_REQUIRED");
        assertThat(blocked.get("submit_approved")).isEqualTo(false);
        assertThat(String.valueOf(blocked.get("plan"))).isEqualTo(planBefore);
        assertThat(fenceCount(planId)).isZero();
        assertThat(jdbc.queryForObject("select status from automation_handoff_sessions where id = ?",
                String.class, sessionId)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select status from applications where id = ?", String.class, seeded.appId()))
                .isEqualTo("READY_TO_APPLY");
        assertThat(jdbc.queryForObject("select count(*) from audit_logs where action = 'ATS_HANDOFF_RESUMED' and entity_id = ?",
                Integer.class, planId)).isZero();
        // A paused plan is not claimable, so the stale package cannot reach the worker.
        mvc.perform(fenceRequest(planId)).andExpect(status().isConflict());
        assertThat(fenceCount(planId)).isZero();

        // The candidate reviews the new version; the same handoff now resumes the same plan.
        mvc.perform(put("/api/v1/resume-intelligence/cv/{id}/review", newCvId).with(csrf()).session(devSession)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"approved\":true}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/handoff/{id}/resume", sessionId).with(csrf()).session(devSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.planId").value(planId.toString()))
                .andExpect(jsonPath("$.planStatus").value("PREPARED"));

        // The resumed package carries only the newly reviewed CV, never the drifted one.
        String resumedPlan = jdbc.queryForObject("select plan::text from automation_plans where id = ?", String.class, planId);
        assertThat(resumedPlan).contains(newCvId.toString()).doesNotContain(seeded.cvVersionId().toString());
        assertThat(planStatus(planId)).isEqualTo("PREPARED");
        assertThat(submitStepCount(planId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from automation_plans where application_id = ?",
                Integer.class, seeded.appId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from automation_handoff_sessions where id = ?",
                String.class, sessionId)).isEqualTo("COMPLETED");

        // And it still needs a fresh review and approval before exactly one fenced submit.
        mvc.perform(post("/api/v1/automation/plans/{id}/approve-submit", planId).with(csrf()).session(devSession))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/v1/automation/plans/{id}/claim", planId).header("Authorization", "Bearer " + WORKER_TOKEN))
                .andExpect(status().isOk());
        reportReadyForReview(planId);
        mvc.perform(post("/api/v1/automation/plans/{id}/approve-submit", planId).with(csrf()).session(devSession))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/automation/plans/{id}/prepare-submit", planId).with(csrf()).session(devSession))
                .andExpect(status().isOk());
        assertThat(submitStepCount(planId)).isEqualTo(1);
        mvc.perform(post("/api/v1/automation/plans/{id}/claim", planId).header("Authorization", "Bearer " + WORKER_TOKEN))
                .andExpect(status().isOk());
        mvc.perform(fenceRequest(planId)).andExpect(status().isNoContent());
        mvc.perform(fenceRequest(planId)).andExpect(status().isConflict());
        assertThat(fenceCount(planId)).isEqualTo(1);
        retire(planId);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** A UNIVERSAL submit pass as the real flow leaves it: reviewed, approved, queued and claimed (RUNNING, approved). */
    private UUID approvedSubmitPass(SeededApp seeded) throws Exception {
        MvcResult pkgRes = mvc.perform(post("/api/v1/apply/applications/{id}/package", seeded.appId())
                        .with(csrf()).session(devSession))
                .andExpect(status().isOk()).andReturn();
        UUID planId = UUID.fromString(String.valueOf(
                json.readValue(pkgRes.getResponse().getContentAsString(), Map.class).get("planId")));
        mvc.perform(post("/api/v1/automation/plans/{id}/claim", planId).header("Authorization", "Bearer " + WORKER_TOKEN))
                .andExpect(status().isOk());
        reportReadyForReview(planId);
        mvc.perform(post("/api/v1/automation/plans/{id}/approve-submit", planId).with(csrf()).session(devSession))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/automation/plans/{id}/prepare-submit", planId).with(csrf()).session(devSession))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/automation/plans/{id}/claim", planId).header("Authorization", "Bearer " + WORKER_TOKEN))
                .andExpect(status().isOk());
        Map<String, Object> row = jdbc.queryForMap("select status, submit_approved from automation_plans where id = ?", planId);
        assertThat(row.get("status")).isEqualTo("RUNNING");
        assertThat(row.get("submit_approved")).isEqualTo(true);
        return planId;
    }

    private void reportReadyForReview(UUID planId) throws Exception {
        mvc.perform(post("/api/v1/automation/plans/{id}/complete", planId)
                        .header("Authorization", "Bearer " + WORKER_TOKEN).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("outcome", "HUMAN_REQUIRED", "detail", "Ready",
                                "result", List.of(Map.of("type", "UNIVERSAL_OUTCOME", "planType", "UNIVERSAL",
                                        "requiredGaps", List.of()))))))
                .andExpect(status().isNoContent());
        assertThat(planStatus(planId)).isEqualTo("AWAITING_APPROVAL");
    }

    private UUID initiateHandoff(UUID planId, UUID appId, String targetUrl, String reason) throws Exception {
        MvcResult res = mvc.perform(post("/api/v1/handoff/initiate")
                        .header("Authorization", "Bearer " + WORKER_TOKEN).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "planId", planId, "applicationId", appId, "atsPlatform", "UNIVERSAL",
                                "targetUrl", targetUrl, "blockReason", reason, "ttlMinutes", 15))))
                .andExpect(status().isCreated()).andReturn();
        return UUID.fromString(String.valueOf(json.readValue(res.getResponse().getContentAsString(), Map.class).get("id")));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder fenceRequest(UUID planId) throws Exception {
        return post("/api/v1/automation/plans/{id}/steps", planId)
                .header("Authorization", "Bearer " + WORKER_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("index", 99, "stepId", "pre-submit-attempting", "status", "RUNNING",
                        "result", Map.of("phase", "PRE_SUBMIT_ATTEMPTING"))));
    }

    private String planStatus(UUID planId) {
        return jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId);
    }

    private int submitStepCount(UUID planId) {
        return jdbc.queryForObject("""
                select count(*) from automation_plans p, jsonb_array_elements(p.plan->'steps') s
                where p.id = ? and s->>'type' in ('REAL_SUBMIT_CLICK', 'ASHBY_SUBMIT_CLICK', 'WORKDAY_SUBMIT_CLICK',
                                                  'UNIVERSAL_SUBMIT_CLICK', 'MOCK_SUBMIT')
                """, Integer.class, planId);
    }

    private int fenceCount(UUID planId) {
        return jdbc.queryForObject("""
                select count(*) from automation_steps where plan_id = ?
                  and (step_key = 'pre-submit-attempting' or result->>'phase' = 'PRE_SUBMIT_ATTEMPTING')
                """, Integer.class, planId);
    }

    /** Test isolation: never leave a PREPARED/RUNNING plan behind for another test's claim. */
    private void retire(UUID... planIds) {
        for (UUID id : planIds) jdbc.update("update automation_plans set status = 'ABANDONED' where id = ?", id);
    }

    private record SeededApp(UUID jobId, UUID appId, UUID cvVersionId, String cvSha) {}

    private SeededApp seedReadyApplication(String tag, String applyUrl) throws Exception {
        UUID jobId = UUID.randomUUID();
        jdbc.update("""
                insert into jobs (id, source_id, external_id, dedup_key, company_name_raw, title,
                                  location_raw, description_text, skills_extracted, status, content_hash,
                                  application_url)
                values (?, ?, ?, ?, 'Acme Corp', ?, 'London', 'Senior backend engineer role.', '{Java}'::text[],
                        'DISCOVERED', ?, ?)
                """, jobId, GENERIC_SOURCE, tag, "dedup-" + tag, "Role " + tag, "hash-" + tag, applyUrl);
        UUID appId = UUID.randomUUID();
        jdbc.update("""
                insert into applications (id, job_id, profile_id, mode, identity_key, status)
                values (?, ?, ?, 'ASSISTED', ?, 'READY_TO_APPLY')
                """, appId, jobId, devProfileId, "identity-" + appId);

        UUID cvId = seedTailoredCv(jobId, appId, tag, true);
        String pdfSha = jdbc.queryForObject("select content_sha256 from cv_versions where id = ?", String.class, cvId);
        jdbc.update("update applications set cv_version_id = ? where id = ?", cvId, appId);

        Map<String, Object> notes = new LinkedHashMap<>();
        notes.put("reusable", false);
        jdbc.update("""
                insert into application_answers (id, profile_id, job_id, application_id, question_text, question_type,
                                                 answer_text, confidence, status, validation_notes, human_confirmed,
                                                 answer_origin, created_at, updated_at)
                values (?, ?, ?, ?, 'Are you legally authorized to work in the United Kingdom?', 'STRUCTURED_FIELD',
                        'Yes', 1.0, 'ANSWERED', ?::jsonb, true, 'CANDIDATE_CONFIRMED', now(), now())
                """, UuidV7.generate(), devProfileId, jobId, appId, json.writeValueAsString(notes));

        return new SeededApp(jobId, appId, cvId, pdfSha);
    }

    /** One immutable tailored CV version for the application, with a passing validation and, if asked, the owner's review. */
    private UUID seedTailoredCv(UUID jobId, UUID appId, String tag, boolean reviewed) throws Exception {
        byte[] pdf = ("%PDF-1.4\n%% cv " + tag).getBytes(StandardCharsets.UTF_8);
        String pdfSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pdf));
        UUID fileId = UuidV7.generate();
        UUID cvId = UuidV7.generate();
        jdbc.update("insert into files(id, object_key, sha256, content_type, byte_size, purpose, content) values(?,?,?,?,?,?,?)",
                fileId, "cv/" + cvId + ".pdf", pdfSha, "application/pdf", (long) pdf.length, "TAILORED_CV", pdf);
        jdbc.update("""
                insert into cv_versions (id, job_id, application_id, profile_id, kind, title, body_markdown,
                                         claims_validation, approved, profile_revision, profile_snapshot_hash,
                                         content_sha256, immutable, pdf_file_id, created_at)
                values (?, ?, ?, ?, 'TAILORED', 'Tailored CV', 'CV text', '{}', false, 1, 'snap', ?, true, ?, now())
                """, cvId, jobId, appId, devProfileId, pdfSha, fileId);
        jdbc.update("""
                insert into resume_ats_analyses (id, profile_id, job_id, application_id, input_hash, role, domain,
                    required_skills, preferred_skills, normalized_skills, verified_evidence, gaps, ats_report,
                    cv_version_id, profile_revision, profile_snapshot_hash)
                values (?, ?, ?, ?, ?, 'Engineer', 'Tech', '[]'::jsonb, '[]'::jsonb, '{}'::jsonb,
                        '[]'::jsonb, '[]'::jsonb, ?::jsonb, ?, 1, 'snap')
                """, UuidV7.generate(), devProfileId, jobId, appId, "hash-" + cvId,
                json.writeValueAsString(Map.of("validation", Map.of(
                        "passed", true, "validator_version", DocumentFactValidator.VERSION))), cvId);
        if (reviewed) {
            jdbc.update("""
                    insert into cv_version_reviews (cv_version_id, profile_id, approved, decided_by, content_sha256)
                    values (?, ?, true, 'owner', ?)
                    on conflict (cv_version_id) do nothing
                    """, cvId, devProfileId, pdfSha);
        }
        return cvId;
    }
}
