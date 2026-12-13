package com.personal.jobagent.jobs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.application.ApplicationDecisionService;
import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.discovery.JobDiscoveryService;
import com.personal.jobagent.notifications.NotificationService;
import com.personal.jobagent.preferences.PreferenceSetRepository;
import com.personal.jobagent.profile.ProfileRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Stage 3 MATCH through real persistence: the FIND-to-MATCH salary handoff (period and currency), the posting's
 * lifecycle and destination at manual application, parity between the stored score and the stored explanation,
 * and the READY-profile precondition for automatic decisions.
 */
@SpringBootTest(properties = {
        "spring.flyway.placeholders.remove_seed_dev_account=false",
        "app.discovery.scheduler-enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers
@DisplayName("Stage 3 MATCH: handoffs, salary comparability and explanation parity end to end")
class Stage3MatchHandoffIT {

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
    @Autowired private ApplicationDecisionService decisions;
    @Autowired private ProfileRepository profiles;
    @Autowired private PreferenceSetRepository preferenceSets;
    @Autowired private MockMvc mockMvc;

    @MockBean private NotificationService notifications;

    /** An unrestricted candidate created through the real profile path, with a confirmed Java skill. */
    private UUID candidate(String label) {
        UUID user = UuidV7.generate();
        jdbc.update("insert into users (id, email, password_hash, display_name, auth_provider) values (?, ?, null, 'C', 'FIREBASE')",
                user, label + "-" + user + "@stage3.test");
        UUID profile = profiles.createProfile(user, "Backend Engineer", null, null,
                Map.of("visaStatus", "SETTLED_OR_CITIZEN", "rightToWork", true), null, null, null);
        jdbc.update("insert into skills (id, profile_id, name, mastery) values (?, ?, 'Java', 4)", UuidV7.generate(), profile);
        return profile;
    }

    private RequestPostProcessor as(UUID profile) {
        UUID user = jdbc.queryForObject("select user_id from profiles where id = ?", UUID.class, profile);
        String email = jdbc.queryForObject("select email::text from users where id = ?", String.class, user);
        var principal = new com.personal.jobagent.security.AppUserDetails(
                new com.personal.jobagent.security.UserRecord(user, email, null, "C", null, "FIREBASE"));
        return authentication(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    private UUID source() {
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy, enabled)
                values (?, 'GREENHOUSE', 'stage3-it', 'Stage 3 IT', '{}'::jsonb, 'DISCOVERY_ONLY', true)
                on conflict (kind, org_identifier) do update set enabled = true
                """, UuidV7.generate());
        return jdbc.queryForObject("select id from job_sources where kind = 'GREENHOUSE' and org_identifier = 'stage3-it'", UUID.class);
    }

    /** A job ingested by the real discovery service, with the provider's own pay period text. */
    private UUID job(String externalId, Number salaryMax, String currency, String period, String applicationUrl) {
        return discovery.ingestJob(new JobDiscoveryService.IngestJobCommand(
                source(), externalId, null, "Stage Three Ltd", "Backend Engineer",
                "London, UK", "London", "GB", "HYBRID", "FULL_TIME", "SENIOR",
                null, salaryMax, currency, "Java services.", List.of("Java", "Kafka"),
                applicationUrl, "https://jobs.stage3.example/" + externalId, Instant.now(), period, null)).jobId();
    }

    private void salaryFloor(UUID profile, long min) {
        jdbc.update("update preference_sets set salary_min_gbp = ? where profile_id = ? and is_active", min, profile);
    }

    private Map<String, Object> stored(UUID profile, UUID job) {
        return jdbc.queryForMap("select score, recommendation, breakdown::text as breakdown from job_matches where profile_id = ? and job_id = ?",
                profile, job);
    }

    @Test
    void findsPayPeriodAndCurrencyReachMatchAndAreComparedOnlyWhenComparable() {
        UUID profile = candidate("salary");
        salaryFloor(profile, 60000);
        var prefs = preferenceSets.findActiveByProfileId(profile).orElseThrow();

        // Lever-style "per-month" text: £4,500 a month is £54,000 a year, below £60,000.
        UUID monthly = job("monthly", 4500, "GBP", "per-month-salary", "https://jobs.stage3.example/apply/monthly");
        assertThat(matches.evaluateMatch(monthly, profile, prefs).recommendation()).isEqualTo("FILTERED_OUT");
        assertThat(String.valueOf(stored(profile, monthly).get("breakdown"))).contains("54000 GBP a year");

        // USD and hourly pay are not converted: not compared (lenient), stated as such, never silently passed as
        // a salary match.
        for (UUID uncomparable : List.of(
                job("usd", 300000, "USD", "YEAR", "https://jobs.stage3.example/apply/usd"),
                job("hourly", 25, "GBP", "per-hour-wage", "https://jobs.stage3.example/apply/hourly"))) {
            assertThat(matches.evaluateMatch(uncomparable, profile, prefs).recommendation()).isNotEqualTo("FILTERED_OUT");
            assertThat(String.valueOf(stored(profile, uncomparable).get("breakdown"))).contains("Salary was not scored");
        }

        // An annual GBP salary at the floor is compared and passes.
        UUID annual = job("annual", 65000, "GBP", "per-year-salary", "https://jobs.stage3.example/apply/annual");
        var scored = matches.evaluateMatch(annual, profile, prefs);
        assertThat(scored.recommendation()).isNotEqualTo("FILTERED_OUT");
        assertThat(scored.factor("salary")).isEqualTo(1.0);
    }

    @Test
    void theStoredExplanationRecomputesToTheStoredScore() throws Exception {
        UUID profile = candidate("parity");
        salaryFloor(profile, 50000);
        UUID annual = job("parity", 70000, "GBP", "YEAR", "https://jobs.stage3.example/apply/parity");
        matches.evaluateMatch(annual, profile, preferenceSets.findActiveByProfileId(profile).orElseThrow());

        Map<String, Object> row = stored(profile, annual);
        JsonNode breakdown = new ObjectMapper().readTree(String.valueOf(row.get("breakdown")));
        double weighted = 0;
        double total = 0;
        for (JsonNode f : breakdown.get("factors")) {
            if (f.get("applied").asBoolean() && f.get("weight").asInt() > 0) {
                weighted += f.get("weight").asInt() * f.get("value").asDouble();
                total += f.get("weight").asInt();
            }
        }
        int recomputed = (int) Math.round(weighted / total * 100);
        assertThat(recomputed).isEqualTo(((Number) row.get("score")).intValue());
        assertThat(breakdown.get("score").asInt()).isEqualTo(recomputed);
        // Skill credit is only for the confirmed Java skill: 1 of the 2 listed skills.
        assertThat(breakdown.get("matched_skills").toString()).isEqualTo("[\"Java\"]");
        assertThat(breakdown.get("missing_skills").toString()).isEqualTo("[\"Kafka\"]");
    }

    @Test
    void manualApplicationRefusesRemovedArchivedStaleAndDestinationlessPostingsWithTheirReasons() throws Exception {
        UUID profile = candidate("lifecycle");
        UUID removed = job("removed", null, null, null, "https://jobs.stage3.example/apply/removed");
        jdbc.update("update jobs set deleted_at = now() where id = ?", removed);
        UUID archived = job("archived", null, null, null, "https://jobs.stage3.example/apply/archived");
        jdbc.update("update jobs set status = 'ARCHIVED' where id = ?", archived);
        UUID stale = job("stale", null, null, null, "https://jobs.stage3.example/apply/stale");
        jdbc.update("update jobs set last_seen_at = now() - interval '45 days' where id = ?", stale);
        UUID noUrl = job("no-url", null, null, null, null);
        UUID badUrl = job("bad-url", null, null, null, "javascript:alert(1)");

        for (var c : List.of(
                Map.entry(removed, "has been removed"), Map.entry(archived, "has been archived"),
                Map.entry(stale, "has not been seen for 30+ days"), Map.entry(noUrl, "no valid application URL"),
                Map.entry(badUrl, "no valid application URL"))) {
            mockMvc.perform(post("/api/v1/jobs/" + c.getKey() + "/apply").with(csrf()).with(as(profile)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("EXCLUDED"))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString(c.getValue())));
        }
        assertThat(jdbc.queryForObject("select count(*) from applications where profile_id = ?", Integer.class, profile)).isZero();

        // A live posting with a real destination is applied to normally (and only once).
        UUID live = job("live", null, null, null, "https://jobs.stage3.example/apply/live");
        mockMvc.perform(post("/api/v1/jobs/" + live + "/apply").with(csrf()).with(as(profile))).andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/jobs/" + live + "/apply").with(csrf()).with(as(profile))).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select count(*) from applications where profile_id = ?", Integer.class, profile)).isEqualTo(1);
    }

    @Test
    void anIncompleteProfileIsNeverAutoAppliedAndAnotherCandidatesMatchIsUntouched() {
        UUID incomplete = candidate("incomplete");
        UUID other = candidate("other");
        jdbc.update("update profiles set setup_status = 'INCOMPLETE' where id = ?", incomplete);
        jdbc.update("update preference_sets set application_mode = 'ASSISTED' where profile_id = ?", incomplete);
        UUID live = job("ready-gate", null, null, null, "https://jobs.stage3.example/apply/ready");

        var decision = decisions.decide(incomplete, live, 99, "APPLY");
        assertThat(decision.decision()).isEqualTo("NEEDS_REVIEW");
        assertThat(decision.reason()).isEqualTo(ApplicationDecisionService.PROFILE_INCOMPLETE_REASON);

        // Matching one candidate writes only that candidate's row.
        matches.evaluateMatch(live, incomplete, preferenceSets.findActiveByProfileId(incomplete).orElseThrow());
        assertThat(jdbc.queryForObject("select count(*) from job_matches where job_id = ? and profile_id = ?",
                Integer.class, live, other)).isZero();
    }
}
