package com.personal.jobagent.preferences;

import com.personal.jobagent.audit.AuditEntry;
import com.personal.jobagent.audit.AuditLogWriter;
import com.personal.jobagent.common.ApiError;
import com.personal.jobagent.security.AppUserDetails;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * GET/PUT /api/v1/preferences per docs/contracts/api.md. Full-replacement
 * PUT semantics (not partial patch) — matches the architecture's framing of
 * preferences as "a single configurable vector," not a field-by-field
 * patchable resource.
 */
@RestController
public class PreferencesController {

    private final PreferenceSetRepository preferenceSetRepository;
    private final JdbcTemplate jdbcTemplate;
    private final AuditLogWriter auditLogWriter;
    private final com.personal.jobagent.apply.ApplyPackageGuard packageGuard;

    @org.springframework.beans.factory.annotation.Autowired
    public PreferencesController(PreferenceSetRepository preferenceSetRepository,
                                 JdbcTemplate jdbcTemplate,
                                 AuditLogWriter auditLogWriter,
                                 org.springframework.beans.factory.ObjectProvider<com.personal.jobagent.apply.ApplyPackageGuard> packageGuard) {
        this.preferenceSetRepository = preferenceSetRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.auditLogWriter = auditLogWriter;
        this.packageGuard = packageGuard == null ? null : packageGuard.getIfAvailable();
    }

    public PreferencesController(PreferenceSetRepository preferenceSetRepository,
                                 JdbcTemplate jdbcTemplate,
                                 AuditLogWriter auditLogWriter) {
        this(preferenceSetRepository, jdbcTemplate, auditLogWriter, null);
    }

    @GetMapping("/api/v1/preferences")
    public ResponseEntity<?> get(HttpServletRequest httpRequest) {
        UUID profileId = currentProfileId();
        if (profileId == null) {
            return notFound(httpRequest, "No profile exists yet for this account.");
        }
        return preferenceSetRepository.findActiveByProfileId(profileId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> notFound(httpRequest, "No active preference set exists for this profile."));
    }

    @PutMapping("/api/v1/preferences")
    public ResponseEntity<?> update(@RequestBody PreferenceSetRecord request, HttpServletRequest httpRequest) {
        UUID profileId = currentProfileId();
        if (profileId == null) {
            return notFound(httpRequest, "No profile exists yet for this account.");
        }

        try {
            ScoringWeights.validate(request.scoringWeights());
        } catch (ScoringWeights.ValidationException e) {
            ApiError error = ApiError.of(400, "Invalid scoring weights", e.getMessage(),
                    httpRequest.getRequestURI(), String.valueOf(org.slf4j.MDC.get("correlation_id")));
            return ResponseEntity.badRequest().body(error);
        }

        // A profile created before default preference sets existed has none: the first save creates it
        // (owner-scoped, from the validated request), instead of leaving the candidate unable to save at all.
        var existing = preferenceSetRepository.findActiveByProfileId(profileId);

        // Preserve any existing explicit standingAutoSubmit policy unless the caller supplied one;
        // if supplied, normalize through StandingAutoApplyPolicy so out-of-range/malformed values fail closed.
        Map<String, Object> mergedExtraFilters = new java.util.LinkedHashMap<>(
                request.extraFilters() != null ? request.extraFilters() : java.util.Map.of());
        if (request.extraFilters() != null && request.extraFilters().containsKey(StandingAutoApplyPolicy.EXTRA_FILTERS_KEY)) {
            mergedExtraFilters.put(
                    StandingAutoApplyPolicy.EXTRA_FILTERS_KEY,
                    StandingAutoApplyPolicy.fromExtraFilters(request.extraFilters()).toMap());
        } else if (existing.isPresent() && existing.get().extraFilters() != null
                && existing.get().extraFilters().containsKey(StandingAutoApplyPolicy.EXTRA_FILTERS_KEY)) {
            mergedExtraFilters.put(
                    StandingAutoApplyPolicy.EXTRA_FILTERS_KEY,
                    existing.get().extraFilters().get(StandingAutoApplyPolicy.EXTRA_FILTERS_KEY));
        }
        PreferenceSetRecord effectiveRequest = new PreferenceSetRecord(
                request.id(), request.profileId(), request.titles(), request.keywordsInclude(),
                request.keywordsExclude(), request.requiredSkills(), request.locationsAllowed(),
                request.remoteTypes(), request.employmentTypes(), request.experienceLevels(),
                request.salaryMinGbp(), request.sponsorshipPolicy(), request.companySizePref(),
                request.industryPref(), request.applicationMode(), request.scoringWeights(),
                mergedExtraFilters, request.isActive());

        Map<String, Object> before = existing.map(PreferenceSetRecord::scoringWeights).orElse(Map.of());
        UUID preferenceSetId = existing.isPresent()
                ? existing.get().id()
                : preferenceSetRepository.create(profileId, effectiveRequest);
        if (existing.isPresent()) {
            preferenceSetRepository.update(preferenceSetId, effectiveRequest);
        }
        if (packageGuard != null) {
            packageGuard.invalidateForProfile(profileId, "preferences updated");
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        String actor = authentication != null ? authentication.getName() : "UNKNOWN";
        auditLogWriter.write(new AuditEntry(
                actor, existing.isPresent() ? "PREFERENCES_UPDATED" : "PREFERENCES_CREATED", "PREFERENCE_SET", preferenceSetId,
                Map.of("scoringWeights", before), Map.of("scoringWeights", request.scoringWeights()),
                httpRequest.getRemoteAddr(),
                com.personal.jobagent.common.UuidV7.generate()
        ));

        return preferenceSetRepository.findActiveByProfileId(profileId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> notFound(httpRequest, "Preference set vanished after update — this should not happen."));
    }

    private ResponseEntity<?> notFound(HttpServletRequest httpRequest, String detail) {
        ApiError error = ApiError.of(404, "Not found", detail, httpRequest.getRequestURI(),
                String.valueOf(org.slf4j.MDC.get("correlation_id")));
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error);
    }

    private UUID currentProfileId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        AppUserDetails principal = (AppUserDetails) authentication.getPrincipal();
        return jdbcTemplate.query(
                        "select id from profiles where user_id = ?",
                        (rs, rowNum) -> (UUID) rs.getObject("id"), principal.getUserId())
                .stream().findFirst().orElse(null);
    }
}
