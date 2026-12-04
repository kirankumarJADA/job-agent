package com.personal.jobagent.discovery.plan;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Domain entity and wire contract for configurable candidate search plans.
 * A search plan specifies multi-source retrieval criteria, title/skill facets,
 * cadence controls, execution outcome tracking, and database-backed lease coordination
 * scoped to a candidate profile.
 */
public record SearchPlanRecord(
        UUID id,
        UUID profileId,
        String name,
        List<String> targetTitles,
        Map<String, Object> queryFacets,
        List<String> targetSources,
        String searchFrequency,
        int maxResultsPerRun,
        boolean active,
        Instant lastRunAt,
        String lastExecutionStatus,
        String lastExecutionError,
        int lastExecutionResults,
        UUID executionOwnerToken,
        Instant executionLeaseExpiresAt,
        Instant createdAt,
        Instant updatedAt
) {
    public SearchPlanRecord {
        name = name != null ? name.trim() : "";
        targetTitles = targetTitles == null ? List.of() : List.copyOf(targetTitles);
        queryFacets = queryFacets == null ? Map.of() : Map.copyOf(queryFacets);
        targetSources = targetSources == null ? List.of() : List.copyOf(targetSources);
        searchFrequency = (searchFrequency == null || searchFrequency.isBlank()) ? "DAILY" : searchFrequency.toUpperCase();
        if (maxResultsPerRun <= 0) {
            maxResultsPerRun = 50;
        }
        if (lastExecutionResults < 0) {
            lastExecutionResults = 0;
        }
    }

    /** Relative per-board result budgets. A display name overrides its platform's weight. */
    public Map<String, Integer> sourceWeights() {
        Object raw = queryFacets.get("sourceWeights");
        if (raw == null) return Map.of();
        if (!(raw instanceof Map<?, ?> weights)) throw new IllegalArgumentException("sourceWeights must be an object");
        var parsed = new java.util.LinkedHashMap<String, Integer>();
        for (var entry : weights.entrySet()) {
            if (!(entry.getKey() instanceof String key) || key.isBlank()
                    || !(entry.getValue() instanceof Number value)) {
                throw new IllegalArgumentException("sourceWeights requires named positive integer weights");
            }
            int weight;
            try {
                weight = new java.math.BigDecimal(value.toString()).intValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                throw new IllegalArgumentException("sourceWeights requires positive integer weights", e);
            }
            if (weight <= 0 || parsed.putIfAbsent(key.strip().toUpperCase(java.util.Locale.ROOT), weight) != null) {
                throw new IllegalArgumentException("sourceWeights requires unique names and positive weights");
            }
        }
        return Map.copyOf(parsed);
    }

    /**
     * Backward-compatible 15-parameter constructor (prior to execution lease tokens).
     */
    public SearchPlanRecord(UUID id, UUID profileId, String name, List<String> targetTitles,
                            Map<String, Object> queryFacets, List<String> targetSources,
                            String searchFrequency, int maxResultsPerRun, boolean active,
                            Instant lastRunAt, String lastExecutionStatus, String lastExecutionError,
                            int lastExecutionResults, Instant createdAt, Instant updatedAt) {
        this(id, profileId, name, targetTitles, queryFacets, targetSources, searchFrequency,
                maxResultsPerRun, active, lastRunAt, lastExecutionStatus, lastExecutionError,
                lastExecutionResults, null, null, createdAt, updatedAt);
    }

    /**
     * Backward-compatible 12-parameter constructor for existing callers and fixtures.
     */
    public SearchPlanRecord(UUID id, UUID profileId, String name, List<String> targetTitles,
                            Map<String, Object> queryFacets, List<String> targetSources,
                            String searchFrequency, int maxResultsPerRun, boolean active,
                            Instant lastRunAt, Instant createdAt, Instant updatedAt) {
        this(id, profileId, name, targetTitles, queryFacets, targetSources, searchFrequency,
                maxResultsPerRun, active, lastRunAt, null, null, 0, null, null, createdAt, updatedAt);
    }
}
