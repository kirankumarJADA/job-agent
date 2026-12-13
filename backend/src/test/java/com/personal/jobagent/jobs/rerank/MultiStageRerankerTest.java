package com.personal.jobagent.jobs.rerank;

import com.personal.jobagent.jobs.EffectiveMatchingCriteria;
import com.personal.jobagent.jobs.JobRecord;
import com.personal.jobagent.jobs.SemanticSkillMatcher;
import com.personal.jobagent.jobs.SeniorityClassifier;
import com.personal.jobagent.preferences.PreferenceSetRecord;
import com.personal.jobagent.profile.ProfileRepository;
import com.personal.jobagent.profile.SkillRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@DisplayName("Agent 1: MultiStageReranker Unit Tests")
class MultiStageRerankerTest {

    private ProfileRepository profileRepo;
    private SemanticSkillMatcher semanticMatcher;
    private JdbcTemplate jdbcTemplate;
    private MultiStageReranker reranker;

    private final UUID profileId = UUID.randomUUID();
    private final UUID jobId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        profileRepo = mock(ProfileRepository.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        semanticMatcher = new SemanticSkillMatcher(jdbcTemplate, null);
        reranker = new MultiStageReranker(profileRepo, semanticMatcher, jdbcTemplate);
    }

    @Test
    @DisplayName("Stage 1: Disqualified when visa sponsorship REQUIRED but employer has NO_LICENCE in sponsor_records")
    void stage1_visaRequiredWithNoLicence_disqualified() {
        UUID companyId = UUID.randomUUID();
        JobRecord job = jobWithCompany(companyId, "Software Engineer", "MID", 60000, List.of("Java"));
        PreferenceSetRecord prefs = new PreferenceSetRecord(
                UUID.randomUUID(), profileId, List.of("Software Engineer"), List.of(), List.of(),
                List.of(), List.of(), List.of("HYBRID"), List.of(), List.of("MID"),
                50000L, "SPONSORSHIP_REQUIRED", List.of(), List.of(), "MANUAL",
                Map.of("skill", 35, "experience", 20, "visa", 10, "location", 10, "salary", 15, "career", 5, "difficulty", 5),
                Map.of(), true
        );

        when(jdbcTemplate.queryForList(anyString(), eq(companyId)))
                .thenReturn(List.of(registerRow("NO_LICENCE")));

        RerankResult result = reranker.rerank(job, profileId, prefs);

        assertThat(result.eligible()).isFalse();
        assertThat(result.overallScore()).isEqualTo(0);
        assertThat(result.recommendation()).isEqualTo("SKIP");
        assertThat(result.concerns()).anyMatch(c -> c.contains("NO_LICENCE"));
    }

    @Test
    @DisplayName("Stage 1: Disqualified by excluded keywords in EffectiveMatchingCriteria")
    void stage1_excludedKeywords_disqualified() {
        JobRecord job = job("Senior WordPress Developer", "SENIOR", 70000, List.of("PHP"));
        com.personal.jobagent.jobs.EffectiveMatchingCriteria criteria = new com.personal.jobagent.jobs.EffectiveMatchingCriteria(
                profileId,
                List.of("WordPress Developer"),
                List.of("PHP"),
                List.of("wordpress"),
                List.of("London"),
                List.of("HYBRID"),
                List.of("SENIOR"),
                50000L,
                "NONE",
                List.of(),
                List.of(),
                Map.of()
        );

        RerankResult result = reranker.rerank(job, profileId, criteria);

        assertThat(result.eligible()).isFalse();
        assertThat(result.overallScore()).isEqualTo(0);
        assertThat(result.recommendation()).isEqualTo("SKIP");
        assertThat(result.concerns()).anyMatch(c -> c.contains("excluded keyword"));
    }

    @Test
    @DisplayName("Stage 1: Disqualified by salary floor returns eligible=false, overall=0, recommendation=SKIP")
    void stage1_salaryDisqualified() {
        JobRecord job = job("Software Engineer", "MID", 30000, List.of("Java"));
        PreferenceSetRecord prefs = prefs(List.of("Software Engineer"), List.of("MID"), 50000L);

        RerankResult result = reranker.rerank(job, profileId, prefs);

        assertThat(result.eligible()).isFalse();
        assertThat(result.overallScore()).isEqualTo(0);
        assertThat(result.recommendation()).isEqualTo("SKIP");
        assertThat(result.concerns()).anyMatch(c -> c.contains("below your minimum"));
    }

    @Test
    @DisplayName("Stage 1: Word-boundary title regex eliminates substring bleed ('International' != 'Intern')")
    void stage1_wordBoundaryEliminatesBleed() {
        JobRecord job = job("International Relations Manager", "MID", 60000, List.of("Management"));
        PreferenceSetRecord prefs = prefs(List.of("Intern"), List.of("INTERN"), 30000L);

        RerankResult result = reranker.rerank(job, profileId, prefs);

        assertThat(result.eligible()).isFalse();
        assertThat(result.overallScore()).isEqualTo(0);
        assertThat(result.recommendation()).isEqualTo("SKIP");
    }

    @Test
    @DisplayName("Stage 2: Skill matching semantically captures synonyms (ReactJS -> React)")
    void stage2_semanticSkillMatching() {
        JobRecord job = job("Frontend Developer", "MID", 60000, List.of("React"));
        when(profileRepo.findConfirmedSkills(profileId)).thenReturn(List.of(
                new SkillRecord(UUID.randomUUID(), profileId, "ReactJS", "CORE", 4, null, null)
        ));
        PreferenceSetRecord prefs = prefs(List.of("Frontend Developer"), List.of("MID"), 50000L);

        RerankResult result = reranker.rerank(job, profileId, prefs);

        assertThat(result.eligible()).isTrue();
        assertThat(result.matchedSkills()).contains("ReactJS");
        assertThat(result.stageScores().get("skills_overlap")).isEqualTo(1.0);
    }

    // ── Only confirmed Master Profile skills earn skill credit ────────────────────────────────

    /** Search-plan criteria whose keywords name exactly the job's skills. */
    private EffectiveMatchingCriteria planKeywords(List<String> keywords) {
        return new EffectiveMatchingCriteria(profileId, List.of("Backend Engineer"), keywords, List.of(),
                List.of(), List.of(), List.of(), null, "NONE", List.of(), List.of(), Map.of());
    }

    @Test
    @DisplayName("Stage 2: a candidate without Java gets no Java credit when the search plan names Java")
    void stage2_searchKeywordsAreNeverCountedAsCandidateSkills() {
        JobRecord job = job("Backend Engineer", null, 60000, List.of("Java", "Kafka"));
        when(profileRepo.findConfirmedSkills(profileId)).thenReturn(List.of());

        RerankResult result = reranker.rerank(job, profileId, planKeywords(List.of("Java", "Kafka")));

        assertThat(result.eligible()).isTrue();
        assertThat(result.stageScores().get("skills_overlap")).isEqualTo(0.0);
        assertThat(result.matchedSkills()).isEmpty();
        assertThat(result.missingSkills()).containsExactlyInAnyOrder("Java", "Kafka");
    }

    @Test
    @DisplayName("Stage 2: a confirmed Java skill earns Java credit")
    void stage2_confirmedSkillEarnsCredit() {
        JobRecord job = job("Backend Engineer", null, 60000, List.of("Java", "Kafka"));
        when(profileRepo.findConfirmedSkills(profileId)).thenReturn(List.of(
                new SkillRecord(UUID.randomUUID(), profileId, "Java", "CORE", 4, null, null)));

        RerankResult result = reranker.rerank(job, profileId, planKeywords(List.of("Java", "Kafka")));

        assertThat(result.matchedSkills()).containsExactly("Java");
        assertThat(result.stageScores().get("skills_overlap")).isEqualTo(0.5);
    }

    @Test
    @DisplayName("Stage 2: a skill the candidate has not confirmed never earns credit, even if it is on the profile")
    void stage2_unconfirmedSkillNeverEarnsCredit() {
        JobRecord job = job("Backend Engineer", null, 60000, List.of("Java"));
        // On the profile, but not confirmed: only findConfirmedSkills feeds scoring.
        when(profileRepo.findSkills(profileId)).thenReturn(List.of(
                new SkillRecord(UUID.randomUUID(), profileId, "Java", "CORE", 4, null, null)));
        when(profileRepo.findConfirmedSkills(profileId)).thenReturn(List.of());

        RerankResult result = reranker.rerank(job, profileId, planKeywords(List.of()));

        assertThat(result.stageScores().get("skills_overlap")).isEqualTo(0.0);
        assertThat(result.matchedSkills()).isEmpty();
        verify(profileRepo, never()).findSkills(profileId);
    }

    @Test
    @DisplayName("Search keywords cannot lift a job over the APPLY or the assisted auto-apply (85) threshold")
    void searchKeywordsCannotInflateTheAutoApplyThreshold() {
        JobRecord job = job("Backend Engineer", null, 60000, List.of("Java", "Kafka"));

        when(profileRepo.findConfirmedSkills(profileId)).thenReturn(List.of());
        RerankResult keywordsOnly = reranker.rerank(job, profileId, planKeywords(List.of("Java", "Kafka")));

        // Title fit 1.0 (weight 25) and skill 0.0 (default weight 30): 25/55 -> 45. The keywords used to make it 100.
        assertThat(keywordsOnly.overallScore()).isEqualTo(45);
        assertThat(keywordsOnly.recommendation()).isEqualTo("SKIP");
        assertThat(keywordsOnly.overallScore()).isLessThan(MultiStageReranker.APPLY_THRESHOLD);

        when(profileRepo.findConfirmedSkills(profileId)).thenReturn(List.of(
                new SkillRecord(UUID.randomUUID(), profileId, "Java", "CORE", 4, null, null),
                new SkillRecord(UUID.randomUUID(), profileId, "Kafka", "CORE", 4, null, null)));
        RerankResult confirmed = reranker.rerank(job, profileId, planKeywords(List.of("Java", "Kafka")));

        assertThat(confirmed.overallScore()).isEqualTo(100);
        assertThat(confirmed.recommendation()).isEqualTo("APPLY");
    }

    @Test
    @DisplayName("Stage 3: Calibrated seniority awards 1.0 to exact ENTRY role for junior QA profile")
    void stage3_calibratedSeniorityForJuniorQA() {
        double entryScore = MultiStageReranker.computeCalibratedSeniority(
                SeniorityClassifier.Level.ENTRY, List.of("ENTRY", "JUNIOR", "MID"));
        double midScore = MultiStageReranker.computeCalibratedSeniority(
                SeniorityClassifier.Level.MID, List.of("ENTRY", "JUNIOR", "MID"));

        // Entry role receives 1.0; Mid role receives 0.92
        assertThat(entryScore).isEqualTo(1.0);
        assertThat(midScore).isEqualTo(0.92);
        assertThat(entryScore).isGreaterThan(midScore);
    }

    @Test
    @DisplayName("Stage 5: Holistic synthesis produces rich stage breakdown and narrative")
    void stage5_holisticBreakdown() {
        JobRecord job = job("Senior Backend Engineer", "SENIOR", 85000, List.of("Java", "Spring Boot", "PostgreSQL"));
        when(profileRepo.findConfirmedSkills(profileId)).thenReturn(List.of(
                new SkillRecord(UUID.randomUUID(), profileId, "Java", "CORE", 5, null, null),
                new SkillRecord(UUID.randomUUID(), profileId, "Spring Boot", "CORE", 4, null, null)
        ));
        PreferenceSetRecord prefs = prefs(List.of("Backend Engineer"), List.of("SENIOR"), 75000L);

        RerankResult result = reranker.rerank(job, profileId, prefs);

        assertThat(result.eligible()).isTrue();
        assertThat(result.overallScore()).isGreaterThanOrEqualTo(70);
        assertThat(result.recommendation()).isEqualTo("APPLY");
        assertThat(result.stageScores()).containsKeys("hard_eligibility", "skills_overlap", "seniority_alignment", "title_fit", "salary_fit");
        assertThat(result.narrativeWhy()).startsWith("Scored " + result.overallScore() + "/100");
        assertThat(result.decisionSummary()).contains("APPLY");
    }

    @Test
    @DisplayName("Stage 5: Visa score integrated into holistic scoring formula when sponsorship is required")
    void stage5_visaScoreIntegratedIntoHolisticScore() {
        UUID companyId = UUID.randomUUID();
        JobRecord job = jobWithCompany(companyId, "Software Engineer", "MID", 60000, List.of("Java"));
        when(profileRepo.findConfirmedSkills(profileId)).thenReturn(List.of(
                new SkillRecord(UUID.randomUUID(), profileId, "Java", "CORE", 5, null, null)
        ));
        PreferenceSetRecord prefs = new PreferenceSetRecord(
                UUID.randomUUID(), profileId, List.of("Software Engineer"), List.of(), List.of(),
                List.of(), List.of(), List.of("HYBRID"), List.of(), List.of("MID"),
                50000L, "SPONSORSHIP_REQUIRED", List.of(), List.of(), "MANUAL",
                Map.of("skill", 35, "experience", 20, "visa", 10, "location", 10, "salary", 15),
                Map.of(), true
        );

        when(jdbcTemplate.queryForList(anyString(), eq(companyId)))
                .thenReturn(List.of(registerRow("CONFIRMED")));

        RerankResult result = reranker.rerank(job, profileId, prefs);

        assertThat(result.eligible()).isTrue();
        assertThat(result.stageScores()).containsEntry("visa_fit", 1.0);
        assertThat(result.highlights()).anyMatch(h -> h.contains("Employer holds a sponsor licence"));
    }

    private void profileEligibility(String json) {
        when(jdbcTemplate.queryForList(contains("from profiles"), eq(String.class), eq(profileId)))
                .thenReturn(List.of(json));
    }

    private PreferenceSetRecord showAll() {
        return new PreferenceSetRecord(
                UUID.randomUUID(), profileId, List.of("Software Engineer"), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                null, "SHOW_ALL", List.of(), List.of(), "MANUAL",
                Map.of("skill", 30, "visa", 20), Map.of(), true);
    }

    @Test
    @DisplayName("Stage 1: a profile that requires sponsorship under SHOW_ALL is refused on unknown sponsorship")
    void stage1_profileRequirementUnderShowAllRefusesUnknownSponsorship() {
        profileEligibility("{\"right_to_work_uk\":false,\"visa_status\":\"requires_sponsorship\"}");

        RerankResult result = reranker.rerank(job("Software Engineer", "MID", 60000, List.of("Java")), profileId, showAll());

        assertThat(result.eligible()).isFalse();
        assertThat(result.concerns()).anyMatch(c -> c.contains("unverified"));
    }

    @Test
    @DisplayName("Weighting: a profile requirement under SHOW_ALL weighs the visa category with the employer evidence")
    void profileRequirementUnderShowAllWeighsVisaFit() {
        profileEligibility("{\"rightToWork\":false,\"visaStatus\":\"REQUIRES_SPONSORSHIP\"}");
        UUID companyId = UUID.randomUUID();
        when(jdbcTemplate.queryForList(contains("sponsor_records"), eq(companyId)))
                .thenReturn(List.of(registerRow("CONFIRMED")));

        RerankResult result = reranker.rerank(
                jobWithCompany(companyId, "Software Engineer", "MID", 60000, List.of("Java")), profileId, showAll());

        assertThat(result.eligible()).isTrue();
        assertThat(result.highlights()).anyMatch(h -> h.contains("Employer holds a sponsor licence"));
    }

    @Test
    @DisplayName("Weighting: an unrestricted profile under SHOW_ALL never weighs or mentions sponsorship")
    void unrestrictedProfileUnderShowAllIgnoresSponsorship() {
        profileEligibility("{\"rightToWork\":true,\"visaStatus\":\"SETTLED_OR_CITIZEN\"}");

        RerankResult result = reranker.rerank(job("Software Engineer", "MID", 60000, List.of("Java")), profileId, showAll());

        assertThat(result.eligible()).isTrue();
        assertThat(result.highlights()).noneMatch(h -> h.contains("sponsorship"));
        assertThat(result.concerns()).noneMatch(c -> c.contains("sponsor"));
        verify(jdbcTemplate, never()).queryForList(contains("sponsor_records"), any(UUID.class));
    }

    /** A sponsor_records row as the register would store it: trusted source, high confidence, current. */
    private static Map<String, Object> registerRow(String indicator) {
        Map<String, Object> row = new java.util.HashMap<>();
        row.put("source", "HOME_OFFICE_REGISTER");
        row.put("licence_indicator", indicator);
        row.put("confidence", BigDecimal.valueOf(0.99));
        row.put("valid_as_of", null);
        row.put("fetched_at", java.sql.Timestamp.from(Instant.now()));
        return row;
    }

    @Test
    @DisplayName("Stage 1: the real SPONSORSHIP_REQUIRED value reaches the reranker; unknown sponsorship is never eligible")
    void stage1_realSponsorshipRequiredValueRefusesUnknownSponsorship() {
        JobRecord unlinked = job("Software Engineer", "MID", 60000, List.of("Java"));
        PreferenceSetRecord prefs = new PreferenceSetRecord(
                UUID.randomUUID(), profileId, List.of("Software Engineer"), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                null, "SPONSORSHIP_REQUIRED", List.of(), List.of(), "MANUAL", Map.of(), Map.of(), true);

        RerankResult result = reranker.rerank(unlinked, profileId, prefs);

        assertThat(result.eligible()).isFalse();
        assertThat(result.recommendation()).isEqualTo("SKIP");
        assertThat(result.concerns()).anyMatch(c -> c.contains("unverified"));
    }

    private JobRecord job(String title, String level, int salaryMax, List<String> skills) {
        return jobWithCompany(null, title, level, salaryMax, skills);
    }

    private JobRecord jobWithCompany(UUID companyId, String title, String level, int salaryMax, List<String> skills) {
        return new JobRecord(
                jobId, UUID.randomUUID(), "ext-1", companyId, "Acme Corp", title,
                "London", "London", "UK", "HYBRID", "FULL_TIME", level,
                BigDecimal.valueOf(salaryMax - 5000), BigDecimal.valueOf(salaryMax),
                "GBP", "Description", skills, "https://example.com/apply", "https://example.com/job",
                Instant.now(), "DISCOVERED"
        ).withSalaryPeriod("YEAR"); // fixtures state annual GBP pay
    }

    private PreferenceSetRecord prefs(List<String> titles, List<String> levels, Long salaryMin) {
        return new PreferenceSetRecord(
                UUID.randomUUID(), profileId, titles, List.of(), List.of(),
                List.of(), List.of(), List.of("HYBRID"), List.of(), levels,
                salaryMin, "NONE", List.of(), List.of(), "MANUAL",
                Map.of("skill", 35, "experience", 20, "visa", 10, "location", 10, "salary", 15, "career", 5, "difficulty", 5),
                Map.of(), true
        );
    }
}
