package com.personal.jobagent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.apply.ApplyReadinessService;
import com.personal.jobagent.audit.AuditLogWriter;
import com.personal.jobagent.automation.ApplyDocumentSelector;
import com.personal.jobagent.automation.AutomationPlanRepository;
import com.personal.jobagent.automation.ExecutionPackageService;
import com.personal.jobagent.automation.StandingAuthorizationService;
import com.personal.jobagent.common.AutomationMetrics;
import com.personal.jobagent.common.QuotaService;
import com.personal.jobagent.jobs.HardFilterResult;
import com.personal.jobagent.jobs.HardFilterService;
import com.personal.jobagent.jobs.JobRecord;
import com.personal.jobagent.jobs.JobRepository;
import com.personal.jobagent.preferences.PreferenceSetRecord;
import com.personal.jobagent.preferences.PreferenceSetRepository;
import com.personal.jobagent.preferences.StandingAutoApplyPolicy;
import com.personal.jobagent.security.OwnerContext;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StrictMatchingAndStandingPolicyTest {

    private static final UUID PROFILE_ID = UUID.randomUUID();
    private static final UUID JOB_ID = UUID.randomUUID();
    private static final UUID PLAN_ID = UUID.randomUUID();
    private static final UUID APP_ID = UUID.randomUUID();

    private static JobRecord job(String title, String locationRaw, String city, String country,
                                 String remoteType, String employmentType, String experienceLevel,
                                 BigDecimal salaryMin, BigDecimal salaryMax, UUID companyId) {
        return new JobRecord(
                JOB_ID, UUID.randomUUID(), "ext-1", companyId, "Acme Ltd",
                title, locationRaw, city, country, remoteType, employmentType, experienceLevel,
                salaryMin, salaryMax, "GBP", "Java role", List.of("Java"),
                "https://careers.acme.example/apply", "https://careers.acme.example/apply",
                Instant.now(), "SCORED").withSalaryPeriod("YEAR"); // annual GBP pay
    }

    private static PreferenceSetRecord prefs(String mode, Long salaryMin, String sponsorship,
                                             Map<String, Object> extraFilters) {
        return new PreferenceSetRecord(
                UUID.randomUUID(), PROFILE_ID,
                List.of("Software Engineer"), List.of(), List.of(), List.of(),
                List.of("London", "UK"), List.of("REMOTE", "HYBRID"),
                List.of("FULL_TIME"), List.of("MID"),
                salaryMin, sponsorship, List.of(), List.of(),
                mode, Map.of(), extraFilters, true);
    }

    @Test
    void hardFilterEvaluateStrictRejectsMissingMetadataWhileLenientEvaluateAllowsDiscovery() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        HardFilterService service = new HardFilterService(db);

        JobRecord incomplete = job("Software Engineer", null, null, null, null, null, null, null, null, null);
        PreferenceSetRecord strictPrefs = prefs("CONTROLLED_AUTO", 70000L, "SPONSORSHIP_REQUIRED", Map.of());

        // Lenient evaluation forgives missing job metadata for discovery, but never unverified sponsorship for a
        // candidate who requires it: that is the only reason it refuses this incomplete job.
        HardFilterResult lenient = service.evaluate(incomplete, strictPrefs);
        assertThat(lenient.passed()).isFalse();
        assertThat(lenient.reasons()).extracting(HardFilterResult.FilterReason::criterion).containsExactly("SPONSORSHIP");

        HardFilterResult strict = service.evaluateStrict(incomplete, strictPrefs, List.of("United Kingdom"));
        assertThat(strict.passed()).isFalse();
        assertThat(strict.reasons()).extracting(HardFilterResult.FilterReason::criterion)
                .contains("LOCATION", "COUNTRY", "REMOTE_TYPE", "EMPLOYMENT_TYPE", "EXPERIENCE_LEVEL", "SALARY_MIN", "SPONSORSHIP");

        UUID sponsorCo = UUID.randomUUID();
        Map<String, Object> registerRow = new java.util.HashMap<>();
        registerRow.put("source", "HOME_OFFICE_REGISTER");
        registerRow.put("licence_indicator", "CONFIRMED");
        registerRow.put("confidence", BigDecimal.valueOf(0.95));
        registerRow.put("valid_as_of", null);
        registerRow.put("fetched_at", java.sql.Timestamp.from(java.time.Instant.now()));
        when(db.queryForList(anyString(), eq(sponsorCo))).thenReturn(List.of(registerRow));
        JobRecord complete = job("Software Engineer", "London, United Kingdom", "London", "United Kingdom",
                "HYBRID", "FULL_TIME", "MID", BigDecimal.valueOf(75000), BigDecimal.valueOf(90000), sponsorCo);
        assertThat(service.evaluateStrict(complete, strictPrefs, List.of("United Kingdom")).passed()).isTrue();
    }

    @Test
    void standingAutoApplyPolicyFailsClosedByDefaultOrMalformedValues() {
        assertThat(StandingAutoApplyPolicy.fromExtraFilters(Map.of()).enabled()).isFalse();
        assertThat(StandingAutoApplyPolicy.fromExtraFilters(Map.of(
                "standingAutoSubmit", Map.of("enabled", true, "minScore", 105))).enabled()).isFalse();
        assertThat(StandingAutoApplyPolicy.fromExtraFilters(Map.of(
                "standingAutoSubmit", Map.of("enabled", true, "dailySubmitCap", 99))).enabled()).isFalse();

        StandingAutoApplyPolicy valid = StandingAutoApplyPolicy.fromExtraFilters(Map.of(
                "standingAutoSubmit", Map.of(
                        "enabled", true,
                        "minScore", 88,
                        "dailySubmitCap", 5,
                        "allowedCountries", List.of("UK"),
                        "permittedRoles", List.of("Software Engineer"))));
        assertThat(valid.enabled()).isTrue();
        assertThat(valid.minScore()).isEqualTo(88);
        assertThat(valid.dailySubmitCap()).isEqualTo(5);
        assertThat(valid.matchesPermittedRole("Senior Software Engineer", null)).isTrue();
        assertThat(valid.matchesPermittedRole("Engineering Manager", null)).isFalse();
    }

    @Test
    void decisionServiceRoutesMissingStrictMetadataToNeedsReviewWithoutQuota() {
        PreferenceSetRepository prefRepo = mock(PreferenceSetRepository.class);
        QuotaService quota = mock(QuotaService.class);
        JdbcTemplate db = mock(JdbcTemplate.class);
        AutomationMetrics metrics = mock(AutomationMetrics.class);
        ApprovalRuleHealthMonitor health = mock(ApprovalRuleHealthMonitor.class);
        HardFilterService hardFilters = new HardFilterService(db);
        JobRepository jobRepo = mock(JobRepository.class);

        PreferenceSetRecord standingPrefs = prefs("CONTROLLED_AUTO", 70000L, "SHOW_ALL",
                Map.of("standingAutoSubmit", Map.of("enabled", true, "minScore", 85, "dailySubmitCap", 5)));
        when(prefRepo.findActiveByProfileId(PROFILE_ID)).thenReturn(Optional.of(standingPrefs));
        when(db.queryForList(anyString(), eq(PROFILE_ID))).thenReturn(List.of(
                Map.of("auto_approve_enabled", true, "min_score", 80)));
        when(db.queryForList(contains("setup_status"), eq(String.class), any())).thenReturn(List.of("READY"));
        JobRecord missingSalaryJob = job("Software Engineer", "London, UK", "London", "UK",
                "HYBRID", "FULL_TIME", "MID", null, null, null);
        when(jobRepo.findById(JOB_ID)).thenReturn(Optional.of(missingSalaryJob));

        ApplicationDecisionService decisionService = new ApplicationDecisionService(
                prefRepo, quota, db, metrics, health, hardFilters, jobRepo);
        var result = decisionService.decide(PROFILE_ID, JOB_ID, 92, "APPLY");

        assertThat(result.decision()).isEqualTo("NEEDS_REVIEW");
        assertThat(result.reason()).contains("Strict auto-apply review required");
        verify(quota, never()).tryReserve(any(), anyString(), anyInt());
    }

    @Test
    void approvalRulesControllerDisablesAndInvalidatesStandingApprovals() {
        ApplicationDecisionService decisions = mock(ApplicationDecisionService.class);
        AuditLogWriter audit = mock(AuditLogWriter.class);
        OwnerContext owner = mock(OwnerContext.class);
        QuotaService quotas = mock(QuotaService.class);
        PreferenceSetRepository prefRepo = mock(PreferenceSetRepository.class);
        AutomationPlanRepository planRepo = mock(AutomationPlanRepository.class);
        HttpServletRequest req = mock(HttpServletRequest.class);

        when(owner.profileIdOrNull()).thenReturn(PROFILE_ID);
        when(owner.actorOr("user")).thenReturn("candidate");
        when(req.getRemoteAddr()).thenReturn("127.0.0.1");
        when(decisions.ruleState(PROFILE_ID)).thenReturn(new ApplicationDecisionService.RuleState(
                ApplicationDecisionService.RuleAvailability.CONFIGURED,
                new ApplicationDecisionService.UserApprovalRule(true, 85), null));
        when(decisions.saveRule(PROFILE_ID, true, 85))
                .thenReturn(new ApplicationDecisionService.UserApprovalRule(true, 85));
        when(prefRepo.findActiveByProfileId(PROFILE_ID)).thenReturn(Optional.of(prefs(
                "CONTROLLED_AUTO", 70000L, "SHOW_ALL",
                Map.of("standingAutoSubmit", Map.of("enabled", true, "minScore", 85, "dailySubmitCap", 5)))));

        @SuppressWarnings("unchecked")
        ObjectProvider<PreferenceSetRepository> prefProvider = mock(ObjectProvider.class);
        when(prefProvider.getIfAvailable()).thenReturn(prefRepo);
        @SuppressWarnings("unchecked")
        ObjectProvider<AutomationPlanRepository> planProvider = mock(ObjectProvider.class);
        when(planProvider.getIfAvailable()).thenReturn(planRepo);

        ApprovalRulesController controller = new ApprovalRulesController(
                decisions, audit, owner, quotas, null, prefProvider, planProvider);

        ResponseEntity<?> invalid = controller.put(new ApprovalRulesController.RuleRequest(
                true, 85, true, 85, 99, null, null), req);
        assertThat(invalid.getStatusCode().value()).isEqualTo(400);

        ResponseEntity<?> disabled = controller.put(new ApprovalRulesController.RuleRequest(
                true, 85, false, null, null, null, null), req);
        assertThat(disabled.getStatusCode().value()).isEqualTo(200);
        verify(planRepo).invalidateApprovalsForProfile(PROFILE_ID);
    }

    @Test
    @SuppressWarnings("unchecked")
    void standingAuthorizationDefersOnProhibitedDeclarationAndStaysDisabledByDefault() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        AutomationPlanRepository plans = mock(AutomationPlanRepository.class);
        ApplyReadinessService readiness = mock(ApplyReadinessService.class);
        ApplyDocumentSelector selector = mock(ApplyDocumentSelector.class);
        ExecutionPackageService packages = mock(ExecutionPackageService.class);
        HardFilterService hardFilters = new HardFilterService(db);
        PreferenceSetRepository prefRepo = mock(PreferenceSetRepository.class);
        ApplicationDecisionService decisions = mock(ApplicationDecisionService.class);
        QuotaService quota = mock(QuotaService.class);
        AuditLogWriter audit = mock(AuditLogWriter.class);

        StandingAuthorizationService standing = new StandingAuthorizationService(
                db, plans, readiness, selector, packages, null,
                hardFilters, prefRepo, decisions, quota, audit, new ObjectMapper(), null);

        Map<String, Object> planBody = Map.of(
                "planType", "UNIVERSAL",
                "steps", List.of(Map.of("id", "u1", "type", "UNIVERSAL_APPLY")));
        List<Object> outcomeWithDeclaration = List.of(Map.of(
                "type", "UNIVERSAL_OUTCOME",
                "requiredGaps", List.of(Map.of(
                        "questionText", "I certify under penalty of perjury",
                        "category", "PROHIBITED_DECLARATION",
                        "prohibitedDeclaration", true))));
        when(plans.findById(PLAN_ID)).thenReturn(Optional.of(new AutomationPlanRepository.PlanRow(
                PLAN_ID, APP_ID, "https://careers.acme.example/apply",
                "AWAITING_APPROVAL", planBody, outcomeWithDeclaration, false, null, Instant.now())));
        when(plans.findProfileId(PLAN_ID)).thenReturn(Optional.of(PROFILE_ID));

        // 1. Standing disabled -> returns false silently without audit or quota write
        when(prefRepo.findActiveByProfileId(PROFILE_ID)).thenReturn(Optional.of(
                prefs("CONTROLLED_AUTO", 70000L, "SHOW_ALL", Map.of())));
        assertThat(standing.tryAutoAuthorizeAfterPreparation(PLAN_ID)).isFalse();
        verify(audit, never()).write(any());

        // 2. Standing enabled + prohibited declaration -> defers with PROHIBITED_DECLARATION audit, never calls approve/authorize
        when(prefRepo.findActiveByProfileId(PROFILE_ID)).thenReturn(Optional.of(
                prefs("CONTROLLED_AUTO", 70000L, "SHOW_ALL",
                        Map.of("standingAutoSubmit", Map.of("enabled", true, "minScore", 85, "dailySubmitCap", 5)))));
        when(decisions.ruleState(PROFILE_ID)).thenReturn(new ApplicationDecisionService.RuleState(
                ApplicationDecisionService.RuleAvailability.CONFIGURED,
                new ApplicationDecisionService.UserApprovalRule(true, 85), null));

        assertThat(standing.tryAutoAuthorizeAfterPreparation(PLAN_ID)).isFalse();
        verify(plans, never()).authorizeStandingSubmission(any(), anyString());
        verify(quota, never()).tryReserve(any(), anyString(), anyInt(), anyInt());

        // 3. Real worker outcome contract mismatches MUST also defer safely (never pass checkPreparedOutcome):
        //    a) Greenhouse ApprovalRequiredError pause emits PLAN_ERROR + outcome=HUMAN_REQUIRED
        when(plans.findById(PLAN_ID)).thenReturn(Optional.of(new AutomationPlanRepository.PlanRow(
                PLAN_ID, APP_ID, "https://boards.greenhouse.io/acme/jobs/42",
                "AWAITING_APPROVAL",
                Map.of(
                        "planType", "GREENHOUSE",
                        "correlation", Map.of("jobId", JOB_ID.toString(), "applicationId", APP_ID.toString()),
                        "package", Map.of(
                                "planId", PLAN_ID.toString(),
                                "expectedUrl", "https://boards.greenhouse.io/acme/jobs/42"),
                        "steps", List.of(Map.of("id", "g1", "type", "FILL_FIELD"))),
                List.of(Map.of(
                        "type", "PLAN_ERROR",
                        "outcome", "HUMAN_REQUIRED",
                        "reason", "EMPLOYER_CREDENTIAL_NOT_FOUND",
                        "message", "No saved portal credential")),
                false, null, Instant.now())));
        assertThat(standing.tryAutoAuthorizeAfterPreparation(PLAN_ID)).isFalse();

        //    b) WORKDAY_OUTCOME (login/create-account readiness check) must never auto-authorize as an application
        when(plans.findById(PLAN_ID)).thenReturn(Optional.of(new AutomationPlanRepository.PlanRow(
                PLAN_ID, APP_ID, "https://acme.wd5.myworkdayjobs.com/jobs/42",
                "AWAITING_APPROVAL",
                Map.of("planType", "WORKDAY", "steps", List.of(Map.of("id", "wd1", "type", "WORKDAY_LOGIN"))),
                List.of(Map.of(
                        "type", "WORKDAY_OUTCOME",
                        "planType", "WORKDAY",
                        "credentialSaved", false,
                        "loginStatus", "CREDENTIAL_REQUIRED")),
                false, null, Instant.now())));
        assertThat(standing.tryAutoAuthorizeAfterPreparation(PLAN_ID)).isFalse();

        //    c) ASHBY_OUTCOME with formFound=false or rejected CV must defer safely
        when(plans.findById(PLAN_ID)).thenReturn(Optional.of(new AutomationPlanRepository.PlanRow(
                PLAN_ID, APP_ID, "https://jobs.ashbyhq.com/acme/42",
                "AWAITING_APPROVAL",
                Map.of("planType", "ASHBY", "steps", List.of(Map.of("id", "a1", "type", "ASHBY_APPLY"))),
                List.of(Map.of(
                        "type", "ASHBY_OUTCOME",
                        "planType", "ASHBY",
                        "formFound", false,
                        "requiredGaps", List.of())),
                false, null, Instant.now())));
        assertThat(standing.tryAutoAuthorizeAfterPreparation(PLAN_ID)).isFalse();

        //    d) UNIVERSAL_OUTCOME with validationErrorDetails / pausedForInput / rejected CV must defer cleanly
        when(plans.findById(PLAN_ID)).thenReturn(Optional.of(new AutomationPlanRepository.PlanRow(
                PLAN_ID, APP_ID, "https://careers.acme.example/apply",
                "AWAITING_APPROVAL",
                planBody,
                List.of(Map.of(
                        "type", "UNIVERSAL_OUTCOME",
                        "planType", "UNIVERSAL",
                        "requiredGaps", List.of(),
                        "validationErrorDetails", List.of(Map.of(
                                "message", "Enter a US phone number starting with +1",
                                "label", "Phone*",
                                "questionKey", "phone",
                                "scope", "field",
                                "source", "aria-errormessage")))),
                false, null, Instant.now())));
        assertThat(standing.tryAutoAuthorizeAfterPreparation(PLAN_ID)).isFalse();
        verify(plans, never()).authorizeStandingSubmission(any(), anyString());
        verify(quota, never()).tryReserve(any(), anyString(), anyInt(), anyInt());
    }

    // ── Standing authorization reads work eligibility through the shared reader ───────────────

    /** Runs standing authorization for one work_eligibility value and returns the audited deferral (code, detail). */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> standingDeferralFor(String workEligibilityJson) throws Exception {
        return standingDeferralFor(workEligibilityJson, false);
    }

    private static Map<String, Object> standingDeferralFor(String workEligibilityJson, boolean acknowledged) throws Exception {
        return standingDeferralFor(workEligibilityJson, acknowledged, List.of("READY"));
    }

    private static Map<String, Object> standingDeferralFor(String workEligibilityJson, boolean acknowledged,
                                                           List<String> setupRows) throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(contains("setup_status"), eq(String.class), any())).thenReturn(setupRows);
        when(db.queryForObject(org.mockito.ArgumentMatchers.contains("application_events"), eq(Boolean.class), eq(APP_ID),
                eq(ApplicationPipelineService.SPONSORSHIP_ACK_EVENT))).thenReturn(acknowledged);
        AutomationPlanRepository plans = mock(AutomationPlanRepository.class);
        PreferenceSetRepository prefRepo = mock(PreferenceSetRepository.class);
        ApplicationDecisionService decisions = mock(ApplicationDecisionService.class);
        AuditLogWriter audit = mock(AuditLogWriter.class);
        StandingAuthorizationService standing = new StandingAuthorizationService(
                db, plans, mock(ApplyReadinessService.class), mock(ApplyDocumentSelector.class),
                mock(ExecutionPackageService.class), null, new HardFilterService(db), prefRepo, decisions,
                mock(QuotaService.class), audit, new ObjectMapper(), null);

        // A clean, fully prepared UNIVERSAL plan, so the only thing left to decide is eligibility.
        when(plans.findById(PLAN_ID)).thenReturn(Optional.of(new AutomationPlanRepository.PlanRow(
                PLAN_ID, APP_ID, "https://careers.acme.example/apply", "AWAITING_APPROVAL",
                Map.of("planType", "UNIVERSAL", "steps", List.of(Map.of("id", "u1", "type", "UNIVERSAL_APPLY"))),
                List.of(Map.of("type", "UNIVERSAL_OUTCOME", "resumeUploadState", "ATTACHED")),
                false, null, Instant.now())));
        when(plans.findProfileId(PLAN_ID)).thenReturn(Optional.of(PROFILE_ID));
        when(prefRepo.findActiveByProfileId(PROFILE_ID)).thenReturn(Optional.of(prefs("CONTROLLED_AUTO", null, "SHOW_ALL",
                Map.of("standingAutoSubmit", Map.of("enabled", true, "minScore", 85, "dailySubmitCap", 5)))));
        when(decisions.ruleState(PROFILE_ID)).thenReturn(new ApplicationDecisionService.RuleState(
                ApplicationDecisionService.RuleAvailability.CONFIGURED,
                new ApplicationDecisionService.UserApprovalRule(true, 85), null));
        when(db.queryForList(org.mockito.ArgumentMatchers.contains("application_decisions"), eq(PROFILE_ID), eq(JOB_ID)))
                .thenReturn(List.of(Map.of("decision", "AUTO_APPLY", "match_score", 95)));
        // The candidate's own statement, as profiles.work_eligibility holds it (read by the plan context query
        // and, for the sponsorship need, by the hard filter).
        when(db.queryForList(org.mockito.ArgumentMatchers.contains("from profiles"), eq(PROFILE_ID)))
                .thenReturn(List.of(Map.of("work_eligibility", workEligibilityJson)));

        java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        when(rs.getString("app_status")).thenReturn("READY_TO_APPLY");
        when(rs.getObject("job_id")).thenReturn(JOB_ID);
        when(rs.getString("title")).thenReturn("Software Engineer");
        when(rs.getString("location_raw")).thenReturn("London, UK");
        when(rs.getString("city")).thenReturn("London");
        when(rs.getString("country")).thenReturn("UK");
        when(rs.getString("remote_type")).thenReturn("HYBRID");
        when(rs.getString("employment_type")).thenReturn("FULL_TIME");
        when(rs.getString("experience_level")).thenReturn("MID");
        when(rs.getString("job_status")).thenReturn("SCORED");
        when(rs.getString("application_url")).thenReturn("https://careers.acme.example/apply");
        when(rs.getString("job_salary_period")).thenReturn("YEAR");
        when(rs.getString("work_eligibility_json")).thenReturn(workEligibilityJson);
        when(db.query(org.mockito.ArgumentMatchers.contains("from automation_plans p"), any(RowMapper.class), any(), any()))
                .thenAnswer(inv -> List.of(((RowMapper<?>) inv.getArgument(1)).mapRow(rs, 0)));

        assertThat(standing.tryAutoAuthorizeAfterPreparation(PLAN_ID)).isFalse();
        verify(plans, never()).authorizeStandingSubmission(any(), anyString());

        org.mockito.ArgumentCaptor<com.personal.jobagent.audit.AuditEntry> entry =
                org.mockito.ArgumentCaptor.forClass(com.personal.jobagent.audit.AuditEntry.class);
        verify(audit).write(entry.capture());
        assertThat(entry.getValue().action()).isEqualTo("STANDING_SUBMIT_DEFERRED");
        return (Map<String, Object>) entry.getValue().afterState();
    }

    @Test
    void standingAuthorizationRefusesUnknownOrContradictoryWorkEligibility() throws Exception {
        for (String json : List.of("{}",
                "{\"visaStatus\":\"VISA_HELD\"}",
                "{\"visaStatus\":\"REQUIRES_SPONSORSHIP\",\"rightToWork\":true}",
                "{\"eligible\":false}")) {
            Map<String, Object> deferral = standingDeferralFor(json);
            assertThat(deferral.get("reasonCode")).as(json).isEqualTo("WORK_ELIGIBILITY_FAILED");
            assertThat(String.valueOf(deferral.get("detail"))).as(json).contains("work eligibility is unknown");
        }
    }

    @Test
    void standingAuthorizationEnforcesTheSeededProfilesSponsorshipNeedDespiteShowAll() throws Exception {
        // Exactly the V002 seed's shape: snake_case keys and the legacy lowercase value, with a SHOW_ALL policy.
        Map<String, Object> deferral = standingDeferralFor(
                "{\"right_to_work_uk\": false, \"visa_status\": \"requires_sponsorship\"}");
        assertThat(deferral.get("reasonCode")).isEqualTo("STRICT_ELIGIBILITY_FAILED");
        assertThat(String.valueOf(deferral.get("detail")))
                .startsWith("Your profile states you require visa sponsorship")
                .contains("sponsor licence is unverified");
    }

    @Test
    void anApplicationCarryingAManualSponsorshipAcknowledgementNeverEntersStandingSubmission() throws Exception {
        // Even for an unrestricted candidate whose job would otherwise pass: the acknowledgement is not permission.
        Map<String, Object> deferral = standingDeferralFor(
                "{\"rightToWork\":true,\"visaStatus\":\"SETTLED_OR_CITIZEN\"}", true);
        assertThat(deferral.get("reasonCode")).isEqualTo("MANUAL_ACKNOWLEDGEMENT_ONLY");
    }

    @Test
    void standingAuthorizationDefersAnIncompleteProfileInsteadOfSubmitting() throws Exception {
        String unrestricted = "{\"rightToWork\":true,\"visaStatus\":\"SETTLED_OR_CITIZEN\"}";
        for (List<String> setup : List.of(List.of("INCOMPLETE"), List.<String>of())) {
            Map<String, Object> deferral = standingDeferralFor(unrestricted, false, setup);
            assertThat(deferral.get("reasonCode")).as("setup %s", setup).isEqualTo("PROFILE_INCOMPLETE");
        }
    }
}
