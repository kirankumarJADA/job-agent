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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * With {@code app.seed.uk-jobs.enabled=false} (what the Stage 3G staging contract requires as
 * {@code APP_SEED_UK_JOBS_ENABLED=false}) neither the startup path nor {@code POST /api/v1/jobs/seed-uk}
 * writes anything, even for an OPERATOR. Before the fix the endpoint ignored the flag.
 *
 * <p>Runs under the real {@code local} profile so the seeder bean exists (see
 * {@link SeedUkEndpointAuthorizationIT}).
 */
@SpringBootTest(properties = {
        "app.discovery.scheduler-enabled=false",
        "app.seed.uk-jobs.enabled=false"
})
@ActiveProfiles("local")
@AutoConfigureMockMvc
@Testcontainers
class SeedUkEndpointDisabledFlagIT {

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
    @Autowired private JobSeedService seeder;

    @BeforeEach
    void setUp() {
        createUsers(jdbc, passwordEncoder);
    }

    @Test
    void theSeederBeanExistsAndStartupWroteNothing() {
        assertThat(seeder).as("local profile must provide the seeder, or this class proves nothing").isNotNull();
        assertThat(seededRows(jdbc)).isEqualTo(new Counts(0, 0, 0));
    }

    @Test
    void operatorIsRefusedAndNothingIsInserted() throws Exception {
        MockHttpSession operator = login(mockMvc, objectMapper, OPERATOR_EMAIL);
        Counts before = counts(jdbc);

        mockMvc.perform(post(ENDPOINT).session(operator).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEED_UK_JOBS_DISABLED"));

        assertThat(counts(jdbc)).isEqualTo(before);
        assertThat(seededRows(jdbc)).isEqualTo(new Counts(0, 0, 0));
    }

    @Test
    void candidateIsForbiddenAndNothingIsInserted() throws Exception {
        MockHttpSession candidate = login(mockMvc, objectMapper, CANDIDATE_EMAIL);
        Counts before = counts(jdbc);

        mockMvc.perform(post(ENDPOINT).session(candidate).with(csrf()))
                .andExpect(status().isForbidden());

        assertThat(counts(jdbc)).isEqualTo(before);
        assertThat(seededRows(jdbc)).isEqualTo(new Counts(0, 0, 0));
    }
}
