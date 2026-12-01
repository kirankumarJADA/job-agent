package com.personal.jobagent.apply;

import com.personal.jobagent.audit.AuditEntry;
import com.personal.jobagent.audit.AuditLogWriter;
import com.personal.jobagent.automation.AutomationPlanRepository;
import com.personal.jobagent.notifications.NotificationEvents;
import com.personal.jobagent.notifications.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A package the pipeline deferred because the documents were unreviewed is retried once the candidate approves a
 * document, by re-queuing the existing re-preparation event. Only a deferred application with no plan qualifies,
 * and a failure never breaks the review itself.
 */
@SuppressWarnings("unchecked")
class ApplyPackageGuardDeferredRetryTest {

    private static final UUID PROFILE = UUID.randomUUID();
    private static final UUID APPLICATION = UUID.randomUUID();
    private static final UUID JOB = UUID.randomUUID();
    private static final UUID CV = UUID.randomUUID();
    private static final UUID LETTER = UUID.randomUUID();

    private JdbcTemplate db;
    private AuditLogWriter audit;
    private NotificationService events;
    private ObjectProvider<NotificationService> provider;
    private ApplyPackageGuard guard;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        audit = mock(AuditLogWriter.class);
        events = mock(NotificationService.class);
        provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(events);
        guard = new ApplyPackageGuard(db, mock(AutomationPlanRepository.class), audit, provider);
    }

    private void applicationOf(String sql, UUID entityId, List<UUID> result) {
        when(db.query(eq(sql), any(RowMapper.class), eq(entityId), eq(PROFILE))).thenReturn((List) result);
    }

    private void deferredWithoutPlan(List<UUID> jobIds) {
        when(db.query(eq(ApplyPackageGuard.DEFERRED_WITHOUT_PLAN_SQL), any(RowMapper.class), eq(APPLICATION), eq(PROFILE)))
                .thenReturn((List) jobIds);
    }

    @Test
    void approvingTheCvOfADeferredApplicationWithoutAPlanQueuesOneRePreparation() {
        applicationOf(ApplyPackageGuard.CV_APPLICATION_SQL, CV, List.of(APPLICATION));
        deferredWithoutPlan(List.of(JOB));

        guard.cvApproved(PROFILE, CV);

        verify(events).emit(argThat(cmd -> NotificationEvents.APPLICATION_REPREPARATION_REQUESTED.equals(cmd.eventType())
                && "APPLICATION".equals(cmd.aggregateType())
                && APPLICATION.equals(cmd.aggregateId())
                && Map.of("application_id", APPLICATION.toString(), "profile_id", PROFILE.toString(),
                        "job_id", JOB.toString()).equals(cmd.payload())));
        verify(audit).write(argThat((AuditEntry e) -> "DEFERRED_PACKAGE_RETRY_QUEUED".equals(e.action())
                && APPLICATION.equals(e.entityId())));
    }

    @Test
    void approvingTheLetterOfADeferredApplicationUsesTheCoverLetterLookup() {
        applicationOf(ApplyPackageGuard.LETTER_APPLICATION_SQL, LETTER, List.of(APPLICATION));
        deferredWithoutPlan(List.of(JOB));

        guard.letterApproved(PROFILE, LETTER);

        verify(events).emit(argThat(cmd -> NotificationEvents.APPLICATION_REPREPARATION_REQUESTED.equals(cmd.eventType())
                && APPLICATION.equals(cmd.aggregateId())));
    }

    @Test
    void anApplicationThatWasNotDeferredOrAlreadyHasAPlanIsLeftAlone() {
        applicationOf(ApplyPackageGuard.CV_APPLICATION_SQL, CV, List.of(APPLICATION));
        deferredWithoutPlan(List.of());

        guard.cvApproved(PROFILE, CV);

        verify(events, never()).emit(any());
        verifyNoInteractions(audit);
    }

    @Test
    void aDocumentThatBelongsToNoApplicationOfThisCandidateQueuesNothing() {
        applicationOf(ApplyPackageGuard.CV_APPLICATION_SQL, CV, List.of());

        guard.cvApproved(PROFILE, CV);

        verify(db, never()).query(eq(ApplyPackageGuard.DEFERRED_WITHOUT_PLAN_SQL), any(RowMapper.class), any(), any());
        verify(events, never()).emit(any());
    }

    @Test
    void aDatabaseFailureNeverBreaksTheReview() {
        when(db.query(anyString(), any(RowMapper.class), any(), any())).thenThrow(new IllegalStateException("db down"));

        assertThatCode(() -> guard.cvApproved(PROFILE, CV)).doesNotThrowAnyException();
        verify(events, never()).emit(any());
    }

    @Test
    void withoutTheEventServiceNothingIsAttempted() {
        when(provider.getIfAvailable()).thenReturn(null);

        guard.cvApproved(PROFILE, CV);
        guard.letterApproved(PROFILE, LETTER);

        verifyNoInteractions(db);
    }
}
