package com.personal.jobagent.application;

import com.personal.jobagent.apply.ApplicationIdentityService;
import com.personal.jobagent.apply.DuplicateApplicationException;
import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.jobs.HardFilterResult;
import com.personal.jobagent.jobs.HardFilterService;
import com.personal.jobagent.jobs.JobMatchService;
import com.personal.jobagent.jobs.JobRecord;
import com.personal.jobagent.jobs.JobRepository;
import com.personal.jobagent.notifications.NotificationEvents;
import com.personal.jobagent.notifications.NotificationService;
import com.personal.jobagent.preferences.PreferenceSetRepository;
import com.personal.jobagent.profile.ProfileRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Connects the existing discovery, matching and application foundations into
 * one pipeline — this class adds dispatch, not a new architecture.
 *
 * <p><b>Ingestion → matching.</b> {@link #onJobIngested} is invoked once per
 * successful ingestion (see {@code JobDiscoveryService.ingestJob}) and runs
 * the existing {@link JobMatchService#evaluateMatch} for every candidate
 * profile. The match is idempotent by construction: {@code job_matches} is
 * upserted on {@code (profile_id, job_id)}, so replaying an ingestion never
 * duplicates match state. Matching all profiles is what makes the pipeline
 * multi-user-correct — each decision is stored against its owner (V022).
 *
 * <p><b>Match → application.</b> Creation is deliberately NOT synchronous
 * with the match. {@code evaluateMatch} already emits {@code JOB_MATCHED}
 * through the transactional outbox (atomically with the {@code job_matches}
 * write), and {@link com.personal.jobagent.application.ApplicationPipelineEventHandler}
 * consumes that event: an APPLY recommendation creates exactly one
 * application per profile/job, which then flows to preparation via a second
 * event. Crash-safety comes from the outbox (at-least-once delivery) plus
 * idempotent creation — the combination is exactly-once effect.
 *
 * <p><b>Matching policy.</b> The thresholds (APPLY ≥ 70, REVIEW ≥ 50) and
 * profile-ownership semantics are the existing ones, untouched. The scorer
 * itself (Robin x Tsenta continuation) now takes the candidate's full active
 * preference set directly — salary floor, allowed experience levels,
 * locations and remote types (list-valued, no longer the single-value
 * constraint this comment used to describe as a known gap), sponsorship
 * policy, and the configured {@code scoringWeights} — so every category the
 * candidate has actually set a preference for weighs into the score, per
 * {@link com.personal.jobagent.jobs.JobMatchService#evaluateMatch}.
 */
@Service
public class ApplicationPipelineService {

    private static final Logger log = LoggerFactory.getLogger(ApplicationPipelineService.class);

    private final HardFilterService hardFilterService;
    private final JobMatchService jobMatchService;
    private final JobRepository jobRepository;
    private final PreferenceSetRepository preferenceSets;
    private final ProfileRepository profileRepository;
    private final JdbcTemplate db;
    private final NotificationService notifications;
    private final ObjectMapper objectMapper;
    private final ApplicationIdentityService identityService;
    private final TransactionTemplate transactionTemplate;

    public ApplicationPipelineService(HardFilterService hardFilterService,
                                      JobMatchService jobMatchService,
                                      JobRepository jobRepository,
                                      PreferenceSetRepository preferenceSets,
                                      ProfileRepository profileRepository,
                                      JdbcTemplate db,
                                      NotificationService notifications,
                                      ObjectMapper objectMapper,
                                      ApplicationIdentityService identityService,
                                      PlatformTransactionManager transactionManager) {
        this.hardFilterService = hardFilterService;
        this.jobMatchService = jobMatchService;
        this.jobRepository = jobRepository;
        this.preferenceSets = preferenceSets;
        this.profileRepository = profileRepository;
        this.db = db;
        this.notifications = notifications;
        this.objectMapper = objectMapper;
        this.identityService = identityService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        // Creation runs in its OWN transaction so a duplicate-key race rolls
        // back only the insert (and its timeline/notification writes), leaving
        // the caller's transaction usable for the duplicate resolution below.
        this.transactionTemplate.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** {@code reasons} explains an {@code EXCLUDED} result (empty otherwise). */
    public record CreatedApplication(UUID applicationId, boolean created, String status, List<String> reasons) {
        public CreatedApplication(UUID applicationId, boolean created, String status) {
            this(applicationId, created, status, List.of());
        }
    }

    /**
     * Pipeline entry point: called after a job row was successfully ingested
     * (INSERTED, UPDATED or TOUCHED). Matches the job for every candidate
     * profile. Never throws — a pipeline failure must not fail the ingestion
     * that already committed; re-discovery self-heals (every successful
     * ingestion re-triggers matching, and matching is idempotent).
     */
    public void onJobIngested(UUID jobId, String action) {
        JobRecord job = jobRepository.findForDiscoveryMatch(jobId).orElse(null);
        if (job == null) {
            log.warn("Pipeline skip: job {} is unavailable for matching", jobId);
            return;
        }

        List<UUID> profiles = profileRepository.findAllIds();
        for (UUID profileId : profiles) {
            try {
                var preferences = preferenceSets.findActiveByProfileId(profileId).orElse(null);

                // evaluateMatch is the single gate: it runs the hard filters first (recording FILTERED_OUT with
                // the reasons and scoring nothing on a rejection) and scores only what passes. Running the same
                // filter here as well only doubled the eligibility and sponsorship reads for every candidate.
                var match = jobMatchService.evaluateMatch(jobId, profileId, preferences);
                log.debug("Pipeline match job={} profile={} score={} recommendation={}",
                        jobId, profileId, match.overall(), match.recommendation());
            } catch (Exception e) {
                log.error("Automatic matching failed for job={} profile={}", jobId, profileId, e);
            }
        }
    }

    /**
     * Persists the hard-filter rejection: candidate-scoped state is written to
     * job_matches with recommendation 'FILTERED_OUT' and score 0.
     * The shared catalogue row (jobs) remains unaffected.
     */
    private void persistFilterRejection(UUID profileId, UUID jobId, HardFilterResult result) {
        try {
            String reasonsJson = objectMapper.writeValueAsString(Map.of(
                    "filtered_out", true,
                    "reasons", result.reasons().stream().map(r -> Map.of(
                            "criterion", r.criterion(),
                            "expected", r.expected(),
                            "actual", r.actual(),
                            "message", r.message()
                    )).toList()));

            db.update("""
                    insert into job_matches (profile_id, job_id, score, recommendation, breakdown, scored_at)
                    values (?, ?, 0, 'FILTERED_OUT', ?::jsonb, now())
                    on conflict (profile_id, job_id) do update set
                        score = 0,
                        recommendation = 'FILTERED_OUT',
                        breakdown = excluded.breakdown,
                        scored_at = now()
                    """,
                    profileId, jobId, reasonsJson);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize filter reasons for profile={} job={}", profileId, jobId, e);
        }
    }

    /**
     * Creates the profile's application for a job the match scored APPLY —
     * exactly one live application per (profile, job), enforced by the
     * pre-check plus the existing partial unique index {@code
     * applications_profile_job_live_uq}. The insert, the creation timeline
     * row and the {@code application.created} outbox event commit in ONE
     * transaction, so a crash can never leave an application without its
     * preparation trigger.
     *
     * @return the application id and whether THIS call created the row
     *         (false = a live application already existed — idempotent replay)
     */
    public CreatedApplication createApplicationFromMatch(UUID profileId, UUID jobId) {
        return createApplicationFromMatch(profileId, jobId, null);
    }

    /** Timeline event recording a candidate's explicit choice to continue although employer sponsorship is unverified. */
    public static final String SPONSORSHIP_ACK_EVENT = "SPONSORSHIP_UNVERIFIED_ACKNOWLEDGED";
    /** The wording and rules the candidate acknowledged; bump when either changes. */
    public static final String SPONSORSHIP_ACK_POLICY_VERSION = "sponsorship-unverified-ack-v2";
    /**
     * The statement the candidate acknowledges. It must describe what Robin actually does: the field mappers
     * (Greenhouse, Lever, Universal) fill a right-to-work or sponsorship question ONLY from an answer the candidate
     * has already confirmed for an identically worded question; anything else is left for the candidate.
     */
    public static final String SPONSORSHIP_ACK_TEXT =
            "I understand that Robin has not verified this employer's visa sponsorship. Continuing does not confirm "
                    + "sponsorship or my right to work. Robin never invents, infers or declares a right-to-work or "
                    + "sponsorship answer for me: it only reuses an answer I have already confirmed for an identically "
                    + "worded question, and any other such question is left for me to answer.";

    /** Status returned (with no application created) when only an acknowledgement stands between the candidate and it. */
    public static final String SPONSORSHIP_ACK_REQUIRED = "SPONSORSHIP_ACKNOWLEDGEMENT_REQUIRED";

    /**
     * A candidate's explicit acknowledgement that employer sponsorship is unverified, given on a manual, candidate-
     * initiated path (apply from a job, approve a review item). It is never evidence of sponsorship or of the right to
     * work, and nothing automatic ever creates one.
     */
    public record SponsorshipAcknowledgement(String entryPoint, String actor) {}

    /**
     * As {@link #createApplicationFromMatch(UUID, UUID)}, for a candidate-initiated path. When the ONLY thing
     * refusing the job is unverified employer sponsorship (not a recorded lack of licence, not any other hard
     * filter) and the candidate's own work-eligibility statement is not invalid or contradictory, the candidate may
     * continue by acknowledging it: without {@code acknowledgement} the result is {@link #SPONSORSHIP_ACK_REQUIRED}
     * and nothing is created; with it, the application is created as MANUAL (so it can never enter an automatic
     * path) and the acknowledgement is recorded on its timeline, in the same transaction, with the policy version.
     */
    public CreatedApplication createApplicationFromMatch(UUID profileId, UUID jobId, SponsorshipAcknowledgement acknowledgement) {
        // Fast path: an existing live application means this is a replay.
        Optional<UUID> existing = findLiveApplication(profileId, jobId);
        if (existing.isPresent()) {
            return new CreatedApplication(existing.get(), false, statusOf(existing.get()));
        }

        // Hard filter verification (Phase 23 exit criterion / Agent 2):
        // Re-evaluate hard eligibility to guarantee no delayed or replayed event
        // or manual trigger bypasses the candidate's active preferences.
        JobRecord jobRecord = jobRepository.findById(jobId).orElse(null);
        if (jobRecord == null) {
            throw new IllegalArgumentException("Job not found: " + jobId);
        }
        var preferences = preferenceSets.findActiveByProfileId(profileId).orElse(null);
        // The application gate: the candidate's hard filters, the posting's own validity (not removed, archived or
        // stale) and a real application destination. Every creation path comes through here.
        HardFilterResult filterResult = hardFilterService.evaluateForApplication(jobRecord, preferences, profileId);
        List<String> acknowledgedReasons = List.of();
        if (!filterResult.passed()) {
            boolean onlyUnverifiedSponsorship = filterResult.reasons().stream()
                    .allMatch(HardFilterService::isUnverifiedSponsorship);
            // Only read when it matters: an invalid or contradictory statement of the candidate's own eligibility
            // blocks too, since continuing would rest on a declaration Robin cannot support.
            if (!onlyUnverifiedSponsorship
                    || hardFilterService.candidateEligibility(profileId).invalidOrContradictory()) {
                persistFilterRejection(profileId, jobId, filterResult);
                log.warn("createApplicationFromMatch rejected by hard filters for profile={} job={}", profileId, jobId);
                return new CreatedApplication(null, false, "EXCLUDED",
                        filterResult.reasons().stream().map(HardFilterResult.FilterReason::message).toList());
            }
            if (acknowledgement == null) {
                return new CreatedApplication(null, false, SPONSORSHIP_ACK_REQUIRED);
            }
            acknowledgedReasons = filterResult.reasons().stream().map(HardFilterResult.FilterReason::message).toList();
        }
        final List<String> ackReasons = acknowledgedReasons;
        final boolean acknowledged = !ackReasons.isEmpty();

        // Cross-source duplicate protection (Phase 8.2): the same role seen
        // through another board already has one of this owner's applications.
        // Owner-scoped by construction — never another candidate's record.
        String identityKey = identityService.identityKeyForJob(jobId);
        for (var duplicate : identityService.findDuplicates(profileId, jobId)) {
            throw new DuplicateApplicationException(duplicate.applicationId(), duplicate.jobId(),
                    duplicate.identityKey(), duplicate.matchReason());
        }

        // An acknowledged application is the candidate's own manual choice: MANUAL, never an automatic mode.
        String mode = acknowledged ? "MANUAL" : preferenceSets.findActiveByProfileId(profileId)
                .map(p -> p.applicationMode() == null || p.applicationMode().isBlank()
                        ? "ASSISTED" : p.applicationMode())
                .orElse("ASSISTED");
        UUID applicationId = UuidV7.generate();

        CreatedApplication created;
        try {
            created = transactionTemplate.execute(tx -> {
                // The pre-check ran outside the transaction, so the insert is
                // the arbiter: the partial unique index (V022) rejects a second
                // live application for the same (profile, job), and V036's
                // identity index rejects a second live application for the
                // same role across sources. The conflict target names the
                // one-per-job index only, so an identity violation surfaces as
                // a constraint error instead of being silently swallowed.
                int inserted = db.update("""
                        insert into applications (id, job_id, profile_id, mode, identity_key)
                        values (?, ?, ?, ?, ?)
                        on conflict (profile_id, job_id) where status not in ('FAILED','WITHDRAWN') do nothing
                        """, applicationId, jobId, profileId, mode, identityKey);

                if (inserted == 0) {
                    UUID winner = findLiveApplication(profileId, jobId)
                            .orElseThrow(() -> new IllegalStateException(
                                    "application insert conflicted but no live row exists for " + profileId + "/" + jobId));
                    return new CreatedApplication(winner, false, statusOf(winner));
                }
                db.update("""
                    insert into application_events (id, application_id, type, payload, actor)
                    values (?, ?, 'APPLICATION_CREATED', ?::jsonb, 'SYSTEM')
                    """, UuidV7.generate(), applicationId,
                    "{\"event_key\":\"application-created:" + applicationId
                            + "\",\"source\":\"auto-match\",\"job_id\":\"" + jobId + "\"}");
                if (acknowledged) {
                    recordSponsorshipAcknowledgement(applicationId, profileId, jobId, acknowledgement, ackReasons);
                }

                var job = jobTitle(profileId, jobId);
                notifications.emit(new NotificationService.NotificationCommand(
                    NotificationEvents.APPLICATION_CREATED,
                    "APPLICATION",
                    applicationId,
                    Map.of(
                            "application_id", applicationId.toString(),
                            "profile_id", profileId.toString(),
                            "job_id", jobId.toString(),
                            "job_title", job.jobTitle(),
                            "company", job.company(),
                            "message", "Application created — " + job.jobTitle() + " at " + job.company(),
                            "detail", "Matched with an APPLY recommendation. CV, cover letter and answers are being prepared.",
                            "dedup_key", "application-created:" + applicationId
                    ),
                    UuidV7.generate(),
                    null));

                log.info("Pipeline created application {} for profile={} job={} (mode={})",
                        applicationId, profileId, jobId, mode);
                return new CreatedApplication(applicationId, true, "READY_TO_APPLY");
            });
        } catch (DuplicateKeyException e) {
            // Lost a race with a concurrent create. The failed transaction
            // rolled back entirely, so the winner is resolved fresh: the same
            // (profile, job) row makes this an idempotent replay; a live row
            // with the same identity key is a cross-source duplicate.
            Optional<UUID> sameJob = findLiveApplication(profileId, jobId);
            if (sameJob.isPresent()) {
                return new CreatedApplication(sameJob.get(), false, statusOf(sameJob.get()));
            }
            for (var duplicate : identityService.findDuplicates(profileId, jobId)) {
                throw new DuplicateApplicationException(duplicate.applicationId(), duplicate.jobId(),
                        duplicate.identityKey(), duplicate.matchReason());
            }
            if (identityKey != null) {
                for (var duplicate : identityService.findByIdentity(profileId, identityKey)) {
                    throw new DuplicateApplicationException(duplicate.applicationId(), duplicate.jobId(),
                            duplicate.identityKey(), duplicate.matchReason());
                }
            }
            throw e;
        }
        return created;
    }

    private void recordSponsorshipAcknowledgement(UUID applicationId, UUID profileId, UUID jobId,
                                                  SponsorshipAcknowledgement acknowledgement, List<String> reasons) {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("policy_version", SPONSORSHIP_ACK_POLICY_VERSION);
        payload.put("job_id", jobId.toString());
        payload.put("entry_point", acknowledgement.entryPoint());
        payload.put("acknowledged_at", java.time.Instant.now().toString());
        payload.put("unverified_reasons", reasons);
        payload.put("statement", "The candidate chose to continue although employer sponsorship is unverified. "
                + "This is not evidence of sponsorship or of the right to work, and grants no new permission.");
        payload.put("acknowledgement_text", SPONSORSHIP_ACK_TEXT);
        try {
            db.update("""
                    insert into application_events (id, application_id, profile_id, type, payload, actor)
                    values (?, ?, ?, ?, ?::jsonb, ?)
                    """, UuidV7.generate(), applicationId, profileId, SPONSORSHIP_ACK_EVENT,
                    objectMapper.writeValueAsString(payload),
                    acknowledgement.actor() == null ? "CANDIDATE" : acknowledgement.actor());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not record the sponsorship acknowledgement", e);
        }
    }

    private record JobSummary(String jobTitle, String company) {}

    private JobSummary jobTitle(UUID profileId, UUID jobId) {
        var rows = db.queryForList(
                "select title, coalesce(company_name_raw, '') as company from jobs where id = ?", jobId);
        if (rows.isEmpty()) {
            throw new IllegalStateException("job vanished during application creation: " + jobId);
        }
        return new JobSummary(String.valueOf(rows.get(0).get("title")), String.valueOf(rows.get(0).get("company")));
    }

    private Optional<UUID> findLiveApplication(UUID profileId, UUID jobId) {
        return db.query("""
                select id from applications
                where profile_id = ? and job_id = ? and status not in ('FAILED','WITHDRAWN')
                limit 1
                """, (rs, n) -> (UUID) rs.getObject(1), profileId, jobId).stream().findFirst();
    }

    private String statusOf(UUID applicationId) {
        String status = db.queryForObject("select status from applications where id = ?",
                String.class, applicationId);
        return status == null ? "READY_TO_APPLY" : status;
    }
}
