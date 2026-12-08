package com.personal.jobagent.jobs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.common.AutomationMetrics;
import com.personal.jobagent.common.JdbcConversions;
import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.discovery.plan.ExecutionFencedException;
import com.personal.jobagent.discovery.plan.SearchPlanRepository;
import com.personal.jobagent.jobs.rerank.MultiStageReranker;
import com.personal.jobagent.jobs.rerank.RerankResult;
import com.personal.jobagent.notifications.NotificationEvents;
import com.personal.jobagent.notifications.NotificationService;
import org.springframework.beans.factory.annotation.Autowired;
import com.personal.jobagent.preferences.PreferenceSetRecord;
import com.personal.jobagent.preferences.PreferenceSetRepository;
import com.personal.jobagent.preferences.ScoringWeights;
import com.personal.jobagent.profile.ProfileRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Feature 8 producer: the "job matched" moment of the pipeline.
 *
 * <p>Weights a discovered job against the candidate profile using the seven
 * validated {@code scoringWeights} categories ({@code skill, experience,
 * visa, location, salary, career, difficulty} — see
 * {@link com.personal.jobagent.preferences.ScoringWeights}): skill overlap
 * and salary fit are always evaluated; experience, visa and location are
 * evaluated only when the candidate has actually expressed a preference for
 * that dimension (an unconstrained category is excluded from the weighted
 * average entirely, not neutrally scored — see {@link CategoryScore});
 * career and difficulty have no computed signal anywhere in this codebase
 * today and are always excluded, honestly, rather than pretended to be used.
 * Workplace-type (remote/hybrid/onsite) fit is computed and reported for
 * context but is not one of the seven weighted categories — a mismatch there
 * is already a hard filter upstream. Stores the decision on the job row
 * (status SCORED + score metadata) and — when the recommendation is APPLY —
 * emits a JOB_MATCHED event through the transactional outbox so the
 * notification fan-out fires. The outbox append happens in the SAME
 * transaction as the job-row update (TransactionTemplate), preserving the
 * outbox atomicity guarantee: crash before commit loses both, crash after
 * commit delivers the notification via replay.
 *
 * Scoring is deterministic on purpose: the match decision is a
 * reproducible business rule, not an LLM opinion, so notifications and
 * their dedup keys stay stable across replays.
 *
 * <p><b>One eligibility gate.</b> Every evaluation, whichever path calls it
 * (the {@code job.discovered} pipeline or a search-plan run), first runs
 * {@link HardFilterService#evaluate} against the owner's active preference
 * set. A job those preferences exclude is recorded as {@code FILTERED_OUT}
 * with its reasons, is never scored, and emits no {@code JOB_MATCHED}. The
 * search plan's own targeting still shapes the reranker's score afterwards,
 * so a plan can narrow what the candidate's preferences allow but never widen
 * it. Before this gate, a search-plan run relied on the reranker's narrower
 * Stage 1 alone and could store APPLY for a job the preferences excluded
 * (employment type, experience level, company size or industry).
 */
@Service
public class JobMatchService {

    private static final Logger log = LoggerFactory.getLogger(JobMatchService.class);

    /** ≥ APPLY, ≥ REVIEW, otherwise SKIP. */
    static final int APPLY_THRESHOLD = 70;
    static final int REVIEW_THRESHOLD = 50;

    private final JobRepository jobRepository;
    private final ProfileRepository profileRepository;
    private final JdbcTemplate jdbcTemplate;
    private final NotificationService notificationService;
    private final TransactionTemplate transactionTemplate;
    private final AutomationMetrics metrics;
    private final SemanticSkillMatcher semanticSkillMatcher;
    private final ObjectMapper objectMapper;
    private final MultiStageReranker multiStageReranker;
    private final HardFilterService hardFilterService;
    /** Loads the owner's active preferences for the criteria-based (search-plan) entry point. */
    private final PreferenceSetRepository preferenceSetRepository;

    public JobMatchService(JobRepository jobRepository,
                           SemanticSkillMatcher semanticSkillMatcher,
                           ProfileRepository profileRepository,
                           JdbcTemplate jdbcTemplate,
                           NotificationService notificationService,
                           PlatformTransactionManager transactionManager,
                           AutomationMetrics metrics,
                           ObjectMapper objectMapper) {
        this(jobRepository, semanticSkillMatcher, profileRepository, jdbcTemplate,
                notificationService, transactionManager, metrics, objectMapper, null);
    }

    public JobMatchService(JobRepository jobRepository,
                           SemanticSkillMatcher semanticSkillMatcher,
                           ProfileRepository profileRepository,
                           JdbcTemplate jdbcTemplate,
                           NotificationService notificationService,
                           PlatformTransactionManager transactionManager,
                           AutomationMetrics metrics,
                           ObjectMapper objectMapper,
                           MultiStageReranker multiStageReranker) {
        // The hard-filter gate is never optional: these shorter constructors still build one.
        // Without a preference repository the criteria-based entry point fails closed.
        this(jobRepository, semanticSkillMatcher, profileRepository, jdbcTemplate, notificationService,
                transactionManager, metrics, objectMapper, multiStageReranker,
                new HardFilterService(jdbcTemplate), null);
    }

    @Autowired
    public JobMatchService(JobRepository jobRepository,
                           SemanticSkillMatcher semanticSkillMatcher,
                           ProfileRepository profileRepository,
                           JdbcTemplate jdbcTemplate,
                           NotificationService notificationService,
                           PlatformTransactionManager transactionManager,
                           AutomationMetrics metrics,
                           ObjectMapper objectMapper,
                           MultiStageReranker multiStageReranker,
                           HardFilterService hardFilterService,
                           PreferenceSetRepository preferenceSetRepository) {
        this.jobRepository = jobRepository;
        this.profileRepository = profileRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.notificationService = notificationService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.metrics = metrics;
        this.semanticSkillMatcher = semanticSkillMatcher;
        this.objectMapper = objectMapper;
        this.multiStageReranker = multiStageReranker;
        this.hardFilterService = java.util.Objects.requireNonNull(hardFilterService, "hardFilterService");
        this.preferenceSetRepository = preferenceSetRepository;
    }

    @Autowired(required = false)
    private SearchPlanRepository searchPlanRepository;

    public void setSearchPlanRepository(SearchPlanRepository searchPlanRepository) {
        this.searchPlanRepository = searchPlanRepository;
    }

    public record MatchResult(UUID jobId, int overall, String recommendation,
                              double skillOverlap, double remoteFit, double salaryFit,
                              double experienceFit, double visaFit, double locationFit,
                              boolean notified) {
    }

    /**
     * One weighted category's contribution to {@code overall}. A null
     * {@code score} means "not applicable" — the category is excluded from
     * BOTH the weighted sum and the total weight it is normalised against,
     * not neutrally scored at 0.5. This is what keeps a sparse-preference
     * profile (most or all optional constraints unset) from having its
     * score capped below what its one or two actual signals (skill, salary
     * — see {@link #evaluateMatch}, which treats those two as always
     * applicable) would otherwise earn: excluding "nothing was asked"
     * redistributes that category's weight across the categories that DO
     * have something to say, the same direction
     * {@code HardFilterService} already takes — an unconstrained filter
     * passes rather than penalising.
     */
    private record CategoryScore(String key, int weight, Double score) {
        static CategoryScore applicable(String key, int weight, double score) {
            return new CategoryScore(key, weight, score);
        }
        static CategoryScore notApplicable(String key, int weight) {
            return new CategoryScore(key, weight, null);
        }
    }

    /** The documented default (architecture doc §A3.5 / V002 seed) — used whenever a profile has no
     *  active preference set, or its scoringWeights is missing/invalid. */
    private static final Map<String, Integer> DEFAULT_WEIGHTS = Map.of(
            "skill", 30, "experience", 15, "visa", 20, "location", 10,
            "salary", 10, "career", 10, "difficulty", 5);

    /**
     * @param preferences the candidate's active preference set — salary floor, allowed experience
     *                    levels/locations/remote types, sponsorship policy, and the configured
     *                    {@code scoringWeights} all come from here; {@code null} means no active
     *                    preference set exists yet (every candidate-side constraint is then
     *                    treated as unset, and the documented default weights apply).
     */
    public MatchResult evaluateMatch(UUID jobId, UUID profileId, PreferenceSetRecord preferences) {
        return evaluateMatch(jobId, profileId, preferences, null, null);
    }

    /**
     * Evaluates a job match under optional search plan execution lease fencing.
     * When searchPlanId and executionOwnerToken are supplied, atomically verifies that
     * the worker holds an active lease via FOR NO KEY UPDATE lock on search_plans before
     * performing any job_matches or outbox writes.
     */
    public MatchResult evaluateMatch(UUID jobId, UUID profileId, PreferenceSetRecord preferences,
                                     UUID searchPlanId, UUID executionOwnerToken) {
        if (preferences != null && preferences.profileId() != null && !preferences.profileId().equals(profileId)) {
            throw new IllegalArgumentException("preference set does not belong to profile " + profileId);
        }
        EffectiveMatchingCriteria criteria = EffectiveMatchingCriteria.fromPreferences(profileId, preferences);
        return evaluate(jobId, profileId, preferences, criteria, searchPlanId, executionOwnerToken);
    }

    /**
     * Evaluates a job match under effective criteria and optional search plan execution lease fencing.
     * The criteria shape the score; eligibility is always gated by the owner's own active preference set,
     * loaded here, so plan targeting can narrow what the preferences allow but never widen it.
     */
    public MatchResult evaluateMatch(UUID jobId, UUID profileId, EffectiveMatchingCriteria criteria,
                                     UUID searchPlanId, UUID executionOwnerToken) {
        if (preferenceSetRepository == null) {
            throw new IllegalStateException("PreferenceSetRepository is required to gate a criteria-based match");
        }
        PreferenceSetRecord active = preferenceSetRepository.findActiveByProfileId(profileId).orElse(null);
        return evaluate(jobId, profileId, active, criteria, searchPlanId, executionOwnerToken);
    }

    private MatchResult evaluate(UUID jobId, UUID profileId, PreferenceSetRecord gatePreferences,
                                 EffectiveMatchingCriteria criteria, UUID searchPlanId, UUID executionOwnerToken) {
        if ((searchPlanId == null) != (executionOwnerToken == null)) {
            throw new IllegalArgumentException("searchPlanId and executionOwnerToken must both be provided or both be null");
        }
        if (searchPlanId != null && executionOwnerToken != null && searchPlanRepository == null) {
            throw new IllegalStateException("SearchPlanRepository is required for fenced match evaluation");
        }
        if (criteria == null) {
            criteria = EffectiveMatchingCriteria.fromPreferences(profileId, null);
        }

        JobRecord job = (searchPlanId == null ? jobRepository.findById(jobId) : jobRepository.findForDiscoveryMatch(jobId))
                .orElseThrow(() -> new IllegalArgumentException("Job not found: " + jobId));

        // The single eligibility gate (see the class javadoc): the same HardFilterService check the
        // job.discovered pipeline runs, applied here so no entry point can score past it.
        HardFilterResult gate = hardFilterService.evaluate(job, gatePreferences);
        if (!gate.passed()) {
            return recordFilteredOut(jobId, profileId, gate, searchPlanId, executionOwnerToken);
        }

        List<String> allowedRemoteTypes = criteria.remoteTypes();
        List<String> allowedExperienceLevels = criteria.experienceLevels();
        List<String> allowedLocations = criteria.locationsAllowed();
        List<String> allowedTitles = criteria.titles();
        String sponsorshipPolicy = criteria.sponsorshipPolicy();
        Number desiredSalaryMin = criteria.salaryMinGbp();

        Map<String, Integer> weights = resolveWeights(criteria.scoringWeights());

        SkillOverlap skillOverlap = computeSkillOverlap(job, profileId);
        double remoteFit = computeRemoteFit(job, allowedRemoteTypes);
        double salaryFit = computeSalaryFit(job, desiredSalaryMin);
        CategoryScore experience = computeExperienceCategory(job, allowedExperienceLevels, weights);
        CategoryScore visa = computeVisaCategory(job, sponsorshipPolicy, weights);
        CategoryScore location = computeLocationCategory(job, allowedLocations, weights);

        List<CategoryScore> categories = List.of(
                CategoryScore.applicable("skill", weights.get("skill"), skillOverlap.ratio()),
                experience,
                visa,
                location,
                CategoryScore.applicable("salary", weights.get("salary"), salaryFit),
                // "career" and "difficulty" have no computed signal anywhere in this
                // codebase today — never silently pretended to be used (see
                // CategoryScore's own javadoc): always excluded, their configured
                // weight redistributed across whichever categories above DO have
                // something to say, exactly like an unset candidate preference.
                CategoryScore.notApplicable("career", weights.get("career")),
                CategoryScore.notApplicable("difficulty", weights.get("difficulty")));
        int overall = weightedOverall(categories);
        String recommendation = overall >= APPLY_THRESHOLD ? "APPLY"
                : overall >= REVIEW_THRESHOLD ? "REVIEW" : "SKIP";

        RerankResult rerankResult = multiStageReranker != null
                ? multiStageReranker.rerank(job, profileId, criteria)
                : null;

        // Authoritative decision: when MultiStageReranker is available, its multi-stage
        // evaluation is authoritative for score, recommendation, and eligibility.
        // An absolutely ineligible job (Stage 1 failed) is strictly forced to score 0 and SKIP.
        final int finalScore;
        final String finalRecommendation;
        if (rerankResult != null) {
            if (!rerankResult.eligible()) {
                finalScore = 0;
                finalRecommendation = "SKIP";
            } else {
                finalScore = rerankResult.overallScore();
                finalRecommendation = rerankResult.recommendation();
            }
        } else {
            finalScore = overall;
            finalRecommendation = recommendation;
        }

        // Persist the decision + emit the event atomically.
        boolean notified = Boolean.TRUE.equals(transactionTemplate.execute(tx -> {
            // Fencing guard: verify lease ownership before performing any job_matches or outbox writes
            if (searchPlanId != null && executionOwnerToken != null) {
                searchPlanRepository.assertLeaseOwnership(searchPlanId, executionOwnerToken);
            }

            // The decision belongs to (job, profile) — it is a function of THIS
            // candidate's skills and preferences — so it is stored against the
            // owner in job_matches, not on the shared jobs row where a second
            // candidate scoring the same posting would overwrite the first
            // (V022 moved it out; that is what those three columns used to be).
            jdbcTemplate.update("""
                    insert into job_matches (profile_id, job_id, score, recommendation, breakdown, scored_at)
                    values (?, ?, ?, ?, ?::jsonb, now())
                    on conflict (profile_id, job_id) do update set
                        score = excluded.score,
                        recommendation = excluded.recommendation,
                        breakdown = excluded.breakdown,
                        scored_at = now()
                    """,
                    profileId,
                    jobId,
                    finalScore,
                    finalRecommendation,
                    breakdownJson(job, finalScore, finalRecommendation, skillOverlap, remoteFit, salaryFit,
                            desiredSalaryMin, allowedRemoteTypes, allowedTitles, experience, visa, location, categories, rerankResult));

            // Catalogue-level marker only: "this posting has been evaluated".
            // Shared on purpose and carrying no candidate data, which is why it
            // stays on the shared row while the decision itself does not.
            jdbcTemplate.update("""
                    update jobs set status = 'SCORED'
                    where id = ? and status in ('DISCOVERED','ANALYSED')
                    """, jobId);

            if (!"APPLY".equals(finalRecommendation)) {
                return false;
            }

            Map<String, Object> payload = new HashMap<>();
            payload.put("job_id", jobId.toString());
            // Explicit owner: this event aggregates on the JOB, which is shared
            // between candidates, so the fan-out cannot derive the recipient from
            // the aggregate and would otherwise file the notification as a
            // system notice nobody sees.
            payload.put("profile_id", profileId.toString());
            payload.put("job_title", job.title());
            payload.put("company", job.companyNameRaw() != null ? job.companyNameRaw() : "");
            payload.put("score", finalScore);
            payload.put("recommendation", finalRecommendation);
            payload.put("message", "New job match — " + job.title()
                    + (job.companyNameRaw() != null ? " at " + job.companyNameRaw() : ""));
            payload.put("detail", "Scored " + finalScore + "/100 (skills "
                    + Math.round(skillOverlap.ratio() * 100) + "%, remote " + Math.round(remoteFit * 100)
                    + "%, salary " + Math.round(salaryFit * 100) + "%)");

            notificationService.emit(new NotificationService.NotificationCommand(
                    NotificationEvents.JOB_MATCHED,
                    "JOB",
                    jobId,
                    payload,
                    UuidV7.generate(),
                    null));
            return true;
        }));

        metrics.matchRecorded(finalRecommendation);
        log.info("Job {} matched: score={} recommendation={} notified={}", jobId, finalScore, finalRecommendation, notified);
        return new MatchResult(jobId, finalScore, finalRecommendation, skillOverlap.ratio(), remoteFit, salaryFit,
                experience.score() == null ? 0.5 : experience.score(),
                visa.score() == null ? 0.5 : visa.score(),
                location.score() == null ? 0.5 : location.score(),
                notified);
    }

    /**
     * Stores a hard-filter exclusion for this owner: score 0, {@code FILTERED_OUT}, and the reasons, in the
     * same shape {@code ApplicationPipelineService} writes. Lease-fenced like any other match write; the shared
     * {@code jobs} row is left untouched and no event is emitted.
     */
    private MatchResult recordFilteredOut(UUID jobId, UUID profileId, HardFilterResult gate,
                                          UUID searchPlanId, UUID executionOwnerToken) {
        List<Map<String, Object>> reasons = gate.reasons().stream().map(r -> {
            Map<String, Object> reason = new LinkedHashMap<>();
            reason.put("criterion", r.criterion());
            reason.put("expected", r.expected());
            reason.put("actual", r.actual());
            reason.put("message", r.message());
            return reason;
        }).toList();
        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("filtered_out", true);
        breakdown.put("reasons", reasons);
        String breakdownJson = JdbcConversions.toJson(breakdown, objectMapper);

        transactionTemplate.executeWithoutResult(tx -> {
            if (searchPlanId != null && executionOwnerToken != null) {
                searchPlanRepository.assertLeaseOwnership(searchPlanId, executionOwnerToken);
            }
            jdbcTemplate.update("""
                    insert into job_matches (profile_id, job_id, score, recommendation, breakdown, scored_at)
                    values (?, ?, 0, 'FILTERED_OUT', ?::jsonb, now())
                    on conflict (profile_id, job_id) do update set
                        score = 0,
                        recommendation = 'FILTERED_OUT',
                        breakdown = excluded.breakdown,
                        scored_at = now()
                    """, profileId, jobId, breakdownJson);
        });

        metrics.matchRecorded("FILTERED_OUT");
        log.info("Job {} filtered out for profile {} by {} hard preference(s)", jobId, profileId, reasons.size());
        return new MatchResult(jobId, 0, "FILTERED_OUT", 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, false);
    }

    /**
     * Resolves which per-category weights actually apply: the profile's own
     * {@code scoringWeights} when present and valid (re-validated with the
     * same {@link ScoringWeights#validate} the preferences API already
     * enforces at save time — defensive, since this reads whatever is
     * currently persisted, not necessarily what just passed that check), the
     * documented default otherwise. A profile's own weights NEVER widen or
     * narrow which categories exist, only how much each contributes.
     */
    private Map<String, Integer> resolveWeights(Map<String, Object> configured) {
        if (configured == null || configured.isEmpty()) return DEFAULT_WEIGHTS;
        try {
            ScoringWeights.validate(configured);
        } catch (ScoringWeights.ValidationException e) {
            log.warn("Invalid scoringWeights on a preference set ({}); falling back to the default weights", e.getMessage());
            return DEFAULT_WEIGHTS;
        }
        Map<String, Integer> resolved = new HashMap<>();
        for (Map.Entry<String, Object> entry : configured.entrySet()) {
            resolved.put(entry.getKey(), ((Number) entry.getValue()).intValue());
        }
        return resolved;
    }

    /**
     * The weighted average over only the APPLICABLE categories — see
     * {@link CategoryScore}'s own javadoc for why "not applicable" is
     * excluded rather than neutrally scored. The {@code totalWeight == 0}
     * branch is a defensive fallback only: skill and salary are always
     * applicable in {@link #evaluateMatch}, so in practice every call has at
     * least some weight to normalise against.
     */
    private static int weightedOverall(List<CategoryScore> categories) {
        double totalWeight = 0;
        double weightedSum = 0;
        for (CategoryScore category : categories) {
            if (category.score() == null) continue;
            totalWeight += category.weight();
            weightedSum += category.weight() * category.score();
        }
        double fraction = totalWeight > 0 ? weightedSum / totalWeight : 0.5;
        return (int) Math.round(100 * fraction);
    }

    /** Deterministic skill overlap plus the evidence behind it. */
    private record SkillOverlap(double ratio, List<String> matchedSkills, List<String> missingSkills, int listedSkills, boolean candidateHasSkills) {}

    private SkillOverlap computeSkillOverlap(JobRecord job, UUID profileId) {
        if (job.skillsExtracted() == null || job.skillsExtracted().isEmpty()) {
            return new SkillOverlap(0.5, List.of(), List.of(), 0, true); // unknown requirements — neutral, not zero
        }
        // Collect candidate skills as their original names (not lower-cased)
        // so the semantic matcher can report them meaningfully.
        // Confirmed Master Profile skills only, the same source the reranker scores from.
        Set<String> candidateSkills = profileRepository.findConfirmedSkills(profileId).stream()
                .map(s -> s.name() == null ? "" : s.name().trim())
                .filter(s -> !s.isEmpty())
                .collect(java.util.stream.Collectors.toSet());
        if (candidateSkills.isEmpty()) {
            return new SkillOverlap(0.0, List.of(), job.skillsExtracted(), job.skillsExtracted().size(), false);
        }

        // Delegate to the three-tier semantic matcher (exact → synonym → LLM).
        SemanticSkillMatcher.SemanticOverlap overlap =
                semanticSkillMatcher.computeOverlap(job.skillsExtracted(), candidateSkills);

        List<String> matchedSkillNames = overlap.matches().stream()
                .map(m -> m.candidateSkill())
                .toList();

        Set<String> matchedJobSkills = overlap.matches().stream()
                .map(m -> m.jobSkill().toLowerCase(Locale.ROOT).trim())
                .collect(java.util.stream.Collectors.toSet());

        List<String> missingSkills = job.skillsExtracted().stream()
                .filter(js -> js != null && !matchedJobSkills.contains(js.toLowerCase(Locale.ROOT).trim()))
                .toList();

        return new SkillOverlap(overlap.ratio(), matchedSkillNames, missingSkills,
                overlap.jobSkillCount(), overlap.candidateHasSkills());
    }

    /**
     * Workplace-type (remote/hybrid/onsite) fit. Reported in the breakdown
     * and in {@link MatchResult} for context, but deliberately NOT one of
     * the seven weighted {@code scoringWeights} categories — it has no
     * named slot in that contract, and a mismatch here is already enforced
     * upstream as a hard filter ({@code HardFilterService#checkRemoteType})
     * when the candidate has expressed a remote-type preference, so folding
     * it into the soft score too would be redundant with that hard gate.
     */
    private double computeRemoteFit(JobRecord job, List<String> allowedRemoteTypes) {
        if (allowedRemoteTypes == null || allowedRemoteTypes.isEmpty()) return 0.5;
        String jobRemote = job.remoteType();
        if (jobRemote == null || jobRemote.isBlank() || "UNKNOWN".equalsIgnoreCase(jobRemote)) return 0.5;
        boolean matched = allowedRemoteTypes.stream().anyMatch(r -> r.equalsIgnoreCase(jobRemote));
        return matched ? 1.0 : 0.0;
    }

    /**
     * The "experience" category: not applicable unless the candidate has
     * named at least one acceptable experience level (an unconstrained
     * candidate has nothing for this dimension to evaluate, exactly like an
     * unconstrained {@code HardFilterService} check passes rather than
     * penalising). When applicable, a job that does not declare its own
     * experience level is scored neutral — genuinely unknown, not a mismatch.
     */
    private CategoryScore computeExperienceCategory(JobRecord job, List<String> allowedExperienceLevels,
                                                     Map<String, Integer> weights) {
        int weight = weights.get("experience");
        if (allowedExperienceLevels == null || allowedExperienceLevels.isEmpty()) {
            return CategoryScore.notApplicable("experience", weight);
        }
        String jobLevel = job.experienceLevel();
        if (jobLevel == null || jobLevel.isBlank()) {
            SeniorityClassifier.Level fromTitle = SeniorityClassifier.classifyText(job.title());
            if (fromTitle != null) {
                boolean matched = allowedExperienceLevels.stream()
                        .anyMatch(level -> SeniorityClassifier.parseLevel(level) == fromTitle);
                return CategoryScore.applicable("experience", weight, matched ? 1.0 : 0.0);
            }
            return CategoryScore.applicable("experience", weight, 0.5);
        }
        boolean matched = allowedExperienceLevels.stream().anyMatch(level -> level.equalsIgnoreCase(jobLevel));
        return CategoryScore.applicable("experience", weight, matched ? 1.0 : 0.0);
    }

    /**
     * The "location" category: the same "no constraint → not applicable"
     * rule as experience, reusing {@code HardFilterService#checkLocation}'s
     * own city/country/free-text matching so this never disagrees with what
     * the hard filter already decided for the same preference.
     */
    private CategoryScore computeLocationCategory(JobRecord job, List<String> allowedLocations,
                                                   Map<String, Integer> weights) {
        int weight = weights.get("location");
        if (allowedLocations == null || allowedLocations.isEmpty()) {
            return CategoryScore.notApplicable("location", weight);
        }
        String city = job.city();
        String country = job.country();
        String locationRaw = job.locationRaw();
        if (isBlankLocation(city) && isBlankLocation(country) && isBlankLocation(locationRaw)) {
            return CategoryScore.applicable("location", weight, 0.5);
        }
        boolean matched = HardFilterService.matchesLocation(job, allowedLocations);
        return CategoryScore.applicable("location", weight, matched ? 1.0 : 0.0);
    }

    private static boolean isBlankLocation(String s) {
        return s == null || s.isBlank();
    }

    /**
     * The "visa" category: applicable only when the candidate's
     * {@code sponsorshipPolicy} is REQUIRED — {@code HardFilterService}'s
     * own precedent for which policy values are restrictive at all (NONE and
     * SHOW_ALL express no constraint). When applicable, the signal is the
     * most recent per-job LLM sponsorship assessment
     * ({@code job_analyses.sponsorship_status}) — genuinely unavailable
     * (no analysis yet) scores neutral, never a penalty for Robin's own
     * analysis backlog.
     */
    private CategoryScore computeVisaCategory(JobRecord job, String sponsorshipPolicy,
                                              Map<String, Integer> weights) {
        int weight = weights.get("visa");
        if (sponsorshipPolicy == null || sponsorshipPolicy.isBlank()
                || (!"REQUIRED".equalsIgnoreCase(sponsorshipPolicy)
                    && !"SPONSORSHIP_REQUIRED".equalsIgnoreCase(sponsorshipPolicy))) {
            return CategoryScore.notApplicable("visa", weight);
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                select sponsorship_status from job_analyses where job_id = ? order by created_at desc limit 1
                """, job.id());
        if (rows.isEmpty()) {
            return CategoryScore.applicable("visa", weight, 0.5);
        }
        String status = String.valueOf(rows.get(0).get("sponsorship_status"));
        double score = switch (status) {
            case "LIKELY_AVAILABLE" -> 1.0;
            case "POSSIBLE" -> 0.65;
            case "LIKELY_NOT_AVAILABLE" -> 0.15;
            case "NOT_AVAILABLE" -> 0.0;
            default -> 0.5; // UNKNOWN, or any value not in this enum — neutral, never a guess
        };
        return CategoryScore.applicable("visa", weight, score);
    }

    private double computeSalaryFit(JobRecord job, Number desiredSalaryMin) {
        if (job.salaryMax() == null || desiredSalaryMin == null) {
            return 0.5;
        }
        double wanted = desiredSalaryMin.doubleValue();
        if (wanted <= 0) {
            return 1.0;
        }
        double offering = job.salaryMax().doubleValue();
        if (offering >= wanted) {
            return 1.0;
        }
        double ratio = offering / wanted;
        return Math.max(0.0, Math.min(1.0, (ratio - 0.8) / 0.2)); // 0 below 80%, 1 at 100%
    }

    public static double computeTitleFit(JobRecord job, List<String> allowedTitles) {
        if (allowedTitles == null || allowedTitles.isEmpty()) return 1.0;
        String jobTitle = job.title();
        if (jobTitle == null || jobTitle.isBlank()) return 0.5;
        if (HardFilterService.matchesAnyTitle(jobTitle, allowedTitles)) {
            return 1.0;
        }
        String canJob = TitleSynonymRegistry.canonicalise(jobTitle);
        for (String allowed : allowedTitles) {
            if (TitleSynonymRegistry.canonicalise(allowed).equals(canJob)) {
                return 0.85;
            }
        }
        return 0.25;
    }

    /**
     * Persisted, human-readable decision record. Scoring itself is untouched
     * here — this adds the evidence trail the product requires: which
     * factors contributed what, which weights and thresholds produced the
     * recommendation, and an honest sentence about every neutral, missing or
     * not-applicable input (career/difficulty are always the latter — see
     * {@link CategoryScore}). Everything is derived from the same
     * deterministic inputs as the score, so a replay produces an identical
     * explanation.
     */
    private String breakdownJson(JobRecord job, int overall, String recommendation,
                                 SkillOverlap skillOverlap, double remoteFit, double salaryFit,
                                 Number desiredSalaryMin, List<String> allowedRemoteTypes,
                                 List<String> allowedTitles,
                                 CategoryScore experience, CategoryScore visa, CategoryScore location,
                                 List<CategoryScore> categories,
                                 RerankResult rerank) {
        StringBuilder why = new StringBuilder();
        if (skillOverlap.listedSkills() == 0) {
            why.append("The job lists no skills, so skill match was scored neutral (50%). ");
        } else if (!skillOverlap.candidateHasSkills()) {
            why.append("Your profile lists no skills yet, so skill match scored 0% of the ")
                    .append(skillOverlap.listedSkills()).append(" skills the job asks for. ");
        } else if (skillOverlap.matchedSkills().isEmpty()) {
            why.append("None of the ").append(skillOverlap.listedSkills())
                    .append(" skills the job asks for are on your profile. ");
        } else {
            why.append("Robin semantically matched ").append(skillOverlap.matchedSkills().size())
                    .append(" of the ").append(skillOverlap.listedSkills())
                    .append(" skills the job lists (")
                    .append(String.join(", ", skillOverlap.matchedSkills())).append("). ");
        }
        if (allowedRemoteTypes == null || allowedRemoteTypes.isEmpty()) {
            why.append("No remote preference is set on your profile — remote fit was scored neutral and not weighted. ");
        } else {
            why.append(allowedRemoteTypes.stream().anyMatch(r -> r.equalsIgnoreCase(job.remoteType()))
                    ? "The job's workplace type matches your preference (not weighted into the score; enforced as a hard filter). "
                    : "The job's workplace type (" + job.remoteType() + ") does not match your preference. ");
        }
        if (desiredSalaryMin == null) {
            why.append("No salary minimum is set — salary fit was scored neutral. ");
        } else if (job.salaryMax() == null) {
            why.append("The job declares no salary, so salary fit was scored neutral. ");
        } else if (job.salaryMax().doubleValue() >= desiredSalaryMin.doubleValue()) {
            why.append("The offered salary meets your stated minimum. ");
        } else {
            why.append("The offered salary is below your stated minimum. ");
        }
        why.append(experience.score() == null
                ? "No experience-level preference is set — the experience category did not weigh into your score. "
                : "Experience-level fit scored " + Math.round(experience.score() * 100) + "%. ");
        why.append(visa.score() == null
                ? "You have not marked sponsorship as required — the visa category did not weigh into your score. "
                : "Visa/sponsorship fit scored " + Math.round(visa.score() * 100) + "%, from Robin's own per-job assessment. ");
        why.append(location.score() == null
                ? "No location preference is set — the location category did not weigh into your score. "
                : "Location fit scored " + Math.round(location.score() * 100) + "%. ");
        why.append("Career and difficulty are part of your configured weights but have no computed signal yet in Robin "
                + "today, so they never weigh into any score — their weight is redistributed across the categories above.");

        String decision = switch (recommendation) {
            case "APPLY" -> "Score " + overall + " is at or above the APPLY threshold of "
                    + APPLY_THRESHOLD + " — it was passed to your application decision rules, which"
                    + " decide (by approval mode and auto-approval rules) whether it needs your review."
                    + " A match alone never submits an application.";
            case "REVIEW" -> "Score " + overall + " is below the APPLY threshold of " + APPLY_THRESHOLD
                    + " but at or above the REVIEW threshold of " + REVIEW_THRESHOLD
                    + " — nothing was created; you decide from here.";
            default -> "Score " + overall + " is below the REVIEW threshold of " + REVIEW_THRESHOLD
                    + " — no application was created.";
        };

        List<String> highlights = new java.util.ArrayList<>();
        List<String> concerns = new java.util.ArrayList<>();

        if (!skillOverlap.matchedSkills().isEmpty()) {
            highlights.add("Matched " + skillOverlap.matchedSkills().size() + " of "
                    + skillOverlap.listedSkills() + " required skills ("
                    + String.join(", ", skillOverlap.matchedSkills()) + ")");
        }
        if (!skillOverlap.missingSkills().isEmpty()) {
            concerns.add("Missing or unlisted requirements: "
                    + String.join(", ", skillOverlap.missingSkills().stream().limit(5).toList())
                    + (skillOverlap.missingSkills().size() > 5 ? " (+" + (skillOverlap.missingSkills().size() - 5) + " more)" : ""));
        } else if (skillOverlap.candidateHasSkills() && skillOverlap.listedSkills() > 0) {
            highlights.add("100% of listed skill requirements matched");
        }

        if (allowedRemoteTypes != null && !allowedRemoteTypes.isEmpty() && job.remoteType() != null) {
            if (allowedRemoteTypes.stream().anyMatch(r -> r.equalsIgnoreCase(job.remoteType()))) {
                highlights.add("Workplace type (" + job.remoteType() + ") aligns with your preference");
            } else {
                concerns.add("Workplace type (" + job.remoteType() + ") differs from preferred " + String.join("/", allowedRemoteTypes));
            }
        }

        if (desiredSalaryMin != null) {
            if (job.salaryMax() != null && job.salaryMax().doubleValue() >= desiredSalaryMin.doubleValue()) {
                highlights.add("Declared salary meets your stated minimum threshold");
            } else if (job.salaryMax() != null) {
                concerns.add("Declared salary is below your stated minimum threshold");
            } else {
                concerns.add("No salary declared on posting (scored neutral)");
            }
        }

        if (experience.score() != null) {
            if (experience.score() >= 0.8) {
                highlights.add("Experience level requirement aligns with your profile");
            } else if (experience.score() < 0.4) {
                concerns.add("Experience level requirement (" + (job.experienceLevel() != null ? job.experienceLevel() : "unspecified") + ") may not match preference");
            }
        }

        if (visa.score() != null) {
            if (visa.score() >= 0.8) {
                highlights.add("Visa/sponsorship assessment: likely available");
            } else if (visa.score() <= 0.3) {
                concerns.add("Visa/sponsorship assessment: unlikely or not supported");
            }
        }

        // Built as a real Map and serialised through Jackson (not hand-rolled
        // JSON string concatenation) so a candidate-entered skill name or any
        // free-text field containing a backslash, control character or other
        // JSON-significant byte can never produce invalid JSON written into
        // the `job_matches.breakdown` jsonb column — the previous
        // implementation only ever escaped a literal `"`, which is not
        // sufficient for arbitrary user-entered text.
        Map<String, Integer> weights = new LinkedHashMap<>();
        Map<String, Boolean> applicable = new LinkedHashMap<>();
        for (CategoryScore category : categories) {
            weights.put(category.key(), category.weight());
            applicable.put(category.key(), category.score() != null);
        }
        double titleFit = computeTitleFit(job, allowedTitles);
        if (allowedTitles != null && !allowedTitles.isEmpty()) {
            if (titleFit >= 0.8) {
                highlights.add("Job title aligns with your target roles (" + job.title() + ")");
            } else if (titleFit < 0.4) {
                concerns.add("Job title differs from target roles (" + job.title() + ")");
            }
        }

        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("title_fit", Math.round(titleFit * 100));
        breakdown.put("seniority_level", SeniorityClassifier.classifyJob(job.experienceLevel(), job.title()).name());
        breakdown.put("skill_overlap", Math.round(skillOverlap.ratio() * 100));
        breakdown.put("remote_fit", Math.round(remoteFit * 100));
        breakdown.put("salary_fit", Math.round(salaryFit * 100));
        breakdown.put("experience_fit", Math.round((experience.score() == null ? 0.5 : experience.score()) * 100));
        breakdown.put("visa_fit", Math.round((visa.score() == null ? 0.5 : visa.score()) * 100));
        breakdown.put("location_fit", Math.round((location.score() == null ? 0.5 : location.score()) * 100));
        breakdown.put("weights", weights);
        breakdown.put("applicable", applicable);
        breakdown.put("thresholds", Map.of("apply", APPLY_THRESHOLD, "review", REVIEW_THRESHOLD));
        breakdown.put("matched_skills", skillOverlap.matchedSkills());
        breakdown.put("missing_skills", skillOverlap.missingSkills());
        breakdown.put("highlights", highlights);
        breakdown.put("concerns", concerns);
        breakdown.put("why", why.toString());
        breakdown.put("decision", decision);
        if (rerank != null) {
            breakdown.put("stage_scores", rerank.stageScores());
            breakdown.put("rerank_narrative", rerank.narrativeWhy());
        }
        return JdbcConversions.toJson(breakdown, objectMapper);
    }
}
