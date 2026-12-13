package com.personal.jobagent.jobs;

import com.personal.jobagent.application.ApplicationDecisionService;
import com.personal.jobagent.application.ApplicationPipelineService;
import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.discovery.JobDiscoveryService;
import com.personal.jobagent.notifications.NotificationService;
import com.personal.jobagent.preferences.PreferenceSetRepository;
import com.personal.jobagent.profile.ProfileRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Right-to-work and sponsorship safety through real persistence: profiles created by the real profile path
 * (which now also creates their SHOW_ALL preference set), the V002 seed's snake_case eligibility shape, a real
 * company row with sponsor_records rows, and a job ingested by the real discovery service and linked to it.
 */
@SpringBootTest(properties = {
        "spring.flyway.placeholders.remove_seed_dev_account=false",
        "app.discovery.scheduler-enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers
@DisplayName("Stage 3 MATCH: right-to-work and sponsorship eligibility end to end")
class SponsorshipEligibilityIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private JobDiscoveryService discovery;
    @Autowired private JobMatchService matches;
    @Autowired private ApplicationPipelineService pipeline;
    @Autowired private ApplicationDecisionService decisions;
    @Autowired private ProfileRepository profiles;
    @Autowired private PreferenceSetRepository preferenceSets;
    @Autowired private MockMvc mockMvc;

    @MockBean private NotificationService notifications;

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    // ── fixtures ─────────────────────────────────────────────────────

    /** A candidate created through the real profile path, with the API's camelCase eligibility. */
    private UUID candidate(String label, Map<String, Object> workEligibility) {
        UUID user = UuidV7.generate();
        jdbc.update("""
                insert into users (id, email, password_hash, display_name, auth_provider)
                values (?, ?, null, 'Candidate', 'FIREBASE')
                """, user, label + "-" + user + "@sponsorship.test");
        UUID profile = profiles.createProfile(user, "Backend Engineer", null, null, workEligibility, null, null, null);
        jdbc.update("insert into skills (id, profile_id, name, mastery) values (?, ?, 'Java', 4)", UuidV7.generate(), profile);
        return profile;
    }

    /** The V002 seed's own shape: snake_case keys and the legacy lowercase value. */
    private UUID seededShapeCandidate() {
        UUID profile = candidate("seeded", Map.of());
        jdbc.update("update profiles set work_eligibility = ?::jsonb where id = ?",
                "{\"right_to_work_uk\": false, \"visa_status\": \"requires_sponsorship\"}", profile);
        return profile;
    }

    private UUID company(String label) {
        UUID id = UuidV7.generate();
        jdbc.update("insert into companies (id, slug, name) values (?, ?, ?)", id, label + "-" + id, label);
        return id;
    }

    private void sponsorRecord(UUID company, String source, String indicator, double confidence, LocalDate validAsOf) {
        jdbc.update("""
                insert into sponsor_records (id, company_id, source, licence_indicator, confidence, valid_as_of, fetched_at)
                values (?, ?, ?, ?, ?, ?, now())
                """, UuidV7.generate(), company, source, indicator, BigDecimal.valueOf(confidence),
                validAsOf == null ? null : java.sql.Date.valueOf(validAsOf));
    }

    private UUID source() {
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy, enabled)
                values (?, 'GREENHOUSE', 'sponsorship-it', 'Sponsorship IT', '{}'::jsonb, 'DISCOVERY_ONLY', true)
                on conflict (kind, org_identifier) do update set enabled = true
                """, UuidV7.generate());
        return jdbc.queryForObject(
                "select id from job_sources where kind = 'GREENHOUSE' and org_identifier = 'sponsorship-it'", UUID.class);
    }

    private UUID job(UUID company, String externalId) {
        return discovery.ingestJob(new JobDiscoveryService.IngestJobCommand(
                source(), externalId, company, "Sponsor Test Ltd", "Backend Engineer",
                "London, UK", "London", "GB", "HYBRID", "FULL_TIME", "MID",
                BigDecimal.valueOf(70000), BigDecimal.valueOf(90000), "GBP",
                "Java services.", List.of("Java"),
                "https://jobs.sponsor-test.example/" + externalId, "https://jobs.sponsor-test.example/" + externalId,
                Instant.now())).jobId();
    }

    private Map<String, Object> storedMatch(UUID profile, UUID job) {
        return jdbc.queryForMap("select recommendation, breakdown::text as breakdown from job_matches where profile_id = ? and job_id = ?",
                profile, job);
    }

    /**
     * Authenticates ONE request as the candidate who owns {@code profile}. Per request on purpose: MockMvc carries a
     * context set on the holder over to later requests, which would make an isolation check pass for the wrong user.
     */
    private org.springframework.test.web.servlet.request.RequestPostProcessor as(UUID profile) {
        UUID user = jdbc.queryForObject("select user_id from profiles where id = ?", UUID.class, profile);
        String email = jdbc.queryForObject("select email::text from users where id = ?", String.class, user);
        var principal = new com.personal.jobagent.security.AppUserDetails(
                new com.personal.jobagent.security.UserRecord(user, email, null, "Candidate", null, "FIREBASE"));
        return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    // ── tests ────────────────────────────────────────────────────────

    @Test
    void aCandidateWhoRequiresSponsorshipUnderShowAllIsFilteredOutWhereSponsorshipIsUnknown() throws Exception {
        for (UUID profile : List.of(candidate("camel", Map.of("visaStatus", "REQUIRES_SPONSORSHIP")), seededShapeCandidate())) {
            assertThat(preferenceSets.findActiveByProfileId(profile).orElseThrow().sponsorshipPolicy()).isEqualTo("SHOW_ALL");
            UUID unknownEmployerJob = job(company("Unknown Co"), "unknown-" + profile);

            // Both MATCH entry points: the preference path and the search-plan (criteria) path.
            var byPreferences = matches.evaluateMatch(unknownEmployerJob, profile,
                    preferenceSets.findActiveByProfileId(profile).orElseThrow());
            var byPlan = matches.evaluateMatch(unknownEmployerJob, profile,
                    EffectiveMatchingCriteria.fromPreferences(profile, null), null, null);
            assertThat(byPreferences.recommendation()).isEqualTo("FILTERED_OUT");
            assertThat(byPlan.recommendation()).isEqualTo("FILTERED_OUT");
            assertThat(String.valueOf(storedMatch(profile, unknownEmployerJob).get("breakdown")))
                    .contains("require visa sponsorship").contains("unverified");

            // The automatic path (no acknowledgement can exist there) creates nothing; the manual path asks the
            // candidate to acknowledge first and creates nothing until they do.
            var automatic = pipeline.createApplicationFromMatch(profile, unknownEmployerJob);
            assertThat(automatic.applicationId()).isNull();
            assertThat(automatic.status()).isEqualTo(ApplicationPipelineService.SPONSORSHIP_ACK_REQUIRED);
            mockMvc.perform(post("/api/v1/jobs/" + unknownEmployerJob + "/apply").with(csrf()).with(as(profile)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(ApplicationPipelineService.SPONSORSHIP_ACK_REQUIRED));
            assertThat(jdbc.queryForObject("select count(*) from applications where profile_id = ? and job_id = ?",
                    Integer.class, profile, unknownEmployerJob)).isZero();

            // The decision engine never auto-applies it either.
            var decision = decisions.decide(profile, unknownEmployerJob, 95, "APPLY");
            assertThat(decision.decision()).isNotEqualTo("AUTO_APPLY");
        }
    }

    @Test
    void untrustworthyOrNegativeEvidenceNeverMakesTheJobEligible() {
        UUID profile = candidate("evidence", Map.of("visaStatus", "REQUIRES_SPONSORSHIP"));
        var prefs = preferenceSets.findActiveByProfileId(profile).orElseThrow();

        UUID aiGuess = company("AI Guess Co");
        sponsorRecord(aiGuess, "AI_INFERENCE", "CONFIRMED", 0.99, LocalDate.now());
        UUID lowConfidence = company("Low Confidence Co");
        sponsorRecord(lowConfidence, "HOME_OFFICE_REGISTER", "CONFIRMED", 0.40, LocalDate.now());
        UUID stale = company("Stale Co");
        sponsorRecord(stale, "HOME_OFFICE_REGISTER", "CONFIRMED", 0.99, LocalDate.now().minusYears(2));
        UUID freeText = company("Free Text Co");
        sponsorRecord(freeText, "HOME_OFFICE_REGISTER", "probably sponsors", 0.99, LocalDate.now());
        // A user's claim is unverified and, with no owner column, would be shared with every candidate: never trusted.
        UUID userClaim = company("User Claim Co");
        sponsorRecord(userClaim, "USER_INPUT", "CONFIRMED", 0.99, LocalDate.now());
        for (UUID company : List.of(aiGuess, lowConfidence, stale, freeText, userClaim)) {
            UUID job = job(company, "evidence-" + company);
            assertThat(matches.evaluateMatch(job, profile, prefs).recommendation()).as("company %s", company)
                    .isEqualTo("FILTERED_OUT");
            assertThat(String.valueOf(storedMatch(profile, job).get("breakdown"))).contains("unverified");
            // ... and none of them lets an application through without the candidate's own acknowledgement.
            assertThat(pipeline.createApplicationFromMatch(profile, job).applicationId()).as("company %s", company).isNull();
        }

        UUID noLicence = company("No Licence Co");
        sponsorRecord(noLicence, "HOME_OFFICE_REGISTER", "NO_LICENCE", 0.99, LocalDate.now());
        UUID refused = job(noLicence, "no-licence");
        assertThat(matches.evaluateMatch(refused, profile, prefs).recommendation()).isEqualTo("FILTERED_OUT");
        assertThat(String.valueOf(storedMatch(profile, refused).get("breakdown"))).contains("not holding a sponsor licence");
    }

    @Test
    void aConfirmedRegisterLicenceLetsTheCandidateMatchAndAnUnrestrictedCandidateIsUnaffected() {
        UUID licensed = company("Licensed Co");
        sponsorRecord(licensed, "HOME_OFFICE_REGISTER", "CONFIRMED", 0.99, LocalDate.now());
        UUID licensedJob = job(licensed, "licensed");

        UUID needsSponsor = candidate("licensed", Map.of("visaStatus", "REQUIRES_SPONSORSHIP"));
        assertThat(matches.evaluateMatch(licensedJob, needsSponsor,
                preferenceSets.findActiveByProfileId(needsSponsor).orElseThrow()).recommendation())
                .isNotEqualTo("FILTERED_OUT");

        UUID unrestricted = candidate("unrestricted", Map.of("visaStatus", "SETTLED_OR_CITIZEN", "rightToWork", true));
        UUID unknownEmployerJob = job(company("Unlinked Evidence Co"), "unrestricted");
        assertThat(matches.evaluateMatch(unknownEmployerJob, unrestricted,
                preferenceSets.findActiveByProfileId(unrestricted).orElseThrow()).recommendation())
                .isNotEqualTo("FILTERED_OUT");
        assertThat(pipeline.createApplicationFromMatch(unrestricted, unknownEmployerJob).applicationId()).isNotNull();
    }

    // ── manual applications with an explicit acknowledgement of unverified sponsorship ─────────

    private static final String ACK_BODY = "{\"acknowledgeUnverifiedSponsorship\":true}";

    private List<Map<String, Object>> ackEvents(UUID application) {
        return jdbc.queryForList("""
                select profile_id, actor, payload::text as payload, occurred_at from application_events
                where application_id = ? and type = ?
                """, application, ApplicationPipelineService.SPONSORSHIP_ACK_EVENT);
    }

    @Test
    void aManualApplyWithAnExplicitAcknowledgementIsCreatedAsManualAndRecorded() throws Exception {
        UUID profile = candidate("ack", Map.of("visaStatus", "REQUIRES_SPONSORSHIP", "rightToWork", false));
        UUID unverifiedCompany = company("Unverified Co");
        UUID unknownEmployerJob = job(unverifiedCompany, "ack-" + profile);
        String eligibilityBefore = jdbc.queryForObject("select work_eligibility::text from profiles where id = ?",
                String.class, profile);

        mockMvc.perform(post("/api/v1/jobs/" + unknownEmployerJob + "/apply").with(csrf()).with(as(profile))
                        .contentType("application/json").content("{\"acknowledgeUnverifiedSponsorship\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApplicationPipelineService.SPONSORSHIP_ACK_REQUIRED));
        assertThat(jdbc.queryForObject("select count(*) from applications where profile_id = ?", Integer.class, profile))
                .isZero();

        mockMvc.perform(post("/api/v1/jobs/" + unknownEmployerJob + "/apply").with(csrf()).with(as(profile))
                        .contentType("application/json").content(ACK_BODY))
                .andExpect(status().isCreated());
        Map<String, Object> app = jdbc.queryForMap(
                "select id, mode from applications where profile_id = ? and job_id = ?", profile, unknownEmployerJob);
        assertThat(app.get("mode")).isEqualTo("MANUAL");
        UUID applicationId = (UUID) app.get("id");
        List<Map<String, Object>> acks = ackEvents(applicationId);
        assertThat(acks).hasSize(1);
        assertThat(acks.get(0).get("profile_id")).isEqualTo(profile);
        assertThat(acks.get(0).get("occurred_at")).isNotNull();
        assertThat(String.valueOf(acks.get(0).get("payload")))
                .contains(ApplicationPipelineService.SPONSORSHIP_ACK_POLICY_VERSION)
                .contains("JOB_APPLY")
                .contains("acknowledged_at")
                .contains("not evidence of sponsorship or of the right to work")
                // The exact statement the candidate saw is recorded with its version.
                .contains("only reuses an answer I have already confirmed for an identically worded question");
        // Acknowledging creates no permission and no evidence: the candidate's own statement is untouched.
        assertThat(jdbc.queryForObject("select work_eligibility::text from profiles where id = ?", String.class, profile))
                .isEqualTo(eligibilityBefore);

        // A second acknowledged click replays the same application: no duplicate, no second acknowledgement.
        mockMvc.perform(post("/api/v1/jobs/" + unknownEmployerJob + "/apply").with(csrf()).with(as(profile))
                        .contentType("application/json").content(ACK_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(false));
        assertThat(jdbc.queryForObject("select count(*) from applications where profile_id = ? and job_id = ?",
                Integer.class, profile, unknownEmployerJob)).isEqualTo(1);
        assertThat(ackEvents(applicationId)).hasSize(1);

        // The acknowledgement is not evidence: the employer is still unverified for MATCH, nothing was written to
        // sponsor_records, and the decision engine still never auto-applies.
        assertThat(jdbc.queryForObject("select count(*) from sponsor_records where company_id = ?",
                Integer.class, unverifiedCompany)).isZero();
        assertThat(matches.evaluateMatch(unknownEmployerJob, profile,
                preferenceSets.findActiveByProfileId(profile).orElseThrow()).recommendation()).isEqualTo("FILTERED_OUT");
        assertThat(decisions.decide(profile, unknownEmployerJob, 99, "APPLY").decision()).isNotEqualTo("AUTO_APPLY");
    }

    @Test
    void anAcknowledgementNeverUnlocksARecordedRefusalOrContradictoryCandidateEligibility() throws Exception {
        UUID needsSponsor = candidate("refused", Map.of("visaStatus", "REQUIRES_SPONSORSHIP"));
        UUID noLicence = company("Refused Co");
        sponsorRecord(noLicence, "HOME_OFFICE_REGISTER", "NO_LICENCE", 0.99, LocalDate.now());
        UUID refusedJob = job(noLicence, "refused-ack");
        mockMvc.perform(post("/api/v1/jobs/" + refusedJob + "/apply").with(csrf()).with(as(needsSponsor))
                        .contentType("application/json").content(ACK_BODY))
                .andExpect(status().isConflict())
                // A recorded refusal is an exclusion with its reason, never an acknowledgement prompt.
                .andExpect(jsonPath("$.code").value("EXCLUDED"))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("not holding a sponsor licence")));

        // The policy requires sponsorship (so the unverified-sponsorship check applies) while the profile's own
        // statement contradicts itself: continuing would rest on a declaration Robin cannot support.
        UUID contradictory = candidate("contradictory", Map.of());
        jdbc.update("update profiles set work_eligibility = ?::jsonb where id = ?",
                "{\"visaStatus\":\"REQUIRES_SPONSORSHIP\",\"rightToWork\":true}", contradictory);
        jdbc.update("update preference_sets set sponsorship_policy = 'SPONSORSHIP_REQUIRED' where profile_id = ?",
                contradictory);
        UUID unverifiedJob = job(company("Unverified Two Co"), "contradictory-ack");
        var created = pipeline.createApplicationFromMatch(contradictory, unverifiedJob,
                new ApplicationPipelineService.SponsorshipAcknowledgement("JOB_APPLY", "candidate"));
        assertThat(created.applicationId()).isNull();
        assertThat(created.status()).isEqualTo("EXCLUDED");

        assertThat(jdbc.queryForObject("select count(*) from applications where profile_id in (?, ?)",
                Integer.class, needsSponsor, contradictory)).isZero();
    }

    @Test
    void reviewApprovalRequiresTheAcknowledgementAndIsIsolatedPerCandidate() throws Exception {
        UUID owner = candidate("review-owner", Map.of("visaStatus", "REQUIRES_SPONSORSHIP"));
        UUID other = candidate("review-other", Map.of("visaStatus", "REQUIRES_SPONSORSHIP"));
        UUID unverifiedJob = job(company("Review Unverified Co"), "review-ack");
        UUID decisionId = UuidV7.generate();
        jdbc.update("""
                insert into application_decisions (id, profile_id, job_id, match_score, recommendation,
                                                   application_mode, decision, reason, created_at)
                values (?, ?, ?, 78, 'APPLY', 'ASSISTED', 'NEEDS_REVIEW', 'Score 78 in review range', now())
                """, decisionId, owner, unverifiedJob);

        // Another candidate can neither approve nor acknowledge someone else's review item.
        mockMvc.perform(post("/api/v1/review-queue/" + decisionId + "/approve").with(csrf()).with(as(other))
                        .contentType("application/json").content(ACK_BODY))
                .andExpect(status().isNotFound());

        // Without the acknowledgement the owner is asked for it; nothing is created and the item stays in review.
        mockMvc.perform(post("/api/v1/review-queue/" + decisionId + "/approve").with(csrf()).with(as(owner)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApplicationPipelineService.SPONSORSHIP_ACK_REQUIRED));
        assertThat(jdbc.queryForObject("select decision from application_decisions where id = ?", String.class, decisionId))
                .isEqualTo("NEEDS_REVIEW");
        assertThat(jdbc.queryForObject("select count(*) from applications where job_id = ?", Integer.class, unverifiedJob))
                .isZero();

        mockMvc.perform(post("/api/v1/review-queue/" + decisionId + "/approve").with(csrf()).with(as(owner))
                        .contentType("application/json").content(ACK_BODY))
                .andExpect(status().isOk());
        Map<String, Object> app = jdbc.queryForMap(
                "select id, mode, profile_id from applications where job_id = ?", unverifiedJob);
        assertThat(app.get("profile_id")).isEqualTo(owner);
        assertThat(app.get("mode")).isEqualTo("MANUAL");
        assertThat(ackEvents((UUID) app.get("id"))).singleElement()
                .satisfies(e -> assertThat(String.valueOf(e.get("payload"))).contains("REVIEW_APPROVE"));

        // The other candidate's own attempt on the same job still needs their own acknowledgement.
        assertThat(pipeline.createApplicationFromMatch(other, unverifiedJob).status())
                .isEqualTo(ApplicationPipelineService.SPONSORSHIP_ACK_REQUIRED);
    }
}
