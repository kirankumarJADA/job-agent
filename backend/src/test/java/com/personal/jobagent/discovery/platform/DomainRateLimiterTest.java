package com.personal.jobagent.discovery.platform;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A site's request allowance (Arbeitnow's, seen live 2026-12-01) as every run in the process shares it. */
class DomainRateLimiterTest {

    private final AtomicLong clock = new AtomicLong();
    private final List<Long> waits = new ArrayList<>();
    private final DomainRateLimiter limiter = new DomainRateLimiter(DomainRateLimiter.RateLimitConfig.defaults(), ms -> {
        waits.add(ms);
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms));
    });

    @BeforeEach
    void allowThreeRequestsAMinute() {
        limiter.configureWindow("arbeitnow.com", 3, Duration.ofMinutes(1), clock::get);
    }

    private static URI uri(String url) {
        return URI.create(url);
    }

    @Test
    void everyRequestToTheSiteCountsAndRequestsElsewhereDoNot() {
        DomainRateLimiter.SiteAllowanceGate gate = limiter.siteAllowanceGate();

        gate.admit(uri("https://www.arbeitnow.com/api/job-board-api?page=1"), null);
        gate.admit(uri("https://www.arbeitnow.com/jobs/companies/acme/engineer-1"), null);
        gate.admit(uri("https://careers.acme.example/jobs/1"), null);
        gate.admit(uri("https://arbeitnow.com/jobs/companies/acme/engineer-1/apply"), null);

        assertThat(limiter.spareRequests("arbeitnow.com")).isZero();
        assertThat(limiter.spareRequests("careers.acme.example")).isEqualTo(Integer.MAX_VALUE);
        assertThat(waits).isEmpty();
    }

    @Test
    void whileListingTheNextRunWaitsForTheOldestRequestToLeaveTheWindow() {
        DomainRateLimiter.SiteAllowanceGate firstRun = limiter.siteAllowanceGate();
        for (int i = 0; i < 3; i++) firstRun.admit(uri("https://www.arbeitnow.com/jobs/" + i), null);
        clock.addAndGet(TimeUnit.SECONDS.toNanos(20));

        limiter.siteAllowanceGate().admit(uri("https://www.arbeitnow.com/api/job-board-api?page=1"), null);

        assertThat(waits).singleElement().satisfies(ms -> assertThat(ms).isBetween(40_000L, 40_002L));
        assertThat(limiter.spareRequests("arbeitnow.com")).as("the first run's requests have left the window").isEqualTo(2);
    }

    @Test
    void whileCheckingAWaitThatWouldLeaveNoTimeToFinishIsRefusedSoTheRestWaitForTheNextRun() {
        DomainRateLimiter.SiteAllowanceGate gate = limiter.siteAllowanceGate();
        for (int i = 0; i < 3; i++) gate.admit(uri("https://www.arbeitnow.com/jobs/" + i), null);
        gate.checkingUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(5));

        assertThatThrownBy(() -> gate.admit(uri("https://www.arbeitnow.com/jobs/3"), null))
                .isInstanceOfSatisfying(SafeHttpClient.FetchException.class, e -> {
                    assertThat(e.category()).isEqualTo(FailureCategory.BUDGET_EXHAUSTED);
                    assertThat(e.getMessage()).contains("arbeitnow.com allows 3 requests per 60s")
                            .contains("wait for the next run");
                });
        assertThat(waits).isEmpty();
    }

    @Test
    void whileCheckingAWaitThatEndsInTimeIsWaitedRatherThanRefused() {
        DomainRateLimiter.SiteAllowanceGate gate = limiter.siteAllowanceGate();
        for (int i = 0; i < 3; i++) gate.admit(uri("https://www.arbeitnow.com/jobs/" + i), null);
        gate.checkingUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(120));

        gate.admit(uri("https://www.arbeitnow.com/jobs/3"), null);

        assertThat(waits).singleElement().satisfies(ms -> assertThat(ms).isBetween(60_000L, 60_002L));
    }

    @Test
    void aCheckIsStartedOnlyWhenTheSiteCanTakeItsRequestsInTime() {
        DomainRateLimiter.SiteAllowanceGate gate = limiter.siteAllowanceGate();
        gate.admit(uri("https://www.arbeitnow.com/jobs/0"), null);
        gate.admit(uri("https://www.arbeitnow.com/jobs/1"), null);
        long soon = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);

        assertThat(limiter.siteCanTake("arbeitnow.com", 1, soon)).isTrue();
        assertThat(limiter.siteCanTake("arbeitnow.com", 2, soon)).as("one slot frees only in 60 s").isFalse();
        assertThat(limiter.siteCanTake("arbeitnow.com", 2, Long.MAX_VALUE)).as("no deadline: it may wait").isTrue();
        assertThat(limiter.siteCanTake("careers.acme.example", 2, soon)).as("no allowance known").isTrue();

        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
        assertThat(limiter.siteCanTake("arbeitnow.com", 2, soon)).isTrue();
    }

    @Test
    void aWaitThatWouldPassTheRunsDeadlineIsRefusedRatherThanSlept() {
        DomainRateLimiter.SiteAllowanceGate gate = limiter.siteAllowanceGate();
        for (int i = 0; i < 3; i++) gate.admit(uri("https://www.arbeitnow.com/jobs/" + i), null);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);

        assertThatThrownBy(() -> limiter.siteAllowanceGate().admit(uri("https://www.arbeitnow.com/api/job-board-api"), deadline))
                .isInstanceOfSatisfying(SafeHttpClient.FetchException.class, e -> {
                    assertThat(e.category()).isEqualTo(FailureCategory.TIMEOUT);
                    assertThat(e.getMessage()).contains("exceeds the deadline");
                });
        assertThat(waits).isEmpty();
    }

    @Test
    void arbeitnowIsPacedAndKeptBelowWhatItsSiteAdvertises() {
        DomainRateLimiter defaults = new DomainRateLimiter();
        assertThat(defaults.window("www.arbeitnow.com")).hasValueSatisfying(w -> {
            assertThat(w.domain()).isEqualTo("arbeitnow.com");
            assertThat(w.maxRequests()).isLessThan(50);
        });
        DomainRateLimiter.TokenBucket checks = defaults.bucket("www.arbeitnow.com");
        assertThat(checks.getBaseRequestsPerSec()).as("at most one check every 2.5 s").isLessThanOrEqualTo(0.4);
        assertThat(checks.getBurstCapacity()).as("no burst of checks").isEqualTo(1);
        assertThat(defaults.window("boards.greenhouse.io")).isEmpty();
    }

    @Test
    void sustainedRateLimitingHalvesThePaceToItsFloorForThatSiteAloneAndRecoversOnlyGradually() {
        DomainRateLimiter.TokenBucket throttled = limiter.bucket("throttled.example");
        DomainRateLimiter.TokenBucket other = limiter.bucket("other.example");
        double base = throttled.getBaseRequestsPerSec();

        double previous = throttled.getCurrentRequestsPerSec();
        for (int i = 0; i < 6; i++) {
            limiter.onRateLimited("throttled.example");
            double now = throttled.getCurrentRequestsPerSec();
            assertThat(now).as("each 429 lowers the pace until the floor").isLessThanOrEqualTo(previous);
            previous = now;
        }
        assertThat(throttled.getCurrentRequestsPerSec()).as("the pace never drops to zero").isEqualTo(0.5);
        assertThat(throttled.isBackingOff()).as("a 429 starts a cooldown").isTrue();
        assertThat(throttled.tryAcquire()).as("no request during the cooldown").isFalse();
        assertThat(other.getCurrentRequestsPerSec()).as("another site keeps its own pace").isEqualTo(base);
        assertThat(other.tryAcquire()).isTrue();

        // Recovery is additive: one step per three consecutive successes, never back above the base pace.
        for (int i = 0; i < 2; i++) throttled.onSuccess();
        assertThat(throttled.getCurrentRequestsPerSec()).isEqualTo(0.5);
        throttled.onSuccess();
        assertThat(throttled.getCurrentRequestsPerSec()).isEqualTo(1.0);
        for (int i = 0; i < 100; i++) throttled.onSuccess();
        assertThat(throttled.getCurrentRequestsPerSec()).isEqualTo(base);
    }

    @Test
    void concurrentWorkersSharingASiteNeverTakeMoreThanItsBucketHolds() throws Exception {
        DomainRateLimiter.TokenBucket shared = limiter.bucket("shared.example");
        shared.configure(0.0001, 10); // practically no refill during the test: only the burst can be spent
        java.util.concurrent.atomic.AtomicInteger granted = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int w = 0; w < 8; w++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < 50; i++) if (shared.tryAcquire()) granted.incrementAndGet();
            });
            workers.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : workers) t.join(10_000);

        assertThat(granted.get()).as("8 workers x 50 attempts against a burst of 10").isEqualTo(10);
    }
}
