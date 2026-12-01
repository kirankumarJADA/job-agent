package com.personal.jobagent.discovery;

import com.personal.jobagent.discovery.platform.AddressGuard;
import com.personal.jobagent.discovery.platform.FailureCategory;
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
 */
@Component
public class OurOwnWebScraper implements ScraperProvider {
    private static final Pattern LOC = Pattern.compile("<loc>\\s*(.*?)\\s*</loc>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern NEXT = Pattern.compile("<link[^>]+rel=[\\\"']next[\\\"'][^>]+href=[\\\"'](.*?)[\\\"']", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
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

    /** One client per extraction: it carries this run's request budget (robots + pages, each with retries and redirect hops). */
    private SafeHttpClient client() {
        int attempts = retries + 1;
        int budget = (maxPages + 1) * attempts * 4;
        SafeHttpClient.Settings settings = new SafeHttpClient.Settings(budget, 0, timeout, MAX_BYTES, attempts, 500, 10_000);
        return transport == null ? SafeHttpClient.forGuard(guard, settings)
                : new SafeHttpClient(transport, guard, settings, millis -> { });
    }

    @Override public ExtractionResult extract(DiscoveryRequest request) {
        Instant started = Instant.now();
        SafeHttpClient http = client();
        int robotsRequests = 0;
        try {
            URI requested = URI.create(request.sourceUrl());
            if (!isAllowedByRobots(http, requested)) return failed(request, started, "ROBOTS_DISALLOWED", 0);
            robotsRequests = http.requestsMade();
            List<ExtractedJob> jobs = new ArrayList<>(); Set<String> visited = new LinkedHashSet<>();
            List<String> targets = new ArrayList<>();
            targets.add(requested.toString());
            for (int index=0; index<targets.size() && visited.size()<maxPages; index++) {
                String target=targets.get(index); if(!visited.add(JobDeduplicationService.normalizeUrl(target)))continue;
                String body;
                try {
                    body = http.get(URI.create(target), SafeHttpClient.Accept.XML_LABELLED_HTML);
                } catch (SafeHttpClient.FetchException e) {
                    // A link taken from fetched content that the address guard refuses is skipped, never fetched.
                    if (index > 0 && e.category() == FailureCategory.UNSAFE_ADDRESS) continue;
                    return failed(request, started, errorCode(e), http.requestsMade()-robotsRequests);
                } catch (IllegalArgumentException e) {
                    if (index > 0) continue;
                    throw e;
                }
                if(target.toLowerCase(Locale.ROOT).endsWith(".xml")||body.trim().startsWith("<?xml")||body.contains("<urlset")){for(String loc:matches(LOC,body))if(targets.size()<maxPages)targets.add(resolve(target,loc));continue;}
                if(!isJobLike(body, target))continue;
                ExtractedJob job=DiscoveryExtractionParser.fromHtml(body,target,providerId(),hasStructuredJobPosting(body) ? .85 : .70);
                if(job!=null)jobs.add(job);
                Matcher next=NEXT.matcher(body); if(next.find()&&targets.size()<maxPages)targets.add(resolve(target,next.group(1)));
                for(String link:DiscoveryExtractionParser.links(body)) if(isLikelyJobLink(link)&&targets.size()<maxPages)targets.add(resolve(target,link));
            }
            if(jobs.isEmpty())return failed(request,started,"INCOMPLETE_JOB_EXTRACTION",http.requestsMade()-robotsRequests);
            return new ExtractionResult(providerId(),request.correlationId(),started,Instant.now(),jobs,
                    jobs.stream().mapToDouble(ExtractedJob::confidence).average().orElse(0),null,Math.max(0,http.requestsMade()-robotsRequests-1));
        } catch (SafeHttpClient.FetchException e) {
            return failed(request, started, errorCode(e), http.requestsMade()-robotsRequests);
        } catch(Exception e){return failed(request,started,e.getClass().getSimpleName(),http.requestsMade()-robotsRequests);}
    }

    /** HTTP failures keep their historical {@code HTTP_<status>} code; refusals and transport failures name their category. */
    private static String errorCode(SafeHttpClient.FetchException e) {
        return e.status() > 0 && e.category() != FailureCategory.UNSAFE_ADDRESS ? "HTTP_" + e.status() : e.category().name();
    }

    /**
     * robots.txt: 404 means no restrictions; any other failure disallows (unchanged). A source whose robots URL the
     * address guard refuses is reported as UNSAFE_ADDRESS rather than as a robots refusal.
     */
    private boolean isAllowedByRobots(SafeHttpClient http, URI uri){
        if(!robotsRequired)return true;
        String body;
        try{
            URI robots=new URI(uri.getScheme(),uri.getAuthority(),"/robots.txt",null,null);
            body=http.get(robots, SafeHttpClient.Accept.ROBOTS_TXT);
        }catch(SafeHttpClient.FetchException e){
            if(e.category()==FailureCategory.UNSAFE_ADDRESS)throw e;
            return e.status()==404;
        }catch(Exception e){return false;}
        return !body.lines().anyMatch(line->{String s=line.trim().toLowerCase(Locale.ROOT);return s.startsWith("disallow: /")&&!s.equals("disallow: ");});
    }
    private static boolean isJobLike(String html,String url){String s=(html+" "+url).toLowerCase(Locale.ROOT);return html.contains("JobPosting")||s.matches(".*(job|career|position|opening|vacanc|responsibilit|qualification|requirement).*?");}
    private static boolean hasStructuredJobPosting(String html){return html.toLowerCase(Locale.ROOT).contains("jobposting");}
    private static boolean isLikelyJobLink(String link){String s=link.toLowerCase(Locale.ROOT);return s.contains("job")||s.contains("career")||s.contains("position")||s.contains("opening");}
    private static String resolve(String base,String link){try{return URI.create(base).resolve(link).toString();}catch(Exception e){return link;}}
    private static List<String> matches(Pattern p,String text){List<String> out=new ArrayList<>();Matcher m=p.matcher(text);while(m.find())out.add(m.group(1).trim());return out;}
    private ExtractionResult failed(DiscoveryRequest r,Instant started,String error,int attempts){return new ExtractionResult(providerId(),r.correlationId(),started,Instant.now(),List.of(),0,error,attempts);}
}
