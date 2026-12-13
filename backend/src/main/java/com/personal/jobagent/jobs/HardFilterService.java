package com.personal.jobagent.jobs;

import com.personal.jobagent.preferences.PreferenceSetRecord;
import com.personal.jobagent.profile.WorkEligibility;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Evaluates hard (boolean) filter criteria BEFORE the expensive scoring
 * pipeline runs. Every rejection produces a structured
 * {@link HardFilterResult.FilterReason} so the user knows exactly why a
 * job was excluded.
 *
 * <h3>Design rules</h3>
 * <ul>
 *   <li>An empty or null preference list means "no constraint" — the filter
 *       is permissive, not restrictive. Users only filter when they have
 *       expressed a preference.</li>
 *   <li>A job field that is null or empty is treated as "unknown". When the
 *       user HAS expressed a preference but the job data is missing, the
 *       filter is LENIENT by default — the job passes. This avoids false
 *       rejections for jobs with incomplete data. Salary is compared only when it is
 *       comparable ({@link SalaryComparison}: GBP, annual or monthly); a comparable salary
 *       below the candidate's minimum is a hard reject, while no salary, an unknown currency
 *       or period, or a currency/period Robin cannot convert is not compared (lenient) or
 *       refused (strict). Sponsorship is the other exception: a candidate
 *       who requires sponsorship (by policy or by their own profile statement) passes
 *       only on trustworthy evidence of the employer's sponsor licence; unknown is
 *       refused, never given the benefit of the doubt.</li>
 *   <li>A posting that is removed, archived or unseen for {@value #STALE_AFTER_DAYS} days is never eligible.
 *       An application destination (an http(s) application URL) is required in strict evaluation and at
 *       application creation ({@link #evaluateForApplication}).</li>
 *   <li>All string comparisons are case-insensitive.</li>
 *   <li>Company size and industry require a lookup via company_id → companies
 *       table. If the job has no company_id, those filters pass.</li>
 * </ul>
 */
@Service
public class HardFilterService {

    private static final Logger log = LoggerFactory.getLogger(HardFilterService.class);

    private final JdbcTemplate db;

    public HardFilterService(JdbcTemplate db) {
        this.db = db;
    }

    /**
     * Run all hard filters. Returns {@link HardFilterResult#pass()} when
     * every criterion is satisfied or unconstrained; otherwise a reject
     * result with every failing reason. Missing fields pass leniently for
     * general discovery browsing.
     */
    public HardFilterResult evaluate(JobRecord job, PreferenceSetRecord prefs) {
        return evaluateInternal(job, prefs, null, null, null, false, false);
    }

    /**
     * As {@link #evaluate(JobRecord, PreferenceSetRecord)}, for a known candidate whose preference set may be
     * absent: the candidate's own work-eligibility statement is still enforced (a candidate who states they
     * require sponsorship is gated on employer sponsorship evidence even with no preferences saved).
     */
    public HardFilterResult evaluate(JobRecord job, PreferenceSetRecord prefs, UUID profileId) {
        return evaluateInternal(job, prefs, profileId, null, null, false, false);
    }

    /** As above, reusing an already-read work-eligibility assessment for {@code profileId} (saves a query). */
    public HardFilterResult evaluate(JobRecord job, PreferenceSetRecord prefs, UUID profileId,
                                     WorkEligibility.Assessment eligibility) {
        return evaluateInternal(job, prefs, profileId, eligibility, null, false, false);
    }

    /**
     * The gate for creating an application: the lenient candidate evaluation plus a valid application destination.
     * Every application-creation path ({@code ApplicationPipelineService.createApplicationFromMatch}) uses it.
     */
    public HardFilterResult evaluateForApplication(JobRecord job, PreferenceSetRecord prefs, UUID profileId) {
        return evaluateInternal(job, prefs, profileId, null, null, false, true);
    }

    /**
     * Stage 3I Phase 8: Strict hard-filter evaluation for autonomous apply /
     * standing authorization. Missing or UNKNOWN salary, location, workplace
     * type, employment type, experience level, or unconfirmed sponsorship for
     * constrained dimensions fails closed instead of receiving the benefit
     * of the doubt.
     */
    public HardFilterResult evaluateStrict(JobRecord job, PreferenceSetRecord prefs) {
        return evaluateInternal(job, prefs, null, null, null, true, true);
    }

    public HardFilterResult evaluateStrict(JobRecord job, PreferenceSetRecord prefs, List<String> allowedCountries) {
        return evaluateInternal(job, prefs, null, null, allowedCountries, true, true);
    }

    /**
     * The candidate's own work-eligibility statement ({@code profiles.work_eligibility}), read through the
     * shared {@link WorkEligibility} reader. An unknown profile id is {@code UNKNOWN}/missing, never a pass.
     */
    public WorkEligibility.Assessment candidateEligibility(UUID profileId) {
        if (profileId == null || db == null) {
            return WorkEligibility.assess(Map.of());
        }
        List<Map<String, Object>> rows = db.queryForList(
                "select coalesce(work_eligibility::text, '{}') as work_eligibility from profiles where id = ?", profileId);
        if (rows.isEmpty()) {
            return WorkEligibility.assess(Map.of());
        }
        Object json = rows.get(0).get("work_eligibility");
        return WorkEligibility.assessJson(json == null ? null : String.valueOf(json));
    }

    private HardFilterResult evaluateInternal(JobRecord job, PreferenceSetRecord prefs, UUID profileId,
                                              WorkEligibility.Assessment knownEligibility,
                                              List<String> allowedCountries, boolean strict, boolean requireDestination) {
        UUID owner = profileId != null ? profileId : (prefs != null ? prefs.profileId() : null);
        if (prefs == null) {
            if (!strict) {
                // No preferences means no preference restriction, but never a waiver of the candidate's own
                // statement that they need sponsorship, nor of the posting's own validity.
                List<HardFilterResult.FilterReason> reasons = new ArrayList<>();
                checkJobValidity(job, reasons);
                if (requireDestination) checkDestination(job, reasons);
                checkSponsorship(job, null, owner, knownEligibility, reasons);
                reasons.sort((a, b) -> a.criterion().compareTo(b.criterion()));
                return reasons.isEmpty() ? HardFilterResult.pass() : HardFilterResult.reject(reasons);
            }
            return HardFilterResult.reject(List.of(new HardFilterResult.FilterReason(
                    "PREFERENCES", "Active preference set required", "NONE",
                    "Strict autonomous eligibility requires an active preference set.")));
        }

        List<HardFilterResult.FilterReason> reasons = new ArrayList<>();

        checkJobValidity(job, reasons);
        if (requireDestination) checkDestination(job, reasons);
        checkTitles(job, prefs, reasons, strict);
        checkLocation(job, prefs, reasons, strict);
        checkAllowedCountries(job, allowedCountries, reasons, strict);
        checkRemoteType(job, prefs, reasons, strict);
        checkEmploymentType(job, prefs, reasons, strict);
        checkExperienceLevel(job, prefs, reasons, strict);
        checkSalaryMin(job, prefs, reasons, strict);
        checkSponsorship(job, prefs, owner, knownEligibility, reasons);
        checkCompanyFilters(job, prefs, reasons);
        checkExcludedKeywords(job, prefs, reasons);

        if (reasons.isEmpty()) {
            return HardFilterResult.pass();
        }

        // Sort by criterion for deterministic output
        reasons.sort((a, b) -> a.criterion().compareTo(b.criterion()));
        return HardFilterResult.reject(reasons);
    }

    // ── Individual filter methods ────────────────────────────────────

    private static final java.util.Set<String> UK_SYNONYMS = java.util.Set.of(
            "uk", "gb", "united kingdom", "great britain", "england", "scotland", "wales", "northern ireland");

    private static final java.util.regex.Pattern UK_PATTERN = java.util.regex.Pattern.compile(
            "\\b(uk|gb|united kingdom|great britain|england|scotland|wales|northern ireland|london|manchester|birmingham|edinburgh|bristol|cambridge|oxford|leeds|glasgow|belfast|cardiff)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private void checkTitles(JobRecord job, PreferenceSetRecord prefs,
                             List<HardFilterResult.FilterReason> reasons, boolean strict) {
        List<String> allowedTitles = prefs.titles();
        if (allowedTitles == null || allowedTitles.isEmpty()) return;

        String jobTitle = job.title();
        if (isBlank(jobTitle)) {
            if (strict) {
                reasons.add(new HardFilterResult.FilterReason(
                        "TITLE",
                        String.join(", ", allowedTitles),
                        "unknown",
                        "Job title is missing; cannot verify role fit automatically."
                ));
            }
            return;
        }

        boolean matched = matchesAnyTitle(jobTitle, allowedTitles);
        if (!matched) {
            reasons.add(new HardFilterResult.FilterReason(
                    "TITLE",
                    String.join(", ", allowedTitles),
                    jobTitle,
                    "Job title '" + jobTitle + "' does not match your preferred titles."
            ));
        }
    }

    public static boolean matchesAnyTitle(String jobTitle, List<String> allowedTitles) {
        if (jobTitle == null || jobTitle.isBlank() || allowedTitles == null || allowedTitles.isEmpty()) {
            return false;
        }
        List<String> expandedAllowed = TitleSynonymRegistry.expandTitles(allowedTitles);
        String jobTitleClean = normalizeTitle(jobTitle);
        for (String allowed : expandedAllowed) {
            if (allowed == null || allowed.isBlank()) continue;
            String allowedClean = normalizeTitle(allowed);
            String wordRegex = "\\b" + java.util.regex.Pattern.quote(allowedClean) + "\\b";
            if (java.util.regex.Pattern.compile(wordRegex).matcher(jobTitleClean).find()) {
                return true;
            }
            String[] tokens = allowedClean.split("\\s+");
            if (tokens.length == 2) {
                String regex = "\\b" + java.util.regex.Pattern.quote(tokens[0]) + "(?:\\s+\\w+)?\\s+" + java.util.regex.Pattern.quote(tokens[1]) + "\\b";
                if (java.util.regex.Pattern.compile(regex).matcher(jobTitleClean).find()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String normalizeTitle(String title) {
        if (title == null) return "";
        return title.toLowerCase(Locale.ROOT)
                .replace("-", " ")
                .replace("/", " ")
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private void checkLocation(JobRecord job, PreferenceSetRecord prefs,
                               List<HardFilterResult.FilterReason> reasons, boolean strict) {
        List<String> allowed = prefs.locationsAllowed();
        if (allowed == null || allowed.isEmpty()) return;

        String city = job.city();
        String country = job.country();
        String locationRaw = job.locationRaw();

        if (isBlank(city) && isBlank(country) && isBlank(locationRaw)) {
            if (strict) {
                reasons.add(new HardFilterResult.FilterReason(
                        "LOCATION",
                        String.join(", ", allowed),
                        "unknown",
                        "Job location is missing; strict auto-apply will not assume location eligibility."
                ));
            }
            return;
        }

        boolean matched = matchesLocation(job, allowed);

        if (!matched) {
            String jobLocation = buildJobLocationString(city, country, locationRaw);
            reasons.add(new HardFilterResult.FilterReason(
                    "LOCATION",
                    String.join(", ", allowed),
                    jobLocation,
                    "Job location '" + jobLocation + "' is not in your allowed locations."
            ));
        }
    }

    private void checkAllowedCountries(JobRecord job, List<String> allowedCountries,
                                       List<HardFilterResult.FilterReason> reasons, boolean strict) {
        if (allowedCountries == null || allowedCountries.isEmpty()) return;
        String city = job.city();
        String country = job.country();
        String locationRaw = job.locationRaw();
        if (isBlank(city) && isBlank(country) && isBlank(locationRaw)) {
            if (strict) {
                reasons.add(new HardFilterResult.FilterReason(
                        "COUNTRY",
                        String.join(", ", allowedCountries),
                        "unknown",
                        "Job country is missing; strict auto-apply requires a verified allowed country."
                ));
            }
            return;
        }
        if (!matchesLocation(job, allowedCountries)) {
            String jobLocation = buildJobLocationString(city, country, locationRaw);
            reasons.add(new HardFilterResult.FilterReason(
                    "COUNTRY",
                    String.join(", ", allowedCountries),
                    jobLocation,
                    "Job location '" + jobLocation + "' is outside allowed countries."
            ));
        }
    }

    public static boolean matchesLocation(JobRecord job, List<String> allowedLocations) {
        if (allowedLocations == null || allowedLocations.isEmpty()) return true;

        String city = job.city();
        String country = job.country();
        String locationRaw = job.locationRaw();

        if (isBlank(city) && isBlank(country) && isBlank(locationRaw)) return true;

        boolean hasUkPref = allowedLocations.stream()
                .anyMatch(l -> l != null && UK_SYNONYMS.contains(l.trim().toLowerCase(Locale.ROOT)));

        if (hasUkPref && isUkLocation(city, country, locationRaw, job.remoteType())) {
            return true;
        }

        return allowedLocations.stream().anyMatch(loc -> {
            if (loc == null || loc.isBlank()) return false;
            String locLower = loc.toLowerCase(Locale.ROOT).trim();
            return equalsIgnoreCase(locLower, city)
                    || equalsIgnoreCase(locLower, country)
                    || containsIgnoreCase(locationRaw, locLower);
        });
    }

    private static boolean isUkLocation(String city, String country, String locationRaw, String remoteType) {
        if (country != null) {
            String c = country.trim().toLowerCase(Locale.ROOT);
            if (UK_SYNONYMS.contains(c)) return true;
        }
        if (city != null && UK_PATTERN.matcher(city).find()) {
            return true;
        }
        if (locationRaw != null && UK_PATTERN.matcher(locationRaw).find()) {
            return true;
        }
        if ("REMOTE".equalsIgnoreCase(remoteType) && (country == null || country.isBlank() || UK_SYNONYMS.contains(country.trim().toLowerCase(Locale.ROOT)))) {
            if (locationRaw == null || locationRaw.isBlank() || locationRaw.equalsIgnoreCase("remote")) {
                return true;
            }
            if (locationRaw.toLowerCase(Locale.ROOT).contains("uk") || locationRaw.toLowerCase(Locale.ROOT).contains("united kingdom")) {
                return true;
            }
        }
        return false;
    }

    private void checkRemoteType(JobRecord job, PreferenceSetRecord prefs,
                                 List<HardFilterResult.FilterReason> reasons, boolean strict) {
        List<String> allowedRemote = prefs.remoteTypes();
        if (allowedRemote == null || allowedRemote.isEmpty()) return;

        String jobRemote = job.remoteType();
        if (isBlank(jobRemote) || "UNKNOWN".equalsIgnoreCase(jobRemote)) {
            if (strict) {
                reasons.add(new HardFilterResult.FilterReason(
                        "REMOTE_TYPE",
                        String.join(", ", allowedRemote),
                        isBlank(jobRemote) ? "unknown" : jobRemote,
                        "Job workplace type is missing; strict auto-apply requires confirmed workplace compatibility."
                ));
            }
            return;
        }

        boolean matched = allowedRemote.stream()
                .anyMatch(r -> r.equalsIgnoreCase(jobRemote));

        if (!matched) {
            reasons.add(new HardFilterResult.FilterReason(
                    "REMOTE_TYPE",
                    String.join(", ", allowedRemote),
                    jobRemote,
                    "Job workplace type '" + jobRemote + "' does not match your preference."
            ));
        }
    }

    private void checkEmploymentType(JobRecord job, PreferenceSetRecord prefs,
                                     List<HardFilterResult.FilterReason> reasons, boolean strict) {
        List<String> allowedTypes = prefs.employmentTypes();
        if (allowedTypes == null || allowedTypes.isEmpty()) return;

        String jobType = job.employmentType();
        if (isBlank(jobType)) {
            if (strict) {
                reasons.add(new HardFilterResult.FilterReason(
                        "EMPLOYMENT_TYPE",
                        String.join(", ", allowedTypes),
                        "unknown",
                        "Job employment type is missing; strict auto-apply requires confirmed employment type."
                ));
            }
            return;
        }

        boolean matched = allowedTypes.stream()
                .anyMatch(t -> t.equalsIgnoreCase(jobType));

        if (!matched) {
            reasons.add(new HardFilterResult.FilterReason(
                    "EMPLOYMENT_TYPE",
                    String.join(", ", allowedTypes),
                    jobType,
                    "Job employment type '" + jobType + "' does not match your preference."
            ));
        }
    }

    private void checkExperienceLevel(JobRecord job, PreferenceSetRecord prefs,
                                      List<HardFilterResult.FilterReason> reasons, boolean strict) {
        List<String> allowedLevels = prefs.experienceLevels();
        if (allowedLevels == null || allowedLevels.isEmpty()) return;

        String jobLevel = job.experienceLevel();
        if (isBlank(jobLevel)) {
            if (strict) {
                reasons.add(new HardFilterResult.FilterReason(
                        "EXPERIENCE_LEVEL",
                        String.join(", ", allowedLevels),
                        "unknown",
                        "Job experience level is missing; strict auto-apply requires confirmed seniority fit."
                ));
            }
            return;
        }

        boolean matched = allowedLevels.stream()
                .anyMatch(l -> l.equalsIgnoreCase(jobLevel));

        if (!matched) {
            reasons.add(new HardFilterResult.FilterReason(
                    "EXPERIENCE_LEVEL",
                    String.join(", ", allowedLevels),
                    jobLevel,
                    "Job experience level '" + jobLevel + "' does not match your preference."
            ));
        }
    }

    /**
     * Whether the posting can meet {@code salaryMinGbp}: false only when its salary is comparable
     * ({@link SalaryComparison}) and its annual GBP upper bound is below the minimum. A salary that is absent or
     * cannot be compared is not a mismatch here (lenient); strict evaluation refuses it in {@link #checkSalaryMin}.
     */
    public static boolean matchesSalary(JobRecord job, Long salaryMinGbp) {
        if (salaryMinGbp == null || salaryMinGbp <= 0) return true;
        SalaryComparison.Result salary = SalaryComparison.of(job);
        return !salary.comparable() || salary.annualUpperBound().compareTo(BigDecimal.valueOf(salaryMinGbp)) >= 0;
    }

    private void checkSalaryMin(JobRecord job, PreferenceSetRecord prefs,
                                List<HardFilterResult.FilterReason> reasons, boolean strict) {
        Long minSalary = prefs.salaryMinGbp();
        if (minSalary == null || minSalary <= 0) return;

        SalaryComparison.Result salary = SalaryComparison.of(job);
        if (!salary.comparable()) {
            if (strict) {
                reasons.add(new HardFilterResult.FilterReason(
                        "SALARY_MIN",
                        ">= " + minSalary + " GBP a year",
                        salary.state() == SalaryComparison.State.NO_SALARY ? "unknown" : "not comparable",
                        "Robin cannot confirm the salary meets your minimum of " + minSalary + " GBP a year: "
                                + salary.reason() + "."
                ));
            }
            return;
        }

        BigDecimal upperBound = salary.annualUpperBound();
        if (upperBound.compareTo(BigDecimal.valueOf(minSalary)) < 0) {
            String shown = upperBound.stripTrailingZeros().toPlainString();
            reasons.add(new HardFilterResult.FilterReason(
                    "SALARY_MIN",
                    ">= " + minSalary + " GBP a year",
                    shown + " GBP a year",
                    "Job salary (" + shown + " GBP a year, " + salary.reason() + ") is below your minimum ("
                            + minSalary + " GBP a year)."
            ));
        }
    }

    /** Postings unseen by discovery for this many days are stale (the same rule the review queue and feed use). */
    public static final int STALE_AFTER_DAYS = 30;

    /** A removed, archived or stale posting is not a job anyone can be matched with or apply to. */
    private void checkJobValidity(JobRecord job, List<HardFilterResult.FilterReason> reasons) {
        if (job.deletedAt() != null) {
            reasons.add(new HardFilterResult.FilterReason("JOB_VALIDITY", "live posting", "removed",
                    "This posting has been removed."));
        } else if ("ARCHIVED".equalsIgnoreCase(job.status())) {
            reasons.add(new HardFilterResult.FilterReason("JOB_VALIDITY", "live posting", "archived",
                    "This posting has been archived."));
        } else if (job.lastSeenAt() != null
                && job.lastSeenAt().isBefore(java.time.Instant.now().minus(java.time.Duration.ofDays(STALE_AFTER_DAYS)))) {
            reasons.add(new HardFilterResult.FilterReason("JOB_VALIDITY", "seen within " + STALE_AFTER_DAYS + " days",
                    "stale", "This posting has not been seen for " + STALE_AFTER_DAYS
                            + "+ days; it may have closed. Refresh it first."));
        }
    }

    /** An application needs somewhere to go: an http(s) application URL. */
    private void checkDestination(JobRecord job, List<HardFilterResult.FilterReason> reasons) {
        String url = job.applicationUrl();
        boolean valid = false;
        if (url != null && !url.isBlank()) {
            try {
                java.net.URI uri = java.net.URI.create(url.trim());
                valid = uri.getHost() != null
                        && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()));
            } catch (IllegalArgumentException e) {
                valid = false;
            }
        }
        if (!valid) {
            reasons.add(new HardFilterResult.FilterReason("DESTINATION", "http(s) application URL",
                    url == null || url.isBlank() ? "none" : "invalid",
                    "This posting has no valid application URL, so no application can be made for it."));
        }
    }

    /**
     * Sponsorship is required when the preference policy says so ({@code SPONSORSHIP_REQUIRED}) OR the
     * candidate's own profile says they need it; a {@code SHOW_ALL} policy never overrides the profile.
     * For such a candidate only trustworthy evidence of a sponsor licence ({@link SponsorshipEvidence})
     * passes. A recorded lack of licence, and unknown or unverified sponsorship, are both refused, in lenient
     * and strict evaluation alike: missing evidence is never treated as eligibility.
     */
    private void checkSponsorship(JobRecord job, PreferenceSetRecord prefs, UUID profileId,
                                  WorkEligibility.Assessment knownEligibility,
                                  List<HardFilterResult.FilterReason> reasons) {
        String policy = prefs == null ? null : prefs.sponsorshipPolicy();
        SponsorshipNeed sponsorshipNeed = knownEligibility != null
                ? sponsorshipNeed(policy, knownEligibility)
                : sponsorshipNeed(policy, profileId);
        if (!sponsorshipNeed.required()) return;

        String need = sponsorshipNeed.byProfile()
                ? "Your profile states you require visa sponsorship"
                : "You require visa sponsorship";
        SponsorshipEvidence.Result evidence = SponsorshipEvidence.forCompany(db, job.companyId());
        switch (evidence.level()) {
            case LICENSED -> {
            }
            case NOT_LICENSED -> reasons.add(new HardFilterResult.FilterReason(
                    "SPONSORSHIP",
                    "Sponsorship required",
                    "Company does not hold a sponsor licence",
                    need + ", but this company is recorded as not holding a sponsor licence."));
            case UNKNOWN -> reasons.add(new HardFilterResult.FilterReason(
                    "SPONSORSHIP",
                    "Confirmed sponsor licence",
                    UNVERIFIED_SPONSORSHIP,
                    need + ", but this employer's sponsor licence is unverified: " + evidence.reason() + "."));
        }
    }

    /** The {@code actual} value of a SPONSORSHIP reason whose employer evidence is unknown (not a recorded refusal). */
    public static final String UNVERIFIED_SPONSORSHIP = "unverified";

    /** Whether the candidate requires sponsorship, and from which statement: their own profile, their policy, or both. */
    public record SponsorshipNeed(boolean byProfile, boolean byPolicy) {
        public boolean required() {
            return byProfile || byPolicy;
        }
    }

    /**
     * The effective sponsorship requirement: the preference policy ({@code SPONSORSHIP_REQUIRED}) OR the candidate's
     * own profile statement. A {@code SHOW_ALL} policy never cancels the profile's statement.
     */
    public SponsorshipNeed sponsorshipNeed(String sponsorshipPolicy, UUID profileId) {
        return sponsorshipNeed(sponsorshipPolicy, candidateEligibility(profileId));
    }

    public static SponsorshipNeed sponsorshipNeed(String sponsorshipPolicy, WorkEligibility.Assessment eligibility) {
        return new SponsorshipNeed(eligibility != null && eligibility.requiresSponsorship(),
                WorkEligibility.policyRequiresSponsorship(sponsorshipPolicy));
    }

    /** A SPONSORSHIP reason raised only because the employer's licence is unverified (never a recorded refusal). */
    public static boolean isUnverifiedSponsorship(HardFilterResult.FilterReason reason) {
        return reason != null && "SPONSORSHIP".equals(reason.criterion())
                && UNVERIFIED_SPONSORSHIP.equals(reason.actual());
    }

    private void checkCompanyFilters(JobRecord job, PreferenceSetRecord prefs,
                                     List<HardFilterResult.FilterReason> reasons) {
        List<String> sizePref = prefs.companySizePref();
        List<String> industryPref = prefs.industryPref();

        boolean hasSize = sizePref != null && !sizePref.isEmpty();
        boolean hasIndustry = industryPref != null && !industryPref.isEmpty();
        if (!hasSize && !hasIndustry) return;

        UUID companyId = job.companyId();
        if (companyId == null) return; // no company link → pass

        List<Map<String, Object>> companyRows = db.queryForList(
                "select size_bucket, industry from companies where id = ?", companyId);
        if (companyRows.isEmpty()) return;

        Map<String, Object> company = companyRows.get(0);

        if (hasSize) {
            String sizeBucket = (String) company.get("size_bucket");
            if (!isBlank(sizeBucket)) {
                boolean matched = sizePref.stream()
                        .anyMatch(s -> s.equalsIgnoreCase(sizeBucket));
                if (!matched) {
                    reasons.add(new HardFilterResult.FilterReason(
                            "COMPANY_SIZE",
                            String.join(", ", sizePref),
                            sizeBucket,
                            "Company size '" + sizeBucket + "' does not match your preference."
                    ));
                }
            }
        }

        if (hasIndustry) {
            String industry = (String) company.get("industry");
            if (!isBlank(industry)) {
                boolean matched = industryPref.stream()
                        .anyMatch(i -> i.equalsIgnoreCase(industry));
                if (!matched) {
                    reasons.add(new HardFilterResult.FilterReason(
                            "INDUSTRY",
                            String.join(", ", industryPref),
                            industry,
                            "Company industry '" + industry + "' does not match your preference."
                    ));
                }
            }
        }
    }

    private void checkExcludedKeywords(JobRecord job, PreferenceSetRecord prefs,
                                       List<HardFilterResult.FilterReason> reasons) {
        List<String> excluded = prefs.keywordsExclude();
        if (excluded == null || excluded.isEmpty()) return;

        String title = job.title() == null ? "" : job.title().toLowerCase(Locale.ROOT);
        String description = job.descriptionText() == null ? "" : job.descriptionText().toLowerCase(Locale.ROOT);
        String combined = title + " " + description;

        List<String> hits = excluded.stream()
                .filter(kw -> combined.contains(kw.toLowerCase(Locale.ROOT)))
                .toList();

        if (!hits.isEmpty()) {
            reasons.add(new HardFilterResult.FilterReason(
                    "EXCLUDED_KEYWORD",
                    "Exclude: " + String.join(", ", excluded),
                    "Found: " + String.join(", ", hits),
                    "Job contains excluded keyword(s): " + String.join(", ", hits) + "."
            ));
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        if (a == null || b == null) return false;
        return a.equalsIgnoreCase(b);
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        if (haystack == null || needle == null) return false;
        return haystack.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static String buildJobLocationString(String city, String country, String locationRaw) {
        if (!isBlank(city) && !isBlank(country)) return city + ", " + country;
        if (!isBlank(city)) return city;
        if (!isBlank(country)) return country;
        if (!isBlank(locationRaw)) return locationRaw;
        return "unknown";
    }
}
