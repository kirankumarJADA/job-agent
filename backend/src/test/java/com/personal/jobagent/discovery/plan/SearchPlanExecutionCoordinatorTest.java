package com.personal.jobagent.discovery.plan;

import com.personal.jobagent.common.MaintenanceModeService;
import com.personal.jobagent.discovery.JobDiscoveryService;
import com.personal.jobagent.discovery.platform.BoardDiscoveryService;
import com.personal.jobagent.jobs.JobMatchService;
import com.personal.jobagent.jobs.JobRepository;
import com.personal.jobagent.preferences.PreferenceSetRecord;
import com.personal.jobagent.preferences.PreferenceSetRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@DisplayName("Phase 2A Hardened: SearchPlanExecutionCoordinator Unit Tests")
class SearchPlanExecutionCoordinatorTest {

    private SearchPlanRepository repository;
    private SearchPlanQueryExpander queryExpander;
    private BoardDiscoveryService boardDiscoveryService;
    private JobRepository jobRepository;
    private JobMatchService jobMatchService;
    private PreferenceSetRepository preferenceSetRepository;
    private JdbcTemplate jdbcTemplate;
    private MaintenanceModeService maintenanceMode;
    private SearchPlanExecutionCoordinator coordinator;

    private final UUID profileId = UUID.randomUUID();
    private final UUID planId = UUID.randomUUID();
    private final UUID sourceId1 = UUID.randomUUID();
    private final UUID sourceId2 = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        repository = mock(SearchPlanRepository.class);
        queryExpander = new SearchPlanQueryExpander();
        boardDiscoveryService = mock(BoardDiscoveryService.class);
        jobRepository = mock(JobRepository.class);
        jobMatchService = mock(JobMatchService.class);
        preferenceSetRepository = mock(PreferenceSetRepository.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        maintenanceMode = new MaintenanceModeService(false);

        coordinator = new SearchPlanExecutionCoordinator(
                repository, queryExpander, boardDiscoveryService, jobRepository,
                jobMatchService, preferenceSetRepository, jdbcTemplate, 45000L, maintenanceMode
        );

        // Default: exclusive lease claimed successfully and completed with fencing
        when(repository.claimExecutionLease(eq(planId), any(UUID.class), anyLong()))
                .thenReturn(true);
        when(repository.completeExecution(eq(planId), any(UUID.class), anyString(), any(), anyInt()))
                .thenReturn(true);
    }

    @Test
    @DisplayName("Executes plan successfully, passes query params to Adzuna, and triggers match reranker")
    void executePlan_success() {
        SearchPlanRecord plan = new SearchPlanRecord(
                planId, profileId, "Senior Java Plan",
                List.of("Java Engineer"), Map.of("skills", List.of("Java", "Spring Boot"), "locations", List.of("London")),
                List.of("ADZUNA"), "DAILY", 10, true, null, Instant.now(), Instant.now()
        );
        when(repository.findByIdAndProfileId(planId, profileId)).thenReturn(Optional.of(plan));

        when(jdbcTemplate.queryForList(contains("FROM job_sources"))).thenReturn(List.of(
                Map.of("id", sourceId1, "kind", "ADZUNA", "display_name", "Adzuna UK", "org_identifier", "gb")
        ));

        UUID jobId1 = UUID.randomUUID();
        UUID jobId2 = UUID.randomUUID();

        BoardDiscoveryService.SourceRunReport report = new BoardDiscoveryService.SourceRunReport(
                "corr-1", sourceId1, "ADZUNA", "OK", true, Map.of(), null, null,
                List.of(
                        new JobDiscoveryService.IngestResult(jobId1, "INSERTED", "key1", "hash1"),
                        new JobDiscoveryService.IngestResult(jobId2, "UPDATED", "key2", "hash2")
                ),
                List.of()
        );
        when(boardDiscoveryService.run(eq(sourceId1), eq(BoardDiscoveryService.Mode.SCHEDULED), anyMap(), any(), any(), anyInt(), anyLong())).thenReturn(report);

        PreferenceSetRecord prefs = new PreferenceSetRecord(
                UUID.randomUUID(), profileId, List.of("Java Engineer"), List.of(), List.of(),
                List.of("Java"), List.of("UK"), List.of("HYBRID"), List.of(), List.of("SENIOR"),
                70000L, "NONE", List.of(), List.of(), "MANUAL", Map.of(), Map.of(), true
        );
        when(preferenceSetRepository.findActiveByProfileId(profileId)).thenReturn(Optional.of(prefs));

        SearchPlanExecutionCoordinator.ExecutionSummary summary = coordinator.executePlan(planId, profileId, true);

        assertThat(summary.status()).isEqualTo("SUCCESS");
        assertThat(summary.sourcesQueried()).isEqualTo(1);
        assertThat(summary.sourcesSucceeded()).isEqualTo(1);
        assertThat(summary.jobsIngested()).isEqualTo(2);
        assertThat(summary.jobsMatched()).isEqualTo(2);
        assertThat(summary.errors()).isEmpty();

        // Verify Adzuna received query parameters
        // The plan's skills still drive the search query, even though MATCH never counts them as candidate skills.
        verify(boardDiscoveryService).run(eq(sourceId1), eq(BoardDiscoveryService.Mode.SCHEDULED), argThat(params ->
                params.containsKey("what") && params.containsKey("where") && params.get("where").equals("London")
                        && String.valueOf(params.get("what")).toLowerCase(java.util.Locale.ROOT).contains("java")
                        && String.valueOf(params.get("what")).toLowerCase(java.util.Locale.ROOT).contains("spring")
        ), eq(planId), any(UUID.class), anyInt(), anyLong());

        // Verify match evaluation was called for both jobs
        verify(jobMatchService).evaluateMatch(eq(jobId1), eq(profileId), any(com.personal.jobagent.jobs.EffectiveMatchingCriteria.class), eq(planId), any(UUID.class));
        verify(jobMatchService).evaluateMatch(eq(jobId2), eq(profileId), any(com.personal.jobagent.jobs.EffectiveMatchingCriteria.class), eq(planId), any(UUID.class));

        // Verify repository completed execution with fencing token
        verify(repository).completeExecution(eq(planId), any(UUID.class), eq("SUCCESS"), isNull(), eq(2));
    }

    @Test
    @DisplayName("Halts querying additional providers once maxResultsPerRun ceiling is reached")
    void executePlan_enforcesMaxResultsCeiling() {
        SearchPlanRecord plan = new SearchPlanRecord(
                planId, profileId, "Capped Plan",
                List.of("Developer"), Map.of(),
                List.of("ADZUNA", "ARBEITNOW"), "DAILY", 2, true, null, Instant.now(), Instant.now()
        );
        when(repository.findByIdAndProfileId(planId, profileId)).thenReturn(Optional.of(plan));

        when(jdbcTemplate.queryForList(contains("FROM job_sources"))).thenReturn(List.of(
                Map.of("id", sourceId1, "kind", "ADZUNA", "display_name", "Adzuna UK", "org_identifier", "gb"),
                Map.of("id", sourceId2, "kind", "ARBEITNOW", "display_name", "Arbeitnow Global", "org_identifier", "global")
        ));

        BoardDiscoveryService.SourceRunReport report1 = new BoardDiscoveryService.SourceRunReport(
                "corr-1", sourceId1, "ADZUNA", "OK", true, Map.of(), null, null,
                List.of(
                        new JobDiscoveryService.IngestResult(UUID.randomUUID(), "INSERTED", "key1", "hash1"),
                        new JobDiscoveryService.IngestResult(UUID.randomUUID(), "INSERTED", "key2", "hash2")
                ),
                List.of()
        );
        when(boardDiscoveryService.run(eq(sourceId1), eq(BoardDiscoveryService.Mode.SCHEDULED), anyMap(), any(), any(), anyInt(), anyLong())).thenReturn(report1);

        SearchPlanExecutionCoordinator.ExecutionSummary summary = coordinator.executePlan(planId, profileId, false);

        assertThat(summary.status()).isEqualTo("SUCCESS");
        assertThat(summary.jobsIngested()).isEqualTo(2);
        assertThat(summary.sourcesQueried()).isEqualTo(1);
        assertThat(summary.notes()).anyMatch(n -> n.contains("Reached per-plan result cap"));

        verify(boardDiscoveryService, times(1)).run(any(), any(), any(), any(), any(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("Handles partial source failures and records PARTIAL status")
    void executePlan_partialFailure() {
        SearchPlanRecord plan = new SearchPlanRecord(
                planId, profileId, "Multi Source Plan",
                List.of("Developer"), Map.of(),
                List.of("ADZUNA", "FREEHIRE"), "DAILY", 50, true, null, Instant.now(), Instant.now()
        );
        when(repository.findByIdAndProfileId(planId, profileId)).thenReturn(Optional.of(plan));

        when(jdbcTemplate.queryForList(contains("FROM job_sources"))).thenReturn(List.of(
                Map.of("id", sourceId1, "kind", "ADZUNA", "display_name", "Adzuna UK", "org_identifier", "gb"),
                Map.of("id", sourceId2, "kind", "FREEHIRE", "display_name", "FreeHire Tech", "org_identifier", "tech")
        ));

        BoardDiscoveryService.SourceRunReport report1 = new BoardDiscoveryService.SourceRunReport(
                "corr-1", sourceId1, "ADZUNA", "OK", true, Map.of(), null, null,
                List.of(new JobDiscoveryService.IngestResult(UUID.randomUUID(), "INSERTED", "key1", "hash1")),
                List.of()
        );
        when(boardDiscoveryService.run(eq(sourceId1), eq(BoardDiscoveryService.Mode.SCHEDULED), anyMap(), any(), any(), anyInt(), anyLong())).thenReturn(report1);

        BoardDiscoveryService.SourceRunReport report2 = new BoardDiscoveryService.SourceRunReport(
                "corr-2", sourceId2, "FREEHIRE", "FAILED", false, Map.of(),
                "RATE_LIMITED", "HTTP 429 Too Many Requests", List.of(), List.of("Rate limited")
        );
        when(boardDiscoveryService.run(eq(sourceId2), eq(BoardDiscoveryService.Mode.SCHEDULED), anyMap(), any(), any(), anyInt(), anyLong())).thenReturn(report2);

        SearchPlanExecutionCoordinator.ExecutionSummary summary = coordinator.executePlan(planId, profileId, false);

        assertThat(summary.status()).isEqualTo("PARTIAL");
        assertThat(summary.sourcesQueried()).isEqualTo(2);
        assertThat(summary.sourcesSucceeded()).isEqualTo(1);
        assertThat(summary.sourcesFailed()).isEqualTo(1);
        assertThat(summary.jobsIngested()).isEqualTo(1);
        assertThat(summary.errors()).anyMatch(e -> e.contains("RATE_LIMITED"));

        verify(repository).completeExecution(eq(planId), any(UUID.class), eq("PARTIAL"), contains("RATE_LIMITED"), eq(1));
    }

    @Test
    @DisplayName("Prevents overlapping execution when execution lease is held by another worker")
    void executePlan_overlappingExecutionPrevented() {
        SearchPlanRecord plan = new SearchPlanRecord(
                planId, profileId, "Plan", List.of(), Map.of(), List.of(), "HOURLY", 50, true, null, Instant.now(), Instant.now()
        );
        when(repository.findByIdAndProfileId(planId, profileId)).thenReturn(Optional.of(plan));

        // Lease claim returns false (another process has the lease)
        when(repository.claimExecutionLease(eq(planId), any(UUID.class), anyLong()))
                .thenReturn(false);

        SearchPlanExecutionCoordinator.ExecutionSummary summary = coordinator.executePlan(planId, profileId, false);

        assertThat(summary.status()).isEqualTo("SKIPPED");
        assertThat(summary.notes()).anyMatch(n -> n.contains("already active"));

        verifyNoInteractions(boardDiscoveryService);
    }

    @Test
    @DisplayName("Catches unexpected execution runtime exception and persists FAILED status")
    void executePlan_handlesUnexpectedExceptionAndPersistsFailed() {
        SearchPlanRecord plan = new SearchPlanRecord(
                planId, profileId, "Plan", List.of("Crash Engineer"), Map.of(), List.of("ADZUNA"), "DAILY", 50, true, null, Instant.now(), Instant.now()
        );
        when(repository.findByIdAndProfileId(planId, profileId)).thenReturn(Optional.of(plan));

        when(jdbcTemplate.queryForList(contains("FROM job_sources"))).thenThrow(new RuntimeException("Simulated DB connection failure"));

        SearchPlanExecutionCoordinator.ExecutionSummary summary = coordinator.executePlan(planId, profileId, false);

        assertThat(summary.status()).isEqualTo("FAILED");
        assertThat(summary.errors()).anyMatch(e -> e.contains("Simulated DB connection failure"));

        // Verifies FAILED status is persisted with the owner token
        verify(repository).completeExecution(eq(planId), any(UUID.class), eq("FAILED"), contains("Simulated DB connection failure"), eq(0));
    }

    @Test
    @DisplayName("Honors maintenance mode by pausing search plan execution")
    void executePlan_skipsDuringMaintenance() {
        MaintenanceModeService mm = mock(MaintenanceModeService.class);
        when(mm.isMaintenanceMode()).thenReturn(true);

        SearchPlanExecutionCoordinator coordWithMm = new SearchPlanExecutionCoordinator(
                repository, queryExpander, boardDiscoveryService, jobRepository,
                jobMatchService, preferenceSetRepository, jdbcTemplate, 45000L, mm
        );

        SearchPlanExecutionCoordinator.ExecutionSummary summary = coordWithMm.executePlan(planId, profileId, false);

        assertThat(summary.status()).isEqualTo("SKIPPED");
        assertThat(summary.notes()).anyMatch(n -> n.contains("maintenance mode"));
        verifyNoInteractions(boardDiscoveryService);
    }

    @Test
    @DisplayName("Global budget counts only INSERTED and UPDATED, ignoring TOUCHED across multiple sources")
    void globalBudgetCountsOnlyInsertedAndUpdated() {
        SearchPlanRecord plan = new SearchPlanRecord(
                planId, profileId, "Multi-source Plan",
                List.of("Engineer"), Map.of(), List.of("ADZUNA", "GREENHOUSE"), "DAILY", 5, true, null, Instant.now(), Instant.now()
        );
        when(repository.findByIdAndProfileId(planId, profileId)).thenReturn(Optional.of(plan));

        when(jdbcTemplate.queryForList(contains("FROM job_sources"))).thenReturn(List.of(
                Map.of("id", sourceId1, "kind", "ADZUNA", "display_name", "Source 1", "org_identifier", "gb"),
                Map.of("id", sourceId2, "kind", "GREENHOUSE", "display_name", "Source 2", "org_identifier", "gh")
        ));

        // Source 1 returns 10 TOUCHED jobs and 2 INSERTED jobs
        List<JobDiscoveryService.IngestResult> s1Results = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            s1Results.add(new JobDiscoveryService.IngestResult(UUID.randomUUID(), "TOUCHED", "k" + i, "h" + i));
        }
        s1Results.add(new JobDiscoveryService.IngestResult(UUID.randomUUID(), "INSERTED", "new1", "h_new1"));
        s1Results.add(new JobDiscoveryService.IngestResult(UUID.randomUUID(), "INSERTED", "new2", "h_new2"));

        BoardDiscoveryService.SourceRunReport report1 = new BoardDiscoveryService.SourceRunReport(
                "corr-1", sourceId1, "ADZUNA", "OK", true, Map.of(), null, null, s1Results, List.of()
        );
        // Source 2 returns 3 INSERTED jobs (meeting global budget of 5)
        UUID s2Job1 = UUID.randomUUID();
        UUID s2Job2 = UUID.randomUUID();
        UUID s2Job3 = UUID.randomUUID();
        BoardDiscoveryService.SourceRunReport report2 = new BoardDiscoveryService.SourceRunReport(
                "corr-2", sourceId2, "GREENHOUSE", "OK", true, Map.of(), null, null,
                List.of(
                        new JobDiscoveryService.IngestResult(s2Job1, "INSERTED", "s2_1", "h1"),
                        new JobDiscoveryService.IngestResult(s2Job2, "INSERTED", "s2_2", "h2"),
                        new JobDiscoveryService.IngestResult(s2Job3, "INSERTED", "s2_3", "h3")
                ),
                List.of()
        );

        // Two equally weighted sources share the initial five slots.
        when(boardDiscoveryService.run(eq(sourceId1), any(), anyMap(), any(), any(), anyInt(), anyLong())).thenReturn(report1);
        // Source 1 produced 2 new results (10 TOUCHED did not count); remaining budget passed to source 2 is 3
        when(boardDiscoveryService.run(eq(sourceId2), any(), anyMap(), any(), any(), eq(3), anyLong())).thenReturn(report2);

        SearchPlanExecutionCoordinator.ExecutionSummary summary = coordinator.executePlan(planId, profileId, true);

        assertThat(summary.status()).isEqualTo("SUCCESS");
        assertThat(summary.sourcesQueried()).isEqualTo(2);
        assertThat(summary.jobsIngested()).isEqualTo(5); // exactly 2 from s1 + 3 from s2
    }

    // ── result-budget allocation across sources ─────────────────────────────

    private record BoardRow(UUID id, String kind, String displayName) {}

    private SearchPlanRecord planWith(int budget, Map<String, Object> facets, String... targets) {
        return new SearchPlanRecord(planId, profileId, "Allocation Plan", List.of("Engineer"), facets,
                List.of(targets), "DAILY", budget, true, null, Instant.now(), Instant.now());
    }

    private void sources(BoardRow... rows) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (BoardRow row : rows) {
            result.add(Map.of("id", row.id(), "kind", row.kind(), "display_name", row.displayName(), "org_identifier", "x"));
        }
        when(jdbcTemplate.queryForList(contains("FROM job_sources"))).thenReturn(result);
    }

    /** A board that fills whatever share it is given (up to {@code yield}), recording the share it was offered. */
    private void boardFillingItsShare(BoardRow row, int yield, Map<String, Integer> offered) {
        when(boardDiscoveryService.run(eq(row.id()), any(), anyMap(), any(), any(), anyInt(), anyLong())).thenAnswer(inv -> {
            int share = inv.getArgument(5);
            offered.put(row.displayName(), share);
            List<JobDiscoveryService.IngestResult> ingested = new ArrayList<>();
            for (int i = 0; i < Math.min(share, yield); i++) {
                ingested.add(new JobDiscoveryService.IngestResult(UUID.randomUUID(), "INSERTED", row.displayName() + i, "h" + i));
            }
            return new BoardDiscoveryService.SourceRunReport("c", row.id(), row.kind(), "OK", true, Map.of(), null, null,
                    ingested, List.of());
        });
    }

    @Test
    @DisplayName("Equally weighted sources share the budget; the alphabetically first source no longer takes it all")
    void equallyWeightedSourcesShareTheBudget() {
        BoardRow arbeitnow = new BoardRow(UUID.randomUUID(), "ARBEITNOW", "Arbeitnow");
        BoardRow freehire = new BoardRow(UUID.randomUUID(), "FREEHIRE", "FreeHire Backend");
        BoardRow greenhouse = new BoardRow(UUID.randomUUID(), "GREENHOUSE", "Greenhouse Stripe");
        when(repository.findByIdAndProfileId(planId, profileId))
                .thenReturn(Optional.of(planWith(10, Map.of(), "ARBEITNOW", "FREEHIRE", "GREENHOUSE")));
        sources(arbeitnow, freehire, greenhouse); // the production query orders by display name
        Map<String, Integer> offered = new LinkedHashMap<>();
        for (BoardRow row : List.of(arbeitnow, freehire, greenhouse)) boardFillingItsShare(row, 100, offered);

        var summary = coordinator.executePlan(planId, profileId, true);

        // Before the fix the first board alphabetically was offered all 10 and the others nothing.
        assertThat(offered).containsOnlyKeys("Arbeitnow", "FreeHire Backend", "Greenhouse Stripe");
        assertThat(offered.values()).containsExactlyInAnyOrder(4, 3, 3);
        assertThat(summary.jobsIngested()).isEqualTo(10);
        assertThat(summary.status()).isEqualTo("SUCCESS");
    }

    @Test
    void aSingleSlotHasTheExactWeightedProbabilityAcrossRoundingOffsets() {
        // Enumerate every possible first draw for weights 1 and 3.
        int selected = 0;
        Set<Long> offsets = new HashSet<>();
        for (long seed = 0; offsets.size() < 4; seed++) {
            if (offsets.add(new SplittableRandom(seed).nextLong(4))) {
                selected += SearchPlanExecutionCoordinator.weightedShare(1, 1, 4, new SplittableRandom(seed));
            }
        }
        assertThat(selected).isOne();
    }

    @Test
    void trailingEmptyBoardReturnsUnusedCapacityToEarlierProductiveBoard() {
        BoardRow full = new BoardRow(UUID.randomUUID(), "GREENHOUSE", "A Full");
        BoardRow empty = new BoardRow(UUID.randomUUID(), "ADZUNA", "Z Empty");
        when(repository.findByIdAndProfileId(planId, profileId))
                .thenReturn(Optional.of(planWith(6, Map.of(), "GREENHOUSE", "ADZUNA")));
        sources(full, empty);
        Map<String, Integer> offered = new LinkedHashMap<>();
        boardFillingItsShare(full, 100, offered);
        boardFillingItsShare(empty, 0, offered);
        var result = coordinator.executePlan(planId, profileId, true);
        assertThat(result.jobsIngested()).isEqualTo(6);
        assertThat(result.sourcesQueried()).isEqualTo(2);
        assertThat(result.sourcesSucceeded()).isEqualTo(2);
    }

    @Test
    @DisplayName("Configured weights set each source's share, ahead of alphabetical order; a display name overrides its platform")
    void configuredWeightsSetEachSourcesShare() {
        BoardRow alpha = new BoardRow(UUID.randomUUID(), "ADZUNA", "Alpha Adzuna");
        BoardRow zeta = new BoardRow(UUID.randomUUID(), "GREENHOUSE", "Zeta Greenhouse");
        BoardRow omega = new BoardRow(UUID.randomUUID(), "GREENHOUSE", "Omega Greenhouse");
        when(repository.findByIdAndProfileId(planId, profileId)).thenReturn(Optional.of(planWith(12,
                Map.of("sourceWeights", Map.of("GREENHOUSE", 3, "Omega Greenhouse", 2)), "ADZUNA", "GREENHOUSE")));
        sources(alpha, omega, zeta);
        Map<String, Integer> offered = new LinkedHashMap<>();
        for (BoardRow row : List.of(alpha, zeta, omega)) boardFillingItsShare(row, 100, offered);

        coordinator.executePlan(planId, profileId, true);

        // Weights: Zeta 3 (platform), Omega 2 (its own name), Alpha 1 (default). 12 * 3/6 = 6, 6 * 2/3 = 4, then 2.
        assertThat(offered).containsExactly(Map.entry("Zeta Greenhouse", 6), Map.entry("Omega Greenhouse", 4),
                Map.entry("Alpha Adzuna", 2));
    }

    @Test
    @DisplayName("A low-yield or failing source passes its unused share to the sources after it")
    void unusedSharesPassToTheRemainingSources() {
        BoardRow empty = new BoardRow(UUID.randomUUID(), "ARBEITNOW", "A Empty");
        BoardRow broken = new BoardRow(UUID.randomUUID(), "FREEHIRE", "B Broken");
        BoardRow full = new BoardRow(UUID.randomUUID(), "GREENHOUSE", "C Full");
        when(repository.findByIdAndProfileId(planId, profileId))
                .thenReturn(Optional.of(planWith(9, Map.of(), "ARBEITNOW", "FREEHIRE", "GREENHOUSE")));
        sources(empty, broken, full);
        Map<String, Integer> offered = new LinkedHashMap<>();
        boardFillingItsShare(empty, 0, offered);
        when(boardDiscoveryService.run(eq(broken.id()), any(), anyMap(), any(), any(), anyInt(), anyLong()))
                .thenAnswer(inv -> {
                    offered.put("B Broken", inv.getArgument(5));
                    throw new IllegalStateException("upstream outage");
                });
        boardFillingItsShare(full, 100, offered);

        var summary = coordinator.executePlan(planId, profileId, true);

        assertThat(offered).containsEntry("A Empty", 3).containsEntry("C Full", 9);
        assertThat(offered.get("B Broken")).isBetween(4, 5);
        assertThat(summary.jobsIngested()).isEqualTo(9);
        assertThat(summary.sourcesFailed()).isEqualTo(1);
        assertThat(summary.errors()).anyMatch(e -> e.contains("B Broken") && e.contains("upstream outage"));
    }

    @Test
    @DisplayName("A source refused before running (platform unavailable) is skipped with a note, not counted as a failure")
    void aRefusedSourceIsSkippedNotFailed() {
        BoardRow tsenta = new BoardRow(UUID.randomUUID(), "TSENTA", "A Tsenta");
        BoardRow greenhouse = new BoardRow(UUID.randomUUID(), "GREENHOUSE", "B Greenhouse");
        when(repository.findByIdAndProfileId(planId, profileId))
                .thenReturn(Optional.of(planWith(6, Map.of(), "TSENTA", "GREENHOUSE")));
        sources(tsenta, greenhouse);
        when(boardDiscoveryService.run(eq(tsenta.id()), any(), anyMap(), any(), any(), anyInt(), anyLong()))
                .thenThrow(new BoardDiscoveryService.RunRefused("Tsenta discovery is blocked: listing pages removed", false));
        Map<String, Integer> offered = new LinkedHashMap<>();
        boardFillingItsShare(greenhouse, 100, offered);

        var summary = coordinator.executePlan(planId, profileId, true);

        assertThat(offered).containsExactly(Map.entry("B Greenhouse", 6));
        assertThat(summary.status()).isEqualTo("SUCCESS");
        assertThat(summary.sourcesFailed()).isZero();
        assertThat(summary.sourcesQueried()).isEqualTo(1);
        assertThat(summary.notes()).anyMatch(n -> n.contains("Skipped source A Tsenta") && n.contains("blocked"));
    }

    @Test
    @DisplayName("executePlanWithReservedLease uses existing reserved owner token and skips claiming new lease")
    void executePlanWithReservedLease_usesReservedToken() {
        UUID reservedToken = UUID.randomUUID();
        SearchPlanRecord plan = new SearchPlanRecord(
                planId, profileId, "Reserved Plan",
                List.of("DevOps"), Map.of(), List.of("ADZUNA"), "DAILY", 10, true, null, Instant.now(), Instant.now()
        );
        when(repository.findByIdAndProfileId(planId, profileId)).thenReturn(Optional.of(plan));
        when(jdbcTemplate.queryForList(contains("FROM job_sources"))).thenReturn(List.of(
                Map.of("id", sourceId1, "kind", "ADZUNA", "display_name", "Adzuna UK", "org_identifier", "gb")
        ));
        BoardDiscoveryService.SourceRunReport report = new BoardDiscoveryService.SourceRunReport(
                "corr-res", sourceId1, "ADZUNA", "OK", true, Map.of(), null, null, List.of(), List.of()
        );
        when(boardDiscoveryService.run(eq(sourceId1), any(), anyMap(), any(), any(), anyInt(), anyLong())).thenReturn(report);
        when(repository.completeExecution(eq(planId), eq(reservedToken), anyString(), any(), anyInt())).thenReturn(true);

        SearchPlanExecutionCoordinator.ExecutionSummary summary =
                coordinator.executePlanWithReservedLease(planId, profileId, reservedToken, true);

        assertThat(summary.status()).isEqualTo("SUCCESS");
        // Verify repository.claimExecutionLease was NEVER invoked because lease was already reserved
        verify(repository, never()).claimExecutionLease(eq(planId), any(UUID.class), anyLong());
        // Verify completeExecution was called with the exact reservedToken
        verify(repository).completeExecution(eq(planId), eq(reservedToken), eq("SUCCESS"), any(), eq(0));
    }
}
