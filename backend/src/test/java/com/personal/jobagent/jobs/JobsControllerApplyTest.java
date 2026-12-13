package com.personal.jobagent.jobs;

import com.personal.jobagent.application.ApplicationPipelineService;
import com.personal.jobagent.common.ApiError;
import com.personal.jobagent.security.OwnerContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The explicit human decision on a REVIEW match: one owned application per
 * (profile, job), idempotent under double clicks and replays, and a foreign
 * or profile-less caller never reaches the pipeline.
 */
class JobsControllerApplyTest {

    private static final UUID JOB = UUID.randomUUID();
    private static final UUID PROFILE = UUID.randomUUID();
    private static final UUID APPLICATION = UUID.randomUUID();

    private final JobRepository jobRepository = mock(JobRepository.class);
    private final OwnerContext ownerContext = mock(OwnerContext.class);
    private final ApplicationPipelineService pipeline = mock(ApplicationPipelineService.class);
    private JobsController controller;

    @BeforeEach
    void setUp() {
        controller = new JobsController(jobRepository, null, ownerContext, pipeline);
        when(ownerContext.profileIdOrNull()).thenReturn(PROFILE);
    }

    @Test
    void anExplicitApplyCreatesOneOwnedApplication() {
        when(pipeline.createApplicationFromMatch(eq(PROFILE), eq(JOB), isNull())).thenReturn(
                new ApplicationPipelineService.CreatedApplication(APPLICATION, true, "READY_TO_APPLY"));

        ResponseEntity<?> response = controller.applyToJob(JOB, null);

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(response.getBody()).isEqualTo(java.util.Map.of(
                "application_id", APPLICATION.toString(), "created", true, "status", "READY_TO_APPLY"));
    }

    @Test
    void aSecondApplyReplaysTheExistingApplicationInsteadOfDuplicating() {
        when(pipeline.createApplicationFromMatch(eq(PROFILE), eq(JOB), isNull())).thenReturn(
                new ApplicationPipelineService.CreatedApplication(APPLICATION, false, "READY_TO_APPLY"));

        ResponseEntity<?> response = controller.applyToJob(JOB, null);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(((java.util.Map<?, ?>) response.getBody()).get("created")).isEqualTo(false);
    }

    @Test
    void aCallerWithoutAProfileIsRejectedBeforeTouchingThePipeline() {
        when(ownerContext.profileIdOrNull()).thenReturn(null);

        assertThat(controller.applyToJob(JOB, null).getStatusCode().value()).isEqualTo(400);
        org.mockito.Mockito.verifyNoInteractions(pipeline);
    }

    @Test
    void anUnknownJobIsReportedAsNotFound() {
        when(pipeline.createApplicationFromMatch(eq(PROFILE), any(), any()))
                .thenThrow(new IllegalArgumentException("Job not found: " + JOB));

        assertThat(controller.applyToJob(JOB, null).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void withoutAnAcknowledgementAnUnverifiedSponsorshipJobAsksForOneAndCreatesNothing() {
        when(pipeline.createApplicationFromMatch(eq(PROFILE), eq(JOB), isNull())).thenReturn(
                new ApplicationPipelineService.CreatedApplication(null, false,
                        ApplicationPipelineService.SPONSORSHIP_ACK_REQUIRED));

        ResponseEntity<?> response = controller.applyToJob(JOB, new JobsController.ApplyRequest(false));

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        var body = (java.util.Map<?, ?>) response.getBody();
        assertThat(body.get("code")).isEqualTo(ApplicationPipelineService.SPONSORSHIP_ACK_REQUIRED);
        assertThat(String.valueOf(body.get("error"))).contains("Employer sponsorship has not been verified");
        assertThat(body.get("policyVersion")).isEqualTo(ApplicationPipelineService.SPONSORSHIP_ACK_POLICY_VERSION);
    }

    @Test
    void theAcknowledgementDescribesAnswerReuseTruthfullyAndClaimsNoPermission() {
        String text = String.valueOf(JobsController.sponsorshipAcknowledgementRequired().get("acknowledgement"));
        assertThat(text).isEqualTo(ApplicationPipelineService.SPONSORSHIP_ACK_TEXT)
                .contains("has not verified this employer's visa sponsorship")
                .contains("does not confirm sponsorship or my right to work")
                .contains("never invents, infers or declares a right-to-work or sponsorship answer")
                .contains("only reuses an answer I have already confirmed for an identically worded question")
                .contains("any other such question is left for me to answer")
                .doesNotContainIgnoringCase("will not answer");
        // The wording changed, so the recorded policy version moved on with it.
        assertThat(ApplicationPipelineService.SPONSORSHIP_ACK_POLICY_VERSION).isEqualTo("sponsorship-unverified-ack-v2");
    }

    @Test
    void anExplicitAcknowledgementIsPassedOnAsTheCandidatesOwnManualChoice() {
        when(ownerContext.actorOr("candidate")).thenReturn("candidate@example.test");
        when(pipeline.createApplicationFromMatch(eq(PROFILE), eq(JOB), any(ApplicationPipelineService.SponsorshipAcknowledgement.class)))
                .thenReturn(new ApplicationPipelineService.CreatedApplication(APPLICATION, true, "READY_TO_APPLY"));

        ResponseEntity<?> response = controller.applyToJob(JOB, new JobsController.ApplyRequest(true));

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        verify(pipeline).createApplicationFromMatch(PROFILE, JOB,
                new ApplicationPipelineService.SponsorshipAcknowledgement("JOB_APPLY", "candidate@example.test"));
    }
}
