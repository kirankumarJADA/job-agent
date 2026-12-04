package com.personal.jobagent.discovery.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.personal.jobagent.discovery.platform.adapters.SinglePayloadAdapters;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Verifies the page behind an aggregator referral using the run's guarded HTTP budget.
 *
 * <p>An aggregator's own listing or tracking redirect is provenance ({@link NormalizedJob#sourceUrl()}), never the
 * employer's application destination. A destination is accepted only when the page it lands on is the same vacancy
 * at the same employer: one JSON-LD {@code JobPosting} with the listing's title and employer, hosted on a known ATS or
 * on the hiring organisation's own domain (or, on a known ATS without JSON-LD, the vacancy heading and employer name).
 * Anything else leaves {@link NormalizedJob#applicationUrl()} null. No URL is ever constructed or guessed.
 */
public final class EmployerDestination {
    private EmployerDestination() {}

    /** What the bounded check found for one listing. */
    enum Outcome {
        /** The employer's own vacancy page was verified and is the application destination. */
        RESOLVED,
        /** The referral or the vacancy is gone (HTTP 404/410) or the posting says it is closed or expired. */
        CLOSED,
        /** The landing page could not be shown to be this vacancy at this employer. */
        UNVERIFIED,
        /** The referral led to another job board or network (e.g. LinkedIn, WhatJobs), not to the employer. */
        THIRD_PARTY_JOB_SITE,
        /** The employer's site refused or failed this one request; the next run checks again. */
        DESTINATION_UNREACHABLE
    }

    record Result(NormalizedJob job, Outcome outcome) {}

    static NormalizedJob resolve(PlatformKind kind, NormalizedJob listing, BoardAdapter.CrawlContext context) {
        return check(kind, listing, context).job();
    }

    static Result check(PlatformKind kind, NormalizedJob listing, BoardAdapter.CrawlContext context) {
        boolean hostedListing = kind == PlatformKind.ARBEITNOW || kind == PlatformKind.ADZUNA;
        String start = hostedListing ? listing.sourceUrl() : listing.applicationUrl();
        if (start == null && kind == PlatformKind.FREEHIRE) start = listing.sourceUrl();
        return checkPage(listing, context, start, kind == PlatformKind.ARBEITNOW);
    }

    /** Generic extractors can propose a URL. Only the final employer vacancy page can confirm it. */
    public static String verifyExtracted(String title, String employer, String candidate, String source, SafeHttpClient http) {
        String start = Normalize.httpUrlOrNull(candidate);
        if (start == null || JobIdentity.employerKey(employer) == null) return null;
        NormalizedJob listing = NormalizedJob.builder(null, title).employer(employer).sourceUrl(source).build();
        var context = new BoardAdapter.CrawlContext(http, 1, null, employer);
        return checkPage(listing, context, start, false).job().applicationUrl();
    }

    private static Result checkPage(NormalizedJob listing, BoardAdapter.CrawlContext context, String start,
                                    boolean followArbeitnowButton) {
        NormalizedJob.Builder result = listing.toBuilder().applicationUrl(null);
        if (start == null) return new Result(result.build(), Outcome.UNVERIFIED);

        try {
            SafeHttpClient.Page page = context.http().getPage(URI.create(start), SafeHttpClient.Accept.HTML);
            Document doc = Parsing.html(page.body(), page.uri().toString());
            if (followArbeitnowButton && JobIdentity.isJobBoardUrl(page.uri().toString())) {
                Set<String> targets = new LinkedHashSet<>();
                for (Element link : doc.select("a[href]:has([data-apply-button]), a[data-apply-button][href]")) {
                    String href = Normalize.httpUrlOrNull(link.absUrl("href"));
                    if (href != null) targets.add(href);
                }
                if (targets.size() != 1) return new Result(result.build(), Outcome.UNVERIFIED);
                page = context.http().getPage(URI.create(targets.iterator().next()), SafeHttpClient.Accept.HTML);
                doc = Parsing.html(page.body(), page.uri().toString());
            }
            String destination = page.uri().toString();
            if (JobIdentity.isThirdPartyJobSite(destination)) return new Result(result.build(), Outcome.THIRD_PARTY_JOB_SITE);
            if (page.uri().getPath().matches("/?")) return new Result(result.build(), Outcome.UNVERIFIED);

            String atsKey = JobIdentity.atsKey(destination);
            // Zoho's identity also spans custom employer domains. Its path alone cannot establish who hosts a page.
            boolean providerHosted = atsKey != null && (!atsKey.startsWith("zoho_recruit:")
                    || SinglePayloadAdapters.ZohoRecruit.isProviderHost(page.uri()));
            List<JsonNode> postings = Parsing.jsonLdJobPostings(doc);
            String employer = JobIdentity.employerKey(listing.employerName());
            if (employer == null) return new Result(result.build(), Outcome.UNVERIFIED);
            if (postings.size() == 1) {
                JsonNode posting = postings.get(0);
                NormalizedJob detail = Parsing.fromJsonLd(posting, listing.externalId(), context.now()).build();
                if (!sameTitle(listing.title(), detail.title()) || !employer.equals(JobIdentity.employerKey(detail.employerName()))) {
                    return new Result(result.build(), Outcome.UNVERIFIED);
                }
                if (Boolean.FALSE.equals(detail.active())) return new Result(result.active(false).build(), Outcome.CLOSED);
                if (posting.hasNonNull("validThrough") && Normalize.parseInstant(Parsing.text(posting, "validThrough")) == null) {
                    return new Result(result.build(), Outcome.UNVERIFIED);
                }
                if (providerHosted || isEmployerHost(page.uri(), posting)) {
                    return new Result(result.applicationUrl(destination).build(), Outcome.RESOLVED);
                }
            } else if (postings.isEmpty() && providerHosted) {
                // Some ATS pages omit JSON-LD. Require both the vacancy heading and employer on that page.
                boolean matchingHeading = doc.select("h1").stream().anyMatch(h -> sameTitle(listing.title(), h.text()));
                String pageText = (doc.title() + " " + doc.text()).toLowerCase(Locale.ROOT);
                if (matchingHeading && listing.employerName() != null
                        && pageText.contains(listing.employerName().toLowerCase(Locale.ROOT))) {
                    return new Result(result.applicationUrl(destination).build(), Outcome.RESOLVED);
                }
            }
            return new Result(result.build(), Outcome.UNVERIFIED);
        } catch (SafeHttpClient.FetchException e) {
            // The run's request budget and deadline, and any failure of the aggregator's own site, end the run as
            // before. A refusal elsewhere concerns this one listing only.
            if (e.category() == FailureCategory.TIMEOUT || e.category() == FailureCategory.BUDGET_EXHAUSTED) throw e;
            URI failed = e.uri();
            // The aggregator's own site is the one its listing came from (Adzuna's redirect, Arbeitnow's page,
            // FreeHire's referral). FreeHire's start URL may be the employer's ATS, which is not that site.
            String sourceSite = listing.sourceUrl() != null && JobIdentity.isJobBoardUrl(listing.sourceUrl())
                    ? listing.sourceUrl() : null;
            if (failed == null || (sourceSite != null && sameSite(failed, URI.create(sourceSite)))) {
                if (e.category() == FailureCategory.NOT_FOUND) return new Result(result.active(false).build(), Outcome.CLOSED);
                throw e;
            }
            // Another board refusing (LinkedIn answers bots with 429) or missing a page says nothing about the vacancy.
            if (JobIdentity.isThirdPartyJobSite(failed.toString())) return new Result(result.build(), Outcome.THIRD_PARTY_JOB_SITE);
            if (e.category() == FailureCategory.NOT_FOUND) return new Result(result.active(false).build(), Outcome.CLOSED);
            return new Result(result.build(), Outcome.DESTINATION_UNREACHABLE);
        }
    }

    private static boolean sameSite(URI a, URI b) {
        String x = Parsing.host(a).replaceFirst("^www\\.", "");
        String y = Parsing.host(b).replaceFirst("^www\\.", "");
        return !x.isEmpty() && (x.equals(y) || x.endsWith("." + y) || y.endsWith("." + x));
    }

    private static boolean sameTitle(String expected, String actual) {
        return expected != null && actual != null && expected.strip().replaceAll("\\s+", " ")
                .equalsIgnoreCase(actual.strip().replaceAll("\\s+", " "));
    }

    /** Profile pages that name an organisation without being its own site (a LinkedIn company page, for example). */
    private static final List<String> PROFILE_SITES = List.of("linkedin.com", "facebook.com", "twitter.com", "x.com",
            "instagram.com", "youtube.com", "tiktok.com", "crunchbase.com", "wikipedia.org", "glassdoor.com");

    private static boolean isEmployerHost(URI destination, JsonNode posting) {
        for (String field : List.of("url", "sameAs")) {
            String url = Normalize.httpUrlOrNull(Parsing.textAt(posting, "/hiringOrganization/" + field));
            if (url == null || JobIdentity.isThirdPartyJobSite(url)) continue;
            String official = Parsing.host(URI.create(url)).replaceFirst("^www\\.", "");
            if (PROFILE_SITES.stream().anyMatch(s -> official.equals(s) || official.endsWith("." + s))) continue;
            String actual = Parsing.host(destination);
            if (!official.isEmpty() && (actual.equals(official) || actual.endsWith("." + official))) return true;
        }
        return false;
    }
}
