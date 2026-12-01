package com.personal.jobagent.qa;

import com.personal.jobagent.apply.ApplyPackageGuard;
import com.personal.jobagent.audit.AuditEntry;
import com.personal.jobagent.audit.AuditLogWriter;
import com.personal.jobagent.jobs.JobRepository;
import com.personal.jobagent.profile.ProfileRecord;
import com.personal.jobagent.profile.ProfileRepository;
import com.personal.jobagent.security.AppUserDetails;
import com.personal.jobagent.security.UserRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The candidate's explicit opt-in that lets a confirmed answer fill the same question on other jobs. The reuse
 * choice is written in the same statement as the answer; rollback of the whole unit is proven in ApplyWorkflowIT.
 */
class ApplicationAnswerReuseAcrossJobsTest {

    private final UUID userId = UUID.randomUUID();
    private final UUID profileId = UUID.randomUUID();
    private final UUID answerId = UUID.randomUUID();
    private final UUID jobId = UUID.randomUUID();
    private ApplicationAnswerRepository answers;
    private ApplyPackageGuard guard;
    private AuditLogWriter audit;
    private ApplicationAnswerController controller;
    private MockHttpServletRequest req;

    @BeforeEach
    void setUp() {
        ProfileRepository profiles = mock(ProfileRepository.class);
        ProfileRecord profile = new ProfileRecord(profileId, userId, null, null, null, Map.of(), Map.of(), null, Map.of(), 1L, "READY");
        when(profiles.findByUserId(userId)).thenReturn(Optional.of(profile));
        when(profiles.findById(profileId)).thenReturn(Optional.of(profile));
        answers = mock(ApplicationAnswerRepository.class);
        guard = mock(ApplyPackageGuard.class);
        audit = mock(AuditLogWriter.class);
        UserRecord user = new UserRecord(userId, "a@example.com", null, "Candidate A", "uid-a", "LOCAL");
        AppUserDetails principal = new AppUserDetails(user);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        controller = new ApplicationAnswerController(mock(ApplicationAnswerService.class), answers, profiles,
                audit, guard, mock(JobRepository.class));
        req = new MockHttpServletRequest();
        req.setRequestURI("/api/v1/application-answers/" + answerId);
    }

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    private void existing(String questionType, String status, String answerText, boolean confirmed,
                          Map<String, Object> notes) {
        when(answers.findByIdForProfile(answerId, profileId)).thenReturn(Optional.of(new ApplicationAnswerRecord(
                answerId, profileId, jobId, UUID.randomUUID(),
                "Are you legally authorized to work in the United Kingdom?*", questionType, answerText,
                BigDecimal.ZERO, status, notes, confirmed, Instant.now(), Instant.now())));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> state(Object auditState) {
        assertThat(auditState).isInstanceOf(Map.class);
        return (Map<String, Object>) auditState;
    }

    private AuditEntry auditEntry() {
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(audit).write(captor.capture());
        return captor.getValue();
    }

    @Test
    void confirmedAnswerMarkedReusableIsWrittenWithTheAnswerAuditedAndWithdrawsProfilePackages() {
        existing("UNIVERSAL_DISCOVERED", "NEEDS_USER_INPUT", "", false, Map.of());

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "Yes", true, true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        // One statement carries the answer, its confirmation and the reuse choice.
        verify(answers).updateStatusForProfile(answerId, "ANSWERED", "Yes", true, true, profileId);
        verify(guard).answerChanged(profileId, answerId);
        verify(guard).invalidateForProfile(eq(profileId), anyString());
        AuditEntry entry = auditEntry();
        assertThat(entry.action()).isEqualTo("APPLICATION_ANSWER_UPDATED");
        assertThat(state(entry.beforeState())).containsEntry("reusable", false);
        assertThat(state(entry.afterState())).containsEntry("reusable", true).containsEntry("humanConfirmed", true);
    }

    @Test
    void reuseIsRefusedForAnAnswerThatIsNotCandidateConfirmed() {
        existing("UNIVERSAL_DISCOVERED", "NEEDS_USER_INPUT", "", false, Map.of());

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "Yes", null, true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(String.valueOf(response.getBody())).contains("candidate-confirmed");
        verify(answers, never()).updateStatusForProfile(any(), anyString(), any(), anyBoolean(), any(), any());
        verify(guard, never()).invalidateForProfile(any(), anyString());
        verify(audit, never()).write(any());
    }

    @Test
    void companySpecificAnswersAreNeverReusable() {
        existing("WHY_COMPANY", "NEEDS_USER_INPUT", "", false, Map.of());

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "I admire the mission.", true, true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verify(answers, never()).updateStatusForProfile(any(), anyString(), any(), anyBoolean(), any(), any());
        verify(audit, never()).write(any());
    }

    @Test
    void editingAReusableAnswerWithoutReconfirmingRevokesReuseInTheSameWrite() {
        existing("UNIVERSAL_DISCOVERED", "ANSWERED", "Yes", true, Map.of("reusable", true));

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "No"), req);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(answers).updateStatusForProfile(answerId, "ANSWERED", "No", false, false, profileId);
        verify(guard).invalidateForProfile(eq(profileId), anyString());
        AuditEntry entry = auditEntry();
        assertThat(state(entry.beforeState())).containsEntry("reusable", true);
        assertThat(state(entry.afterState())).containsEntry("reusable", false).containsEntry("humanConfirmed", false);
    }

    @Test
    void explicitlyStoppingReuseKeepsTheConfirmedAnswerAndWithdrawsProfilePackages() {
        existing("UNIVERSAL_DISCOVERED", "ANSWERED", "Yes", true, Map.of("reusable", true));

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest(null, null, null, false), req);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(answers).updateStatusForProfile(answerId, "ANSWERED", null, true, false, profileId);
        verify(guard).invalidateForProfile(eq(profileId), anyString());
    }

    @Test
    void reconfirmingAReusableAnswerKeepsTheCandidatesChoiceWithoutRewritingIt() {
        existing("UNIVERSAL_DISCOVERED", "ANSWERED", "Yes", true, Map.of("reusable", true));

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest(null, null, true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(answers).updateStatusForProfile(eq(answerId), eq("ANSWERED"), isNull(), eq(true), isNull(), eq(profileId));
        // Still reusable, so approved packages that may carry it are re-evaluated.
        verify(guard).invalidateForProfile(eq(profileId), anyString());
        assertThat(state(auditEntry().afterState())).containsEntry("reusable", true);
    }

    @Test
    void anAnswerNeverMarkedReusableDoesNotTouchOtherApplications() {
        existing("UNIVERSAL_DISCOVERED", "NEEDS_USER_INPUT", "", false, Map.of());

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "Yes", true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(answers).updateStatusForProfile(eq(answerId), eq("ANSWERED"), eq("Yes"), eq(true), isNull(), eq(profileId));
        verify(guard, never()).invalidateForProfile(any(), anyString());
    }

    @Test
    void aFailedWriteIsReportedAsNothingChangedNotAsSuccess() {
        existing("UNIVERSAL_DISCOVERED", "NEEDS_USER_INPUT", "", false, Map.of());
        doThrow(new DataAccessResourceFailureException("injected audit failure")).when(audit).write(any());

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "Yes", true, true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(String.valueOf(response.getBody())).contains("Nothing was changed");
    }
}
