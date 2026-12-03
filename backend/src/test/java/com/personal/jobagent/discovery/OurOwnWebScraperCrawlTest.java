package com.personal.jobagent.discovery;

import com.personal.jobagent.discovery.OurOwnWebScraperSsrfTest.RecordingTransport;
import com.personal.jobagent.discovery.platform.AddressGuard;
import com.personal.jobagent.discovery.platform.SafeHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the generic scraper reads. Every page is checked against its own site's robots.txt as RFC 9309 defines it,
 * so a rule for another crawler or for another path never shuts Robin out of a whole site. A careers page is read
 * even when it carries no JobPosting markup, and a followed link that fails never discards what was already read.
 */
class OurOwnWebScraperCrawlTest {

    private static final InetAddress PUBLIC_IP = ip(93, 184, 216, 34);
    private static final String CAREERS = "https://careers.acme-public.example";
    private static final String JOBS = "https://jobs.acme-public.example";

    private static final AddressGuard GUARD = new AddressGuard(host -> switch (host) {
        case "careers.acme-public.example", "jobs.acme-public.example" -> new InetAddress[]{PUBLIC_IP};
        default -> throw new UnknownHostException(host);
    });

    private static InetAddress ip(int a, int b, int c, int d) {
        try {
            return InetAddress.getByAddress(new byte[]{(byte) a, (byte) b, (byte) c, (byte) d});
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ScraperProvider.ExtractionResult extract(RecordingTransport transport, String url) {
        var env = new MockEnvironment().withProperty("DISCOVERY_HTTP_RETRIES", "0").withProperty("DISCOVERY_MAX_PAGES", "20");
        return new OurOwnWebScraper(env, GUARD, transport).extract(new ScraperProvider.DiscoveryRequest(url, "CAREERS", "c", null));
    }

    private static String posting(String title, String links) {
        return """
                <html><head><script type="application/ld+json">{"@type":"JobPosting","title":"%s",
                "description":"Build Java services","hiringOrganization":{"name":"Acme"},"identifier":"%s"}</script></head>
                <body><h1>%s</h1>%s</body></html>
                """.formatted(title, Math.abs(title.hashCode()), title, links);
    }

    @Test
    void aSiteThatShutsOutOnlyOtherCrawlersIsRead() {
        RecordingTransport t = new RecordingTransport()
                .page(JOBS + "/robots.txt", "text/plain", """
                        User-agent: *
                        Content-Signal: search=yes,ai-train=no
                        Allow: /

                        User-agent: ClaudeBot
                        Disallow: /

                        User-agent: GPTBot
                        Disallow: /
                        """)
                .page(JOBS + "/acme/1", "text/html", posting("Data Engineer", ""));

        var result = extract(t, JOBS + "/acme/1");

        assertThat(result.successful()).as("error " + result.error()).isTrue();
        assertThat(result.jobs()).extracting(ScraperProvider.ExtractedJob::title).containsExactly("Data Engineer");
    }

    @Test
    void aDisallowedPathIsNeverFetchedWhileTheRestOfTheSiteIs() {
        RecordingTransport t = new RecordingTransport()
                .page(CAREERS + "/robots.txt", "text/plain", "User-agent: *\nDisallow: /internal/\n")
                .page(CAREERS + "/jobs/1", "text/html", posting("Platform Engineer",
                        "<a href=\"/internal/jobs/9\">job</a><a href=\"/jobs/2\">job</a>"))
                .page(CAREERS + "/internal/jobs/9", "text/html", posting("Internal Role", ""))
                .page(CAREERS + "/jobs/2", "text/html", posting("Data Engineer", ""));

        var result = extract(t, CAREERS + "/jobs/1");

        assertThat(t.exchanged).containsExactly(CAREERS + "/robots.txt", CAREERS + "/jobs/1", CAREERS + "/jobs/2");
        assertThat(result.jobs()).extracting(ScraperProvider.ExtractedJob::title)
                .containsExactly("Platform Engineer", "Data Engineer");
    }

    @Test
    void robinsOwnGroupDecidesOverTheStarGroup() {
        RecordingTransport t = new RecordingTransport()
                .page(CAREERS + "/robots.txt", "text/plain", "User-agent: *\nAllow: /\n\nUser-agent: RobinJobAgent\nDisallow: /\n")
                .page(CAREERS + "/jobs/1", "text/html", posting("Platform Engineer", ""));

        var result = extract(t, CAREERS + "/jobs/1");

        assertThat(result.error()).isEqualTo("ROBOTS_DISALLOWED");
        assertThat(t.exchanged).containsExactly(CAREERS + "/robots.txt");
    }

    @Test
    void aLinkToAnotherSiteIsCheckedAgainstThatSitesOwnRobots() {
        RecordingTransport t = new RecordingTransport()
                .page(CAREERS + "/robots.txt", "text/plain", "")
                .page(CAREERS + "/jobs/1", "text/html", posting("Platform Engineer", "<a href=\"" + JOBS + "/jobs/2\">job</a>"))
                .page(JOBS + "/robots.txt", "text/plain", "User-agent: *\nDisallow: /jobs/\n")
                .page(JOBS + "/jobs/2", "text/html", posting("Data Engineer", ""));

        var result = extract(t, CAREERS + "/jobs/1");

        assertThat(t.exchanged).containsExactly(CAREERS + "/robots.txt", CAREERS + "/jobs/1", JOBS + "/robots.txt");
        assertThat(result.jobs()).extracting(ScraperProvider.ExtractedJob::title).containsExactly("Platform Engineer");
    }

    @Test
    void aCareersPageWithoutJobPostingMarkupIsReadAndItsJobLinksFollowed() {
        RecordingTransport t = new RecordingTransport()
                .page(CAREERS + "/robots.txt", "text/plain", "")
                .page(CAREERS + "/careers", "text/html", """
                        <html>
                        <head><title>Careers at Acme</title></head>
                        <body>
                          <h1>Open roles</h1>
                          <a href="/jobs/1">Data Engineer</a>
                        </body>
                        </html>
                        """)
                .page(CAREERS + "/jobs/1", "text/html", posting("Data Engineer", ""));

        var result = extract(t, CAREERS + "/careers");

        assertThat(t.exchanged).contains(CAREERS + "/jobs/1");
        assertThat(result.jobs()).extracting(ScraperProvider.ExtractedJob::title).containsExactly("Careers at Acme", "Data Engineer");
        // The index names no employer, so destination verification can never accept it as a vacancy.
        assertThat(result.jobs().get(0).company()).isNull();
        assertThat(result.jobs().get(1).company()).isEqualTo("Acme");
    }

    @Test
    void aFollowedLinkThatFailsNeverDiscardsWhatWasAlreadyRead() {
        RecordingTransport t = new RecordingTransport()
                .page(CAREERS + "/robots.txt", "text/plain", "")
                .page(CAREERS + "/jobs/1", "text/html", posting("Platform Engineer",
                        "<a href=\"/jobs/gone\">job</a><a href=\"/jobs/broken\">job</a><a href=\"/jobs/3\">job</a>"))
                .page(CAREERS + "/jobs/3", "text/html", posting("SRE", ""));
        t.routes.put(CAREERS + "/jobs/broken", new SafeHttpClient.RawResponse(500, Map.of(), new byte[0], false));

        var result = extract(t, CAREERS + "/jobs/1");

        assertThat(t.exchanged).contains(CAREERS + "/jobs/gone", CAREERS + "/jobs/broken", CAREERS + "/jobs/3");
        assertThat(result.successful()).as("error " + result.error()).isTrue();
        assertThat(result.jobs()).extracting(ScraperProvider.ExtractedJob::title).containsExactly("Platform Engineer", "SRE");
    }
}
