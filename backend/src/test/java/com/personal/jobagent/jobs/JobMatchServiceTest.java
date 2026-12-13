package com.personal.jobagent.jobs;

import com.personal.jobagent.common.AutomationMetrics;
import com.personal.jobagent.notifications.NotificationEvents;
import com.personal.jobagent.notifications.NotificationService;
import com.personal.jobagent.preferences.PreferenceSetRecord;
import com.personal.jobagent.profile.ProfileRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.personal.jobagent.jobs.rerank.MultiStageReranker;
import com.personal.jobagent.jobs.rerank.RerankResult;
import com.personal.jobagent.llm.ModelRouter;

/**
 * Decision transparency: the recommendation thresholds are unchanged and the
 * scoring is untouched — what this locks in is that every decision persists
 * an honest, deterministic explanation of WHY, including neutral and missing
 * inputs, and that replays stay idempotent.
 */
class JobMatchServiceTest {

    private static final UUID JOB = UUID.randomUUID();
    private static final UUID PROFILE = UUID.randomUUID();

    private final JobRepository jobRepository = mock(JobRepository.class);
    private final ProfileRepository profileRepository = mock(ProfileRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private JobMatchService service;

    @BeforeEach
    void setUp() {
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        // Use a real SemanticSkillMatcher with mock deps — exact+synonym matching
        // works; LLM path fails gracefully (mock ModelRouter not healthy).
        JdbcTemplate cacheDb = mock(JdbcTemplate.class);
        ModelRouter router = mock(ModelRouter.class);
        SemanticSkillMatcher semanticMatcher = new SemanticSkillMatcher(cacheDb, router);
        service = new JobMatchService(jobRepository, semanticMatcher, profileRepository, jdbc, notifications, tm,
                new AutomationMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                new com.fasterxml.jackson.databind.ObjectMapper());
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
    }

    private JobRecord job(List<String> skills, Integer salaryMax) {
        return new JobRecord(JOB, UUID.randomUUID(), "ext-1", null, "Acme", "Engineer",
                "London", null, null, null, null, null,
                salaryMax == null ? null : BigDecimal.valueOf(salaryMax), salaryMax == null ? null : BigDecimal.valueOf(salaryMax),
                "GBP", "A role.", skills, "https://jobs.example.org/1", "https://jobs.example.org/1",
                Instant.now(), "DISCOVERED").withSalaryPeriod("YEAR");
    }

    private void profileSkills(String... names) {
        when(profileRepository.findConfirmedSkills(PROFILE)).thenReturn(java.util.Arrays.stream(names)
                .map(n -> new com.personal.jobagent.profile.SkillRecord(UUID.randomUUID(), PROFILE, n, "Test", 4, null, null))
                .toList());
    }

    /**
     * A preference set with only a salary floor set — every other
     * candidate-side constraint (experience/visa/location/remote) stays
     * unset, so those categories are excluded from the weighted score
     * (see JobMatchService.CategoryScore) and only skill+salary (the two
     * categories evaluateMatch always treats as applicable) determine
     * `overall` below, under the documented default weights (skill 30,
     * salary 10 of a 40-point applicable total).
     */
    private static PreferenceSetRecord preferencesWithSalaryMin(Long salaryMinGbp) {
        return new PreferenceSetRecord(UUID.randomUUID(), PROFILE, null, null, null, null, null, null, null, null,
                salaryMinGbp, null, null, null, null, null, null, true);
    }

    @Test
    void highMatchExplainsWhyAndDefersToTheDecisionRulesWithoutClaimingAnApplication() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java", "Spring"), 60000)));
        profileSkills("Java", "Spring");

        JobMatchService.MatchResult result = service.evaluateMatch(JOB, PROFILE, preferencesWithSalaryMin(50000L));

        assertThat(result.recommendation()).isEqualTo("APPLY");
        // Only skill (weight 30) and salary (weight 10) are applicable here
        // (no experience/visa/location preference set) — both score 1.0, so
        // the weighted average over just those two is 100.
        assertThat(result.overall()).isEqualTo(100);
        ArgumentCaptor<String> breakdown = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("job_matches"), eq(PROFILE), eq(JOB), eq(100),
                eq("APPLY"), breakdown.capture());
        assertThat(breakdown.getValue())
                .contains("\"matched_skills\":[\"Java\",\"Spring\"]")
                .contains("\"missing_skills\":[]")
                .contains("\"highlights\":")
                .contains("Matched 2 of the 2 skills the posting lists, using only skills confirmed on your profile")
                .contains("against your minimum of £50000")
                // Since Phase 5 the decision engine (mode + approval rules) decides
                // what happens next; the match record must not claim an
                // application exists or was submitted.
                .contains("passed to your application decision rules")
                .contains("A match alone never submits an application.")
                .doesNotContain("was created automatically");
        verify(notifications).emit(any(NotificationService.NotificationCommand.class));
    }

    @Test
    void reviewMatchIsExplainedAsAHumanDecision() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java", "Spring"), 60000)));
        profileSkills("Java");

        JobMatchService.MatchResult result = service.evaluateMatch(JOB, PROFILE, preferencesWithSalaryMin(50000L));

        assertThat(result.recommendation()).isEqualTo("REVIEW");
        // skill=0.5 (1 of 2 matched, weight 30) + salary=1.0 (weight 10):
        // (30*0.5 + 10*1.0) / 40 * 100 = 62.5 -> 63.
        assertThat(result.overall()).isEqualTo(63);
        ArgumentCaptor<String> breakdown = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("job_matches"), eq(PROFILE), eq(JOB), eq(63),
                eq("REVIEW"), breakdown.capture());
        assertThat(breakdown.getValue())
                .contains("Matched 1 of the 2 skills the posting lists")
                .contains("\"missing_skills\":[\"Spring\"]")
                .contains("\"concerns\":")
                .contains("below the APPLY threshold of 70")
                .contains("you decide from here");
        verify(notifications, never()).emit(any(NotificationService.NotificationCommand.class));
    }

    @Test
    void aRejectionExplainsThatNothingWasCreated() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Go", "Rust"), 60000)));
        profileSkills("Java", "Spring");

        JobMatchService.MatchResult result = service.evaluateMatch(JOB, PROFILE, preferencesWithSalaryMin(50000L));

        assertThat(result.recommendation()).isEqualTo("SKIP");
        // skill=0 (weight 30) + salary=1.0 (weight 10): (30*0 + 10*1.0) / 40 * 100 = 25.
        ArgumentCaptor<String> breakdown = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("job_matches"), eq(PROFILE), eq(JOB), eq(25),
                eq("SKIP"), breakdown.capture());
        assertThat(breakdown.getValue())
                .contains("Matched 0 of the 2 skills the posting lists")
                .contains("no application was created");
        verify(notifications, never()).emit(any(NotificationService.NotificationCommand.class));
    }

    @Test
    void missingCandidateInformationIsExplainedHonestly() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java", "Spring"), null)));
        profileSkills(); // profile with no skills at all

        JobMatchService.MatchResult result = service.evaluateMatch(JOB, PROFILE, null);

        assertThat(result.recommendation()).isEqualTo("SKIP");
        // Only skill applies (weight 30) and the candidate has no confirmed skills: 0. Salary is NOT scored
        // neutral when nothing is known; it is left out of the score entirely.
        assertThat(result.overall()).isEqualTo(0);
        assertThat(result.factor("salary")).isNull();
        ArgumentCaptor<String> breakdown = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("job_matches"), eq(PROFILE), eq(JOB), eq(0),
                eq("SKIP"), breakdown.capture());
        assertThat(breakdown.getValue())
                .contains("Your profile has no confirmed skills yet")
                .contains("You have not set a minimum salary, so salary was not scored")
                .contains("You have not set a location or workplace preference");
    }

    @Test
    void aJobWithNoSkillsAndNoSalaryHasNoEvidenceSoItScoresTheNeutral50WithEveryReasonStated() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of(), null)));
        profileSkills("Java");

        JobMatchService.MatchResult result = service.evaluateMatch(JOB, PROFILE, preferencesWithSalaryMin(50000L));

        // Nothing to score on either side: no factor applies, so the score is the documented no-evidence 50.
        assertThat(result.factor("skill")).isNull();
        assertThat(result.factor("salary")).isNull();
        assertThat(result.overall()).isEqualTo(com.personal.jobagent.jobs.rerank.ScoreFactor.NO_EVIDENCE_SCORE);
        ArgumentCaptor<String> breakdown = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("job_matches"), eq(PROFILE), eq(JOB), any(Object.class),
                any(String.class), breakdown.capture());
        assertThat(breakdown.getValue())
                .contains("The posting lists no skills, so skills were not scored.")
                .contains("Salary was not scored: the posting states no salary.")
                .contains("No factor had evidence to score");
    }

    /**
     * The persisted breakdown is built as a real {@code Map} and serialised
     * through Jackson (not hand-rolled JSON string concatenation that only
     * ever escaped a literal {@code "}) — a candidate-entered skill name
     * containing a backslash or an embedded quote must still produce valid,
     * round-trippable JSON rather than a malformed {@code ::jsonb} value the
     * database would reject.
     */
    @Test
    void aSkillNameWithJsonSignificantCharactersStillProducesValidJson() throws Exception {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("C\\C++", "Say \"hi\""), 60000)));
        profileSkills("C\\C++", "Say \"hi\"");

        service.evaluateMatch(JOB, PROFILE, preferencesWithSalaryMin(50000L));

        ArgumentCaptor<String> breakdown = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("job_matches"), eq(PROFILE), eq(JOB), any(Object.class),
                any(String.class), breakdown.capture());
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        Map<?, ?> parsed = mapper.readValue(breakdown.getValue(), Map.class);
        @SuppressWarnings("unchecked")
        List<String> matchedSkills = (List<String>) parsed.get("matched_skills");
        assertThat(matchedSkills).containsExactlyInAnyOrder("C\\C++", "Say \"hi\"");
    }

    @Test
    void repeatedIngestionUpsertsTheSameDecisionWithoutSideEffects() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java", "Spring"), 60000)));
        profileSkills("Java", "Spring");

        service.evaluateMatch(JOB, PROFILE, preferencesWithSalaryMin(50000L));
        service.evaluateMatch(JOB, PROFILE, preferencesWithSalaryMin(50000L));

        // Both evaluations target the same (profile, job) row via the
        // on-conflict upsert — never a second row, never a second application.
        verify(jdbc, org.mockito.Mockito.times(2))
                .update(contains("on conflict (profile_id, job_id)"), eq(PROFILE), eq(JOB),
                        eq(100), eq("APPLY"), any(String.class));
    }

    // ── Robin x Tsenta continuation: the 7-category scoringWeights contract ──

    private static JobRecord jobWithLevelAndLocation(String experienceLevel, String city, List<String> skills) {
        return new JobRecord(JOB, UUID.randomUUID(), "ext-1", null, "Acme", "Engineer",
                city, city, null, null, null, experienceLevel,
                BigDecimal.valueOf(60000), BigDecimal.valueOf(60000), "GBP", "A role.", skills,
                "https://jobs.example.org/1", "https://jobs.example.org/1", Instant.now(), "DISCOVERED").withSalaryPeriod("YEAR");
    }

    private static PreferenceSetRecord preferences(List<String> experienceLevels, List<String> locationsAllowed,
                                                    String sponsorshipPolicy, Long salaryMinGbp,
                                                    Map<String, Object> scoringWeights) {
        return new PreferenceSetRecord(UUID.randomUUID(), PROFILE, null, null, null, null,
                locationsAllowed, null, null, experienceLevels, salaryMinGbp, sponsorshipPolicy, null, null, null,
                scoringWeights, null, true);
    }

    @Test
    void anExperienceLevelMatchIsWeighedInOnlyWhenTheCandidateConfiguredOne() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(jobWithLevelAndLocation("SENIOR", "London", List.of("Java"))));
        profileSkills("Java");

        var result = service.evaluateMatch(JOB, PROFILE, preferences(List.of("SENIOR"), null, null, 50000L, null));

        // Applicable: skill=1.0 (w30), experience=1.0 (w15), salary=1.0 (w10,
        // job max 60000 >= 50000). (30+15+10)/55*100 = 100.
        assertThat(result.overall()).isEqualTo(100);
        assertThat(result.factor("experience")).isEqualTo(1.0);
    }

    @Test
    void anExperienceLevelTheCandidateExcludedIsFilteredOutBeforeScoring() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(jobWithLevelAndLocation("JUNIOR", "London", List.of("Java"))));
        profileSkills("Java");

        var result = service.evaluateMatch(JOB, PROFILE, preferences(List.of("SENIOR"), null, null, 50000L, null));

        // A declared level outside the candidate's levels is a HardFilterService exclusion. That gate now
        // runs inside evaluateMatch for every entry point, so the job is never scored (it used to score 73
        // here, which only the search-plan path could ever persist).
        assertThat(result.recommendation()).isEqualTo("FILTERED_OUT");
        assertThat(result.overall()).isZero();
        verify(jdbc).update(contains("'FILTERED_OUT'"), eq(PROFILE), eq(JOB), contains("EXPERIENCE_LEVEL"));
        verify(notifications, never()).emit(any());
    }

    @Test
    void experienceCategoryIsExcludedNotNeutralWhenTheCandidateSetNoPreference() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(jobWithLevelAndLocation("JUNIOR", "London", List.of("Java"))));
        profileSkills("Java");

        var result = service.evaluateMatch(JOB, PROFILE, preferences(null, null, null, 50000L, null));

        // Only skill (w30, 1.0) + salary (w10, 1.0) applicable: (30+10)/40*100
        // = 100 — identical to a perfect-everything score. If the job's
        // JUNIOR level had instead been scored neutral (0.5) and included,
        // this would come out lower; it does not, proving exclusion.
        assertThat(result.overall()).isEqualTo(100);
    }

    @Test
    void aMatchingLocationIsAHardRequirementNotScoredTwiceAndAnExcludedLocationIsFilteredOut() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(jobWithLevelAndLocation(null, "London", List.of("Java"))));
        profileSkills("Java");

        var matched = service.evaluateMatch(JOB, PROFILE, preferences(null, List.of("London"), null, 50000L, null));
        var mismatched = service.evaluateMatch(JOB, PROFILE, preferences(null, List.of("Manchester"), null, 50000L, null));

        // matched: the location is a hard requirement the job meets; it is not scored again (that would only
        // inflate every eligible job equally). skill=1.0(30)+salary=1.0(10) -> 100.
        assertThat(matched.factor("location")).isNull();
        assertThat(matched.factors()).anySatisfy(f -> {
            assertThat(f.key()).isEqualTo("location");
            assertThat(f.applied()).isFalse();
            assertThat(f.basis()).contains("hard requirements this job meets");
        });
        assertThat(matched.overall()).isEqualTo(100);
        // A location outside the candidate's allowed locations is a HardFilterService exclusion, now
        // applied before scoring on every entry point (it used to score 80 here).
        assertThat(mismatched.recommendation()).isEqualTo("FILTERED_OUT");
        assertThat(mismatched.overall()).isZero();
        verify(jdbc).update(contains("'FILTERED_OUT'"), eq(PROFILE), eq(JOB), contains("LOCATION"));
    }

    private static final UUID LICENSED_EMPLOYER = UUID.randomUUID();

    /** A job at an employer with a trustworthy, current register licence, so the sponsorship gate lets it through. */
    private JobRecord jobAtLicensedEmployer(List<String> skills, Integer salaryMax) {
        Map<String, Object> row = new java.util.HashMap<>();
        row.put("source", "HOME_OFFICE_REGISTER");
        row.put("licence_indicator", "CONFIRMED");
        row.put("confidence", BigDecimal.valueOf(0.99));
        row.put("valid_as_of", null);
        row.put("fetched_at", java.sql.Timestamp.from(Instant.now()));
        when(jdbc.queryForList(contains("sponsor_records"), eq(LICENSED_EMPLOYER))).thenReturn(List.of(row));
        JobRecord plain = job(skills, salaryMax);
        return new JobRecord(plain.id(), plain.sourceId(), plain.externalId(), LICENSED_EMPLOYER, plain.companyNameRaw(),
                plain.title(), plain.locationRaw(), plain.city(), plain.country(), plain.remoteType(), plain.employmentType(),
                plain.experienceLevel(), plain.salaryMin(), plain.salaryMax(), plain.salaryCurrency(), plain.descriptionText(),
                plain.skillsExtracted(), plain.applicationUrl(), plain.canonicalUrl(), plain.postedAt(), plain.status())
                .withSalaryPeriod(plain.salaryPeriod());
    }

    private String capturedBreakdown() {
        ArgumentCaptor<String> breakdown = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("job_matches"), eq(PROFILE), eq(JOB), any(Integer.class), any(String.class),
                breakdown.capture());
        return breakdown.getValue();
    }

    private void profileEligibility(String json) {
        when(jdbc.queryForList(contains("from profiles"), eq(PROFILE)))
                .thenReturn(List.of(Map.of("work_eligibility", json)));
    }

    @Test
    void aConfirmedRegisterLicenceScoresVisaFitFullyAndAnAiPostingAssessmentNeverMovesIt() {
        JobRecord licensed = jobAtLicensedEmployer(List.of("Java"), 50000);
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(licensed));
        profileSkills("Java");
        // An AI guess about the posting is not employer evidence: it must neither lower nor raise the visa score.
        when(jdbc.queryForList(contains("job_analyses"), eq(JOB)))
                .thenReturn(List.of(Map.of("sponsorship_status", "NOT_AVAILABLE")));

        var result = service.evaluateMatch(JOB, PROFILE, preferences(null, null, "SPONSORSHIP_REQUIRED", 50000L, null));

        // skill=1.0(w30) + visa=1.0(w20) + salary=1.0(w10), total=60 -> 100.
        assertThat(result.overall()).isEqualTo(100);
        assertThat(result.factor("visa")).isEqualTo(1.0);
        verify(jdbc, never()).queryForList(contains("job_analyses"), any(UUID.class));
    }

    @Test
    void aPolicyRequirementIsExplainedWithTheConfirmedEmployerEvidence() {
        JobRecord licensed = jobAtLicensedEmployer(List.of("Java"), 50000);
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(licensed));
        profileSkills("Java");

        service.evaluateMatch(JOB, PROFILE, preferences(null, null, "SPONSORSHIP_REQUIRED", 50000L, null));

        assertThat(capturedBreakdown())
                .contains("Your preferences require visa sponsorship; the employer holds a sponsor licence on the "
                        + "Home Office register")
                .contains("Employer holds a sponsor licence (Home Office register)")
                .doesNotContain("Neither your profile nor your preferences")
                .doesNotContain("from Robin's own per-job assessment");
    }

    @Test
    void aProfileThatRequiresSponsorshipUnderShowAllIsNeverDescribedAsNotRequiringIt() {
        profileEligibility("{\"rightToWork\":false,\"visaStatus\":\"REQUIRES_SPONSORSHIP\"}");
        JobRecord licensed = jobAtLicensedEmployer(List.of("Java"), 50000);
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(licensed));
        profileSkills("Java");

        var result = service.evaluateMatch(JOB, PROFILE, preferences(null, null, "SHOW_ALL", 50000L, null));

        // The visa category is weighed in (the profile requires sponsorship) even though the policy is SHOW_ALL.
        assertThat(result.factor("visa")).isEqualTo(1.0);
        assertThat(capturedBreakdown())
                .contains("Your profile states you require visa sponsorship; the employer holds a sponsor licence")
                .doesNotContain("Neither your profile nor your preferences say you need visa sponsorship")
                .doesNotContain("You have not marked sponsorship as required");
    }

    @Test
    void aSeedSpelledProfileRequirementUnderShowAllWithNoEvidenceIsFilteredOutAsUnverified() {
        profileEligibility("{\"right_to_work_uk\":false,\"visa_status\":\"requires_sponsorship\"}");
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java"), 50000)));
        profileSkills("Java");

        var result = service.evaluateMatch(JOB, PROFILE, preferences(null, null, "SHOW_ALL", 50000L, null));

        assertThat(result.recommendation()).isEqualTo("FILTERED_OUT");
        verify(jdbc).update(contains("'FILTERED_OUT'"), eq(PROFILE), eq(JOB),
                contains("Your profile states you require visa sponsorship, but this employer's sponsor licence is unverified"));
    }

    @Test
    void anUnrestrictedCandidateIsToldTheVisaCategoryDidNotWeighIn() {
        profileEligibility("{\"rightToWork\":true,\"visaStatus\":\"SETTLED_OR_CITIZEN\"}");
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java"), 50000)));
        profileSkills("Java");

        var result = service.evaluateMatch(JOB, PROFILE, preferences(null, null, "SHOW_ALL", 50000L, null));

        assertThat(result.overall()).isEqualTo(100); // skill + salary only: the visa category carried no weight
        assertThat(capturedBreakdown())
                .contains("Neither your profile nor your preferences say you need visa sponsorship")
                .doesNotContain("sponsor licence");
    }

    @Test
    void aSponsorshipRequirementWithNoEmployerEvidenceIsFilteredOutNotScored() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java"), 50000)));
        profileSkills("Java");

        var result = service.evaluateMatch(JOB, PROFILE, preferences(null, null, "SPONSORSHIP_REQUIRED", 50000L, null));

        assertThat(result.recommendation()).isEqualTo("FILTERED_OUT");
        verify(jdbc).update(contains("'FILTERED_OUT'"), eq(PROFILE), eq(JOB), contains("unverified"));
        verify(notifications, never()).emit(any());
    }

    @Test
    void sponsorshipPolicySetToShowAllNeverWeighsVisaInAtAll() {
        // SHOW_ALL (and NONE) are non-restrictive per HardFilterService's own
        // precedent — only REQUIRED makes the visa category applicable.
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java"), 50000)));
        profileSkills("Java");
        when(jdbc.queryForList(contains("job_analyses"), eq(JOB)))
                .thenReturn(List.of(Map.of("sponsorship_status", "NOT_AVAILABLE")));

        var result = service.evaluateMatch(JOB, PROFILE, preferences(null, null, "SHOW_ALL", 50000L, null));

        verify(jdbc, never()).queryForList(contains("job_analyses"), any(UUID.class));
        // skill=1.0(w30) + salary=1.0(w10), total=40 -> 100, unaffected by the
        // (irrelevant, never even looked up) sponsorship assessment above.
        assertThat(result.overall()).isEqualTo(100);
    }

    @Test
    void configuredScoringWeightsActuallyChangeTheOverallScoreForTheSameInputs() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java", "Spring"), 60000)));
        profileSkills("Java"); // 1 of 2 matched -> skillOverlap = 0.5
        Map<String, Object> salaryHeavy = Map.of(
                "skill", 10, "experience", 10, "visa", 10, "location", 10, "salary", 50, "career", 5, "difficulty", 5);

        var result = service.evaluateMatch(JOB, PROFILE, preferences(null, null, null, 50000L, salaryHeavy));

        // Applicable: skill=0.5 (w10), salary=1.0 (w50, job max 60000 >= 50000), total=60.
        // (10*0.5 + 50*1.0)/60*100 = 91.67 -> 92 — far higher than the 63 the
        // default weights produced for the identical skill/salary inputs in
        // reviewMatchIsExplainedAsAHumanDecision, proving the configured
        // weight actually moved the score.
        assertThat(result.overall()).isEqualTo(92);
    }

    @Test
    void careerAndDifficultyWeightsNeverAffectTheScoreSinceNeitherHasAComputedSignalYet() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java"), 60000)));
        profileSkills("Java");
        Map<String, Object> weightsA = Map.of(
                "skill", 30, "experience", 15, "visa", 20, "location", 10, "salary", 10, "career", 10, "difficulty", 5);
        Map<String, Object> weightsB = Map.of(
                "skill", 30, "experience", 15, "visa", 20, "location", 10, "salary", 10, "career", 0, "difficulty", 15);

        int overallA = service.evaluateMatch(JOB, PROFILE, preferences(null, null, null, 50000L, weightsA)).overall();
        int overallB = service.evaluateMatch(JOB, PROFILE, preferences(null, null, null, 50000L, weightsB)).overall();

        assertThat(overallA).isEqualTo(overallB);
    }

    @Test
    void invalidScoringWeightsFallBackToTheDocumentedDefaultRatherThanFailing() {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java", "Spring"), 60000)));
        profileSkills("Java", "Spring");
        Map<String, Object> broken = Map.of("skill", 999); // missing categories, does not sum to 100

        var result = service.evaluateMatch(JOB, PROFILE, preferences(null, null, null, 50000L, broken));

        // Falls back to the documented default (skill 30, salary 10 of a
        // 40-point applicable total) — identical to the plain-salary-floor
        // case in highMatchExplainsWhyAndDefersToTheDecisionRulesWithoutClaimingAnApplication.
        assertThat(result.overall()).isEqualTo(100);
    }

    @Test
    void multiStageRerankerDisqualifiesIneligibleJobToScoreZeroAndSkip() {
        MultiStageReranker reranker = mock(MultiStageReranker.class);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        SemanticSkillMatcher semanticMatcher = new SemanticSkillMatcher(mock(JdbcTemplate.class), mock(ModelRouter.class));
        JobMatchService rerankService = new JobMatchService(jobRepository, semanticMatcher,
                profileRepository, jdbc, notifications, tm,
                new AutomationMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                new com.fasterxml.jackson.databind.ObjectMapper(), reranker);

        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java"), 60000)));
        profileSkills("Java");

        when(reranker.rerank(any(JobRecord.class), any(UUID.class), any(EffectiveMatchingCriteria.class), any())).thenReturn(new RerankResult(
                JOB, "Engineer", false, 0, "SKIP",
                Map.of("hard_eligibility", 0.0), List.of(), List.of(), List.of(),
                List.of("Title disqualified"), "Disqualified", "Failed hard eligibility gate"));

        var result = rerankService.evaluateMatch(JOB, PROFILE, preferencesWithSalaryMin(50000L));

        assertThat(result.overall()).isEqualTo(0);
        assertThat(result.recommendation()).isEqualTo("SKIP");
        assertThat(result.notified()).isFalse();
        verify(notifications, never()).emit(any());
        verify(jdbc).update(contains("job_matches"), eq(PROFILE), eq(JOB), eq(0), eq("SKIP"), anyString());
    }

    // ── One eligibility gate for every entry point ───────────────────────────────────────────

    private static final UUID COMPANY = UUID.randomUUID();

    private static PreferenceSetRecord hardPreferences(List<String> titles, List<String> employmentTypes,
                                                       List<String> experienceLevels, List<String> companySizes) {
        return new PreferenceSetRecord(UUID.randomUUID(), PROFILE, titles, List.of(), List.of(), List.of(),
                List.of(), List.of(), employmentTypes, experienceLevels, null, "NONE", companySizes, List.of(),
                "ASSISTED", Map.of(), Map.of(), true);
    }

    private static JobRecord gatedJob(String title, String employmentType, String experienceLevel) {
        return new JobRecord(JOB, UUID.randomUUID(), "ext-gate", COMPANY, "Acme", title,
                "London", "London", "GB", "HYBRID", employmentType, experienceLevel,
                BigDecimal.valueOf(80000), BigDecimal.valueOf(90000), "GBP", "A role.", List.of("Java"),
                "https://jobs.example.org/gate", "https://jobs.example.org/gate", Instant.now(), "DISCOVERED")
                .withSalaryPeriod("YEAR");
    }

    /** A reranker that would call every job a strong APPLY, so only the gate can stop one. */
    private static MultiStageReranker applyEverythingReranker() {
        MultiStageReranker reranker = mock(MultiStageReranker.class);
        when(reranker.rerank(any(JobRecord.class), any(UUID.class), any(EffectiveMatchingCriteria.class), any()))
                .thenReturn(new RerankResult(JOB, "any", true, 95, "APPLY", Map.of("hard_eligibility", 1.0),
                        List.of("Java"), List.of(), List.of(), List.of(), "Scored 95", "Recommended"));
        return reranker;
    }

    private JobMatchService gatedService(MultiStageReranker reranker,
                                         com.personal.jobagent.preferences.PreferenceSetRepository preferenceSets) {
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        SemanticSkillMatcher semanticMatcher = new SemanticSkillMatcher(mock(JdbcTemplate.class), mock(ModelRouter.class));
        return new JobMatchService(jobRepository, semanticMatcher, profileRepository, jdbc, notifications, tm,
                new AutomationMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                new com.fasterxml.jackson.databind.ObjectMapper(), reranker, new HardFilterService(jdbc), preferenceSets);
    }

    private com.personal.jobagent.preferences.PreferenceSetRepository activePreferences(PreferenceSetRecord prefs) {
        var repository = mock(com.personal.jobagent.preferences.PreferenceSetRepository.class);
        when(repository.findActiveByProfileId(PROFILE)).thenReturn(Optional.of(prefs));
        return repository;
    }

    /** The search-plan entry point (criteria + owner's own preferences), widened criteria included. */
    private static EffectiveMatchingCriteria planCriteria(List<String> titles) {
        return new EffectiveMatchingCriteria(PROFILE, titles, List.of(), List.of(), List.of(), List.of(), List.of(),
                null, "NONE", List.of(), List.of(), Map.of());
    }

    private void assertFilteredOutWithoutScoringOrEvents(JobMatchService.MatchResult result, MultiStageReranker reranker,
                                                         String criterion) {
        assertThat(result.recommendation()).isEqualTo("FILTERED_OUT");
        assertThat(result.overall()).isZero();
        assertThat(result.notified()).isFalse();
        ArgumentCaptor<String> breakdown = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("'FILTERED_OUT'"), eq(PROFILE), eq(JOB), breakdown.capture());
        assertThat(breakdown.getValue()).contains("\"filtered_out\":true").contains("\"criterion\":\"" + criterion + "\"");
        verify(reranker, never()).rerank(any(JobRecord.class), any(UUID.class), any(EffectiveMatchingCriteria.class));
        verify(notifications, never()).emit(any());
        // The shared catalogue row is never touched by one candidate's exclusion.
        assertThat(jdbcWritesMentioning("update jobs set status")).isZero();
    }

    /** Every JdbcTemplate.update call whose SQL contains the fragment, whatever its arguments. */
    private long jdbcWritesMentioning(String sqlFragment) {
        return org.mockito.Mockito.mockingDetails(jdbc).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("update"))
                .filter(i -> i.getArguments().length > 0 && i.getArguments()[0] instanceof String sql
                        && sql.contains(sqlFragment))
                .count();
    }

    @Test
    void planPathStoresFilteredOutForAnEmploymentTypeTheCandidateExcludesEvenWhenTheRerankerSaysApply() {
        MultiStageReranker reranker = applyEverythingReranker();
        JobMatchService gated = gatedService(reranker,
                activePreferences(hardPreferences(List.of(), List.of("FULL_TIME"), List.of(), List.of())));
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(gatedJob("Backend Engineer", "CONTRACT", "SENIOR")));

        var result = gated.evaluateMatch(JOB, PROFILE, planCriteria(List.of()), null, null);

        assertFilteredOutWithoutScoringOrEvents(result, reranker, "EMPLOYMENT_TYPE");
    }

    @Test
    void planPathStoresFilteredOutForAnExperienceLevelTheCandidateExcludes() {
        MultiStageReranker reranker = applyEverythingReranker();
        JobMatchService gated = gatedService(reranker,
                activePreferences(hardPreferences(List.of(), List.of(), List.of("SENIOR"), List.of())));
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(gatedJob("Backend Engineer", "FULL_TIME", "ENTRY")));

        var result = gated.evaluateMatch(JOB, PROFILE, planCriteria(List.of()), null, null);

        assertFilteredOutWithoutScoringOrEvents(result, reranker, "EXPERIENCE_LEVEL");
    }

    @Test
    void planPathStoresFilteredOutForACompanySizeTheCandidateExcludes() {
        MultiStageReranker reranker = applyEverythingReranker();
        JobMatchService gated = gatedService(reranker,
                activePreferences(hardPreferences(List.of(), List.of(), List.of(), List.of("STARTUP"))));
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(gatedJob("Backend Engineer", "FULL_TIME", "SENIOR")));
        when(jdbc.queryForList(contains("from companies"), eq(COMPANY)))
                .thenReturn(List.of(Map.of("size_bucket", "ENTERPRISE", "industry", "Software")));

        var result = gated.evaluateMatch(JOB, PROFILE, planCriteria(List.of()), null, null);

        assertFilteredOutWithoutScoringOrEvents(result, reranker, "COMPANY_SIZE");
    }

    @Test
    void aSearchPlanCanNarrowButNeverWidenTheCandidatesTitles() {
        MultiStageReranker reranker = applyEverythingReranker();
        JobMatchService gated = gatedService(reranker,
                activePreferences(hardPreferences(List.of("Backend Engineer"), List.of(), List.of(), List.of())));
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(gatedJob("Data Analyst", "FULL_TIME", "SENIOR")));

        // The plan asks for "Data Analyst"; the candidate's own preferences only allow backend roles.
        var result = gated.evaluateMatch(JOB, PROFILE, planCriteria(List.of("Data Analyst")), null, null);

        assertFilteredOutWithoutScoringOrEvents(result, reranker, "TITLE");
    }

    @Test
    void aJobThePreferencesAllowIsStillScoredByTheRerankerOnThePlanPath() {
        MultiStageReranker reranker = applyEverythingReranker();
        JobMatchService gated = gatedService(reranker,
                activePreferences(hardPreferences(List.of("Backend Engineer"), List.of("FULL_TIME"),
                        List.of("SENIOR"), List.of())));
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(gatedJob("Senior Backend Engineer", "FULL_TIME", "SENIOR")));
        profileSkills("Java");

        var result = gated.evaluateMatch(JOB, PROFILE, planCriteria(List.of("Senior Backend Engineer")), null, null);

        assertThat(result.recommendation()).isEqualTo("APPLY");
        assertThat(result.overall()).isEqualTo(95);
        verify(notifications).emit(any());
    }

    @Test
    void preferencesTheCandidateNeverRestrictedNeverFilterOutAJobOnThePlanPath() {
        MultiStageReranker reranker = applyEverythingReranker();
        JobMatchService gated = gatedService(reranker,
                activePreferences(hardPreferences(List.of(), List.of(), List.of(), List.of())));
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(gatedJob("Backend Engineer", "CONTRACT", "ENTRY")));
        profileSkills("Java");

        var result = gated.evaluateMatch(JOB, PROFILE, planCriteria(List.of()), null, null);

        assertThat(result.recommendation()).isEqualTo("APPLY");
        assertThat(jdbcWritesMentioning("'FILTERED_OUT'")).isZero();
    }

    @Test
    void thePreferencePathAppliesTheSameGateAsThePlanPath() {
        MultiStageReranker reranker = applyEverythingReranker();
        JobMatchService gated = gatedService(reranker, null);
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(gatedJob("Backend Engineer", "CONTRACT", "SENIOR")));

        var result = gated.evaluateMatch(JOB, PROFILE,
                hardPreferences(List.of(), List.of("FULL_TIME"), List.of(), List.of()));

        assertFilteredOutWithoutScoringOrEvents(result, reranker, "EMPLOYMENT_TYPE");
    }

    @Test
    void thePlanPathFailsClosedWithoutAPreferenceSourceAndWritesNothing() {
        MultiStageReranker reranker = applyEverythingReranker();
        JobMatchService gated = gatedService(reranker, null);
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(gatedJob("Backend Engineer", "CONTRACT", "SENIOR")));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> gated.evaluateMatch(JOB, PROFILE, planCriteria(List.of()), null, null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbcWritesMentioning("job_matches")).isZero();
        verify(notifications, never()).emit(any());
    }

    @Test
    void anotherCandidatesPreferencesAreRefused() {
        JobMatchService gated = gatedService(applyEverythingReranker(), null);
        PreferenceSetRecord foreign = new PreferenceSetRecord(UUID.randomUUID(), UUID.randomUUID(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null, "NONE",
                List.of(), List.of(), "ASSISTED", Map.of(), Map.of(), true);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gated.evaluateMatch(JOB, PROFILE, foreign))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbcWritesMentioning("job_matches")).isZero();
    }

    @Test
    void aFilteredOutWriteIsLeaseFencedOnThePlanPath() {
        MultiStageReranker reranker = applyEverythingReranker();
        JobMatchService gated = gatedService(reranker,
                activePreferences(hardPreferences(List.of(), List.of("FULL_TIME"), List.of(), List.of())));
        var plans = mock(com.personal.jobagent.discovery.plan.SearchPlanRepository.class);
        gated.setSearchPlanRepository(plans);
        UUID planId = UUID.randomUUID();
        UUID token = UUID.randomUUID();
        when(jobRepository.findForDiscoveryMatch(JOB)).thenReturn(Optional.of(gatedJob("Backend Engineer", "CONTRACT", "SENIOR")));
        org.mockito.Mockito.doThrow(new com.personal.jobagent.discovery.plan.ExecutionFencedException("lease lost"))
                .when(plans).assertLeaseOwnership(planId, token);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> gated.evaluateMatch(JOB, PROFILE, planCriteria(List.of()), planId, token))
                .isInstanceOf(com.personal.jobagent.discovery.plan.ExecutionFencedException.class);
        assertThat(jdbcWritesMentioning("job_matches")).isZero();
    }

    @Test
    void multiStageRerankerOverridesWithAuthoritativeScoreAndRecommendation() {
        MultiStageReranker reranker = mock(MultiStageReranker.class);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        SemanticSkillMatcher semanticMatcher = new SemanticSkillMatcher(mock(JdbcTemplate.class), mock(ModelRouter.class));
        JobMatchService rerankService = new JobMatchService(jobRepository, semanticMatcher,
                profileRepository, jdbc, notifications, tm,
                new AutomationMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                new com.fasterxml.jackson.databind.ObjectMapper(), reranker);

        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job(List.of("Java"), 60000)));
        profileSkills("Java");

        when(reranker.rerank(any(JobRecord.class), any(UUID.class), any(EffectiveMatchingCriteria.class), any())).thenReturn(new RerankResult(
                JOB, "Engineer", true, 88, "APPLY",
                Map.of("hard_eligibility", 1.0, "skills_overlap", 0.9), List.of("Java"), List.of(),
                List.of("High skill match"), List.of(), "Scored 88", "Recommended"));

        var result = rerankService.evaluateMatch(JOB, PROFILE, preferencesWithSalaryMin(50000L));

        assertThat(result.overall()).isEqualTo(88);
        assertThat(result.recommendation()).isEqualTo("APPLY");
        assertThat(result.notified()).isTrue();
        verify(notifications).emit(any());
        verify(jdbc).update(contains("job_matches"), eq(PROFILE), eq(JOB), eq(88), eq("APPLY"), anyString());
    }
}
