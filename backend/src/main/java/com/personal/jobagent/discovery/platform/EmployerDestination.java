package com.personal.jobagent.discovery.platform;

import com.fasterxml.jackson.databind.JsonNode;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Verifies the page behind an aggregator referral using the run's guarded HTTP budget. */
final class EmployerDestination {
    private EmployerDestination() {}

    static NormalizedJob resolve(PlatformKind kind, NormalizedJob listing, BoardAdapter.CrawlContext context) {
        NormalizedJob.Builder result = listing.toBuilder().applicationUrl(null);
        boolean hostedListing = kind == PlatformKind.ARBEITNOW || kind == PlatformKind.ADZUNA;
        String start = hostedListing ? listing.sourceUrl() : listing.applicationUrl();
        if (start == null && kind == PlatformKind.FREEHIRE) start = listing.sourceUrl();
        if (start == null) return result.build();

        try {
            SafeHttpClient.Page page = context.http().getPage(URI.create(start), SafeHttpClient.Accept.HTML);
            Document doc = Parsing.html(page.body(), page.uri().toString());
            if (kind == PlatformKind.ARBEITNOW && JobIdentity.isJobBoardUrl(page.uri().toString())) {
                Set<String> targets = new LinkedHashSet<>();
                for (Element link : doc.select("a[href]:has([data-apply-button]), a[data-apply-button][href]")) {
                    String href = Normalize.httpUrlOrNull(link.absUrl("href"));
                    if (href != null) targets.add(href);
                }
                if (targets.size() != 1) return result.build();
                page = context.http().getPage(URI.create(targets.iterator().next()), SafeHttpClient.Accept.HTML);
                doc = Parsing.html(page.body(), page.uri().toString());
            }
            String destination = page.uri().toString();
            if (JobIdentity.isJobBoardUrl(destination) || page.uri().getPath().matches("/?")) return result.build();

            List<JsonNode> postings = Parsing.jsonLdJobPostings(doc);
            String employer = JobIdentity.employerKey(listing.employerName());
            if (employer == null) return result.build();
            if (postings.size() == 1) {
                JsonNode posting = postings.get(0);
                NormalizedJob detail = Parsing.fromJsonLd(posting, listing.externalId(), context.now()).build();
                if (!sameTitle(listing.title(), detail.title()) || !employer.equals(JobIdentity.employerKey(detail.employerName()))) {
                    return result.build();
                }
                if (Boolean.FALSE.equals(detail.active())) return result.active(false).build();
                if (posting.hasNonNull("validThrough") && Normalize.parseInstant(Parsing.text(posting, "validThrough")) == null) {
                    return result.build();
                }
                if (JobIdentity.atsKey(destination) != null || isEmployerHost(page.uri(), posting)) {
                    return result.applicationUrl(destination).build();
                }
            } else if (postings.isEmpty() && JobIdentity.atsKey(destination) != null) {
                // Some ATS pages omit JSON-LD. Require both the vacancy heading and employer on that page.
                boolean matchingHeading = doc.select("h1").stream().anyMatch(h -> sameTitle(listing.title(), h.text()));
                String pageText = (doc.title() + " " + doc.text()).toLowerCase(Locale.ROOT);
                if (matchingHeading && listing.employerName() != null
                        && pageText.contains(listing.employerName().toLowerCase(Locale.ROOT))) {
                    return result.applicationUrl(destination).build();
                }
            }
            return result.build();
        } catch (SafeHttpClient.FetchException e) {
            if (e.category() == FailureCategory.NOT_FOUND) return result.active(false).build();
            throw e;
        }
    }

    private static boolean sameTitle(String expected, String actual) {
        return expected != null && actual != null && expected.strip().replaceAll("\\s+", " ")
                .equalsIgnoreCase(actual.strip().replaceAll("\\s+", " "));
    }

    private static boolean isEmployerHost(URI destination, JsonNode posting) {
        for (String field : List.of("url", "sameAs")) {
            String url = Normalize.httpUrlOrNull(Parsing.textAt(posting, "/hiringOrganization/" + field));
            if (url == null) continue;
            String official = Parsing.host(URI.create(url)).replaceFirst("^www\\.", "");
            String actual = Parsing.host(destination);
            if (!official.isEmpty() && (actual.equals(official) || actual.endsWith("." + official))) return true;
        }
        return false;
    }
}

