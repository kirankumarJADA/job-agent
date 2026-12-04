package com.personal.jobagent.discovery;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DiscoveryQualityBenchmarkTest {

    @Test
    void benchmarkComputesReproducibleYieldResolutionDuplicatesFreshnessAndSeparatesDegradationFromDefects() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        UUID healthySrc = UUID.fromString("00000000-0000-7000-8000-000000000001");
        UUID lowYieldSrc = UUID.fromString("00000000-0000-7000-8000-000000000002");
        UUID defectSrc = UUID.fromString("00000000-0000-7000-8000-000000000003");
        Instant now = Instant.parse("2026-12-03T12:00:00Z");

        when(db.queryForList(contains("from job_sources"))).thenReturn(List.of(
                Map.of("id", healthySrc, "kind", "GREENHOUSE", "org_identifier", "stripe", "display_name", "Stripe", "enabled", true, "policy", "POLITE"),
                Map.of("id", lowYieldSrc, "kind", "FREEHIRE", "org_identifier", "backend", "display_name", "FreeHire", "enabled", true, "policy", "DISCOVERY_ONLY"),
                Map.of("id", defectSrc, "kind", "JOBVITE", "org_identifier", "broken", "display_name", "Broken", "enabled", true, "policy", "POLITE")
        ));

        when(db.queryForList(contains("from discovery_runs"), eq(healthySrc), anyInt())).thenReturn(List.of(
                Map.of("status", "ok", "counters", """
                        {"listed":20,"created":15,"updated":3,"unchanged":2,"duplicates":4,"resolved_employer_url":0}
                        """)
        ));
        when(db.queryForList(contains("from discovery_runs"), eq(lowYieldSrc), anyInt())).thenReturn(List.of(
                Map.of("status", "ok", "counters", """
                        {"listed":100,"created":0,"updated":0,"unchanged":0,"duplicates":0,"sample_size":100,"resolved_employer_url":0,"destination_job_board":95,"destination_unverified":5,"verification_outcome":"NO_VERIFIABLE_LISTINGS"}
                        """),
                Map.of("status", "ok", "counters", """
                        {"listed":100,"created":0,"updated":0,"unchanged":0,"duplicates":0,"sample_size":100,"resolved_employer_url":0,"destination_job_board":98,"destination_unreachable":2,"verification_outcome":"NO_VERIFIABLE_LISTINGS"}
                        """)
        ));
        when(db.queryForList(contains("from discovery_runs"), eq(defectSrc), anyInt())).thenReturn(List.of(
                Map.of("status", "failed", "failure_category", "MALFORMED_RESPONSE", "counters", """
                        {"listed":0,"created":0,"updated":0,"unchanged":0,"duplicates":0,"detail_failures":3}
                        """)
        ));

        when(db.queryForList(contains("from jobs where deleted_at is null and source_id = ?"), eq(healthySrc)))
                .thenReturn(List.of(
                        Map.of("posted_at", Timestamp.from(Instant.parse("2026-12-02T12:00:00Z")),
                                "last_seen_at", Timestamp.from(Instant.parse("2026-12-03T11:00:00Z"))),
                        Map.of("posted_at", Timestamp.from(Instant.parse("2026-11-20T12:00:00Z")),
                                "last_seen_at", Timestamp.from(Instant.parse("2026-12-03T11:00:00Z")))
                ));
        when(db.queryForList(contains("from jobs where deleted_at is null and source_id = ?"), eq(lowYieldSrc)))
                .thenReturn(List.of());
        when(db.queryForList(contains("from jobs where deleted_at is null and source_id = ?"), eq(defectSrc)))
                .thenReturn(List.of());
        when(db.queryForList(contains("select posted_at, last_seen_at from jobs where deleted_at is null")))
                .thenReturn(List.of(
                        Map.of("posted_at", Timestamp.from(Instant.parse("2026-12-02T12:00:00Z")),
                                "last_seen_at", Timestamp.from(Instant.parse("2026-12-03T11:00:00Z"))),
                        Map.of("posted_at", Timestamp.from(Instant.parse("2026-11-20T12:00:00Z")),
                                "last_seen_at", Timestamp.from(Instant.parse("2026-12-03T11:00:00Z")))
                ));

        DiscoveryQualityService service = new DiscoveryQualityService(db, 2);
        var first = service.benchmark(10, now);
        var second = service.benchmark(10, now);
        assertThat(first).isEqualTo(second);

        var healthyReport = first.sources().stream().filter(s -> s.sourceId().equals(healthySrc)).findFirst().orElseThrow();
        var lowYieldReport = first.sources().stream().filter(s -> s.sourceId().equals(lowYieldSrc)).findFirst().orElseThrow();
        var defectReport = first.sources().stream().filter(s -> s.sourceId().equals(defectSrc)).findFirst().orElseThrow();

        assertThat(healthyReport.classification()).isEqualTo(DiscoveryQualityService.Classification.HEALTHY);
        assertThat(healthyReport.yieldRate()).isEqualTo(1.0);
        assertThat(healthyReport.duplicateRate()).isCloseTo(4.0 / 24.0, org.assertj.core.data.Offset.offset(0.001));
        assertThat(healthyReport.freshness().freshWithin7d()).isEqualTo(1);
        assertThat(healthyReport.freshness().recentWithin30d()).isEqualTo(2);
        assertThat(healthyReport.freshness().medianAgeHours()).isEqualTo(168.0);

        assertThat(lowYieldReport.classification()).isEqualTo(DiscoveryQualityService.Classification.SOURCE_QUALITY_DEGRADED);
        assertThat(lowYieldReport.zeroYieldStreak()).isEqualTo(2);
        assertThat(lowYieldReport.employerUrlResolutionRate()).isZero();
        assertThat(lowYieldReport.rejectionReasons().get("third_party_job_site")).isEqualTo(193L);
        assertThat(lowYieldReport.rejectionReasons().get("unverified")).isEqualTo(5L);
        assertThat(lowYieldReport.rejectionReasons().get("unreachable")).isEqualTo(2L);
        assertThat(lowYieldReport.recommendedAction()).isEqualTo("DISABLE");

        assertThat(defectReport.classification()).isEqualTo(DiscoveryQualityService.Classification.IMPORTER_DEFECT);
        assertThat(defectReport.recommendedAction()).isEqualTo("INVESTIGATE_IMPORTER");

        Map<String, Object> enforced = service.enforceQualityPolicy(2, true);
        assertThat(enforced.get("disabled_source_ids")).isEqualTo(List.of(lowYieldSrc));
        assertThat(enforced.get("defective_source_ids")).isEqualTo(List.of(defectSrc));
        assertThat(enforced.get("healthy_source_ids")).isEqualTo(List.of(healthySrc));
        verify(db).update(contains("set enabled = false"), eq(2), eq(lowYieldSrc));
        verify(db, never()).update(any(), anyInt(), eq(healthySrc));
    }

    @Test
    void failedOrDeferredChecksNeverCountAsLowYieldSoTheyCannotDisableASourceOrHideADefect() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        UUID brokenParser = UUID.fromString("00000000-0000-7000-8000-000000000011");
        UUID deferredOnly = UUID.fromString("00000000-0000-7000-8000-000000000012");
        Instant now = Instant.parse("2026-12-04T12:00:00Z");

        when(db.queryForList(contains("from job_sources"))).thenReturn(List.of(
                Map.of("id", brokenParser, "kind", "WORKDAY", "org_identifier", "acme", "display_name", "Acme", "enabled", true, "policy", "POLITE"),
                Map.of("id", deferredOnly, "kind", "ARBEITNOW", "org_identifier", "de", "display_name", "Arbeitnow", "enabled", true, "policy", "POLITE")));
        // Every detail page failed to parse: the run itself succeeded, but nothing was judged.
        String parserFailing = """
                {"listed":20,"created":0,"updated":0,"unchanged":0,"duplicates":0,"detail_failures":20}
                """;
        when(db.queryForList(contains("from discovery_runs"), eq(brokenParser), anyInt())).thenReturn(List.of(
                Map.of("status", "ok", "counters", parserFailing), Map.of("status", "ok", "counters", parserFailing),
                Map.of("status", "ok", "counters", parserFailing)));
        // The site's allowance left no room: every listing was deferred to the next run, none was checked.
        String allDeferred = """
                {"listed":300,"created":0,"updated":0,"unchanged":0,"duplicates":0,"deferred":300,"deferred_site_limit":300}
                """;
        when(db.queryForList(contains("from discovery_runs"), eq(deferredOnly), anyInt())).thenReturn(List.of(
                Map.of("status", "ok", "counters", allDeferred), Map.of("status", "ok", "counters", allDeferred),
                Map.of("status", "ok", "counters", allDeferred)));
        when(db.queryForList(contains("from jobs where deleted_at is null and source_id = ?"), eq(brokenParser))).thenReturn(List.of());
        when(db.queryForList(contains("from jobs where deleted_at is null and source_id = ?"), eq(deferredOnly))).thenReturn(List.of());
        when(db.queryForList(contains("select posted_at, last_seen_at from jobs where deleted_at is null"))).thenReturn(List.of());

        DiscoveryQualityService service = new DiscoveryQualityService(db, 2);
        var report = service.benchmark(10, now);
        var broken = report.sources().stream().filter(s -> s.sourceId().equals(brokenParser)).findFirst().orElseThrow();
        var deferred = report.sources().stream().filter(s -> s.sourceId().equals(deferredOnly)).findFirst().orElseThrow();

        assertThat(broken.zeroYieldStreak()).isZero();
        assertThat(broken.classification()).isEqualTo(DiscoveryQualityService.Classification.IMPORTER_DEFECT);
        assertThat(deferred.zeroYieldStreak()).isZero();
        assertThat(deferred.classification()).as("no listing was ever judged")
                .isEqualTo(DiscoveryQualityService.Classification.INSUFFICIENT_EVIDENCE);
        assertThat(deferred.recommendedAction()).isEqualTo("KEEP_ENABLED");

        Map<String, Object> enforced = service.enforceQualityPolicy(2, true);
        assertThat(enforced.get("disabled_source_ids")).isEqualTo(List.of());
        assertThat(enforced.get("defective_source_ids")).isEqualTo(List.of(brokenParser));
        assertThat(enforced.get("downgraded_source_ids")).as("a deferred source is not degraded").isEqualTo(List.of());
        verify(db, never()).update(contains("set enabled = false"), any(), any());
    }

    @Test
    void anOutageOrRateLimitIsReportedAsTheSourceBeingUnavailableNotAsAnImporterDefect() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        UUID throttled = UUID.fromString("00000000-0000-7000-8000-000000000021");
        UUID timedOut = UUID.fromString("00000000-0000-7000-8000-000000000022");
        UUID malformed = UUID.fromString("00000000-0000-7000-8000-000000000023");
        Instant now = Instant.parse("2026-12-04T12:00:00Z");
        when(db.queryForList(contains("from job_sources"))).thenReturn(List.of(
                Map.of("id", throttled, "kind", "ARBEITNOW", "org_identifier", "de", "display_name", "Arbeitnow", "enabled", true, "policy", "POLITE"),
                Map.of("id", timedOut, "kind", "WORKDAY", "org_identifier", "acme", "display_name", "Acme", "enabled", true, "policy", "POLITE"),
                Map.of("id", malformed, "kind", "JOBVITE", "org_identifier", "acme", "display_name", "Acme", "enabled", true, "policy", "POLITE")));
        String nothing = "{\"listed\":0,\"created\":0,\"updated\":0,\"unchanged\":0,\"duplicates\":0}";
        when(db.queryForList(contains("from discovery_runs"), eq(throttled), anyInt())).thenReturn(List.of(
                Map.of("status", "failed", "failure_category", "RATE_LIMITED", "counters", nothing)));
        when(db.queryForList(contains("from discovery_runs"), eq(timedOut), anyInt())).thenReturn(List.of(
                Map.of("status", "failed", "failure_category", "TIMEOUT", "counters", nothing)));
        when(db.queryForList(contains("from discovery_runs"), eq(malformed), anyInt())).thenReturn(List.of(
                Map.of("status", "failed", "failure_category", "MALFORMED_RESPONSE", "counters", nothing)));
        for (UUID id : List.of(throttled, timedOut, malformed)) {
            when(db.queryForList(contains("from jobs where deleted_at is null and source_id = ?"), eq(id))).thenReturn(List.of());
        }
        when(db.queryForList(contains("select posted_at, last_seen_at from jobs where deleted_at is null"))).thenReturn(List.of());

        var report = new DiscoveryQualityService(db, 2).benchmark(10, now);
        var byId = new java.util.HashMap<UUID, DiscoveryQualityService.SourceQualityReport>();
        report.sources().forEach(s -> byId.put(s.sourceId(), s));

        for (UUID unavailable : List.of(throttled, timedOut)) {
            assertThat(byId.get(unavailable).classification()).as("source %s", unavailable)
                    .isEqualTo(DiscoveryQualityService.Classification.SOURCE_UNAVAILABLE);
            assertThat(byId.get(unavailable).recommendedAction()).isEqualTo("RETRY_LATER");
        }
        assertThat(byId.get(malformed).classification()).as("a response the importer could not read is still a defect")
                .isEqualTo(DiscoveryQualityService.Classification.IMPORTER_DEFECT);
    }
}
