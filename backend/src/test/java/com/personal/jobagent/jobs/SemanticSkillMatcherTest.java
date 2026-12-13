package com.personal.jobagent.jobs;

import com.personal.jobagent.llm.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SemanticSkillMatcherTest {

    private JdbcTemplate db;
    private ModelRouter modelRouter;
    private SemanticSkillMatcher matcher;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        modelRouter = mock(ModelRouter.class);
        matcher = new SemanticSkillMatcher(db, modelRouter);
        // Default: cache misses (empty lists)
        when(db.queryForList(contains("skill_similarity_cache"), anyString(), anyString()))
                .thenReturn(List.of());
    }

    // ── Null / empty edge cases ──

    @Test
    void nullJobSkillsReturnNeutral() {
        var result = matcher.computeOverlap(null, Set.of("Java"));
        assertThat(result.ratio()).isEqualTo(0.5);
        assertThat(result.jobSkillCount()).isZero();
    }

    @Test
    void emptyJobSkillsReturnNeutral() {
        var result = matcher.computeOverlap(List.of(), Set.of("Java"));
        assertThat(result.ratio()).isEqualTo(0.5);
    }

    @Test
    void emptyCandidateSkillsReturnZero() {
        var result = matcher.computeOverlap(List.of("Java"), Set.of());
        assertThat(result.ratio()).isEqualTo(0.0);
        assertThat(result.candidateHasSkills()).isFalse();
    }

    @Test
    void nullCandidateSkillsReturnZero() {
        var result = matcher.computeOverlap(List.of("Java"), null);
        assertThat(result.ratio()).isEqualTo(0.0);
    }

    // ── Tier 1: Exact matching ──

    @Test
    void exactMatchCaseInsensitive() {
        var result = matcher.computeOverlap(List.of("Java", "Spring"), Set.of("java", "spring"));
        assertThat(result.ratio()).isEqualTo(1.0);
        assertThat(result.matches()).hasSize(2);
        assertThat(result.matches()).allMatch(m -> m.source().equals("EXACT"));
    }

    @Test
    void partialExactMatch() {
        var result = matcher.computeOverlap(List.of("Java", "Go", "Rust"), Set.of("Java"));
        assertThat(result.ratio()).isCloseTo(1.0 / 3.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(result.matches()).hasSize(1);
    }

    // ── Tier 2: Synonym matching ──

    @Test
    void synonymMatchReactAndReactJs() {
        var result = matcher.computeOverlap(List.of("ReactJS"), Set.of("React"));
        assertThat(result.ratio()).isEqualTo(1.0);
        assertThat(result.matches()).hasSize(1);
        assertThat(result.matches().get(0).source()).isEqualTo("SYNONYM");
    }

    @Test
    void synonymMatchAwsAndAmazonWebServices() {
        var result = matcher.computeOverlap(List.of("Amazon Web Services"), Set.of("AWS"));
        assertThat(result.ratio()).isEqualTo(1.0);
        assertThat(result.matches().get(0).source()).isEqualTo("SYNONYM");
    }

    @Test
    void synonymMatchK8sAndKubernetes() {
        var result = matcher.computeOverlap(List.of("k8s"), Set.of("Kubernetes"));
        assertThat(result.ratio()).isEqualTo(1.0);
    }

    @Test
    void synonymMatchPostgresVariants() {
        var result = matcher.computeOverlap(List.of("PostgreSQL"), Set.of("Postgres"));
        assertThat(result.ratio()).isEqualTo(1.0);
    }

    @Test
    void mixedExactAndSynonymMatches() {
        var result = matcher.computeOverlap(
                List.of("Java", "ReactJS", "k8s"),
                Set.of("Java", "React", "Kubernetes"));
        assertThat(result.ratio()).isEqualTo(1.0);
        assertThat(result.matches()).hasSize(3);
    }

    // ── AI similarity never counts; results are deterministic ──

    /** A model and a cache that would both call TypeScript ~ JavaScript a strong match, if they were asked. */
    private void aModelAndCacheThatWouldSayTheyMatch() {
        var completion = new LlmCompletion("[0.95]", new LlmCompletion.TokenUsage(50, 10), 100, LlmCompletion.FinishReason.STOP);
        var trace = new RoutingTrace(TaskType.SKILL_MATCHING, "test", "PRIMARY_SUCCESS", List.of());
        when(modelRouter.execute(any(), any(), any())).thenReturn(new ModelRouter.ExecutionResult(completion, trace));
        when(db.queryForList(contains("skill_similarity_cache"), anyString(), anyString()))
                .thenReturn(List.of(Map.of("score", 0.95)));
    }

    @Test
    void aSimilarButDifferentSkillIsNeverCountedEvenIfAModelOrCacheWouldRateItHighly() {
        aModelAndCacheThatWouldSayTheyMatch();

        var result = matcher.computeOverlap(List.of("TypeScript"), Set.of("JavaScript"));

        assertThat(result.ratio()).isEqualTo(0.0);
        assertThat(result.matches()).isEmpty();
        // Never consulted, never written: no model call, no cache read or write, nothing added to any profile.
        verifyNoInteractions(modelRouter);
        verifyNoInteractions(db);
    }

    @Test
    void cacheHitsMissesAndModelOutagesAllGiveTheSameResult() {
        var expected = matcher.computeOverlap(List.of("Java", "ReactJS", "TypeScript"), Set.of("Java", "React", "JavaScript"));

        aModelAndCacheThatWouldSayTheyMatch(); // "cache hit" + healthy model
        var withCacheAndModel = matcher.computeOverlap(List.of("Java", "ReactJS", "TypeScript"), Set.of("Java", "React", "JavaScript"));
        when(modelRouter.execute(any(), any(), any())).thenThrow(new RuntimeException("All providers exhausted"));
        when(db.queryForList(contains("skill_similarity_cache"), anyString(), anyString())).thenReturn(List.of());
        var afterOutageAndEmptyCache = matcher.computeOverlap(List.of("Java", "ReactJS", "TypeScript"), Set.of("Java", "React", "JavaScript"));

        assertThat(withCacheAndModel).isEqualTo(expected);
        assertThat(afterOutageAndEmptyCache).isEqualTo(expected);
        // Java exact + ReactJS curated synonym = 2 of 3; TypeScript is not counted.
        assertThat(expected.ratio()).isCloseTo(2.0 / 3.0, org.assertj.core.data.Offset.offset(1e-9));
        verifyNoInteractions(modelRouter);
    }

    @Test
    void repeatedEvaluationsAreIdenticalWhateverTheCandidateSetOrder() {
        List<String> job = List.of("PostgreSQL", "K8s", "Java", "GraphQL");
        Set<String> forward = new LinkedHashSet<>(List.of("Postgres", "PostgreSQL", "Kubernetes", "Java"));
        Set<String> reverse = new LinkedHashSet<>(List.of("Java", "Kubernetes", "PostgreSQL", "Postgres"));

        var first = matcher.computeOverlap(job, forward);
        for (int i = 0; i < 20; i++) {
            assertThat(matcher.computeOverlap(job, forward)).isEqualTo(first);
            assertThat(matcher.computeOverlap(job, reverse)).isEqualTo(first);
            assertThat(matcher.computeOverlap(job, new HashSet<>(forward))).isEqualTo(first);
        }
        // With two confirmed skills sharing a canonical form, the same-name one is the one reported.
        assertThat(first.matches()).extracting(SemanticSkillMatcher.SkillMatch::jobSkill,
                        SemanticSkillMatcher.SkillMatch::candidateSkill, SemanticSkillMatcher.SkillMatch::source)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("PostgreSQL", "PostgreSQL", SemanticSkillMatcher.EXACT),
                        org.assertj.core.groups.Tuple.tuple("K8s", "Kubernetes", SemanticSkillMatcher.SYNONYM),
                        org.assertj.core.groups.Tuple.tuple("Java", "Java", SemanticSkillMatcher.EXACT));
    }

    @Test
    void everyMatchIsLabelledWithHowItMatchedAndCarriesFullCreditOnly() {
        var result = matcher.computeOverlap(List.of("Java", "ReactJS"), Set.of("java", "React"));
        assertThat(result.matches()).extracting(SemanticSkillMatcher.SkillMatch::source)
                .containsExactly(SemanticSkillMatcher.EXACT, SemanticSkillMatcher.SYNONYM);
        assertThat(result.matches()).allSatisfy(m -> assertThat(m.score()).isEqualTo(1.0));
    }

    @Test
    void aTieBetweenTwoSynonymsIsResolvedTheSameWayWhateverTheSetOrder() {
        // Neither confirmed skill has the posting's exact name; both are curated synonyms of it.
        Set<String> oneOrder = new LinkedHashSet<>(List.of("ReactJS", "React JS"));
        Set<String> otherOrder = new LinkedHashSet<>(List.of("React JS", "ReactJS"));

        var a = matcher.computeOverlap(List.of("React.js"), oneOrder);
        var b = matcher.computeOverlap(List.of("React.js"), otherOrder);

        assertThat(a).isEqualTo(b);
        assertThat(a.matches()).singleElement().satisfies(m -> {
            assertThat(m.candidateSkill()).isEqualTo("React JS"); // alphabetically first, case-insensitive
            assertThat(m.source()).isEqualTo(SemanticSkillMatcher.SYNONYM);
        });
    }
}
