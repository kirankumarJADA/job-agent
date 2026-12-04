package com.personal.jobagent.discovery;

import com.personal.jobagent.discovery.platform.BoardAdapter;
import com.personal.jobagent.discovery.platform.FailureCategory;
import com.personal.jobagent.discovery.platform.PlatformKind;
import com.personal.jobagent.discovery.platform.PlatformRegistry;
import com.personal.jobagent.discovery.platform.SafeHttpClient;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LIVE, opt-in ({@code mvn verify -Dlive.discovery=true -Dit.test=GenericImporterLiveIT}): the generic URL importer
 * ({@code POST /discovery/run?url=…}, {@link DiscoveryOrchestrator#discover}) against real public pages and real
 * PostgreSQL.
 *
 * <p>An employer vacancy is imported only with its verified destination, and the page the importer was given is
 * kept as provenance. A careers index is never itself made a vacancy or an application destination: anything
 * imported from one must be one of that employer's own verified postings.
 *
 * <p>Each vacancy is whichever posting is open on the employer's public board when the test runs, as Robin's own
 * adapter for that platform lists it, so nothing is fixed in advance or invented. Jobvite and Lever publish JSON-LD
 * {@code JobPosting}; Greenhouse pages carry legitimate page-level employer evidence even when JSON-LD is omitted.
 * jobs.jobvite.com publishes no robots.txt; jobs.lever.co's robots.txt shuts out named AI crawlers but allows every
 * other crawler, Robin included; job-boards.greenhouse.io allows crawling.
 */
@Tag("live")
@EnabledIfSystemProperty(named = "live.discovery", matches = "true",
        disabledReason = "Live generic import runs only with -Dlive.discovery=true")
@SpringBootTest(properties = {"app.discovery.scheduler-enabled=false"})
@Testcontainers
class GenericImporterLiveIT {

    private static final Pattern EGNYTE_POSTING =
            Pattern.compile("^https://jobs\\.jobvite\\.com/egnyte/job/([A-Za-z0-9]+)([/?#].*)?$");
    private static final Pattern PALANTIR_POSTING =
            Pattern.compile("^https://jobs\\.lever\\.co/palantir/([0-9a-f-]{36})([/?#].*)?$");
    private static final Pattern FREENOW_POSTING =
            Pattern.compile("^https://job-boards(\\.eu)?\\.greenhouse\\.io/freenow/jobs/(\\d+)([/?#].*)?$");

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private DiscoveryOrchestrator orchestrator;
    @Autowired private PlatformRegistry registry;

    private UUID companySite(String label) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy)
                values (?, 'COMPANY_SITE', ?, ?, '{"discovery": true}', 'DISCOVERY_ONLY')
                """, id, "live-" + id, label);
        return id;
    }

    private List<Map<String, Object>> jobsFrom(UUID source) {
        return jdbc.queryForList("select title, application_url, canonical_url from jobs where source_id = ?", source);
    }

    /** The first posting open right now on an employer's public board, as Robin's adapter for it lists the board. */
    private String openPosting(PlatformKind kind, String board) {
        BoardAdapter adapter = registry.adapter(kind).orElseThrow();
        SafeHttpClient http = SafeHttpClient.live(SafeHttpClient.Settings.defaults()
                .withMaxRequests(8).withMinInterval(300).withTimeout(Duration.ofSeconds(25)));
        BoardAdapter.ListingResult listing = adapter.list(adapter.parseIdentifier(board),
                new BoardAdapter.CrawlContext(http, 1, Instant.now(), null));
        assertThat(listing.failure() == null || listing.failure() == FailureCategory.BUDGET_EXHAUSTED)
                .as(kind + " board " + board + ": " + listing.failure() + " " + listing.failureDetail()).isTrue();
        Assumptions.assumeFalse(listing.entries().isEmpty(), board + " has no open " + kind + " posting right now");
        return listing.entries().get(0).jobUrl();
    }

    static Stream<Arguments> employerBoards() {
        return Stream.of(
                Arguments.of(PlatformKind.JOBVITE, "egnyte", EGNYTE_POSTING),
                Arguments.of(PlatformKind.LEVER, "palantir", PALANTIR_POSTING),
                Arguments.of(PlatformKind.GREENHOUSE, "freenow", FREENOW_POSTING));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("employerBoards")
    void aLiveEmployerVacancyIsImportedWithItsVerifiedDestinationAndItsProvenance(PlatformKind kind, String board,
                                                                                  Pattern employerPosting) {
        String vacancy = openPosting(kind, board);
        Matcher posting = employerPosting.matcher(vacancy);
        assertThat(posting.matches()).as("listed posting " + vacancy).isTrue();
        String jobId = posting.group(1);
        UUID source = companySite(board + " vacancy (live test)");

        DiscoveryOrchestrator.DiscoveryRun run = orchestrator.discover(source, "CAREERS", vacancy);
        List<Map<String, Object>> rows = jobsFrom(source);
        System.out.println("LIVE generic import of " + vacancy + ": ingested=" + run.ingested().size()
                + " errors=" + run.errors() + " rows=" + rows);

        assertThat(rows).as("the open vacancy must be imported").anySatisfy(row -> {
            assertThat(String.valueOf(row.get("application_url"))).matches(employerPosting).contains(jobId);
            assertThat(row.get("canonical_url")).as("the page the importer was given is kept as provenance").isEqualTo(vacancy);
        });
        // Postings the importer reached by following links are held to the same rule: the employer's own verified pages.
        assertThat(rows).allSatisfy(row ->
                assertThat(String.valueOf(row.get("application_url"))).matches(employerPosting));
    }

    static Stream<Arguments> careersIndexes() {
        return Stream.of(
                Arguments.of("https://jobs.jobvite.com/egnyte/jobs", EGNYTE_POSTING),
                Arguments.of("https://jobs.lever.co/palantir", PALANTIR_POSTING),
                Arguments.of("https://job-boards.greenhouse.io/freenow", FREENOW_POSTING));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("careersIndexes")
    void aLiveCareersIndexIsNeverMadeAVacancyOrAnApplicationDestination(String index, Pattern employerPosting) {
        UUID source = companySite("careers index " + index + " (live test)");

        DiscoveryOrchestrator.DiscoveryRun run = orchestrator.discover(source, "CAREERS", index);
        List<Map<String, Object>> rows = jobsFrom(source);
        System.out.println("LIVE generic import of " + index + ": ingested=" + run.ingested().size()
                + " errors=" + run.errors() + " rows=" + rows);

        // Only the employer's own verified postings may come out of an index; the index is never where to apply.
        assertThat(rows).allSatisfy(row ->
                assertThat(String.valueOf(row.get("application_url"))).matches(employerPosting));
        assertThat(rows).noneMatch(row -> {
            String url = String.valueOf(row.get("application_url"));
            return url.equals(index) || url.equals(index + "/") || url.startsWith(index + "?") || url.startsWith(index + "/?");
        });
    }
}
