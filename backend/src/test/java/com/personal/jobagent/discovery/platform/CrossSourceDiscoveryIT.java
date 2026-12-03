package com.personal.jobagent.discovery.platform;

import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.discovery.JobDiscoveryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 8.2.5 on real PostgreSQL: cross-source identity, concurrent
 * ingestion, provenance, completeness-gated removal and the candidate/operator
 * API surfaces.
 */
@SpringBootTest(properties = {"spring.flyway.placeholders.remove_seed_dev_account=false",
        "app.discovery.scheduler-enabled=false", "app.security.operator-emails=dev@example.local"})
@AutoConfigureMockMvc
@Testcontainers
class CrossSourceDiscoveryIT {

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
    @Autowired private BoardDiscoveryService boards;
    @Autowired private com.personal.jobagent.jobs.JobRepository handoff;
    @Autowired private MockMvc mockMvc;

    private UUID ats;
    private UUID ats2;
    private UUID aggregator;

    @BeforeEach
    void setUp() {
        ats = source("GREENHOUSE", "xs-acme-" + UUID.randomUUID().toString().substring(0, 8));
        ats2 = source("LEVER", "xs-acme-" + UUID.randomUUID().toString().substring(0, 8));
        aggregator = source("TSENTA", "jobs-" + UUID.randomUUID().toString().substring(0, 8));
    }

    private MockHttpSession login() throws Exception {
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"dev@example.local\",\"password\":\"DevPassword123!\"}"))
                .andExpect(status().isOk()).andReturn();
        return (MockHttpSession) login.getRequest().getSession(false);
    }

    private UUID source(String kind, String org) {
        UUID id = UuidV7.generate();
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy)
                values (?, ?, ?, ?, '{"discovery": true}', 'DISCOVERY_ONLY')
                """, id, kind, org, org + " (" + kind + ")");
        return id;
    }

    private static String unique() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private JobDiscoveryService.IngestResult ingest(UUID source, String externalId, String title, String description,
                                                    String applicationUrl, String canonicalUrl) {
        return ingestion.ingestJob(new JobDiscoveryService.IngestJobCommand(source, externalId, null, "Acme Ltd", title,
                "London", null, null, null, null, null, null, null, null, description, List.of(),
                applicationUrl, canonicalUrl, null, null, null));
    }

    @Test
    void anAggregatorOutageCannotTurnOldEvidenceIntoRemoval() {
        String id = unique();
        UUID job = ingest(aggregator, id, "Engineer", "Description", null, "https://tsenta.com/jobs/" + id).jobId();
        jdbc.update("update job_source_observations set last_seen_at=now()-interval '8 days' where job_id=?", job);
        jdbc.update("update job_sources set failure_streak=1 where id=?", aggregator);
        ingestion.scheduledDiscoveryMaintenance();
        assertThat(jdbc.queryForObject("select source_status from job_source_observations where job_id=?", String.class, job))
                .isEqualTo("SEEN");
        assertThat(jdbc.queryForObject("select deleted_at is null from jobs where id=?", Boolean.class, job)).isTrue();
    }

    @Test
    void historicalGenericExtractionNeedsFreshDestinationEvidenceForMatch() {
        String id = unique();
        String url = "https://boards.greenhouse.io/acme/jobs/" + id;
        UUID job = ingest(ats, id, "Engineer", "Description", url, url).jobId();
        jdbc.update("update job_source_observations set last_detail_at = null where job_id = ?", job);
        jdbc.update("""
                insert into job_source_observations (id,job_id,source_type,provider,source_url,external_job_id,
                    extraction_confidence,last_seen_at)
                values (?,?,'WEB','our-own-scraper',?,?,1,now())
                """, UUID.randomUUID(), job, url, id);
        assertThat(handoff.findForDiscoveryMatch(job)).isEmpty();
        ingest(ats, id, "Engineer", "Description", url, url);
        assertThat(handoff.findForDiscoveryMatch(job)).isPresent();
        jdbc.update("update jobs set application_url='https://www.linkedin.com/jobs/search/' where id=?", job);
        assertThat(handoff.findForDiscoveryMatch(job)).isEmpty();
    }

    @Test
    void rediscoveryRestoresArchivedVacanciesAndRefreshesEligibilityEvenWhenTextIsUnchanged() {
        String id = unique();
        String url = "https://boards.greenhouse.io/acme/jobs/" + id;
        var first = ingest(ats, id, "Engineer", "Same description", url, url);
        jdbc.update("update jobs set status='ARCHIVED',last_seen_at=now()-interval '31 days' where id=?", first.jobId());
        String revisedUrl = url + "?locale=en";
        var revised = ingestion.ingestJob(new JobDiscoveryService.IngestJobCommand(ats, id, null, "Acme Ltd",
                "Engineer", "Paris", "Paris", "FR", "HYBRID", null, null, 62000, 69000, "EUR",
                "Same description", List.of(), revisedUrl, url));
        assertThat(revised.jobId()).isEqualTo(first.jobId());
        assertThat(revised.action()).isEqualTo("UPDATED");
        var job = handoff.findForDiscoveryMatch(first.jobId()).orElseThrow();
        assertThat(job.status()).isEqualTo("DISCOVERED");
        assertThat(job.salaryMax()).isEqualByComparingTo("69000");
        assertThat(job.salaryCurrency()).isEqualTo("EUR");
        assertThat(job.remoteType()).isEqualTo("HYBRID");
        assertThat(job.applicationUrl()).isEqualTo(revisedUrl);
    }

    @Test
    void discoveryQualityReplayMeasuresDestinationsDuplicatesCoverageAndFreshness() {
        // Fixed fixture outcomes: one open vacancy, one expired redirect, one generic landing page.
        // Unique source ids isolate this dataset from other integration tests sharing the database.
        UUID adzuna = source("ADZUNA", "gb-" + unique());
        String role = "https://boards.greenhouse.io/acme/jobs/" + unique();
        String referral = "https://www.adzuna.co.uk/land/ad/" + unique() + "/";
        var replay = new FixtureHttp()
                .on("GET", "/search/1?", FixtureHttp.json("""
                    {"results":[
                      {"id":"open","title":"Data Engineer","company":{"display_name":"Acme"},"redirect_url":"%1$sopen"},
                      {"id":"expired","title":"Developer","company":{"display_name":"Acme"},"redirect_url":"%1$sexpired"},
                      {"id":"generic","title":"QA","company":{"display_name":"Acme"},"redirect_url":"%1$sgeneric"}]}
                    """.formatted(referral)))
                .on("GET", "/search/2?", FixtureHttp.json("{\"results\":[]}"))
                .on("GET", referral + "open", FixtureHttp.redirect(role))
                .on("GET", role, FixtureHttp.html("<title>Acme Careers</title><h1>Data Engineer</h1>"))
                .on("GET", referral + "expired", FixtureHttp.status(410))
                .on("GET", referral + "generic", FixtureHttp.redirect("https://careers.acme.example/"))
                .on("GET", "https://careers.acme.example/", FixtureHttp.html("<h1>Open positions</h1>"));
        var registry = new PlatformRegistry(new com.personal.jobagent.discovery.GreenhouseProvider(),
                new com.personal.jobagent.discovery.AshbyProvider(), 3, "fixture-id", "fixture-key");
        var runner = new BoardDiscoveryService(jdbc, ingestion, registry, kind -> replay.client(), 2, 3, 1, 10);
        var adapter = registry.adapter(PlatformKind.ADZUNA).orElseThrow();
        var first = runner.run(adzuna, adapter, "gb", null, BoardDiscoveryService.Mode.MANUAL);
        assertThat(first.counts()).containsEntry("listed", 3).containsEntry("resolved_employer_url", 1)
                .containsEntry("closed", 1).containsEntry("skipped_no_employer_url", 1).containsEntry("created", 1);
        UUID job = first.ingested().get(0).jobId();
        var repeat = runner.run(adzuna, adapter, "gb", null, BoardDiscoveryService.Mode.MANUAL);
        assertThat(repeat.counts()).containsEntry("created", 0).containsEntry("unchanged", 1);
        var employer = ingest(ats, "native-" + unique(), "Data Platform Engineer", "Authoritative description", role, role);
        assertThat(employer.jobId()).isEqualTo(job);
        assertThat(employer.crossSource()).isTrue();
        assertThat(jdbc.queryForObject("select count(distinct source_id) from job_source_observations where job_id = ?",
                Integer.class, job)).isEqualTo(2);
        assertThat(jdbc.queryForMap("select source_url, application_url from job_source_observations where job_id = ? and source_id = ?",
                job, adzuna)).containsEntry("source_url", referral + "open").containsEntry("application_url", role);
        assertThat(handoff.findForDiscoveryMatch(job)).get().extracting(com.personal.jobagent.jobs.JobRecord::title)
                .isEqualTo("Data Platform Engineer");
        jdbc.update("update jobs set last_seen_at = now() - interval '31 days' where id = ?", job);
        assertThat(handoff.findForDiscoveryMatch(job)).isEmpty();
        System.out.printf("FIND replay: referrals=%s resolved=%s expired=%s unresolved=%s repeatCreates=%s crossSourceDuplicate=%s canonicalJobs=1 observedSources=2 staleExcluded=true%n",
                first.counts().get("listed"), first.counts().get("resolved_employer_url"), first.counts().get("closed"),
                first.counts().get("skipped_no_employer_url"), repeat.counts().get("created"), employer.crossSource());
    }

    /**
     * V074 hides aggregator listings whose only URL was the aggregator's own page. Such a listing comes back, with its
     * verified employer URL, only once a run proves the employer's vacancy; one that cannot be verified stays hidden
     * and is never handed to MATCH.
     */
    @Test
    void aListingHiddenByV074ReturnsOnlyOnceItsEmployerVacancyIsVerified() {
        UUID adzuna = source("ADZUNA", "gb-" + unique());
        String referral = "https://www.adzuna.co.uk/land/ad/" + unique() + "/";
        String role = "https://boards.greenhouse.io/acme/jobs/" + unique();
        // The state V074 leaves: ingested earlier, no application URL, hidden, aggregator URL kept as provenance.
        UUID verifiable = ingest(adzuna, "verifiable", "Data Engineer", "Build pipelines.", null, referral + "verifiable").jobId();
        UUID unverifiable = ingest(adzuna, "unverifiable", "QA Engineer", "Test things.", null, referral + "unverifiable").jobId();
        jdbc.update("update jobs set application_url = null, deleted_at = now() - interval '1 day' where id in (?, ?)",
                verifiable, unverifiable);
        assertThat(handoff.findForDiscoveryMatch(verifiable)).isEmpty();

        var replay = new FixtureHttp()
                .on("GET", "/search/1?", FixtureHttp.json("""
                    {"results":[
                      {"id":"verifiable","title":"Data Engineer","company":{"display_name":"Acme Ltd"},"redirect_url":"%1$sverifiable"},
                      {"id":"unverifiable","title":"QA Engineer","company":{"display_name":"Acme Ltd"},"redirect_url":"%1$sunverifiable"}]}
                    """.formatted(referral)))
                .on("GET", "/search/2?", FixtureHttp.json("{\"results\":[]}"))
                .on("GET", referral + "verifiable", FixtureHttp.redirect(role))
                .on("GET", role, FixtureHttp.html("<title>Acme Ltd careers</title><h1>Data Engineer</h1>"))
                .on("GET", referral + "unverifiable", FixtureHttp.redirect("https://careers.acme.example/"))
                .on("GET", "https://careers.acme.example/", FixtureHttp.html("<h1>Open positions</h1>"));
        var registry = new PlatformRegistry(new com.personal.jobagent.discovery.GreenhouseProvider(),
                new com.personal.jobagent.discovery.AshbyProvider(), 3, "fixture-id", "fixture-key");
        var runner = new BoardDiscoveryService(jdbc, ingestion, registry, kind -> replay.client(), 2, 3, 1, 10);

        var report = runner.run(adzuna, registry.adapter(PlatformKind.ADZUNA).orElseThrow(), "gb", null,
                BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.counts()).containsEntry("resolved_employer_url", 1).containsEntry("skipped_no_employer_url", 1)
                .containsEntry("created", 0);
        assertThat(jdbc.queryForMap("select application_url, deleted_at from jobs where id = ?", verifiable))
                .containsEntry("application_url", role).containsEntry("deleted_at", null);
        assertThat(jdbc.queryForObject("select application_url from job_source_observations where job_id = ? and source_id = ?",
                String.class, verifiable, adzuna)).isEqualTo(role);
        assertThat(handoff.findForDiscoveryMatch(verifiable)).isPresent();
        assertThat(jdbc.queryForMap("select application_url, deleted_at from jobs where id = ?", unverifiable))
                .containsEntry("application_url", null).extractingByKey("deleted_at").isNotNull();
        assertThat(handoff.findForDiscoveryMatch(unverifiable)).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from jobs where source_id = ?", Integer.class, adzuna))
                .as("re-ingestion revives the existing job, never a duplicate").isEqualTo(2);
    }

    @Test
    void aggregatorExpiryOnlySoftDeletesJobsWhoseObservationsExpiredInThatSweep() {
        String n = unique();

        var staleAggregatorJob = ingest(aggregator, "ts-expired-" + n, "Expired aggregator role", "Aggregator body",
                null, "https://tsenta.com/jobs/expired-" + n);
        var legacyJob = ingest(ats, "legacy-" + n, "Legacy role", "Legacy body",
                "https://boards.greenhouse.io/acme/jobs/legacy-" + n,
                "https://boards.greenhouse.io/acme/jobs/legacy-" + n);
        var activeAtsJob = ingest(ats, "active-" + n, "Active ATS role", "Active body",
                "https://boards.greenhouse.io/acme/jobs/active-" + n,
                "https://boards.greenhouse.io/acme/jobs/active-" + n);
        var closedHistoryJob = ingest(ats2, "closed-" + n, "Closed historical role", "Historical body",
                "https://jobs.lever.co/acme/closed-" + n,
                "https://jobs.lever.co/acme/closed-" + n);
        String sharedAtsUrl = "https://boards.greenhouse.io/acme/jobs/shared-" + n;
        var crossSourceJob = ingest(ats, "shared-ats-" + n, "Cross-source live role", "ATS body",
                sharedAtsUrl, sharedAtsUrl);
        ingest(aggregator, "shared-ts-" + n, "Cross-source live role", "Aggregator body",
                sharedAtsUrl, "https://tsenta.com/jobs/shared-" + n);

        // Reproduce the four-row F9 pool: a legacy job with no observations,
        // one stale aggregator observation, one currently active ATS posting,
        // and one unrelated historical posting already marked CLOSED. The
        // additional cross-source row proves a live ATS sighting still keeps
        // a job visible after its stale aggregator observation expires.
        jdbc.update("delete from job_source_observations where job_id = ?", legacyJob.jobId());
        jdbc.update("""
                update job_source_observations
                set last_seen_at = now() - interval '8 days'
                where job_id = ?
                """, staleAggregatorJob.jobId());
        jdbc.update("""
                update job_source_observations
                set last_seen_at = now() - interval '8 days'
                where job_id = ? and source_id = ?
                """, crossSourceJob.jobId(), aggregator);
        jdbc.update("""
                update job_source_observations
                set source_status = 'CLOSED', removed_at = now()
                where job_id = ?
                """, closedHistoryJob.jobId());

        ingestion.scheduledDiscoveryMaintenance();

        assertThat(jdbc.queryForObject("select deleted_at from jobs where id = ?",
                Object.class, staleAggregatorJob.jobId())).isNotNull();
        assertThat(jdbc.queryForObject("select deleted_at from jobs where id = ?",
                Object.class, legacyJob.jobId())).isNull();
        assertThat(jdbc.queryForObject("select deleted_at from jobs where id = ?",
                Object.class, activeAtsJob.jobId())).isNull();
        assertThat(jdbc.queryForObject("select deleted_at from jobs where id = ?",
                Object.class, closedHistoryJob.jobId())).isNull();
        assertThat(jdbc.queryForObject("select deleted_at from jobs where id = ?",
                Object.class, crossSourceJob.jobId())).isNull();
        assertThat(jdbc.queryForObject("""
                select source_status from job_source_observations where job_id = ? and source_id = ?
                """, String.class, crossSourceJob.jobId(), aggregator)).isEqualTo("MISSING");
        assertThat(jdbc.queryForObject("""
                select source_status from job_source_observations where job_id = ? and source_id = ?
                """, String.class, crossSourceJob.jobId(), ats)).isEqualTo("SEEN");
        assertThat(jdbc.queryForObject("""
                select source_status from job_source_observations where job_id = ?
                """, String.class, staleAggregatorJob.jobId())).isEqualTo("MISSING");
    }

    @Test
    void anAggregatorListingAndTheAtsPostingBecomeOneJobWithBothProvenances() {
        String n = unique();
        String gh = "https://boards.greenhouse.io/acme" + n + "/jobs/4" + n.hashCode();
        var first = ingest(ats, "gh-" + n, "Platform Engineer", "ATS text", gh, gh);
        var second = ingest(aggregator, "ts-" + n, "Platform Engineer", "Aggregator rewording", gh,
                "https://tsenta.com/jobs/acme-platform-engineer-" + UUID.randomUUID());

        assertThat(second.jobId()).isEqualTo(first.jobId());
        assertThat(second.crossSource()).isTrue();
        assertThat(second.matchedBy()).isEqualTo("ATS");
        Map<String, Object> job = jdbc.queryForMap(
                "select source_id, application_url, canonical_url, description_text, repost_count from jobs where id = ?", first.jobId());
        assertThat(job.get("source_id")).isEqualTo(ats);
        assertThat(job.get("application_url")).isEqualTo(gh);
        assertThat(String.valueOf(job.get("canonical_url"))).doesNotContain("tsenta");
        assertThat(job.get("description_text")).isEqualTo("ATS text");
        assertThat(job.get("repost_count")).isEqualTo(0);
        // Provenance per route is kept.
        assertThat(jdbc.queryForObject("select count(distinct source_id) from job_source_observations where job_id = ?",
                Integer.class, first.jobId())).isEqualTo(2);
    }

    @Test
    void aJobFirstSeenThroughTheAggregatorIsPromotedToItsAtsSource() {
        String n = unique();
        String gh = "https://boards.greenhouse.io/acme" + n + "/jobs/7" + Math.abs(n.hashCode());
        var viaAggregator = ingest(aggregator, "ts-" + n, "Data Engineer", "Aggregator text", gh,
                "https://tsenta.com/jobs/acme-data-engineer-" + UUID.randomUUID());
        var viaAts = ingest(ats, "gh-" + n, "Data Engineer", "Employer's own text", gh, gh);

        assertThat(viaAts.jobId()).isEqualTo(viaAggregator.jobId());
        Map<String, Object> job = jdbc.queryForMap(
                "select source_id, external_id, description_text, canonical_url from jobs where id = ?", viaAts.jobId());
        assertThat(job.get("source_id")).isEqualTo(ats);
        assertThat(job.get("external_id")).isEqualTo("gh-" + n);
        assertThat(job.get("description_text")).isEqualTo("Employer's own text");
        assertThat(job.get("canonical_url")).isEqualTo(gh);
    }

    @Test
    void twoDifferentRolesWithTheSameEmployerTitleAndLocationStaySeparate() {
        String n = unique();
        var a = ingest(ats, "gh-a-" + n, "Software Engineer", "Payments team",
                "https://boards.greenhouse.io/acme" + n + "/jobs/1", "https://boards.greenhouse.io/acme" + n + "/jobs/1");
        var b = ingest(ats2, "lv-b-" + n, "Software Engineer", "Identity team",
                "https://jobs.lever.co/acme" + n + "/" + UUID.randomUUID(), null);
        assertThat(a.jobId()).isNotEqualTo(b.jobId());
        // Identity is provider + organisation + external job ID, not employer/title/location.
        assertThat(a.dedupKey()).isEqualTo(identityKey(ats, "gh-a-" + n)).isNotEqualTo(b.dedupKey());
        assertThat(b.dedupKey()).isEqualTo(identityKey(ats2, "lv-b-" + n));
        assertThat(List.of(a.dedupKey(), b.dedupKey()))
                .doesNotContain(JobDiscoveryService.computeDedupKey("Acme Ltd", "Software Engineer", "London"));
    }

    private String identityKey(UUID source, String externalId) {
        Map<String, Object> row = jdbc.queryForMap("select kind, org_identifier from job_sources where id = ?", source);
        return JobDiscoveryService.computeDedupKey((String) row.get("kind"), (String) row.get("org_identifier"),
                externalId, null, null, null, null);
    }

    @Test
    void reIngestingIsIdempotent() {
        String n = unique();
        String url = "https://jobs.lever.co/acme" + n + "/" + UUID.randomUUID();
        var first = ingest(ats2, "lv-" + n, "Analyst", "Body", url, url);
        var again = ingest(ats2, "lv-" + n, "Analyst", "Body", url, url);
        assertThat(again.jobId()).isEqualTo(first.jobId());
        assertThat(again.action()).isEqualTo("TOUCHED");
        assertThat(jdbc.queryForObject("select count(*) from jobs where source_id = ? and external_id = ?",
                Integer.class, ats2, "lv-" + n)).isEqualTo(1);
    }

    @Test
    void concurrentIngestionOfTheSamePostingFromTwoSourcesCreatesExactlyOneJob() throws Exception {
        String n = unique();
        String gh = "https://boards.greenhouse.io/acme" + n + "/jobs/9" + Math.abs(n.hashCode());
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<UUID>> results = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            final int k = i;
            results.add(pool.submit(() -> {
                start.await();
                UUID src = k % 2 == 0 ? ats : aggregator;
                String ext = k % 2 == 0 ? "gh-" + n : "ts-" + n;
                return ingest(src, ext, "Concurrent Role", "Body", gh, k % 2 == 0 ? gh
                        : "https://tsenta.com/jobs/concurrent-" + n).jobId();
            }));
        }
        start.countDown();
        Set<UUID> ids = new java.util.HashSet<>();
        for (Future<UUID> f : results) ids.add(f.get(60, TimeUnit.SECONDS));
        pool.shutdown();
        assertThat(ids).hasSize(1);
        assertThat(jdbc.queryForObject("""
                select count(*) from jobs where application_url = ?
                """, Integer.class, gh)).isEqualTo(1);
    }

    /** Scripted adapter so removal rules can be driven deterministically against the real database. */
    private static final class Scripted implements BoardAdapter {
        BoardAdapter.ListingResult listing;
        @Override public PlatformKind kind() { return PlatformKind.GEM; }
        @Override public Optional<BoardRef> recognize(URI url) { return Optional.empty(); }
        @Override public BoardRef parseIdentifier(String id) { return new BoardRef(kind(), id, Map.of()); }
        @Override public ListingResult list(BoardRef board, CrawlContext context) { return listing; }
        @Override public NormalizedJob detail(BoardRef b, ListingEntry e, CrawlContext c) { throw new UnsupportedOperationException(); }
    }

    private static BoardAdapter.ListingEntry posting(String board, String id) {
        String url = "https://jobs.gem.com/" + board + "/" + id;
        return BoardAdapter.ListingEntry.complete(NormalizedJob.builder(id, "Role " + id).description("Body " + id)
                .applicationUrl(url).sourceUrl(url).build());
    }

    private Object deletedAt(UUID gemSource, String externalId) {
        return jdbc.queryForObject("select deleted_at from jobs where source_id = ? and external_id = ?",
                Object.class, gemSource, externalId);
    }

    @Test
    void staleDetailsAreRetriedAndDetailFailureCannotRemoveTheListedVacancy() {
        String board = "xs" + unique();
        UUID source = source("GEM", board);
        var adapter = new Scripted();
        var full = posting(board, "1");
        adapter.listing = BoardAdapter.ListingResult.complete(List.of(full), 1, null);
        boards.run(source, adapter, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        adapter.listing = BoardAdapter.ListingResult.complete(List.of(BoardAdapter.ListingEntry.partial(
                full.externalId(), full.jobUrl(), full.title(), Map.of())), 1, null);
        var recent = boards.run(source, adapter, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        assertThat(recent.counts()).containsEntry("unchanged", 1);
        jdbc.update("update job_source_observations set last_detail_at=now()-interval '2 days' where source_id=?", source);
        var unavailable = boards.run(source, adapter, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        assertThat(unavailable.counts()).containsEntry("detail_failures", 1).containsEntry("removed", 0);
        assertThat(deletedAt(source, "1")).isNull();
    }

    @Test
    void onlyACompleteListingRemovesAndOnlyWhenNoSourceStillListsTheJob() {
        String board = "xs" + unique();
        UUID gem = source("GEM", board);
        Scripted a = new Scripted();

        a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "1"), posting(board, "2")), 1, null);
        boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        assertThat(deletedAt(gem, "1")).isNull();
        assertThat(deletedAt(gem, "2")).isNull();

        // A FAILED partial listing without posting 2 removes nothing.
        a.listing = BoardAdapter.ListingResult.partial(List.of(posting(board, "1")), 1, FailureCategory.UPSTREAM_ERROR, "HTTP 503", null);
        boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        assertThat(deletedAt(gem, "2")).isNull();

        // A complete listing without posting 2: the only source no longer lists it → removed.
        a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "1")), 1, null);
        var report = boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        assertThat(report.counts().get("removed")).isEqualTo(1);
        assertThat(deletedAt(gem, "2")).isNotNull();
        assertThat(deletedAt(gem, "1")).isNull();
        assertThat(jdbc.queryForObject("""
                select source_status from job_source_observations where source_id = ? and external_job_id = '2'
                """, String.class, gem)).isEqualTo("MISSING");

        // Listed again → restored automatically.
        a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "1"), posting(board, "2")), 1, null);
        boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        assertThat(deletedAt(gem, "2")).isNull();
    }

    @Test
    void aJobStillListedByAnotherAuthoritativeSourceIsNotRemoved() {
        String board = "xs" + unique();
        UUID gem = source("GEM", board);
        Scripted a = new Scripted();
        a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "keep")), 1, null);
        boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        // The same posting is also listed by another authoritative ATS source (LEVER).
        String url = "https://jobs.gem.com/" + board + "/keep";
        ingest(ats2, "lev-keep-" + board, "Role keep", "Body", url, url);

        // GEM completes a NON-EMPTY run without "keep" (an empty listing is never authoritative under
        // C1 and would stop at the safe-deletion guard), so markUnlisted really runs here and "keep"
        // must survive only because LEVER, another authoritative source, still lists it.
        a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "other")), 1, null);
        boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        assertThat(deletedAt(gem, "keep")).isNull();
    }

    @Test
    void anAggregatorDoesNotKeepAJobAliveOnceAuthoritativeSourceClosesIt() {
        String board = "xs" + unique();
        UUID gem = source("GEM", board);
        Scripted a = new Scripted();
        a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "agg-drop")), 1, null);
        boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        // The same posting is listed by the aggregator (TSENTA).
        String url = "https://jobs.gem.com/" + board + "/agg-drop";
        ingest(aggregator, "ts-drop-" + board, "Role drop", "Body", url, "https://tsenta.com/jobs/drop-" + board);

        // GEM completes a non-empty run without the job -> authoritative source marks it missing.
        // (An empty listing is never authoritative in any mode: C1, safe-deletion guard.)
        a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "agg-keep")), 1, null);
        boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        // P1-1: Aggregator SEEN observation does NOT keep it alive
        assertThat(deletedAt(gem, "agg-drop")).isNotNull();

        // Aggregator re-ingests the job -> Aggregator does NOT resurrect the closed job
        ingest(aggregator, "ts-drop-" + board, "Role drop", "Body", url, "https://tsenta.com/jobs/drop-" + board);
        assertThat(deletedAt(gem, "agg-drop")).isNotNull();

        // Authoritative GEM lists the job again -> Authoritative source RESTORES it
        a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "agg-drop")), 1, null);
        boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
        assertThat(deletedAt(gem, "agg-drop")).isNull();
    }

    @Test
    void discoveryRunHistoryIsRecordedInDiscoveryRunsTable() {
        String board = "xs" + unique();
        UUID gem = source("GEM", board);
        Scripted a = new Scripted();
        a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "r1")), 1, null);
        boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.SCHEDULED);

        List<Map<String, Object>> runs = jdbc.queryForList("""
                select kind, mode, status, complete, duration_ms, counters
                from discovery_runs where source_id = ?
                """, gem);
        assertThat(runs).hasSize(1);
        Map<String, Object> run = runs.get(0);
        assertThat(run.get("kind")).isEqualTo("GEM");
        assertThat(run.get("mode")).isEqualTo("SCHEDULED");
        assertThat(run.get("status")).isEqualTo("ok");
        assertThat(run.get("complete")).isEqualTo(true);
        assertThat(((Number) run.get("duration_ms")).longValue()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void touchedEventsAreRateLimitedWithinInterval() {
        org.springframework.test.util.ReflectionTestUtils.setField(ingestion, "touchedEventIntervalHours", 24);
        try {
            String board = "xs" + unique();
            UUID gem = source("GEM", board);
            Scripted a = new Scripted();
            a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "rate-limit")), 1, null);
            boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);

            int initialDiscoveredEvents = jdbc.queryForObject(
                    "select count(*)::int from outbox_events where event_type = 'job.discovered'", Integer.class);
            assertThat(initialDiscoveredEvents).isGreaterThanOrEqualTo(1);

            // Immediate second run with unchanged content -> TOUCHED path
            boards.run(gem, a, board, "Acme", BoardDiscoveryService.Mode.MANUAL);
            int afterSecondRun = jdbc.queryForObject(
                    "select count(*)::int from outbox_events where event_type = 'job.discovered'", Integer.class);
            // TOUCHED event within 24 hours should be suppressed
            assertThat(afterSecondRun).isEqualTo(initialDiscoveredEvents);
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(ingestion, "touchedEventIntervalHours", 0);
        }
    }

    @Test
    void runMetadataAndHealthAreRecordedOnTheSource() {
        String board = "xs" + unique();
        UUID gem = source("GEM", board);
        Scripted a = new Scripted();
        a.listing = BoardAdapter.ListingResult.partial(List.of(), 0, FailureCategory.TIMEOUT, "timed out", null);
        boards.run(gem, a, board, null, BoardDiscoveryService.Mode.SCHEDULED);
        Map<String, Object> row = jdbc.queryForMap("""
                select failure_streak, last_attempted_at, last_success_at, last_run::text as last_run, health::text as health
                from job_sources where id = ?
                """, gem);
        assertThat(row.get("failure_streak")).isEqualTo(1);
        assertThat(row.get("last_attempted_at")).isNotNull();
        assertThat(row.get("last_success_at")).isNull();
        assertThat(String.valueOf(row.get("last_run"))).contains("TIMEOUT", "duration_ms");
        assertThat(String.valueOf(row.get("health"))).contains("\"status\": \"failed\"");

        a.listing = BoardAdapter.ListingResult.complete(List.of(posting(board, "x")), 1, null);
        boards.run(gem, a, board, null, BoardDiscoveryService.Mode.SCHEDULED);
        Map<String, Object> ok = jdbc.queryForMap("select failure_streak, last_success_at from job_sources where id = ?", gem);
        assertThat(ok.get("failure_streak")).isEqualTo(0);
        assertThat(ok.get("last_success_at")).isNotNull();
    }

    @Test
    void theCandidateFeedNeverRevealsTheDiscoverySource() throws Exception {
        String n = unique();
        String term = "Quillfeather" + n;
        String employerUrl = "https://acme" + n + ".example.com/careers/" + n;
        ingest(aggregator, "ts-" + n, term + " Engineer", "Body", employerUrl, "https://tsenta.com/jobs/" + n);
        String body = mockMvc.perform(get("/api/v1/jobs?q=" + term).session(login()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains(term, "Acme Ltd", employerUrl)
                .doesNotContainIgnoringCase("tsenta").doesNotContain("source_name", "source_kind", "canonical_url", "external_id");
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void coverageRequiresSuccessfulEnabledAdzunaSource() {
        jdbc.update("update job_sources set enabled = false where kind = 'ADZUNA'");
        UUID country = source("ADZUNA", "coverage-" + unique());
        PlatformCoverageService coverage = new PlatformCoverageService(jdbc, new PlatformRegistry(40, "fixture-id", "fixture-key"));
        java.util.function.Supplier<Map<String, Object>> row = () -> coverage.coverage().stream()
                .filter(r -> "ADZUNA".equals(r.get("kind"))).findFirst().orElseThrow();

        // Keys present and a board enabled, but never run: not SUPPORTED, and the row says why.
        assertThat(row.get()).containsEntry("status", "UNVERIFIED").containsEntry("settings_configured", true)
                .containsEntry("enabled_sources", 1L).containsEntry("attempted_sources", 0L)
                .containsEntry("successful_sources", 0L).containsEntry("failing_sources", 0L);
        // Attempted and failed: still nothing proven.
        jdbc.update("update job_sources set last_run_at = now(), failure_streak = 1 where id = ?", country);
        assertThat(row.get()).containsEntry("status", "TEMPORARILY_UNAVAILABLE").containsEntry("attempted_sources", 1L)
                .containsEntry("successful_sources", 0L).containsEntry("failing_sources", 1L);
        // A successful, currently healthy run is the only thing that makes it SUPPORTED.
        jdbc.update("update job_sources set last_success_at = now(), failure_streak = 0 where id = ?", country);
        assertThat(row.get()).containsEntry("status", "SUPPORTED").containsEntry("attempted_sources", 1L)
                .containsEntry("successful_sources", 1L).containsEntry("failing_sources", 0L);
        jdbc.update("update job_sources set failure_streak = 1 where id = ?", country);
        assertThat(row.get()).containsEntry("status", "TEMPORARILY_UNAVAILABLE").containsEntry("successful_sources", 0L);

        // Without its keys the platform cannot run at all, whatever its sources say.
        PlatformCoverageService keyless = new PlatformCoverageService(jdbc, new PlatformRegistry(40));
        assertThat(keyless.coverage().stream().filter(r -> "ADZUNA".equals(r.get("kind"))).findFirst().orElseThrow())
                .containsEntry("status", "NEEDS_BOARD_CONFIGURATION").containsEntry("settings_configured", false);

        jdbc.update("update job_sources set enabled = false where id = ?", country);
        assertThat(row.get()).containsEntry("status", "NEEDS_BOARD_CONFIGURATION").containsEntry("enabled_sources", 0L);
    }

    @Test
    void operatorEndpointsExposeCoverageAndImportIsSsrfSafe() throws Exception {
        MockHttpSession session = login();
        String coverage = mockMvc.perform(get("/api/v1/sources/coverage").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(coverage).contains("\"WORKDAY\"", "\"TSENTA\"", "\"BLOCKED\"", "\"UNVERIFIED\"");
        mockMvc.perform(post("/api/v1/jobs/import-url").session(session).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"url\":\"http://169.254.169.254/latest/meta-data/\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/jobs/import-url").session(session).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"url\":\"https://localhost/admin\"}"))
                .andExpect(status().isBadRequest());
        String brass = mockMvc.perform(post("/api/v1/jobs/import-url").session(session).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://sjobs.brassring.com/TGnewUI/Search/Home/Home?partnerid=25526&siteid=5032\"}"))
                .andReturn().getResponse().getContentAsString();
        // brassring.com may or may not resolve in CI; either it is explained as blocked or refused as unreachable.
        assertThat(brass).containsAnyOf("UNSUPPORTED", "cannot be fetched");
    }
}
