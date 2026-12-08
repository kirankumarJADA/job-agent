package com.personal.jobagent.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.common.UuidV7;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Public registration: an ordinary candidate account must never reach system administration.
 *
 * <p>With {@code APP_REQUIRE_INVITE_CODE=false} anyone can create an account, so the endpoints that act for every
 * account rather than the caller's own data are operator-only: the model catalogue and task routing, LLM call
 * statistics, model benchmarks, the live LLM ping and the CLI bridge. This proves, through the real security chain:
 * <ol>
 *   <li>unauthenticated callers get 401 on them;</li>
 *   <li>a CANDIDATE gets 403 on every one, reads and writes alike;</li>
 *   <li>an OPERATOR still reaches them;</li>
 *   <li>the candidate's own endpoints keep working, and the registration policy reports open registration.</li>
 * </ol>
 */
@SpringBootTest(properties = {
        "spring.flyway.placeholders.remove_seed_dev_account=false",
        "app.worker-event-token=test-worker-token-0123456789abcdef",
        "app.discovery.scheduler-enabled=false",
        "app.auth.require-invite-code=false"
})
@AutoConfigureMockMvc
@Testcontainers
class SystemAdministrationAuthorizationIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ObjectMapper objectMapper;

    private MockHttpSession candidateSession;
    private MockHttpSession operatorSession;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("""
                insert into users (id, email, password_hash, display_name, auth_provider, role)
                values (?, 'sysadmin-candidate@test.local', ?, 'Candidate', 'LOCAL', 'CANDIDATE')
                on conflict (email) do update set role = 'CANDIDATE'
                """, UuidV7.generate(), passwordEncoder.encode("CandidatePass123!"));
        jdbc.update("""
                insert into profiles (id, user_id, headline)
                values (?, (select id from users where email = 'sysadmin-candidate@test.local'), 'Candidate')
                on conflict (user_id) do nothing
                """, UuidV7.generate());
        jdbc.update("""
                insert into users (id, email, password_hash, display_name, auth_provider, role)
                values (?, 'sysadmin-operator@test.local', ?, 'Operator', 'LOCAL', 'OPERATOR')
                on conflict (email) do update set role = 'OPERATOR'
                """, UuidV7.generate(), passwordEncoder.encode("OperatorPass123!"));
        candidateSession = login("sysadmin-candidate@test.local", "CandidatePass123!");
        operatorSession = login("sysadmin-operator@test.local", "OperatorPass123!");
    }

    private MockHttpSession login(String email, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        return (MockHttpSession) result.getRequest().getSession(false);
    }

    /** Every system-administration request, reads and writes. */
    private static List<MockHttpServletRequestBuilder> systemRequests() {
        return List.of(
                get("/api/v1/models"),
                put("/api/v1/models/00000000-0000-0000-0000-000000000001").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"),
                post("/api/v1/models/nim/refresh").with(csrf()),
                get("/api/v1/models/nim/registry"),
                get("/api/v1/routing"),
                put("/api/v1/routing/COVER_LETTER").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"),
                get("/api/v1/llm-calls/stats"),
                get("/api/v1/benchmarks/runs"),
                post("/api/v1/benchmarks/runs").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{}"),
                get("/api/v1/system/llm/ping"),
                get("/cli/status"),
                get("/cli/jobs"),
                post("/cli/cover-letter/00000000-0000-0000-0000-000000000001").with(csrf()));
    }

    @Test
    void unauthenticatedCallersAreRefusedWith401() throws Exception {
        for (MockHttpServletRequestBuilder request : systemRequests()) {
            mockMvc.perform(request).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void anOrdinaryCandidateIsRefusedWith403OnEverySystemEndpoint() throws Exception {
        for (MockHttpServletRequestBuilder request : systemRequests()) {
            mockMvc.perform(request.session(candidateSession)).andExpect(status().isForbidden());
        }
    }

    @Test
    void anOperatorStillReachesSystemAdministration() throws Exception {
        // Reads only: the operator path must pass the security chain (writes and the live LLM ping would act).
        for (String path : List.of("/api/v1/models", "/api/v1/routing", "/api/v1/llm-calls/stats",
                "/api/v1/benchmarks/runs", "/cli/status")) {
            int code = mockMvc.perform(get(path).session(operatorSession)).andReturn().getResponse().getStatus();
            assertThat(code).as(path).isNotIn(401, 403);
        }
    }

    @Test
    void candidatesKeepTheirOwnEndpointsAndRegistrationIsOpen() throws Exception {
        mockMvc.perform(get("/api/v1/jobs").session(candidateSession)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/registration-policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.registrationAvailable").value(true))
                .andExpect(jsonPath("$.inviteCodeRequired").value(false));
    }
}
