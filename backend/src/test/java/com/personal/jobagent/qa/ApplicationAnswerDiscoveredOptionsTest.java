package com.personal.jobagent.qa;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * A discovered form question is the same question whatever required marker the page adds, and a confirmed answer
 * the employer's form does not offer is reopened with the real options instead of being refilled forever.
 */
class ApplicationAnswerDiscoveredOptionsTest {

    private static final UUID PROFILE = UUID.randomUUID();
    private static final UUID JOB = UUID.randomUUID();
    private static final UUID APPLICATION = UUID.randomUUID();
    private static final String QUESTION = "Are you legally authorized to work in the United Kingdom?";
    private static final List<String> VERBOSE = List.of("Yes, I am authorised to work in the UK", "No, I will need sponsorship");

    private JdbcTemplate db;
    private ApplicationAnswerRepository repository;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        repository = spy(new ApplicationAnswerRepository(db, new ObjectMapper()));
    }

    private static ApplicationAnswerRecord row(UUID id, String answer, String status, boolean confirmed) {
        return new ApplicationAnswerRecord(id, PROFILE, JOB, APPLICATION, QUESTION, "STRUCTURED_FIELD", answer,
                BigDecimal.ONE, status, Map.of("reusable", false), confirmed, Instant.now(), Instant.now(), null,
                "CANDIDATE_CONFIRMED");
    }

    private UUID discover(String label, String htmlType, List<String> options, ApplicationAnswerRecord existing) {
        doReturn(existing == null ? List.of() : List.of(existing))
                .when(repository).findByJobAndProfileScoped(PROFILE, JOB, APPLICATION);
        Map<String, Object> notes = new LinkedHashMap<>();
        notes.put("questionKey", "work_auth_select");
        notes.put("htmlType", htmlType);
        notes.put("options", options);
        return repository.upsertUniversalDiscoveredQuestion(PROFILE, JOB, APPLICATION, "work_auth_select", label,
                htmlType, notes);
    }

    @Test
    void aRequiredMarkerIsNotPartOfTheQuestion() {
        assertThat(ApplicationAnswerRepository.normalizeQuestion(QUESTION + "*"))
                .isEqualTo(ApplicationAnswerRepository.normalizeQuestion(QUESTION))
                .isEqualTo(ApplicationAnswerRepository.normalizeQuestion("  " + QUESTION + " (Required) "));
    }

    @Test
    void aConfirmedAnswerTheFormDoesNotOfferIsReopenedWithTheEmployersOptions() {
        UUID id = UUID.randomUUID();

        UUID returned = discover(QUESTION + "*", "select", VERBOSE, row(id, "Yes", "ANSWERED", true));

        assertThat(returned).isEqualTo(id);
        verify(db).update(contains("status = 'NEEDS_USER_INPUT', human_confirmed = false"),
                argThat((String notes) -> notes.contains("Yes, I am authorised to work in the UK")
                        && notes.contains("CONFIRMED_ANSWER_NOT_AN_EMPLOYER_OPTION")
                        && notes.contains("\"previousAnswer\":\"Yes\"")),
                eq(id));
        verify(repository, never()).insert(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aConfirmedAnswerThatIsOneOfTheOptionsIsLeftAlone() {
        discover(QUESTION, "radio", List.of("Yes", "No"), row(UUID.randomUUID(), "  yes ", "ANSWERED", true));

        verify(db, never()).update(anyString(), any(), any());
        verify(repository, never()).insert(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void openDraftOrFreeTextAnswersAreNeverTouched() {
        discover(QUESTION, "select", VERBOSE, row(UUID.randomUUID(), "", "NEEDS_USER_INPUT", false));
        discover(QUESTION, "select", VERBOSE, row(UUID.randomUUID(), "Yes", "ANSWERED", false));
        discover(QUESTION, "text", VERBOSE, row(UUID.randomUUID(), "Yes", "ANSWERED", true));
        discover(QUESTION, "select", List.of(), row(UUID.randomUUID(), "Yes", "ANSWERED", true));

        verify(db, never()).update(contains("NEEDS_USER_INPUT', human_confirmed = false"), any(), any());
    }
}
