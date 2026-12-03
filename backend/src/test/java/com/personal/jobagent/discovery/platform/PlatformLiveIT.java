package com.personal.jobagent.discovery.platform;

import com.personal.jobagent.discovery.JobDiscoveryService;
import com.personal.jobagent.discovery.OurOwnWebScraper;
import com.personal.jobagent.discovery.ScraperProvider;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * LIVE checks against real public boards — separately labelled (tag "live")
 * and opt-in: {@code mvn verify -Dlive.discovery=true -Dit.test=PlatformLiveIT}.
 * Each case lists one page of a real tenant through the production
 * {@link SafeHttpClient} (SSRF guard, timeouts, budget) and, where the
 * platform needs it, fetches one detail page. A fixture test proves the
 * parser; only this test proves the endpoint is still there.
 *
 * <p>Tenants are the public boards used during Phase 8.2.5 validation. A
 * tenant that legitimately closes its board turns a case red; replace the
 * tenant rather than weakening the assertion.
 */
@Tag("live")
@EnabledIfSystemProperty(named = "live.discovery", matches = "true",
        disabledReason = "Live public-board checks run only with -Dlive.discovery=true")
class PlatformLiveIT {

    private final PlatformRegistry registry = new PlatformRegistry(3);

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "WORKDAY, nvidia.wd5/NVIDIAExternalCareerSite",
            "GREENHOUSE, stripe",
            "LEVER, palantir",
            "ASHBY, ramp",
            "RIPPLING, rippling",
            "ICIMS, us-erac.icims.com",
            "WORKABLE, huggingface",
            "JAZZHR, labelmaster",
            "JOBVITE, egnyte",
            "BREEZYHR, breezy",
            "ORACLE_CLOUD, eeho.fa.us2.oraclecloud.com/CX_45001",
            "SMARTRECRUITERS, BoschGroup",
            "PAYLOCITY, 3876b9cb-3f4c-41a0-a88e-91ef0efab17e",
            "ULTIPRO, recruiting2.ultipro.com/HEL1006HELI/73d20f56-33cd-4859-a6e3-7c858a9a8241",
            "GEM, gem",
            "ZOHO_RECRUIT, sehyog.zohorecruit.in",
            "JOIN, join",
            "PHENOM, careers.phenom.com/us/en",
            "PINPOINT, workwithus.pinpointhq.com",
            "RECRUITEE, vandebron",
            "TEAMTAILOR, career.teamtailor.com",
            "BAMBOOHR, coople",
            "POLYMER, knowt-inc",
            "ADP, 3596e582-3d6f-4ff5-9ad4-e1274c4b619c/19000101_000001",
            "CAREERPLUG, comfort-keepers",
            "HIREOLOGY, seminoletoyota",
            "FREEHIRE, backend"
    })
    void liveBoardAnswersAndParses(String kind, String board) {
        PlatformKind platform = PlatformKind.valueOf(kind);
        BoardAdapter adapter = registry.adapter(platform).orElseThrow();
        String identifier = platform == PlatformKind.PINPOINT ? board.replace(".pinpointhq.com", "") : board;
        BoardAdapter.BoardRef ref = adapter.parseIdentifier(identifier);
        SafeHttpClient http = SafeHttpClient.live(SafeHttpClient.Settings.defaults()
                .withMaxRequests(8).withMinInterval(platform == PlatformKind.TSENTA ? 1500 : 300)
                .withTimeout(Duration.ofSeconds(25)));
        BoardAdapter.CrawlContext context = new BoardAdapter.CrawlContext(http, 1, Instant.now(), null);

        BoardAdapter.ListingResult listing = adapter.list(ref, context);

        assertThat(listing.failure() == null || listing.failure() == FailureCategory.BUDGET_EXHAUSTED)
                .as(kind + " listing failed: " + listing.failure() + " " + listing.failureDetail()).isTrue();
        assertThat(listing.entries()).as(kind + " returned no postings").isNotEmpty();
        // Check up to three postings: a real posting may legitimately have no description (Jobvite's
        // oneco board has such postings), so each must parse with a title and a genuine URL, and at least
        // one must carry a description to prove description parsing works on the live markup.
        NormalizedJob job = null;
        int withDescription = 0;
        for (BoardAdapter.ListingEntry entry : listing.entries().subList(0, Math.min(3, listing.entries().size()))) {
            NormalizedJob parsed = entry.needsDetail() ? adapter.detail(ref, entry, context) : entry.job();
            assertThat(parsed.externalId()).isNotBlank();
            assertThat(parsed.title()).as(kind + " title").isNotBlank();
            if (platform.isAggregator()) {
                assertThat(parsed.sourceUrl()).as("original source referral").startsWith("https://");
                // The employer URL may legitimately be absent; it must never be a Tsenta URL.
                assertThat(parsed.applicationUrl() == null || !JobIdentity.isAggregatorUrl(parsed.applicationUrl())).isTrue();
            } else {
                assertThat(parsed.applicationUrl()).as(kind + " application URL").startsWith("https://");
            }
            if (parsed.descriptionText() != null && !parsed.descriptionText().isBlank()) withDescription++;
            if (job == null) job = parsed;
        }
        if (platform != PlatformKind.TSENTA) {
            assertThat(withDescription).as(kind + " description parsed for at least one posting").isPositive();
        }
        System.out.println("LIVE " + Map.of("kind", kind, "listed", listing.entries().size(), "complete", listing.complete(),
                "requests", http.requestsMade(), "sampleTitle", job.title()));
    }

    /**
     * Tsenta removed its public listing ({@code /jobs} answers 410 Gone since 2026-12-01), so it is not a registered
     * adapter and is never counted as a passing board. This check proves the removal is still in place and that the
     * adapter reports it as NOT_FOUND with no postings rather than inventing any. When it turns red, Tsenta has
     * changed: re-validate {@code TsentaJobSource} and only then register it again.
     */
    @Test
    void tsentaListingIsStillRemovedAndIsReportedAsUnavailable() {
        var adapter = new com.personal.jobagent.discovery.platform.adapters.TsentaJobSource(3);
        SafeHttpClient http = SafeHttpClient.live(SafeHttpClient.Settings.defaults()
                .withMaxRequests(4).withMinInterval(1500).withTimeout(Duration.ofSeconds(25)));
        BoardAdapter.ListingResult listing = adapter.list(adapter.parseIdentifier("jobs"),
                new BoardAdapter.CrawlContext(http, 1, Instant.now(), null));

        assertThat(listing.failure()).as("Tsenta listing outcome: " + listing.failureDetail()).isEqualTo(FailureCategory.NOT_FOUND);
        assertThat(listing.failureDetail()).contains("410");
        assertThat(listing.entries()).isEmpty();
        assertThat(PlatformKind.TSENTA.readiness()).isEqualTo(PlatformKind.Readiness.BLOCKED);
        System.out.println("LIVE UNAVAILABLE " + Map.of("kind", "TSENTA", "failure", listing.failure(),
                "detail", listing.failureDetail()));
    }

    @Test
    void freeHireBoundedAdaptiveLiveProbeReportsOutcomeHonestly() {
        JobDiscoveryService ingestion = mock(JobDiscoveryService.class);
        when(ingestion.ingestJob(any())).thenAnswer(inv -> new JobDiscoveryService.IngestResult(
                UUID.randomUUID(), "INSERTED", "d", "h"));
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        BoardDiscoveryService runner = new BoardDiscoveryService(db, ingestion, registry,
                kind -> SafeHttpClient.live(SafeHttpClient.Settings.defaults()
                        .withMaxRequests(450).withTimeout(Duration.ofSeconds(15))),
                50, 150, 3, 10);

        BoardAdapter freeHire = registry.adapter(PlatformKind.FREEHIRE).orElseThrow();
        var report = runner.run(UUID.randomUUID(), freeHire, "backend", null, BoardDiscoveryService.Mode.MANUAL);

        assertThat(report.ok()).as("FreeHire bounded probe should not fail: " + report.failureCategory() + " " + report.failureDetail()).isTrue();
        assertThat(report.complete()).isFalse();
        int sampleSize = (Integer) report.counts().get("sample_size");
        int samplesChecked = (Integer) report.counts().get("samples_checked");
        int verifiedCount = (Integer) report.counts().get("verified_count");
        assertThat(samplesChecked).isBetween(1, 2);
        assertThat(sampleSize).isBetween(1, 200);
        if (verifiedCount == 0) {
            assertThat(report.counts().get("verification_outcome")).isEqualTo("NO_VERIFIABLE_LISTINGS");
        } else {
            assertThat(report.counts().get("verification_outcome")).isEqualTo("VERIFIED");
        }
        System.out.println("LIVE FREEHIRE ADAPTIVE " + report.counts());
    }

    @Test
    void greenhouseFreenowVacancyAndIndexExtractVerifiedEmployerLive() {
        var scraper = new OurOwnWebScraper(new MockEnvironment());
        var extraction = scraper.extract(new ScraperProvider.DiscoveryRequest(
                "https://job-boards.greenhouse.io/freenow", "CAREERS", UUID.randomUUID().toString(), Map.of()));

        assertThat(extraction.successful()).as("FREENOW crawl error: " + extraction.error()).isTrue();
        SafeHttpClient verifyHttp = SafeHttpClient.live(SafeHttpClient.Settings.defaults()
                .withMaxRequests(20).withTimeout(Duration.ofSeconds(15)));

        List<String> verifiedUrls = new ArrayList<>();
        for (ScraperProvider.ExtractedJob job : extraction.jobs()) {
            String verified = EmployerDestination.verifyExtracted(
                    job.title(), job.company(), job.applicationUrl(), job.sourceUrl(), verifyHttp);
            if (verified != null) {
                assertThat(verified).matches("^https://job-boards(\\.eu)?\\.greenhouse\\.io/freenow/jobs/\\d+([/?#].*)?$");
                assertThat(job.company()).isNotBlank();
                verifiedUrls.add(verified);
            }
        }
        assertThat(verifiedUrls).as("FREENOW live Greenhouse postings must verify without JSON-LD").isNotEmpty();
        assertThat(verifiedUrls).noneMatch(u -> u.equals("https://job-boards.greenhouse.io/freenow"));
        System.out.println("LIVE GREENHOUSE FREENOW verified=" + verifiedUrls);
    }
}
