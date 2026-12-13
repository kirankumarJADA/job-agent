package com.personal.jobagent.application;

import com.personal.jobagent.llm.LlmCompletion;
import com.personal.jobagent.llm.ModelRouter;
import com.personal.jobagent.llm.RoutingTrace;
import com.personal.jobagent.llm.TaskType;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Phase 1 pipeline proof on real PostgreSQL, through the running
 * outbox dispatch loop: job ingested → automatic match (job_matches) →
 * JOB_MATCHED outbox event → APPLY creates one owned application →
 * application.created event → preparation (mocked LLM router) →
 * application.prepared → visible on GET /api/v1/applications.
 *
 * Idempotency, REVIEW/SKIP non-creation, cross-user isolation and
 * LLM-failure isolation are each proven explicitly. The LLM router is mocked
 * so the suite is deterministic and never touches the internet; the mocked
 * router throwing proves the failed-preparation path.
 */
@SpringBootTest(properties = {"spring.flyway.placeholders.remove_seed_dev_account=false",
        "app.discovery.scheduler-enabled=false", "app.automation.universal-enabled=false"})
@AutoConfigureMockMvc
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApplicationPipelineIT {

    private static final UUID USER_A = UUID.fromString("00000000-0000-7000-8000-00000000aa10");
    private static final UUID USER_B = UUID.fromString("00000000-0000-7000-8000-00000000aa20");
    private static final UUID PROFILE_A = UUID.fromString("00000000-0000-7000-8000-00000000aa11");
    private static final UUID PROFILE_B = UUID.fromString("00000000-0000-7000-8000-00000000aa21");
    private static final UUID SOURCE = UUID.fromString("00000000-0000-7000-8000-00000000aa30");
    private static final UUID JOB_APPLY = UUID.fromString("00000000-0000-7000-8000-00000000aa31");
    private static final UUID JOB_REVIEW = UUID.fromString("00000000-0000-7000-8000-00000000aa32");
    private static final UUID JOB_FAIL = UUID.fromString("00000000-0000-7000-8000-00000000aa33");

    private record Seed(UUID jobId, String title, String skills) {}

    /** Per-job LLM behaviour: "ok" → canned completion, otherwise → throw. */
    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @MockBean ModelRouter modelRouter;

    @Autowired private ApplicationPipelineService pipeline;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    private MockHttpSession sessionA;
    private MockHttpSession sessionB;

    @BeforeEach
    void resetRouterAndLogin() throws Exception {
        org.mockito.Mockito.reset(modelRouter);
        // Default: both LLM task types succeed with a canned completion.
        when(modelRouter.execute(eq(TaskType.COVER_LETTER), any(), any(Duration.class)))
                .thenAnswer(inv -> ok());
        when(modelRouter.execute(eq(TaskType.APPLICATION_QA), any(), any(Duration.class)))
                .thenAnswer(inv -> ok());

        if (sessionA == null && jdbc.queryForObject(
                "select count(*) from users where email = 'pipeline-a@example.com'", Integer.class) > 0) {
            sessionA = login("pipeline-a@example.com", "PasswordA1!");
            sessionB = login("pipeline-b@example.com", "PasswordB1!");
        }
    }

    private MockHttpSession login(String email, String password) throws Exception {
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return (MockHttpSession) login.getRequest().getSession(false);
    }

    private static ModelRouter.ExecutionResult ok() {
        String text = "Deterministic test completion — verified experience only.";
        return new ModelRouter.ExecutionResult(
                new LlmCompletion(text, new LlmCompletion.TokenUsage(10, 20), 5, LlmCompletion.FinishReason.STOP),
                new RoutingTrace(TaskType.COVER_LETTER, "mock", "test", List.of()));
    }

    private void seedUser(UUID userId, UUID profileId, String email, String rawPassword) {
        jdbc.update("""
                insert into users (id, email, password_hash, display_name, auth_provider)
                values (?, ?, ?, ?, 'LOCAL') on conflict (email) do nothing
                """, userId, email, passwordEncoder.encode(rawPassword), "Pipeline " + email);
        jdbc.update("insert into profiles (id, user_id) values (?, ?) on conflict do nothing",
                profileId, userId);
    }

    private void seedSkills(UUID profileId, List<String> skills) {
        for (String skill : skills) {
            jdbc.update("""
                    insert into skills (id, profile_id, name, category, mastery)
                    values (?, ?, ?, 'Test', 4) on conflict (profile_id, name) do nothing
                    """, UUID.randomUUID(), profileId, skill);
        }
        // A complete (READY) Master Profile: the precondition for automatic decisions and standing submission.
        // Evidence edits reset it (V013 trigger), so it is set after the skills.
        jdbc.update("update profiles set setup_status = 'READY' where id = ?", profileId);
    }

    private void seedPreference(UUID profileId, String mode) {
        jdbc.update("""
                insert into preference_sets (id, profile_id, application_mode, scoring_weights, salary_min_gbp)
                values (?, ?, ?, '{"skill":70,"experience":10,"visa":5,"location":5,"salary":5,"career":5,"difficulty":0}', 40000)
                """
, UUID.randomUUID(), profileId, mode);
    }

    /**
     * Phase 7.2: automatic creation in CONTROLLED_AUTO now requires an
     * explicitly enabled rule. This IT's deployment posture therefore has to
     * opt in explicitly; only APPLY-level matches reach the decision engine,
     * so the threshold sits at the APPLY floor.
     */
    private void seedEnabledApprovalRule(UUID profileId, int minScore) {
        jdbc.update("""
                insert into user_approval_rules (id, profile_id, auto_approve_enabled, min_score)
                values (?, ?, true, ?)
                on conflict (profile_id) do update set auto_approve_enabled = true,
                    min_score = excluded.min_score, updated_at = now()
                """, UUID.randomUUID(), profileId, minScore);
    }

    private void seedSourceAndJobs() {
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy)
                values (?, 'GREENHOUSE', 'pipeline-org', 'Pipeline Source', '{}', 'DISCOVERY_ONLY')
                on conflict (kind, org_identifier) do nothing
                """, SOURCE);
        List<Seed> jobs = List.of(
                new Seed(JOB_APPLY, "Java Platform Engineer", "{Java,Spring}"),       // full overlap → APPLY
                new Seed(JOB_REVIEW, "Platform Engineer", "{Java,Kubernetes}"),       // half overlap → REVIEW
                new Seed(JOB_FAIL, "Senior Java Engineer", "{Java,Spring}"));         // APPLY, but LLM fails
        for (Seed seed : jobs) {
            jdbc.update("""
                    insert into jobs (id, source_id, external_id, dedup_key, company_name_raw, title,
                                      location_raw, description_text, skills_extracted, status, content_hash,
                                      application_url)
                    values (?, ?, ?, ?, 'Pipeline Corp', ?, 'London', 'Java platform role', ?::text[], 'DISCOVERED', ?,
                            'https://example.com/apply/' || ?)
                    on conflict (id) do nothing
                    """, seed.jobId(), SOURCE, "ext-" + seed.jobId(), "dedup-" + seed.jobId(),
                    seed.title(), seed.skills(), "hash-" + seed.jobId(), seed.jobId());
        }
    }

    private void awaitApplication(UUID profileId, UUID jobId) {
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(countLiveApplications(profileId, jobId)).isEqualTo(1));
    }

    private int countLiveApplications(UUID profileId, UUID jobId) {
        Integer count = jdbc.queryForObject("""
                select count(*) from applications
                where profile_id = ? and job_id = ? and status not in ('FAILED','WITHDRAWN')
                """, Integer.class, profileId, jobId);
        return count == null ? 0 : count;
    }

    @Test
    @Order(1)
    void applyMatchCreatesExactlyOneProfileOwnedApplication() {
        seedUser(USER_A, PROFILE_A, "pipeline-a@example.com", "PasswordA1!");
        seedUser(USER_B, PROFILE_B, "pipeline-b@example.com", "PasswordB1!");
        seedSkills(PROFILE_A, List.of("Java", "Spring"));
        seedPreference(PROFILE_A, "CONTROLLED_AUTO");
        seedEnabledApprovalRule(PROFILE_A, 70);
        seedSourceAndJobs();

        pipeline.onJobIngested(JOB_APPLY, "INSERTED");

        // The match decision exists per candidate profile (multi-user
        // correctness - the seeded dev profile is also a candidate):
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            String recommendation = jdbc.queryForObject(
                    "select recommendation from job_matches where profile_id = ? and job_id = ?",
                    String.class, PROFILE_A, JOB_APPLY);
            assertThat(recommendation).isEqualTo("APPLY");
        });
        // ... and the APPLY match created exactly one application for profile A:
        awaitApplication(PROFILE_A, JOB_APPLY);
        Map<String, Object> application = jdbc.queryForMap(
                "select status, mode from applications where profile_id = ? and job_id = ?",
                PROFILE_A, JOB_APPLY);
        assertThat(application.get("status")).isEqualTo("READY_TO_APPLY");
        assertThat(application.get("mode")).isEqualTo("CONTROLLED_AUTO");
        // Profile B (no skills → low score) must have NO application:
        assertThat(countLiveApplications(PROFILE_B, JOB_APPLY)).isZero();
    }

    @Test
    @Order(2)
    void reviewMatchStoresTheDecisionWithoutCreatingAnApplication() {
        pipeline.onJobIngested(JOB_REVIEW, "INSERTED");

        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            String recommendation = jdbc.queryForObject(
                    "select recommendation from job_matches where profile_id = ? and job_id = ?",
                    String.class, PROFILE_A, JOB_REVIEW);
            assertThat(recommendation).isEqualTo("REVIEW");
        });
        assertThat(countLiveApplications(PROFILE_A, JOB_REVIEW)).isZero();
    }

    @Test
    @Order(3)
    void preparationRunsThroughTheOutboxAndAttachesAllThreeArtifacts() {
        // The outbox dispatch loop consumes job.matched (creation) and then
        // application.created (preparation). Wait for the artifacts:
        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            Integer cv = jdbc.queryForObject(
                    "select count(*) from resume_ats_analyses where profile_id = ? and job_id = ?",
                    Integer.class, PROFILE_A, JOB_APPLY);
            Integer cover = jdbc.queryForObject(
                    "select count(*) from cover_letters where profile_id = ? and job_id = ? and application_id = ?",
                    Integer.class, PROFILE_A, JOB_APPLY, applicationIdOf(JOB_APPLY));
            Integer answers = jdbc.queryForObject(
                    "select count(*) from application_answers where profile_id = ? and job_id = ? and application_id = ?",
                    Integer.class, PROFILE_A, JOB_APPLY, applicationIdOf(JOB_APPLY));
            assertThat(cv).isEqualTo(1);
            assertThat(cover).isEqualTo(1);
            assertThat(answers).isEqualTo(1);
            // Preparation outcome recorded on the timeline, three OK steps.
            // Each step commits its artifact row before its PREPARATION event
            // row, so this assertion must retry inside the await window — a
            // one-shot query can legitimately observe the artifacts a moment
            // before the third timeline event lands.
            Integer okSteps = jdbc.queryForObject("""
                select count(*) from application_events
                where application_id = ? and type = 'PREPARATION' and payload->>'status' = 'OK'
                """, Integer.class, applicationIdOf(JOB_APPLY));
            assertThat(okSteps).isEqualTo(3);
        });
        // application.prepared emitted through the outbox:
        Integer prepared = jdbc.queryForObject(
                "select count(*) from outbox_events where event_type = 'application.prepared'",
                Integer.class);
        assertThat(prepared).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(4)
    void replayingIngestionAndMatchingCreatesNoDuplicates() {
        pipeline.onJobIngested(JOB_APPLY, "TOUCHED");
        pipeline.onJobIngested(JOB_APPLY, "UPDATED");

        awaitApplication(PROFILE_A, JOB_APPLY);
        Integer apps = countLiveApplications(PROFILE_A, JOB_APPLY);
        assertThat(apps).isEqualTo(1);
        Integer matches = jdbc.queryForObject(
                "select count(*) from job_matches where profile_id = ? and job_id = ?",
                Integer.class, PROFILE_A, JOB_APPLY);
        assertThat(matches).isEqualTo(1);
        Integer creations = jdbc.queryForObject(
                "select count(*) from outbox_events where event_type = 'application.created' "
                        + "and payload->>'job_id' = ?",
                Integer.class, JOB_APPLY.toString());
        assertThat(creations).isEqualTo(1);
    }

    @Test
    @Order(5)
    void applicationsAreOwnerScopedAndVisibleOnTheQueue() throws Exception {
        // Profile B cannot see profile A's application (service-level isolation):
        var applicationA = jdbc.queryForMap(
                "select id from applications where profile_id = ? and job_id = ?", PROFILE_A, JOB_APPLY);
        // (cross-user invisibility is enforced in SQL by the owner predicate —
        //  proven by UserDataIsolationIT; asserted here through the list API)
        mockMvc.perform(get("/api/v1/applications").session(sessionA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].jobTitle").value("Java Platform Engineer"))
                .andExpect(jsonPath("$.items[0].company").value("Pipeline Corp"))
                .andExpect(jsonPath("$.items[0].status").value("READY_TO_APPLY"))
                // The posting states no salary, so salary is left out of the score (it is no longer scored a
                // neutral 50%), and no title, experience or sponsorship preference applies: the score is the
                // skill factor alone, a full Java+Spring match = 100.
                .andExpect(jsonPath("$.items[0].matchScore").value(100))
                .andExpect(jsonPath("$.items[0].matchRecommendation").value("APPLY"))
                .andExpect(jsonPath("$.items[0].mode").value("CONTROLLED_AUTO"));

        mockMvc.perform(get("/api/v1/applications").session(sessionB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    @Order(6)
    void llmFailureIsRecordedAndLeavesTheApplicationQueued() {
        seedSkills(PROFILE_A, List.of("Java", "Spring")); // idempotent re-seed

        org.mockito.Mockito.when(modelRouter.execute(eq(TaskType.COVER_LETTER), any(), any(Duration.class)))
                .thenAnswer(inv -> { throw new IllegalStateException("no model credentials for QA"); });

        pipeline.onJobIngested(JOB_FAIL, "INSERTED");
        awaitApplication(PROFILE_A, JOB_FAIL);

        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            Integer failed = jdbc.queryForObject("""
                    select count(*) from application_events e
                    join applications a on a.id = e.application_id
                    where a.profile_id = ? and a.job_id = ? and e.type = 'PREPARATION'
                      and e.payload->>'step' = 'COVER_LETTER' and e.payload->>'status' = 'FAILED'
                    """, Integer.class, PROFILE_A, JOB_FAIL);
            assertThat(failed).isEqualTo(1);
        });
        // CV (deterministic) still prepared; the application stays queued:
        Integer cv = jdbc.queryForObject(
                "select count(*) from resume_ats_analyses where profile_id = ? and job_id = ?",
                Integer.class, PROFILE_A, JOB_FAIL);
        assertThat(cv).isEqualTo(1);
        String status = jdbc.queryForObject(
                "select status from applications where profile_id = ? and job_id = ?",
                String.class, PROFILE_A, JOB_FAIL);
        assertThat(status).isEqualTo("READY_TO_APPLY");
        Integer prepared = jdbc.queryForObject("""
                select count(*) from outbox_events
                where event_type = 'application.prepared' and payload->>'job_id' = ?
                """, Integer.class, JOB_FAIL.toString());
        assertThat(prepared).isZero();
    }

    @Test
    @Order(7)
    void fullPhase2Bridge_preparedApplicationCreatesPlan_claimedAndCompletedByWorker() throws Exception {
        UUID appId = applicationIdOf(JOB_APPLY);

        // 1. Preparation created an inspection plan in PREPARED state
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            Integer planCount = jdbc.queryForObject(
                    "select count(*) from automation_plans where application_id = ? and status = 'PREPARED'",
                    Integer.class, appId);
            assertThat(planCount).isEqualTo(1);
        });

        UUID planId = jdbc.queryForObject(
                "select id from automation_plans where application_id = ?",
                UUID.class, appId);
        assertThat(planId).isNotNull();

        // 2. Timeline recorded the plan creation
        Integer createdEvent = jdbc.queryForObject("""
                select count(*) from application_events
                where application_id = ? and type = 'INSPECTION_PLAN_CREATED'
                """, Integer.class, appId);
        assertThat(createdEvent).isEqualTo(1);

        // 3. Worker claims the plan via claim-next -> transitions to RUNNING
        mockMvc.perform(post("/api/v1/automation/plans/claim-next").session(sessionA).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(planId.toString()))
                .andExpect(jsonPath("$.status").value("RUNNING"));

        String statusInDb = jdbc.queryForObject(
                "select status from automation_plans where id = ?",
                String.class, planId);
        assertThat(statusInDb).isEqualTo("RUNNING");

        // 4. Worker records an execution event
        String eventId = "worker-evt-" + UUID.randomUUID();
        mockMvc.perform(post("/api/v1/automation/events").session(sessionA).with(csrf())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "%s",
                                  "planId": "%s",
                                  "applicationId": "%s",
                                  "jobId": "%s",
                                  "type": "STEP_COMPLETED",
                                  "payload": {"stepId": "navigate-application", "stepType": "NAVIGATE"}
                                }
                                """.formatted(eventId, planId, appId, JOB_APPLY)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true));

        Integer recordedEvents = jdbc.queryForObject(
                "select count(*) from worker_events where event_id = ? and plan_id = ?",
                Integer.class, eventId, planId);
        assertThat(recordedEvents).isEqualTo(1);

        // 5. Worker completes the plan
        mockMvc.perform(post("/api/v1/automation/plans/" + planId + "/complete").session(sessionA).with(csrf())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"outcome\":\"COMPLETED\",\"detail\":\"Inspection completed\"}"))
                .andExpect(status().isNoContent());

        String finalStatus = jdbc.queryForObject(
                "select status from automation_plans where id = ?",
                String.class, planId);
        assertThat(finalStatus).isEqualTo("COMPLETED");

        // 6. Next claim returns 204 No Content (queue is empty)
        mockMvc.perform(post("/api/v1/automation/plans/claim-next").session(sessionA).with(csrf()))
                .andExpect(status().isNoContent());
    }

    private UUID applicationIdOf(UUID jobId) {
        return jdbc.queryForObject(
                "select id from applications where profile_id = ? and job_id = ? and status not in ('FAILED','WITHDRAWN')",
                UUID.class, PROFILE_A, jobId);
    }

    /**
     * Phase 7.2 safety proof: CONTROLLED_AUTO with no rule at all must NOT
     * create an application. The match still reaches the decision engine, but
     * the decision fails closed to NEEDS_REVIEW because "auto-apply
     * everything" requires an explicit, enabled rule.
     */
    @Test
    @Order(8)
    void controlledAutoWithoutARuleQueuesForReviewInsteadOfAutoApplying() {
        UUID userC = UUID.fromString("00000000-0000-7000-8000-00000000ab10");
        UUID profileC = UUID.fromString("00000000-0000-7000-8000-00000000ab11");
        UUID jobC = UUID.fromString("00000000-0000-7000-8000-00000000ab31");

        seedUser(userC, profileC, "pipeline-c@example.com", "PasswordC1!");
        seedSkills(profileC, List.of("Java", "Spring"));
        seedPreference(profileC, "CONTROLLED_AUTO");
        // Deliberately NO user_approval_rules row for profile C.
        jdbc.update("""
                insert into jobs (id, source_id, external_id, dedup_key, company_name_raw, title,
                                  location_raw, description_text, skills_extracted, status, content_hash,
                                  application_url)
                values (?, ?, ?, ?, 'Pipeline Corp', 'Java Platform Engineer', 'London',
                        'Java platform role', '{Java,Spring}'::text[], 'DISCOVERED', ?, ?)
                on conflict (id) do nothing
                """, jobC, SOURCE, "ext-" + jobC, "dedup-" + jobC, "hash-" + jobC,
                "https://example.com/apply/" + jobC);

        pipeline.onJobIngested(jobC, "INSERTED");

        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            // queryForList (not queryForMap) so a not-yet-written row is a
            // retryable assertion failure rather than an immediate exception.
            List<Map<String, Object>> decisions = jdbc.queryForList("""
                    select decision, reason from application_decisions
                    where profile_id = ? and job_id = ?
                    """, profileC, jobC);
            assertThat(decisions).hasSize(1);
            assertThat(decisions.get(0).get("decision")).isEqualTo("NEEDS_REVIEW");
            assertThat(String.valueOf(decisions.get(0).get("reason")))
                    .contains("requires an enabled approval rule");
        });
        assertThat(countLiveApplications(profileC, jobC)).isZero();
    }

    /**
     * Phase 7.3 end to end: an unreadable rule must (a) queue for human review
     * rather than auto-apply, and (b) raise one durable, owner-scoped alert so
     * the owner learns their auto-approval has stopped working.
     *
     * <p>The failure is injected by renaming the column the lookup selects, which
     * makes the decision-time SELECT fail exactly as a real schema/database fault
     * would. The column is restored in a finally block.
     */
    @Test
    @Order(9)
    void anUnreadableRuleQueuesForReviewAndRaisesOneOwnerAlert() {
        UUID userD = UUID.fromString("00000000-0000-7000-8000-00000000ac10");
        UUID profileD = UUID.fromString("00000000-0000-7000-8000-00000000ac11");
        UUID jobD = UUID.fromString("00000000-0000-7000-8000-00000000ac31");

        seedUser(userD, profileD, "pipeline-d@example.com", "PasswordD1!");
        seedSkills(profileD, List.of("Java", "Spring"));
        seedPreference(profileD, "CONTROLLED_AUTO");
        // An enabled rule exists, so the only reason not to auto-apply is that it
        // cannot be read.
        seedEnabledApprovalRule(profileD, 70);
        jdbc.update("""
                insert into jobs (id, source_id, external_id, dedup_key, company_name_raw, title,
                                  location_raw, description_text, skills_extracted, status, content_hash,
                                  application_url)
                values (?, ?, ?, ?, 'Pipeline Corp', 'Java Platform Engineer', 'London',
                        'Java platform role', '{Java,Spring}'::text[], 'DISCOVERED', ?, ?)
                on conflict (id) do nothing
                """, jobD, SOURCE, "ext-" + jobD, "dedup-" + jobD, "hash-" + jobD,
                "https://example.com/apply/" + jobD);

        jdbc.execute("alter table user_approval_rules rename column min_score to min_score_p73_probe");
        try {
            pipeline.onJobIngested(jobD, "INSERTED");

            Awaitility.await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> {
                List<Map<String, Object>> decisions = jdbc.queryForList("""
                        select decision, reason from application_decisions
                        where profile_id = ? and job_id = ?
                        """, profileD, jobD);
                assertThat(decisions).hasSize(1);
                assertThat(decisions.get(0).get("decision")).isEqualTo("NEEDS_REVIEW");
                assertThat(String.valueOf(decisions.get(0).get("reason")))
                        .contains("could not be loaded");
            });
            assertThat(countLiveApplications(profileD, jobD)).isZero();

            // The alert is emitted through the outbox fan-out, so it lands a moment
            // after the decision itself.
            Awaitility.await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> {
                Integer alerts = jdbc.queryForObject("""
                        select count(*) from notifications
                        where profile_id = ? and category = 'APPROVAL_RULE_UNAVAILABLE'
                        """, Integer.class, profileD);
                assertThat(alerts).isEqualTo(1);
            });
        } finally {
            jdbc.execute("alter table user_approval_rules rename column min_score_p73_probe to min_score");
        }
    }
}

