package com.personal.jobagent.discovery.platform;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Operational coverage view: one row per platform with its CURRENT status.
 *
 * <ul>
 *   <li>{@code BLOCKED} / {@code UNVERIFIED} — from the manifest; no adapter is registered;</li>
 *   <li>{@code NEEDS_BOARD_CONFIGURATION} — the adapter is live-validated but no enabled
 *       source of this platform is configured, so nothing is being discovered from it;</li>
 *   <li>{@code TEMPORARILY_UNAVAILABLE} — every configured, enabled source of this platform
 *       failed its most recent run;</li>
 *   <li>{@code SUPPORTED} — live-validated adapter with at least one enabled source whose
 *       most recent run did not fail (or that has not run yet). A fixture-validated
 *       adapter requires credentials and a successful, currently healthy source.</li>
 * </ul>
 * The status names what the platform can do here; the evidence behind it is reported beside it, so a
 * platform is never read as proven merely because its adapter is registered:
 * {@code settings_configured} (installation settings such as API keys are present),
 * {@code enabled_sources}, {@code attempted_sources} (enabled sources that have run at least once),
 * {@code successful_sources} (enabled sources that have succeeded and are not failing now) and
 * {@code failing_sources}.
 * This is an operations surface (Sources page), never part of a candidate's job view.
 */
@Service
public class PlatformCoverageService {

    public enum CoverageStatus { SUPPORTED, NEEDS_BOARD_CONFIGURATION, TEMPORARILY_UNAVAILABLE, BLOCKED, UNVERIFIED }

    private final JdbcTemplate db;
    private final PlatformRegistry registry;

    public PlatformCoverageService(JdbcTemplate db, PlatformRegistry registry) {
        this.db = db;
        this.registry = registry;
    }

    public List<Map<String, Object>> coverage() {
        Map<String, Map<String, Object>> stats = new LinkedHashMap<>();
        for (Map<String, Object> r : db.queryForList("""
                select kind,
                       count(*) filter (where enabled and policy <> 'DISABLED') as enabled_sources,
                       count(*) filter (where enabled and policy <> 'DISABLED' and failure_streak > 0) as failing_sources,
                       count(*) filter (where enabled and policy <> 'DISABLED' and last_run_at is not null) as attempted_sources,
                       count(*) filter (where enabled and policy <> 'DISABLED' and failure_streak = 0
                                             and last_success_at is not null) as healthy_sources,
                       count(*) as configured_sources,
                       max(last_success_at) as last_success_at
                from job_sources group by kind
                """)) {
            stats.put(String.valueOf(r.get("kind")), r);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (PlatformKind kind : PlatformKind.values()) {
            Map<String, Object> s = stats.getOrDefault(kind.name(), Map.of());
            long enabled = number(s.get("enabled_sources"));
            long failing = number(s.get("failing_sources"));
            long healthy = number(s.get("healthy_sources"));
            BoardAdapter adapter = registry.adapter(kind).orElse(null);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("kind", kind.name());
            row.put("name", kind.displayName());
            row.put("group", kind.group().name());
            row.put("aliases", kind.aliases());
            row.put("readiness", kind.readiness().name());
            row.put("adapter", adapter != null);
            row.put("status", status(kind, adapter, enabled, failing, healthy).name());
            row.put("configuration", kind.configHint());
            row.put("settings_configured", adapter != null && adapter.isConfigured());
            row.put("configured_sources", number(s.get("configured_sources")));
            row.put("enabled_sources", enabled);
            row.put("attempted_sources", number(s.get("attempted_sources")));
            row.put("successful_sources", healthy);
            row.put("failing_sources", failing);
            row.put("last_success_at", s.get("last_success_at") == null ? null : String.valueOf(s.get("last_success_at")));
            rows.add(row);
        }
        return rows;
    }

    static CoverageStatus status(PlatformKind kind, BoardAdapter adapter, long enabledSources, long failingSources, long healthySources) {
        if (kind.readiness() == PlatformKind.Readiness.BLOCKED) return CoverageStatus.BLOCKED;
        if (kind.readiness() == PlatformKind.Readiness.UNVERIFIED || adapter == null) return CoverageStatus.UNVERIFIED;
        if (enabledSources == 0 || !adapter.isConfigured()) return CoverageStatus.NEEDS_BOARD_CONFIGURATION;
        if (failingSources >= enabledSources) return CoverageStatus.TEMPORARILY_UNAVAILABLE;
        if (kind.readiness() == PlatformKind.Readiness.FIXTURE_VALIDATED && healthySources == 0) {
            return CoverageStatus.UNVERIFIED;
        }
        return CoverageStatus.SUPPORTED;
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }
}
