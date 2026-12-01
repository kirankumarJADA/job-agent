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

