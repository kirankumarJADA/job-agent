package com.personal.jobagent.discovery.platform;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static com.personal.jobagent.discovery.platform.FixtureHttp.*;
import static org.assertj.core.api.Assertions.*;

class EmployerDestinationTest {
    private static final String REFERRAL = "https://www.adzuna.co.uk/land/ad/123";
    private static final String EMPLOYER = "https://careers.acme.example/openings/42";
    private static final NormalizedJob JOB = NormalizedJob.builder("123", "Engineer")
            .employer("Acme Ltd").sourceUrl(REFERRAL).build();

    private static String page(String org, String title, String validThrough) {
        return """
                <script type="application/ld+json">
                {"@type":"JobPosting","title":"%s","hiringOrganization":{"name":"%s","sameAs":"https://acme.example"},
                 "validThrough":"%s"}
                </script>
                """.formatted(title, org, validThrough);
    }

    @ParameterizedTest
    @CsvSource({
            "Acme,Engineer,2027-01-01,true",
            "Different employer,Engineer,2027-01-01,false",
            "Acme,Different role,2027-01-01,false",
            "Acme,Engineer,unknown,false"
    })
    void verifiesTheEmployerVacancyBehindTheReferral(String employer, String title, String until, boolean accepted) {
        FixtureHttp replay = new FixtureHttp().on("GET", REFERRAL, redirect(EMPLOYER))
                .on("GET", EMPLOYER, html(page(employer, title, until)));
        var result = EmployerDestination.resolve(PlatformKind.ADZUNA, JOB, replay.context());
        assertThat(result.sourceUrl()).isEqualTo(REFERRAL);
        assertThat(result.applicationUrl()).isEqualTo(accepted ? EMPLOYER : null);
    }

    @Test
    void aCustomDomainUsingAVendorPathStillNeedsEmployerDomainEvidence() {
        String other = "https://listings.example/jobs/Careers/1234567890123";
        var replay = new FixtureHttp().on("GET", REFERRAL, redirect(other))
                .on("GET", other, html(page("Acme", "Engineer", "2027-01-01")));
        assertThat(EmployerDestination.check(PlatformKind.ADZUNA, JOB, replay.context()).outcome())
                .isEqualTo(EmployerDestination.Outcome.UNVERIFIED);
    }

    @Test
    void distinguishesExpiryRemovalAndTransientFailure() {
        for (var response : java.util.List.of(status(410), html(page("Acme", "Engineer", "2024-01-01")))) {
            FixtureHttp replay = new FixtureHttp().on("GET", REFERRAL, redirect(EMPLOYER)).on("GET", EMPLOYER, response);
            var result = EmployerDestination.resolve(PlatformKind.ADZUNA, JOB, replay.context());
            assertThat(result.active()).isFalse();
            assertThat(result.applicationUrl()).isNull();
        }
        FixtureHttp outage = new FixtureHttp().on("GET", REFERRAL, status(503));
        assertThatThrownBy(() -> EmployerDestination.resolve(PlatformKind.ADZUNA, JOB, outage.context()))
                .isInstanceOf(SafeHttpClient.FetchException.class);
    }

    @Test
    void reportsEachOutcomeSoTheRunCanCountIt() {
        var resolved = EmployerDestination.check(PlatformKind.ADZUNA, JOB, new FixtureHttp()
                .on("GET", REFERRAL, redirect(EMPLOYER)).on("GET", EMPLOYER, html(page("Acme", "Engineer", "2027-01-01"))).context());
        assertThat(resolved.outcome()).isEqualTo(EmployerDestination.Outcome.RESOLVED);
        var closed = EmployerDestination.check(PlatformKind.ADZUNA, JOB, new FixtureHttp()
                .on("GET", REFERRAL, status(410)).context());
        assertThat(closed.outcome()).isEqualTo(EmployerDestination.Outcome.CLOSED);
        var unverified = EmployerDestination.check(PlatformKind.ADZUNA, JOB, new FixtureHttp()
                .on("GET", REFERRAL, redirect(EMPLOYER)).on("GET", EMPLOYER, html("<h1>Engineer</h1>")).context());
        assertThat(unverified.outcome()).isEqualTo(EmployerDestination.Outcome.UNVERIFIED);
        assertThat(unverified.job().applicationUrl()).isNull();
    }

    @Test
    void aRefusalFromOneEmployerSiteConcernsOnlyThatListing() {
        for (int refusal : new int[] {403, 429, 503}) {
            FixtureHttp replay = new FixtureHttp().on("GET", REFERRAL, redirect(EMPLOYER)).on("GET", EMPLOYER, status(refusal));
            var result = EmployerDestination.check(PlatformKind.ADZUNA, JOB, replay.context());
            assertThat(result.outcome()).as("HTTP " + refusal).isEqualTo(EmployerDestination.Outcome.DESTINATION_UNREACHABLE);
            assertThat(result.job().applicationUrl()).isNull();
            assertThat(result.job().active()).as("an unreachable page is not evidence the vacancy closed").isNotEqualTo(Boolean.FALSE);
            assertThat(result.job().sourceUrl()).isEqualTo(REFERRAL);
        }
    }

    @Test
    void aRefusalFromTheAggregatorItselfStillStopsTheRunAndNamesTheHost() {
        for (int refusal : new int[] {403, 429}) {
            FixtureHttp replay = new FixtureHttp().on("GET", REFERRAL, status(refusal));
            assertThatThrownBy(() -> EmployerDestination.check(PlatformKind.ADZUNA, JOB, replay.context()))
                    .isInstanceOfSatisfying(SafeHttpClient.FetchException.class,
                            e -> assertThat(e.uri()).hasToString(REFERRAL));
        }
    }

    // FreeHire referrals observed live on 2026-12-01 redirect in one hop to an ATS, to LinkedIn or to WhatJobs.
    private static final String FREEHIRE_REFERRAL = "https://freehire.me/api/v1/go/engineer-acme-x1?src=web";
    private static final NormalizedJob FREEHIRE_JOB = NormalizedJob.builder("engineer-acme-x1", "Engineer")
            .employer("Acme Ltd").sourceUrl(FREEHIRE_REFERRAL).build();

    @Test
    void aLinkedInJobPageIsNeverTheEmployerDestinationEvenWithMatchingJsonLd() {
        String linkedIn = "https://www.linkedin.com/jobs/view/4494893061/";
        String linkedInPosting = """
                <script type="application/ld+json">
                {"@type":"JobPosting","title":"Engineer","hiringOrganization":{"name":"Acme",
                 "sameAs":"https://www.linkedin.com/company/acme"},"validThrough":"2027-01-01"}
                </script>""";
        var result = EmployerDestination.check(PlatformKind.FREEHIRE, FREEHIRE_JOB, new FixtureHttp()
                .on("GET", FREEHIRE_REFERRAL, redirect(linkedIn)).on("GET", linkedIn, html(linkedInPosting)).context());
        assertThat(result.outcome()).isEqualTo(EmployerDestination.Outcome.THIRD_PARTY_JOB_SITE);
        assertThat(result.job().applicationUrl()).isNull();
    }

    @Test
    void aPageOnASocialSiteIsNotTheEmployersOwnDomainEvenWhenItsProfileSaysSo() {
        // Before the fix, sameAs pointing at the employer's Facebook profile made www.facebook.com its "own" host.
        String facebookJob = "https://www.facebook.com/acme/jobs/42";
        String postingNamingItsProfile = """
                <script type="application/ld+json">
                {"@type":"JobPosting","title":"Engineer","hiringOrganization":{"name":"Acme",
                 "sameAs":"https://www.facebook.com/acme"},"validThrough":"2027-01-01"}
                </script>""";
        var result = EmployerDestination.check(PlatformKind.ADZUNA, JOB, new FixtureHttp()
                .on("GET", REFERRAL, redirect(facebookJob)).on("GET", facebookJob, html(postingNamingItsProfile)).context());
        assertThat(result.outcome()).isEqualTo(EmployerDestination.Outcome.UNVERIFIED);
        assertThat(result.job().applicationUrl()).isNull();
    }

    @Test
    void anotherBoardRefusingOrLosingThePageNeitherStopsTheRunNorClosesTheVacancy() {
        String linkedIn = "https://www.linkedin.com/jobs/view/4496726281/";
        for (int refusal : new int[] {429, 404}) {
            var result = EmployerDestination.check(PlatformKind.FREEHIRE, FREEHIRE_JOB, new FixtureHttp()
                    .on("GET", FREEHIRE_REFERRAL, redirect(linkedIn)).on("GET", linkedIn, status(refusal)).context());
            assertThat(result.outcome()).as("HTTP " + refusal).isEqualTo(EmployerDestination.Outcome.THIRD_PARTY_JOB_SITE);
            assertThat(result.job().active()).as("HTTP " + refusal).isNotEqualTo(Boolean.FALSE);
        }
        String whatJobs = "https://uk.whatjobs.com/pub_api__cpl__650685304__7082";
        var whatJobsLanding = EmployerDestination.check(PlatformKind.FREEHIRE, FREEHIRE_JOB, new FixtureHttp()
                .on("GET", FREEHIRE_REFERRAL, redirect(whatJobs)).on("GET", whatJobs, html("<h1>Engineer</h1>")).context());
        assertThat(whatJobsLanding.outcome()).isEqualTo(EmployerDestination.Outcome.THIRD_PARTY_JOB_SITE);
    }

    @Test
    void aFreeHireRecordsOwnAtsRefusingIsThatListingsProblemButFreeHireRefusingStopsTheRun() {
        String ats = "https://acme.zohorecruit.com/jobs/Careers/1";
        NormalizedJob withAts = FREEHIRE_JOB.toBuilder().applicationUrl(ats).build();
        var refused = EmployerDestination.check(PlatformKind.FREEHIRE, withAts,
                new FixtureHttp().on("GET", ats, status(403)).context());
        assertThat(refused.outcome()).isEqualTo(EmployerDestination.Outcome.DESTINATION_UNREACHABLE);

        FixtureHttp freeHireRateLimited = new FixtureHttp().on("GET", FREEHIRE_REFERRAL, status(429));
        assertThatThrownBy(() -> EmployerDestination.check(PlatformKind.FREEHIRE, FREEHIRE_JOB, freeHireRateLimited.context()))
                .isInstanceOfSatisfying(SafeHttpClient.FetchException.class,
                        e -> assertThat(e.category()).isEqualTo(FailureCategory.RATE_LIMITED));
    }

    @Test
    void rejectsOtherJobBoardsAndResultsPagesEvenIfTheyEmbedMatchingPostings() {
        String matching = page("Acme", "Engineer", "2027-01-01");
        for (String other : java.util.List.of("https://freehire.me/jobs/42", "https://www.arbeitnow.fr/jobs/42",
                "https://careers.unrelated.example/openings/42", "https://careers.acme.example/")) {
            var replay = new FixtureHttp().on("GET", REFERRAL, redirect(other)).on("GET", other, html(matching));
            assertThat(EmployerDestination.resolve(PlatformKind.ADZUNA, JOB, replay.context()).applicationUrl()).isNull();
        }
        var replay = new FixtureHttp().on("GET", REFERRAL, redirect(EMPLOYER))
                .on("GET", EMPLOYER, html(matching + matching));
        assertThat(EmployerDestination.resolve(PlatformKind.ADZUNA, JOB, replay.context()).applicationUrl()).isNull();
    }
}

