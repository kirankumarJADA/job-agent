package com.personal.jobagent.jobs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.common.AutomationMetrics;
import com.personal.jobagent.jobs.rerank.MultiStageReranker;
import com.personal.jobagent.jobs.rerank.RerankResult;
import com.personal.jobagent.jobs.rerank.ScoreFactor;
import com.personal.jobagent.llm.ModelRouter;
import com.personal.jobagent.notifications.NotificationService;
import com.personal.jobagent.preferences.PreferenceSetRecord;
import com.personal.jobagent.profile.ProfileRepository;
import com.personal.jobagent.profile.SkillRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Stage 3 MATCH acceptance: salary comparability, posting lifecycle and destination, scoring determinism,
 * missing-input behaviour, and parity between the stored score and the stored explanation.
 */
class Stage3MatchAcceptanceTest {

    private static final UUID PROFILE = UUID.randomUUID();
    private static final UUID JOB = UUID.randomUUID();

    private static JobRecord job(BigDecimal min, BigDecimal max, String currency, String period) {
        return new JobRecord(JOB, UUID.randomUUID(), "ext", null, "Acme", "Backend Engineer",
                "London, UK", "London", "UK", "HYBRID", "FULL_TIME", "SENIOR", min, max, currency,
                "Java services", List.of("Java", "Kafka"), "https://jobs.acme.example/apply/1",
                "https://jobs.acme.example/1", Instant.now(), "DISCOVERED").withSalaryPeriod(period);
    }

    private static PreferenceSetRecord salaryFloor(long min) {
        return new PreferenceSetRecord(UUID.randomUUID(), PROFILE, List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), min, "SHOW_ALL", List.of(), List.of(), "ASSISTED",
                Map.of(), Map.of(), true);
    }

    private static List<String> criteria(HardFilterResult r) {
        return r.reasons().stream().map(HardFilterResult.FilterReason::criterion).toList();
    }

    // ── Salary: amount, currency and pay period ─────────────────────────────

    @Nested
    class Salary {
        private final HardFilterService filters = new HardFilterService(mock(JdbcTemplate.class));

        @ParameterizedTest
        @CsvSource({"YEAR,ANNUAL", "per-year-salary,ANNUAL", "Annual,ANNUAL", "per annum,ANNUAL",
                "MONTH,MONTHLY", "monthly,MONTHLY", "per-hour-wage,HOURLY", "HOUR,HOURLY", "daily,DAILY",
                "WEEK,WEEKLY", "fortnightly,UNRECOGNISED"})
        void payPeriodsAreRecognisedWithoutGuessing(String raw, SalaryComparison.Period expected) {
            assertThat(SalaryComparison.period(raw)).isEqualTo(expected);
        }

        @Test
        void anAnnualGbpSalaryBelowTheMinimumIsAHardRejectInEveryMode() {
            JobRecord low = job(null, BigDecimal.valueOf(45000), "GBP", "YEAR");
            assertThat(criteria(filters.evaluate(low, salaryFloor(60000)))).containsExactly("SALARY_MIN");
            assertThat(criteria(filters.evaluateStrict(low, salaryFloor(60000)))).contains("SALARY_MIN");
            assertThat(HardFilterService.matchesSalary(low, 60000L)).isFalse();
        }

        @Test
        void aMonthlyGbpSalaryIsComparedAsTwelveMonths() {
            // £4,500 a month = £54,000 a year: below £60,000. £5,500 a month = £66,000: above.
            JobRecord below = job(null, BigDecimal.valueOf(4500), "GBP", "monthly");
            JobRecord above = job(null, BigDecimal.valueOf(5500), "GBP", "monthly");
            var rejected = filters.evaluate(below, salaryFloor(60000));
            assertThat(criteria(rejected)).containsExactly("SALARY_MIN");
            assertThat(rejected.reasons().get(0).actual()).isEqualTo("54000 GBP a year");
            assertThat(filters.evaluate(above, salaryFloor(60000)).passed()).isTrue();
        }

        @Test
        void hourlyAndForeignCurrencyPayIsNeverConvertedLenientPassesStrictRefuses() {
            // £30/hour would wrongly fail a £60,000 floor if compared raw; USD 200,000 would wrongly pass.
            for (JobRecord uncomparable : List.of(
                    job(null, BigDecimal.valueOf(30), "GBP", "HOUR"),
                    job(null, BigDecimal.valueOf(20000), "USD", "YEAR"),
                    job(null, BigDecimal.valueOf(200000), "USD", "YEAR"))) {
                assertThat(filters.evaluate(uncomparable, salaryFloor(60000)).passed()).isTrue();
                var strict = filters.evaluateStrict(uncomparable, salaryFloor(60000));
                assertThat(criteria(strict)).contains("SALARY_MIN");
                assertThat(strict.reasons()).anySatisfy(r -> assertThat(r.actual()).isEqualTo("not comparable"));
            }
        }

        @Test
        void aMissingCurrencyOrPeriodIsUnknownNotAssumedAnnualGbp() {
            for (JobRecord unknown : List.of(
                    job(null, BigDecimal.valueOf(20000), null, "YEAR"),
                    job(null, BigDecimal.valueOf(20000), "GBP", null))) {
                assertThat(SalaryComparison.of(unknown).state()).isEqualTo(SalaryComparison.State.UNKNOWN);
                assertThat(filters.evaluate(unknown, salaryFloor(60000)).passed()).isTrue();
                assertThat(criteria(filters.evaluateStrict(unknown, salaryFloor(60000)))).contains("SALARY_MIN");
            }
        }

        @Test
        void noSalaryFloorMeansNoSalaryConstraint() {
            JobRecord any = job(null, BigDecimal.valueOf(10), "USD", "HOUR");
            assertThat(HardFilterService.matchesSalary(any, null)).isTrue();
            assertThat(filters.evaluate(any, salaryFloor(0)).passed()).isTrue();
        }
    }

    // ── Posting lifecycle and application destination ───────────────────────

    @Nested
    class LifecycleAndDestination {
        private final HardFilterService filters = new HardFilterService(mock(JdbcTemplate.class));
        private final JobRecord live = job(null, null, null, null).withLifecycle(Instant.now(), null);

        @Test
        void removedArchivedAndStalePostingsAreNeverEligible() {
            JobRecord removed = live.withLifecycle(Instant.now(), Instant.now());
            JobRecord stale = live.withLifecycle(Instant.now().minus(Duration.ofDays(31)), null);
            JobRecord archived = new JobRecord(live.id(), live.sourceId(), live.externalId(), null, "Acme", live.title(),
                    live.locationRaw(), live.city(), live.country(), live.remoteType(), live.employmentType(),
                    live.experienceLevel(), null, null, null, live.descriptionText(), live.skillsExtracted(),
                    live.applicationUrl(), live.canonicalUrl(), live.postedAt(), "ARCHIVED");
            for (JobRecord dead : List.of(removed, stale, archived)) {
                assertThat(criteria(filters.evaluate(dead, null, PROFILE))).containsExactly("JOB_VALIDITY");
                assertThat(criteria(filters.evaluateForApplication(dead, salaryFloor(0), PROFILE))).contains("JOB_VALIDITY");
            }
            assertThat(filters.evaluate(live, null, PROFILE).passed()).isTrue();
        }

        @Test
        void anApplicationNeedsAnHttpDestinationButBrowsingDoesNot() {
            for (String url : new String[]{null, "", "javascript:alert(1)", "ftp://files.example/x", "not a url"}) {
                JobRecord noDestination = new JobRecord(JOB, UUID.randomUUID(), "e", null, "Acme", "Engineer", "London",
                        "London", "UK", "HYBRID", "FULL_TIME", "MID", null, null, null, "d", List.of(), url, null,
                        Instant.now(), "DISCOVERED");
                assertThat(filters.evaluate(noDestination, null, PROFILE).passed()).as(url).isTrue();
                assertThat(criteria(filters.evaluateForApplication(noDestination, null, PROFILE))).as(url)
                        .containsExactly("DESTINATION");
            }
            assertThat(filters.evaluateForApplication(live, null, PROFILE).passed()).isTrue();
        }
    }

    // ── One scoring model: determinism, missing inputs, parity ───────────────

    @Nested
    class Scoring {
        private ProfileRepository profiles;
        private JdbcTemplate jdbc;
        private MultiStageReranker reranker;

        @BeforeEach
        void setUp() {
            profiles = mock(ProfileRepository.class);
            jdbc = mock(JdbcTemplate.class);
            reranker = new MultiStageReranker(profiles, new SemanticSkillMatcher(mock(JdbcTemplate.class), mock(ModelRouter.class)), jdbc);
            when(profiles.findConfirmedSkills(PROFILE)).thenReturn(List.of(
                    new SkillRecord(UUID.randomUUID(), PROFILE, "Java", "CORE", 4, null, null)));
        }

        private EffectiveMatchingCriteria criteria(List<String> titles, List<String> levels, Long salaryMin) {
            return new EffectiveMatchingCriteria(PROFILE, titles, List.of(), List.of(), List.of("UK"), List.of(),
                    levels, salaryMin, "SHOW_ALL", List.of(), List.of(), Map.of());
        }

        @Test
        void theScoreIsDeterministicAndIsExactlyTheDocumentedFormulaOverTheReturnedFactors() {
            JobRecord j = job(null, BigDecimal.valueOf(70000), "GBP", "YEAR");
            EffectiveMatchingCriteria c = criteria(List.of("Backend Engineer"), List.of("SENIOR"), 60000L);

            RerankResult first = reranker.rerank(j, PROFILE, c);
            RerankResult second = reranker.rerank(j, PROFILE, c);

            assertThat(second.factors()).isEqualTo(first.factors());
            assertThat(second.overallScore()).isEqualTo(first.overallScore());
            assertThat(first.overallScore()).isEqualTo(ScoreFactor.overall(first.factors()));
            // skill 0.5 (w30) + title 1.0 (w25) + experience 1.0 (w15) + salary 1.0 (w10) = 65/80 -> 81.
            assertThat(first.overallScore()).isEqualTo(81);
        }

        @Test
        void missingInputsAreLeftOutRatherThanScoredAndUnstatedSeniorityIsNeverAssumed() {
            JobRecord plainTitle = new JobRecord(JOB, UUID.randomUUID(), "e", null, "Acme", "Software Engineer",
                    "London", "London", "UK", "HYBRID", "FULL_TIME", null, null, null, null, "d", List.of("Java"),
                    "https://jobs.acme.example/a", null, Instant.now(), "DISCOVERED");

            RerankResult r = reranker.rerank(plainTitle, PROFILE, criteria(List.of(), List.of("SENIOR"), 60000L));

            assertThat(r.factorScore("experience")).isNull();   // no seniority word, no explicit level
            assertThat(r.factorScore("salary")).isNull();       // no salary on the posting
            assertThat(r.factorScore("location")).isNull();     // a hard requirement, never scored twice
            assertThat(r.factors()).filteredOn(f -> !f.applied()).allSatisfy(f -> assertThat(f.basis()).isNotBlank());
            // Only skills apply (1 of 1 matched): 100.
            assertThat(r.overallScore()).isEqualTo(100);
        }

        @Test
        void skillCreditComesOnlyFromConfirmedSkillsAndEverySynonymMatchIsDisclosed() throws Exception {
            when(profiles.findConfirmedSkills(PROFILE)).thenReturn(List.of(
                    new SkillRecord(UUID.randomUUID(), PROFILE, "React", "CORE", 4, null, null),
                    new SkillRecord(UUID.randomUUID(), PROFILE, "Java", "CORE", 4, null, null)));
            JobRecord j = new JobRecord(JOB, UUID.randomUUID(), "e", null, "Acme", "Frontend Engineer", "London",
                    "London", "UK", "HYBRID", "FULL_TIME", null, null, null, null, "d", List.of("ReactJS", "Kotlin"),
                    "https://jobs.acme.example/a", null, Instant.now(), "DISCOVERED");

            RerankResult r = reranker.rerank(j, PROFILE, criteria(List.of(), List.of(), null));

            // Kotlin is "like Java" but is NOT on the profile: no credit, listed as missing, never shown as matched.
            assertThat(r.factorScore("skill")).isEqualTo(0.5);
            assertThat(r.missingSkills()).containsExactly("Kotlin");
            assertThat(r.matchedSkills()).containsExactly("React");
            assertThat(r.skillEvidence()).containsExactly(
                    new RerankResult.SkillEvidence("ReactJS", "React", SemanticSkillMatcher.SYNONYM));
            String basis = r.factors().stream().filter(f -> f.key().equals("skill")).findFirst().orElseThrow().basis();
            assertThat(basis).contains("(0 by the same name, 1 via Robin's curated synonym list)")
                    .contains(MultiStageReranker.AI_SIMILARITY_NOTE);
            assertThat(r.highlights()).anySatisfy(h -> assertThat(h).contains("ReactJS = your React, curated synonym"));
            assertThat(String.join(" ", r.highlights())).doesNotContain("Kotlin");
            // Only confirmed skills are read, and nothing is ever written to the profile.
            verify(profiles).findConfirmedSkills(PROFILE);
            org.mockito.Mockito.verifyNoMoreInteractions(profiles);

            // The same evidence is stored in the candidate-visible breakdown.
            JobRepository jobs = mock(JobRepository.class);
            PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
            when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
            when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
            when(jobs.findById(JOB)).thenReturn(Optional.of(j));
            new JobMatchService(jobs, new SemanticSkillMatcher(mock(JdbcTemplate.class), mock(ModelRouter.class)),
                    profiles, jdbc, mock(NotificationService.class), tm,
                    new AutomationMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()), new ObjectMapper())
                    .evaluateMatch(JOB, PROFILE, (PreferenceSetRecord) null);
            ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
            verify(jdbc).update(contains("insert into job_matches"), eq(PROFILE), eq(JOB), any(Integer.class),
                    any(String.class), stored.capture());
            JsonNode b = new ObjectMapper().readTree(stored.getValue());
            assertThat(b.get("skill_matches").toString())
                    .isEqualTo("[{\"posting_skill\":\"ReactJS\",\"confirmed_skill\":\"React\",\"how\":\"SYNONYM\"}]");
            assertThat(b.get("skill_matching").asText()).contains("Only skills you have confirmed on your profile count")
                    .contains(MultiStageReranker.AI_SIMILARITY_NOTE);
            assertThat(b.get("missing_skills").toString()).isEqualTo("[\"Kotlin\"]");
        }

        @Test
        void repeatedEvaluationsGiveIdenticalScoresAndExplanations() {
            when(profiles.findConfirmedSkills(PROFILE)).thenReturn(List.of(
                    new SkillRecord(UUID.randomUUID(), PROFILE, "Postgres", "CORE", 4, null, null),
                    new SkillRecord(UUID.randomUUID(), PROFILE, "PostgreSQL", "CORE", 4, null, null),
                    new SkillRecord(UUID.randomUUID(), PROFILE, "Kubernetes", "CORE", 4, null, null)));
            JobRecord j = new JobRecord(JOB, UUID.randomUUID(), "e", null, "Acme", "Platform Engineer", "London",
                    "London", "UK", "HYBRID", "FULL_TIME", "SENIOR", null, BigDecimal.valueOf(90000), "GBP", "d",
                    List.of("PostgreSQL", "K8s", "Terraform"), "https://jobs.acme.example/b", null, Instant.now(),
                    "DISCOVERED").withSalaryPeriod("YEAR");
            EffectiveMatchingCriteria c = criteria(List.of("Platform Engineer"), List.of("SENIOR"), 70000L);

            RerankResult first = reranker.rerank(j, PROFILE, c);
            for (int i = 0; i < 10; i++) {
                RerankResult again = reranker.rerank(j, PROFILE, c);
                assertThat(again.overallScore()).isEqualTo(first.overallScore());
                assertThat(again.factors()).isEqualTo(first.factors());
                assertThat(again.skillEvidence()).isEqualTo(first.skillEvidence());
                assertThat(again.narrativeWhy()).isEqualTo(first.narrativeWhy());
            }
        }

        @Test
        void theStoredExplanationRecomputesToTheStoredScore() throws Exception {
            JobRepository jobs = mock(JobRepository.class);
            PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
            when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
            when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
            JobMatchService service = new JobMatchService(jobs, new SemanticSkillMatcher(mock(JdbcTemplate.class), mock(ModelRouter.class)),
                    profiles, jdbc, mock(NotificationService.class), tm,
                    new AutomationMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()), new ObjectMapper());
            when(jobs.findById(JOB)).thenReturn(Optional.of(job(null, BigDecimal.valueOf(70000), "GBP", "YEAR")));
            PreferenceSetRecord prefs = new PreferenceSetRecord(UUID.randomUUID(), PROFILE, List.of("Backend Engineer"),
                    List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of("SENIOR", "LEAD"), 60000L,
                    "SHOW_ALL", List.of(), List.of(), "ASSISTED",
                    Map.of("skill", 30, "experience", 15, "visa", 20, "location", 10, "salary", 10, "career", 10, "difficulty", 5),
                    Map.of(), true);

            var result = service.evaluateMatch(JOB, PROFILE, prefs);

            ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
            verify(jdbc).update(contains("insert into job_matches"), eq(PROFILE), eq(JOB), eq(result.overall()),
                    eq(result.recommendation()), stored.capture());
            JsonNode breakdown = new ObjectMapper().readTree(stored.getValue());
            double weighted = 0;
            double total = 0;
            for (JsonNode f : breakdown.get("factors")) {
                if (f.get("applied").asBoolean() && f.get("weight").asInt() > 0) {
                    weighted += f.get("weight").asInt() * f.get("value").asDouble();
                    total += f.get("weight").asInt();
                    // Every applied factor's displayed percentage is its exact value, rounded.
                    assertThat(f.get("score").asLong()).isEqualTo(Math.round(f.get("value").asDouble() * 100));
                } else {
                    assertThat(f.get("score").isNull()).isTrue();
                }
            }
            assertThat((int) Math.round(weighted / total * 100)).isEqualTo(result.overall());
            assertThat(breakdown.get("score").asInt()).isEqualTo(result.overall());
            // skill 0.5 (w30) + title 1.0 (w25) + experience 1.0 (w15) + salary 1.0 (w10) = 65/80 -> 81.
            assertThat(result.overall()).isEqualTo(81);
            // The flat percentages agree with the factors.
            assertThat(breakdown.get("salary_fit").asInt()).isEqualTo(
                    (int) Math.round(result.factor("salary") * 100));
            assertThat(breakdown.has("remote_fit")).isFalse();
            assertThat(breakdown.get("why").asText()).startsWith("Scored " + result.overall() + "/100");
        }
    }
}
