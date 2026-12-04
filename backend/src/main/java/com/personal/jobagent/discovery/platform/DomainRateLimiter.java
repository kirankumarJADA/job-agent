package com.personal.jobagent.discovery.platform;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Proactive, adaptive per-domain token bucket rate limiter for ATS domains.
 *
 * <p>Key capabilities:
 * <ul>
 *   <li><b>Per-domain Token Bucket:</b> Isolates rate limits by canonical ATS domain
 *       (e.g. {@code greenhouse.io}, {@code lever.co}, {@code ashbyhq.com}) across concurrent scans;</li>
 *   <li><b>Burst Capacity:</b> Allows an initial burst of requests up to configured capacity
 *       before imposing proactive rate limiting delays;</li>
 *   <li><b>Configurable Rates:</b> Allows per-domain requests/sec and burst capacity configuration;</li>
 *   <li><b>Adaptive Backoff (AIMD):</b> On HTTP 429 / {@code RATE_LIMITED}, drains available tokens,
 *       halves the request rate, and sets a penalty backoff window; on consecutive successes,
 *       gradually recovers back to the base configured rate;</li>
 *   <li><b>Fail-Closed Deadline Guard:</b> If waiting for a token exceeds the execution deadline,
 *       aborts immediately with a {@link FailureCategory#TIMEOUT} exception rather than hanging;</li>
 *   <li><b>Sleeper Seam:</b> Supports virtual time / recording sleepers for fast, deterministic unit testing.</li>
 * </ul>
 */
public class DomainRateLimiter {

    public record RateLimitConfig(double requestsPerSec, int burstCapacity, double minRequestsPerSec,
                                  double backoffMultiplier, double recoveryStep, int recoveryThreshold,
                                  long baseBackoffMs, long maxBackoffMs) {
        public static RateLimitConfig defaults() {
            return new RateLimitConfig(5.0, 10, 0.5, 0.5, 0.5, 3, 1000L, 15000L);
        }

        public static RateLimitConfig of(double requestsPerSec, int burstCapacity) {
            return new RateLimitConfig(requestsPerSec, burstCapacity, Math.min(0.5, requestsPerSec / 10.0),
                    0.5, 0.5, 3, 1000L, 15000L);
        }
    }

    public static final class TokenBucket {
        private final LongSupplier clock;
        private final String domain;
        private volatile double baseRequestsPerSec;
        private volatile int burstCapacity;
        private final double minRequestsPerSec;
        private final double backoffMultiplier;
        private final double recoveryStep;
        private final int recoveryThreshold;
        private final long baseBackoffMs;
        private final long maxBackoffMs;

        private double currentRequestsPerSec;
        private double tokens;
        private long lastRefillNanos;
        private long backoffUntilNanos;
        private int consecutiveSuccesses;
        private int consecutiveRateLimits;

        public TokenBucket(String domain, RateLimitConfig config) {
            this(domain, config, System::nanoTime);
        }

        /** {@code clock} is the bucket's time source in nanoseconds; production uses {@link System#nanoTime()}. */
        TokenBucket(String domain, RateLimitConfig config, LongSupplier clock) {
            this.clock = clock;
            this.domain = domain;
            this.baseRequestsPerSec = config.requestsPerSec();
            this.burstCapacity = config.burstCapacity();
            this.minRequestsPerSec = config.minRequestsPerSec();
            this.backoffMultiplier = config.backoffMultiplier();
            this.recoveryStep = config.recoveryStep();
            this.recoveryThreshold = config.recoveryThreshold();
            this.baseBackoffMs = config.baseBackoffMs();
            this.maxBackoffMs = config.maxBackoffMs();

            this.currentRequestsPerSec = this.baseRequestsPerSec;
            this.tokens = this.burstCapacity;
            this.lastRefillNanos = clock.getAsLong();
            this.backoffUntilNanos = 0L;
            this.consecutiveSuccesses = 0;
            this.consecutiveRateLimits = 0;
        }

        public synchronized void configure(double requestsPerSec, int burstCapacity) {
            if (requestsPerSec <= 0 || burstCapacity <= 0) {
                throw new IllegalArgumentException("requestsPerSec and burstCapacity must be positive");
            }
            this.baseRequestsPerSec = requestsPerSec;
            this.burstCapacity = burstCapacity;
            this.currentRequestsPerSec = requestsPerSec;
            this.tokens = Math.min(this.tokens, burstCapacity);
        }

        /**
         * Reserves a token and calculates required wait time in nanoseconds.
         * The lock is held only during calculation; actual sleeping is performed outside the lock.
         */
        public synchronized long reserve(long deadlineNanos) {
            long now = clock.getAsLong();
            long effectiveStart;

            if (now < backoffUntilNanos) {
                effectiveStart = backoffUntilNanos;
                if (lastRefillNanos < backoffUntilNanos) {
                    lastRefillNanos = backoffUntilNanos;
                }
            } else {
                effectiveStart = now;
            }

            // Refill tokens based on elapsed time up to effectiveStart
            if (effectiveStart > lastRefillNanos) {
                double elapsedSec = (effectiveStart - lastRefillNanos) / 1_000_000_000.0;
                tokens = Math.min(burstCapacity, tokens + (elapsedSec * currentRequestsPerSec));
                lastRefillNanos = effectiveStart;
            }

            long waitNanos;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                waitNanos = Math.max(0L, backoffUntilNanos - now);
            } else {
                double deficit = 1.0 - tokens;
                long delayNanos = (long) Math.ceil((deficit / currentRequestsPerSec) * 1_000_000_000.0);
                tokens = 0.0;
                lastRefillNanos = lastRefillNanos + delayNanos;
                waitNanos = Math.max(0L, lastRefillNanos - now);
            }

            if (deadlineNanos > 0 && now + waitNanos >= deadlineNanos) {
                throw new SafeHttpClient.FetchException(FailureCategory.TIMEOUT,
                        "Domain " + domain + " rate limit delay (" + (waitNanos / 1_000_000) + "ms) exceeds deadline", 0);
            }

            return waitNanos;
        }

        /**
         * Acquires a token, sleeping via the provided sleeper if required.
         */
        public long acquire(long deadlineNanos, SafeHttpClient.Sleeper sleeper) throws InterruptedException {
            long waitNanos = reserve(deadlineNanos);
            if (waitNanos > 0 && sleeper != null) {
                long waitMs = (waitNanos + 999_999L) / 1_000_000L;
                sleeper.sleep(waitMs);
            }
            return waitNanos;
        }

        public synchronized boolean tryAcquire() {
            long now = clock.getAsLong();
            if (now < backoffUntilNanos) {
                return false;
            }
            if (now > lastRefillNanos) {
                double elapsedSec = (now - lastRefillNanos) / 1_000_000_000.0;
                tokens = Math.min(burstCapacity, tokens + (elapsedSec * currentRequestsPerSec));
                lastRefillNanos = now;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }

        /**
         * Adaptive multiplicative decrease on HTTP 429 rate limit response.
         */
        public synchronized void onRateLimited() {
            consecutiveRateLimits++;
            consecutiveSuccesses = 0;
            // Drain remaining burst tokens
            tokens = 0.0;
            // Multiplicative decrease: cut rate in half, bounded by minRequestsPerSec
            currentRequestsPerSec = Math.max(minRequestsPerSec, currentRequestsPerSec * backoffMultiplier);
            // Exponential penalty cooldown backoff
            long backoffMs = Math.min(maxBackoffMs, baseBackoffMs * (1L << Math.min(consecutiveRateLimits - 1, 4)));
            backoffUntilNanos = clock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(backoffMs);
            lastRefillNanos = backoffUntilNanos;
        }

        /**
         * Adaptive additive increase on successful response.
         */
        public synchronized void onSuccess() {
            consecutiveRateLimits = 0;
            consecutiveSuccesses++;
            if (currentRequestsPerSec < baseRequestsPerSec) {
                if (consecutiveSuccesses >= recoveryThreshold) {
                    currentRequestsPerSec = Math.min(baseRequestsPerSec, currentRequestsPerSec + recoveryStep);
                    consecutiveSuccesses = 0;
                }
            }
        }

        public synchronized void reset() {
            this.currentRequestsPerSec = this.baseRequestsPerSec;
            this.tokens = this.burstCapacity;
            this.lastRefillNanos = clock.getAsLong();
            this.backoffUntilNanos = 0L;
            this.consecutiveSuccesses = 0;
            this.consecutiveRateLimits = 0;
        }

        public synchronized double getAvailableTokens() {
            long now = clock.getAsLong();
            if (now > lastRefillNanos && now >= backoffUntilNanos) {
                double elapsedSec = (now - lastRefillNanos) / 1_000_000_000.0;
                return Math.min(burstCapacity, tokens + (elapsedSec * currentRequestsPerSec));
            }
            return tokens;
        }

        public double getCurrentRequestsPerSec() {
            return currentRequestsPerSec;
        }

        public double getBaseRequestsPerSec() {
            return baseRequestsPerSec;
        }

        public int getBurstCapacity() {
            return burstCapacity;
        }

        public synchronized boolean isBackingOff() {
            return clock.getAsLong() < backoffUntilNanos;
        }

        public String getDomain() {
            return domain;
        }
    }

    /**
     * A site's own request allowance, shared by every run in this process: at most {@code maxRequests} requests in
     * any {@code window}. The token buckets above take one token per listing or detail check; this counts every
     * request actually sent to the site, including listing pages, redirect hops and retries.
     */
    public static final class RequestWindow {
        private final String domain;
        private final int maxRequests;
        private final long windowNanos;
        private final LongSupplier clock;
        private final ArrayDeque<Long> sent = new ArrayDeque<>();

        RequestWindow(String domain, int maxRequests, Duration window, LongSupplier clock) {
            if (maxRequests <= 0 || window.isZero() || window.isNegative()) {
                throw new IllegalArgumentException("a request window needs a positive allowance and duration");
            }
            this.domain = domain;
            this.maxRequests = maxRequests;
            this.windowNanos = window.toNanos();
            this.clock = clock;
        }

        /** Takes a slot and returns 0; when every slot is taken, returns the nanoseconds until the oldest frees. */
        synchronized long reserve() {
            long now = clock.getAsLong();
            expire(now);
            if (sent.size() < maxRequests) {
                sent.addLast(now);
                return 0L;
            }
            return Math.max(1L, sent.peekFirst() + windowNanos - now);
        }

        /** Requests the site would still accept from this process right now. */
        public synchronized int available() {
            expire(clock.getAsLong());
            return maxRequests - sent.size();
        }

        /** Nanoseconds until {@code requests} slots are free at once (0 if they are free now). */
        synchronized long nanosUntil(int requests) {
            long now = clock.getAsLong();
            expire(now);
            int free = maxRequests - sent.size();
            if (free >= requests) return 0L;
            if (requests > maxRequests) return Long.MAX_VALUE;
            java.util.Iterator<Long> oldest = sent.iterator();
            long freedAt = 0L;
            for (int k = 0; k < requests - free; k++) freedAt = oldest.next();
            return Math.max(1L, freedAt + windowNanos - now);
        }

        private void expire(long now) {
            while (!sent.isEmpty() && now - sent.peekFirst() >= windowNanos) sent.pollFirst();
        }

        public String domain() {
            return domain;
        }

        public int maxRequests() {
            return maxRequests;
        }

        private String describe() {
            return domain + " allows " + maxRequests + " requests per " + TimeUnit.NANOSECONDS.toSeconds(windowNanos) + "s";
        }
    }

    /**
     * Keeps one run's requests inside each site's allowance by waiting for a free slot. While the run lists, a wait
     * may last until the run's deadline. After {@link #checkingUntil(long)}, a wait must end before the given time,
     * which leaves room to finish the check; otherwise the request is refused and the listings still unchecked wait
     * for the next run instead of turning this run into a timeout.
     */
    public final class SiteAllowanceGate implements SafeHttpClient.RequestGate {
        private volatile boolean checking;
        private volatile long checkLatestNanos = Long.MAX_VALUE;

        public void checkingUntil(long latestNanos) {
            checkLatestNanos = latestNanos;
            checking = true;
        }

        @Override
        public void admit(URI uri, Long deadlineNanos) {
            RequestWindow window = windows.get(canonicalDomain(uri.getHost()));
            if (window == null) return;
            // Each wait ends when the oldest request leaves the window; only other runs taking slots can repeat it.
            for (int attempt = 0; attempt <= window.maxRequests; attempt++) {
                long waitNanos = window.reserve();
                if (waitNanos == 0) return;
                long waitMs = TimeUnit.NANOSECONDS.toMillis(waitNanos) + 1;
                if (checking && !endsBefore(waitNanos, checkLatestNanos)) {
                    throw new SafeHttpClient.FetchException(FailureCategory.BUDGET_EXHAUSTED,
                            window.describe() + "; no slot frees in time for this run, the rest wait for the next run", 0);
                }
                if (!checking && deadlineNanos != null && !endsBefore(waitNanos, deadlineNanos)) {
                    throw new SafeHttpClient.FetchException(FailureCategory.TIMEOUT,
                            window.describe() + "; waiting " + waitMs + "ms for a free slot exceeds the deadline", 0);
                }
                try {
                    sleeper.sleep(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SafeHttpClient.FetchException(FailureCategory.TIMEOUT,
                            "Interrupted while waiting for " + window.domain + "'s request allowance", 0);
                }
            }
            throw new SafeHttpClient.FetchException(FailureCategory.TIMEOUT,
                    window.describe() + " and other runs kept every slot in use", 0);
        }
    }

    private final ConcurrentHashMap<String, RateLimitConfig> domainConfigs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RequestWindow> windows = new ConcurrentHashMap<>();
    private volatile RateLimitConfig defaultConfig;
    private volatile SafeHttpClient.Sleeper sleeper;
    /** Time source for buckets created from now on; tests freeze it, production uses {@link System#nanoTime()}. */
    private volatile LongSupplier bucketClock = System::nanoTime;

    public DomainRateLimiter() {
        this(RateLimitConfig.defaults(), Thread::sleep);
    }

    public DomainRateLimiter(RateLimitConfig defaultConfig, SafeHttpClient.Sleeper sleeper) {
        this.defaultConfig = defaultConfig != null ? defaultConfig : RateLimitConfig.defaults();
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;

        // Initialize production ATS domain defaults
        configureDomain("greenhouse.io", 5.0, 10);
        configureDomain("lever.co", 5.0, 10);
        configureDomain("ashbyhq.com", 2.0, 4);
        configureDomain("myworkdayjobs.com", 3.0, 6);
        configureDomain("rippling.com", 4.0, 8);
        configureDomain("smartrecruiters.com", 5.0, 10);
        configureDomain("workable.com", 5.0, 10);
        configureDomain("gem.com", 5.0, 10);
        configureDomain("tsenta.com", 1.5, 3);
        configureDomain("adzuna.com", 10.0, 20);
        configureDomain("freehire.me", 5.0, 10);

        // Arbeitnow sits behind Cloudflare, which refuses the whole site with HTTP 429 once a client goes too fast;
        // its API advertises X-RateLimit-Limit: 50. On 2026-12-01, runs checking listings at about 3 requests a
        // second were refused after 40 to 80 requests, and so was the next run's listing. Each check (the job page
        // and its apply redirect) now waits for a token: one every 2.5 s, about 36 requests a minute. The window
        // also counts listing pages and keeps every run in this process together under the advertised 50.
        configureDomain("arbeitnow.com", 0.4, 1);
        configureWindow("arbeitnow.com", 45, Duration.ofMinutes(1));
    }

    /** True when a wait of {@code waitNanos} starting now ends before {@code latestNanos} (Long.MAX_VALUE: no limit). */
    private static boolean endsBefore(long waitNanos, long latestNanos) {
        return latestNanos == Long.MAX_VALUE || latestNanos - System.nanoTime() > waitNanos;
    }

    /** Whether the site can take {@code requests} more before {@code latestNanos}; always for a site without one. */
    public boolean siteCanTake(String domainOrHost, int requests, long latestNanos) {
        RequestWindow window = windows.get(canonicalDomain(domainOrHost));
        return window == null || endsBefore(window.nanosUntil(requests), latestNanos);
    }

    public void configureWindow(String domainOrHost, int maxRequests, Duration window) {
        configureWindow(domainOrHost, maxRequests, window, System::nanoTime);
    }

    void configureWindow(String domainOrHost, int maxRequests, Duration window, LongSupplier clock) {
        String canonical = canonicalDomain(domainOrHost);
        windows.put(canonical, new RequestWindow(canonical, maxRequests, window, clock));
    }

    public Optional<RequestWindow> window(String domainOrHost) {
        return Optional.ofNullable(windows.get(canonicalDomain(domainOrHost)));
    }

    /** Requests the site would still accept right now; unlimited for a site without a known allowance. */
    public int spareRequests(String domainOrHost) {
        return window(domainOrHost).map(RequestWindow::available).orElse(Integer.MAX_VALUE);
    }

    /** A fresh gate for one run; see {@link SiteAllowanceGate}. */
    public SiteAllowanceGate siteAllowanceGate() {
        return new SiteAllowanceGate();
    }

    public void configureDomain(String domainOrHost, double requestsPerSec, int burstCapacity) {
        String canonical = canonicalDomain(domainOrHost);
        RateLimitConfig config = RateLimitConfig.of(requestsPerSec, burstCapacity);
        domainConfigs.put(canonical, config);
        TokenBucket existing = buckets.get(canonical);
        if (existing != null) {
            existing.configure(requestsPerSec, burstCapacity);
        }
    }

    public void configureDomain(PlatformKind kind, double requestsPerSec, int burstCapacity) {
        configureDomain(canonicalDomain(kind), requestsPerSec, burstCapacity);
    }

    public TokenBucket bucket(String domainOrHost) {
        String canonical = canonicalDomain(domainOrHost);
        return buckets.computeIfAbsent(canonical, d -> {
            RateLimitConfig cfg = domainConfigs.getOrDefault(d, defaultConfig);
            return new TokenBucket(d, cfg, bucketClock);
        });
    }

    public TokenBucket bucket(PlatformKind kind) {
        return bucket(canonicalDomain(kind));
    }

    public long acquire(PlatformKind kind, long deadlineNanos) throws InterruptedException {
        return bucket(kind).acquire(deadlineNanos, sleeper);
    }

    public long acquire(String domainOrHost, long deadlineNanos) throws InterruptedException {
        return bucket(domainOrHost).acquire(deadlineNanos, sleeper);
    }

    public void onRateLimited(PlatformKind kind) {
        bucket(kind).onRateLimited();
    }

    public void onRateLimited(String domainOrHost) {
        bucket(domainOrHost).onRateLimited();
    }

    public void onSuccess(PlatformKind kind) {
        bucket(kind).onSuccess();
    }

    public void onSuccess(String domainOrHost) {
        bucket(domainOrHost).onSuccess();
    }

    /** Test seam: the time source of buckets created after this call. */
    void setBucketClock(LongSupplier clock) {
        this.bucketClock = clock;
    }

    public void setSleeper(SafeHttpClient.Sleeper sleeper) {
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;
    }

    public SafeHttpClient.Sleeper getSleeper() {
        return sleeper;
    }

    public void resetAll() {
        buckets.values().forEach(TokenBucket::reset);
    }

    public static String canonicalDomain(PlatformKind kind) {
        if (kind == null) return "default";
        return switch (kind) {
            case GREENHOUSE -> "greenhouse.io";
            case LEVER -> "lever.co";
            case ASHBY -> "ashbyhq.com";
            case WORKDAY -> "myworkdayjobs.com";
            case RIPPLING -> "rippling.com";
            case SMARTRECRUITERS -> "smartrecruiters.com";
            case WORKABLE -> "workable.com";
            case JAZZHR -> "applytojob.com";
            case JOBVITE -> "jobvite.com";
            case BREEZYHR -> "breezy.hr";
            case ICIMS -> "icims.com";
            case GEM -> "gem.com";
            case ZOHO_RECRUIT -> "zohorecruit.com";
            case ORACLE_CLOUD -> "oraclecloud.com";
            case PAYLOCITY -> "paylocity.com";
            case ULTIPRO -> "ultipro.com";
            case TSENTA -> "tsenta.com";
            case FREEHIRE -> "freehire.me";
            case ARBEITNOW -> "arbeitnow.com";
            case ADZUNA -> "adzuna.com";
            case ADP -> "adp.com";
            case BAMBOOHR -> "bamboohr.com";
            case DOVER -> "dover.com";
            case BRASSRING -> "brassring.com";
            case CAREERPLUG -> "careerplug.com";
            case DAYFORCE -> "dayforce.com";
            case HIREOLOGY -> "hireology.com";
            case POLYMER -> "polymer.co";
            case SAP_SUCCESSFACTORS -> "successfactors.com";
            default -> kind.name().toLowerCase(Locale.ROOT);
        };
    }

    public static String canonicalDomain(String domainOrHost) {
        if (domainOrHost == null || domainOrHost.isBlank()) {
            return "default";
        }
        String clean = domainOrHost.strip().toLowerCase(Locale.ROOT);
        if (clean.startsWith("http://")) clean = clean.substring(7);
        if (clean.startsWith("https://")) clean = clean.substring(8);
        int slash = clean.indexOf('/');
        if (slash >= 0) clean = clean.substring(0, slash);
        int colon = clean.indexOf(':');
        if (colon >= 0) clean = clean.substring(0, colon);

        Optional<PlatformKind> pk = PlatformKind.lookup(clean);
        if (pk.isPresent()) {
            return canonicalDomain(pk.get());
        }

        if (clean.endsWith(".greenhouse.io") || clean.equals("greenhouse.io")) return "greenhouse.io";
        if (clean.endsWith(".lever.co") || clean.equals("lever.co")) return "lever.co";
        if (clean.endsWith(".ashbyhq.com") || clean.equals("ashbyhq.com")) return "ashbyhq.com";
        if (clean.contains("myworkdayjobs.com") || clean.contains("workday")) return "myworkdayjobs.com";
        if (clean.endsWith(".rippling.com") || clean.contains("rippling")) return "rippling.com";
        if (clean.endsWith(".smartrecruiters.com") || clean.contains("smartrecruiters")) return "smartrecruiters.com";
        if (clean.endsWith(".workable.com") || clean.contains("workable")) return "workable.com";
        if (clean.endsWith(".applytojob.com") || clean.contains("jazzhr") || clean.contains("applytojob")) return "applytojob.com";
        if (clean.endsWith(".jobvite.com") || clean.contains("jobvite")) return "jobvite.com";
        if (clean.endsWith(".breezy.hr") || clean.contains("breezy")) return "breezy.hr";
        if (clean.endsWith(".icims.com") || clean.contains("icims")) return "icims.com";
        if (clean.endsWith(".gem.com") || clean.equals("gem.com") || clean.contains("gem")) return "gem.com";
        if (clean.contains("zohorecruit")) return "zohorecruit.com";
        if (clean.contains("oraclecloud")) return "oraclecloud.com";
        if (clean.contains("paylocity")) return "paylocity.com";
        if (clean.contains("ultipro")) return "ultipro.com";
        if (clean.endsWith(".tsenta.com") || clean.equals("tsenta.com")) return "tsenta.com";
        if (clean.endsWith(".freehire.me") || clean.equals("freehire.me")) return "freehire.me";
        if (clean.endsWith(".arbeitnow.com") || clean.equals("arbeitnow.com")) return "arbeitnow.com";
        if (clean.endsWith(".adzuna.com") || clean.equals("adzuna.com")) return "adzuna.com";
        if (clean.endsWith(".bamboohr.com")) return "bamboohr.com";
        if (clean.endsWith(".polymer.co") || clean.equals("polymer.co")) return "polymer.co";
        if (clean.endsWith(".adp.com")) return "adp.com";
        if (clean.endsWith(".careerplug.com")) return "careerplug.com";
        if (clean.endsWith(".hireology.com") || clean.endsWith(".hireology.careers")) return "hireology.com";

        return clean;
    }
}
