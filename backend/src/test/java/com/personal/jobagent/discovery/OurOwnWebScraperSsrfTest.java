package com.personal.jobagent.discovery;

import com.personal.jobagent.discovery.platform.AddressGuard;
import com.personal.jobagent.discovery.platform.HostileDnsResolverProvider;
import com.personal.jobagent.discovery.platform.SafeHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stage 3I Phase 9 (gap 4, backend connect-time pinning): {@link OurOwnWebScraper} used a bare JDK client that
 * followed redirects and links taken from fetched content with no address check, so a hostile careers page or
 * sitemap could steer the backend to loopback, private or cloud-metadata addresses. Every request now goes
 * through {@link SafeHttpClient}: each URL and redirect hop passes {@link AddressGuard} and the connection is
 * pinned to the validated address. A recording transport proves which URLs were ever exchanged — a refused
 * address is never handed to the transport at all.
 */
class OurOwnWebScraperSsrfTest {

    private static final InetAddress PUBLIC_IP = ip(93, 184, 216, 34);

    /** DNS as an attacker would arrange it: the careers host is public, the "job" hosts are not. */
    private static final AddressGuard GUARD = new AddressGuard(host -> switch (host) {
        case "careers.acme-public.example", "jobs.acme-public.example" -> new InetAddress[]{PUBLIC_IP};
        case "rebind.attacker-public.example" -> new InetAddress[]{ip(10, 0, 0, 5)};
        case "mixed.attacker-public.example" -> new InetAddress[]{PUBLIC_IP, ip(169, 254, 169, 254)};
        case "internal.acme-public.example" -> new InetAddress[]{ip(127, 0, 0, 1)};
        default -> throw new UnknownHostException(host);
    });

    private static InetAddress ip(int a, int b, int c, int d) {
        try {
            return InetAddress.getByAddress(new byte[]{(byte) a, (byte) b, (byte) c, (byte) d});
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Records every exchange and the addresses it was pinned to; unknown URLs are 404. */
    static final class RecordingTransport implements SafeHttpClient.PinnedTransport {
        final Map<String, SafeHttpClient.RawResponse> routes = new HashMap<>();
        final List<String> exchanged = new ArrayList<>();
        final List<List<InetAddress>> pins = new ArrayList<>();

        RecordingTransport page(String url, String contentType, String body) {
            routes.put(url, new SafeHttpClient.RawResponse(200, Map.of("Content-Type", contentType),
                    body.getBytes(StandardCharsets.UTF_8), false));
            return this;
        }

        RecordingTransport redirect(String url, String location) {
            routes.put(url, new SafeHttpClient.RawResponse(302, Map.of("Location", location), new byte[0], false));
            return this;
        }

        @Override
        public SafeHttpClient.RawResponse exchangePinned(String method, URI uri, List<InetAddress> pinned, Map<String, String> headers,
                                                         byte[] body, Duration timeout, int maxBytes) {
            exchanged.add(uri.toString());
            pins.add(List.copyOf(pinned));
            return routes.getOrDefault(uri.toString(), new SafeHttpClient.RawResponse(404, Map.of(), new byte[0], false));
        }

        @Override
        public SafeHttpClient.RawResponse exchange(String method, URI uri, Map<String, String> headers, byte[] body,
                                                   Duration timeout, int maxBytes) throws IOException {
            throw new IOException("unpinned exchange must never be used for scraper traffic: " + uri);
        }
    }

    private static MockEnvironment env() {
        return new MockEnvironment().withProperty("DISCOVERY_HTTP_RETRIES", "0").withProperty("DISCOVERY_MAX_PAGES", "20");
    }

    private static String jobPage(String title, String extraBody) {
        return """
                <html><head><script type="application/ld+json">{"@type":"JobPosting","title":"%s","description":"Build Java services",
                "hiringOrganization":{"name":"Acme"},"identifier":"%s"}</script></head><body><h1>%s</h1>%s</body></html>
                """.formatted(title, title.hashCode(), title, extraBody);
    }

    @Test
    void linksFromAHostilePageToInternalAddressesAreNeverFetchedWhilePublicJobsStillAre() {
        String hostileLinks = """
                <a href="http://169.254.169.254/latest/meta-data/iam/job">job</a>
                <a href="https://169.254.169.254/latest/meta-data/job">job</a>
                <a href="https://metadata.google.internal/computeMetadata/v1/job">job</a>
                <a href="https://localhost/admin/job">job</a>
                <a href="https://10.0.0.7/careers/job">job</a>
                <a href="https://rebind.attacker-public.example/jobs/steal">job</a>
                <a href="https://mixed.attacker-public.example/jobs/steal">job</a>
                <a href="https://careers.acme-public.example:8443/jobs/x">job</a>
                <a href="https://user:pw@careers.acme-public.example/jobs/x">job</a>
                <a href="https://jobs.acme-public.example/jobs/2">job</a>
                """;
        RecordingTransport t = new RecordingTransport()
                .page("https://careers.acme-public.example/robots.txt", "text/plain", "User-agent: *\nAllow: /")
                .page("https://careers.acme-public.example/careers", "text/html", jobPage("Platform Engineer", hostileLinks))
                .page("https://jobs.acme-public.example/jobs/2", "text/html", jobPage("Data Engineer", ""));

        var result = new OurOwnWebScraper(env(), GUARD, t).extract(
                new ScraperProvider.DiscoveryRequest("https://careers.acme-public.example/careers", "CAREERS", "c", null));

        // The public job host is a second site, so its own robots.txt is read before its page (404: no restrictions).
        assertThat(t.exchanged).containsExactly(
                "https://careers.acme-public.example/robots.txt",
                "https://careers.acme-public.example/careers",
                "https://jobs.acme-public.example/robots.txt",
                "https://jobs.acme-public.example/jobs/2");
        assertThat(t.exchanged).noneMatch(u -> u.contains("169.254") || u.contains("10.0.0") || u.contains("localhost")
                || u.contains("internal") || u.contains("attacker") || u.contains(":8443") || u.contains("user:"));
        // Every exchange was pinned to the address the guard validated, never re-resolved by the transport.
        assertThat(t.pins).allSatisfy(p -> assertThat(p).containsExactly(PUBLIC_IP));
        assertThat(result.successful()).isTrue();
        assertThat(result.jobs()).extracting(ScraperProvider.ExtractedJob::title).containsExactly("Platform Engineer", "Data Engineer");
    }

    @Test
    void aSitemapPointingAtInternalAddressesNeverReachesThem() {
        RecordingTransport t = new RecordingTransport()
                .page("https://careers.acme-public.example/robots.txt", "text/plain", "")
                .page("https://careers.acme-public.example/sitemap.xml", "application/xml", """
                        <?xml version="1.0"?><urlset>
                        <url><loc>http://169.254.169.254/latest/meta-data/</loc></url>
                        <url><loc>https://internal.acme-public.example/jobs/1</loc></url>
                        <url><loc>https://jobs.acme-public.example/jobs/3</loc></url>
                        </urlset>""")
                .page("https://jobs.acme-public.example/jobs/3", "text/html", jobPage("SRE", ""));

        var result = new OurOwnWebScraper(env(), GUARD, t).extract(
                new ScraperProvider.DiscoveryRequest("https://careers.acme-public.example/sitemap.xml", "CAREERS", "c", null));

        assertThat(t.exchanged).containsExactly(
                "https://careers.acme-public.example/robots.txt",
                "https://careers.acme-public.example/sitemap.xml",
                "https://jobs.acme-public.example/robots.txt",
                "https://jobs.acme-public.example/jobs/3");
        assertThat(result.jobs()).extracting(ScraperProvider.ExtractedJob::title).containsExactly("SRE");
    }

    @Test
    void aRedirectToAnInternalAddressIsRefusedAtTheHopAndNeverConnected() {
        RecordingTransport t = new RecordingTransport()
                .page("https://careers.acme-public.example/robots.txt", "text/plain", "")
                .redirect("https://careers.acme-public.example/careers", "https://internal.acme-public.example/admin");

        var result = new OurOwnWebScraper(env(), GUARD, t).extract(
                new ScraperProvider.DiscoveryRequest("https://careers.acme-public.example/careers", "CAREERS", "c", null));

        assertThat(result.successful()).isFalse();
        assertThat(result.error()).isEqualTo("UNSAFE_ADDRESS");
        assertThat(t.exchanged).containsExactly(
                "https://careers.acme-public.example/robots.txt",
                "https://careers.acme-public.example/careers");
    }

    @Test
    void anUnsafeSourceUrlFailsBeforeAnyRequestIncludingRobots() {
        for (String source : List.of("http://169.254.169.254/latest/meta-data/", "https://10.0.0.1/careers",
                "https://rebind.attacker-public.example/careers", "http://careers.acme-public.example/careers",
                "https://careers.acme-public.example:8080/careers")) {
            RecordingTransport t = new RecordingTransport();
            var result = new OurOwnWebScraper(env(), GUARD, t).extract(
                    new ScraperProvider.DiscoveryRequest(source, "CAREERS", "c", null));
            assertThat(result.error()).as(source).isEqualTo("UNSAFE_ADDRESS");
            assertThat(t.exchanged).as(source).isEmpty();
        }
    }

    @Test
    void historicalHttpErrorCodesAndRobotsSemanticsAreKept() {
        RecordingTransport missingRobots = new RecordingTransport()
                .page("https://careers.acme-public.example/careers", "text/html", jobPage("Platform Engineer", ""));
        var allowed = new OurOwnWebScraper(env(), GUARD, missingRobots).extract(
                new ScraperProvider.DiscoveryRequest("https://careers.acme-public.example/careers", "CAREERS", "c", null));
        assertThat(allowed.successful()).as("a 404 robots.txt means no restrictions").isTrue();

        RecordingTransport disallow = new RecordingTransport()
                .page("https://careers.acme-public.example/robots.txt", "text/html", "User-agent: *\nDisallow: /");
        var refused = new OurOwnWebScraper(env(), GUARD, disallow).extract(
                new ScraperProvider.DiscoveryRequest("https://careers.acme-public.example/careers", "CAREERS", "c", null));
        assertThat(refused.error()).isEqualTo("ROBOTS_DISALLOWED");
        assertThat(disallow.exchanged).containsExactly("https://careers.acme-public.example/robots.txt");

        RecordingTransport gone = new RecordingTransport().page("https://careers.acme-public.example/robots.txt", "text/plain", "");
        var notFound = new OurOwnWebScraper(env(), GUARD, gone).extract(
                new ScraperProvider.DiscoveryRequest("https://careers.acme-public.example/careers", "CAREERS", "c", null));
        assertThat(notFound.error()).isEqualTo("HTTP_404");
    }

    @Test
    void productionWiringNeverConnectsToALocalServiceWhileTheExplicitTestGuardDoes() throws Exception {
        // A real "internal" service on loopback, counting every request it receives (socket-level evidence).
        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] bytes = jobPage("Internal Admin", "").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            String internal = "http://127.0.0.1:" + server.getAddress().getPort() + "/jobs";
            // Production constructor (what Spring wires): refused before any connection. Before Stage 3I Phase 9 the
            // same call fetched this URL — DiscoveryProviderHttpTest relied on exactly that.
            var refused = new OurOwnWebScraper(env()).extract(new ScraperProvider.DiscoveryRequest(internal, "CAREERS", "c", null));
            assertThat(refused.error()).isEqualTo("UNSAFE_ADDRESS");
            assertThat(hits.get()).as("the internal service was never contacted").isZero();
            // Positive control: the same server is reachable, so the zero above is not vacuous.
            var control = new OurOwnWebScraper(env(), AddressGuard.allowingLoopbackForTesting())
                    .extract(new ScraperProvider.DiscoveryRequest(internal, "CAREERS", "c", null));
            assertThat(control.successful()).isTrue();
            assertThat(hits.get()).isPositive();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void productionWiringRefusesARebindingNameThroughRealJdkDnsWithoutConnecting() {
        // Real AddressGuard + real JDK DNS: HostileDnsResolverProvider (registered through META-INF/services for the
        // test JVM) answers every *.robin-rebind.test lookup with the attacker loopback address 127.0.0.2.
        String host = "careers-p9" + HostileDnsResolverProvider.SUFFIX;
        int before = HostileDnsResolverProvider.lookups(host);
        var result = new OurOwnWebScraper(env()).extract(
                new ScraperProvider.DiscoveryRequest("https://" + host + "/careers", "CAREERS", "c", null));
        assertThat(result.error()).isEqualTo("UNSAFE_ADDRESS");
        assertThat(HostileDnsResolverProvider.lookups(host) - before).as("resolved once by the guard, then refused").isEqualTo(1);
    }
}
