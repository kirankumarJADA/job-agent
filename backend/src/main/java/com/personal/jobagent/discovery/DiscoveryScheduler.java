package com.personal.jobagent.discovery;

import com.personal.jobagent.common.AutomationMetrics;
import com.personal.jobagent.common.MaintenanceModeService;
import com.personal.jobagent.common.SchedulerDatabaseGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.personal.jobagent.discovery.platform.BoardDiscoveryService;
import com.personal.jobagent.discovery.platform.PlatformRegistry;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Runs enabled board sources on their declared cron schedule. Before Phase 5
 * the {@code job_sources.schedule_cron} column existed but nothing ever read
 * it — discovery only happened when someone called {@code POST
 * /discovery/run} by hand.
 *
 * <p>Scheduling contract: {@code schedule_cron} is a Spring cron in the
 * server's timezone; every source whose kind has a registered board adapter
 * (Phase 8.2.5: all live-validated platforms and Tsenta) and an
 * {@code org_identifier} is schedulable. A malformed cron is skipped with a
 * warning and recorded in the source's health JSON — never fatal to the sweep.
 * The run itself, and its health/run-metadata recording, is
 * {@link BoardDiscoveryService} — the same path as manual runs.
 *
 * <p>Reliability model: the orchestrator already isolates provider failures
 * per run, and ingestion is idempotent (dedup key + (source_id, external_id)
 * unique arbiter), so the next scheduled run IS the retry — with the cron
 * interval as the natural backoff. Consecutive failures are recorded in
 * {@code failure_streak} and surfaced in {@code health}; nothing is silently
 * auto-disabled (that stays a human decision), but the health JSON marks a
 * source with an open circuit once the streak passes the threshold.
 */
@Component
public class DiscoveryScheduler {

    private static final Logger log = LoggerFactory.getLogger(DiscoveryScheduler.class);

    private final JdbcTemplate db;
    private final BoardDiscoveryService boards;
    private final PlatformRegistry registry;
    private final int circuitOpenAfterFailures;
    private final AutomationMetrics metrics;
    private final boolean enabled;
    private final MaintenanceModeService maintenanceMode;

    @Value("${app.discovery.scheduled-run-timeout-ms:300000}")
    private long runTimeoutMs = 300000;

    @Autowired(required = false)
    private SchedulerDatabaseGuard databaseGuard;

    @Autowired
    public DiscoveryScheduler(JdbcTemplate db, BoardDiscoveryService boards, PlatformRegistry registry,
                              @Value("${app.discovery.circuit-open-after-failures:10}") int circuitOpenAfterFailures,
                              @Value("${app.discovery.scheduler-enabled:true}") boolean enabled,
                              AutomationMetrics metrics,
                              MaintenanceModeService maintenanceMode) {
        this.db = db;
        this.boards = boards;
        this.registry = registry;
        this.circuitOpenAfterFailures = circuitOpenAfterFailures;
        this.enabled = enabled;
        this.metrics = metrics;
        this.maintenanceMode = maintenanceMode != null ? maintenanceMode : new MaintenanceModeService(false);
    }

    public DiscoveryScheduler(JdbcTemplate db, BoardDiscoveryService boards, PlatformRegistry registry,
                              int circuitOpenAfterFailures, boolean enabled, AutomationMetrics metrics) {
        this(db, boards, registry, circuitOpenAfterFailures, enabled, metrics, new MaintenanceModeService(false));
    }

    private record SchedulableSource(UUID id, String kind, String orgIdentifier,
                                     String scheduleCron, Integer rateLimitPerMin, Instant lastRunAt) {}

    @Scheduled(fixedDelayString = "${app.discovery.schedule-sweep-interval-ms:60000}")
    public void runDueSources() {
        if (!enabled || (databaseGuard != null && !databaseGuard.isReady())) {
            return; // integration tests disable live board polling entirely
        }
        if (maintenanceMode.isMaintenanceMode()) {
            log.warn("Discovery scheduler sweep is PAUSED (maintenance mode active): no board source is polled");
            return;
        }
        List<String> kinds = registry.supportedKinds().stream().map(Enum::name).toList();
        if (kinds.isEmpty()) return;
        List<Map<String, Object>> rows;
        try {
            rows = db.queryForList("""
                    select id, kind, org_identifier, schedule_cron, rate_limit_per_min, last_run_at
                    from job_sources
                    where enabled = true and policy <> 'DISABLED'
                      and kind in (%s)
                      and coalesce(org_identifier, '') <> ''
                      and coalesce(schedule_cron, '') <> ''
                    """.formatted(String.join(",", java.util.Collections.nCopies(kinds.size(), "?"))), kinds.toArray());
        } catch (RuntimeException e) {
            if (databaseGuard != null && !databaseGuard.isReady()) {
                log.debug("Skipping discovery sweep error during shutdown: {}", e.getClass().getSimpleName());
                return;
            }
            throw e;
        }
        for (Map<String, Object> row : rows) {
            if (databaseGuard != null && !databaseGuard.isReady()) {
                return;
            }
            SchedulableSource source = new SchedulableSource(
                    (UUID) row.get("id"),
                    (String) row.get("kind"),
                    (String) row.get("org_identifier"),
                    (String) row.get("schedule_cron"),
                    (Integer) row.get("rate_limit_per_min"),
                    row.get("last_run_at") == null ? null : ((java.sql.Timestamp) row.get("last_run_at")).toInstant());
            try {
                if (!due(source)) continue;
                if (rateLimited(source)) continue;
                UUID token = UUID.randomUUID();
                long timeout = Math.max(1, runTimeoutMs);
                int claimed = db.update("""
                        update job_sources set scheduled_owner = ?,
                            scheduled_until = clock_timestamp() + (? * interval '1 millisecond') + interval '1 minute'
                        where id = ? and enabled and policy <> 'DISABLED'
                          and last_run_at is not distinct from ?::timestamptz
                          and (scheduled_until is null or scheduled_until < clock_timestamp())
                        """, token, timeout, source.id(), source.lastRunAt() == null ? null : java.sql.Timestamp.from(source.lastRunAt()));
                if (claimed == 0) continue;
                try {
                    run(source, timeout);
                } catch (RuntimeException e) {
                    recordFailure(source, e.getClass().getSimpleName(), token);
                    throw e;
                } finally {
                    db.update("update job_sources set scheduled_owner = null, scheduled_until = null where id = ? and scheduled_owner = ?",
                            source.id(), token);
                }
            } catch (Exception e) {
                if (databaseGuard != null && !databaseGuard.isReady()) {
                    return;
                }
                // One broken source must never starve the others in the sweep.
                metrics.scheduledDiscoveryRun("failed");
                // The failure was already recorded under this run's claim token before it was rethrown.
                log.warn("Scheduled discovery for source {} failed: {}", source.id(), e.getMessage());
            }
        }
    }

    private boolean due(SchedulableSource source) {
        try {
            ZonedDateTime now = ZonedDateTime.now(ZoneId.systemDefault());
            ZonedDateTime last = source.lastRunAt() == null
                    ? ZonedDateTime.ofInstant(Instant.EPOCH, ZoneId.systemDefault())
                    : source.lastRunAt().atZone(ZoneId.systemDefault());
            ZonedDateTime next = org.springframework.scheduling.support.CronExpression
                    .parse(source.scheduleCron().trim()).next(last);
            boolean isDue = next != null && !next.isAfter(now);
            if (!isDue) {
                log.debug("Source {} not due yet (cron {})", source.id(), source.scheduleCron());
            }
            return isDue;
        } catch (IllegalArgumentException e) {
            log.warn("Source {} has a malformed schedule_cron '{}': {}",
                    source.id(), source.scheduleCron(), e.getMessage());
            db.update("""
                    update job_sources set health = ?::jsonb where id = ?
                    """, healthJson("failed", "MALFORMED_SCHEDULE_CRON", null), source.id());
            return false;
        }
    }

    private boolean rateLimited(SchedulableSource source) {
        Integer perMinute = source.rateLimitPerMin();
        if (perMinute == null || perMinute <= 0 || source.lastRunAt() == null) return false;
        long minimumIntervalMs = 60_000L / perMinute;
        boolean limited = source.lastRunAt().plusMillis(minimumIntervalMs).isAfter(Instant.now());
        if (limited) {
            log.debug("Source {} skipped: rate limit {} run(s)/minute", source.id(), perMinute);
        }
        return limited;
    }

    private void run(SchedulableSource source, long timeout) {
        BoardDiscoveryService.SourceRunReport report;
        try {
            report = boards.run(source.id(), BoardDiscoveryService.Mode.SCHEDULED, Map.of(), null, null, null, timeout);
        } catch (BoardDiscoveryService.RunRefused refused) {
            // Disabled between the query and the run: nothing to record.
            log.info("Scheduled discovery for source {} skipped: {}", source.id(), refused.getMessage());
            return;
        }
        metrics.scheduledDiscoveryRun(report.ok() ? "ok" : "failed");
        if (report.ok()) {
            log.info("Scheduled discovery for source {} ({}) finished: {}", source.id(), source.kind(), report.counts());
        } else {
            log.warn("Scheduled discovery for source {} ({}) failed: {}", source.id(), source.kind(), report.failureCategory());
        }
    }

    private void recordFailure(SchedulableSource source, String error, UUID token) {
        db.update("""
                update job_sources
                set last_run_at = now(), failure_streak = failure_streak + 1,
                    health = jsonb_build_object(
                        'status', 'failed',
                        'checked_at', to_char(now() at time zone 'utc', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
                        'error', ?,
                        'failure_streak', failure_streak + 1,
                        'circuit', case when failure_streak + 1 >= ? then 'open' else 'closed' end)
                where id = ? and scheduled_owner = ?
                """, error, circuitOpenAfterFailures, source.id(), token);
    }

    private String healthJson(String status, String error, String detail) {
        String checkedAt = DateTimeFormatter.ISO_INSTANT.format(Instant.now());
        String escapedDetail = detail == null ? "" : detail.replace("\"", "'");
        String escapedError = error == null ? "" : error.replace("\"", "'");
        return "{\"status\":\"" + status + "\",\"checked_at\":\"" + checkedAt + "\""
                + (error == null ? "" : ",\"error\":\"" + escapedError + "\"")
                + (detail == null ? "" : ",\"detail\":\"" + escapedDetail + "\"")
                + ",\"failure_streak\":0,\"circuit\":\"closed\"}";
    }
}
