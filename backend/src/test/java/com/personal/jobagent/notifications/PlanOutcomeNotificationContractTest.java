package com.personal.jobagent.notifications;

import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.events.Envelope;
import com.personal.jobagent.security.OwnerContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Contract: {@code AutomationController#notifyPlanOutcome} (producer) and
 * {@link NotificationEventHandler} (consumer).
 *
 * <p>The producer emits APPROVAL_REQUIRED (HUMAN_REQUIRED and RECONCILIATION_REQUIRED),
 * AUTOMATION_FAILURE (FAILED) and HARD_STOP (BLOCKED_ANTI_BOT) on the AUTOMATION_PLAN
 * aggregate with payload {plan_id, application_id, job_id, profile_id, detail}. The
 * consumer's default dedup keys discriminate on approval_id / step / reason, none of which
 * that payload carries, so every later outcome of the same plan collapsed onto the first
 * notification's key and was dropped by the dedup index. These are separate occurrences:
 * a plan reaches HUMAN_REQUIRED for review and later RECONCILIATION_REQUIRED after a real
 * submit click, a resumed UNIVERSAL plan reaches HUMAN_REQUIRED again, and a requeued plan
 * (same id) can fail or be blocked again.
 */
class PlanOutcomeNotificationContractTest {

    private NotificationService notificationService;
    private NotificationEventHandler handler;
    private final UUID planId = UuidV7.generate();
    private final UUID applicationId = UuidV7.generate();
    private final UUID jobId = UuidV7.generate();
    private final UUID profileId = UuidV7.generate();

    @BeforeEach
    void setUp() {
        notificationService = Mockito.mock(NotificationService.class);
        handler = new NotificationEventHandler(notificationService, Mockito.mock(OwnerContext.class));
    }

    /** Exactly the payload AutomationController#notifyPlanOutcome emits. */
    private Envelope planOutcome(String eventType, String detail) {
        return new Envelope(UuidV7.generate(), eventType, 1, Instant.now(), "AUTOMATION_PLAN", planId,
                UuidV7.generate(), null, Map.of(
                        "plan_id", planId.toString(),
                        "application_id", applicationId.toString(),
                        "job_id", jobId.toString(),
                        "profile_id", profileId.toString(),
                        "detail", detail));
    }

    private List<NotificationService.Delivery> deliver(Envelope... envelopes) {
        for (Envelope envelope : envelopes) handler.handle(envelope);
        ArgumentCaptor<NotificationService.Delivery> captor = ArgumentCaptor.forClass(NotificationService.Delivery.class);
        verify(notificationService, times(envelopes.length)).deliver(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void reconciliationRequiredAfterReviewIsNotDedupedAgainstTheEarlierApprovalNotification() {
        List<NotificationService.Delivery> delivered = deliver(
                planOutcome(NotificationEvents.APPROVAL_REQUIRED, "Form preparation finished; human review required"),
                planOutcome(NotificationEvents.APPROVAL_REQUIRED,
                        "Submit click completed but was not confirmed; human reconciliation is required."));

        assertThat(delivered.get(0).profileId()).isEqualTo(profileId);
        assertThat(delivered.get(1).dedupKey())
                .as("the reconciliation notice must not reuse the review notice's dedup key")
                .isNotEqualTo(delivered.get(0).dedupKey());
    }

    @Test
    void aRequeuedPlanThatFailsOrIsBlockedAgainIsNotifiedAgain() {
        List<NotificationService.Delivery> delivered = deliver(
                planOutcome(NotificationEvents.AUTOMATION_FAILURE, "STEP_FAILED"),
                planOutcome(NotificationEvents.AUTOMATION_FAILURE, "STEP_FAILED"),
                planOutcome(NotificationEvents.HARD_STOP, "CAPTCHA"),
                planOutcome(NotificationEvents.HARD_STOP, "CAPTCHA"));

        assertThat(delivered.get(1).dedupKey()).isNotEqualTo(delivered.get(0).dedupKey());
        assertThat(delivered.get(3).dedupKey()).isNotEqualTo(delivered.get(2).dedupKey());
    }

    @Test
    void aReplayOfTheSameOutboxEventStillCollapsesOntoOneNotification() {
        Envelope once = planOutcome(NotificationEvents.APPROVAL_REQUIRED, "Form preparation finished");
        List<NotificationService.Delivery> delivered = deliver(once, once);

        assertThat(delivered.get(1).dedupKey()).isEqualTo(delivered.get(0).dedupKey());
        assertThat(delivered.get(0).dedupKey()).startsWith("approval-required:").endsWith(":" + planId);
    }
}
