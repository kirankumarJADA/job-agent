package com.personal.jobagent.discovery;

import com.personal.jobagent.discovery.platform.EmployerDestination;
import com.personal.jobagent.discovery.platform.FailureCategory;
import com.personal.jobagent.discovery.platform.SafeHttpClient;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
public class LinkedInDiscoveryService {
    public record SearchRequest(String keywords,String location,String remoteType,int page,int pageSize){}
    public record SearchResult(String provider,String correlationId,List<JobDiscoveryService.IngestResult> ingested,String error){}
    private final Environment env;
    private final JobDiscoveryService ingestion;
    private final JobDeduplicationService dedup;

    public LinkedInDiscoveryService(Environment env, JobDiscoveryService ingestion, JobDeduplicationService dedup) {
        this.env = env;
        this.ingestion = ingestion;
        this.dedup = dedup;
    }

    public SearchResult search(UUID sourceId, SearchRequest request) {
        return search(sourceId, request, DiscoveryOrchestrator.verificationClient());
    }

    SearchResult search(UUID sourceId, SearchRequest request, SafeHttpClient http) {
        String correlation = UUID.randomUUID().toString();
        try {
            var page = http.getPage(URI.create(buildUrl(request)), SafeHttpClient.Accept.HTML);
            var extracted = DiscoveryExtractionParser.fromHtml(page.body(), page.uri().toString(), "linkedin", .60);
            if (extracted == null) return new SearchResult("linkedin", correlation, List.of(), "INCOMPLETE_PUBLIC_RESULT");
            String destination = EmployerDestination.verifyExtracted(extracted.title(), extracted.company(),
                    extracted.applicationUrl(), extracted.sourceUrl(), http);
            if (destination == null) return new SearchResult("linkedin", correlation, List.of(), "UNVERIFIED_EMPLOYER_DESTINATION");
            var job = extracted.withApplicationUrl(destination);
            String external = job.externalJobId() == null ? JobDeduplicationService.normalizeUrl(destination) : job.externalJobId();
            var result = ingestion.ingestJob(new JobDiscoveryService.IngestJobCommand(sourceId, external,
                    null, job.company(), job.title(), job.location(), null, null, job.remoteType(), job.employmentType(),
                    null, null, null, null, job.description(), job.skills(), destination, job.sourceUrl(), job.postedAt()));
            dedup.recordObservation(result.jobId(), "linkedin", job, job.confidence());
            return new SearchResult("linkedin", correlation, List.of(result), null);
        } catch (SafeHttpClient.FetchException e) {
            boolean restricted = e.category() == FailureCategory.ACCESS_DENIED || e.status() == 999;
            String reason = restricted ? "ACCESS_CONTROL_OR_AUTH_REQUIRED" : e.category().name();
            return new SearchResult("linkedin", correlation, List.of(), reason);
        } catch (IllegalArgumentException e) {
            return new SearchResult("linkedin", correlation, List.of(), "INVALID_SOURCE");
        }
    }

    private String buildUrl(SearchRequest r){String base=env.getProperty("LINKEDIN_SEARCH_URL","https://www.linkedin.com/jobs/search/");String sep=base.contains("?")?"&":"?";StringBuilder q=new StringBuilder(base).append(sep).append("keywords=").append(enc(r.keywords())).append("&location=").append(enc(r.location())).append("&start=").append(Math.max(0,r.page())*Math.max(1,r.pageSize()));if(r.remoteType()!=null&&!r.remoteType().isBlank())q.append("&f_WT=").append(remoteCode(r.remoteType()));return q.toString();}
    private static String remoteCode(String type){return switch(type.toUpperCase(Locale.ROOT)){case "REMOTE"->"2";case "HYBRID"->"3";case "ONSITE","ON_SITE"->"1";default->"";};}
    private static String enc(String v){return URLEncoder.encode(v==null?"":v,StandardCharsets.UTF_8);}
}
