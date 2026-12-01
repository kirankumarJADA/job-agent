package com.personal.jobagent.qa;

import com.personal.jobagent.apply.ApplyPackageGuard;
import com.personal.jobagent.audit.AuditLogWriter;
import com.personal.jobagent.jobs.JobRepository;
import com.personal.jobagent.profile.ProfileRecord;
import com.personal.jobagent.profile.ProfileRepository;
import com.personal.jobagent.security.AppUserDetails;
import com.personal.jobagent.security.UserRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The candidate's explicit opt-in that lets a confirmed answer fill the same question on other jobs.
 */
class ApplicationAnswerReuseAcrossJobsTest {

    private final UUID userId = UUID.randomUUID();
    private final UUID profileId = UUID.randomUUID();
    private final UUID answerId = UUID.randomUUID();
    private final UUID jobId = UUID.randomUUID();
    private ApplicationAnswerRepository answers;
    private ApplyPackageGuard guard;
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
        UserRecord user = new UserRecord(userId, "a@example.com", null, "Candidate A", "uid-a", "LOCAL");
        AppUserDetails principal = new AppUserDetails(user);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        controller = new ApplicationAnswerController(mock(ApplicationAnswerService.class), answers, profiles,
                mock(AuditLogWriter.class), guard, mock(JobRepository.class));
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

    @Test
    void confirmedAnswerMarkedReusableWithdrawsEveryApprovedPackageForTheProfile() {
        existing("UNIVERSAL_DISCOVERED", "NEEDS_USER_INPUT", "", false, Map.of());

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "Yes", true, true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(answers).setReusableForProfile(answerId, true, profileId);
        verify(guard).invalidateForProfile(eq(profileId), anyString());
    }

    @Test
    void reuseIsRefusedForAnAnswerThatIsNotCandidateConfirmed() {
        existing("UNIVERSAL_DISCOVERED", "NEEDS_USER_INPUT", "", false, Map.of());

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "Yes", null, true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(String.valueOf(response.getBody())).contains("candidate-confirmed");
        verify(answers, never()).updateStatusForProfile(any(), anyString(), any(), anyBoolean(), any());
        verify(answers, never()).setReusableForProfile(any(), anyBoolean(), any());
    }

    @Test
    void companySpecificAnswersAreNeverReusable() {
        existing("WHY_COMPANY", "NEEDS_USER_INPUT", "", false, Map.of());

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "I admire the mission.", true, true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verify(answers, never()).setReusableForProfile(any(), anyBoolean(), any());
    }

    @Test
    void editingAReusableAnswerWithoutReconfirmingRevokesReuseAndWithdrawsPackages() {
        existing("UNIVERSAL_DISCOVERED", "ANSWERED", "Yes", true, Map.of("reusable", true));

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "No"), req);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(answers).setReusableForProfile(answerId, false, profileId);
        verify(guard).invalidateForProfile(eq(profileId), anyString());
    }

    @Test
    void reconfirmingAReusableAnswerKeepsTheCandidatesChoice() {
        existing("UNIVERSAL_DISCOVERED", "ANSWERED", "Yes", true, Map.of("reusable", true));

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest(null, null, true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(answers, never()).setReusableForProfile(any(), anyBoolean(), any());
    }

    @Test
    void anAnswerNeverMarkedReusableDoesNotTouchOtherApplications() {
        existing("UNIVERSAL_DISCOVERED", "NEEDS_USER_INPUT", "", false, Map.of());

        var response = controller.updateAnswer(answerId,
                new ApplicationAnswerController.UpdateAnswerRequest("ANSWERED", "Yes", true), req);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(answers, never()).setReusableForProfile(any(), anyBoolean(), any());
        verify(guard, never()).invalidateForProfile(any(), anyString());
    }
}
