package com.personal.jobagent.discovery;

import com.personal.jobagent.common.AutomationMetrics;
import com.personal.jobagent.discovery.platform.BoardDiscoveryService;
import com.personal.jobagent.discovery.platform.PlatformRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Scheduled discovery across instances, on real PostgreSQL 16: two {@link DiscoveryScheduler}s share one database
 * the way two backend instances share production. A source occurrence is claimed by a single conditional update of
 * {@code job_sources.scheduled_owner}/{@code scheduled_until}, so at most one instance runs it; a lease left by a
 * crashed instance expires and is taken over; a live lease is respected; and one failing source never stops the
 * sweep from running the others. The board run itself is stubbed, so these tests prove the claim protocol, not
 * board fetching.
 */
@SpringBootTest(properties = {"app.discovery.scheduler-enabled=false"})
@Testcontainers
class DiscoverySchedulerLeaseIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformRegistry registry;

    /** Runs per source and the most runs of one source in flight at the same moment. */
    private final Map<UUID, AtomicInteger> runs = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicInteger> inFlight = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicInteger> maxInFlight = new ConcurrentHashMap<>();

    @BeforeEach
    void onlyOurSourcesAreDue() {
        // Seeded sources must not take part: these tests own every schedulable source.
        jdbc.update("update job_sources set schedule_cron = null");
        runs.clear();
        inFlight.clear();
        maxInFlight.clear();
    }

    private UUID dueSource(String label) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy, schedule_cron, enabled)
                values (?, 'GREENHOUSE', ?, ?, '{"discovery": true}', 'DISCOVERY_ONLY', '0 * * * * *', true)
                """, id, "lease-" + id, label);
        return id;
    }

    private static BoardDiscoveryService.SourceRunReport ok(UUID source) {
        return new BoardDiscoveryService.SourceRunReport("corr", source, "GREENHOUSE", "ok", false,
                Map.of(), null, null, List.of(), List.of());
    }

    /** A board run that records itself and, for {@code hold}, waits until the test lets it finish. */
    private BoardDiscoveryService boards(UUID hold, CountDownLatch entered, CountDownLatch release, UUID failing) {
        BoardDiscoveryService boards = mock(BoardDiscoveryService.class);
        when(boards.run(any(), any(), any(), any(), any(), any(), anyLong())).thenAnswer(invocation -> {
            UUID source = invocation.getArgument(0);
            runs.computeIfAbsent(source, k -> new AtomicInteger()).incrementAndGet();
            int now = inFlight.computeIfAbsent(source, k -> new AtomicInteger()).incrementAndGet();
            maxInFlight.computeIfAbsent(source, k -> new AtomicInteger()).accumulateAndGet(now, Math::max);
            try {
                if (source.equals(failing)) throw new IllegalStateException("board exploded");
                if (source.equals(hold)) {
                    entered.countDown();
                    assertThat(release.await(30, TimeUnit.SECONDS)).as("test released the held run").isTrue();
                }
                return ok(source);
            } finally {
                inFlight.get(source).decrementAndGet();
            }
        });
        return boards;
    }

    private DiscoveryScheduler instance(BoardDiscoveryService boards) {
        return new DiscoveryScheduler(jdbc, boards, registry, 10, true, new AutomationMetrics(new SimpleMeterRegistry()));
    }

    private int runsOf(UUID source) {
        AtomicInteger n = runs.get(source);
        return n == null ? 0 : n.get();
    }

    private Map<String, Object> lease(UUID source) {
        return jdbc.queryForMap("select scheduled_owner, scheduled_until from job_sources where id = ?", source);
    }

    @Test
    void twoInstancesRacingForTheSameOccurrenceRunItOnceAndReleaseTheLease() throws Exception {
        UUID source = dueSource("contended");
        for (int round = 0; round < 10; round++) {
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            DiscoveryScheduler a = instance(boards(source, entered, release, null));
            DiscoveryScheduler b = instance(boards(source, entered, release, null));
            CyclicBarrier start = new CyclicBarrier(2);
            Thread ta = new Thread(() -> { await(start); a.runDueSources(); });
            Thread tb = new Thread(() -> { await(start); b.runDueSources(); });
            ta.start();
            tb.start();

            assertThat(entered.await(30, TimeUnit.SECONDS)).as("round %d: one instance claimed the source", round).isTrue();
            // While the winner holds the lease, the loser's sweep finishes without running the source.
            waitForOneToFinish(ta, tb);
            assertThat(lease(source).get("scheduled_owner")).as("round %d: lease held during the run", round).isNotNull();
            release.countDown();
            ta.join(30_000);
            tb.join(30_000);

            assertThat(runsOf(source)).as("round %d: exactly one run per occurrence", round).isEqualTo(round + 1);
            assertThat(maxInFlight.get(source).get()).as("never two runs of one source at once").isEqualTo(1);
            assertThat(lease(source)).as("round %d: the lease is released after the run", round)
                    .containsEntry("scheduled_owner", null).containsEntry("scheduled_until", null);
        }
    }

    @Test
    void aLeaseLeftByACrashedInstanceExpiresAndIsTakenOverWhileALiveLeaseIsRespected() {
        UUID crashed = dueSource("crashed instance");
        UUID live = dueSource("live instance");
        UUID crashedOwner = UUID.randomUUID(), liveOwner = UUID.randomUUID();
        jdbc.update("update job_sources set scheduled_owner = ?, scheduled_until = clock_timestamp() - interval '1 minute' where id = ?",
                crashedOwner, crashed);
        jdbc.update("update job_sources set scheduled_owner = ?, scheduled_until = clock_timestamp() + interval '10 minutes' where id = ?",
                liveOwner, live);

        instance(boards(null, new CountDownLatch(0), new CountDownLatch(0), null)).runDueSources();

        assertThat(runsOf(crashed)).as("an expired lease is recovered").isEqualTo(1);
        assertThat(lease(crashed)).containsEntry("scheduled_owner", null);
        assertThat(runsOf(live)).as("a live lease belongs to the instance still running it").isZero();
        assertThat(lease(live)).containsEntry("scheduled_owner", liveOwner);
    }

    @Test
    void aFailingSourceIsRecordedAndReleasedWithoutStoppingTheOthers() {
        UUID failing = dueSource("failing");
        UUID healthy = dueSource("healthy");

        instance(boards(null, new CountDownLatch(0), new CountDownLatch(0), failing)).runDueSources();

        assertThat(runsOf(failing)).isEqualTo(1);
        assertThat(runsOf(healthy)).as("the sweep went on after the failure").isEqualTo(1);
        Map<String, Object> failed = jdbc.queryForMap(
                "select failure_streak, last_run_at, health->>'status' as status, scheduled_owner from job_sources where id = ?", failing);
        assertThat(failed).containsEntry("failure_streak", 1).containsEntry("status", "failed").containsEntry("scheduled_owner", null);
        assertThat(failed.get("last_run_at")).isNotNull();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Waits until one sweep has returned: the loser, since the winner is held inside its run. */
    private static void waitForOneToFinish(Thread a, Thread b) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (a.isAlive() && b.isAlive()) {
            if (System.nanoTime() > deadline) throw new AssertionError("neither sweep finished");
            a.join(50);
        }
    }
}
