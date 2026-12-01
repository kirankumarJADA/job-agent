package com.personal.jobagent.jobs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.common.UuidV7;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Shared set-up for the {@code POST /api/v1/jobs/seed-uk} integration tests: a CANDIDATE and an
 * OPERATOR account (neither listed in {@code app.security.operator-emails}, so the role column alone
 * decides), cookie-session login, and row counts for every table the seeder writes.
 */
final class SeedUkEndpointFixture {

    static final String ENDPOINT = "/api/v1/jobs/seed-uk";
    static final String CANDIDATE_EMAIL = "seed-uk-candidate@test.local";
    static final String OPERATOR_EMAIL = "seed-uk-operator@test.local";
    private static final String PASSWORD = "SeedUkFixturePass123!";

    /** Every (kind, org_identifier) and company slug JobSeedService.seedRealUkJobs() writes. */
    private static final String SEEDED_SOURCES = """
            ('GREENHOUSE','monzo'),('GREENHOUSE','deliveroo'),('LEVER','skyscanner'),
            ('GREENHOUSE','gocardless'),('GREENHOUSE','revolut'),('SMARTRECRUITERS','wise'),
            ('GREENHOUSE','starlingbank'),('GREENHOUSE','snyk'),('ASHBY','synthesia'),('LEVER','improbable')
            """;
    private static final String SEEDED_COMPANY_SLUGS = """
            'monzo','deliveroo','skyscanner','gocardless','revolut','wise',
            'starling-bank','snyk','synthesia','improbable'
            """;

    private SeedUkEndpointFixture() {
    }

    record Counts(long jobs, long sources, long companies) {
    }

    static Counts counts(JdbcTemplate jdbc) {
        return jdbc.queryForObject("""
                select (select count(*) from jobs), (select count(*) from job_sources), (select count(*) from companies)
                """, (rs, i) -> new Counts(rs.getLong(1), rs.getLong(2), rs.getLong(3)));
    }

    /** Rows of the real-employer seed set currently present: jobs, sources, companies. */
    static Counts seededRows(JdbcTemplate jdbc) {
        return jdbc.queryForObject("""
                select (select count(*) from jobs j join job_sources s on s.id = j.source_id
                         where (s.kind, s.org_identifier) in (%1$s)),
                       (select count(*) from job_sources where (kind, org_identifier) in (%1$s)),
                       (select count(*) from companies where slug in (%2$s))
                """.formatted(SEEDED_SOURCES, SEEDED_COMPANY_SLUGS),
                (rs, i) -> new Counts(rs.getLong(1), rs.getLong(2), rs.getLong(3)));
    }

    /** Removes the real-employer seed set (the startup path writes it on a fresh database when the flag is on). */
    static void deleteSeededRows(JdbcTemplate jdbc) {
        jdbc.update("""
                delete from jobs where source_id in (select id from job_sources where (kind, org_identifier) in (%s))
                """.formatted(SEEDED_SOURCES));
        jdbc.update("delete from job_sources where (kind, org_identifier) in (%s)".formatted(SEEDED_SOURCES));
        jdbc.update("delete from companies where slug in (%s)".formatted(SEEDED_COMPANY_SLUGS));
    }

    static void createUsers(JdbcTemplate jdbc, PasswordEncoder encoder) {
        upsertUser(jdbc, encoder, CANDIDATE_EMAIL, "CANDIDATE");
        upsertUser(jdbc, encoder, OPERATOR_EMAIL, "OPERATOR");
    }

    private static void upsertUser(JdbcTemplate jdbc, PasswordEncoder encoder, String email, String role) {
        jdbc.update("""
                insert into users (id, email, password_hash, display_name, auth_provider, role)
                values (?, ?, ?, ?, 'LOCAL', ?)
                on conflict (email) do update set role = excluded.role, password_hash = excluded.password_hash
                """, UuidV7.generate(), email, encoder.encode(PASSWORD), "Seed UK " + role, role);
        jdbc.update("""
                insert into profiles (id, user_id, headline)
                values (?, (select id from users where email = ?), 'Seed UK fixture')
                on conflict (user_id) do nothing
                """, UuidV7.generate(), email);
    }

    static MockHttpSession login(MockMvc mockMvc, ObjectMapper objectMapper, String email) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        return (MockHttpSession) result.getRequest().getSession(false);
    }
}
