package com.personal.jobagent.discovery.platform;

import com.personal.jobagent.config.FlywayTestSupport;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V074 on a populated V073 database. Older aggregator adapters stored their own listing or referral URL as the
 * application URL; V074 hides only the listings nobody has used, keeps every candidate's history untouched, keeps
 * the aggregator URL as provenance, and marks Tsenta sources unavailable.
 */
@Testcontainers
@DisplayName("Stage 2: V074 discovery destination evidence migration on a populated database")
class V074DiscoveryDestinationMigrationIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    private static final Timestamp EARLIER_DELETION = Timestamp.from(Instant.parse("2026-01-01T00:00:00Z"));
    private static final String HEALTHY = "{\"status\":\"ok\",\"failure_streak\":0,\"circuit\":\"closed\"}";

    private JdbcTemplate jdbc;
    private UUID profile;

    private static Flyway flyway(String target) {
        return FlywayTestSupport.load(Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .placeholders(Map.of("remove_seed_dev_account", "false"))
                .target(target));
    }

    private UUID source(String kind) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy, health)
                values (?, ?, ?, ?, '{}', 'DISCOVERY_ONLY', ?::jsonb)
                """, id, kind, "v074-" + id, kind + " " + id, HEALTHY);
        return id;
    }

    private UUID job(UUID source, String applicationUrl, String canonicalUrl) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into jobs (id, source_id, external_id, dedup_key, company_name_raw, title,
                                  description_text, skills_extracted, status, content_hash, application_url, canonical_url)
                values (?, ?, ?, ?, 'Acme', 'Platform Engineer', 'Build services.', '{}', 'SCORED', ?, ?, ?)
                """, id, source, "ext-" + id, "dedup-" + id, "hash-" + id, applicationUrl, canonicalUrl);
        return id;
    }

    private Map<String, Object> state(UUID job) {
        return jdbc.queryForMap("select application_url, canonical_url, deleted_at from jobs where id = ?", job);
    }

    @Test
    @DisplayName("Hides only unused aggregator listings, keeps candidate history and provenance, marks Tsenta unavailable")
    void hidesOnlyUnusedAggregatorListingsAndKeepsEveryCandidatesHistory() {
        flyway("73").migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        profile = jdbc.queryForObject(
                "select p.id from profiles p join users u on u.id = p.user_id where u.email = 'dev@example.local'", UUID.class);

        UUID arbeitnow = source("ARBEITNOW");
        UUID adzuna = source("ADZUNA");
        UUID freehire = source("FREEHIRE");
        UUID tsenta = source("TSENTA");
        UUID greenhouse = source("GREENHOUSE");

        // Listings nobody used, stored with an aggregator URL as their "application URL".
        String arbeitnowPage = "https://www.arbeitnow.com/jobs/companies/acme/platform-engineer-1";
        UUID unusedArbeitnow = job(arbeitnow, arbeitnowPage, null);
        UUID unusedAdzuna = job(adzuna, "https://www.adzuna.co.uk/land/ad/123?se=x", "https://www.adzuna.co.uk/details/123");
        UUID unusedTsenta = job(tsenta, "https://tsenta.com/jobs/acme-platform-engineer", null);
        UUID alreadyDeleted = job(freehire, "https://freehire.me/api/v1/go/acme?src=web", null);
        jdbc.update("update jobs set deleted_at = ? where id = ?", EARLIER_DELETION, alreadyDeleted);
        jdbc.update("""
                insert into job_source_observations (id, job_id, source_type, provider, source_url, external_job_id,
                    content_hash, extraction_hash, extraction_confidence, last_seen_at, source_id, source_status)
                values (?, ?, 'JOB_SOURCE', ?, ?, 'obs', 'h', 'h', 1.0, now(), ?, 'SEEN')
                """, UUID.randomUUID(), unusedArbeitnow, "job-source:" + arbeitnow, arbeitnowPage, arbeitnow);

        // Must not change: a verified employer URL on an aggregator source, an ATS source, and a look-alike host.
        UUID adzunaEmployer = job(adzuna, "https://boards.greenhouse.io/acme/jobs/1", null);
        UUID freehireAts = job(freehire, "https://acme.zohorecruit.com/jobs/Careers/1", null);
        UUID atsSourceWithAggregatorUrl = job(greenhouse, "https://www.arbeitnow.com/jobs/companies/acme/x", null);
        UUID lookalikeHost = job(arbeitnow, "https://notarbeitnow.com/jobs/1", null);

        // Must not change: aggregator listings a candidate acted on, one per kind of candidate history.
        Map<String, UUID> used = new LinkedHashMap<>();
        for (String kind : new String[] {"application", "tailored CV", "cover letter", "prepared answer",
                "ATS analysis", "bookmark", "auto-apply decision"}) {
            used.put(kind, job(arbeitnow, "https://www.arbeitnow.com/jobs/companies/acme/" + kind.replace(' ', '-'), null));
        }
        jdbc.update("insert into applications (id, job_id, profile_id, mode, status) values (?, ?, ?, 'ASSISTED', 'READY_TO_APPLY')",
                UUID.randomUUID(), used.get("application"), profile);
        jdbc.update("""
                insert into cv_versions (id, job_id, profile_id, kind, title, body_markdown, claims_validation, approved,
                                         profile_revision, profile_snapshot_hash, content_sha256, immutable, created_at)
                values (?, ?, ?, 'TAILORED', 'Tailored CV', 'CV text', '{}', false, 1, 'snap', 'sha', true, now())
                """, UUID.randomUUID(), used.get("tailored CV"), profile);
        jdbc.update("""
                insert into cover_letters (id, profile_id, job_id, version, title, body_markdown, content_sha256,
                                           claims_validation, is_approved, origin, created_at, updated_at)
                values (?, ?, ?, 1, 'Cover letter', 'Dear Acme', 'sha', '{}'::jsonb, false, 'GENERATED', now(), now())
                """, UUID.randomUUID(), profile, used.get("cover letter"));
        jdbc.update("""
                insert into application_answers (id, profile_id, job_id, question_text, question_type, answer_text,
                                                 confidence, status, validation_notes, human_confirmed, answer_origin)
                values (?, ?, ?, 'Notice period?', 'OPEN_ENDED', '4 weeks', 1.0, 'ANSWERED', '{}'::jsonb, true,
                        'CANDIDATE_CONFIRMED')
                """, UUID.randomUUID(), profile, used.get("prepared answer"));
        jdbc.update("""
                insert into resume_ats_analyses (id, profile_id, job_id, input_hash, role, domain, required_skills,
                    preferred_skills, normalized_skills, verified_evidence, gaps, ats_report, profile_revision,
                    profile_snapshot_hash)
                values (?, ?, ?, 'hash', 'Engineer', 'Tech', '[]'::jsonb, '[]'::jsonb, '{}'::jsonb, '[]'::jsonb,
                        '[]'::jsonb, '{}'::jsonb, 1, 'snap')
                """, UUID.randomUUID(), profile, used.get("ATS analysis"));
        jdbc.update("insert into job_bookmarks (id, profile_id, job_id) values (?, ?, ?)",
                UUID.randomUUID(), profile, used.get("bookmark"));
        UUID run = UUID.randomUUID();
        jdbc.update("insert into auto_apply_runs (id, profile_id) values (?, ?)", run, profile);
        jdbc.update("insert into auto_apply_run_items (id, run_id, job_id, outcome) values (?, ?, ?, 'SKIPPED_THRESHOLD')",
                UUID.randomUUID(), run, used.get("auto-apply decision"));

        Map<UUID, Map<String, Object>> before = new LinkedHashMap<>();
        for (UUID unchanged : new UUID[] {adzunaEmployer, freehireAts, atsSourceWithAggregatorUrl, lookalikeHost}) {
            before.put(unchanged, state(unchanged));
        }
        used.values().forEach(id -> before.put(id, state(id)));

        flyway("74").migrate();

        // Unused aggregator listings: hidden, no application URL, aggregator URL kept as provenance.
        assertThat(state(unusedArbeitnow)).containsEntry("application_url", null)
                .containsEntry("canonical_url", arbeitnowPage).extractingByKey("deleted_at").isNotNull();
        assertThat(state(unusedAdzuna)).containsEntry("application_url", null)
                .containsEntry("canonical_url", "https://www.adzuna.co.uk/details/123")
                .extractingByKey("deleted_at").isNotNull();
        assertThat(state(unusedTsenta)).containsEntry("application_url", null)
                .extractingByKey("deleted_at").isNotNull();
        assertThat(state(alreadyDeleted)).containsEntry("application_url", null)
                .containsEntry("deleted_at", EARLIER_DELETION)
                .containsEntry("canonical_url", "https://freehire.me/api/v1/go/acme?src=web");

        // Verified URLs, ATS sources, look-alike hosts and every candidate's history: exactly as before.
        before.forEach((id, original) -> assertThat(state(id)).as("job %s", id).isEqualTo(original));
        used.forEach((kind, id) -> assertThat(state(id).get("deleted_at")).as("job with a %s", kind).isNull());

        // Observation history gains the new column and claims no destination it never verified.
        assertThat(jdbc.queryForObject("select application_url from job_source_observations where job_id = ?",
                String.class, unusedArbeitnow)).isNull();

        // Scheduler claim columns exist and start unclaimed.
        assertThat(jdbc.queryForMap("select scheduled_owner, scheduled_until from job_sources where id = ?", greenhouse))
                .containsEntry("scheduled_owner", null).containsEntry("scheduled_until", null);

        // Tsenta sources say why they are not polled; other sources keep their health.
        Map<String, Object> tsentaHealth = jdbc.queryForMap("""
                select health->>'status' as status, health->>'error' as error, health->>'detail' as detail,
                       health->>'circuit' as circuit from job_sources where id = ?
                """, tsenta);
        assertThat(tsentaHealth).containsEntry("status", "unavailable").containsEntry("error", "NOT_FOUND")
                .containsEntry("circuit", "open");
        assertThat(String.valueOf(tsentaHealth.get("detail"))).contains("410");
        assertThat(jdbc.queryForObject("select health->>'status' from job_sources where id = ?", String.class, greenhouse))
                .isEqualTo("ok");

        // V075: existing observations are given no invented detail time, so the first run after deploy treats their
        // postings as needing a fresh detail check (BoardDiscoveryService#knownExternalIds needs a detail time within
        // a day), while observations written from now on carry one.
        flyway("75").migrate();
        assertThat(jdbc.queryForObject("select last_detail_at from job_source_observations where job_id = ?",
                Timestamp.class, unusedArbeitnow)).isNull();
        assertThat(jdbc.queryForObject("""
                select count(*) from job_source_observations
                where source_id = ? and source_status = 'SEEN' and last_detail_at > now() - interval '1 day'
                """, Integer.class, arbeitnow)).as("no posting counts as freshly detailed after V075").isZero();
        UUID fresh = UUID.randomUUID();
        jdbc.update("""
                insert into job_source_observations (id, job_id, source_type, provider, source_url, external_job_id,
                    content_hash, extraction_hash, extraction_confidence, last_seen_at, source_id, source_status)
                values (?, ?, 'JOB_SOURCE', ?, ?, 'obs-new', 'h', 'h', 1.0, now(), ?, 'SEEN')
                """, fresh, adzunaEmployer, "job-source:" + adzuna, "https://www.adzuna.co.uk/land/ad/9", adzuna);
        assertThat(jdbc.queryForObject("select last_detail_at from job_source_observations where id = ?",
                Timestamp.class, fresh)).isNotNull();
        before.forEach((id, original) -> assertThat(state(id)).as("job %s after V075", id).isEqualTo(original));

        // Flyway applies each version once: running the chain again changes nothing and the checksums still match.
        assertThat(flyway("75").migrate().migrationsExecuted).isZero();
        flyway("75").validate();
        assertThat(jdbc.queryForList("""
                select version, success from flyway_schema_history where version in ('074', '075') order by installed_rank
                """)).extracting(row -> row.get("version") + ":" + row.get("success")).containsExactly("074:true", "075:true");
    }
}
