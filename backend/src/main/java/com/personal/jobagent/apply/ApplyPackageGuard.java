package com.personal.jobagent.apply;

import com.personal.jobagent.audit.AuditEntry;
import com.personal.jobagent.audit.AuditLogWriter;
import com.personal.jobagent.automation.AutomationPlanRepository;
import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.notifications.NotificationEvents;
import com.personal.jobagent.notifications.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Keeps an approved execution package honest (Phase 8.2).
 *
 * <p>An approval says "the exact documents and answers in this package are
 * the ones I reviewed". When any of those records change afterwards — a CV
 * review is granted or withdrawn, a cover letter is approved, corrected or
 * unapproved, an answer is edited or unconfirmed — that statement is no
 * longer true, so the approval is withdrawn and the plan returns to human
 * review. The approval gate re-checks everything anyway; this makes the
 * invalidation visible and immediate instead of waiting for the next use.
 */
@Service
public class ApplyPackageGuard {

    private static final Logger log = LoggerFactory.getLogger(ApplyPackageGuard.class);

    /**
     * An application whose preparation succeeded but whose package was deferred because its documents were not
     * reviewed yet (ApplicationPipelineEventHandler records EXECUTION_PACKAGE_DEFERRED), and which still has no
     * automation plan. Returns its job id.
     */
    static final String DEFERRED_WITHOUT_PLAN_SQL = """
            select a.job_id from applications a
            where a.id = ? and a.profile_id = ? and a.status not in ('FAILED', 'WITHDRAWN')
              and exists (select 1 from application_events e
                          where e.application_id = a.id and e.type = 'EXECUTION_PACKAGE_DEFERRED')
              and not exists (select 1 from automation_plans p where p.application_id = a.id)
            """;
    static final String CV_APPLICATION_SQL = "select application_id from cv_versions where id = ? and profile_id = ?";
    static final String LETTER_APPLICATION_SQL = "select application_id from cover_letters where id = ? and profile_id = ?";

    private final JdbcTemplate db;
    private final AutomationPlanRepository plans;
    private final AuditLogWriter audit;
    private final ObjectProvider<NotificationService> notifications;

    public ApplyPackageGuard(JdbcTemplate db, AutomationPlanRepository plans, AuditLogWriter audit,
                             ObjectProvider<NotificationService> notifications) {
        this.db = db;
        this.plans = plans;
        this.audit = audit;
        this.notifications = notifications;
    }

    /** The candidate approved this tailored CV: a package deferred for want of that review may now be built. */
    public void cvApproved(UUID profileId, UUID cvVersionId) {
        retryDeferredPackage(profileId, CV_APPLICATION_SQL, cvVersionId, "CV_APPROVED");
    }

    /** The candidate approved this cover letter: a package deferred for want of that approval may now be built. */
    public void letterApproved(UUID profileId, UUID letterId) {
        retryDeferredPackage(profileId, LETTER_APPLICATION_SQL, letterId, "COVER_LETTER_APPROVED");
    }

    /**
     * The pipeline tells the candidate "Package deferred until your documents are reviewed", but nothing acted on
     * the review, so an autonomous application stalled until someone pressed "Build package". After an approval,
     * re-queue the existing re-preparation event for a deferred application that has no plan. It skips the
     * already-succeeded preparation steps and builds the plan through the same readiness and document-selection
     * gates and idempotency key; if another document still needs review, the package is simply deferred again.
     * Nothing is submitted here: the plan starts with Pass 1, and every submit gate is unchanged.
     */
    private void retryDeferredPackage(UUID profileId, String applicationSql, UUID entityId, String trigger) {
        NotificationService events = notifications == null ? null : notifications.getIfAvailable();
        if (profileId == null || entityId == null || events == null) return;
        try {
            UUID applicationId = db.query(applicationSql, (rs, n) -> (UUID) rs.getObject(1), entityId, profileId)
                    .stream().findFirst().orElse(null);
            if (applicationId == null) return;
            UUID jobId = db.query(DEFERRED_WITHOUT_PLAN_SQL, (rs, n) -> (UUID) rs.getObject(1), applicationId, profileId)
                    .stream().findFirst().orElse(null);
            if (jobId == null) return;
            events.emit(new NotificationService.NotificationCommand(
                    NotificationEvents.APPLICATION_REPREPARATION_REQUESTED,
                    "APPLICATION",
                    applicationId,
                    Map.of("application_id", applicationId.toString(),
                            "profile_id", profileId.toString(),
                            "job_id", jobId.toString()),
                    UuidV7.generate(),
                    null));
            audit.write(new AuditEntry("SYSTEM", "DEFERRED_PACKAGE_RETRY_QUEUED", "APPLICATION", applicationId,
                    Map.of(), Map.of("trigger", trigger), null, UuidV7.generate()));
            log.info("Deferred package retry queued for application {} ({})", applicationId, trigger);
        } catch (Exception e) {
            // Never let the retry break the candidate's review itself; the Build package action still works.
            log.warn("Could not queue a deferred package retry ({}): {}", trigger, e.getMessage());
        }
    }

    public void cvReviewChanged(UUID profileId, UUID cvVersionId) {
        resolveAndInvalidate(profileId,
                "select application_id from cv_versions where id = ? and profile_id = ?",
                cvVersionId, "CV review changed");
    }

    public void letterChanged(UUID profileId, UUID letterId) {
        resolveAndInvalidate(profileId,
                "select application_id from cover_letters where id = ? and profile_id = ?",
                letterId, "cover letter changed");
    }

    public void answerChanged(UUID profileId, UUID answerId) {
        UUID applicationId = db.query(
                        "select application_id from application_answers where id = ? and profile_id = ?",
                        (rs, n) -> (UUID) rs.getObject(1), answerId, profileId)
                .stream().findFirst().orElse(null);
        if (applicationId != null) {
            invalidateForApplication(profileId, applicationId, "application answer changed");
            return;
        }
        // A job-scoped answer (application_id IS NULL) can feed any active application for this job/profile.
        UUID jobId = db.query(
                        "select job_id from application_answers where id = ? and profile_id = ? and application_id is null",
                        (rs, n) -> (UUID) rs.getObject(1), answerId, profileId)
                .stream().findFirst().orElse(null);
        if (jobId == null) return;
        List<UUID> appIds = db.query(
                "select id from applications where profile_id = ? and job_id = ? and status not in ('FAILED','WITHDRAWN')",
                (rs, n) -> (UUID) rs.getObject(1), profileId, jobId);
        for (UUID id : appIds) {
            invalidateForApplication(profileId, id, "job-scoped application answer changed");
        }
    }

    private void resolveAndInvalidate(UUID profileId, String sql, UUID entityId, String reason) {
        UUID applicationId = db.query(sql, (rs, n) -> (UUID) rs.getObject(1), entityId, profileId)
                .stream().findFirst().orElse(null);
        if (applicationId == null) return;
        invalidateForApplication(profileId, applicationId, reason);
    }

    public void invalidateForProfile(UUID profileId, String reason) {
        if (profileId == null) return;
        int invalidated;
        try {
            invalidated = plans.invalidateApprovalsForProfile(profileId);
        } catch (Exception e) {
            log.warn("Could not invalidate profile approvals for profile {}: {}", profileId, e.getMessage());
            return;
        }
        if (invalidated <= 0) return;
        audit.write(new AuditEntry("SYSTEM", "PACKAGE_APPROVAL_INVALIDATED", "PROFILE", profileId,
                Map.of("submitApproved", true),
                Map.of("reason", reason == null ? "" : reason, "invalidatedCount", invalidated),
                null, UuidV7.generate()));
        log.info("Invalidated {} approval(s) for profile {} ({})", invalidated, profileId, reason);
    }

    /** Withdraws any approved package for this application; audited. */
    public void invalidateForApplication(UUID profileId, UUID applicationId, String reason) {
        int invalidated;
        try {
            invalidated = plans.invalidateApproval(applicationId);
        } catch (Exception e) {
            // Never let bookkeeping break the user's actual edit, and never
            // claim an invalidation happened when it did not.
            log.warn("Could not invalidate package approval for application {}: {}", applicationId, e.getMessage());
            return;
        }
        if (invalidated <= 0) return;
        audit.write(new AuditEntry("SYSTEM", "PACKAGE_APPROVAL_INVALIDATED", "APPLICATION", applicationId,
                Map.of("submitApproved", true),
                Map.of("reason", reason, "profileScope", profileId == null ? "" : profileId.toString()),
                null, UuidV7.generate()));
        log.info("Package approval invalidated for application {} ({})", applicationId, reason);
    }
}
