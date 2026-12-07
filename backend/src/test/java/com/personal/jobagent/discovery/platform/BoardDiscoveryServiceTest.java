package com.personal.jobagent.discovery.platform;

import com.personal.jobagent.discovery.JobDiscoveryService;
import com.personal.jobagent.discovery.platform.BoardAdapter.ListingEntry;
import com.personal.jobagent.discovery.platform.BoardAdapter.ListingResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static com.personal.jobagent.discovery.platform.FixtureHttp.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The single run path: ingestion, completeness-gated removal, budgets and health recording. */
class BoardDiscoveryServiceTest {

    private static final UUID SOURCE = UUID.fromString("00000000-0000-7000-8000-0000000b0a2d");

    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final JobDiscoveryService ingestion = mock(JobDiscoveryService.class);
    private final PlatformRegistry registry = new PlatformRegistry(40);
    private FixtureHttp http;
    private BoardDiscoveryService service;

    @BeforeEach
    void setUp() {
        http = new FixtureHttp();
        Function<PlatformKind, SafeHttpClient> factory = kind -> http.client();
        service = new BoardDiscoveryService(db, ingestion, registry, factory, 50, 2, 3, 10);
        when(ingestion.ingestJob(any())).thenAnswer(inv -> new JobDiscoveryService.IngestResult(
                UUID.randomUUID(), "INSERTED", "d", "h"));
        when(ingestion.ingestJob(any(), any(), any())).thenAnswer(inv -> new JobDiscoveryService.IngestResult(
                UUID.randomUUID(), "INSERTED", "d", "h"));

        // Default: source row exists in job_sources with no initial plan-specific or default scan offset
        Map<String, Object> defaultSourceRow = new java.util.HashMap<>();
        when(db.queryForList(contains("select last_run->>'scan_offset'"), any(Object[].class)))
                .thenReturn(List.of(defaultSourceRow));
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                .thenReturn(List.of(defaultSourceRow));
        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class)))
                .thenReturn(List.of(defaultSourceRow));
    }

    private void sourceRow(String kind, String org, boolean enabled, String policy) {
        Map<String, Object> row = new java.util.HashMap<>();
        row.put("kind", kind);
        row.put("org_identifier", org);
        row.put("enabled", enabled);
        row.put("policy", policy);
        row.put("company_name", null);
        when(db.queryForList(contains("from job_sources s left join companies"), eq(SOURCE))).thenReturn(List.of(row));
    }

    /** Minimal adapter whose listing and details are scripted by each test. */
    private static final class Scripted implements BoardAdapter {
        ListingResult listing;
        final List<String> detailed = new ArrayList<>();
        RuntimeException detailFailure;
        RuntimeException listFailure;
        long listDelayMs = 0;
        PlatformKind kind = PlatformKind.GEM;

        @Override public PlatformKind kind() { return kind; }
        @Override public Optional<BoardRef> recognize(URI url) { return Optional.empty(); }
        @Override public BoardRef parseIdentifier(String id) {
            if ("bad".equals(id)) throw new BoardConfigException("board identifier is not valid");
            return new BoardRef(kind(), id, Map.of());
        }
        @Override public ListingResult list(BoardRef board, CrawlContext context) {
            if (listFailure != null) throw listFailure;
            if (listDelayMs > 0) {
                try {
                    Thread.sleep(listDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return listing;
        }
        @Override public NormalizedJob detail(BoardRef board, ListingEntry entry, CrawlContext context) {
            if (detailFailure != null) throw detailFailure;
            detailed.add(entry.externalId());
            return NormalizedJob.builder(entry.externalId(), "Role " + entry.externalId()).description("d")
                    .applicationUrl("https://jobs.gem.com/acme/" + entry.externalId()).build();
        }
    }

    private static ListingEntry full(String id) {
        return ListingEntry.complete(NormalizedJob.builder(id, "Role " + id).description("d")
                .applicationUrl("https://jobs.gem.com/acme/" + id).sourceUrl("https://jobs.gem.com/acme/" + id).build());
    }

    private static ListingEntry partial(String id) {
        return ListingEntry.partial(id, "https://jobs.gem.com/acme/" + id, "Role " + id, Map.of());
    }

    @Test
    void aCompleteListingIngestsEverythingAndMayMarkUnlistedPostings() {
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(full("1"), full("2")), 1, null);

        var report = service.run(SOURCE, a, "acme", "Acme Ltd", BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.ok()).isTrue();
        assertThat(report.complete()).isTrue();
        assertThat(report.counts()).containsEntry("created", 2).containsEntry("listed", 2);
        verify(ingestion, times(2)).ingestJob(any());
        verify(db).update(contains("source_status = 'MISSING'"), eq(SOURCE), any(java.sql.Timestamp.class));
        verify(db).update(contains("update jobs j set deleted_at = now()"), eq(SOURCE));
        verify(db).update(contains("last_success_at = now()"), anyString(), anyString(), eq(SOURCE));
    }

    @Test
    void theConfiguredEmployerNameIsUsedNotTheSourceDisplayName() {
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(full("1")), 1, "Board Says Inc");
        service.run(SOURCE, a, "acme", "Acme Ltd", BoardDiscoveryService.Mode.MANUAL);
        ArgumentCaptor<JobDiscoveryService.IngestJobCommand> cmd = ArgumentCaptor.forClass(JobDiscoveryService.IngestJobCommand.class);
        verify(ingestion).ingestJob(cmd.capture());
        assertThat(cmd.getValue().companyNameRaw()).isEqualTo("Acme Ltd");
    }

    @Test
    void aFailedOrPartialListingNeverRemovesAnything() {
        Scripted a = new Scripted();
        a.listing = ListingResult.partial(List.of(full("1")), 2, FailureCategory.UPSTREAM_ERROR, "HTTP 503", null);

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);

        assertThat(report.ok()).isFalse();
        assertThat(report.status()).isEqualTo("degraded");
        verify(ingestion).ingestJob(any());
        verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
        verify(db, never()).update(contains("set deleted_at = now()"), any(Object[].class));
        ArgumentCaptor<String> health = ArgumentCaptor.forClass(String.class);
        verify(db).update(contains("failure_streak = failure_streak + 1"), anyString(), health.capture(), any(), eq(SOURCE));
        assertThat(health.getValue()).contains("UPSTREAM_ERROR");
    }

    @Test
    void anEmptyCompleteListingNeverRemovesExistingJobsSafeDeletionGuard() {
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(), 1, null);

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);

        assertThat(report.ok()).isTrue();
        assertThat(report.counts()).containsEntry("listed", 0);
        verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
        verify(db, never()).update(contains("set deleted_at = now()"), any(Object[].class));
    }

    @Test
    void noModeMayRemoveJobsWhenACompleteListingReturnsZeroEntries() {
        // C1 regression: an empty-but-complete listing is indistinguishable from a silent upstream
        // failure, so no mode - present or future - may treat it as authoritative. This loops every
        // Mode so that adding one cannot quietly reintroduce the bypass.
        for (BoardDiscoveryService.Mode mode : BoardDiscoveryService.Mode.values()) {
            org.mockito.Mockito.reset(db);
            Map<String, Object> defaultSourceRow = new java.util.HashMap<>();
            when(db.queryForList(contains("select last_run->>'scan_offset'"), any(Object[].class)))
                    .thenReturn(List.of(defaultSourceRow));
            when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                    .thenReturn(List.of(defaultSourceRow));
            when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class)))
                    .thenReturn(List.of(defaultSourceRow));
            Scripted a = new Scripted();
            a.listing = ListingResult.complete(List.of(), 1, null);

            var report = service.run(SOURCE, a, "acme", null, mode);

            assertThat(report.ok()).as("run stays healthy in %s mode", mode).isTrue();
            assertThat(report.counts()).as("nothing listed in %s mode", mode).containsEntry("listed", 0);
            assertThat(report.counts()).as("zero removals in %s mode", mode).containsEntry("removed", 0);
            verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
            verify(db, never()).update(contains("set deleted_at = now()"), any(Object[].class));
        }
    }

    @Test
    void aFailedListingInManualModeRemovesNothing() {
        Scripted a = new Scripted();
        a.listing = ListingResult.failed(FailureCategory.TIMEOUT, "timed out");

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.status()).isEqualTo("failed");
        assertThat(report.counts()).containsEntry("removed", 0);
        verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
        verify(db, never()).update(contains("set deleted_at = now()"), any(Object[].class));
    }

    @Test
    void anIncompleteListingInManualModeRemovesNothing() {
        Scripted a = new Scripted();
        a.listing = ListingResult.partial(List.of(full("1")), 2, FailureCategory.UPSTREAM_ERROR, "HTTP 503", null);

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.complete()).isFalse();
        assertThat(report.counts()).containsEntry("removed", 0);
        verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
        verify(db, never()).update(contains("set deleted_at = now()"), any(Object[].class));
    }

    @Test
    void aCompleteNonEmptyListingInManualModeStillPerformsSynchronisation() {
        // The guard must not cost legitimate manual synchronisation: a complete listing that
        // actually returned entries still reconciles missing postings.
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(full("1"), full("2")), 1, null);

        var report = service.run(SOURCE, a, "acme", "Acme Ltd", BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.ok()).isTrue();
        assertThat(report.counts()).containsEntry("listed", 2);
        verify(db).update(contains("source_status = 'MISSING'"), eq(SOURCE), any(java.sql.Timestamp.class));
        verify(db).update(contains("update jobs j set deleted_at = now()"), eq(SOURCE));
    }

    @Test
    void aPartialByDesignListingIsHealthyButStillNeverRemoves() {
        Scripted a = new Scripted();
        a.listing = ListingResult.partial(List.of(full("1")), 1, null, "feed is not exhaustive", null);

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);

        assertThat(report.ok()).isTrue();
        assertThat(report.complete()).isFalse();
        verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
        verify(db).update(contains("failure_streak = 0"), anyString(), anyString(), eq(SOURCE));
    }

    @Test
    void anEmptyFailedListingIsFailedAndRemovesNothing() {
        Scripted a = new Scripted();
        a.listing = ListingResult.failed(FailureCategory.TIMEOUT, "timed out");
        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);
        assertThat(report.status()).isEqualTo("failed");
        assertThat(report.failureCategory()).isEqualTo("TIMEOUT");
        verify(db, never()).update(contains("set deleted_at = now()"), any(Object[].class));
    }

    @Test
    void knownPostingsAreTouchedNewOnesDetailedWithinBudgetAndTheRestDeferred() {
        when(db.queryForList(contains("from job_source_observations"), eq(SOURCE)))
                .thenReturn(List.of(Map.of("external_job_id", "known")));
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(partial("known"), partial("n1"), partial("n2"), partial("n3")), 1, null);

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(a.detailed).containsExactly("n1", "n2"); // detail budget is 2 in this test
        assertThat(report.counts()).containsEntry("unchanged", 1).containsEntry("created", 2).containsEntry("deferred", 1);
        verify(db).update(contains("update job_source_observations set last_seen_at = now()"), eq(SOURCE), eq("known"));
    }

    @Test
    void detailFailuresAreCountedAndThrottlingStopsFurtherDetailRequests() {
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(partial("a"), partial("b")), 1, null);
        a.detailFailure = new SafeHttpClient.FetchException(FailureCategory.RATE_LIMITED, "HTTP 429", 429);

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.counts()).containsEntry("detail_failures", 1).containsEntry("deferred", 1);
        verify(ingestion, never()).ingestJob(any());
    }

    @Test
    void anAggregatorPostingWithoutAnEmployerUrlIsSkippedNotStoredWithAnAggregatorUrl() {
        // Tsenta is no longer registered (its listing answers 410 Gone); the adapter's ingestion rules still hold.
        BoardAdapter tsenta = new com.personal.jobagent.discovery.platform.adapters.TsentaJobSource(40);
        http.on("GET", "robots.txt", ok("text/plain", fixture("tsenta-robots.txt")))
                .on("GET", "page=1", html(fixture("tsenta-list-page2.html")))
                .on("GET", "page=2", html("<html><body><script>self.__next_f.push([1,\"x\"])</script></body></html>"))
                .on("GET", "/jobs/", html(fixture("tsenta-detail-zoho.html")));
        var report = service.run(SOURCE, tsenta, "jobs", null, BoardDiscoveryService.Mode.MANUAL);
        // Every card resolves to the same fixture page whose RSC job id does not match the card's
        // uuid, so no employer URL can be proven for them: none may be ingested.
        assertThat(report.counts().get("skipped_no_employer_url")).isEqualTo(2);
        verify(ingestion, never()).ingestJob(any());
        // And a Tsenta run is never complete, so it can never remove anything.
        verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
    }

    /**
     * Robin x Tsenta continuation: proves FreeHire is genuinely wired into the
     * real discovery pipeline — not a disconnected adapter nothing ever calls.
     * Uses the REAL {@link com.personal.jobagent.discovery.platform.adapters.FreeHireAdapter}
     * (resolved from the real {@link PlatformRegistry}, exactly as
     * {@code BoardDiscoveryService.run(sourceId, Mode)} would) against a REAL
     * captured FreeHire response, through this exact {@code run()} overload,
     * all the way to a captured {@link JobDiscoveryService.IngestJobCommand}.
     */
    @Test
    void freeHireResultsReachRealIngestionWithTheEmployersOwnApplicationUrlPreserved() {
        BoardAdapter freeHire = registry.adapter(PlatformKind.FREEHIRE).orElseThrow();
        http.sequence("GET", "api/v1/agent/jobs/search",
                json(fixture("freehire-search-page1.json")),
                json(fixture("freehire-search-empty.json")))
                .on("GET", "sanasofteg.zohorecruit.com", html("<title>Sana Soft</title><h1>System Engineer</h1>"))
                .on("GET", "rvs-it.zohorecruit.com", html("<title>RVS iGlobal</title><h1>System Engineer - L2 - Data and Integration</h1>"));

        var report = service.run(SOURCE, freeHire, "software_engineering", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.counts().get("listed")).isEqualTo(2);
        assertThat(report.complete()).isFalse(); // an aggregator listing is never exhaustive
        ArgumentCaptor<JobDiscoveryService.IngestJobCommand> captor =
                ArgumentCaptor.forClass(JobDiscoveryService.IngestJobCommand.class);
        verify(ingestion, times(2)).ingestJob(captor.capture());
        JobDiscoveryService.IngestJobCommand first = captor.getAllValues().get(0);
        assertThat(first.title()).isEqualTo("System Engineer");
        assertThat(first.companyNameRaw()).isEqualTo("Sana Soft");
        // The employer's OWN ATS posting URL — never a freehire.me redirect.
        assertThat(first.applicationUrl())
                .isEqualTo("https://sanasofteg.zohorecruit.com/jobs/Careers/681293000002210024?utm_source=freehire.me");
        assertThat(first.canonicalUrl()).isEqualTo(first.applicationUrl());
        assertThat(report.counts().get("samples_checked")).isEqualTo(1);
        assertThat(report.counts().get("verification_outcome")).isEqualTo("VERIFIED");
    }

    @Test
    void freeHireAdaptiveVerificationSamplesSecondPageOnlyWhenFirstSampleHasZeroVerifiedDestinations() {
        BoardAdapter freeHire = new com.personal.jobagent.discovery.platform.adapters.FreeHireAdapter(2);
        String page1Referrals = """
                {"data":[
                  {"public_slug":"ref-1","title":"Java Dev","company":"Acme","apply_url":"https://freehire.me/api/v1/go/ref-1","description":"Desc"},
                  {"public_slug":"ref-2","title":"Go Dev","company":"Beta","url":"https://careers.beta.example/jobs/2","description":"Desc"}
                ]}
                """;
        http.sequence("GET", "api/v1/agent/jobs/search",
                json(page1Referrals),
                json(fixture("freehire-search-page1.json")),
                json(fixture("freehire-search-page1.json")))
                .on("GET", "freehire.me/api/v1/go/ref-1", redirect("https://uk.whatjobs.com/job/99"))
                .on("GET", "careers.beta.example/jobs/2", html("<html><body><h1>Go Dev</h1></body></html>"))
                .on("GET", "sanasofteg.zohorecruit.com", html("<title>Sana Soft</title><h1>System Engineer</h1>"))
                .on("GET", "rvs-it.zohorecruit.com", html("<title>RVS iGlobal</title><h1>System Engineer - L2 - Data and Integration</h1>"));

        var report = service.run(SOURCE, freeHire, "software_engineering", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.ok()).isTrue();
        assertThat(report.counts()).containsEntry("samples_checked", 2)
                .containsEntry("pages", 2)
                .containsEntry("sample_size", 4)
                .containsEntry("verified_count", 2)
                .containsEntry("destination_job_board", 1)
                .containsEntry("destination_unverified", 1)
                .containsEntry("verification_outcome", "VERIFIED")
                .containsEntry("source_health", "HEALTHY");
        verify(ingestion, times(2)).ingestJob(any());
    }

    @Test
    void freeHireReportsNoVerifiableListingsWhenBothBoundedSamplesYieldZeroVerifiedDestinations() {
        BoardAdapter freeHire = new com.personal.jobagent.discovery.platform.adapters.FreeHireAdapter(2);
        String pageReferrals1 = """
                {"data":[
                  {"public_slug":"ref-1","title":"Java Dev","company":"Acme","apply_url":"https://freehire.me/api/v1/go/ref-1","description":"Desc"},
                  {"public_slug":"ref-2","title":"Go Dev","company":"Beta","url":"https://careers.beta.example/jobs/2","description":"Desc"}
                ]}
                """;
        String pageReferrals2 = """
                {"data":[
                  {"public_slug":"ref-3","title":"Rust Dev","company":"Gamma","apply_url":"https://freehire.me/api/v1/go/ref-3","description":"Desc"},
                  {"public_slug":"ref-4","title":"Python Dev","company":"Delta","url":"https://careers.delta.example/jobs/4","description":"Desc"}
                ]}
                """;
        String page3ShouldNeverBeFetched = """
                {"data":[
                  {"public_slug":"ref-5","title":"Staff Dev","company":"Epsilon","url":"https://sanasofteg.zohorecruit.com/jobs/Careers/9","description":"Desc"}
                ]}
                """;
        http.sequence("GET", "api/v1/agent/jobs/search",
                json(pageReferrals1),
                json(pageReferrals2),
                json(page3ShouldNeverBeFetched))
                .on("GET", "freehire.me/api/v1/go/ref-1", redirect("https://uk.whatjobs.com/job/1"))
                .on("GET", "careers.beta.example/jobs/2", html("<html><body><h1>Go Dev</h1></body></html>"))
                .on("GET", "freehire.me/api/v1/go/ref-3", redirect("https://www.linkedin.com/jobs/view/3"))
                .on("GET", "careers.delta.example/jobs/4", status(503));

        var report = service.run(SOURCE, freeHire, "backend", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.ok()).isTrue();
        assertThat(report.complete()).isFalse();
        assertThat(report.counts()).containsEntry("samples_checked", 2)
                .containsEntry("pages", 2)
                .containsEntry("sample_size", 4)
                .containsEntry("verified_count", 0)
                .containsEntry("destination_job_board", 2)
                .containsEntry("destination_unverified", 1)
                .containsEntry("destination_unreachable", 1)
                .containsEntry("verification_outcome", "NO_VERIFIABLE_LISTINGS")
                .containsEntry("source_health", "NO_VERIFIABLE_LISTINGS");
        assertThat(report.counts().get("checked_at")).isNotNull();
        assertThat(report.counts().get("rejection_reasons")).isEqualTo(Map.of(
                "third_party_job_site", 2,
                "unverified", 1,
                "unreachable", 1,
                "closed", 0));
        verify(ingestion, never()).ingestJob(any());
        verify(db).update(contains("health_status = 'DEGRADED'"), anyString(), contains("NO_VERIFIABLE_LISTINGS"), eq(SOURCE));
    }

    @Test
    void arbeitnowOnlyHandsOffVerifiedEmployerDestinationsAndResumesAtTheDetailBudget() {
        service.setRateLimiterSleeper(ms -> { }); // Arbeitnow checks are paced; this test need not wait for it
        BoardAdapter arbeitnow = registry.adapter(PlatformKind.ARBEITNOW).orElseThrow();
        http.sequence("GET", "api/job-board-api",
                json(fixture("arbeitnow-page1.json")),
                json(fixture("arbeitnow-empty.json")))
                .on("GET", "doctolib/technical-onboarding", html("<a data-apply-button href='https://boards.greenhouse.io/doctolib/jobs/123'>Apply</a>"))
                .on("GET", "boards.greenhouse.io/doctolib/jobs/123", html("<title>Doctolib</title><h1>Technical Onboarding Specialist - Praxissoftware (x/f/m)</h1>"))
                .on("GET", "/jobs/companies/", html("<p>More listings</p>"));

        var report = service.run(SOURCE, arbeitnow, "jobs", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.counts().get("listed")).isEqualTo(3);
        assertThat(report.complete()).isFalse(); // never exhaustive, by design
        assertThat(report.counts()).containsEntry("resolved_employer_url", 1)
                .containsEntry("skipped_no_employer_url", 1).containsEntry("scan_offset", 2);
        var captor = ArgumentCaptor.forClass(JobDiscoveryService.IngestJobCommand.class);
        verify(ingestion).ingestJob(captor.capture());
        assertThat(captor.getValue().applicationUrl()).isEqualTo("https://boards.greenhouse.io/doctolib/jobs/123");
        assertThat(captor.getValue().canonicalUrl()).startsWith("https://www.arbeitnow.com/jobs/companies/doctolib/");
    }

    @Test
    void aClosedPostingClosesItsObservationInsteadOfBeingIngested() {
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(ListingEntry.complete(NormalizedJob.builder("gone", "Old").description("d")
                .active(false).build())), 1, null);
        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL);
        assertThat(report.counts()).containsEntry("closed", 1);
        verify(ingestion, never()).ingestJob(any());
        verify(db).update(contains("source_status = 'CLOSED'"), eq(SOURCE), eq("gone"));
    }

    /**
     * One employer refusing Robin's request (HTTP 403 on its own careers site) must not stop the run from
     * verifying the next aggregator listing. Before the fix the refusal ended every remaining detail check.
     */
    @Test
    void oneEmployerSiteRefusingTheCheckDoesNotStopTheNextListingsVerification() {
        service.setRateLimiterSleeper(ms -> { }); // Arbeitnow checks are paced; this test need not wait for it
        BoardAdapter arbeitnow = registry.adapter(PlatformKind.ARBEITNOW).orElseThrow();
        http.sequence("GET", "api/job-board-api",
                        json(fixture("arbeitnow-page1.json")),
                        json(fixture("arbeitnow-empty.json")))
                .on("GET", "doctolib/technical-onboarding",
                        html("<a data-apply-button href='https://careers.doctolib.example/jobs/1'>Apply</a>"))
                .on("GET", "careers.doctolib.example/jobs/1", status(403))
                .on("GET", "trusted-shops-se-de/remote-cloud-engineer",
                        html("<a data-apply-button href='https://boards.greenhouse.io/trustedshops/jobs/9'>Apply</a>"))
                .on("GET", "boards.greenhouse.io/trustedshops/jobs/9",
                        html("<title>Trusted Shops SE (DE)</title><h1>Cloud Engineer (f/m/d)</h1>"));

        var report = service.run(SOURCE, arbeitnow, "jobs", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.counts()).containsEntry("destination_unreachable", 1)
                .containsEntry("resolved_employer_url", 1).containsEntry("detail_failures", 0);
        var captor = ArgumentCaptor.forClass(JobDiscoveryService.IngestJobCommand.class);
        verify(ingestion).ingestJob(captor.capture());
        assertThat(captor.getValue().applicationUrl()).isEqualTo("https://boards.greenhouse.io/trustedshops/jobs/9");
        assertThat(captor.getValue().canonicalUrl()).contains("arbeitnow.com/jobs/companies/trusted-shops-se-de/");
        assertThat(http.requests).noneMatch(r -> r.uri().toString().contains("agency-morgentau"));
    }

    private long requestsTo(String host) {
        return http.requests.stream().filter(r -> host.equals(r.uri().getHost())).count();
    }

    /**
     * Arbeitnow refuses the whole site with HTTP 429 once a client goes too fast (live 2026-12-01). A check its
     * allowance cannot take before the run's deadline is deferred to the next run, never sent and never a timeout.
     */
    @Test
    void aCheckTheSitesAllowanceCannotTakeBeforeTheDeadlineIsDeferredNotSent() {
        service.setRateLimiterSleeper(ms -> { });
        service.getRateLimiter().configureWindow("arbeitnow.com", 4, Duration.ofMinutes(1));
        BoardAdapter arbeitnow = registry.adapter(PlatformKind.ARBEITNOW).orElseThrow();
        http.sequence("GET", "api/job-board-api",
                        json(fixture("arbeitnow-page1.json")),
                        json(fixture("arbeitnow-empty.json")))
                .on("GET", "doctolib/technical-onboarding",
                        html("<a data-apply-button href='https://careers.doctolib.example/jobs/1'>Apply</a>"))
                .on("GET", "careers.doctolib.example/jobs/1", status(403));

        var report = service.run(SOURCE, arbeitnow, "jobs", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, null, 30_000L);

        assertThat(report.ok()).as(report.failureCategory() + " " + report.failureDetail()).isTrue();
        assertThat(report.counts()).containsEntry("listed", 3).containsEntry("destination_unreachable", 1)
                .containsEntry("deferred", 2).containsEntry("deferred_site_limit", 2)
                .containsEntry("detail_failures", 0)
                .as("the next run starts at the first listing left unchecked").containsEntry("scan_offset", 1);
        assertThat(requestsTo("www.arbeitnow.com")).as("two listing pages and one job page").isEqualTo(3);
        assertThat(http.requests).noneMatch(r -> r.uri().toString().contains("trusted-shops"));
        verify(ingestion, never()).ingestJob(any());
    }

    /** The live failure, replayed: the run right after one that used Arbeitnow's allowance waits instead of being refused. */
    @Test
    void theRunAfterOneThatUsedTheSitesAllowanceWaitsForItInsteadOfBeingRefused() {
        AtomicLong clock = new AtomicLong();
        List<Integer> requestsSentWhenWaiting = new ArrayList<>();
        List<Long> waits = new ArrayList<>();
        service.configureDomainRateLimit("arbeitnow.com", 100.0, 100); // isolate the allowance from the check pace
        service.getRateLimiter().configureWindow("arbeitnow.com", 2, Duration.ofMinutes(1), clock::get);
        service.setRateLimiterSleeper(ms -> {
            waits.add(ms);
            requestsSentWhenWaiting.add(http.requests.size());
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms));
        });
        BoardAdapter arbeitnow = registry.adapter(PlatformKind.ARBEITNOW).orElseThrow();
        http.sequence("GET", "api/job-board-api",
                json(fixture("arbeitnow-page1.json")), json(fixture("arbeitnow-empty.json")),
                json(fixture("arbeitnow-page1.json")), json(fixture("arbeitnow-empty.json")));

        var first = service.run(SOURCE, arbeitnow, "jobs", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, null, 65_000L);
        var second = service.run(SOURCE, arbeitnow, "jobs", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, null, 65_000L);

        assertThat(first.ok()).isTrue();
        assertThat(first.counts()).containsEntry("deferred_site_limit", 3)
                .as("listings were found but none was checked: deferred, not an empty listing")
                .containsEntry("verification_outcome", "DEFERRED").containsEntry("sample_size", 0);
        assertThat(second.ok()).as(second.failureCategory() + " " + second.failureDetail()).isTrue();
        assertThat(waits).singleElement().satisfies(ms -> assertThat(ms).isGreaterThanOrEqualTo(60_000L));
        assertThat(requestsSentWhenWaiting).as("the second listing waited before its first request was sent")
                .containsExactly(2);
        assertThat(requestsTo("www.arbeitnow.com")).isEqualTo(4);
    }

    /**
     * Each Arbeitnow check waits for its token (one every 2.5 s). When the next one could not finish before the
     * run's deadline, the rest are deferred and the run still succeeds, so a search plan keeps what it found.
     */
    @Test
    void arbeitnowChecksArePacedAndThoseThatCannotFinishInTimeAreDeferredNotTimedOut() {
        List<Long> waits = new ArrayList<>();
        BoardDiscoveryService paced = new BoardDiscoveryService(db, ingestion, registry, kind -> http.client(), 50, 5, 3, 10);
        paced.setRateLimiterSleeper(waits::add);
        BoardAdapter arbeitnow = registry.adapter(PlatformKind.ARBEITNOW).orElseThrow();
        http.sequence("GET", "api/job-board-api", json(fixture("arbeitnow-page1.json")), json(fixture("arbeitnow-empty.json")))
                .on("GET", "doctolib/technical-onboarding", html("<p>Apply on our partner site</p>"))
                .on("GET", "trusted-shops-se-de/remote-cloud-engineer", html("<p>Apply on our partner site</p>"));

        // 8 s run: a check may start only while it can finish 2 s (a quarter of the run) before the deadline.
        var report = paced.run(SOURCE, arbeitnow, "jobs", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, null, 8_000L);

        assertThat(report.ok()).as(report.failureCategory() + " " + report.failureDetail()).isTrue();
        assertThat(waits).hasSize(2);
        assertThat(waits.get(0)).as("first check waits for its token").isBetween(2_000L, 2_500L);
        assertThat(waits.get(1)).as("second check waits one more interval").isBetween(4_500L, 5_000L);
        assertThat(report.counts()).containsEntry("skipped_no_employer_url", 2).containsEntry("deferred", 1)
                .containsEntry("deferred_site_limit", 1).containsEntry("detail_failures", 0)
                .containsEntry("scan_offset", 2);
        assertThat(http.requests).noneMatch(r -> r.uri().toString().contains("agency-morgentau"));
    }

    @Test
    void aBadBoardIdentifierIsAConfigurationFailure() {
        Scripted a = new Scripted();
        var report = service.run(SOURCE, a, "bad", null, BoardDiscoveryService.Mode.MANUAL);
        assertThat(report.failureCategory()).isEqualTo("CONFIGURATION");
        assertThat(report.failureDetail()).contains("not valid");
    }

    @Test
    void anAdapterBugIsRecordedNotPropagated() {
        Scripted a = new Scripted();
        a.listFailure = new IllegalStateException("bug");
        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL);
        assertThat(report.failureCategory()).isEqualTo("MALFORMED_RESPONSE");
        verify(db).update(contains("failure_streak = failure_streak + 1"), anyString(), anyString(), any(), eq(SOURCE));
    }

    @Test
    void disabledUnknownNonBoardAndUnsupportedSourcesAreRefusedWithoutStateChanges() {
        sourceRow("GEM", "gem", false, "DISCOVERY_ONLY");
        assertThatThrownBy(() -> service.run(SOURCE, BoardDiscoveryService.Mode.MANUAL))
                .isInstanceOf(BoardDiscoveryService.RunRefused.class).hasMessageContaining("disabled");
        sourceRow("GEM", "gem", true, "DISABLED");
        assertThatThrownBy(() -> service.run(SOURCE, BoardDiscoveryService.Mode.MANUAL)).hasMessageContaining("disabled");
        sourceRow("SEARCH_API", "x", true, "DISCOVERY_ONLY");
        assertThatThrownBy(() -> service.run(SOURCE, BoardDiscoveryService.Mode.MANUAL)).hasMessageContaining("url is required");
        sourceRow("BRASSRING", "25526/5032", true, "DISCOVERY_ONLY");
        assertThatThrownBy(() -> service.run(SOURCE, BoardDiscoveryService.Mode.MANUAL)).hasMessageContaining("blocked");
        when(db.queryForList(contains("from job_sources s left join companies"), eq(SOURCE))).thenReturn(List.of());
        assertThatThrownBy(() -> service.run(SOURCE, BoardDiscoveryService.Mode.MANUAL))
                .isInstanceOfSatisfying(BoardDiscoveryService.RunRefused.class, r -> assertThat(r.notFound()).isTrue());
        verify(db, never()).update(contains("update job_sources"), any(Object[].class));
    }

    @Test
    void aRealAdapterRunsEndToEndThroughTheRegistry() {
        sourceRow("GEM", "gem", true, "DISCOVERY_ONLY");
        http.on("GET", "api.gem.com", json(fixture("gem-posts.json")));
        var report = service.run(SOURCE, BoardDiscoveryService.Mode.MANUAL);
        assertThat(report.kind()).isEqualTo("GEM");
        assertThat(report.counts()).containsEntry("listed", 2).containsEntry("created", 2).containsEntry("requests", 1);
        assertThat(report.complete()).isTrue();
    }

    @Test
    void healthCheckModeUsesASmallDetailBudget() {
        sourceRow("RIPPLING", "rippling", true, "DISCOVERY_ONLY");
        http.on("GET", "/jobs/", json(fixture("rippling-detail.json"))).on("GET", "/rippling/jobs", json(fixture("rippling-list.json")));
        var report = service.run(SOURCE, BoardDiscoveryService.Mode.HEALTH_CHECK);
        // Three new postings, health-check detail budget min(5, configured 2) — the configured cap here is 2.
        assertThat(report.counts().get("created")).isEqualTo(2);
        assertThat(report.counts().get("deferred")).isEqualTo(1);
    }

    @Test
    void maxResultsCeilingHaltsIngestionAndSkipsMarkUnlisted() {
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(full("1"), full("2"), full("3"), full("4")), 1, null);
        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 2, 45000L);

        // Only 2 of the 4 entries were ingested
        assertThat(report.counts().get("created")).isEqualTo(2);
        assertThat(report.ingested()).hasSize(2);
        assertThat(report.complete()).isFalse();

        // Safe deletion guard: markUnlisted must NEVER be called when run was truncated by budget
        verify(db, never()).update(contains("update job_source_observations set source_status = 'MISSING'"), any(Object[].class));
    }

    @Test
    void timeoutCeilingHaltsExecutionAndRecordsFailureCategoryTimeout() {
        Scripted a = new Scripted();
        a.listDelayMs = 20; // Deterministically exceeds 5ms timeout
        a.listing = ListingResult.complete(List.of(full("1"), full("2"), full("3")), 1, null);

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 10, 5L);

        assertThat(report.complete()).isFalse();
        assertThat(report.failureCategory()).isEqualTo("TIMEOUT");

        // Safe deletion guard: markUnlisted must NEVER be called on timeout
        verify(db, never()).update(contains("update job_source_observations set source_status = 'MISSING'"), any(Object[].class));
    }

    @Test
    void existingKnownJobsAreTouchedWithoutConsumingIngestionBudget() {
        Scripted a = new Scripted();
        // Entry 1 and 2 need detail (partial)
        a.listing = ListingResult.complete(List.of(partial("known-1"), partial("new-2")), 1, null);

        // Mark known-1 as already seen
        when(db.queryForList(contains("from job_source_observations"), eq(SOURCE)))
                .thenReturn(List.of(Map.of("external_job_id", "known-1")));

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 1, 45000L);

        // known-1 was touched (unchanged)
        assertThat(report.counts().get("unchanged")).isEqualTo(1);
        // new-2 was fetched and created (1 ingested, meeting maxResults = 1)
        assertThat(report.counts().get("created")).isEqualTo(1);
        assertThat(report.ingested()).hasSize(1);
        assertThat(a.detailed).containsExactly("new-2");
    }

    @Test
    void theRecordedRunMetadataCarriesCountsAndNoSecrets() {
        Scripted a = new Scripted();
        a.listing = ListingResult.partial(List.of(), 0, FailureCategory.ACCESS_DENIED, "HTTP 403", null);
        service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL);
        ArgumentCaptor<String> lastRun = ArgumentCaptor.forClass(String.class);
        verify(db).update(contains("last_run = ?::jsonb"), lastRun.capture(), anyString(), any(), eq(SOURCE));
        assertThat(lastRun.getValue()).contains("\"failure_category\":\"ACCESS_DENIED\"", "\"duration_ms\"", "\"mode\":\"MANUAL\"")
                .doesNotContainIgnoringCase("token").doesNotContainIgnoringCase("password");
    }

    @Test
    void completeFeedWithTenKnownJobsDoesNotStarveFiveNewJobsLaterInFeed() {
        Scripted a = new Scripted();
        List<ListingEntry> entries = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            entries.add(full("known-" + i));
        }
        for (int i = 1; i <= 5; i++) {
            entries.add(full("new-" + i));
        }
        a.listing = ListingResult.complete(entries, 1, null);

        // Mock ingestion: "known-" jobs return TOUCHED, "new-" jobs return INSERTED
        when(ingestion.ingestJob(any())).thenAnswer(inv -> {
            JobDiscoveryService.IngestJobCommand cmd = inv.getArgument(0);
            if (cmd.externalId().startsWith("known-")) {
                return new JobDiscoveryService.IngestResult(UUID.randomUUID(), "TOUCHED", "d", "h");
            } else {
                return new JobDiscoveryService.IngestResult(UUID.randomUUID(), "INSERTED", "d", "h");
            }
        });

        // maxResults = 5
        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 5, 45000L);

        // All 10 known jobs touched without consuming budget
        assertThat(report.counts().get("unchanged")).isEqualTo(10);
        // All 5 new jobs discovered and created
        assertThat(report.counts().get("created")).isEqualTo(5);
        assertThat(report.counts().get("result_count")).isEqualTo(5);
        assertThat(report.complete()).isTrue();
    }

    @Test
    void existingJobWithChangedContentIsUpdatedAndConsumesBudget() {
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(full("job-1"), full("job-2")), 1, null);

        when(ingestion.ingestJob(any())).thenAnswer(inv -> {
            JobDiscoveryService.IngestJobCommand cmd = inv.getArgument(0);
            if ("job-1".equals(cmd.externalId())) {
                return new JobDiscoveryService.IngestResult(UUID.randomUUID(), "UPDATED", "d", "h");
            } else {
                return new JobDiscoveryService.IngestResult(UUID.randomUUID(), "INSERTED", "d", "h");
            }
        });

        // maxResults = 1 -> job-1 (UPDATED) consumes the single result budget, halting before job-2
        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 1, 45000L);

        assertThat(report.counts().get("updated")).isEqualTo(1);
        assertThat(report.counts().get("created")).isEqualTo(0); // job-2 was not ingested
        assertThat(report.counts().get("result_count")).isEqualTo(1);
        assertThat(report.complete()).isFalse(); // truncated by budget
        verify(db, never()).update(contains("update job_source_observations set source_status = 'MISSING'"), any(Object[].class));
    }

    @Test
    void detailResponseArrivingAfterDeadlineDoesNotPerformIngestionWrite() {
        when(db.queryForList(contains("from job_source_observations"), eq(SOURCE))).thenReturn(List.of());

        // Custom adapter that delays in detail() to push past deadline
        BoardAdapter lateAdapter = new BoardAdapter() {
            @Override public PlatformKind kind() { return PlatformKind.GEM; }
            @Override public Optional<BoardRef> recognize(URI url) { return Optional.empty(); }
            @Override public BoardRef parseIdentifier(String id) { return new BoardRef(kind(), id, Map.of()); }
            @Override public ListingResult list(BoardRef b, CrawlContext ctx) {
                return ListingResult.complete(List.of(partial("late-job")), 1, null);
            }
            @Override public NormalizedJob detail(BoardRef b, ListingEntry e, CrawlContext ctx) {
                try { Thread.sleep(25); } catch (InterruptedException ignored) {}
                return NormalizedJob.builder(e.externalId(), "Role").description("d")
                        .applicationUrl("https://example.com/app").build();
            }
        };

        var report = service.run(SOURCE, lateAdapter, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 10, 10L);

        assertThat(report.complete()).isFalse();
        assertThat(report.failureCategory()).isEqualTo("TIMEOUT");
        // Ingestion write was NOT performed because detail completed after deadline
        verify(ingestion, never()).ingestJob(any());
        verify(db, never()).update(contains("update job_source_observations set source_status = 'MISSING'"), any(Object[].class));
    }

    @Test
    void repeatRunsRotateScanOffsetBeyondMaxEntriesToProcessPreventingStarvation() {
        // Feed of 2,500 entries:
        // Entries 0..1999 are already known
        // Entries 2000..2499 are new postings beyond maxEntriesToProcess (2,000)
        List<Map<String, Object>> knownList = new ArrayList<>();
        List<BoardAdapter.ListingEntry> entries = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            String id = "known-" + i;
            knownList.add(Map.of("external_job_id", id));
            entries.add(partial(id));
        }
        for (int i = 2000; i < 2500; i++) {
            entries.add(full("new-" + i));
        }

        when(db.queryForList(contains("from job_source_observations"), eq(SOURCE))).thenReturn(knownList);

        java.util.concurrent.atomic.AtomicReference<String> persistedOffset =
                new java.util.concurrent.atomic.AtomicReference<>("0");
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                .thenAnswer(inv -> List.of(Map.of("default_offset", persistedOffset.get())));
        when(db.update(contains("update job_sources set"), any(Object[].class)))
                .thenAnswer(inv -> {
                    Object[] args = extractVarargs(inv);
                    if (args.length > 0 && args[0] != null) {
                        try {
                            com.fasterxml.jackson.databind.JsonNode root =
                                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(String.valueOf(args[0]));
                            if (root.has("scan_offset")) {
                                persistedOffset.set(root.get("scan_offset").asText());
                            }
                        } catch (Exception ignored) {}
                    }
                    return 1;
                });

        Scripted a = new Scripted();
        a.listing = ListingResult.complete(entries, 1, null);

        // Run 1: maxResults = 50 -> maxEntriesToProcess = max(50 * 20, 2000) = 2000
        // Inspects entries 0..1999 (all known), halts at cap 2000, finds 0 new results
        var report1 = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 50, 60000L);

        assertThat(report1.counts().get("unchanged")).isEqualTo(2000);
        assertThat(report1.counts().get("created")).isEqualTo(0);
        assertThat(report1.counts().get("scan_offset")).isEqualTo(2000);
        assertThat(report1.complete()).isFalse(); // truncated by maxEntriesToProcess cap

        // Run 2: Exact same source and feed.
        // Thanks to persistent scan offset (2000), Run 2 starts inspection at index 2000!
        // Discovers new postings 2000..2049, consuming maxResults budget (50).
        var report2 = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 50, 60000L);

        assertThat(report2.counts().get("created")).isEqualTo(50);
        assertThat(report2.counts().get("scan_offset")).isEqualTo(2050);
        // Proves later postings beyond maxEntriesToProcess are NOT starved across repeat runs
    }

    @Test
    void persistentScanOffsetSurvivesDatabaseReloadViaLastRunJson() {
        // Mock DB returning persisted scan_offset = 2000 from job_sources.last_run
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                .thenReturn(List.of(Map.of("default_offset", "2000")));

        List<BoardAdapter.ListingEntry> entries = new ArrayList<>();
        for (int i = 0; i < 2500; i++) {
            entries.add(partial("job-" + i));
        }
        when(db.queryForList(contains("from job_source_observations"), eq(SOURCE))).thenReturn(List.of());

        Scripted a = new Scripted();
        a.listing = ListingResult.complete(entries, 1, null);

        // Fresh service instance simulates server restart
        BoardDiscoveryService freshInstance = new BoardDiscoveryService(
                db, ingestion, registry, kind -> http.client(), 50, 2, 3, 10);

        var report = freshInstance.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 2, 60000L);

        // Starts at offset 2000 and ingests job-2000 and job-2001
        assertThat(a.detailed).containsExactly("job-2000", "job-2001");
        assertThat(report.counts().get("created")).isEqualTo(2);
        assertThat(report.counts().get("scan_offset")).isEqualTo(2002);
    }

    private static Object[] extractVarargs(org.mockito.invocation.InvocationOnMock inv) {
        Object[] all = inv.getArguments();
        if (all.length == 2 && all[1] instanceof Object[] varargs) {
            return varargs;
        }
        Object[] varargs = new Object[all.length - 1];
        System.arraycopy(all, 1, varargs, 0, varargs.length);
        return varargs;
    }

    @Test
    @SuppressWarnings("unchecked")
    void alternatingSearchPlansPersistIndependentScanOffsetsAcrossRestarts() throws Exception {
        UUID planA = UUID.randomUUID();
        UUID tokenA = UUID.randomUUID();
        UUID planB = UUID.randomUUID();
        UUID tokenB = UUID.randomUUID();

        com.personal.jobagent.discovery.plan.SearchPlanRepository searchPlanRepo =
                mock(com.personal.jobagent.discovery.plan.SearchPlanRepository.class);
        when(searchPlanRepo.isLeaseOwner(any(), any())).thenReturn(true);
        service.setSearchPlanRepository(searchPlanRepo);

        List<BoardAdapter.ListingEntry> entries = new ArrayList<>();
        for (int i = 0; i < 2500; i++) {
            entries.add(full("job-" + i));
        }
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(entries, 1, null);
        when(db.queryForList(contains("from job_source_observations"), eq(SOURCE))).thenReturn(List.of());

        // Simulated persistent database column job_sources.last_run JSON
        java.util.concurrent.atomic.AtomicReference<String> simulatedLastRun =
                new java.util.concurrent.atomic.AtomicReference<>("{}");
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        // Simulate PostgreSQL atomic JSONB update for job_sources:
        when(db.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            Object[] args = extractVarargs(inv);
            if (sql.contains("jsonb_set") && sql.contains("plan_offsets")) {
                String planId = String.valueOf(args[0]);
                Integer offset = Integer.valueOf(String.valueOf(args[1]));
                Map<String, Object> currentLastRun = mapper.readValue(simulatedLastRun.get(), Map.class);
                Map<String, Object> planOffsets = (Map<String, Object>) currentLastRun.getOrDefault("plan_offsets", new java.util.HashMap<>());
                planOffsets.put(planId, offset);
                currentLastRun.put("plan_offsets", planOffsets);
                simulatedLastRun.set(mapper.writeValueAsString(currentLastRun));
            } else if (sql.contains("update job_sources set")) {
                String lastRunJson = String.valueOf(args[0]);
                Map<String, Object> currentLastRun = mapper.readValue(simulatedLastRun.get(), Map.class);
                Map<String, Object> newLastRun = mapper.readValue(lastRunJson, Map.class);
                if (currentLastRun.containsKey("plan_offsets")) {
                    newLastRun.put("plan_offsets", currentLastRun.get("plan_offsets"));
                }
                simulatedLastRun.set(mapper.writeValueAsString(newLastRun));
            }
            return 1;
        });

        // Simulate PostgreSQL reading per-plan offset from last_run->'plan_offsets'->>?
        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class))).thenAnswer(inv -> {
            Object[] args = extractVarargs(inv);
            String planId = String.valueOf(args[0]);
            Map<String, Object> current = mapper.readValue(simulatedLastRun.get(), Map.class);
            Map<String, Object> planOffsets = (Map<String, Object>) current.get("plan_offsets");
            if (planOffsets != null && planOffsets.containsKey(planId)) {
                return List.of(Map.of("plan_offset", String.valueOf(planOffsets.get(planId))));
            }
            return List.of(new java.util.HashMap<String, Object>());
        });

        // Run 1: Plan A scans 2 jobs (starts at 0 -> saves offset 2)
        var reportA1 = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planA, tokenA, 2, 60000L);
        assertThat(reportA1.counts().get("scan_offset")).isEqualTo(2);

        // Run 2: Plan B scans 3 jobs (starts at 0 -> saves offset 3)
        var reportB1 = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planB, tokenB, 3, 60000L);
        assertThat(reportB1.counts().get("scan_offset")).isEqualTo(3);

        // SIMULATE APPLICATION RESTART:
        // A fresh service instance has completely empty in-memory scanOffsets cache.
        BoardDiscoveryService freshInstance = new BoardDiscoveryService(
                db, ingestion, registry, kind -> http.client(), 50, 2, 3, 10);
        freshInstance.setSearchPlanRepository(searchPlanRepo);

        // Run 3: Plan A runs again on fresh instance.
        // It must NOT be overwritten by Plan B's offset (3)!
        // It must resume at its own saved offset (2) and scan 2 jobs (offset becomes 4).
        a.detailed.clear();
        var reportA2 = freshInstance.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planA, tokenA, 2, 60000L);
        assertThat(reportA2.counts().get("scan_offset")).isEqualTo(4);

        // Run 4: Plan B runs again on fresh instance.
        // It must resume at its own saved offset (3) and scan 2 jobs (offset becomes 5).
        a.detailed.clear();
        var reportB2 = freshInstance.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planB, tokenB, 2, 60000L);
        assertThat(reportB2.counts().get("scan_offset")).isEqualTo(5);
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentPlanOffsetUpdatesAgainstSameSourceDoNotRace() throws Exception {
        int threadCount = 8;
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(threadCount);
        java.util.concurrent.CountDownLatch readyLatch = new java.util.concurrent.CountDownLatch(threadCount);
        java.util.concurrent.CountDownLatch startLatch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> simulatedLastRun =
                new java.util.concurrent.atomic.AtomicReference<>("{}");
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        com.personal.jobagent.discovery.plan.SearchPlanRepository searchPlanRepo =
                mock(com.personal.jobagent.discovery.plan.SearchPlanRepository.class);
        when(searchPlanRepo.isLeaseOwner(any(), any())).thenReturn(true);
        service.setSearchPlanRepository(searchPlanRepo);

        when(db.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            synchronized (simulatedLastRun) {
                String sql = inv.getArgument(0, String.class);
                Object[] args = extractVarargs(inv);
                if (sql.contains("jsonb_set") && sql.contains("plan_offsets")) {
                    String planId = String.valueOf(args[0]);
                    Integer offset = Integer.valueOf(String.valueOf(args[1]));
                    Map<String, Object> currentLastRun = mapper.readValue(simulatedLastRun.get(), Map.class);
                    Map<String, Object> planOffsets = (Map<String, Object>) currentLastRun.getOrDefault("plan_offsets", new java.util.HashMap<>());
                    planOffsets.put(planId, offset);
                    currentLastRun.put("plan_offsets", planOffsets);
                    simulatedLastRun.set(mapper.writeValueAsString(currentLastRun));
                } else if (sql.contains("update job_sources set")) {
                    String lastRunJson = String.valueOf(args[0]);
                    Map<String, Object> currentLastRun = mapper.readValue(simulatedLastRun.get(), Map.class);
                    Map<String, Object> newLastRun = mapper.readValue(lastRunJson, Map.class);
                    if (currentLastRun.containsKey("plan_offsets")) {
                        newLastRun.put("plan_offsets", currentLastRun.get("plan_offsets"));
                    }
                    simulatedLastRun.set(mapper.writeValueAsString(newLastRun));
                }
                return 1;
            }
        });

        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class))).thenAnswer(inv -> {
            synchronized (simulatedLastRun) {
                Object[] args = extractVarargs(inv);
                String planId = String.valueOf(args[0]);
                Map<String, Object> current = mapper.readValue(simulatedLastRun.get(), Map.class);
                Map<String, Object> planOffsets = (Map<String, Object>) current.get("plan_offsets");
                if (planOffsets != null && planOffsets.containsKey(planId)) {
                    return List.of(Map.of("plan_offset", String.valueOf(planOffsets.get(planId))));
                }
                return List.of(new java.util.HashMap<String, Object>());
            }
        });

        when(db.queryForList(contains("from job_source_observations"), eq(SOURCE))).thenReturn(List.of());

        List<BoardAdapter.ListingEntry> entries = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            entries.add(full("job-" + i));
        }
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(entries, 1, null);

        List<UUID> planIds = new ArrayList<>();
        List<UUID> ownerTokens = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            planIds.add(UUID.randomUUID());
            ownerTokens.add(UUID.randomUUID());
        }

        List<java.util.concurrent.Future<BoardDiscoveryService.SourceRunReport>> futures = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            final UUID planId = planIds.get(i);
            final UUID token = ownerTokens.get(i);
            futures.add(executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await();
                return service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                        Map.of(), planId, token, 2, 60000L);
            }));
        }

        readyLatch.await(5, java.util.concurrent.TimeUnit.SECONDS);
        startLatch.countDown();

        for (var future : futures) {
            BoardDiscoveryService.SourceRunReport report = future.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(report.ok()).isTrue();
            assertThat(report.counts().get("scan_offset")).isEqualTo(2);
        }

        executor.shutdown();
        assertThat(executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        // Verify that in simulated DB, all 8 plan offsets were durably recorded without being lost
        Map<String, Object> finalLastRun = mapper.readValue(simulatedLastRun.get(), Map.class);
        Map<String, Object> planOffsets = (Map<String, Object>) finalLastRun.get("plan_offsets");
        assertThat(planOffsets).hasSize(threadCount);
        for (UUID planId : planIds) {
            assertThat(planOffsets).containsKey(planId.toString());
            assertThat(planOffsets.get(planId.toString())).isEqualTo(2);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void crossInstanceOffsetConsistencyPicksUpPostgresAdvancementWithoutStaleCache() throws Exception {
        UUID planA = UUID.randomUUID();
        UUID tokenA = UUID.randomUUID();

        com.personal.jobagent.discovery.plan.SearchPlanRepository searchPlanRepo =
                mock(com.personal.jobagent.discovery.plan.SearchPlanRepository.class);
        when(searchPlanRepo.isLeaseOwner(any(), any())).thenReturn(true);

        java.util.concurrent.atomic.AtomicReference<String> simulatedLastRun =
                new java.util.concurrent.atomic.AtomicReference<>("{}");
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        when(db.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            Object[] args = extractVarargs(inv);
            if (sql.contains("jsonb_set") && sql.contains("plan_offsets")) {
                String planId = String.valueOf(args[0]);
                Integer offset = Integer.valueOf(String.valueOf(args[1]));
                Map<String, Object> currentLastRun = mapper.readValue(simulatedLastRun.get(), Map.class);
                Map<String, Object> planOffsets = (Map<String, Object>) currentLastRun.getOrDefault("plan_offsets", new java.util.HashMap<>());
                planOffsets.put(planId, offset);
                currentLastRun.put("plan_offsets", planOffsets);
                simulatedLastRun.set(mapper.writeValueAsString(currentLastRun));
            } else if (sql.contains("update job_sources set")) {
                String lastRunJson = String.valueOf(args[0]);
                Map<String, Object> currentLastRun = mapper.readValue(simulatedLastRun.get(), Map.class);
                Map<String, Object> newLastRun = mapper.readValue(lastRunJson, Map.class);
                if (currentLastRun.containsKey("plan_offsets")) {
                    newLastRun.put("plan_offsets", currentLastRun.get("plan_offsets"));
                }
                simulatedLastRun.set(mapper.writeValueAsString(newLastRun));
            }
            return 1;
        });

        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class))).thenAnswer(inv -> {
            Object[] args = extractVarargs(inv);
            String planId = String.valueOf(args[0]);
            Map<String, Object> current = mapper.readValue(simulatedLastRun.get(), Map.class);
            Map<String, Object> planOffsets = (Map<String, Object>) current.get("plan_offsets");
            if (planOffsets != null && planOffsets.containsKey(planId)) {
                return List.of(Map.of("plan_offset", String.valueOf(planOffsets.get(planId))));
            }
            // Row exists in job_sources, but plan_offsets has no entry for this plan yet
            return List.of(new java.util.HashMap<String, Object>());
        });

        when(db.queryForList(contains("from job_source_observations"), eq(SOURCE))).thenReturn(List.of());

        List<BoardAdapter.ListingEntry> entries = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            entries.add(full("job-" + i));
        }
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(entries, 1, null);

        // Instance A
        BoardDiscoveryService instanceA = new BoardDiscoveryService(
                db, ingestion, registry, kind -> http.client(), 50, 2, 3, 10);
        instanceA.setSearchPlanRepository(searchPlanRepo);

        // Instance B
        BoardDiscoveryService instanceB = new BoardDiscoveryService(
                db, ingestion, registry, kind -> http.client(), 50, 2, 3, 10);
        instanceB.setSearchPlanRepository(searchPlanRepo);

        // 1. Instance A reads offset (0), runs 2 jobs, and persists offset 2 to PostgreSQL.
        // Instance A now has 2 in its local memory cache.
        var reportA1 = instanceA.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planA, tokenA, 2, 60000L);
        assertThat(reportA1.counts().get("scan_offset")).isEqualTo(2);
        assertThat(instanceA.getPersistedScanOffset(SOURCE, planA)).isEqualTo(2);

        // 2. Instance B runs against the same plan and source.
        // Instance B queries PostgreSQL, reads offset 2, runs 3 jobs, and advances offset to 5 in PostgreSQL.
        var reportB1 = instanceB.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planA, tokenA, 3, 60000L);
        assertThat(reportB1.counts().get("scan_offset")).isEqualTo(5);
        assertThat(instanceB.getPersistedScanOffset(SOURCE, planA)).isEqualTo(5);

        // 3. Instance A executes AGAIN!
        // Instance A had 2 in its local cache.
        // PostgreSQL is the authoritative source: Instance A MUST NOT use stale cached 2!
        // Instance A queries PostgreSQL, reads 5, runs 2 jobs, and advances to offset 7 in PostgreSQL.
        var reportA2 = instanceA.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planA, tokenA, 2, 60000L);
        assertThat(reportA2.counts().get("scan_offset")).isEqualTo(7);
        assertThat(instanceA.getPersistedScanOffset(SOURCE, planA)).isEqualTo(7);

        // 4. Repeat after constructing fresh service instances
        BoardDiscoveryService instanceC = new BoardDiscoveryService(
                db, ingestion, registry, kind -> http.client(), 50, 2, 3, 10);
        instanceC.setSearchPlanRepository(searchPlanRepo);
        assertThat(instanceC.getPersistedScanOffset(SOURCE, planA)).isEqualTo(7);

        var reportC = instanceC.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planA, tokenA, 2, 60000L);
        assertThat(reportC.counts().get("scan_offset")).isEqualTo(9);

        BoardDiscoveryService instanceD = new BoardDiscoveryService(
                db, ingestion, registry, kind -> http.client(), 50, 2, 3, 10);
        instanceD.setSearchPlanRepository(searchPlanRepo);
        assertThat(instanceD.getPersistedScanOffset(SOURCE, planA)).isEqualTo(9);

        var reportD = instanceD.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planA, tokenA, 2, 60000L);
        assertThat(reportD.counts().get("scan_offset")).isEqualTo(11);
        assertThat(instanceD.getPersistedScanOffset(SOURCE, planA)).isEqualTo(11);
    }

    @Test
    void newlyCalculatedOffsetIsNotCachedIfPersistenceFails() {
        UUID planA = UUID.randomUUID();
        UUID tokenA = UUID.randomUUID();

        com.personal.jobagent.discovery.plan.SearchPlanRepository searchPlanRepo =
                mock(com.personal.jobagent.discovery.plan.SearchPlanRepository.class);
        when(searchPlanRepo.isLeaseOwner(any(), any())).thenReturn(true);
        service.setSearchPlanRepository(searchPlanRepo);

        when(db.queryForList(contains("from job_source_observations"), eq(SOURCE))).thenReturn(List.of());

        // Initial offset in DB is 0
        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class)))
                .thenReturn(List.of(new java.util.HashMap<String, Object>()));

        // Simulate database persistence failure
        when(db.update(contains("update job_sources set"), any(Object[].class)))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("Database disk full"));

        List<BoardAdapter.ListingEntry> entries = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            entries.add(full("job-" + i));
        }
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(entries, 1, null);

        // Execution fails during persistence
        org.junit.jupiter.api.Assertions.assertThrows(
                org.springframework.dao.DataIntegrityViolationException.class,
                () -> service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                        Map.of(), planA, tokenA, 2, 60000L));

        // Offset MUST NOT have been updated in local cache (verified via reflection on in-memory map)
        try {
            java.lang.reflect.Field field = BoardDiscoveryService.class.getDeclaredField("scanOffsets");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, ?> memoryMap = (Map<String, ?>) field.get(service);
            assertThat(memoryMap.get(planA + ":" + SOURCE)).isNotEqualTo(2);
            assertThat(memoryMap.get(planA + ":" + SOURCE)).isEqualTo(0);
        } catch (Exception e) {
            org.junit.jupiter.api.Assertions.fail(e);
        }
        assertThat(service.getPersistedScanOffset(SOURCE, planA)).isEqualTo(0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void databaseReadFailureFailsClosedWithoutUsingStaleCache() throws Exception {
        UUID planA = UUID.randomUUID();
        UUID tokenA = UUID.randomUUID();

        com.personal.jobagent.discovery.plan.SearchPlanRepository searchPlanRepo =
                mock(com.personal.jobagent.discovery.plan.SearchPlanRepository.class);
        when(searchPlanRepo.isLeaseOwner(any(), any())).thenReturn(true);

        java.util.concurrent.atomic.AtomicReference<String> simulatedLastRun =
                new java.util.concurrent.atomic.AtomicReference<>("{}");
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        java.util.concurrent.atomic.AtomicBoolean failDatabaseReads =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        when(db.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            Object[] args = extractVarargs(inv);
            if (sql.contains("jsonb_set") && sql.contains("plan_offsets")) {
                String planId = String.valueOf(args[0]);
                Integer offset = Integer.valueOf(String.valueOf(args[1]));
                Map<String, Object> currentLastRun = mapper.readValue(simulatedLastRun.get(), Map.class);
                Map<String, Object> planOffsets = (Map<String, Object>) currentLastRun.getOrDefault("plan_offsets", new java.util.HashMap<>());
                planOffsets.put(planId, offset);
                currentLastRun.put("plan_offsets", planOffsets);
                simulatedLastRun.set(mapper.writeValueAsString(currentLastRun));
            } else if (sql.contains("update job_sources set")) {
                String lastRunJson = String.valueOf(args[0]);
                Map<String, Object> currentLastRun = mapper.readValue(simulatedLastRun.get(), Map.class);
                Map<String, Object> newLastRun = mapper.readValue(lastRunJson, Map.class);
                if (currentLastRun.containsKey("plan_offsets")) {
                    newLastRun.put("plan_offsets", currentLastRun.get("plan_offsets"));
                }
                simulatedLastRun.set(mapper.writeValueAsString(newLastRun));
            }
            return 1;
        });

        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class))).thenAnswer(inv -> {
            if (failDatabaseReads.get()) {
                throw new org.springframework.jdbc.CannotGetJdbcConnectionException("PostgreSQL connection refused");
            }
            Object[] args = extractVarargs(inv);
            String planId = String.valueOf(args[0]);
            Map<String, Object> current = mapper.readValue(simulatedLastRun.get(), Map.class);
            Map<String, Object> planOffsets = (Map<String, Object>) current.get("plan_offsets");
            if (planOffsets != null && planOffsets.containsKey(planId)) {
                return List.of(Map.of("plan_offset", String.valueOf(planOffsets.get(planId))));
            }
            return List.of(new java.util.HashMap<String, Object>());
        });

        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE))).thenAnswer(inv -> {
            if (failDatabaseReads.get()) {
                throw new org.springframework.jdbc.CannotGetJdbcConnectionException("PostgreSQL connection refused");
            }
            return List.of(new java.util.HashMap<String, Object>());
        });

        when(db.queryForList(contains("from job_source_observations"), eq(SOURCE))).thenReturn(List.of());

        List<BoardAdapter.ListingEntry> entries = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            entries.add(full("job-" + i));
        }
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(entries, 1, null);

        // Instance A
        BoardDiscoveryService instanceA = new BoardDiscoveryService(
                db, ingestion, registry, kind -> http.client(), 50, 2, 3, 10);
        instanceA.setSearchPlanRepository(searchPlanRepo);

        // Instance B
        BoardDiscoveryService instanceB = new BoardDiscoveryService(
                db, ingestion, registry, kind -> http.client(), 50, 2, 3, 10);
        instanceB.setSearchPlanRepository(searchPlanRepo);

        // 1. Instance A reads offset (starts at 0), runs 2 jobs, and persists offset 2 to PostgreSQL.
        var reportA1 = instanceA.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planA, tokenA, 2, 60000L);
        assertThat(reportA1.counts().get("scan_offset")).isEqualTo(2);

        // 2. Instance A now has 2 cached locally in its in-memory scanOffsets map.
        // Reading it through getPersistedScanOffset returns 2 while DB is healthy.
        assertThat(instanceA.getPersistedScanOffset(SOURCE, planA)).isEqualTo(2);

        // 3. Instance B runs against the same plan and source, reads offset 2, runs 3 jobs,
        // and advances the persisted database offset to 5 in PostgreSQL.
        var reportB1 = instanceB.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planA, tokenA, 3, 60000L);
        assertThat(reportB1.counts().get("scan_offset")).isEqualTo(5);
        assertThat(instanceB.getPersistedScanOffset(SOURCE, planA)).isEqualTo(5);

        // Instance A still has stale offset 2 cached locally in memory!
        // Simulated PostgreSQL currently holds offset 5.

        // 4. PostgreSQL now fails with a connection exception on next read.
        failDatabaseReads.set(true);

        // 5, 6, 7. Instance A attempts another read of the scan offset:
        // Because PostgreSQL is authoritative, Instance A MUST query PostgreSQL.
        // When the query throws CannotGetJdbcConnectionException, it MUST NOT fall back
        // to its local cached offset of 2. It must fail closed and throw IllegalStateException!
        assertThatThrownBy(() -> instanceA.getPersistedScanOffset(SOURCE, planA))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("database query failure; failing closed")
                .hasCauseInstanceOf(org.springframework.jdbc.CannotGetJdbcConnectionException.class);

        // 8. Instance A attempts another execution:
        // run() must fail immediately when attempting to read the initial scan offset.
        org.mockito.Mockito.clearInvocations(ingestion);
        org.mockito.Mockito.clearInvocations(db);
        a.detailed.clear();

        assertThatThrownBy(() -> instanceA.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planA, tokenA, 2, 60000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("database query failure; failing closed")
                .hasCauseInstanceOf(org.springframework.jdbc.CannotGetJdbcConnectionException.class);

        // Verify that NO jobs were detailed or ingested, and NO database update/write occurred
        assertThat(a.detailed).isEmpty();
        verify(ingestion, never()).ingestJob(any());
        verify(ingestion, never()).ingestJob(any(), any(), any());
        verify(db, never()).update(anyString(), any(Object[].class));

        // Verify the persisted database state still holds offset 5 (unchanged, never overwritten)
        failDatabaseReads.set(false);
        assertThat(instanceB.getPersistedScanOffset(SOURCE, planA)).isEqualTo(5);

        // Also verify default offset (null searchPlanId) read failure fails closed
        failDatabaseReads.set(true);
        assertThatThrownBy(() -> instanceA.getPersistedScanOffset(SOURCE, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("database query failure; failing closed")
                .hasCauseInstanceOf(org.springframework.jdbc.CannotGetJdbcConnectionException.class);
    }

    @Test
    void missingSourceRowFailsExplicitlyWithoutReturningCachedOffsetOrIngesting() {
        UUID unknownSource = UUID.randomUUID();
        UUID planId = UUID.randomUUID();

        // Database returns empty list (source row does not exist in job_sources)
        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class)))
                .thenReturn(List.of());
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(unknownSource)))
                .thenReturn(List.of());

        assertThatThrownBy(() -> service.getPersistedScanOffset(unknownSource, planId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not exist in database; cannot determine authoritative scan offset (failing closed)");

        assertThatThrownBy(() -> service.getPersistedScanOffset(unknownSource, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not exist in database; cannot determine authoritative scan offset (failing closed)");

        // Also verify run() fails explicitly before any ingestion or detail calls
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(full("job-1")), 1, null);
        assertThatThrownBy(() -> service.run(unknownSource, a, "acme", null, BoardDiscoveryService.Mode.MANUAL, Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not exist in database");
        assertThat(a.detailed).isEmpty();
        verify(ingestion, never()).ingestJob(any());
    }

    @Test
    void malformedPersistedScanOffsetFailsClosed() {
        UUID planId = UUID.randomUUID();

        // 1. Malformed plan-specific offset
        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class)))
                .thenReturn(List.of(Map.of("plan_offset", "not-a-number")));

        assertThatThrownBy(() -> service.getPersistedScanOffset(SOURCE, planId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is not a valid integer (failing closed)")
                .hasCauseInstanceOf(NumberFormatException.class);

        // 2. Malformed default scan offset
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                .thenReturn(List.of(Map.of("default_offset", "corrupted-json-val")));

        assertThatThrownBy(() -> service.getPersistedScanOffset(SOURCE, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is not a valid integer (failing closed)")
                .hasCauseInstanceOf(NumberFormatException.class);

        // 3. Negative offset fails closed
        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class)))
                .thenReturn(List.of(Map.of("plan_offset", "-1")));

        assertThatThrownBy(() -> service.getPersistedScanOffset(SOURCE, planId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Negative persisted scan offset")
                .hasMessageContaining("is invalid (failing closed)");

        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                .thenReturn(List.of(Map.of("default_offset", "-5")));

        assertThatThrownBy(() -> service.getPersistedScanOffset(SOURCE, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Negative persisted scan offset")
                .hasMessageContaining("is invalid (failing closed)");
    }

    @Test
    void legacyOffsetKeyCompatibilityIsPreservedWhenNestedPlanOffsetsAbsent() {
        UUID planId = UUID.randomUUID();
        Map<String, Object> row = new java.util.HashMap<>();
        row.put("plan_offset", null);
        row.put("legacy_plan_offset", "42");

        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class)))
                .thenReturn(List.of(row));

        int offset = service.getPersistedScanOffset(SOURCE, planId);
        assertThat(offset).isEqualTo(42);
    }

    @Test
    void planOffsetTakesPrecedenceOverLegacyPlanOffset() {
        UUID planId = UUID.randomUUID();
        Map<String, Object> row = new java.util.HashMap<>();
        row.put("plan_offset", "10");
        row.put("legacy_plan_offset", "42");

        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class)))
                .thenReturn(List.of(row));

        int offset = service.getPersistedScanOffset(SOURCE, planId);
        assertThat(offset).isEqualTo(10);
    }

    @Test
    void nullSourceIdThrowsIllegalArgumentException() {
        assertThatThrownBy(() -> service.getPersistedScanOffset(null, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceId must not be null");
    }

    @Test
    void upstream500ListingFailurePreservesGlobalScanOffset() {
        Map<String, Object> sourceRow = new java.util.HashMap<>();
        sourceRow.put("default_offset", "42");
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                .thenReturn(List.of(sourceRow));

        Scripted a = new Scripted();
        a.listing = ListingResult.failed(FailureCategory.UPSTREAM_ERROR, "HTTP 500 Internal Server Error");

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);

        assertThat(report.ok()).isFalse();
        assertThat(report.counts().get("scan_offset")).isEqualTo(42);
        verify(db).update(contains("failure_streak = failure_streak + 1"), contains("\"scan_offset\":42"), anyString(), any(), eq(SOURCE));
    }

    @Test
    void upstreamRateLimitedListingFailurePreservesGlobalScanOffset() {
        Map<String, Object> sourceRow = new java.util.HashMap<>();
        sourceRow.put("default_offset", "15");
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                .thenReturn(List.of(sourceRow));

        Scripted a = new Scripted();
        a.listing = ListingResult.failed(FailureCategory.RATE_LIMITED, "HTTP 429 Too Many Requests");

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);

        assertThat(report.ok()).isFalse();
        assertThat(report.counts().get("scan_offset")).isEqualTo(15);
        verify(db).update(contains("failure_streak = failure_streak + 1"), contains("\"scan_offset\":15"), anyString(), any(), eq(SOURCE));
    }

    @Test
    void upstreamListingFailurePreservesPlanSpecificScanOffset() {
        UUID planId = UUID.randomUUID();
        UUID token = UUID.randomUUID();

        com.personal.jobagent.discovery.plan.SearchPlanRepository searchPlanRepo =
                mock(com.personal.jobagent.discovery.plan.SearchPlanRepository.class);
        when(searchPlanRepo.isLeaseOwner(planId, token)).thenReturn(true);
        service.setSearchPlanRepository(searchPlanRepo);

        Map<String, Object> planRow = new java.util.HashMap<>();
        planRow.put("plan_offset", "88");
        when(db.queryForList(contains("last_run->'plan_offsets'"), any(Object[].class)))
                .thenReturn(List.of(planRow));

        Scripted a = new Scripted();
        a.listing = ListingResult.failed(FailureCategory.UPSTREAM_ERROR, "HTTP 500");

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), planId, token, 10, 60000L);

        assertThat(report.ok()).isFalse();
        assertThat(report.counts().get("scan_offset")).isEqualTo(88);
        verify(db).update(contains("jsonb_set"), eq(planId.toString()), eq(88), eq(SOURCE));
    }

    @Test
    void successfulEmptyListingSetsScanOffsetToZero() {
        Map<String, Object> sourceRow = new java.util.HashMap<>();
        sourceRow.put("default_offset", "25");
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                .thenReturn(List.of(sourceRow));

        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(), 1, null);

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);

        assertThat(report.ok()).isTrue();
        assertThat(report.counts().get("scan_offset")).isEqualTo(0);
    }

    @Test
    void successfulListingAdvancesScanOffsetNormally() {
        Map<String, Object> sourceRow = new java.util.HashMap<>();
        sourceRow.put("default_offset", "2");
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                .thenReturn(List.of(sourceRow));

        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(full("1"), full("2"), full("3"), full("4"), full("5")), 1, null);

        // Process with maxResults = 2, so 2 entries are processed starting at offset 2 (entries 2 and 3)
        // nextOffset = (2 + 2) % 5 = 4
        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 2, 60000L);

        assertThat(report.ok()).isTrue();
        assertThat(report.counts().get("scan_offset")).isEqualTo(4);
    }

    // =========================================================================
    // Wave 3: Proactive, Adaptive Per-Domain Token Bucket Rate Limiting Tests
    // =========================================================================

    @Test
    void tokenBucketAllowsImmediateExecutionWithinBurstCapacity() {
        List<Long> sleeps = new ArrayList<>();
        service.setRateLimiterSleeper(sleeps::add);
        service.configureDomainRateLimit(PlatformKind.GEM, 5.0, 3);

        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(partial("1"), partial("2")), 1, null);

        var report = service.run(SOURCE, a, "acme", "Acme Ltd", BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.ok()).isTrue();
        assertThat(report.counts()).containsEntry("created", 2).containsEntry("listed", 2);
        assertThat(sleeps).isEmpty();
        verify(db).update(contains("source_status = 'MISSING'"), eq(SOURCE), any(java.sql.Timestamp.class));
    }

    @Test
    void tokenBucketEnforcesDelaysWhenBurstCapacityExhausted() {
        List<Long> sleeps = new ArrayList<>();
        service.setRateLimiterSleeper(sleeps::add);
        // The recording sleeper does not pass time, so time stands still for the bucket too: each wait is exactly
        // the deficit, independent of how long the JVM takes between requests under load.
        long frozen = System.nanoTime();
        service.setRateLimiterClock(() -> frozen);
        // 5 req/sec = 200ms spacing, burst capacity = 1
        service.configureDomainRateLimit(PlatformKind.GEM, 5.0, 1);

        Scripted a = new Scripted();
        // 1 listing + 2 details = 3 operations (fits within default maxDetails=2)
        // Op 1 (list): consumes burst token 1 -> no delay
        // Op 2 (detail 1): deficit 1.0 -> ~200ms delay
        // Op 3 (detail 2): deficit 1.0 -> ~200ms delay
        a.listing = ListingResult.complete(List.of(partial("1"), partial("2")), 1, null);

        var report = service.run(SOURCE, a, "acme", "Acme Ltd", BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.ok()).isTrue();
        assertThat(report.counts()).containsEntry("created", 2).containsEntry("listed", 2);
        assertThat(sleeps).hasSize(2);
        assertThat(sleeps.get(0)).isBetween(180L, 220L);
        assertThat(sleeps.get(1)).isBetween(380L, 420L);
    }

    @Test
    void tokenBucketSharesRateLimitsAcrossConcurrentSourcesForSameDomain() {
        List<Long> sleeps = new ArrayList<>();
        service.setRateLimiterSleeper(sleeps::add);
        // Greenhouse rate limit: 10 req/sec (100ms delay), burst = 2
        service.configureDomainRateLimit(PlatformKind.GREENHOUSE, 10.0, 2);
        // Ashby rate limit: 2 req/sec, burst = 4
        service.configureDomainRateLimit(PlatformKind.ASHBY, 2.0, 4);

        UUID sourceGreenhouse1 = UUID.randomUUID();
        UUID sourceGreenhouse2 = UUID.randomUUID();
        UUID sourceAshby = UUID.randomUUID();

        Scripted gh1 = new Scripted();
        gh1.kind = PlatformKind.GREENHOUSE;
        gh1.listing = ListingResult.complete(List.of(full("g1")), 1, null);
        service.run(sourceGreenhouse1, gh1, "org1", "Org 1", BoardDiscoveryService.Mode.MANUAL);
        assertThat(sleeps).isEmpty();

        Scripted gh2 = new Scripted();
        gh2.kind = PlatformKind.GREENHOUSE;
        gh2.listing = ListingResult.complete(List.of(full("g2")), 1, null);
        service.run(sourceGreenhouse2, gh2, "org2", "Org 2", BoardDiscoveryService.Mode.MANUAL);
        assertThat(sleeps).isEmpty();

        service.run(sourceGreenhouse1, gh1, "org1", "Org 1", BoardDiscoveryService.Mode.MANUAL);
        assertThat(sleeps).hasSize(1);
        assertThat(sleeps.get(0)).isGreaterThanOrEqualTo(80L).isLessThanOrEqualTo(110L);

        Scripted ashby = new Scripted();
        ashby.kind = PlatformKind.ASHBY;
        ashby.listing = ListingResult.complete(List.of(full("a1")), 1, null);
        sleeps.clear();
        service.run(sourceAshby, ashby, "ashby-org", "Ashby Org", BoardDiscoveryService.Mode.MANUAL);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void tokenBucketAdaptiveMultiplicativeDecreaseAndCooldownOnHttp429() {
        service.configureDomainRateLimit(PlatformKind.GEM, 10.0, 5);
        DomainRateLimiter.TokenBucket bucket = service.getRateLimiter().bucket(PlatformKind.GEM);
        assertThat(bucket.getCurrentRequestsPerSec()).isEqualTo(10.0);
        assertThat(bucket.getAvailableTokens()).isGreaterThanOrEqualTo(4.0);

        Scripted a = new Scripted();
        a.listing = ListingResult.failed(FailureCategory.RATE_LIMITED, "HTTP 429 Too Many Requests");

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);

        assertThat(report.ok()).isFalse();
        assertThat(report.failureCategory()).isEqualTo("RATE_LIMITED");

        assertThat(bucket.getCurrentRequestsPerSec()).isEqualTo(5.0);
        assertThat(bucket.getAvailableTokens()).isEqualTo(0.0);
        assertThat(bucket.isBackingOff()).isTrue();

        verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
        verify(db, never()).update(contains("set deleted_at = now()"), any(Object[].class));
    }

    @Test
    void tokenBucketAdaptiveAdditiveIncreaseOnConsecutiveSuccesses() {
        service.configureDomainRateLimit(PlatformKind.GEM, 10.0, 5);
        DomainRateLimiter.TokenBucket bucket = service.getRateLimiter().bucket(PlatformKind.GEM);

        service.getRateLimiter().onRateLimited(PlatformKind.GEM);
        assertThat(bucket.getCurrentRequestsPerSec()).isEqualTo(5.0);

        bucket.reset();
        bucket.configure(10.0, 5);
        service.getRateLimiter().onRateLimited(PlatformKind.GEM);
        assertThat(bucket.getCurrentRequestsPerSec()).isEqualTo(5.0);

        service.getRateLimiter().onSuccess(PlatformKind.GEM);
        service.getRateLimiter().onSuccess(PlatformKind.GEM);
        service.getRateLimiter().onSuccess(PlatformKind.GEM);

        assertThat(bucket.getCurrentRequestsPerSec()).isGreaterThan(5.0);
    }

    @Test
    void tokenBucketDeadlineEnforcementFailsClosedWithoutHangingAndProtectsSafeDeletion() {
        service.configureDomainRateLimit(PlatformKind.GEM, 0.1, 1);
        DomainRateLimiter.TokenBucket bucket = service.getRateLimiter().bucket(PlatformKind.GEM);
        bucket.reserve(0);

        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(full("1")), 1, null);

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, null, 50L);

        assertThat(report.ok()).isFalse();
        assertThat(report.failureCategory()).isEqualTo("TIMEOUT");

        verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
        verify(db, never()).update(contains("set deleted_at = now()"), any(Object[].class));
    }

    @Test
    void tokenBucketRateLimitingPreservesSafeDeletionGuardOnEmptyListing() {
        service.configureDomainRateLimit(PlatformKind.GEM, 5.0, 2);
        Scripted a = new Scripted();
        a.listing = ListingResult.complete(List.of(), 1, null);

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);

        assertThat(report.ok()).isTrue();
        assertThat(report.counts()).containsEntry("listed", 0);
        verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
        verify(db, never()).update(contains("set deleted_at = now()"), any(Object[].class));
    }

    @Test
    void tokenBucketRateLimitingPreservesCursorRetentionOnUpstreamFailure() {
        Map<String, Object> sourceRow = new java.util.HashMap<>();
        sourceRow.put("default_offset", "33");
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE)))
                .thenReturn(List.of(sourceRow));

        service.configureDomainRateLimit(PlatformKind.GEM, 5.0, 2);
        Scripted a = new Scripted();
        a.listing = ListingResult.failed(FailureCategory.RATE_LIMITED, "HTTP 429 Rate Limit Exceeded");

        var report = service.run(SOURCE, a, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);

        assertThat(report.ok()).isFalse();
        assertThat(report.counts().get("scan_offset")).isEqualTo(33);
        verify(db).update(contains("failure_streak = failure_streak + 1"), contains("\"scan_offset\":33"), anyString(), any(), eq(SOURCE));
    }

    // ---------------------------------------------------------------- bounded health check (Stage 2)

    /** A whole-board listing, as Greenhouse returns it: every posting complete, one response. */
    private static Scripted wholeBoard(int postings) {
        Scripted a = new Scripted();
        a.kind = PlatformKind.GREENHOUSE;
        List<ListingEntry> entries = new ArrayList<>();
        for (int i = 1; i <= postings; i++) entries.add(full(String.valueOf(i)));
        a.listing = ListingResult.complete(entries, 1, null);
        return a;
    }

    private List<String> ingestedExternalIds(int expectedCalls) {
        ArgumentCaptor<JobDiscoveryService.IngestJobCommand> commands =
                ArgumentCaptor.forClass(JobDiscoveryService.IngestJobCommand.class);
        verify(ingestion, times(expectedCalls)).ingestJob(commands.capture());
        return commands.getAllValues().stream().map(JobDiscoveryService.IngestJobCommand::externalId).toList();
    }

    private void persistedScanOffset(int offset) {
        Map<String, Object> row = new java.util.HashMap<>();
        row.put("default_offset", String.valueOf(offset));
        when(db.queryForList(contains("select last_run->>'scan_offset'"), eq(SOURCE))).thenReturn(List.of(row));
    }

    @Test
    void healthCheckProcessesAtMostFiveEntriesOfAWholeBoardListing() {
        var report = service.run(SOURCE, wholeBoard(12), "stripe", null, BoardDiscoveryService.Mode.HEALTH_CHECK);

        assertThat(ingestedExternalIds(5)).containsExactly("1", "2", "3", "4", "5");
        assertThat(report.ingested()).hasSize(5);
        assertThat(report.counts()).containsEntry("listed", 12).containsEntry("created", 5)
                .containsEntry("sample_cap", 5).containsEntry("reconciliation", "SKIPPED_SAMPLE");
        assertThat(report.complete()).as("a sample is never a complete run").isFalse();
        assertThat(report.ok()).isTrue();
    }

    @Test
    void healthCheckCapCountsInsertedUpdatedAndTouchedOutcomesAlike() {
        // maxResults counts only INSERTED and UPDATED; the sample cap must also stop TOUCHED postings, which emit
        // job.discovered too (JobDiscoveryService self-heal), so events stay bounded.
        when(ingestion.ingestJob(any())).thenReturn(
                new JobDiscoveryService.IngestResult(UUID.randomUUID(), "INSERTED", "d", "h"),
                new JobDiscoveryService.IngestResult(UUID.randomUUID(), "UPDATED", "d", "h"),
                new JobDiscoveryService.IngestResult(UUID.randomUUID(), "TOUCHED", "d", "h"));

        var report = service.run(SOURCE, wholeBoard(12), "stripe", null, BoardDiscoveryService.Mode.HEALTH_CHECK);

        assertThat(ingestedExternalIds(5)).hasSize(5);
        assertThat(report.counts()).containsEntry("created", 1).containsEntry("updated", 1).containsEntry("unchanged", 3);
    }

    @Test
    void healthCheckNeverReconcilesEvenWhenTheWholeListingFitsTheSample() {
        var report = service.run(SOURCE, wholeBoard(3), "stripe", null, BoardDiscoveryService.Mode.HEALTH_CHECK);

        assertThat(ingestedExternalIds(3)).containsExactly("1", "2", "3");
        assertThat(report.complete()).isTrue();
        assertThat(report.counts()).containsEntry("removed", 0).containsEntry("reconciliation", "SKIPPED_SAMPLE");
        verify(db, never()).update(contains("source_status = 'MISSING'"), any(Object[].class));
        verify(db, never()).update(contains("set deleted_at = now()"), any(Object[].class));
    }

    @Test
    void aConfiguredSampleCapIsHonoured() {
        service.setHealthCheckMaxEntries(2);

        service.run(SOURCE, wholeBoard(12), "stripe", null, BoardDiscoveryService.Mode.HEALTH_CHECK);

        assertThat(ingestedExternalIds(2)).containsExactly("1", "2");
    }

    @Test
    void repeatedHealthChecksSampleTheWindowAtTheCursorAndNeverMoveIt() {
        persistedScanOffset(7);

        var first = service.run(SOURCE, wholeBoard(12), "stripe", null, BoardDiscoveryService.Mode.HEALTH_CHECK);
        var second = service.run(SOURCE, wholeBoard(12), "stripe", null, BoardDiscoveryService.Mode.HEALTH_CHECK);

        // Both samples are entries 8..12 (cursor 7): nothing is skipped and the cursor is written back unchanged.
        assertThat(ingestedExternalIds(10)).containsExactly("8", "9", "10", "11", "12", "8", "9", "10", "11", "12");
        assertThat(first.counts()).containsEntry("scan_offset", 7);
        assertThat(second.counts()).containsEntry("scan_offset", 7);
        verify(db, times(2)).update(contains("last_success_at = now()"), contains("\"scan_offset\":7"), anyString(), eq(SOURCE));
    }

    @Test
    void aScheduledRunAfterAHealthCheckStillCoversTheWholeBoardAndReconciles() {
        persistedScanOffset(7);
        service.run(SOURCE, wholeBoard(12), "stripe", null, BoardDiscoveryService.Mode.HEALTH_CHECK);
        org.mockito.Mockito.clearInvocations(ingestion, db);

        var report = service.run(SOURCE, wholeBoard(12), "stripe", null, BoardDiscoveryService.Mode.SCHEDULED);

        // Every posting, starting at the cursor the health check left untouched, then full reconciliation.
        assertThat(ingestedExternalIds(12)).containsExactly("8", "9", "10", "11", "12", "1", "2", "3", "4", "5", "6", "7");
        assertThat(report.complete()).isTrue();
        assertThat(report.counts()).containsEntry("scan_offset", 7).containsEntry("reconciliation", "DONE")
                .containsEntry("processed", 12);
        verify(db).update(contains("source_status = 'MISSING'"), eq(SOURCE), any(java.sql.Timestamp.class));
        verify(db).update(contains("update jobs j set deleted_at = now()"), eq(SOURCE));
    }

    @Test
    void everyRunRecordsWhetherItReconciled() {
        // A complete manual run: every entry handled, then reconciled.
        Scripted full = new Scripted();
        full.listing = ListingResult.complete(List.of(full("1"), full("2")), 1, null);
        var manual = service.run(SOURCE, full, "acme", null, BoardDiscoveryService.Mode.MANUAL);
        assertThat(manual.complete()).isTrue();
        assertThat(manual.counts()).containsEntry("processed", 2).containsEntry("reconciliation", "DONE");

        // A manual run with a deferred entry (detail budget 2 of 3): the listing is complete, but nothing proves removal.
        Scripted deferring = new Scripted();
        deferring.listing = ListingResult.complete(List.of(partial("a"), partial("b"), partial("c")), 1, null);
        var deferred = service.run(SOURCE, deferring, "acme", null, BoardDiscoveryService.Mode.MANUAL);
        assertThat(deferred.complete()).isTrue();
        assertThat(deferred.counts()).containsEntry("deferred", 1).containsEntry("processed", 3)
                .containsEntry("reconciliation", "SKIPPED_INCOMPLETE");

        // A health check of a board that fits in the sample: complete, yet a sample that removed nothing.
        org.mockito.Mockito.clearInvocations(db);
        var smallSample = service.run(SOURCE, wholeBoard(3), "stripe", null, BoardDiscoveryService.Mode.HEALTH_CHECK);
        assertThat(smallSample.complete()).isTrue();
        assertThat(smallSample.counts()).containsEntry("processed", 3).containsEntry("reconciliation", "SKIPPED_SAMPLE");
        verify(db).update(contains("last_success_at = now()"), anyString(),
                contains("sampled 3 of 3; nothing removed"), eq(SOURCE));

        // A health check of a larger board: five handled of twelve listed.
        org.mockito.Mockito.clearInvocations(db);
        var bigSample = service.run(SOURCE, wholeBoard(12), "stripe", null, BoardDiscoveryService.Mode.HEALTH_CHECK);
        assertThat(bigSample.complete()).isFalse();
        assertThat(bigSample.counts()).containsEntry("processed", 5).containsEntry("listed", 12)
                .containsEntry("reconciliation", "SKIPPED_SAMPLE");
        verify(db).update(contains("last_success_at = now()"), anyString(),
                contains("sampled 5 of 12; nothing removed"), eq(SOURCE));

        // A run truncated by its results budget, and an empty complete listing.
        Scripted budgeted = new Scripted();
        budgeted.listing = ListingResult.complete(List.of(full("1"), full("2"), full("3"), full("4")), 1, null);
        var truncated = service.run(SOURCE, budgeted, "acme", null, BoardDiscoveryService.Mode.MANUAL,
                Map.of(), null, null, 2, 45000L);
        assertThat(truncated.counts()).containsEntry("processed", 2).containsEntry("reconciliation", "SKIPPED_TRUNCATED");
        Scripted empty = new Scripted();
        empty.listing = ListingResult.complete(List.of(), 1, null);
        var none = service.run(SOURCE, empty, "acme", null, BoardDiscoveryService.Mode.SCHEDULED);
        assertThat(none.counts()).containsEntry("processed", 0).containsEntry("reconciliation", "SKIPPED_EMPTY");

        // Only the health checks' detail mentions a sample.
        assertThat(manual.counts()).doesNotContainKey("sample_cap");
    }

    @Test
    void aManualRunIsNotSampledAndStillReconciles() {
        var report = service.run(SOURCE, wholeBoard(12), "stripe", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(ingestedExternalIds(12)).hasSize(12);
        assertThat(report.complete()).isTrue();
        assertThat(report.counts()).doesNotContainKey("sample_cap");
        verify(db).update(contains("source_status = 'MISSING'"), eq(SOURCE), any(java.sql.Timestamp.class));
        verify(db).update(contains("update jobs j set deleted_at = now()"), eq(SOURCE));
    }
}
