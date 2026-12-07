package com.personal.jobagent.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.personal.jobagent.events.OutboxProcessor;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Stage 2: the Job Sources page's "Run discovery" (POST /api/v1/sources/{id}/health-check) is a bounded sample,
 * proven end to end on real PostgreSQL with a whole-board Greenhouse listing served by a local stub, maintenance
 * mode ON and an active V052 exclusion batch, as on production:
 * <ul>
 *   <li>a health check processes at most 5 of the board's 12 postings and writes at most 5 job.discovered events,
 *       every one above the V052 watermark, none published while maintenance mode pauses dispatch;</li>
 *   <li>it never marks this source's other postings missing or soft-deletes their jobs;</li>
 *   <li>a repeated health check samples the same window (the scan cursor is never moved);</li>
 *   <li>a MANUAL run still ingests the whole board and reconciles missing postings.</li>
 * </ul>
 * No test touches the public internet.
 */
@SpringBootTest(properties = {
        "spring.flyway.placeholders.remove_seed_dev_account=false",
        "app.security.operator-emails=dev@example.local",
        "app.maintenance.enabled=true",
        "app.discovery.scheduler-enabled=false",
        "app.discovery.identity-backfill-enabled=false",
        "app.discovery.maintenance-enabled=false"})
@AutoConfigureMockMvc
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BoundedHealthCheckIT {

    private static final String ORG = "bounded-board";
    private static final UUID SOURCE_ID = UUID.fromString("00000000-0000-7000-8000-00000000ff05");
    private static final String LABEL = "it-historical-discovery";
    private static final int BOARD_SIZE = 12;
    private static final int SAMPLE = 5;
    private static final List<String> OLD = List.of("old-1", "old-2", "old-3");

    private static HttpServer boardApi;
    private static String boardPayload;
    private static long watermark;
    private static int excludedAtStart;

    static {
        try {
            boardPayload = board();
            boardApi = HttpServer.create(new java.net.InetSocketAddress(0), 0);
            boardApi.createContext("/", exchange -> {
                byte[] body = boardPayload.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
            });
            boardApi.start();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll static void stopStub() {
        if (boardApi != null) boardApi.stop(0);
        System.clearProperty("greenhouse.board-api-base");
    }

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        System.setProperty("greenhouse.board-api-base", "http://localhost:" + boardApi.getAddress().getPort());
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private OutboxProcessor outbox;
    private static MockHttpSession session;

    /** A Greenhouse board API response with BOARD_SIZE complete postings (ids 7001..7012). */
    private static String board() {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode root = mapper.createObjectNode();
        ArrayNode jobs = root.putArray("jobs");
        for (int i = 1; i <= BOARD_SIZE; i++) {
            ObjectNode job = jobs.addObject();
            job.put("id", 7000 + i);
            job.put("title", "Bounded Role " + i);
            job.put("company_name", "Bounded Co");
            job.put("absolute_url", "https://job-boards.greenhouse.io/" + ORG + "/jobs/" + (7000 + i));
            job.putObject("location").put("name", "London");
            job.put("content", "&lt;p&gt;Role body " + i + "&lt;/p&gt;");
            job.put("updated_at", "2026-12-01T09:00:00-05:00");
            job.put("first_published", "2026-11-20T09:00:00-05:00");
            job.put("requisition_id", "REQ-" + i);
        }
        root.putObject("meta").put("total", BOARD_SIZE);
        return root.toString();
    }

    @BeforeEach
    void seedOnce() throws Exception {
        if (session != null) return;
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy)
                values (?, 'GREENHOUSE', ?, 'Bounded Board (Greenhouse)', '{"discovery": true}', 'DISCOVERY_ONLY')
                """, SOURCE_ID, ORG);
        // Three postings this source listed yesterday that the board no longer lists, with their historical
        // job.discovered events, plus one user-facing event; then the V052 exclusion holds the historical ones.
        for (String externalId : OLD) {
            UUID job = UUID.randomUUID();
            jdbc.update("""
                    insert into jobs (id, source_id, external_id, dedup_key, title, description_text, content_hash,
                                      application_url, last_seen_at)
                    values (?, ?, ?, ?, ?, 'old body', ?, ?, now() - interval '1 day')
                    """, job, SOURCE_ID, externalId, "dedup-" + externalId, "Old " + externalId, "hash-" + externalId,
                    "https://job-boards.greenhouse.io/" + ORG + "/jobs/" + externalId);
            jdbc.update("""
                    insert into job_source_observations (id, job_id, source_type, provider, source_id, external_job_id,
                                                         source_status, last_seen_at, last_detail_at)
                    values (?, ?, 'JOB_SOURCE', 'GREENHOUSE', ?, ?, 'SEEN', now() - interval '1 day', now() - interval '1 day')
                    """, UUID.randomUUID(), job, SOURCE_ID, externalId);
            outboxEvent("JOB", job, "job.discovered");
        }
        outboxEvent("USER", UUID.randomUUID(), "signup.completed");
        jdbc.queryForObject("select outbox_exclude_pending_discovery(?, 'bounded health check IT', 'it')",
                Object.class, LABEL);
        watermark = jdbc.queryForObject(
                "select max_sequence_id from outbox_exclusion_batches where label = ? and reverted_at is null",
                Long.class, LABEL);
        excludedAtStart = count("select count(*) from outbox_exclusions");
        assertThat(excludedAtStart).isEqualTo(OLD.size());

        MvcResult login = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"dev@example.local\",\"password\":\"DevPassword123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        session = (MockHttpSession) login.getRequest().getSession(false);
    }

    private void outboxEvent(String aggregateType, UUID aggregateId, String type) {
        jdbc.update("""
                insert into outbox_events (id, aggregate_type, aggregate_id, event_type, schema_version, payload, correlation_id)
                values (?, ?, ?, ?, 1, '{}'::jsonb, ?)
                """, UUID.randomUUID(), aggregateType, aggregateId, type, UUID.randomUUID());
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private long maxSequence() {
        Long max = jdbc.queryForObject("select coalesce(max(sequence_id), 0) from outbox_events", Long.class);
        return max == null ? 0 : max;
    }

    private Timestamp dbNow() {
        return jdbc.queryForObject("select clock_timestamp()", Timestamp.class);
    }

    private void healthCheck() throws Exception {
        mockMvc.perform(post("/api/v1/sources/" + SOURCE_ID + "/health-check").session(session).with(csrf()))
                .andExpect(status().isOk());
    }

    /** What every phase must leave true: nothing dispatched, the exclusion intact, nothing downstream. */
    private void assertPipelineStillPaused() {
        outbox.dispatchPending(); // maintenance mode: must publish nothing
        assertThat(outbox.isDispatchEnabled()).isFalse();
        assertThat(count("select count(*) from outbox_events where published_at is not null")).isZero();
        assertThat(count("select count(*) from outbox_exclusion_batches where label = ? and reverted_at is null", LABEL))
                .isEqualTo(1);
        assertThat(count("select count(*) from outbox_exclusions")).isEqualTo(excludedAtStart);
        assertThat(count("""
                select count(*) from outbox_exclusions x join outbox_events o on o.id = x.event_id
                where o.published_at is null
                """)).isEqualTo(excludedAtStart);
        assertThat(count("select count(*) from job_matches")).isZero();
        assertThat(count("select count(*) from notifications")).isZero();
        assertThat(count("select count(*) from applications")).isZero();
    }

    private void assertOldPostingsUntouched() {
        assertThat(count("""
                select count(*) from job_source_observations
                where source_id = ? and external_job_id in ('old-1', 'old-2', 'old-3')
                  and source_status = 'SEEN' and removed_at is null
                """, SOURCE_ID)).isEqualTo(OLD.size());
        assertThat(count("""
                select count(*) from jobs where source_id = ? and external_id in ('old-1', 'old-2', 'old-3')
                  and deleted_at is null
                """, SOURCE_ID)).isEqualTo(OLD.size());
    }

    @Test
    @Order(1)
    void aHealthCheckProcessesAtMostFivePostingsAndWritesAtMostFiveEventsAboveTheWatermark() throws Exception {
        long before = maxSequence();
        Timestamp started = dbNow();

        healthCheck();

        assertThat(count("select count(*) from jobs where source_id = ? and external_id like '70%'", SOURCE_ID))
                .isEqualTo(SAMPLE);
        assertThat(count("""
                select count(*) from job_source_observations where source_id = ? and last_seen_at > ?
                """, SOURCE_ID, started)).isEqualTo(SAMPLE);
        assertThat(jdbc.queryForList("""
                select external_id from jobs where source_id = ? and external_id like '70%' order by external_id
                """, String.class, SOURCE_ID)).containsExactly("7001", "7002", "7003", "7004", "7005");

        // At most one job.discovered per processed posting, every one above the V052 watermark.
        assertThat(count("select count(*) from outbox_events where sequence_id > ?", before)).isEqualTo(SAMPLE);
        assertThat(count("""
                select count(*) from outbox_events o join jobs j on j.id = o.aggregate_id
                where o.sequence_id > ? and o.event_type = 'job.discovered' and j.source_id = ?
                """, before, SOURCE_ID)).isEqualTo(SAMPLE);
        assertThat(before).isGreaterThanOrEqualTo(watermark);

        // The run record: one sampled, unreconciled HEALTH_CHECK run; the cursor written back unchanged.
        var run = jdbc.queryForMap("""
                select mode, complete, counters->>'listed' as listed, counters->>'sample_cap' as sample_cap,
                       counters->>'reconciliation' as reconciliation, counters->>'removed' as removed,
                       counters->>'processed' as processed
                from discovery_runs where source_id = ? order by finished_at desc limit 1
                """, SOURCE_ID);
        assertThat(run.get("mode")).isEqualTo("HEALTH_CHECK");
        assertThat(run.get("complete")).isEqualTo(false);
        assertThat(run.get("listed")).isEqualTo(String.valueOf(BOARD_SIZE));
        assertThat(run.get("sample_cap")).isEqualTo(String.valueOf(SAMPLE));
        assertThat(run.get("reconciliation")).isEqualTo("SKIPPED_SAMPLE");
        assertThat(run.get("removed")).isEqualTo("0");
        assertThat(run.get("processed")).isEqualTo(String.valueOf(SAMPLE));
        assertThat(jdbc.queryForObject("select health->>'detail' from job_sources where id = ?", String.class, SOURCE_ID))
                .endsWith("; sampled " + SAMPLE + " of " + BOARD_SIZE + "; nothing removed");
        assertThat(jdbc.queryForObject("select last_run->>'scan_offset' from job_sources where id = ?", String.class,
                SOURCE_ID)).isEqualTo("0");

        assertOldPostingsUntouched();
        assertPipelineStillPaused();
    }

    @Test
    @Order(2)
    void aRepeatedHealthCheckSamplesTheSameWindowWithoutMovingTheCursorOrReconciling() throws Exception {
        long before = maxSequence();
        Timestamp started = dbNow();

        healthCheck();

        // The same five postings again (now TOUCHED), none of the other seven, and still at most five events.
        assertThat(jdbc.queryForList("""
                select external_job_id from job_source_observations where source_id = ? and last_seen_at > ?
                order by external_job_id
                """, String.class, SOURCE_ID, started)).containsExactly("7001", "7002", "7003", "7004", "7005");
        assertThat(count("select count(*) from jobs where source_id = ? and external_id like '70%'", SOURCE_ID))
                .isEqualTo(SAMPLE);
        assertThat(count("select count(*) from outbox_events where sequence_id > ?", before)).isLessThanOrEqualTo(SAMPLE);
        assertThat(jdbc.queryForObject("select last_run->>'scan_offset' from job_sources where id = ?", String.class,
                SOURCE_ID)).isEqualTo("0");

        assertOldPostingsUntouched();
        assertPipelineStillPaused();
    }

    @Test
    @Order(3)
    void aManualRunStillIngestsTheWholeBoardAndReconcilesMissingPostings() throws Exception {
        mockMvc.perform(post("/api/v1/sources/" + SOURCE_ID + "/run").session(session).with(csrf()))
                .andExpect(status().isOk());

        assertThat(count("select count(*) from jobs where source_id = ? and external_id like '70%'", SOURCE_ID))
                .isEqualTo(BOARD_SIZE);
        // A complete, unsampled listing: the three postings it no longer lists are reconciled.
        assertThat(count("""
                select count(*) from job_source_observations
                where source_id = ? and external_job_id in ('old-1', 'old-2', 'old-3') and source_status = 'MISSING'
                """, SOURCE_ID)).isEqualTo(OLD.size());
        assertThat(count("""
                select count(*) from jobs where source_id = ? and external_id in ('old-1', 'old-2', 'old-3')
                  and deleted_at is not null
                """, SOURCE_ID)).isEqualTo(OLD.size());
        assertThat(jdbc.queryForMap("""
                select mode, counters->>'reconciliation' as reconciliation, counters->>'processed' as processed
                from discovery_runs where source_id = ? order by finished_at desc limit 1
                """, SOURCE_ID)).containsEntry("mode", "MANUAL").containsEntry("reconciliation", "DONE")
                .containsEntry("processed", String.valueOf(BOARD_SIZE));
        assertPipelineStillPaused();
    }
}
