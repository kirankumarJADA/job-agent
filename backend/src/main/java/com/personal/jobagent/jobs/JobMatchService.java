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
    static final int APPLY_THRESHOLD = MultiStageReranker.APPLY_THRESHOLD;
    static final int REVIEW_THRESHOLD = MultiStageReranker.REVIEW_THRESHOLD;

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
        // The reranker IS the scoring model; the shorter constructors build the same one.
        this.multiStageReranker = multiStageReranker != null ? multiStageReranker
                : new MultiStageReranker(profileRepository, semanticSkillMatcher, jdbcTemplate);
        this.hardFilterService = java.util.Objects.requireNonNull(hardFilterService, "hardFilterService");
        this.preferenceSetRepository = preferenceSetRepository;
    }

    @Autowired(required = false)
    private SearchPlanRepository searchPlanRepository;

    public void setSearchPlanRepository(SearchPlanRepository searchPlanRepository) {
        this.searchPlanRepository = searchPlanRepository;
    }

    /**
     * The stored outcome: the score and recommendation, and the factors exactly as they entered the score
     * (empty when the job was filtered out). {@link #factor} gives one factor's applied score.
     */
    public record MatchResult(UUID jobId, int overall, String recommendation,
                              List<com.personal.jobagent.jobs.rerank.ScoreFactor> factors, boolean notified) {
        /** The applied 0..1 score of {@code key}, or null when that factor did not enter the score. */
        public Double factor(String key) {
            return factors.stream().filter(f -> f.key().equals(key) && f.applied())
                    .map(com.personal.jobagent.jobs.rerank.ScoreFactor::score).findFirst().orElse(null);
        }
    }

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

        // The single eligibility gate (see the class javadoc): the same HardFilterService check every other
        // entry point runs, applied here so no entry point can score past it. The candidate's work eligibility is
        // read once and shared by the gate and the scorer.
        com.personal.jobagent.profile.WorkEligibility.Assessment eligibility = hardFilterService.candidateEligibility(profileId);
        HardFilterResult gate = hardFilterService.evaluate(job, gatePreferences, profileId, eligibility);
        if (!gate.passed()) {
            return recordFilteredOut(jobId, profileId, gate, searchPlanId, executionOwnerToken);
        }

        // ONE scoring model: MultiStageReranker. Its Stage 1 applies the plan's own (narrower) targeting; the
        // factors it returns are exactly what produced the score, and they are what is stored and explained.
        final RerankResult rerankResult = multiStageReranker.rerank(job, profileId, criteria, eligibility);
        final int finalScore = rerankResult.eligible() ? rerankResult.overallScore() : 0;
        final String finalRecommendation = rerankResult.eligible() ? rerankResult.recommendation() : "SKIP";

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
                    breakdownJson(job, finalScore, finalRecommendation, rerankResult));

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
            payload.put("detail", "Scored " + finalScore + "/100 (" + rerankResult.factors().stream()
                    .filter(com.personal.jobagent.jobs.rerank.ScoreFactor::applied)
                    .map(f -> f.label().toLowerCase(java.util.Locale.ROOT) + " " + Math.round(f.score() * 100) + "%")
                    .collect(java.util.stream.Collectors.joining(", ")) + ")");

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
        return new MatchResult(jobId, finalScore, finalRecommendation, rerankResult.factors(), notified);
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
        return new MatchResult(jobId, 0, "FILTERED_OUT", List.of(), false);
    }

    /** The formula every stored score is computed with (see {@link com.personal.jobagent.jobs.rerank.ScoreFactor#overall}). */
    public static final String SCORE_FORMULA = "round(100 × Σ(weight × score) ÷ Σ(weight)) over the applied factors; "
            + com.personal.jobagent.jobs.rerank.ScoreFactor.NO_EVIDENCE_SCORE + " when no factor applies";

    /**
     * The stored explanation, built ONLY from the factors that produced the score: the same weights, the same
     * applied flags, the same scores. A job disqualified by the plan's own targeting (reranker Stage 1) is stored
     * as SKIP with its reasons and no factors.
     */
    private String breakdownJson(JobRecord job, int overall, String recommendation, RerankResult rerank) {
        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("score", overall);
        breakdown.put("recommendation", recommendation);
        breakdown.put("thresholds", Map.of("apply", APPLY_THRESHOLD, "review", REVIEW_THRESHOLD));
        if (!rerank.eligible()) {
            breakdown.put("excluded_by_search_targeting", true);
            breakdown.put("reasons", rerank.concerns());
            breakdown.put("why", rerank.narrativeWhy());
            breakdown.put("decision", "This job does not meet the search plan's own targeting, so it was not scored.");
            return JdbcConversions.toJson(breakdown, objectMapper);
        }
        breakdown.put("formula", SCORE_FORMULA);
        List<Map<String, Object>> factors = new java.util.ArrayList<>();
        Map<String, Integer> weights = new LinkedHashMap<>();
        Map<String, Boolean> applicable = new LinkedHashMap<>();
        for (var f : rerank.factors()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", f.key());
            row.put("label", f.label());
            row.put("weight", f.weight());
            row.put("applied", f.applied());
            row.put("score", f.applied() ? (Object) Math.round(f.score() * 100) : null);
            row.put("value", f.applied() ? f.score() : null); // exact, so the score can be recomputed from this row
            row.put("basis", f.basis());
            factors.add(row);
            weights.put(f.key(), f.weight());
            applicable.put(f.key(), f.applied());
        }
        breakdown.put("factors", factors);
        breakdown.put("weights", weights);
        breakdown.put("applicable", applicable);
        // Flat per-factor percentages for older readers; present only for factors that entered the score.
        putFactor(breakdown, "skill_overlap", rerank.factorScore("skill"));
        putFactor(breakdown, "title_fit", rerank.factorScore("title"));
        putFactor(breakdown, "experience_fit", rerank.factorScore("experience"));
        putFactor(breakdown, "salary_fit", rerank.factorScore("salary"));
        putFactor(breakdown, "visa_fit", rerank.factorScore("visa"));
        SeniorityClassifier.Level level = SeniorityClassifier.classifyJobOrNull(job.experienceLevel(), job.title());
        breakdown.put("seniority_level", level == null ? "UNSTATED" : level.name());
        breakdown.put("matched_skills", rerank.matchedSkills());
        // How each posting skill was matched: to which CONFIRMED skill, by the same name or a curated synonym.
        breakdown.put("skill_matches", rerank.skillEvidence().stream().map(e -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("posting_skill", e.postingSkill());
            row.put("confirmed_skill", e.confirmedSkill());
            row.put("how", e.how());
            return row;
        }).toList());
        breakdown.put("skill_matching", "Only skills you have confirmed on your profile count, matched by the same "
                + "name or Robin's curated synonym list. " + MultiStageReranker.AI_SIMILARITY_NOTE);
        breakdown.put("missing_skills", rerank.missingSkills());
        breakdown.put("highlights", rerank.highlights());
        breakdown.put("concerns", rerank.concerns());
        breakdown.put("why", rerank.narrativeWhy());
        breakdown.put("decision", switch (recommendation) {
            case "APPLY" -> "Score " + overall + " is at or above the APPLY threshold of "
                    + APPLY_THRESHOLD + " — it was passed to your application decision rules, which"
                    + " decide (by approval mode and auto-approval rules) whether it needs your review."
                    + " A match alone never submits an application.";
            case "REVIEW" -> "Score " + overall + " is below the APPLY threshold of " + APPLY_THRESHOLD
                    + " but at or above the REVIEW threshold of " + REVIEW_THRESHOLD
                    + " — nothing was created; you decide from here.";
            default -> "Score " + overall + " is below the REVIEW threshold of " + REVIEW_THRESHOLD
                    + " — no application was created.";
        });
        breakdown.put("stage_scores", rerank.stageScores());
        breakdown.put("rerank_narrative", rerank.narrativeWhy()); // long-standing key; same text as "why"
        return JdbcConversions.toJson(breakdown, objectMapper);
    }

    private static void putFactor(Map<String, Object> breakdown, String key, Double score) {
        if (score != null) breakdown.put(key, Math.round(score * 100));
    }
}
