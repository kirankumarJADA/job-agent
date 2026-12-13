package com.personal.jobagent.application;

import com.personal.jobagent.common.AutomationMetrics;
import com.personal.jobagent.common.QuotaService;
import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.jobs.HardFilterResult;
import com.personal.jobagent.jobs.HardFilterService;
import com.personal.jobagent.jobs.JobRecord;
import com.personal.jobagent.jobs.JobRepository;
import com.personal.jobagent.preferences.PreferenceSetRecord;
import com.personal.jobagent.preferences.PreferenceSetRepository;
import com.personal.jobagent.preferences.StandingAutoApplyPolicy;
import com.personal.jobagent.profile.WorkEligibility;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Phase 5: automatic application decision engine.
 *
 * <p>Sits between the match scorer ({@code JOB_MATCHED} with an APPLY
 * recommendation) and the application creator ({@code createApplicationFromMatch}).
 * Every APPLY-level match passes through {@link #decide}, which evaluates:
 *
 * <ol>
 *   <li><b>Application mode</b> — {@code MANUAL} always queues for human
 *       review. {@code ASSISTED} uses a conservative built-in floor (≥
 *       {@value #HIGH_CONFIDENCE_THRESHOLD}) that a configured rule may
 *       raise or lower. {@code CONTROLLED_AUTO} auto-applies only an
 *       APPLY-level match that an explicitly enabled, successfully loaded
 *       rule authorises.</li>
 *   <li><b>Per-user auto-approval rule</b> (Phase 7) — a rule can switch
 *       automatic approval off and raise or lower the score threshold. It can
 *       never bypass a hard stop, a required-field failure or an
 *       artifact-integrity failure.</li>
 *   <li><b>Quota</b> — the profile's daily application quota is reserved
 *       atomically ({@link QuotaService#tryReserve}), at the one point this
 *       method is actually about to return AUTO_APPLY — never earlier, so a
 *       match that was going to be NEEDS_REVIEW anyway (wrong mode, score
 *       below threshold, rule disabled) never consumes a reservation for
 *       nothing. Exhausted quota falls to NEEDS_REVIEW regardless of mode, so
 *       usage cannot run away overnight. Reserving here rather than checking
 *       read-only and recording later (the original Phase 5 design) is what
 *       closes a check-then-act race: two concurrent decisions for the same
 *       profile could previously both pass a read-only check before either
 *       recorded its usage, overspending the limit. See
 *       {@link #tryAutoApply} for the reserve/release contract this implies
 *       for {@link ApplicationPipelineEventHandler}.</li>
 * </ol>
 *
 * <p><b>Fail-closed rule handling (Phase 7.2):</b> resolving the owner's rule
 * is tri-state — {@code CONFIGURED}, {@code ABSENT} or {@code UNREADABLE} — so
 * "no rule" is never conflated with "a rule we could not read".
 *
 * <ul>
 *   <li>{@code UNREADABLE} (a database or query failure, a missing column, or
 *       a threshold outside 1–100) always queues for human review. It never
 *       falls back to a default that could widen auto-approval.</li>
 *   <li>An explicitly {@code DISABLED} rule queues for human review in both
 *       automatic modes.</li>
 *   <li>{@code CONTROLLED_AUTO} with no rule at all queues for human review:
 *       "auto-apply everything" is precisely the behaviour that must require
 *       an explicit opt-in. This is the Phase 7.2 behaviour change — before
 *       it, an absent rule silently auto-applied every APPLY match.</li>
 *   <li>{@code ASSISTED} with no rule keeps its Phase 5 default floor of
 *       {@value #HIGH_CONFIDENCE_THRESHOLD}, which is a conservative,
 *       documented property of the mode rather than a silent widening.</li>
 * </ul>
 *
 * <p>Every decision is persisted in {@code application_decisions} for the
 * audit trail and for Phase 6 (review queue) and Phase 7 (auto-approval
 * rules) to consume. The table is upserted on {@code (profile_id, job_id)},
 * so event replays are idempotent.
 *
 * <p><b>Migration guard:</b> with {@code app.migration.manual-review-only=true}
 * every APPLY-level match is recorded as NEEDS_REVIEW, in every mode and
 * whatever the owner's rule says, and no quota is reserved. See
 * {@link #isManualReviewOnly()}.
 *
 * <p><b>Owner isolation:</b> the decision is always scoped to one profile,
 * the rule lookup is filtered by {@code profile_id}, and the quota check is
 * per-profile.
 */
@Service
public class ApplicationDecisionService {

    private static final Logger log = LoggerFactory.getLogger(ApplicationDecisionService.class);

    /**
     * In ASSISTED mode with no configured rule, only matches at or above this
     * score auto-apply. Matches between APPLY_THRESHOLD (70) and this value
     * queue for review. A configured rule may raise or lower it.
     */
    static final int HIGH_CONFIDENCE_THRESHOLD = 85;

    /** Accepted range for a rule's minimum score; anything else fails closed. */
    static final int MIN_SCORE = 1;
    static final int MAX_SCORE = 100;

    /** The reason recorded on every decision the migration guard takes. */
    static final String MIGRATION_GUARD_REASON =
            "Automatic applications are paused for the database migration; awaiting human review";

    /**
     * Migration guard (database migration Phase 2). While
     * {@code app.migration.manual-review-only=true}, no match is applied
     * automatically: every APPLY-level match, in every mode and whatever the
     * owner's approval rule says, is recorded as NEEDS_REVIEW and waits in the
     * review queue; no quota is reserved and the rule is not consulted. This
     * covers pending {@code job.matched} events restored from the old database
     * and matches produced by replayed {@code job.discovered} events alike,
     * since both reach {@link #decide}. Explicit owner actions (approving a
     * review item, {@code POST /api/v1/jobs/{id}/apply}) are not affected.
     * Default off, so nothing changes unless it is set.
     */
    @Value("${app.migration.manual-review-only:false}")
    private boolean manualReviewOnly = false;

    @Value("${app.decisions.strict-auto-apply:false}")
    private boolean strictAutoApply = false;

    private final PreferenceSetRepository preferenceSets;
    private final QuotaService quotaService;
    private final JdbcTemplate db;
    private final AutomationMetrics metrics;
    private final ApprovalRuleHealthMonitor health;
    private final HardFilterService hardFilters;
    private final JobRepository jobRepository;

    @Autowired
    public ApplicationDecisionService(PreferenceSetRepository preferenceSets,
                                      QuotaService quotaService,
                                      JdbcTemplate db,
                                      AutomationMetrics metrics,
                                      ApprovalRuleHealthMonitor health,
                                      @Autowired(required = false) HardFilterService hardFilters,
                                      @Autowired(required = false) JobRepository jobRepository) {
        this.preferenceSets = preferenceSets;
        this.quotaService = quotaService;
        this.db = db;
        this.metrics = metrics;
        this.health = health;
        this.hardFilters = hardFilters;
        this.jobRepository = jobRepository;
    }

    public ApplicationDecisionService(PreferenceSetRepository preferenceSets,
                                      QuotaService quotaService,
                                      JdbcTemplate db,
                                      AutomationMetrics metrics,
                                      ApprovalRuleHealthMonitor health) {
        this(preferenceSets, quotaService, db, metrics, health, null, null);
    }

    /**
     * The outcome of the decision engine for one (profile, job) pair.
     *
     * <p>{@code quotaPeriodStart} is non-null only when this call reserved a
     * unit of the daily application quota (i.e. {@code decision ==
     * "AUTO_APPLY"}, via {@link #tryAutoApply}) — the exact day
     * {@link QuotaService#tryReserve} reserved it against, which {@link
     * ApplicationPipelineEventHandler} must pass back unchanged to {@link
     * QuotaService#release} if this AUTO_APPLY does not end up creating a
     * genuinely new application. Every other decision path never reserves
     * anything, so this is simply {@code null} there — there is nothing to
     * release.
     */
    public record DecisionResult(String decision, String reason, int matchScore, java.time.LocalDate quotaPeriodStart) {
        /** Every non-quota-reserving decision path uses this — see the class javadoc. */
        public DecisionResult(String decision, String reason, int matchScore) {
            this(decision, reason, matchScore, null);
        }
    }

    /**
     * Evaluates whether a match that scored APPLY should proceed to
     * automatic application creation or be queued for human review.
     *
     * @param profileId      the candidate profile (owner isolation)
     * @param jobId          the matched job
     * @param matchScore     the overall match score (0–100)
     * @param recommendation the scorer's recommendation (APPLY expected here)
     * @return the decision and the reason behind it
     */
    public DecisionResult decide(UUID profileId, UUID jobId,
                                 int matchScore, String recommendation) {

        String mode = effectiveApplicationMode(profileId);

        // ── 1. Non-APPLY recommendations never auto-apply ──
        // (Defensive: only APPLY matches emit JOB_MATCHED events, but guard
        // against future callers that might not enforce that.)
        if ("SKIP".equals(recommendation)) {
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "SKIP", "Below review threshold");
        }
        if ("REVIEW".equals(recommendation)) {
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", "Score in review range");
        }

        // ── 1b. Migration guard: human review only ──
        // Ahead of the mode, the rule and the quota: while the database
        // migration is in progress nothing is applied automatically, whatever
        // they say. No reservation is made and the rule is not read. A
        // terminal decision already on record is kept by record()'s guard.
        if (manualReviewOnly) {
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", MIGRATION_GUARD_REASON);
        }

        // ── 2. MANUAL mode: always needs human review ──
        if ("MANUAL".equals(mode)) {
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", "Manual mode requires human review");
        }

        // ── 3. Per-user auto-approval rule (Phase 7) ──
        // (The daily-quota gate used to live here as an upfront check-only
        // peek — see §5/§6 below for where it moved and why: a peek this
        // early, before the mode/rule/threshold checks that follow can still
        // route to NEEDS_REVIEW for other reasons, would reserve quota for a
        // match that was never actually going to auto-apply.)
        // The rule can only TOGGLE automatic application creation and RAISE or
        // LOWER the score threshold; it can never bypass a hard stop, a
        // required-field failure or an artifact-integrity failure — those are
        // enforced downstream at plan build, worker execution and the
        // submit-approval precondition, and no decision recorded here changes
        // them.
        RuleState rule = lookupRule(profileId);
        // Reporting only: the health monitor takes no decision, and every
        // branch below is reached with or without it.
        health.ruleResolvedAtDecisionTime(profileId, rule);

        // A rule we could not read must never widen auto-approval. Fail closed
        // to human review rather than silently reverting to a default that
        // could auto-approve a match the owner disabled.
        if (rule.availability() == RuleAvailability.UNREADABLE) {
            health.approvalWithheld(ApprovalRuleHealthMonitor.WithheldReason.RULE_UNREADABLE);
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", "Approval rule could not be loaded; awaiting human review");
        }

        // An explicit opt-out disables AUTO_APPLY in every automatic mode.
        if (rule.availability() == RuleAvailability.CONFIGURED
                && !rule.rule().autoApproveEnabled()) {
            health.approvalWithheld(ApprovalRuleHealthMonitor.WithheldReason.RULE_DISABLED);
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", "Automatic approval disabled by user rule");
        }

        // Stage 3I Phase 8: Strict eligibility enforcement before automatic application creation.
        // Whenever standing autonomous submission or strict-auto-apply is enabled (or sponsorship /
        // country restrictions are explicitly configured), missing or ambiguous job metadata routes
        // to NEEDS_REVIEW without consuming daily quota.
        // Automatic application creation requires a complete Master Profile (setup READY): an incomplete profile
        // is missing the very facts every later step relies on. The batch path already required this; this makes
        // the continuous path agree. Unknown counts as incomplete.
        if (!profileSetupReady(profileId)) {
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", PROFILE_INCOMPLETE_REASON);
        }

        String strictRejection = strictEligibilityFailure(profileId, jobId);
        if (strictRejection != null) {
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", strictRejection);
        }

        // ── 4. ASSISTED mode: a conservative floor applies ──
        // With no rule the mode's own high-confidence floor (85) is the bar,
        // which is stricter than the APPLY threshold and is the documented
        // Phase 5 default. A configured, enabled rule may move it.
        if ("ASSISTED".equals(mode)) {
            int assistedThreshold = rule.availability() == RuleAvailability.CONFIGURED
                    ? rule.rule().minScore() : HIGH_CONFIDENCE_THRESHOLD;
            if (matchScore >= assistedThreshold) {
                return tryAutoApply(profileId, jobId, matchScore, recommendation, mode,
                        "High-confidence match in assisted mode (score " + matchScore
                                + " >= " + assistedThreshold + ")");
            }
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", "Score " + matchScore + " below auto-apply threshold ("
                            + assistedThreshold + ") for assisted mode");
        }

        // ── 5. CONTROLLED_AUTO requires an explicitly enabled, loaded rule ──
        // No rule means no authorisation: "auto-apply everything" must be an
        // explicit opt-in, never the silent default.
        if (rule.availability() == RuleAvailability.ABSENT) {
            health.approvalWithheld(ApprovalRuleHealthMonitor.WithheldReason.NO_RULE_IN_CONTROLLED_AUTO);
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", "Controlled-auto mode requires an enabled approval rule; "
                            + "none is configured");
        }
        if (matchScore < rule.rule().minScore()) {
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", "Score " + matchScore + " below user threshold ("
                            + rule.rule().minScore() + ")");
        }
        return tryAutoApply(profileId, jobId, matchScore, recommendation, mode,
                "Controlled-auto mode with an enabled user rule (score "
                        + matchScore + " >= " + rule.rule().minScore() + ")");
    }

    /**
     * ── 6. The daily-quota gate, moved here from its old upfront position ──
     *
     * <p>This is the ONE place {@code decide()} ever returns AUTO_APPLY, and
     * the quota is reserved atomically ({@link QuotaService#tryReserve}) at
     * exactly this point — not earlier, where a match that turns out to be
     * NEEDS_REVIEW for an unrelated reason (mode, rule, threshold) would
     * otherwise have consumed a reservation for nothing; not later (e.g.
     * only after {@code createApplicationFromMatch} actually runs), which is
     * exactly the check-then-act race the old {@code check()}-then-
     * {@code recordAndCheck()} split had: two concurrent decisions for the
     * same profile could both pass a read-only check before either recorded
     * its usage.
     *
     * <p>If {@link ApplicationPipelineEventHandler} discovers this
     * "AUTO_APPLY" never actually results in a newly-created application
     * (idempotent replay, cross-source duplicate, or the creation itself
     * failing), it is responsible for releasing this reservation via
     * {@link QuotaService#release} — the explicit other half of this
     * reserve/release contract; see that class's own handling for why.
     * {@code record}'s own replay guard is handled here too: if a terminal
     * decision (APPROVED/REJECTED/PAUSED/EXPIRED) already exists for this
     * (profile, job) pair, the upsert is refused and the reservation this
     * call just made was never actually spent on a real auto-apply — released
     * immediately, in the same place, rather than leaking into the caller.
     */
    private DecisionResult tryAutoApply(UUID profileId, UUID jobId, int matchScore, String recommendation,
                                        String mode, String reason) {
        QuotaService.ReservationResult reservation = quotaService.tryReserve(profileId, "application_daily", 1);
        if (!reservation.reserved()) {
            return record(profileId, jobId, matchScore, recommendation, mode,
                    "NEEDS_REVIEW", "Daily application quota exceeded (" +
                            (int) reservation.used() + "/" + (int) reservation.limit() + ")");
        }
        DecisionResult result = record(profileId, jobId, matchScore, recommendation, mode, "AUTO_APPLY", reason);
        if (!"AUTO_APPLY".equals(result.decision())) {
            // record()'s own terminal-decision replay guard refused the
            // write — release against the EXACT day reserved, never "today"
            // (see QuotaService#release's javadoc for why that distinction
            // is load-bearing, not cosmetic).
            quotaService.release(profileId, "application_daily", 1, reservation.periodStart());
            return result;
        }
        // Carry the exact reservation day forward: if ApplicationPipelineEventHandler
        // later discovers this AUTO_APPLY never resulted in a genuinely new
        // application, it must release against this same day, however much
        // real time (and possibly a midnight rollover) has passed by then.
        return new DecisionResult(result.decision(), result.reason(), result.matchScore(), reservation.periodStart());
    }

    /** NEEDS_REVIEW reason when automatic creation is withheld because the Master Profile is not complete. */
    public static final String PROFILE_INCOMPLETE_REASON =
            "Master Profile setup is incomplete; automatic application is off until it is complete";

    private boolean profileSetupReady(UUID profileId) {
        return isProfileSetupReady(db, profileId);
    }

    /**
     * The ONE readiness rule for every automatic path (decision, standing authorization, pre-submit fence): the
     * candidate's Master Profile is READY right now. Read fresh each time, never cached; unknown is not READY.
     */
    public static boolean isProfileSetupReady(JdbcTemplate db, UUID profileId) {
        if (db == null || profileId == null) return false;
        List<String> rows = db.queryForList("select setup_status from profiles where id = ?", String.class, profileId);
        return !rows.isEmpty() && "READY".equals(rows.get(0));
    }

    /** The locking readiness read: {@link #isProfileSetupReady}'s rule, holding a share lock on the profile row. */
    public static final String LOCKED_SETUP_STATUS_SQL = "select setup_status from profiles where id = ? for share";

    /**
     * As {@link #isProfileSetupReady}, but takes a {@code FOR SHARE} lock on the profile row that lasts until the
     * caller's transaction ends. Every READY reset is an UPDATE of that row (profile saves and the V013 evidence
     * triggers), which conflicts with the share lock: an edit already in flight is waited for and its committed
     * result is read, and an edit that starts later waits until the caller commits. Call it only inside a short
     * database transaction that holds no browser or network work (the pre-submit fence).
     */
    public static boolean isProfileSetupReadyLocked(JdbcTemplate db, UUID profileId) {
        if (db == null || profileId == null) return false;
        List<String> rows = db.queryForList(LOCKED_SETUP_STATUS_SQL, String.class, profileId);
        return !rows.isEmpty() && "READY".equals(rows.get(0));
    }

    private String strictEligibilityFailure(UUID profileId, UUID jobId) {
        if (hardFilters == null || jobRepository == null) {
            return null;
        }
        PreferenceSetRecord prefs = preferenceSets.findActiveByProfileId(profileId).orElse(null);
        // The candidate's own statement counts as much as the policy: a profile that says it needs sponsorship
        // is never waived by SHOW_ALL, nor by having no preference set at all.
        boolean profileRequiresSponsorship = hardFilters.candidateEligibility(profileId).requiresSponsorship();
        if (prefs == null) {
            if (!profileRequiresSponsorship) {
                return null;
            }
            JobRecord job = jobRepository.findById(jobId).orElse(null);
            if (job == null) {
                return "Job details unavailable for strict auto-apply verification";
            }
            HardFilterResult sponsorship = hardFilters.evaluate(job, null, profileId);
            return sponsorship.passed() ? null : "Strict auto-apply review required: " + sponsorship.reasons().stream()
                    .map(HardFilterResult.FilterReason::message).findFirst().orElse("sponsorship is unverified");
        }
        StandingAutoApplyPolicy standingPolicy = StandingAutoApplyPolicy.fromExtraFilters(prefs.extraFilters());
        List<String> countries = standingPolicy.effectiveAllowedCountries(prefs);
        boolean enforceFullStrict = strictAutoApply || standingPolicy.enabled();
        boolean sponsorshipRequired = WorkEligibility.policyRequiresSponsorship(prefs.sponsorshipPolicy())
                || profileRequiresSponsorship;
        if (!enforceFullStrict && countries.isEmpty() && !sponsorshipRequired) {
            return null;
        }
        JobRecord job = jobRepository.findById(jobId).orElse(null);
        if (job == null) {
            return "Job details unavailable for strict auto-apply verification";
        }
        if (enforceFullStrict) {
            HardFilterResult strict = hardFilters.evaluateStrict(job, prefs, countries);
            if (!strict.passed()) {
                return "Strict auto-apply review required: " + strict.reasons().stream()
                        .map(HardFilterResult.FilterReason::message)
                        .findFirst().orElse("missing or unmatched preference requirements");
            }
            if (!standingPolicy.matchesPermittedRole(job.title(), prefs)) {
                return "Strict auto-apply review required: job title outside permitted roles";
            }
            return null;
        }
        // Even outside standing-submit mode, explicit country lists and unconfirmed sponsorship route uncertain matches to review.
        HardFilterResult strict = hardFilters.evaluateStrict(job, prefs, countries);
        if (!strict.passed()) {
            var highRiskReason = strict.reasons().stream()
                    .filter(r -> "COUNTRY".equals(r.criterion()) || "SPONSORSHIP".equals(r.criterion()))
                    .findFirst();
            if (highRiskReason.isPresent()) {
                return "Strict auto-apply review required: " + highRiskReason.get().message();
            }
        }
        return null;
    }

    /** Whether the migration guard ({@code app.migration.manual-review-only}) is on. */
    public boolean isManualReviewOnly() {
        return manualReviewOnly;
    }

    @PostConstruct
    void announceMigrationGuard() {
        if (manualReviewOnly) {
            log.warn("Migration guard is ON (app.migration.manual-review-only=true): no match is applied "
                    + "automatically; every APPLY match is recorded as NEEDS_REVIEW for human review");
        }
    }

    /**
     * The mode the decision engine applies for this profile. Mirrors
     * {@link #decide}: an unset or blank preference, or no preferences at all,
     * resolves to ASSISTED. Exposed so the settings API can describe the
     * behaviour a user without a rule will actually get, instead of a generic
     * description of all three modes.
     */
    public String effectiveApplicationMode(UUID profileId) {
        return preferenceSets.findActiveByProfileId(profileId)
                .map(p -> p.applicationMode() == null || p.applicationMode().isBlank()
                        ? "ASSISTED" : p.applicationMode())
                .orElse("ASSISTED");
    }

    // ── Phase 7: per-user auto-approval rules ────────────────────────

    /** The owner's configurable auto-approval rule. Null = Phase 5 defaults. */
    public record UserApprovalRule(boolean autoApproveEnabled, int minScore) {}

    /**
     * Whether a profile has a usable rule, no rule at all, or one we could not
     * read. Keeping {@code ABSENT} and {@code UNREADABLE} separate is what lets
     * the decision engine fail closed on the latter without treating it as an
     * explicit (and therefore trustworthy) absence.
     */
    public enum RuleAvailability { CONFIGURED, ABSENT, UNREADABLE }

    /**
     * Why a rule was {@code UNREADABLE}. Bounded on purpose: it is exposed
     * through the API and carried on the owner's alert, so it must never be a
     * raw database message (those can name a host, port or role).
     */
    public enum RuleUnavailableCause { QUERY_FAILED, INVALID_THRESHOLD }

    /**
     * The resolved rule plus how it was resolved — the single shape the
     * decision engine, the settings API and the health monitor all read, so
     * "no rule" and "a rule we could not read" can never drift apart between
     * them.
     */
    public record RuleState(RuleAvailability availability,
                            UserApprovalRule rule,
                            RuleUnavailableCause unreadableCause) {
        static RuleState of(UserApprovalRule rule) {
            return new RuleState(RuleAvailability.CONFIGURED, rule, null);
        }
        static RuleState absent() {
            return new RuleState(RuleAvailability.ABSENT, null, null);
        }
        static RuleState unreadable(RuleUnavailableCause cause) {
            return new RuleState(RuleAvailability.UNREADABLE, null, cause);
        }
    }

    private static final String RULE_COLUMNS = "auto_approve_enabled, min_score";

    /**
     * Resolves the owner's rule, distinguishing absence from unreadability.
     * A query failure, a missing/unparseable threshold, or a threshold outside
     * 1–100 is reported as {@code UNREADABLE} so callers fail closed.
     */
    private RuleState lookupRule(UUID profileId) {
        try {
            List<Map<String, Object>> rows = db.queryForList(
                    "select " + RULE_COLUMNS + " from user_approval_rules where profile_id = ?",
                    profileId);
            if (rows.isEmpty()) return RuleState.absent();
            Object rawScore = rows.get(0).get("min_score");
            if (!(rawScore instanceof Number number)) {
                log.warn("Approval rule for profile {} has no readable threshold; failing closed",
                        profileId);
                return RuleState.unreadable(RuleUnavailableCause.INVALID_THRESHOLD);
            }
            int minScore = number.intValue();
            if (minScore < MIN_SCORE || minScore > MAX_SCORE) {
                log.warn("Approval rule for profile {} has an out-of-range threshold ({}); "
                        + "failing closed", profileId, minScore);
                return RuleState.unreadable(RuleUnavailableCause.INVALID_THRESHOLD);
            }
            return RuleState.of(new UserApprovalRule(
                    Boolean.TRUE.equals(rows.get(0).get("auto_approve_enabled")), minScore));
        } catch (Exception e) {
            // A rule we cannot read must never widen auto-apply: report it as
            // UNREADABLE so every caller fails closed to human review. The
            // exception message is logged here only — never returned to a
            // client and never placed on the owner's alert.
            log.warn("Could not load approval rule for profile {}: {}; failing closed",
                    profileId, e.getMessage());
            return RuleState.unreadable(RuleUnavailableCause.QUERY_FAILED);
        }
    }

    /**
     * The owner's rule resolution for API and UI consumers, so they can tell a
     * rule from no rule from an unreadable rule. Distinct from
     * {@link #ruleFor}, which cannot express that distinction.
     */
    public RuleState ruleState(UUID profileId) {
        return lookupRule(profileId);
    }

    /**
     * Reads the owner's rule for the API. Null when none is configured (or when
     * the stored rule is unreadable — decisions then fail closed to review).
     * Prefer {@link #ruleState} when the caller must distinguish those cases.
     */
    public UserApprovalRule ruleFor(UUID profileId) {
        return lookupRule(profileId).rule();
    }

    /**
     * Creates or updates the owner's rule (upsert on profile_id). Returns the
     * persisted rule. Validation happens here so every caller gets the same
     * guarantees: the score must be a whole number 1–100.
     */
    public UserApprovalRule saveRule(UUID profileId, Boolean autoApproveEnabled, Integer minScore) {
        UserApprovalRule existing = lookupRule(profileId).rule();
        boolean enabled = autoApproveEnabled != null ? autoApproveEnabled
                : existing != null && existing.autoApproveEnabled();
        int score = minScore != null ? minScore
                : existing != null ? existing.minScore() : HIGH_CONFIDENCE_THRESHOLD;
        if (score < MIN_SCORE || score > MAX_SCORE) {
            throw new IllegalArgumentException("min_score must be between 1 and 100");
        }
        db.update("""
                insert into user_approval_rules (id, profile_id, auto_approve_enabled, min_score, updated_at)
                values (?, ?, ?, ?, now())
                on conflict (profile_id) do update set
                    auto_approve_enabled = excluded.auto_approve_enabled,
                    min_score = excluded.min_score,
                    updated_at = now()
                """, UuidV7.generate(), profileId, enabled, score);
        return new UserApprovalRule(enabled, score);
    }

    // ── Phase 6: human review queue ──────────────────────────────────
    public record ReviewItem(UUID decisionId, UUID jobId, String jobTitle, String companyName,
                             String location, String applicationUrl, Integer matchScore,
                             String recommendation, String hardFilterOutcome, String hardFilterReasons,
                             String applicationMode, String decision, String reason,
                             boolean applicationExists, boolean preparationExists, boolean jobStale,
                             java.time.Instant createdAt, java.time.Instant updatedAt) {}

    /** Default active queue. Paused items are separately opt-in so clients can resume them. */
    public List<ReviewItem> listForReview(UUID profileId, int expireDays) {
        return listForReview(profileId, expireDays, false);
    }

    /** Owner-scoped queue; includePaused is an explicit choice by the caller. */
    public List<ReviewItem> listForReview(UUID profileId, int expireDays, boolean includePaused) {
        expireStale(profileId, expireDays);
        return db.query("""
                select d.id, d.job_id, j.title, j.company_name_raw, j.location_raw, j.application_url,
                       d.match_score, d.recommendation,
                       'PASSED' as hard_filter_outcome,
                       '[]' as hard_filter_reasons,
                       d.application_mode, d.decision, d.reason, d.created_at, d.updated_at,
                       (app.id is not null) as application_exists,
                       (j.last_seen_at < now() - interval '30 days') as job_stale,
                       exists(select 1 from application_events ae
                              where ae.application_id = app.id and ae.type = 'PREPARATION') as preparation_exists
                from application_decisions d
                join jobs j on j.id = d.job_id and j.deleted_at is null
                left join lateral (
                    select a.id from applications a
                    where a.profile_id = d.profile_id and a.job_id = d.job_id
                      and a.status not in ('FAILED','WITHDRAWN')
                    order by a.created_at desc limit 1
                ) app on true
                where d.profile_id = ?
                  and (d.decision = 'NEEDS_REVIEW' or (? and d.decision = 'PAUSED'))
                order by d.created_at desc
                """, (rs, n) -> new ReviewItem(
                (UUID) rs.getObject("id"), (UUID) rs.getObject("job_id"), rs.getString("title"),
                rs.getString("company_name_raw"), rs.getString("location_raw"), rs.getString("application_url"),
                (Integer) rs.getObject("match_score"), rs.getString("recommendation"),
                rs.getString("hard_filter_outcome"), rs.getString("hard_filter_reasons"),
                rs.getString("application_mode"), rs.getString("decision"), rs.getString("reason"),
                rs.getBoolean("application_exists"), rs.getBoolean("preparation_exists"), rs.getBoolean("job_stale"),
                rs.getTimestamp("created_at") != null ? rs.getTimestamp("created_at").toInstant() : null,
                rs.getTimestamp("updated_at") != null ? rs.getTimestamp("updated_at").toInstant() : null),
                profileId, includePaused);
    }

    /** Expire only unresolved decisions belonging to the requested profile. */
    public void expireStale(UUID profileId, int expireDays) {
        db.update("""
                update application_decisions
                set decision = 'EXPIRED', reviewed_at = now(), reviewed_by = 'SYSTEM',
                    review_reason = 'Expired after review window', updated_at = now()
                where profile_id = ? and decision = 'NEEDS_REVIEW'
                  and created_at < now() - make_interval(days => ?)
                """, profileId, expireDays);
    }

    // ── Robin x Tsenta continuation: Auto Apply run-history summary ──

    /** One time window's decision counts, by Robin's own decision vocabulary. */
    public record ActivityWindow(int considered, Map<String, Integer> byDecision) {}

    public record ActivitySummary(ActivityWindow today, ActivityWindow last7Days) {}

    /**
     * Aggregates {@code application_decisions} into the counts the Approval
     * Rules page shows as "today" and "last 7 days" activity — how many
     * matches were considered by the decision engine and how each one
     * resolved (AUTO_APPLY, NEEDS_REVIEW, SKIP, APPROVED, REJECTED, PAUSED,
     * EXPIRED). This is a read of the engine's own persisted decisions, not a
     * separate tracking mechanism, so it can never disagree with {@link #decide}.
     *
     * <p>Windows are measured on {@code updated_at} rather than
     * {@code created_at}: the table is upserted on (profile_id, job_id), so a
     * re-evaluated match's {@code created_at} can be far older than today
     * while {@code updated_at} reflects what actually happened today.
     */
    public ActivitySummary activitySummary(UUID profileId) {
        java.time.Instant todayStart = java.time.LocalDate.now()
                .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant();
        java.time.Instant sevenDaysAgo = java.time.Instant.now().minus(java.time.Duration.ofDays(7));
        return new ActivitySummary(windowSince(profileId, todayStart), windowSince(profileId, sevenDaysAgo));
    }

    private ActivityWindow windowSince(UUID profileId, java.time.Instant since) {
        List<Map<String, Object>> rows = db.queryForList("""
                select decision, count(*) as n from application_decisions
                where profile_id = ? and updated_at >= ?
                group by decision
                """, profileId, java.sql.Timestamp.from(since));
        Map<String, Integer> byDecision = new java.util.LinkedHashMap<>();
        int considered = 0;
        for (Map<String, Object> row : rows) {
            int n = ((Number) row.get("n")).intValue();
            byDecision.put(String.valueOf(row.get("decision")), n);
            considered += n;
        }
        return new ActivityWindow(considered, byDecision);
    }

    /** Null means missing, soft-deleted, or not owned by the current profile. */
    public Map<String, Object> loadOwned(UUID profileId, UUID decisionId) {
        if (profileId == null || decisionId == null) return null;
        List<Map<String, Object>> rows = db.queryForList("""
                select d.id as "decisionId", d.profile_id as "profileId", d.job_id as "jobId",
                       d.match_score as "matchScore", d.recommendation as recommendation,
                       d.decision as decision, d.reason as reason,
                       d.application_mode as "applicationMode", d.created_at as "createdAt",
                       d.updated_at as "updatedAt", d.reviewed_at as "reviewedAt",
                       d.reviewed_by as "reviewedBy", d.review_reason as "reviewReason",
                       d.application_id, d.application_id as "applicationId",
                       j.title as "jobTitle", j.company_name_raw as "companyName",
                       j.location_raw as location, j.application_url as "applicationUrl",
                       j.remote_type as "remoteType", j.salary_min as "salaryMin",
                       j.salary_max as "salaryMax", j.salary_currency as "salaryCurrency",
                       j.status as "jobStatus",
                       'PASSED' as "hardFilterOutcome",
                       '[]' as "hardFilterReasons",
                       (app.id is not null) as "applicationExists",
                       (j.last_seen_at < now() - interval '30 days') as "jobStale",
                       exists(select 1 from application_events ae
                              where ae.application_id = app.id and ae.type = 'PREPARATION') as "preparationExists"
                from application_decisions d
                join jobs j on j.id = d.job_id and j.deleted_at is null
                left join lateral (
                    select a.id from applications a
                    where a.profile_id = d.profile_id and a.job_id = d.job_id
                      and a.status not in ('FAILED','WITHDRAWN')
                    order by a.created_at desc limit 1
                ) app on true
                where d.id = ? and d.profile_id = ?
                """, decisionId, profileId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Owner- and expected-state-guarded transition for safe concurrent actions. */
    public boolean transition(UUID profileId, UUID decisionId, String from, String to) {
        return transition(profileId, decisionId, from, to, null, null);
    }

    public boolean transition(UUID profileId, UUID decisionId, String from, String to,
                              String actor, String reviewReason) {
        return db.update("""
                update application_decisions
                set decision = ?, reviewed_at = now(), reviewed_by = coalesce(?, reviewed_by),
                    review_reason = coalesce(?, review_reason), updated_at = now()
                where id = ? and profile_id = ? and decision = ?
                """, to, actor, reviewReason, decisionId, profileId, from) == 1;
    }

    /** Links only to an APPROVED decision belonging to this profile. */
    public boolean linkApplication(UUID profileId, UUID decisionId, UUID applicationId) {
        return db.update("""
                update application_decisions
                set application_id = ?, reviewed_at = coalesce(reviewed_at, now()), updated_at = now()
                where id = ? and profile_id = ? and decision = 'APPROVED'
                """, applicationId, decisionId, profileId) == 1;
    }

    /**
     * Persists the decision (upsert on profile+job) and increments the
     * metrics counter. Returns the decision result for the caller to act on.
     */
    private DecisionResult record(UUID profileId, UUID jobId,
                                  int matchScore, String recommendation,
                                  String applicationMode,
                                  String decision, String reason) {
        String effectiveDecision = decision;
        String effectiveReason = reason;
        try {
            int changed = db.update("""
                    INSERT INTO application_decisions
                        (id, profile_id, job_id, match_score, recommendation, application_mode, decision, reason)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (profile_id, job_id)
                    DO UPDATE SET match_score = EXCLUDED.match_score,
                                  recommendation = EXCLUDED.recommendation,
                                  application_mode = EXCLUDED.application_mode,
                                  decision = EXCLUDED.decision,
                                  reason = EXCLUDED.reason,
                                  updated_at = now()
                    WHERE application_decisions.decision IN ('AUTO_APPLY','NEEDS_REVIEW','SKIP')
                    """, UuidV7.generate(), profileId, jobId, matchScore,
                    recommendation, applicationMode, decision, reason);
            if (changed == 0) {
                List<Map<String, Object>> persisted = db.queryForList("""
                        select decision, reason from application_decisions
                        where profile_id = ? and job_id = ?
                        """, profileId, jobId);
                if (!persisted.isEmpty()) {
                    effectiveDecision = String.valueOf(persisted.get(0).get("decision"));
                    Object storedReason = persisted.get(0).get("reason");
                    effectiveReason = storedReason == null ? reason : String.valueOf(storedReason);
                }
            }
        } catch (Exception e) {
            // Preserve best-effort recording on transient DB faults.
            log.warn("Failed to record application decision for profile={} job={}: {}",
                    profileId, jobId, e.getMessage());
        }
        metrics.decisionRecorded(effectiveDecision);
        log.info("Decision {} for profile={} job={} (score={}, mode={}, recommendation={}): {}",
                effectiveDecision, profileId, jobId, matchScore, applicationMode, recommendation, effectiveReason);
        return new DecisionResult(effectiveDecision, effectiveReason, matchScore);
    }
}
