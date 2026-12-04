package com.personal.jobagent.discovery;

import com.personal.jobagent.discovery.platform.AddressGuard;
import com.personal.jobagent.discovery.platform.FailureCategory;
import com.personal.jobagent.discovery.platform.RobotsTxt;
import com.personal.jobagent.discovery.platform.SafeHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generic careers-page / sitemap discovery (the PRIMARY provider for URL discovery).
 *
 * <p>Stage 3I Phase 9: every request — the source URL, robots.txt, and every link taken from fetched content
 * (sitemap {@code <loc>}, {@code rel=next}, job-like links) — goes through {@link SafeHttpClient}: each URL and
 * each redirect hop passes {@link AddressGuard} (https, default port, no IP literals or internal names, every
 * resolved address public) and the connection is pinned to the validated address, so neither a hostile page
 * nor DNS rebinding can steer the backend to loopback, private, link-local or cloud-metadata addresses.
 * Before this phase the scraper used a bare JDK client that followed redirects and links with no address check.
 * A followed link that is refused is skipped (the rest of the site is still read); a refused source URL fails
 * the extraction with {@code UNSAFE_ADDRESS}.
 *
 * <p>Every page, the source URL and each followed link alike, is fetched only if its own site's robots.txt allows
 * Robin to fetch that path ({@link RobotsTxt}, RFC 9309). A followed link that robots.txt refuses, or whose fetch
 * fails, is skipped and the pages already read are kept; only an exhausted request budget ends the crawl early.
 */
@Component
public class OurOwnWebScraper implements ScraperProvider {
    private static final Pattern LOC = Pattern.compile("<loc>\\s*(.*?)\\s*</loc>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern NEXT = Pattern.compile("<link[^>]+rel=[\\\"']next[\\\"'][^>]+href=[\\\"'](.*?)[\\\"']", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern JOB_WORDS = Pattern.compile("job|career|position|opening|vacanc|responsibilit|qualification|requirement");
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private final AddressGuard guard;
    /** Test seam only (package-private constructor); production always uses the pinned JDK transport. */
    private final SafeHttpClient.Transport transport;
    private final int retries;
    private final int maxPages;
    private final Duration timeout;
    private final boolean robotsRequired;

    public OurOwnWebScraper(Environment environment) {
        this(environment, null, null);
    }

    @Autowired
    public OurOwnWebScraper(Environment environment, @Autowired(required = false) AddressGuard guard) {
        this(environment, guard, null);
    }

    OurOwnWebScraper(Environment environment, AddressGuard guard, SafeHttpClient.Transport transport) {
        this.timeout = Duration.ofMillis(environment.getProperty("DISCOVERY_HTTP_TIMEOUT_MS", Integer.class, 10000));
        this.retries = Math.max(0, environment.getProperty("DISCOVERY_HTTP_RETRIES", Integer.class, 2));
        this.maxPages = Math.max(1, environment.getProperty("DISCOVERY_MAX_PAGES", Integer.class, 5));
        this.robotsRequired = environment.getProperty("DISCOVERY_ROBOTS_REQUIRED", Boolean.class, true);
        this.guard = guard != null ? guard : new AddressGuard();
        this.transport = transport;
    }

    @Override public String providerId() { return "our-own-scraper"; }
    @Override public ProviderRole role() { return ProviderRole.PRIMARY; }
    @Override public boolean enabled() { return true; }
    @Override public ProviderState state() { return ProviderState.AVAILABLE; }

    /**
     * One client per extraction: it carries this run's request budget (up to {@code maxPages} pages and the robots.txt
     * of each site they are on, each with retries and redirect hops).
     */
    private SafeHttpClient client() {
        int attempts = retries + 1;
        int budget = 2 * maxPages * attempts * 4;
        SafeHttpClient.Settings settings = new SafeHttpClient.Settings(budget, 0, timeout, MAX_BYTES, attempts, 500, 10_000);
        return transport == null ? SafeHttpClient.forGuard(guard, settings)
                : new SafeHttpClient(transport, guard, settings, millis -> { });
    }

    @Override public ExtractionResult extract(DiscoveryRequest request) {
        Instant started = Instant.now();
        SafeHttpClient http = client();
        SiteRules robots = new SiteRules(http);
        try {
            URI requested = URI.create(request.sourceUrl());
            if (!robots.allow(requested)) return failed(request, started, "ROBOTS_DISALLOWED", 0);
            List<ExtractedJob> jobs = new ArrayList<>(); Set<String> visited = new LinkedHashSet<>();
            List<String> targets = new ArrayList<>();
            targets.add(requested.toString());
            for (int index=0; index<targets.size() && visited.size()<maxPages; index++) {
                String target=targets.get(index); if(!visited.add(JobDeduplicationService.normalizeUrl(target)))continue;
                String body;
                if (index == 0) {
                    // The source URL's own failure fails the extraction with its historical error code.
                    body = http.get(requested, SafeHttpClient.Accept.XML_LABELLED_HTML);
                } else {
                    // A link taken from fetched content is fetched only if its own site's robots.txt allows it. One
                    // that is refused (by robots.txt or the address guard) or fails is skipped, never failing the
                    // pages already read; an exhausted request budget ends the crawl with what was found.
                    try {
                        URI link = URI.create(target);
                        if (!robots.allow(link)) continue;
                        body = http.get(link, SafeHttpClient.Accept.XML_LABELLED_HTML);
                    } catch (SafeHttpClient.FetchException e) {
                        if (e.category() == FailureCategory.BUDGET_EXHAUSTED) break;
                        continue;
                    } catch (IllegalArgumentException e) {
                        continue;
                    }
                }
                if(target.toLowerCase(Locale.ROOT).endsWith(".xml")||body.trim().startsWith("<?xml")||body.contains("<urlset")){for(String loc:matches(LOC,body))if(targets.size()<maxPages)targets.add(resolve(target,loc));continue;}
                if(!isJobLike(body, target))continue;
                ExtractedJob job=DiscoveryExtractionParser.fromHtml(body,target,providerId(),hasStructuredJobPosting(body) ? .85 : .70);
                if(job!=null)jobs.add(job);
                Matcher next=NEXT.matcher(body); if(next.find()&&targets.size()<maxPages)targets.add(resolve(target,next.group(1)));
                for(String link:DiscoveryExtractionParser.links(body)) if(isLikelyJobLink(link)&&targets.size()<maxPages)targets.add(resolve(target,link));
            }
            if(jobs.isEmpty())return failed(request,started,"INCOMPLETE_JOB_EXTRACTION",http.requestsMade()-robots.requests());
            return new ExtractionResult(providerId(),request.correlationId(),started,Instant.now(),jobs,
                    jobs.stream().mapToDouble(ExtractedJob::confidence).average().orElse(0),null,Math.max(0,http.requestsMade()-robots.requests()-1));
        } catch (SafeHttpClient.FetchException e) {
            return failed(request, started, errorCode(e), http.requestsMade()-robots.requests());
        } catch(Exception e){return failed(request,started,e.getClass().getSimpleName(),http.requestsMade()-robots.requests());}
    }

    /** HTTP failures keep their historical {@code HTTP_<status>} code; refusals and transport failures name their category. */
    private static String errorCode(SafeHttpClient.FetchException e) {
        return e.status() > 0 && e.category() != FailureCategory.UNSAFE_ADDRESS ? "HTTP_" + e.status() : e.category().name();
    }

    /**
     * robots.txt for one extraction, read once per site (scheme and authority) and applied to each page of that site
     * through {@link RobotsTxt}. A 404 means no restrictions and any other failure means no permission (unchanged).
     * A robots URL the address guard refuses is reported as UNSAFE_ADDRESS rather than as a robots refusal.
     */
    private final class SiteRules {
        private final SafeHttpClient http;
        /** Per site: its rules, "" when it has no robots.txt, or null when robots.txt could not be read. */
        private final Map<String, String> sites = new HashMap<>();
        private int requests;

        SiteRules(SafeHttpClient http) { this.http = http; }

        boolean allow(URI uri) {
            if (!robotsRequired) return true;
            String site = uri.getScheme() + "://" + uri.getRawAuthority();
            if (!sites.containsKey(site)) sites.put(site, read(uri));
            String rules = sites.get(site);
            return rules != null && RobotsTxt.allows(rules, uri);
        }

        /** robots.txt requests made so far: an extraction's attempts count its page requests only. */
        int requests() { return requests; }

        private String read(URI uri) {
            int before = http.requestsMade();
            try {
                return http.get(new URI(uri.getScheme(), uri.getAuthority(), "/robots.txt", null, null),
                        SafeHttpClient.Accept.ROBOTS_TXT);
            } catch (SafeHttpClient.FetchException e) {
                if (e.category() == FailureCategory.UNSAFE_ADDRESS) throw e;
                return e.status() == 404 ? "" : null;
            } catch (Exception e) {
                return null;
            } finally {
                requests += http.requestsMade() - before;
            }
        }
    }

    /** A job page has JobPosting markup or a job word anywhere in it or its URL, on any line. */
    private static boolean isJobLike(String html,String url){return html.contains("JobPosting")||JOB_WORDS.matcher((html+" "+url).toLowerCase(Locale.ROOT)).find();}
    private static boolean hasStructuredJobPosting(String html){return html.toLowerCase(Locale.ROOT).contains("jobposting");}
    private static boolean isLikelyJobLink(String link){String s=link.toLowerCase(Locale.ROOT);return s.contains("job")||s.contains("career")||s.contains("position")||s.contains("opening");}
    private static String resolve(String base,String link){try{return URI.create(base).resolve(link).toString();}catch(Exception e){return link;}}
    private static List<String> matches(Pattern p,String text){List<String> out=new ArrayList<>();Matcher m=p.matcher(text);while(m.find())out.add(m.group(1).trim());return out;}
    private ExtractionResult failed(DiscoveryRequest r,Instant started,String error,int attempts){return new ExtractionResult(providerId(),r.correlationId(),started,Instant.now(),List.of(),0,error,attempts);}
}
