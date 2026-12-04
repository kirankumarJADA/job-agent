package com.personal.jobagent.discovery;

import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.discovery.platform.BoardAdapter;
import com.personal.jobagent.discovery.platform.BoardDiscoveryService;
import com.personal.jobagent.discovery.platform.FailureCategory;
import com.personal.jobagent.discovery.platform.NormalizedJob;
import com.personal.jobagent.discovery.platform.PlatformKind;
import com.personal.jobagent.discovery.platform.PlatformRegistry;
import com.personal.jobagent.discovery.platform.adapters.FreeHireAdapter;
import com.personal.jobagent.sources.SourcesController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {"app.discovery.scheduler-enabled=false"})
@Testcontainers
class DiscoveryQualityBenchmarkIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private JobDiscoveryService ingestion;
    @Autowired private PlatformRegistry registry;
    @Autowired private DiscoveryQualityService quality;
    @Autowired private SourcesController sourcesController;

    @Test
    void qualityBenchmarkSeparatesDegradationFromDefectsAndDisablesLowQualitySourceWithoutBreakingHealthySources() {
        UUID healthySource = insertSource("GEM", "healthy-bench-" + UUID.randomUUID(), "Healthy Gem Source");
        UUID lowYieldSource = insertSource("FREEHIRE", "backend-low-" + UUID.randomUUID(), "Low Yield FreeHire");
        UUID defectSource = insertSource("JOBVITE", "broken-bench-" + UUID.randomUUID(), "Broken Importer");

        BoardDiscoveryService runner = new BoardDiscoveryService(jdbc, ingestion, registry,
                kind -> new com.personal.jobagent.discovery.platform.FixtureHttp().client(), 10, 10, 3, 10);

        // 1. Healthy source ingests real postings with recent postedAt
        BoardAdapter healthyAdapter = new BoardAdapter() {
            @Override public PlatformKind kind() { return PlatformKind.GEM; }
            @Override public Optional<BoardRef> recognize(URI url) { return Optional.empty(); }
            @Override public BoardRef parseIdentifier(String id) { return new BoardRef(PlatformKind.GEM, id, Map.of()); }
            @Override public ListingResult list(BoardRef board, CrawlContext context) {
                return ListingResult.complete(List.of(ListingEntry.complete(NormalizedJob.builder("job-1", "Staff Java Engineer")
                        .employer("Acme Health")
                        .description("Java and Spring role")
                        .applicationUrl("https://jobs.gem.com/acme-health/job-1")
                        .sourceUrl("https://jobs.gem.com/acme-health/job-1")
                        .postedAt(Instant.now().minusSeconds(3600))
                        .build())), 1, "Acme Health");
            }
            @Override public NormalizedJob detail(BoardRef board, ListingEntry entry, CrawlContext context) {
                throw new UnsupportedOperationException();
            }
        };
        var healthyRun = runner.run(healthySource, healthyAdapter, "acme-health", "Acme Health",
                BoardDiscoveryService.Mode.MANUAL, Map.of(), null, null, null, null);
        assertThat(healthyRun.ok()).isTrue();
        assertThat(healthyRun.counts().get("created")).isEqualTo(1);

        // 2. Low-yield FreeHire source returns referral-only listings across 2 runs -> NO_VERIFIABLE_LISTINGS
        com.personal.jobagent.discovery.platform.FixtureHttp fhHttp = new com.personal.jobagent.discovery.platform.FixtureHttp()
                .on("GET", "api/v1/agent/jobs/search", com.personal.jobagent.discovery.platform.FixtureHttp.json("""
                        {"data":[{"public_slug":"fh-ref-1","title":"Dev","company":"Co","apply_url":"https://freehire.me/api/v1/go/fh-ref-1","description":"d"}]}
                        """))
                .on("GET", "freehire.me/api/v1/go/fh-ref-1",
                        com.personal.jobagent.discovery.platform.FixtureHttp.redirect("https://uk.whatjobs.com/job/1"));
        BoardDiscoveryService lowYieldRunner = new BoardDiscoveryService(jdbc, ingestion, registry,
                kind -> fhHttp.client(), 10, 10, 3, 10);
        BoardAdapter freeHire = new FreeHireAdapter(2);
        var ly1 = lowYieldRunner.run(lowYieldSource, freeHire, "backend", null,
                BoardDiscoveryService.Mode.MANUAL, Map.of(), null, null, null, null);
        var ly2 = lowYieldRunner.run(lowYieldSource, freeHire, "backend", null,
                BoardDiscoveryService.Mode.MANUAL, Map.of(), null, null, null, null);
        assertThat(ly1.ok()).isTrue();
        assertThat(ly2.ok()).isTrue();
        assertThat(ly2.counts().get("verification_outcome")).isEqualTo("NO_VERIFIABLE_LISTINGS");

        // 3. Defective importer source fails with MALFORMED_RESPONSE
        BoardAdapter brokenAdapter = new BoardAdapter() {
            @Override public PlatformKind kind() { return PlatformKind.JOBVITE; }
            @Override public Optional<BoardRef> recognize(URI url) { return Optional.empty(); }
            @Override public BoardRef parseIdentifier(String id) { return new BoardRef(PlatformKind.JOBVITE, id, Map.of()); }
            @Override public ListingResult list(BoardRef board, CrawlContext context) {
                return ListingResult.failed(FailureCategory.MALFORMED_RESPONSE, "unexpected markup");
            }
            @Override public NormalizedJob detail(BoardRef board, ListingEntry entry, CrawlContext context) {
                throw new UnsupportedOperationException();
            }
        };
        var defectRun = runner.run(defectSource, brokenAdapter, "broken", null,
                BoardDiscoveryService.Mode.MANUAL, Map.of(), null, null, null, null);
        assertThat(defectRun.ok()).isFalse();

        // Benchmark and policy enforcement via controller + service
        DiscoveryQualityService.QualityBenchmarkReport report = sourcesController.qualityBenchmark(10);
        var byId = report.sources().stream().collect(java.util.stream.Collectors.toMap(
                DiscoveryQualityService.SourceQualityReport::sourceId, s -> s));

        assertThat(byId.get(healthySource).classification()).isEqualTo(DiscoveryQualityService.Classification.HEALTHY);
        assertThat(byId.get(lowYieldSource).classification()).isEqualTo(DiscoveryQualityService.Classification.SOURCE_QUALITY_DEGRADED);
        assertThat(byId.get(lowYieldSource).zeroYieldStreak()).isEqualTo(2);
        assertThat(byId.get(defectSource).classification()).isEqualTo(DiscoveryQualityService.Classification.IMPORTER_DEFECT);

        Map<String, Object> enforced = sourcesController.enforceQualityPolicy(2, true);
        assertThat(enforced.get("disabled_source_ids").toString()).contains(lowYieldSource.toString());

        Boolean lowYieldEnabled = jdbc.queryForObject("select enabled from job_sources where id = ?", Boolean.class, lowYieldSource);
        Boolean healthyEnabled = jdbc.queryForObject("select enabled from job_sources where id = ?", Boolean.class, healthySource);
        assertThat(lowYieldEnabled).isFalse();
        assertThat(healthyEnabled).isTrue();

        // Healthy source continues discovering cleanly after low-quality source disablement
        var healthyAfter = runner.run(healthySource, healthyAdapter, "acme-health", "Acme Health",
                BoardDiscoveryService.Mode.MANUAL, Map.of(), null, null, null, null);
        assertThat(healthyAfter.ok()).isTrue();
    }

    private UUID insertSource(String kind, String org, String displayName) {
        UUID id = UuidV7.generate();
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy, enabled)
                values (?, ?, ?, ?, '{"discovery": true}'::jsonb, 'DISCOVERY_ONLY', true)
                """, id, kind, org, displayName);
        return id;
    }
}
