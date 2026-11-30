package com.personal.jobagent.automation;

import com.personal.jobagent.application.ApplicationStatusService;
import com.personal.jobagent.apply.ApplyReadinessService;
import com.personal.jobagent.audit.AuditLogWriter;
import com.personal.jobagent.common.AutomationMetrics;
import com.personal.jobagent.common.MaintenanceModeService;
import com.personal.jobagent.notifications.NotificationService;
import com.personal.jobagent.security.OwnerContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Once the {@code PRE_SUBMIT_ATTEMPTING} fence is recorded, the real submit click may already have reached the
 * employer. The worker reports FAILED (or BLOCKED_ANTI_BOT) from its generic error handler whenever anything throws
 * after that point: a click or navigation timeout, the confirmation page tearing down the DOM probe, the page
 * identity check after an off-origin redirect, or a SUBMITTED report the backend could not record. Such a report
 * must end the attempt in {@code RECONCILIATION_REQUIRED} (never FAILED, which reads as "nothing was sent" and is
 * re-preparable), and reconcile must refuse to prepare a retry from it.
 */
class PostFenceOutcomeReconciliationTest {

    private static final UUID PLAN_ID = UUID.randomUUID();
    private static final UUID APP_ID = UUID.randomUUID();
    private static final UUID JOB_ID = UUID.randomUUID();
    private static final UUID PROFILE_ID = UUID.randomUUID();
    private static final Set<String> SAFE_RETRY_CATEGORIES = Set.of("VALIDATION_ERROR", "SUBMISSION_REJECTED", "FORM_STILL_PRESENT");

    private AutomationPlanRepository plans;
    private OwnerContext owner;
    private GreenhouseExecutionPlanService greenhousePlans;
    private AshbyExecutionPlanService ashbyPlans;
    private WorkdayExecutionPlanService workdayPlans;
    private AutomationController controller;

    @BeforeEach
    void setUp() {
        plans = mock(AutomationPlanRepository.class);
        owner = mock(OwnerContext.class);
        greenhousePlans = mock(GreenhouseExecutionPlanService.class);
        ashbyPlans = mock(AshbyExecutionPlanService.class);
        workdayPlans = mock(WorkdayExecutionPlanService.class);
        when(owner.isWorkerRequest()).thenReturn(true);
        when(owner.actorOr(anyString())).thenReturn("worker");
        controller = new AutomationController(
                plans, mock(AuditLogWriter.class), owner, "worker-token",
                mock(ExecutionPackageService.class), mock(NotificationService.class), mock(AutomationMetrics.class),
                mock(ApplyReadinessService.class), mock(ApplyDocumentSelector.class),
                mock(ApplicationStatusService.class), greenhousePlans, ashbyPlans, workdayPlans,
                new MaintenanceModeService(false), null, null, null,
                null, mock(PostingLivenessService.class), mock(StandingAuthorizationService.class));
    }

    private static AutomationPlanRepository.PlanRow universalSubmitPlan(String status, List<Object> result) {
        return new AutomationPlanRepository.PlanRow(
                PLAN_ID, APP_ID, "https://careers.acme.example/apply", status,
                Map.of("planType", "UNIVERSAL",
                        "correlation", Map.of("jobId", JOB_ID.toString(), "applicationId", APP_ID.toString()),
                        "steps", List.of(
                                Map.of("id", "s1", "type", "UNIVERSAL_APPLY"),
                                Map.of("id", "s2", "type", "UNIVERSAL_SUBMIT_CLICK"))),
                result, true, Instant.now(), Instant.now());
    }

    /** What worker.js's generic catch reports after an exception (here: a click timeout after the fence). */
    private static AutomationController.OutcomeRequest workerErrorReport(String outcome) {
        return new AutomationController.OutcomeRequest(outcome, "locator.click: Timeout 30000ms exceeded.",
                List.of(Map.of("type", "PLAN_ERROR", "outcome", outcome, "message", "locator.click: Timeout 30000ms exceeded.",
                        "deadLetter", false)));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<Object> capturedReconciliationResult() {
        ArgumentCaptor<List> captor = ArgumentCaptor.forClass(List.class);
        verify(plans).transitionWithResult(eq(PLAN_ID), eq("RUNNING"), eq("RECONCILIATION_REQUIRED"), captor.capture());
        return (List<Object>) captor.getValue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "BLOCKED_ANTI_BOT", "COMPLETED"})
    void aTerminalWorkerOutcomeAfterThePreSubmitFenceEndsInReconciliationNeverInThatOutcome(String outcome) {
        when(plans.findById(PLAN_ID)).thenReturn(Optional.of(universalSubmitPlan("RUNNING", List.of())));
        when(plans.hasPreSubmitAttemptCheckpoint(PLAN_ID)).thenReturn(true);
        when(plans.transitionWithResult(eq(PLAN_ID), eq("RUNNING"), any(), any())).thenReturn(true);
        when(plans.transition(eq(PLAN_ID), eq("RUNNING"), any())).thenReturn(true);

        ResponseEntity<?> res = controller.complete(PLAN_ID, workerErrorReport(outcome));

        assertThat(res.getStatusCode().value()).as("body=%s", res.getBody()).isEqualTo(422);
        Map<?, ?> body = (Map<?, ?>) res.getBody();
        assertThat(body.get("status")).isEqualTo("RECONCILIATION_REQUIRED");
        verify(plans, never()).transitionWithResult(eq(PLAN_ID), eq("RUNNING"), eq(outcome), any());
        verify(plans, never()).transition(eq(PLAN_ID), eq("RUNNING"), eq(outcome));

        List<Object> result = capturedReconciliationResult();
        assertThat(result).hasSize(1);
        Map<?, ?> entry = (Map<?, ?>) result.get(0);
        assertThat(entry.get("type")).isEqualTo("SUBMISSION_RECONCILIATION");
        assertThat(entry.get("planType")).isEqualTo("UNIVERSAL");
        assertThat(entry.get("reportedOutcome")).isEqualTo(outcome);
        assertThat(String.valueOf(entry.get("category"))).isNotIn(SAFE_RETRY_CATEGORIES);
        assertThat(String.valueOf(entry.get("evidence"))).contains(outcome).contains("Timeout 30000ms exceeded");
    }

    @Test
    void aFailureBeforeThePreSubmitFenceIsStillRecordedAsFailed() {
        when(plans.findById(PLAN_ID)).thenReturn(Optional.of(universalSubmitPlan("RUNNING", List.of())));
        when(plans.hasPreSubmitAttemptCheckpoint(PLAN_ID)).thenReturn(false);
        when(plans.transitionWithResult(eq(PLAN_ID), eq("RUNNING"), eq("FAILED"), any())).thenReturn(true);

        ResponseEntity<?> res = controller.complete(PLAN_ID, workerErrorReport("FAILED"));

        assertThat(res.getStatusCode().value()).isEqualTo(204);
        verify(plans).transitionWithResult(eq(PLAN_ID), eq("RUNNING"), eq("FAILED"), any());
        verify(plans, never()).transitionWithResult(eq(PLAN_ID), eq("RUNNING"), eq("RECONCILIATION_REQUIRED"), any());
    }

    @Test
    void reconcileRefusesToPrepareARetryFromAPostFenceWorkerFailure() {
        when(plans.findById(PLAN_ID)).thenReturn(Optional.of(universalSubmitPlan("RUNNING", List.of())));
        when(plans.hasPreSubmitAttemptCheckpoint(PLAN_ID)).thenReturn(true);
        when(plans.transitionWithResult(eq(PLAN_ID), eq("RUNNING"), any(), any())).thenReturn(true);
        controller.complete(PLAN_ID, workerErrorReport("FAILED"));
        List<Object> stored = capturedReconciliationResult();

        // The candidate then asks for reconciliation of that plan.
        when(owner.isWorkerRequest()).thenReturn(false);
        when(owner.profileIdOrNull()).thenReturn(PROFILE_ID);
        when(owner.actorOr(anyString())).thenReturn("user");
        when(plans.owns(PROFILE_ID, PLAN_ID)).thenReturn(true);
        when(plans.find(PROFILE_ID, PLAN_ID)).thenReturn(Optional.of(universalSubmitPlan("RECONCILIATION_REQUIRED", stored)));

        ResponseEntity<?> res = controller.reconcile(PLAN_ID, new AutomationController.ReconcileRequest("checked"));

        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(((Map<?, ?>) res.getBody()).get("code")).isEqualTo("RECONCILIATION_EVIDENCE_INSUFFICIENT");
        verify(greenhousePlans, never()).createRetryExecutionPlan(any(), any(), any(), any());
        verify(ashbyPlans, never()).createRetryExecutionPlan(any(), any(), any(), any());
        verify(workdayPlans, never()).createRetryExecutionPlan(any(), any(), any(), any());
    }
}
