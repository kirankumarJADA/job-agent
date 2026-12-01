package com.personal.jobagent.qa;

import com.personal.jobagent.audit.AuditEntry;
import com.personal.jobagent.audit.AuditLogWriter;
import com.personal.jobagent.common.ApiError;
import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.documents.DocumentFactValidator;
import com.personal.jobagent.jobs.JobRecord;
import com.personal.jobagent.jobs.JobRepository;
import com.personal.jobagent.profile.ProfileRecord;
import com.personal.jobagent.profile.ProfileRepository;
import com.personal.jobagent.security.AppUserDetails;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/application-answers")
public class ApplicationAnswerController {

    private final ApplicationAnswerService answerService;
    private final ApplicationAnswerRepository answerRepository;
    private final ProfileRepository profileRepository;
    private final AuditLogWriter auditLogWriter;
    private final com.personal.jobagent.apply.ApplyPackageGuard packageGuard;
    private final JobRepository jobRepository;
    /** One unit for an answer update: the answer row, approval invalidations and the audit record. */
    private final TransactionOperations transactions;

    public ApplicationAnswerController(ApplicationAnswerService answerService,
                                     ApplicationAnswerRepository answerRepository,
                                     ProfileRepository profileRepository,
                                     AuditLogWriter auditLogWriter,
                                     com.personal.jobagent.apply.ApplyPackageGuard packageGuard) {
        this(answerService, answerRepository, profileRepository, auditLogWriter, packageGuard, null);
    }

    public ApplicationAnswerController(ApplicationAnswerService answerService,
                                     ApplicationAnswerRepository answerRepository,
                                     ProfileRepository profileRepository,
                                     AuditLogWriter auditLogWriter,
                                     com.personal.jobagent.apply.ApplyPackageGuard packageGuard,
                                     JobRepository jobRepository) {
        this(answerService, answerRepository, profileRepository, auditLogWriter, packageGuard, jobRepository,
                TransactionOperations.withoutTransaction());
    }

    @Autowired
    public ApplicationAnswerController(ApplicationAnswerService answerService,
                                     ApplicationAnswerRepository answerRepository,
                                     ProfileRepository profileRepository,
                                     AuditLogWriter auditLogWriter,
                                     com.personal.jobagent.apply.ApplyPackageGuard packageGuard,
                                     @Autowired(required = false) JobRepository jobRepository,
                                     PlatformTransactionManager transactionManager) {
        this(answerService, answerRepository, profileRepository, auditLogWriter, packageGuard, jobRepository,
                (TransactionOperations) new TransactionTemplate(transactionManager));
    }

    private ApplicationAnswerController(ApplicationAnswerService answerService,
                                        ApplicationAnswerRepository answerRepository,
                                        ProfileRepository profileRepository,
                                        AuditLogWriter auditLogWriter,
                                        com.personal.jobagent.apply.ApplyPackageGuard packageGuard,
                                        JobRepository jobRepository,
                                        TransactionOperations transactions) {
        this.answerService = answerService;
        this.answerRepository = answerRepository;
        this.profileRepository = profileRepository;
        this.auditLogWriter = auditLogWriter;
        this.packageGuard = packageGuard;
        this.jobRepository = jobRepository;
        this.transactions = transactions;
    }

    public record DraftAnswerRequest(UUID jobId, UUID applicationId, String questionText) {}
    /**
     * {@code reuseAcrossJobs}: the candidate's explicit choice to let this confirmed answer fill the same
     * question (exact wording) on other jobs. Null keeps the current choice while the answer stays confirmed.
     */
    public record UpdateAnswerRequest(String status, String answerText, Boolean confirmForAutofill,
                                      Boolean reuseAcrossJobs) {
        public UpdateAnswerRequest(String status, String answerText, Boolean confirmForAutofill) {
            this(status, answerText, confirmForAutofill, null);
        }

        public UpdateAnswerRequest(String status, String answerText) {
            this(status, answerText, null, null);
        }
    }

    /** Company- or role-specific answers are never reused for another employer. */
    private static final Set<String> NON_REUSABLE_QUESTION_TYPES = Set.of("WHY_COMPANY", "WHY_ROLE");

    /**
     * Lists the caller's own drafted answers for a job.
     *
     * <p>Scoped by the caller's profile: previously every account's answers for
     * the job were returned together. An account with no profile has no answers,
     * so it gets an empty list rather than a server error.
     */
    @GetMapping("/job/{jobId}")
    public List<ApplicationAnswerRecord> listByJob(@PathVariable UUID jobId) {
        UUID profileId = currentProfileIdOrNull();
        if (profileId == null) {
            return List.of();
        }
        return answerRepository.findByJobIdForProfile(jobId, profileId);
    }

    /**
     * Reads one answer, only if the caller owns it. Another account's answer is
     * indistinguishable from a missing one (404).
     */
    @GetMapping("/{id}")
    public ResponseEntity<?> getAnswer(@PathVariable UUID id, HttpServletRequest request) {
        UUID profileId = currentProfileIdOrNull();
        if (profileId == null) {
            return notFound(request, "Answer not found");
        }
        return answerRepository.findByIdForProfile(id, profileId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> notFound(request, "Answer not found"));
    }

    @PostMapping("/draft")
    public ResponseEntity<?> draftAnswer(@RequestBody DraftAnswerRequest body, HttpServletRequest request) {
        if (body.jobId() == null || body.questionText() == null || body.questionText().isBlank()) {
            return ResponseEntity.badRequest()
                    .body(ApiError.of(400, "Bad Request", "jobId and questionText are required", request.getRequestURI(), correlationId()));
        }

        UUID profileId = currentProfileId();
        // The application id comes from the request body: it must be the
        // caller's own application for this job, or the answer could be
        // attached to another account's application.
        if (!answerRepository.applicationBelongs(profileId, body.jobId(), body.applicationId())) {
            return notFound(request, "Application not found for this job");
        }
        ApplicationAnswerService.AnswerResult result = answerService.draftAnswer(profileId, body.jobId(), body.applicationId(), body.questionText());

        auditLogWriter.write(new AuditEntry(
                actorEmail(),
                "APPLICATION_ANSWER_DRAFTED",
                "APPLICATION_ANSWER",
                result.record().id(),
                Map.of(),
                Map.of("status", result.outcome(), "jobId", body.jobId().toString()),
                request.getRemoteAddr(),
                UuidV7.generate()
        ));

        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    /**
     * Updates one of the caller's own answers. Lookup and write are both scoped
     * by the caller's profile, so another account's answer cannot be read or
     * modified here.
     */
    @PutMapping("/{id}")
    public ResponseEntity<?> updateAnswer(@PathVariable UUID id, @RequestBody UpdateAnswerRequest body, HttpServletRequest request) {
        UUID profileId = currentProfileIdOrNull();
        if (profileId == null) {
            return notFound(request, "Answer not found");
        }

        var existing = answerRepository.findByIdForProfile(id, profileId);
        if (existing.isEmpty()) {
            return notFound(request, "Answer not found");
        }

        String status = body.status() != null ? body.status() : existing.get().status();
        if (!List.of("ANSWERED", "NEEDS_USER_INPUT", "HARD_STOP").contains(status)) {
            return ResponseEntity.badRequest().body(ApiError.of(400, "Bad Request", "Unsupported answer status",
                    request.getRequestURI(), correlationId()));
        }
        String answerText = body.answerText() != null ? body.answerText() : existing.get().answerText();
        boolean humanConfirmed = Boolean.TRUE.equals(body.confirmForAutofill());
        if (humanConfirmed && (!"ANSWERED".equals(status) || answerText == null || answerText.isBlank())) {
            return ResponseEntity.badRequest().body(ApiError.of(400, "Bad Request",
                    "A non-empty ANSWERED response is required for autofill confirmation",
                    request.getRequestURI(), correlationId()));
        }
        if (body.confirmForAutofill() == null && body.answerText() == null
                && "ANSWERED".equals(status)) {
            humanConfirmed = existing.get().humanConfirmed();
        }
        if (body.confirmForAutofill() == null && body.answerText() != null) {
            humanConfirmed = false;
        }
        boolean wasReusable = Boolean.parseBoolean(String.valueOf(
                existing.get().validationNotes() == null ? null : existing.get().validationNotes().get("reusable")));
        if (Boolean.TRUE.equals(body.reuseAcrossJobs())) {
            if (!humanConfirmed) {
                return ResponseEntity.badRequest().body(ApiError.of(400, "Bad Request",
                        "Only a candidate-confirmed ANSWERED response can be reused across jobs",
                        request.getRequestURI(), correlationId()));
            }
            if (NON_REUSABLE_QUESTION_TYPES.contains(existing.get().questionType())) {
                return ResponseEntity.badRequest().body(ApiError.of(400, "Bad Request",
                        "Company- or role-specific answers cannot be reused across jobs",
                        request.getRequestURI(), correlationId()));
            }
        }
        // Fail closed: an answer that is no longer candidate-confirmed is never reusable.
        boolean reusable = humanConfirmed
                && (body.reuseAcrossJobs() != null ? body.reuseAcrossJobs() : wasReusable);
        if ("ANSWERED".equals(status) && answerText != null && !answerText.isBlank()
                && (body.answerText() != null || humanConfirmed)) {
            List<String> factBlockers = validateAnswerFacts(profileId, existing.get().jobId(), answerText);
            if (!factBlockers.isEmpty()) {
                return ResponseEntity.badRequest().body(ApiError.of(400, "Bad Request",
                        "Answer contains unverified factual claims: " + String.join("; ", factBlockers),
                        request.getRequestURI(), correlationId()));
            }
        }
        final boolean confirmed = humanConfirmed;
        final String actor = actorEmail();
        final String previousStatus = existing.get().status();
        // One transaction: the answer and its reuse choice (a single statement), the approval withdrawals and
        // the audit record either all commit or none do. A failure part-way never leaves a reusable answer
        // without its audit record, or a changed reusable answer next to packages that are still approved.
        try {
            transactions.executeWithoutResult(tx -> {
                answerRepository.updateStatusForProfile(id, status, body.answerText(), confirmed,
                        reusable != wasReusable ? reusable : null, profileId);
                // Phase 8.2: an edited, confirmed or unconfirmed answer changes what
                // the execution package would carry, so any approved package for the
                // application is re-evaluated instead of trusting a stale approval.
                packageGuard.answerChanged(profileId, id);
                // A reusable answer can feed any of the candidate's applications, so a change to one (or to whether
                // it is reusable) withdraws every approved package for the profile, as profile and preference edits do.
                if (reusable || wasReusable) {
                    packageGuard.invalidateForProfile(profileId, "reusable application answer changed");
                }
                auditLogWriter.write(new AuditEntry(
                        actor,
                        "APPLICATION_ANSWER_UPDATED",
                        "APPLICATION_ANSWER",
                        id,
                        Map.of("status", previousStatus, "reusable", wasReusable),
                        Map.of("status", status, "humanConfirmed", confirmed, "reusable", reusable),
                        request.getRemoteAddr(),
                        UuidV7.generate()
                ));
            });
        } catch (DataAccessException | TransactionException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ApiError.of(503, "Service Unavailable",
                    "The answer could not be saved. Nothing was changed; please try again.",
                    request.getRequestURI(), correlationId()));
        }

        return ResponseEntity.ok(answerRepository.findByIdForProfile(id, profileId).orElseThrow());
    }

    private List<String> validateAnswerFacts(UUID profileId, UUID jobId, String answerText) {
        var profile = profileRepository.findById(profileId).orElse(null);
        JobRecord job = jobRepository == null || jobId == null ? null : jobRepository.findById(jobId).orElse(null);
        DocumentFactValidator.Report report = new DocumentFactValidator().validate(
                answerText,
                new DocumentFactValidator.CandidateFacts(
                        profileRepository.findSkills(profileId),
                        profileRepository.findExperiences(profileId),
                        profileRepository.findEducation(profileId),
                        profileRepository.findProjects(profileId),
                        profileRepository.findCertifications(profileId),
                        profile != null && profile.workEligibility() != null ? profile.workEligibility() : Map.of(),
                        profile != null ? profile.professionalSummary() : null),
                new DocumentFactValidator.JobContext(
                        job != null ? job.companyNameRaw() : null,
                        job != null ? job.skillsExtracted() : List.of()));
        List<String> blockers = new ArrayList<>();
        for (var finding : report.findings()) {
            if (finding.severity() == DocumentFactValidator.Severity.BLOCKER) {
                blockers.add(finding.message());
            }
        }
        return blockers;
    }

    private ResponseEntity<?> notFound(HttpServletRequest request, String detail) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiError.of(404, "Not Found", detail, request.getRequestURI(), correlationId()));
    }

    private String correlationId() {
        return String.valueOf(org.slf4j.MDC.get("correlation_id"));
    }

    private String actorEmail() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null ? authentication.getName() : "UNKNOWN";
    }

    private UUID currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        AppUserDetails principal = (AppUserDetails) authentication.getPrincipal();
        return principal.getUserId();
    }

    private UUID currentProfileId() {
        return profileRepository.findByUserId(currentUserId())
                .map(ProfileRecord::id)
                .orElseThrow(() -> new IllegalStateException("No profile exists for the current user"));
    }

    /**
     * Profile id for the authenticated caller, or null when the account has no
     * profile yet — so authorization failures are answered with a clean 404
     * instead of surface as a 500.
     */
    private UUID currentProfileIdOrNull() {
        return profileRepository.findByUserId(currentUserId())
                .map(ProfileRecord::id)
                .orElse(null);
    }
}