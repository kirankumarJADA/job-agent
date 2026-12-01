package com.personal.jobagent.jobs;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.personal.jobagent.jobs.SeedUkEndpointFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /api/v1/jobs/seed-uk} is an OPERATOR/ADMIN operation, proven with the flag ON so the
 * role rule is the only thing that can stop a candidate.
 *
 * <p>Runs under the real {@code local} profile because {@link JobSeedService} only exists there:
 * without it the endpoint answers {@code SEEDER_NOT_AVAILABLE} and "nothing was inserted" would prove
 * nothing. With the flag on, the startup path seeds a fresh database, so each test first removes the
 * seed set; the operator test is the positive control showing an unauthorised insert would be seen.
 */
@SpringBootTest(properties = {
        "app.discovery.scheduler-enabled=false",
        "app.seed.uk-jobs.enabled=true"
})
@ActiveProfiles("local")
@AutoConfigureMockMvc
@Testcontainers
class SeedUkEndpointAuthorizationIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        deleteSeededRows(jdbc);
        createUsers(jdbc, passwordEncoder);
        assertThat(seededRows(jdbc)).as("baseline: no real-employer seed rows").isEqualTo(new Counts(0, 0, 0));
    }

    @Test
    void candidateIsForbiddenAndNothingIsInserted() throws Exception {
        MockHttpSession candidate = login(mockMvc, objectMapper, CANDIDATE_EMAIL);
        Counts before = counts(jdbc);

        // With a valid CSRF token, so the 403 is the role rule and not CSRF.
        mockMvc.perform(post(ENDPOINT).session(candidate).with(csrf()))
                .andExpect(status().isForbidden());

        assertThat(counts(jdbc)).isEqualTo(before);
        assertThat(seededRows(jdbc)).isEqualTo(new Counts(0, 0, 0));
    }

    @Test
    void workerPrincipalIsForbiddenAndNothingIsInserted() throws Exception {
        Counts before = counts(jdbc);

        mockMvc.perform(post(ENDPOINT).with(user("worker-agent").roles("WORKER")).with(csrf()))
                .andExpect(status().isForbidden());

        assertThat(counts(jdbc)).isEqualTo(before);
    }

    @Test
    void unauthenticatedCallerIsRejectedAndNothingIsInserted() throws Exception {
        Counts before = counts(jdbc);

        mockMvc.perform(post(ENDPOINT).with(csrf()))
                .andExpect(status().isUnauthorized());

        assertThat(counts(jdbc)).isEqualTo(before);
    }

    @Test
    void operatorCanSeedWhenTheFlagIsOn() throws Exception {
        MockHttpSession operator = login(mockMvc, objectMapper, OPERATOR_EMAIL);
        Counts before = counts(jdbc);

        mockMvc.perform(post(ENDPOINT).session(operator).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SEEDED"))
                .andExpect(jsonPath("$.count").value(25));

        Counts after = counts(jdbc);
        assertThat(seededRows(jdbc)).isEqualTo(new Counts(25, 10, 10));
        assertThat(new Counts(after.jobs() - before.jobs(), after.sources() - before.sources(),
                after.companies() - before.companies()))
                .isEqualTo(new Counts(25, 10, 10));
    }
}
