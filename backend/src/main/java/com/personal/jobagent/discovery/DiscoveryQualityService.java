package com.personal.jobagent.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Computes reproducible discovery quality benchmarks across persisted sources,
 * {@code discovery_runs} history, and discovered {@code jobs}.
 *
 * <p>Explicitly separates:
 * <ul>
 *   <li>{@code SOURCE_QUALITY_DEGRADED} — upstream returned listings cleanly
 *       ({@code failure_category == null}) but yielded zero verified employer
 *       destinations (e.g., {@code NO_VERIFIABLE_LISTINGS} from referral-only feeds);</li>
 *   <li>{@code IMPORTER_DEFECT} — parser/config/transport failure
 *       ({@code failure_category != null} or elevated {@code detail_failures});</li>
 *   <li>{@code HEALTHY} — source produces verified employer vacancies.</li>
 * </ul>
 * Low-quality sources can be downgraded or disabled without affecting healthy sources.
 */
@Service
public class DiscoveryQualityService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> AGGREGATORS = Set.of("TSENTA", "FREEHIRE", "ARBEITNOW", "ADZUNA");
    private static final Set<String> IMPORTER_DEFECT_CATEGORIES = Set.of(
            "MALFORMED_RESPONSE", "RESPONSE_REJECTED", "CONFIGURATION");

    public enum Classification {
        HEALTHY,
        SOURCE_QUALITY_DEGRADED,
        IMPORTER_DEFECT,
        NO_RUNS,
        /** The latest run failed for a reason outside the importer (outage, timeout, rate limit) and yielded nothing. */
        SOURCE_UNAVAILABLE,
        /** Runs found listings but judged none of them (every check deferred), so they prove nothing either way. */
        INSUFFICIENT_EVIDENCE
    }

    public record FreshnessSummary(
            long totalJobs,
            long withPostedAt,
            long freshWithin7d,
            long recentWithin30d,
            long staleOver30d,
            Double medianAgeHours
    ) {}

    public record SourceQualityReport(
            UUID sourceId,
            String kind,
            String orgIdentifier,
            String displayName,
            boolean enabled,
            String policy,
            int runsAnalyzed,
            long listed,
            long created,
            long updated,
            long unchanged,
            long duplicates,
            long sampleSize,
            long verifiedEmployerUrls,
            double yieldRate,
            double employerUrlResolutionRate,
            double duplicateRate,
            int zeroYieldStreak,
            Map<String, Long> rejectionReasons,
            long detailFailures,
            String latestFailureCategory,
            String latestVerificationOutcome,
            FreshnessSummary freshness,
            Classification classification,
            String recommendedAction
    ) {}

    public record QualityBenchmarkReport(
            Instant generatedAt,
            int windowRunsPerSource,
            long totalListed,
            long totalUsableJobs,
            long totalDuplicates,
            double overallYieldRate,
            double overallEmployerUrlResolutionRate,
            double overallDuplicateRate,
            FreshnessSummary overallFreshness,
            Map<String, Long> totalRejectionReasons,
            List<SourceQualityReport> sources
    ) {}

    private final JdbcTemplate db;
    private final int defaultZeroYieldThreshold;

    @Autowired
    public DiscoveryQualityService(JdbcTemplate db,
                                   @Value("${app.discovery.quality.zero-yield-disable-threshold:3}") int defaultZeroYieldThreshold) {
        this.db = db;
        this.defaultZeroYieldThreshold = Math.max(1, defaultZeroYieldThreshold);
    }

    public DiscoveryQualityService(JdbcTemplate db) {
        this(db, 3);
    }

    public QualityBenchmarkReport benchmark(int windowRunsPerSource, Instant now) {
        int window = Math.max(1, Math.min(50, windowRunsPerSource));
        Instant clock = now != null ? now : Instant.now();

        List<Map<String, Object>> sourceRows = db.queryForList("""
                select id, kind, org_identifier, display_name, enabled, policy
                from job_sources
                order by kind, display_name
                """);

        List<SourceQualityReport> reports = new ArrayList<>();
        long sumListed = 0;
        long sumUsable = 0;
        long sumDuplicates = 0;
        long sumSampleSize = 0;
        long sumVerified = 0;
        Map<String, Long> totalRejections = zeroRejectionMap();

        for (Map<String, Object> src : sourceRows) {
            SourceQualityReport r = evaluateSource(src, window, clock);
            reports.add(r);
            sumListed += r.listed();
            sumUsable += (r.created() + r.updated() + r.unchanged());
            sumDuplicates += r.duplicates();
            sumSampleSize += r.sampleSize();
            sumVerified += r.verifiedEmployerUrls();
            for (var entry : r.rejectionReasons().entrySet()) {
                totalRejections.merge(entry.getKey(), entry.getValue(), Long::sum);
            }
        }

        FreshnessSummary overallFreshness = computeFreshness(null, clock);
        double overallYield = sumListed > 0 ? ratio(sumUsable, sumListed) : 0.0;
        double overallResolution = sumSampleSize > 0 ? ratio(sumVerified, sumSampleSize) : (sumUsable > 0 ? 1.0 : 0.0);
        long obsTotal = sumUsable + sumDuplicates;
        double overallDupRate = obsTotal > 0 ? ratio(sumDuplicates, obsTotal) : 0.0;

        return new QualityBenchmarkReport(clock, window, sumListed, sumUsable, sumDuplicates,
                overallYield, overallResolution, overallDupRate, overallFreshness, totalRejections, reports);
    }

    public Map<String, Object> enforceQualityPolicy(int zeroYieldThreshold, boolean disableDegraded) {
        int threshold = zeroYieldThreshold > 0 ? zeroYieldThreshold : defaultZeroYieldThreshold;
        QualityBenchmarkReport report = benchmark(Math.max(threshold, 5), Instant.now());
        List<UUID> downgraded = new ArrayList<>();
        List<UUID> disabled = new ArrayList<>();
        List<UUID> healthy = new ArrayList<>();
        List<UUID> defective = new ArrayList<>();

        for (SourceQualityReport src : report.sources()) {
            if (src.classification() == Classification.SOURCE_QUALITY_DEGRADED) {
                if (src.zeroYieldStreak() >= threshold) {
                    if (disableDegraded && src.enabled()) {
                        db.update("""
                                update job_sources
                                set enabled = false,
                                    health_status = 'DEGRADED',
                                    health = coalesce(health, '{}'::jsonb) || jsonb_build_object(
                                        'source_health', 'LOW_YIELD',
                                        'quality_classification', 'SOURCE_QUALITY_DEGRADED',
                                        'auto_disabled_reason', 'CONSECUTIVE_ZERO_YIELD',
                                        'zero_yield_streak', ?)
                                where id = ?
                                """, src.zeroYieldStreak(), src.sourceId());
                        disabled.add(src.sourceId());
                    } else {
                        db.update("""
                                update job_sources
                                set health_status = 'DEGRADED',
                                    health = coalesce(health, '{}'::jsonb) || jsonb_build_object(
                                        'source_health', 'LOW_YIELD',
                                        'quality_classification', 'SOURCE_QUALITY_DEGRADED',
                                        'zero_yield_streak', ?)
                                where id = ?
                                """, src.zeroYieldStreak(), src.sourceId());
                        downgraded.add(src.sourceId());
                    }
                } else {
                    downgraded.add(src.sourceId());
                }
            } else if (src.classification() == Classification.IMPORTER_DEFECT) {
                defective.add(src.sourceId());
            } else if (src.classification() == Classification.HEALTHY) {
                healthy.add(src.sourceId());
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("threshold", threshold);
        summary.put("disable_degraded", disableDegraded);
        summary.put("downgraded_source_ids", downgraded);
        summary.put("disabled_source_ids", disabled);
        summary.put("defective_source_ids", defective);
        summary.put("healthy_source_ids", healthy);
        return summary;
    }

    private SourceQualityReport evaluateSource(Map<String, Object> src, int window, Instant now) {
        UUID sourceId = (UUID) src.get("id");
        String kind = String.valueOf(src.get("kind"));
        String orgIdentifier = src.get("org_identifier") == null ? "" : String.valueOf(src.get("org_identifier"));
        String displayName = src.get("display_name") == null ? kind : String.valueOf(src.get("display_name"));
        boolean enabled = Boolean.TRUE.equals(src.get("enabled"));
        String policy = src.get("policy") == null ? "POLITE" : String.valueOf(src.get("policy"));

        List<Map<String, Object>> runs = db.queryForList("""
                select status, failure_category, counters::text as counters
                from discovery_runs
                where source_id = ?
                order by started_at desc
                limit ?
                """, sourceId, window);

        long listed = 0;
        long created = 0;
        long updated = 0;
        long unchanged = 0;
        long duplicates = 0;
        long sampleSize = 0;
        long verified = 0;
        long detailFailures = 0;
        Map<String, Long> rejections = zeroRejectionMap();

        String latestFailure = null;
        String latestOutcome = null;
        int zeroYieldStreak = 0;
        boolean streakOpen = true;
        int runsWithParserDefect = 0;

        for (int i = 0; i < runs.size(); i++) {
            Map<String, Object> run = runs.get(i);
            String failureCat = run.get("failure_category") == null ? null : String.valueOf(run.get("failure_category"));
            JsonNode c = parseJson(run.get("counters"));

            long runListed = num(c, "listed");
            long runCreated = num(c, "created");
            long runUpdated = num(c, "updated");
            long runUnchanged = num(c, "unchanged");
            long runDups = num(c, "duplicates");
            long runResolved = num(c, "resolved_employer_url");
            long runJobBoard = num(c, "destination_job_board");
            long runUnverified = num(c, "destination_unverified");
            long runUnreachable = num(c, "destination_unreachable");
            long runClosed = num(c, "destination_closed");
            long runSample = c.hasNonNull("sample_size")
                    ? num(c, "sample_size")
                    : (runResolved + runJobBoard + runUnverified + runUnreachable + runClosed);
            long runDetailFail = num(c, "detail_failures");

            listed += runListed;
            created += runCreated;
            updated += runUpdated;
            unchanged += runUnchanged;
            duplicates += runDups;
            sampleSize += runSample;
            verified += runResolved;
            detailFailures += runDetailFail;

            rejections.merge("third_party_job_site", runJobBoard, Long::sum);
            rejections.merge("unverified", runUnverified, Long::sum);
            rejections.merge("unreachable", runUnreachable, Long::sum);
            rejections.merge("closed", runClosed, Long::sum);
            rejections.merge("detail_failures", runDetailFail, Long::sum);

            if (i == 0) {
                latestFailure = failureCat;
                latestOutcome = text(c, "verification_outcome");
            }
            if (failureCat != null && IMPORTER_DEFECT_CATEGORIES.contains(failureCat)) {
                runsWithParserDefect++;
            }

            long usable = runCreated + runUpdated + runUnchanged;
            // Only a run that actually judged its listings can prove a source low-yield. A run whose detail checks
            // failed (a parser defect or an outage) or that deferred its work unchecked proves nothing about the
            // source, so it ends the streak instead of extending it towards an automatic disable.
            boolean judged = runDetailFail == 0
                    && (runSample > 0 || (num(c, "deferred") == 0 && num(c, "deferred_site_limit") == 0));
            boolean cleanZeroYield = failureCat == null && runListed > 0 && judged
                    && ("NO_VERIFIABLE_LISTINGS".equals(text(c, "verification_outcome")) || (usable == 0 && runResolved == 0));
            if (streakOpen) {
                if (cleanZeroYield) zeroYieldStreak++;
                else streakOpen = false;
            }
        }

        FreshnessSummary freshness = computeFreshness(sourceId, now);
        long usableJobs = created + updated + unchanged;
        double yieldRate = listed > 0 ? ratio(usableJobs, listed) : 0.0;
        boolean aggregator = AGGREGATORS.contains(kind);
        double resolutionRate = sampleSize > 0
                ? ratio(verified, sampleSize)
                : (aggregator ? 0.0 : (usableJobs > 0 ? 1.0 : 0.0));
        long dupDenom = usableJobs + duplicates;
        double dupRate = dupDenom > 0 ? ratio(duplicates, dupDenom) : 0.0;

        Classification classification = classify(runs.size(), latestFailure, runsWithParserDefect,
                detailFailures, listed, usableJobs, verified, zeroYieldStreak);
        String action = switch (classification) {
            case HEALTHY, NO_RUNS, INSUFFICIENT_EVIDENCE -> "KEEP_ENABLED";
            case SOURCE_UNAVAILABLE -> "RETRY_LATER";
            case IMPORTER_DEFECT -> "INVESTIGATE_IMPORTER";
            case SOURCE_QUALITY_DEGRADED -> zeroYieldStreak >= defaultZeroYieldThreshold ? "DISABLE" : "DOWNGRADE";
        };

        return new SourceQualityReport(sourceId, kind, orgIdentifier, displayName, enabled, policy,
                runs.size(), listed, created, updated, unchanged, duplicates, sampleSize, verified,
                yieldRate, resolutionRate, dupRate, zeroYieldStreak, rejections, detailFailures,
                latestFailure, latestOutcome, freshness, classification, action);
    }

    private static Classification classify(int runCount, String latestFailure, int runsWithParserDefect,
                                          long detailFailures, long listed, long usableJobs,
                                          long verified, int zeroYieldStreak) {
        if (runCount == 0) return Classification.NO_RUNS;
        if (runsWithParserDefect > 0 || (latestFailure != null && IMPORTER_DEFECT_CATEGORIES.contains(latestFailure))
                || (detailFailures > 0 && usableJobs == 0 && listed > 0 && zeroYieldStreak == 0)) {
            return Classification.IMPORTER_DEFECT;
        }
        // Only runs that judged their listings form the streak, so only they can prove a source low-yield.
        if (zeroYieldStreak > 0) {
            return Classification.SOURCE_QUALITY_DEGRADED;
        }
        // Listings were found but none was judged (every check deferred): no evidence either way.
        if (listed > 0 && usableJobs == 0 && verified == 0 && latestFailure == null) {
            return Classification.INSUFFICIENT_EVIDENCE;
        }
        // Importer-defect categories were classified above; any other failure is the source being unreachable,
        // slow or rate-limiting, which is not the importer's fault.
        if (latestFailure != null && usableJobs == 0) {
            return Classification.SOURCE_UNAVAILABLE;
        }
        return Classification.HEALTHY;
    }

    private FreshnessSummary computeFreshness(UUID sourceId, Instant now) {
        List<Map<String, Object>> rows = sourceId == null
                ? db.queryForList("select posted_at, last_seen_at from jobs where deleted_at is null")
                : db.queryForList("select posted_at, last_seen_at from jobs where deleted_at is null and source_id = ?", sourceId);

        long total = rows.size();
        long withPosted = 0;
        long fresh7d = 0;
        long recent30d = 0;
        long stale30d = 0;
        List<Double> ageHours = new ArrayList<>();

        for (Map<String, Object> r : rows) {
            Instant posted = toInstant(r.get("posted_at"));
            Instant lastSeen = toInstant(r.get("last_seen_at"));
            if (posted != null) {
                withPosted++;
                double hours = Math.max(0.0, Duration.between(posted, now).toMinutes() / 60.0);
                ageHours.add(hours);
                if (hours <= 24.0 * 7.0) fresh7d++;
                if (hours <= 24.0 * 30.0) recent30d++;
            }
            if (lastSeen != null && Duration.between(lastSeen, now).toDays() > 30) {
                stale30d++;
            }
        }
        Collections.sort(ageHours);
        Double medianAge = null;
        if (!ageHours.isEmpty()) {
            int mid = ageHours.size() / 2;
            medianAge = ageHours.size() % 2 == 1
                    ? ageHours.get(mid)
                    : (ageHours.get(mid - 1) + ageHours.get(mid)) / 2.0;
        }
        return new FreshnessSummary(total, withPosted, fresh7d, recent30d, stale30d, medianAge);
    }

    private static Instant toInstant(Object val) {
        if (val instanceof Timestamp ts) return ts.toInstant();
        if (val instanceof Instant inst) return inst;
        return null;
    }

    private static JsonNode parseJson(Object raw) {
        if (raw == null) return JSON.createObjectNode();
        try {
            return JSON.readTree(String.valueOf(raw));
        } catch (Exception e) {
            return JSON.createObjectNode();
        }
    }

    private static long num(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.isNumber() ? v.asLong() : 0L;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static double ratio(long num, long denom) {
        if (denom <= 0) return 0.0;
        return Math.round((num * 10000.0) / denom) / 10000.0;
    }

    private static Map<String, Long> zeroRejectionMap() {
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("third_party_job_site", 0L);
        m.put("unverified", 0L);
        m.put("unreachable", 0L);
        m.put("closed", 0L);
        m.put("detail_failures", 0L);
        return m;
    }
}
