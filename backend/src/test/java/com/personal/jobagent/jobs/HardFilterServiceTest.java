package com.personal.jobagent.jobs;

import com.personal.jobagent.preferences.PreferenceSetRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Comprehensive tests for HardFilterService — each hard filter criterion is
 * tested individually and in combination. The core invariant: hard filters
 * MUST reject before scoring, and semantic matching must never override a
 * hard rejection.
 */
class HardFilterServiceTest {

    private static final UUID JOB_ID = UUID.randomUUID();
    private static final UUID PROFILE_ID = UUID.randomUUID();
    private static final UUID COMPANY_ID = UUID.randomUUID();
    private static final UUID SOURCE_ID = UUID.randomUUID();

    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private HardFilterService service;

    @BeforeEach
    void setUp() {
        service = new HardFilterService(db);
    }

    // ── Helpers ──────────────────────────────────────────────────────

    private static JobRecord job(String city, String country, String remoteType,
                                 String employmentType, String experienceLevel,
                                 BigDecimal salaryMax, UUID companyId,
                                 String title, String description, List<String> skills) {
        return new JobRecord(JOB_ID, SOURCE_ID, "ext-1", companyId, "TestCo", title,
                city + ", " + country, city, country, remoteType, employmentType, experienceLevel,
                null, salaryMax, "GBP", description, skills,
                "https://example.com/job", "https://example.com/job",
                Instant.now(), "DISCOVERED").withSalaryPeriod("YEAR"); // fixtures state annual GBP pay
    }

    private static JobRecord simpleJob() {
        return job("London", "UK", "REMOTE", "FULL_TIME", "MID",
                BigDecimal.valueOf(70000), COMPANY_ID, "Software Engineer",
                "We need a Java developer for our platform.", List.of("Java", "Spring"));
    }

    private static PreferenceSetRecord prefs(List<String> locations, List<String> remoteTypes,
                                              List<String> employmentTypes, List<String> experienceLevels,
                                              Long salaryMinGbp, String sponsorship,
                                              List<String> companySizePref, List<String> industryPref,
                                              List<String> keywordsExclude) {
        return new PreferenceSetRecord(UUID.randomUUID(), PROFILE_ID,
                List.of(), List.of(), keywordsExclude, List.of(),
                locations, remoteTypes, employmentTypes, experienceLevels,
                salaryMinGbp, sponsorship, companySizePref, industryPref,
                "ASSISTED", Map.of(), Map.of(), true);
    }

    private static PreferenceSetRecord emptyPrefs() {
        return prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
    }

    // ── Null/empty preferences → pass everything ────────────────────

    @Test
    void nullPreferencesPassesEveryJob() {
        assertThat(service.evaluate(simpleJob(), null).passed()).isTrue();
    }

    @Test
    void emptyPreferencesPassesEveryJob() {
        assertThat(service.evaluate(simpleJob(), emptyPrefs()).passed()).isTrue();
    }

    /**
     * What PreferencesPage now saves when the candidate never chose a restriction: empty lists, no salary
     * floor, SHOW_ALL sponsorship. A contract, on-site, entry-level job in Berlin paying 40000 must pass
     * both the lenient and the strict gate, because none of those dimensions was ever restricted. The old
     * page saved UK-only, FULL_TIME-only and a 60000 floor, which excluded exactly this job.
     */
    @Test
    void preferencesTheCandidateNeverRestrictedExcludeNothingLenientOrStrict() {
        PreferenceSetRecord untouched = prefs(List.of(), List.of(), List.of(), List.of(), null, "SHOW_ALL",
                List.of(), List.of(), List.of());
        JobRecord berlinContract = job("Berlin", "Germany", "ONSITE", "CONTRACT", "ENTRY",
                BigDecimal.valueOf(40000), COMPANY_ID, "Software Engineer", "A role.", List.of("Java"));

        assertThat(service.evaluate(berlinContract, untouched).passed()).isTrue();
        assertThat(service.evaluateStrict(berlinContract, untouched).passed()).isTrue();

        PreferenceSetRecord oldFabricatedDefaults = prefs(List.of("UK"), List.of(), List.of("FULL_TIME"), List.of(),
                60000L, "SHOW_ALL", List.of(), List.of(), List.of());
        assertThat(service.evaluate(berlinContract, oldFabricatedDefaults).reasons())
                .extracting(HardFilterResult.FilterReason::criterion)
                .containsExactlyInAnyOrder("EMPLOYMENT_TYPE", "LOCATION", "SALARY_MIN");
    }

    // ── Title filter ────────────────────────────────────────────────

    @Test
    void targetEngineeringTitlesPassTheFilter() {
        var titles = List.of("Software Engineer", "Backend Engineer", "Java Developer", "Full-stack", "Cloud", "Platform Engineer");
        var p = new PreferenceSetRecord(UUID.randomUUID(), PROFILE_ID,
                titles, List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(),
                null, null, List.of(), List.of(), "ASSISTED", Map.of(), Map.of(), true);

        // Substring and token matches
        var j1 = job("London", "UK", "REMOTE", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Senior Software Engineer", "desc", List.of());
        var j2 = job("London", "UK", "REMOTE", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Backend Engineer", "desc", List.of());
        var j3 = job("London", "UK", "REMOTE", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Lead Java Developer", "desc", List.of());
        var j4 = job("London", "UK", "REMOTE", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Full Stack Engineer", "desc", List.of());
        var j5 = job("London", "UK", "REMOTE", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Cloud Platform Engineer", "desc", List.of());

        assertThat(service.evaluate(j1, p).passed()).isTrue();
        assertThat(service.evaluate(j2, p).passed()).isTrue();
        assertThat(service.evaluate(j3, p).passed()).isTrue();
        assertThat(service.evaluate(j4, p).passed()).isTrue();
        assertThat(service.evaluate(j5, p).passed()).isTrue();
    }

    @Test
    void irrelevantTitlesAreExcludedFromPrimaryFeed() {
        var titles = List.of("Software Engineer", "Backend Engineer", "Java Developer", "Full-stack", "Cloud", "Platform Engineer");
        var p = new PreferenceSetRecord(UUID.randomUUID(), PROFILE_ID,
                titles, List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(),
                null, null, List.of(), List.of(), "ASSISTED", Map.of(), Map.of(), true);

        var jAbuse = job("Dublin", "IE", "ONSITE", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Abuse Investigator", "desc", List.of());
        var jMarketing = job("Berlin", "DE", "HYBRID", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Praktikum Content & AI Marketing", "desc", List.of());
        var jGrowth = job("London", "UK", "HYBRID", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Growth Manager", "desc", List.of());

        var resAbuse = service.evaluate(jAbuse, p);
        assertThat(resAbuse.passed()).isFalse();
        assertThat(resAbuse.reasons().stream().map(HardFilterResult.FilterReason::criterion).toList()).contains("TITLE");

        var resMarketing = service.evaluate(jMarketing, p);
        assertThat(resMarketing.passed()).isFalse();
        assertThat(resMarketing.reasons().stream().map(HardFilterResult.FilterReason::criterion).toList()).contains("TITLE");

        var resGrowth = service.evaluate(jGrowth, p);
        assertThat(resGrowth.passed()).isFalse();
        assertThat(resGrowth.reasons().stream().map(HardFilterResult.FilterReason::criterion).toList()).contains("TITLE");
    }

    @Test
    void emptyTitlePreferencesPassesAnyJobTitle() {
        var p = prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        var jAbuse = job("London", "UK", "REMOTE", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Abuse Investigator", "desc", List.of());
        assertThat(service.evaluate(jAbuse, p).passed()).isTrue();
    }

    // ── Location filter ─────────────────────────────────────────────

    @Test
    void ukLocationMatchingRecognizesGbAndRegions() {
        var p = prefs(List.of("UK"), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());

        var jLondonGb = job("London", "GB", "HYBRID", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Backend Engineer", "desc", List.of());
        var jManchester = job("Manchester", "United Kingdom", "HYBRID", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Backend Engineer", "desc", List.of());
        var jScotland = job("Edinburgh", "Scotland", "HYBRID", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Backend Engineer", "desc", List.of());
        var jUkRemote = new JobRecord(JOB_ID, SOURCE_ID, "ext-1", COMPANY_ID, "TestCo", "Backend Engineer",
                "Remote - UK", null, "GB", "REMOTE", "FULL_TIME", "MID",
                null, BigDecimal.valueOf(70000), "GBP", "desc", List.of(),
                "https://example.com/job", "https://example.com/job", Instant.now(), "DISCOVERED");

        assertThat(service.evaluate(jLondonGb, p).passed()).isTrue();
        assertThat(service.evaluate(jManchester, p).passed()).isTrue();
        assertThat(service.evaluate(jScotland, p).passed()).isTrue();
        assertThat(service.evaluate(jUkRemote, p).passed()).isTrue();
    }

    @Test
    void nonUkLocationIsRejectedWhenUkRequired() {
        var p = prefs(List.of("UK"), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());

        var jDublin = job("Dublin", "Ireland", "ONSITE", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Backend Engineer", "desc", List.of());
        var jBerlin = job("Berlin", "Germany", "HYBRID", "FULL_TIME", "MID", BigDecimal.valueOf(70000), COMPANY_ID,
                "Backend Engineer", "desc", List.of());

        var resDublin = service.evaluate(jDublin, p);
        assertThat(resDublin.passed()).isFalse();
        assertThat(resDublin.reasons().stream().map(HardFilterResult.FilterReason::criterion).toList()).contains("LOCATION");

        var resBerlin = service.evaluate(jBerlin, p);
        assertThat(resBerlin.passed()).isFalse();
        assertThat(resBerlin.reasons().stream().map(HardFilterResult.FilterReason::criterion).toList()).contains("LOCATION");
    }

    @Test
    void locationMatchOnCityPassesTheFilter() {
        var p = prefs(List.of("London"), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isTrue();
    }

    @Test
    void locationMatchOnCountryPassesTheFilter() {
        var p = prefs(List.of("UK"), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isTrue();
    }

    @Test
    void locationMatchIsCaseInsensitive() {
        var p = prefs(List.of("london"), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isTrue();
    }

    @Test
    void locationMismatchRejectsWithStructuredReason() {
        var p = prefs(List.of("Berlin", "Munich"), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isFalse();
        assertThat(result.reasons()).hasSize(1);
        assertThat(result.reasons().get(0).criterion()).isEqualTo("LOCATION");
        assertThat(result.reasons().get(0).expected()).contains("Berlin");
        assertThat(result.reasons().get(0).actual()).contains("London");
    }

    @Test
    void locationFilterPassesWhenJobHasNoLocationData() {
        var jobNoLocation = new JobRecord(JOB_ID, SOURCE_ID, "ext-1", null, "TestCo", "Engineer",
                null, null, null, null, null, null,
                null, null, null, "A role.", List.of(),
                "https://example.com", "https://example.com", Instant.now(), "DISCOVERED");
        var p = prefs(List.of("London"), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(jobNoLocation, p).passed()).isTrue();
    }

    @Test
    void locationMatchesOnRawLocationString() {
        var jobRawOnly = new JobRecord(JOB_ID, SOURCE_ID, "ext-1", null, "TestCo", "Engineer",
                "Greater London Area", null, null, null, null, null,
                null, null, null, "A role.", List.of(),
                "https://example.com", "https://example.com", Instant.now(), "DISCOVERED");
        var p = prefs(List.of("London"), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(jobRawOnly, p).passed()).isTrue();
    }

    // ── Remote type filter ──────────────────────────────────────────

    @Test
    void remoteTypeMatchPasses() {
        var p = prefs(List.of(), List.of("REMOTE"), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(simpleJob(), p).passed()).isTrue();
    }

    @Test
    void remoteTypeMismatchRejects() {
        var p = prefs(List.of(), List.of("ONSITE"), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isFalse();
        assertThat(result.reasons().get(0).criterion()).isEqualTo("REMOTE_TYPE");
    }

    @Test
    void remoteTypeUnknownPassesBenefitOfTheDoubt() {
        var jobUnknown = job("London", "UK", "UNKNOWN", "FULL_TIME", "MID",
                BigDecimal.valueOf(70000), null, "Engineer", "A role.", List.of());
        var p = prefs(List.of(), List.of("REMOTE"), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(jobUnknown, p).passed()).isTrue();
    }

    // ── Employment type filter ──────────────────────────────────────

    @Test
    void employmentTypeMatchPasses() {
        var p = prefs(List.of(), List.of(), List.of("FULL_TIME"), List.of(), null, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(simpleJob(), p).passed()).isTrue();
    }

    @Test
    void employmentTypeMismatchRejects() {
        var p = prefs(List.of(), List.of(), List.of("CONTRACT"), List.of(), null, null, List.of(), List.of(), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isFalse();
        assertThat(result.reasons().get(0).criterion()).isEqualTo("EMPLOYMENT_TYPE");
    }

    // ── Experience level filter ─────────────────────────────────────

    @Test
    void experienceLevelMatchPasses() {
        var p = prefs(List.of(), List.of(), List.of(), List.of("MID", "SENIOR"), null, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(simpleJob(), p).passed()).isTrue();
    }

    @Test
    void experienceLevelMismatchRejects() {
        var p = prefs(List.of(), List.of(), List.of(), List.of("SENIOR"), null, null, List.of(), List.of(), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isFalse();
        assertThat(result.reasons().get(0).criterion()).isEqualTo("EXPERIENCE_LEVEL");
    }

    // ── Salary filter ───────────────────────────────────────────────

    @Test
    void salaryAboveMinimumPasses() {
        var p = prefs(List.of(), List.of(), List.of(), List.of(), 60000L, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(simpleJob(), p).passed()).isTrue();
    }

    @Test
    void salaryBelowMinimumRejects() {
        var p = prefs(List.of(), List.of(), List.of(), List.of(), 80000L, null, List.of(), List.of(), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isFalse();
        assertThat(result.reasons().get(0).criterion()).isEqualTo("SALARY_MIN");
        assertThat(result.reasons().get(0).message()).contains("80000");
    }

    @Test
    void noSalaryDeclaredPassesBenefitOfTheDoubt() {
        var jobNoSalary = job("London", "UK", "REMOTE", "FULL_TIME", "MID",
                null, null, "Engineer", "A role.", List.of());
        var p = prefs(List.of(), List.of(), List.of(), List.of(), 80000L, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(jobNoSalary, p).passed()).isTrue();
    }

    @Test
    void salaryExactlyAtMinimumPasses() {
        var jobExact = job("London", "UK", "REMOTE", "FULL_TIME", "MID",
                BigDecimal.valueOf(60000), null, "Engineer", "A role.", List.of());
        var p = prefs(List.of(), List.of(), List.of(), List.of(), 60000L, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(jobExact, p).passed()).isTrue();
    }

    // ── Sponsorship filter ──────────────────────────────────────────
    // Real policy value only (the V001 CHECK allows SPONSORSHIP_REQUIRED, never "REQUIRED"), and sponsor
    // records shaped as sponsor_records rows really are: source, indicator, confidence, dates.

    private static Map<String, Object> sponsorRow(String source, String indicator, double confidence, Instant fetchedAt) {
        Map<String, Object> row = new java.util.HashMap<>();
        row.put("source", source);
        row.put("licence_indicator", indicator);
        row.put("confidence", BigDecimal.valueOf(confidence));
        row.put("valid_as_of", null);
        row.put("fetched_at", java.sql.Timestamp.from(fetchedAt));
        return row;
    }

    private void sponsorRecord(Map<String, Object> row) {
        when(db.queryForList(contains("sponsor_records"), eq(COMPANY_ID))).thenReturn(List.of(row));
    }

    private void profileEligibility(String json) {
        when(db.queryForList(contains("from profiles"), eq(PROFILE_ID)))
                .thenReturn(List.of(Map.of("work_eligibility", json)));
    }

    private static PreferenceSetRecord sponsorshipPolicy(String policy) {
        return prefs(List.of(), List.of(), List.of(), List.of(), null, policy, List.of(), List.of(), List.of());
    }

    @Test
    void sponsorshipRequiredAndCompanyHasNoLicenceRejects() {
        sponsorRecord(sponsorRow("HOME_OFFICE_REGISTER", "NO_LICENCE", 0.99, Instant.now()));
        var result = service.evaluate(simpleJob(), sponsorshipPolicy("SPONSORSHIP_REQUIRED"));
        assertThat(result.passed()).isFalse();
        assertThat(result.reasons().get(0).criterion()).isEqualTo("SPONSORSHIP");
        assertThat(result.reasons().get(0).message()).contains("not holding a sponsor licence");
    }

    @Test
    void sponsorshipRequiredAndConfirmedRegisterLicencePassesLenientAndStrict() {
        sponsorRecord(sponsorRow("HOME_OFFICE_REGISTER", "CONFIRMED", 0.99, Instant.now()));
        var p = sponsorshipPolicy("SPONSORSHIP_REQUIRED");
        assertThat(service.evaluate(simpleJob(), p).passed()).isTrue();
        assertThat(service.evaluateStrict(simpleJob(), p).reasons())
                .extracting(HardFilterResult.FilterReason::criterion).doesNotContain("SPONSORSHIP");
    }

    @Test
    void sponsorshipRequiredAndNoSponsorDataIsRefusedAsUnverifiedLenientAndStrict() {
        when(db.queryForList(contains("sponsor_records"), eq(COMPANY_ID))).thenReturn(List.of());
        var p = sponsorshipPolicy("SPONSORSHIP_REQUIRED");
        var lenient = service.evaluate(simpleJob(), p);
        assertThat(lenient.passed()).isFalse();
        assertThat(lenient.reasons().get(0).actual()).isEqualTo("unverified");
        assertThat(service.evaluateStrict(simpleJob(), p).reasons())
                .extracting(HardFilterResult.FilterReason::criterion).contains("SPONSORSHIP");
    }

    @Test
    void sponsorshipRequiredButNoCompanyIdIsRefusedAsUnverified() {
        var jobNoCompany = job("London", "UK", "REMOTE", "FULL_TIME", "MID",
                BigDecimal.valueOf(70000), null, "Engineer", "A role.", List.of());
        var result = service.evaluate(jobNoCompany, sponsorshipPolicy("SPONSORSHIP_REQUIRED"));
        assertThat(result.passed()).isFalse();
        assertThat(result.reasons().get(0).message()).contains("not linked to a known employer");
    }

    @Test
    void untrustworthySponsorEvidenceNeverCountsAsALicence() {
        var p = sponsorshipPolicy("SPONSORSHIP_REQUIRED");
        // An AI guess, a low-confidence register row, a stale register row and a free-text indicator.
        for (Map<String, Object> row : List.of(
                sponsorRow("AI_INFERENCE", "CONFIRMED", 0.99, Instant.now()),
                sponsorRow("HOME_OFFICE_REGISTER", "CONFIRMED", 0.50, Instant.now()),
                sponsorRow("HOME_OFFICE_REGISTER", "CONFIRMED", 0.99, Instant.now().minus(java.time.Duration.ofDays(400))),
                sponsorRow("HOME_OFFICE_REGISTER", "Yes, they sponsor", 0.99, Instant.now()))) {
            sponsorRecord(row);
            var result = service.evaluate(simpleJob(), p);
            assertThat(result.passed()).as("evidence %s", row).isFalse();
            assertThat(result.reasons().get(0).actual()).as("evidence %s", row).isEqualTo("unverified");
        }
    }

    @Test
    void sponsorshipNotRequiredSkipsCheck() {
        assertThat(service.evaluate(simpleJob(), sponsorshipPolicy("SHOW_ALL")).passed()).isTrue();
        verify(db, never()).queryForList(contains("sponsor_records"), any(Object[].class));
    }

    @Test
    void aProfileThatRequiresSponsorshipIsNeverWaivedByShowAll() {
        when(db.queryForList(contains("sponsor_records"), eq(COMPANY_ID))).thenReturn(List.of());
        // The API's camelCase enum form, and the V002 seed's snake_case legacy form.
        for (String json : List.of("{\"visaStatus\":\"REQUIRES_SPONSORSHIP\"}",
                "{\"right_to_work_uk\": false, \"visa_status\": \"requires_sponsorship\"}")) {
            profileEligibility(json);
            var result = service.evaluate(simpleJob(), sponsorshipPolicy("SHOW_ALL"));
            assertThat(result.passed()).as(json).isFalse();
            assertThat(result.reasons().get(0).message()).as(json).startsWith("Your profile states you require visa sponsorship");
        }
    }

    @Test
    void aProfileThatRequiresSponsorshipIsEnforcedEvenWithNoPreferenceSet() {
        profileEligibility("{\"visaStatus\":\"REQUIRES_SPONSORSHIP\"}");
        when(db.queryForList(contains("sponsor_records"), eq(COMPANY_ID))).thenReturn(List.of());
        assertThat(service.evaluate(simpleJob(), null, PROFILE_ID).passed()).isFalse();
        // Without the candidate's id, a null preference set still restricts nothing.
        assertThat(service.evaluate(simpleJob(), null).passed()).isTrue();
    }

    @Test
    void anUnrestrictedCandidateIsUnaffected() {
        profileEligibility("{\"visaStatus\":\"SETTLED_OR_CITIZEN\",\"rightToWork\":true}");
        assertThat(service.evaluate(simpleJob(), sponsorshipPolicy("SHOW_ALL")).passed()).isTrue();
        assertThat(service.evaluateStrict(simpleJob(), sponsorshipPolicy("SHOW_ALL")).reasons())
                .extracting(HardFilterResult.FilterReason::criterion).doesNotContain("SPONSORSHIP");
        verify(db, never()).queryForList(contains("sponsor_records"), any(Object[].class));
    }

    // ── Company size filter ─────────────────────────────────────────

    @Test
    void companySizeMatchPasses() {
        when(db.queryForList(contains("companies"), eq(COMPANY_ID)))
                .thenReturn(List.of(Map.of("size_bucket", "MEDIUM", "industry", "Technology")));
        var p = prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of("MEDIUM", "LARGE"), List.of(), List.of());
        assertThat(service.evaluate(simpleJob(), p).passed()).isTrue();
    }

    @Test
    void companySizeMismatchRejects() {
        when(db.queryForList(contains("companies"), eq(COMPANY_ID)))
                .thenReturn(List.of(Map.of("size_bucket", "STARTUP", "industry", "Technology")));
        var p = prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of("MEDIUM", "LARGE"), List.of(), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isFalse();
        assertThat(result.reasons().get(0).criterion()).isEqualTo("COMPANY_SIZE");
    }

    // ── Industry filter ─────────────────────────────────────────────

    @Test
    void industryMatchPasses() {
        when(db.queryForList(contains("companies"), eq(COMPANY_ID)))
                .thenReturn(List.of(Map.of("size_bucket", "MEDIUM", "industry", "Technology")));
        var p = prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of(), List.of("Technology"), List.of());
        assertThat(service.evaluate(simpleJob(), p).passed()).isTrue();
    }

    @Test
    void industryMismatchRejects() {
        when(db.queryForList(contains("companies"), eq(COMPANY_ID)))
                .thenReturn(List.of(Map.of("size_bucket", "MEDIUM", "industry", "Finance")));
        var p = prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of(), List.of("Technology", "Healthcare"), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isFalse();
        assertThat(result.reasons().get(0).criterion()).isEqualTo("INDUSTRY");
    }

    // ── Excluded keywords filter ────────────────────────────────────

    @Test
    void excludedKeywordInTitleRejects() {
        var jobWithKeyword = job("London", "UK", "REMOTE", "FULL_TIME", "MID",
                BigDecimal.valueOf(70000), null, "Senior Java Developer - Crypto",
                "Building platforms.", List.of());
        var p = prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of("Crypto", "Gambling"));
        var result = service.evaluate(jobWithKeyword, p);
        assertThat(result.passed()).isFalse();
        assertThat(result.reasons().get(0).criterion()).isEqualTo("EXCLUDED_KEYWORD");
        assertThat(result.reasons().get(0).actual()).contains("Crypto");
    }

    @Test
    void excludedKeywordInDescriptionRejects() {
        var jobWithKeyword = job("London", "UK", "REMOTE", "FULL_TIME", "MID",
                BigDecimal.valueOf(70000), null, "Engineer",
                "We build blockchain and crypto trading platforms.", List.of());
        var p = prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of("crypto"));
        var result = service.evaluate(jobWithKeyword, p);
        assertThat(result.passed()).isFalse();
    }

    @Test
    void excludedKeywordMatchIsCaseInsensitive() {
        var jobWithKeyword = job("London", "UK", "REMOTE", "FULL_TIME", "MID",
                BigDecimal.valueOf(70000), null, "GAMBLING Platform Engineer",
                "A role.", List.of());
        var p = prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of("gambling"));
        var result = service.evaluate(jobWithKeyword, p);
        assertThat(result.passed()).isFalse();
    }

    @Test
    void noExcludedKeywordsFoundPasses() {
        var p = prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of("Crypto", "Gambling"));
        assertThat(service.evaluate(simpleJob(), p).passed()).isTrue();
    }

    // ── Multiple filter failures ────────────────────────────────────

    @Test
    void multipleFilterFailuresProduceMultipleReasons() {
        when(db.queryForList(contains("companies"), eq(COMPANY_ID)))
                .thenReturn(List.of(Map.of("size_bucket", "STARTUP", "industry", "Finance")));
        var p = prefs(
                List.of("Berlin"),          // location mismatch
                List.of("ONSITE"),          // remote type mismatch
                List.of("CONTRACT"),        // employment type mismatch
                List.of("SENIOR"),          // experience level mismatch
                80000L,                     // salary too low
                null,
                List.of("LARGE"),           // company size mismatch
                List.of("Technology"),      // industry mismatch
                List.of()
        );
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isFalse();
        // Should have 7 reasons (location, remote, employment, experience, salary, company size, industry)
        assertThat(result.reasons()).hasSizeGreaterThanOrEqualTo(7);
        // Reasons should be sorted alphabetically by criterion
        var criteria = result.reasons().stream().map(HardFilterResult.FilterReason::criterion).toList();
        assertThat(criteria).isSorted();
    }

    // ── Edge cases ──────────────────────────────────────────────────

    @Test
    void multipleAllowedLocationsAnyMatchSuffices() {
        var p = prefs(List.of("Berlin", "London", "Paris"), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(simpleJob(), p).passed()).isTrue();
    }

    @Test
    void multipleRemoteTypesAnyMatchSuffices() {
        var p = prefs(List.of(), List.of("REMOTE", "HYBRID"), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        assertThat(service.evaluate(simpleJob(), p).passed()).isTrue();
    }

    @Test
    void companyFiltersPassWhenNoCompanyIdOnJob() {
        var jobNoCompany = job("London", "UK", "REMOTE", "FULL_TIME", "MID",
                BigDecimal.valueOf(70000), null, "Engineer", "A role.", List.of());
        var p = prefs(List.of(), List.of(), List.of(), List.of(), null, null, List.of("LARGE"), List.of("Technology"), List.of());
        assertThat(service.evaluate(jobNoCompany, p).passed()).isTrue();
    }

    @Test
    void filterReasonRecordHasAllFields() {
        var p = prefs(List.of("Berlin"), List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of());
        var result = service.evaluate(simpleJob(), p);
        assertThat(result.passed()).isFalse();
        var reason = result.reasons().get(0);
        assertThat(reason.criterion()).isNotBlank();
        assertThat(reason.expected()).isNotBlank();
        assertThat(reason.actual()).isNotBlank();
        assertThat(reason.message()).isNotBlank();
    }
}
