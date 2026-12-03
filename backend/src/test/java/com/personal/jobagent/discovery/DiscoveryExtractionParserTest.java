package com.personal.jobagent.discovery;

import com.personal.jobagent.discovery.platform.EmployerDestination;
import com.personal.jobagent.discovery.platform.FixtureHttp;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class DiscoveryExtractionParserTest {

    @Test
    void extractsGreenhouseEmployerFromRemixContextWithoutGuessingFromSlug() {
        String url = "https://job-boards.greenhouse.io/freenow/jobs/8113604";
        String html = """
                <html>
                <head>
                  <link rel="canonical" href="http://job-boards.greenhouse.io/freenow/jobs/8113604">
                  <meta property="og:title" content="Account Manager, Hospitality Sales">
                  <meta property="og:url" content="https://job-boards.greenhouse.io/freenow/jobs/8113604">
                  <title>Job Application for Account Manager, Hospitality Sales at Freenow by Lyft</title>
                </head>
                <body>
                  <h1>Account Manager, Hospitality Sales</h1>
                  <script>window.__remixContext = {"state":{"loaderData":{"root":{},"routes/$url_token_.jobs_.$job_post_id":{"jobPost":{"title":"Account Manager, Hospitality Sales","company_name":"Freenow by Lyft","job_post_location":"Warszawa, Poland","published_at":"2026-10-12T07:20:31-04:00","public_url":"https://job-boards.greenhouse.io/freenow/jobs/8113604","content":"<p>Build partnerships in Warsaw.</p>"}}}}};</script>
                </body>
                </html>
                """;

        ScraperProvider.ExtractedJob job = DiscoveryExtractionParser.fromHtml(html, url, "our-own-scraper", 0.70);

        assertThat(job).isNotNull();
        assertThat(job.title()).isEqualTo("Account Manager, Hospitality Sales");
        assertThat(job.company()).isEqualTo("Freenow by Lyft");
        assertThat(job.location()).isEqualTo("Warszawa, Poland");
        assertThat(job.description()).contains("Build partnerships in Warsaw.");
        assertThat(job.postedAt()).isEqualTo(Instant.parse("2026-10-12T11:20:31Z"));
        assertThat(job.applicationUrl()).isEqualTo(url);
        assertThat(job.externalJobId()).isEqualTo("8113604");

        FixtureHttp verifyHttp = new FixtureHttp().on("GET", url, FixtureHttp.html(html));
        String verified = EmployerDestination.verifyExtracted(
                job.title(), job.company(), job.applicationUrl(), job.sourceUrl(), verifyHttp.client());
        assertThat(verified).isEqualTo(url);
    }

    @Test
    void extractsGreenhouseEmployerFromCorroboratedTitleAndOgTitleWithoutGuessingRoleWords() throws Exception {
        try (var in = getClass().getResourceAsStream("/discovery/greenhouse-monzo-job.html")) {
            assertThat(in).isNotNull();
            String monzoHtml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            ScraperProvider.ExtractedJob monzo = DiscoveryExtractionParser.fromHtml(
                    monzoHtml, "https://job-boards.greenhouse.io/monzo/jobs/8200681", "our-own-scraper", 0.70);
            assertThat(monzo).isNotNull();
            assertThat(monzo.title()).isEqualTo("Operational Tax, Senior Manager");
            assertThat(monzo.company()).isEqualTo("Monzo");
            assertThat(monzo.applicationUrl()).isEqualTo("https://job-boards.greenhouse.io/monzo/jobs/8200681");
        }

        // Role title itself contains " at " — matching against og:title avoids misparsing "at Night" as company.
        String ambiguousRoleHtml = """
                <html><head>
                  <title>Job Application for Site Engineer at Scale at Acme Robotics</title>
                  <meta property="og:title" content="Site Engineer at Scale">
                </head><body><h1>Site Engineer at Scale</h1></body></html>
                """;
        ScraperProvider.ExtractedJob job = DiscoveryExtractionParser.fromHtml(
                ambiguousRoleHtml, "https://boards.greenhouse.io/acmerobotics/jobs/991", "our-own-scraper", 0.70);
        assertThat(job).isNotNull();
        assertThat(job.company()).isEqualTo("Acme Robotics");
    }

    @Test
    void rejectsAmbiguousConflictingOrGenericGreenhouseIdentitiesSafely() {
        // 1. Index page without /jobs/{id} must never infer employer for ingestion
        String indexHtml = """
                <html><head><title>Jobs at Freenow by Lyft</title>
                <meta property="og:title" content="Freenow by Lyft"></head>
                <body><h1>Current openings at Freenow</h1></body></html>
                """;
        ScraperProvider.ExtractedJob indexJob = DiscoveryExtractionParser.fromHtml(
                indexHtml, "https://job-boards.greenhouse.io/freenow", "our-own-scraper", 0.70);
        assertThat(indexJob).isNotNull();
        assertThat(indexJob.company()).isNull();

        // 2. Uncorroborated title containing "at" without og:title/h1 match must not guess from suffix
        String uncorroborated = """
                <html><head><title>Engineer at Night</title></head><body><p>Details</p></body></html>
                """;
        ScraperProvider.ExtractedJob noGuess = DiscoveryExtractionParser.fromHtml(
                uncorroborated, "https://boards.greenhouse.io/someboard/jobs/123", "our-own-scraper", 0.70);
        assertThat(noGuess).isNotNull();
        assertThat(noGuess.company()).isNull();

        // 3. Generic brand or conflicting employer evidence must be rejected (null company)
        String conflicting = """
                <html><head>
                  <title>Job Application for Backend Engineer at Alpha Corp</title>
                  <meta property="og:title" content="Backend Engineer">
                </head><body>
                  <h1>Backend Engineer</h1>
                  <span class="company-name">at Beta Corp</span>
                </body></html>
                """;
        ScraperProvider.ExtractedJob conflictJob = DiscoveryExtractionParser.fromHtml(
                conflicting, "https://boards.greenhouse.io/alpha/jobs/456", "our-own-scraper", 0.70);
        assertThat(conflictJob).isNotNull();
        assertThat(conflictJob.company()).isNull();

        String genericBrand = """
                <html><head>
                  <title>Job Application for Backend Engineer at Greenhouse</title>
                  <meta property="og:title" content="Backend Engineer">
                </head><body><h1>Backend Engineer</h1></body></html>
                """;
        ScraperProvider.ExtractedJob genericJob = DiscoveryExtractionParser.fromHtml(
                genericBrand, "https://boards.greenhouse.io/gh/jobs/789", "our-own-scraper", 0.70);
        assertThat(genericJob).isNotNull();
        assertThat(genericJob.company()).isNull();
    }
}
