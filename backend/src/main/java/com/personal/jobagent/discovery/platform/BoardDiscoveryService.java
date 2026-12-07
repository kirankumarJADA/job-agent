package com.personal.jobagent.discovery.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.discovery.JobDiscoveryService;
import com.personal.jobagent.discovery.plan.ExecutionFencedException;
import com.personal.jobagent.discovery.plan.SearchPlanRepository;
import com.personal.jobagent.discovery.platform.adapters.FreeHireAdapter;
import com.personal.jobagent.discovery.platform.adapters.TsentaJobSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Runs one persisted board source end to end. This is the single code path
 * used by the scheduler, {@code POST /discovery/run}, the source health check
 * and the URL import — for every supported platform, Greenhouse and Ashby
 * included.
 *
 * <p>Run contract:
 * <ol>
 *   <li>a disabled source (or policy DISABLED) is refused and its recorded
 *       state is left untouched;</li>
 *   <li>the adapter lists the board; complete listings and partial ones are
 *       both ingested, but ONLY a complete listing may mark this source's
 *       unseen postings as missing — a failed, capped, budget-limited or
 *       aggregator listing never removes anything;</li>
 *   <li>entries the listing already describes fully are ingested; entries
 *       that need a detail page are touched when this source already knows
 *       them, otherwise fetched within the per-run detail budget, and the rest
 *       are deferred to the next run;</li>
 *   <li>a job is marked removed ({@code deleted_at}) only when NO source still
 *       lists it; it is restored automatically if any source lists it again;</li>
 *   <li>a HEALTH_CHECK run is a bounded sample: it processes at most
 *       {@code app.discovery.health-check.max-entries} entries (default 5)
 *       starting at the source's scan cursor, never reconciles missing
 *       postings, and leaves the cursor where it found it;</li>
 *   <li>the run's counters, duration and failure category are written to
 *       {@code job_sources.last_run}/{@code health}; nothing secret is stored.</li>
 * </ol>
 */
@Service
public class BoardDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(BoardDiscoveryService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Requests one aggregator check can send to the aggregator's own site: its listing page and its apply redirect. */
    static final int AGGREGATOR_REQUESTS_PER_CHECK = 2;
    /** FreeHire bounded adaptive verification checks the newest 100 listings and at most one additional sample of 100. */
    static final int FREEHIRE_SAMPLE_LIMIT = 100;
    /** Time kept back before a run's deadline (at most a quarter of the run) so a paced aggregator check can finish. */
    static final long AGGREGATOR_CHECK_MARGIN_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(10);

    public enum Mode { SCHEDULED, MANUAL, HEALTH_CHECK, IMPORT }

    /**
     * One run's outcome.
     *
     * <p>{@code complete} means the source returned its whole listing and this run handled every entry in it (it was
     * not truncated by a budget, a timeout or a deadline). It does NOT mean missing postings were reconciled: a
     * complete run can still skip reconciliation (a health-check sample, deferred entries, detail failures, an empty
     * listing). Whether reconciliation ran is {@code counts.reconciliation} ({@code DONE} or a {@code SKIPPED_*}
     * reason), and how many entries were handled is {@code counts.processed}.
     */
    public record SourceRunReport(String correlationId, UUID sourceId, String kind, String status, boolean complete,
                                  Map<String, Object> counts, String failureCategory, String failureDetail,
                                  List<JobDiscoveryService.IngestResult> ingested, List<String> errors) {
        public boolean ok() {
            return failureCategory == null;
        }
    }

    /** A source that must not be fetched (unknown, disabled, not a board platform, unsupported). */
    public static class RunRefused extends RuntimeException {
        private final boolean notFound;

        public RunRefused(String message, boolean notFound) {
            super(message);
            this.notFound = notFound;
        }

        public boolean notFound() {
            return notFound;
        }
    }

    private final JdbcTemplate db;
    private final JobDiscoveryService ingestion;
    private final PlatformRegistry registry;
    private final Function<PlatformKind, SafeHttpClient> httpFactory;
    private final int maxPages;
    private final int maxDetails;
    private final int tsentaMaxPages;
    /** Arbeitnow checks are paced (see DomainRateLimiter), so a manual run, which a request waits on, stays short. */
    private int arbeitnowMaxDetails = 30;
    /**
     * The most listing entries one health check processes, whatever their outcome (inserted, updated, touched,
     * closed or deferred). Each processed entry is ingested at most once and each ingestion emits at most one
     * {@code job.discovered} event, so this also caps the events one health check writes. Whole-board platforms
     * (Greenhouse, Ashby) list every posting in one response, so the page and detail budgets alone never bound them.
     */
    @Value("${app.discovery.health-check.max-entries:5}")
    private int healthCheckMaxEntries = 5;
    private final int circuitOpenAfter;
    private final DomainRateLimiter rateLimiter;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.personal.jobagent.discovery.DiscoveryMetrics metrics;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SearchPlanRepository searchPlanRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    private final java.util.concurrent.ConcurrentHashMap<String, Integer> scanOffsets = new java.util.concurrent.ConcurrentHashMap<>();

    public int getPersistedScanOffset(UUID sourceId, UUID searchPlanId) {
        if (sourceId == null) {
            throw new IllegalArgumentException("sourceId must not be null when reading persisted scan offset");
        }
        String memoryKey = (searchPlanId != null) ? searchPlanId + ":" + sourceId : sourceId.toString();
        if (db == null) {
            return scanOffsets.getOrDefault(memoryKey, 0);
        }

        List<Map<String, Object>> rows;
        try {
            if (searchPlanId != null) {
                String planIdStr = searchPlanId.toString();
                String legacyKey = "scan_offset_" + searchPlanId;
                rows = db.queryForList("""
                        select
                            last_run->'plan_offsets'->>? as plan_offset,
                            last_run->>? as legacy_plan_offset
                        from job_sources where id = ?
                        """, planIdStr, legacyKey, sourceId);
            } else {
                rows = db.queryForList(
                        "select last_run->>'scan_offset' as default_offset from job_sources where id = ?",
                        sourceId);
            }
        } catch (Exception e) {
            log.error("Failed to query persisted scan offset for source {} (searchPlan: {}): {}",
                    sourceId, searchPlanId, e.getMessage());
            throw new IllegalStateException("Failed to query persisted scan offset for source " + sourceId
                    + " (database query failure; failing closed): " + e.getMessage(), e);
        }

        if (rows.isEmpty()) {
            throw new IllegalStateException("Job source " + sourceId
                    + " does not exist in database; cannot determine authoritative scan offset (failing closed)");
        }

        Map<String, Object> row = rows.get(0);
        Object val;
        if (searchPlanId != null) {
            val = row.get("plan_offset");
            if (val == null) {
                val = row.get("legacy_plan_offset");
            }
        } else {
            val = row.get("default_offset");
        }

        if (val != null) {
            try {
                int offset = Integer.parseInt(String.valueOf(val));
                if (offset < 0) {
                    throw new IllegalStateException("Negative persisted scan offset for source " + sourceId
                            + ": " + offset + " is invalid (failing closed)");
                }
                scanOffsets.put(memoryKey, offset);
                return offset;
            } catch (NumberFormatException e) {
                throw new IllegalStateException("Malformed persisted scan offset for source " + sourceId
                        + ": '" + val + "' is not a valid integer (failing closed)", e);
            }
        }

        // Source row exists, but no offset recorded for this plan: authoritatively start at 0
        scanOffsets.put(memoryKey, 0);
        return 0;
    }

    public void setSearchPlanRepository(SearchPlanRepository searchPlanRepository) {
        this.searchPlanRepository = searchPlanRepository;
    }

    public void setTransactionTemplate(org.springframework.transaction.support.TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    public void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.transactionTemplate = transactionManager != null ? new org.springframework.transaction.support.TransactionTemplate(transactionManager) : null;
    }

    public BoardDiscoveryService(JdbcTemplate db, JobDiscoveryService ingestion, PlatformRegistry registry,
                                 int maxPages, int maxDetails, int maxRequests, int tsentaMaxPages,
                                 long tsentaIntervalMs, int circuitOpenAfter) {
        this(db, ingestion, registry, maxPages, maxDetails, maxRequests, tsentaMaxPages, tsentaIntervalMs,
                circuitOpenAfter, 30);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BoardDiscoveryService(JdbcTemplate db, JobDiscoveryService ingestion, PlatformRegistry registry,
                                 @Value("${app.discovery.max-pages:50}") int maxPages,
                                 @Value("${app.discovery.max-details-per-run:150}") int maxDetails,
                                 @Value("${app.discovery.max-requests-per-run:400}") int maxRequests,
                                 @Value("${app.discovery.tsenta.max-pages:3}") int tsentaMaxPages,
                                 @Value("${app.discovery.tsenta.min-interval-ms:1500}") long tsentaIntervalMs,
                                 @Value("${app.discovery.circuit-open-after-failures:10}") int circuitOpenAfter,
                                 @Value("${app.discovery.arbeitnow.max-details-per-run:30}") int arbeitnowMaxDetails) {
        this(db, ingestion, registry, kind -> SafeHttpClient.live(kind == PlatformKind.TSENTA
                        ? SafeHttpClient.Settings.defaults().withMinInterval(tsentaIntervalMs)
                            .withMaxRequests(2 + tsentaMaxPages + Math.max(1, registry.adapter(PlatformKind.TSENTA)
                                    .map(a -> ((TsentaJobSource) a).maxDetailsPerRun()).orElse(40)))
                        : SafeHttpClient.Settings.defaults().withMaxRequests(maxRequests)),
                maxPages, maxDetails, tsentaMaxPages, circuitOpenAfter);
        this.arbeitnowMaxDetails = Math.max(1, arbeitnowMaxDetails);
    }

    public BoardDiscoveryService(JdbcTemplate db, JobDiscoveryService ingestion, PlatformRegistry registry,
                                 Function<PlatformKind, SafeHttpClient> httpFactory,
                                 int maxPages, int maxDetails, int tsentaMaxPages, int circuitOpenAfter) {
        this.db = db;
        this.ingestion = ingestion;
        this.registry = registry;
        this.httpFactory = httpFactory;
        this.maxPages = maxPages;
        this.maxDetails = maxDetails;
        this.tsentaMaxPages = tsentaMaxPages;
        this.circuitOpenAfter = circuitOpenAfter;
        this.rateLimiter = new DomainRateLimiter();
    }

    public BoardDiscoveryService(JdbcTemplate db, JobDiscoveryService ingestion, PlatformRegistry registry,
                                 Function<PlatformKind, SafeHttpClient> httpFactory,
                                 int maxPages, int maxDetails, int tsentaMaxPages, int circuitOpenAfter,
                                 DomainRateLimiter rateLimiter) {
        this.db = db;
        this.ingestion = ingestion;
        this.registry = registry;
        this.httpFactory = httpFactory;
        this.maxPages = maxPages;
        this.maxDetails = maxDetails;
        this.tsentaMaxPages = tsentaMaxPages;
        this.circuitOpenAfter = circuitOpenAfter;
        this.rateLimiter = rateLimiter != null ? rateLimiter : new DomainRateLimiter();
    }

    public DomainRateLimiter getRateLimiter() {
        return rateLimiter;
    }

    public void configureDomainRateLimit(String domainOrHost, double requestsPerSec, int burstCapacity) {
        rateLimiter.configureDomain(domainOrHost, requestsPerSec, burstCapacity);
    }

    public void configureDomainRateLimit(PlatformKind kind, double requestsPerSec, int burstCapacity) {
        rateLimiter.configureDomain(kind, requestsPerSec, burstCapacity);
    }

    public void setRateLimiterSleeper(SafeHttpClient.Sleeper sleeper) {
        rateLimiter.setSleeper(sleeper);
    }

    /** Test seam: the health-check sample cap ({@code app.discovery.health-check.max-entries}). */
    void setHealthCheckMaxEntries(int maxEntries) {
        this.healthCheckMaxEntries = maxEntries;
    }

    /** Test seam: the time source of rate-limit buckets created after this call. */
    void setRateLimiterClock(java.util.function.LongSupplier clock) {
        rateLimiter.setBucketClock(clock);
    }

    /** Whether this persisted kind is a board platform with a registered adapter. */
    public boolean isRunnable(String kind) {
        return PlatformKind.lookup(kind).flatMap(registry::adapter).isPresent();
    }

    /** Run a persisted source by id with default/empty query params. */
    public SourceRunReport run(UUID sourceId, Mode mode) {
        return run(sourceId, mode, Map.of());
    }

    /** Run a persisted source by id with targeted query params. */
    public SourceRunReport run(UUID sourceId, Mode mode, Map<String, String> queryParams) {
        return run(sourceId, mode, queryParams, null, null);
    }

    /** Run a persisted source by id with targeted query params and search plan lease fencing. */
    public SourceRunReport run(UUID sourceId, Mode mode, Map<String, String> queryParams, UUID searchPlanId, UUID executionOwnerToken) {
        return run(sourceId, mode, queryParams, searchPlanId, executionOwnerToken, null, null);
    }

    /** Run a persisted source by id with targeted query params, search plan lease fencing, max results budget and timeout. */
    public SourceRunReport run(UUID sourceId, Mode mode, Map<String, String> queryParams, UUID searchPlanId, UUID executionOwnerToken,
                               Integer maxResults, Long timeoutMs) {
        List<Map<String, Object>> rows = db.queryForList("""
                select s.kind, s.org_identifier, s.enabled, s.policy, c.name as company_name
                from job_sources s left join companies c on c.id = s.company_id
                where s.id = ?
                """, sourceId);
        if (rows.isEmpty()) throw new RunRefused("Discovery source not found", true);
        Map<String, Object> row = rows.get(0);
        if (!Boolean.TRUE.equals(row.get("enabled")) || "DISABLED".equals(row.get("policy"))) {
            throw new RunRefused("Discovery source is disabled", false);
        }
        String kindName = String.valueOf(row.get("kind"));
        PlatformKind kind = PlatformKind.lookup(kindName).orElseThrow(() ->
                new RunRefused(kindName + " is not a board platform; a url is required", false));
        BoardAdapter adapter = registry.adapter(kind).orElseThrow(() -> new RunRefused(
                kind.displayName() + " discovery is " + kind.readiness().name().toLowerCase() + ": " + kind.configHint(), false));
        String org = row.get("org_identifier") == null ? "" : String.valueOf(row.get("org_identifier"));
        String employer = row.get("company_name") == null ? null : String.valueOf(row.get("company_name"));
        return run(sourceId, adapter, org, employer, mode, queryParams, searchPlanId, executionOwnerToken, maxResults, timeoutMs);
    }

    SourceRunReport run(UUID sourceId, BoardAdapter adapter, String orgIdentifier, String employer, Mode mode) {
        return run(sourceId, adapter, orgIdentifier, employer, mode, Map.of(), null, null, null, null);
    }

    SourceRunReport run(UUID sourceId, BoardAdapter adapter, String orgIdentifier, String employer, Mode mode, Map<String, String> queryParams) {
        return run(sourceId, adapter, orgIdentifier, employer, mode, queryParams, null, null, null, null);
    }

    SourceRunReport run(UUID sourceId, BoardAdapter adapter, String orgIdentifier, String employer, Mode mode,
                        Map<String, String> queryParams, UUID searchPlanId, UUID executionOwnerToken) {
        return run(sourceId, adapter, orgIdentifier, employer, mode, queryParams, searchPlanId, executionOwnerToken, null, null);
    }

    public SourceRunReport run(UUID sourceId, BoardAdapter adapter, String orgIdentifier, String employer, Mode mode,
                               Map<String, String> queryParams, UUID searchPlanId, UUID executionOwnerToken,
                               Integer maxResults, Long timeoutMs) {
        String correlationId = UUID.randomUUID().toString();
        long started = System.nanoTime();
        Instant runStart = dbNow();
        PlatformKind kind = adapter.kind();
        String domain = rateLimiter.canonicalDomain(kind);
        Map<String, Object> counts = newCounts();
        List<JobDiscoveryService.IngestResult> ingested = new ArrayList<>();

        BoardAdapter.BoardRef board;
        try {
            board = adapter.parseIdentifier(orgIdentifier);
            if (queryParams != null && !queryParams.isEmpty()) {
                Map<String, String> merged = new LinkedHashMap<>(board.params() != null ? board.params() : Map.of());
                merged.putAll(queryParams);
                board = new BoardAdapter.BoardRef(board.kind(), board.identifier(), merged);
            }
        } catch (BoardConfigException e) {
            return finish(sourceId, kind, correlationId, started, counts, ingested, false,
                    FailureCategory.CONFIGURATION, e.getMessage(), mode, searchPlanId);
        }

        long deadlineNanos = (timeoutMs != null && timeoutMs > 0)
                ? started + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                : Long.MAX_VALUE;

        boolean healthCheck = mode == Mode.HEALTH_CHECK;
        int pageCap = kind == PlatformKind.TSENTA ? (healthCheck ? 1 : tsentaMaxPages) : (healthCheck ? 2 : maxPages);
        int detailBudget = kind == PlatformKind.TSENTA
                ? Math.min(healthCheck ? 3 : maxDetails, ((TsentaJobSource) adapter).maxDetailsPerRun())
                : (healthCheck ? Math.min(5, maxDetails) : maxDetails);
        if (kind == PlatformKind.ARBEITNOW) detailBudget = Math.min(detailBudget, arbeitnowMaxDetails);
        // A paced aggregator check starts only if it can finish before the deadline; the rest wait for the next run.
        // The margin is 10 s (a quarter of a shorter run), so even a short run still checks something.
        long checkLatestNanos = deadlineNanos == Long.MAX_VALUE ? Long.MAX_VALUE : deadlineNanos - Math.min(
                AGGREGATOR_CHECK_MARGIN_NANOS, (deadlineNanos - started) / 4);
        SafeHttpClient http = httpFactory.apply(kind);
        if (timeoutMs != null && timeoutMs > 0) {
            http = http.withDeadline(deadlineNanos);
        }
        DomainRateLimiter.SiteAllowanceGate siteAllowance = rateLimiter.siteAllowanceGate();
        http = http.withGate(siteAllowance);
        BoardAdapter.CrawlContext context = new BoardAdapter.CrawlContext(http, pageCap, Instant.now(), employer, deadlineNanos);

        // Pre-request deadline check
        if (System.nanoTime() >= deadlineNanos) {
            return finish(sourceId, kind, correlationId, started, counts, ingested, false,
                    FailureCategory.TIMEOUT, "Execution timed out before listing request (" + timeoutMs + "ms)", mode, searchPlanId);
        }

        // Proactive token bucket rate limiting before listing
        try {
            rateLimiter.acquire(domain, deadlineNanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return finish(sourceId, kind, correlationId, started, counts, ingested, false,
                    FailureCategory.TIMEOUT, "Execution interrupted during rate limiting delay", mode, searchPlanId);
        } catch (SafeHttpClient.FetchException e) {
            return finish(sourceId, kind, correlationId, started, counts, ingested, false,
                    e.category(), e.getMessage(), mode, searchPlanId);
        }

        boolean adaptiveFreeHire = kind == PlatformKind.FREEHIRE && adapter instanceof FreeHireAdapter;
        BoardAdapter.ListingResult listing = listSample(
                adapter, board, context, domain, sourceId, kind, adaptiveFreeHire ? 0 : -1);
        // From here a site's allowance is waited for only while a check can still finish before the deadline.
        siteAllowance.checkingUntil(checkLatestNanos);
        counts.put("listed", listing.entries().size());
        counts.put("pages", listing.pagesFetched());
        String employerName = Normalize.first(employer, listing.employerName());

        // Post-listing deadline check
        if (System.nanoTime() >= deadlineNanos || listing.failure() == FailureCategory.TIMEOUT) {
            log.warn("Search plan {} source {} exceeded timeout ({}ms) during listing request",
                    searchPlanId, sourceId, timeoutMs);
            return finish(sourceId, kind, correlationId, started, counts, ingested, false,
                    FailureCategory.TIMEOUT, "Source execution exceeded timeout (" + timeoutMs + "ms)", mode, searchPlanId);
        }

        // Fail-closed fencing guard: verify lease ownership before performing any ingestion writes
        if (searchPlanId != null || executionOwnerToken != null) {
            if (searchPlanId == null || executionOwnerToken == null) {
                throw new IllegalArgumentException("searchPlanId and executionOwnerToken must both be non-null when running with search plan fencing");
            }
            if (searchPlanRepository == null) {
                throw new IllegalStateException("SearchPlanRepository is required for search plan lease fencing but is null (failing closed)");
            }
            if (!searchPlanRepository.isLeaseOwner(searchPlanId, executionOwnerToken)) {
                log.warn("Search plan {} lost lease before ingestion; discarding {} entries", searchPlanId, listing.entries().size());
                throw new ExecutionFencedException("Search plan execution lease lost or expired before ingestion for plan " + searchPlanId);
            }
        }

        boolean authoritative = !kind.isAggregator();
        Set<String> known = knownExternalIds(sourceId);
        int maxEntriesToProcess = healthCheck ? Math.max(1, healthCheckMaxEntries)
                : (maxResults != null && maxResults > 0) ? Math.max(maxResults * 20, 2000) : 5000;
        int sample1DetailBudget = adaptiveFreeHire && detailBudget >= FREEHIRE_SAMPLE_LIMIT
                ? FREEHIRE_SAMPLE_LIMIT : detailBudget;

        int totalEntries = listing.entries().size();
        int startOffset = adaptiveFreeHire ? 0 : getPersistedScanOffset(sourceId, searchPlanId);
        int offset = (!adaptiveFreeHire && totalEntries > 0) ? (startOffset % totalEntries) : 0;

        ScanProgress progress = new ScanProgress();
        processEntries(sourceId, adapter, board, context, kind, domain, employerName, mode,
                searchPlanId, executionOwnerToken, maxResults, timeoutMs, deadlineNanos, checkLatestNanos,
                authoritative, known, sample1DetailBudget, maxEntriesToProcess, listing.entries(), offset,
                counts, ingested, progress);

        if (adaptiveFreeHire && mode != Mode.HEALTH_CHECK
                && listing.failure() == null
                && !listing.entries().isEmpty()
                && intCount(counts, "resolved_employer_url") == 0
                && !progress.truncatedByTimeout
                && !progress.detailBudgetGone
                && (maxResults == null || maxResults <= 0 || progress.resultCount < maxResults)
                && System.nanoTime() < deadlineNanos) {
            FreeHireAdapter freeHire = (FreeHireAdapter) adapter;
            if (rateLimiter.siteCanTake(domain, 1 + AGGREGATOR_REQUESTS_PER_CHECK, checkLatestNanos)) {
                counts.put("samples_checked", 2);
                int sample2Offset = freeHire.pageSize();
                try {
                    rateLimiter.acquire(domain, checkLatestNanos);
                    BoardAdapter.ListingResult sample2 = freeHire.listPage(board, context, sample2Offset);
                    if (sample2.failure() == FailureCategory.RATE_LIMITED) {
                        rateLimiter.onRateLimited(domain);
                    } else if (sample2.failure() == null) {
                        rateLimiter.onSuccess(domain);
                        counts.put("pages", intCount(counts, "pages") + sample2.pagesFetched());
                        counts.put("listed", intCount(counts, "listed") + sample2.entries().size());
                        if (!sample2.entries().isEmpty()) {
                            int sample2Cap = progress.detailsUsed
                                    + (detailBudget >= FREEHIRE_SAMPLE_LIMIT ? FREEHIRE_SAMPLE_LIMIT : detailBudget);
                            processEntries(sourceId, adapter, board, context, kind, domain, employerName, mode,
                                    searchPlanId, executionOwnerToken, maxResults, timeoutMs, deadlineNanos,
                                    checkLatestNanos, false, known, sample2Cap, maxEntriesToProcess,
                                    sample2.entries(), 0, counts, ingested, progress);
                        }
                    } else {
                        log.info("FreeHire second bounded sample stopped cleanly: {} {}",
                                sample2.failure(), sample2.failureDetail());
                        if (sample2.failure() == FailureCategory.TIMEOUT) {
                            progress.truncatedByTimeout = true;
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    progress.truncatedByTimeout = true;
                } catch (SafeHttpClient.FetchException e) {
                    if (e.category() == FailureCategory.RATE_LIMITED) {
                        rateLimiter.onRateLimited(domain);
                    } else if (e.category() == FailureCategory.TIMEOUT) {
                        progress.truncatedByTimeout = true;
                    }
                    log.info("FreeHire second bounded sample stopped on site limit: {} {}", e.category(), e.getMessage());
                }
            } else {
                counts.put("samples_checked", 1);
                log.info("Source {} (FREEHIRE): site allowance reached before second sample", sourceId);
            }
        } else if (adaptiveFreeHire) {
            counts.put("samples_checked", listing.entries().isEmpty() ? 0 : 1);
        }

        counts.put("requests", http.requestsMade());
        counts.put("result_count", progress.resultCount);

        int nextOffset;
        if (adaptiveFreeHire) {
            nextOffset = 0; // Always re-verify the newest listings first on FreeHire.
        } else if (healthCheck) {
            // A health check samples the entries at the cursor; it never moves the cursor that scheduled and manual
            // runs resume from. The value read is written back unchanged, because finish() replaces last_run whole.
            nextOffset = startOffset;
        } else if (listing.failure() != null && totalEntries == 0) {
            // Upstream listing failure with zero entries (e.g. HTTP 500, 429, or network error):
            // preserve the previously persisted scan offset rather than resetting pagination cursor to 0.
            nextOffset = startOffset;
        } else {
            nextOffset = (totalEntries > 0) ? (offset + progress.entriesProcessed) % totalEntries : 0;
        }
        counts.put("scan_offset", nextOffset);
        if (searchPlanId != null) {
            counts.put("scan_offset_" + searchPlanId, nextOffset);
        }
        // Entries this run handled, whatever the outcome (inserted, updated, touched, closed, deferred or skipped).
        // Entries an aggregator left for the next run because the site's allowance ran out are deferred, not handled.
        counts.put("processed", progress.entriesProcessed);

        // Safe deletion guard:
        // A listing truncated by maxResults or timeout must NEVER remove or unlist active jobs.
        // Removal requires a complete, non-failed listing that was NOT truncated and actually returned entries.
        boolean isDeadlineExceeded = System.nanoTime() >= deadlineNanos;
        if (healthCheck) {
            // A health check is a sample: a posting it did not process is not evidence of removal, so it never marks
            // this source's postings missing and never soft-deletes a job for being absent. Only MANUAL, SCHEDULED
            // and IMPORT runs reconcile, and only after a complete, untruncated listing.
            counts.put("sample_cap", maxEntriesToProcess);
            counts.put("reconciliation", "SKIPPED_SAMPLE");
        } else if (!progress.truncatedByBudget && !progress.truncatedByTimeout && !isDeadlineExceeded
                && Integer.valueOf(0).equals(counts.get("deferred")) && Integer.valueOf(0).equals(counts.get("detail_failures"))
                && listing.complete() && listing.failure() == null && !listing.entries().isEmpty()) {
            counts.put("removed", markUnlisted(sourceId, runStart, authoritative, searchPlanId, executionOwnerToken));
            counts.put("reconciliation", "DONE");
        } else if (progress.truncatedByBudget || progress.truncatedByTimeout || isDeadlineExceeded) {
            log.info("Listing was truncated (budget={}, timeout={}, deadlineExceeded={}); skipping markUnlisted to protect active jobs for source {}",
                    progress.truncatedByBudget, progress.truncatedByTimeout, isDeadlineExceeded, sourceId);
            counts.put("reconciliation", "SKIPPED_TRUNCATED");
        } else if (listing.complete() && listing.failure() == null && listing.entries().isEmpty()) {
            log.warn("Safe deletion guard activated: listing completed with 0 jobs for source {} in {} mode; skipping markUnlisted",
                    sourceId, mode);
            counts.put("reconciliation", "SKIPPED_EMPTY");
        } else {
            // A partial or failed listing, or entries deferred or whose detail check failed: nothing proves removal.
            counts.put("reconciliation", "SKIPPED_INCOMPLETE");
        }

        boolean isComplete = listing.complete() && !progress.truncatedByBudget && !progress.truncatedByTimeout && !isDeadlineExceeded;
        FailureCategory failureCat = listing.failure();
        String failureDetail = listing.failureDetail();
        if ((progress.truncatedByTimeout || isDeadlineExceeded) && failureCat == null) {
            failureCat = FailureCategory.TIMEOUT;
            failureDetail = "Source execution exceeded timeout (" + timeoutMs + "ms)";
        }

        return finish(sourceId, kind, correlationId, started, counts, ingested, isComplete,
                failureCat, failureDetail, mode, searchPlanId);
    }

    private static final class ScanProgress {
        int detailsUsed = 0;
        boolean detailBudgetGone = false;
        boolean truncatedByBudget = false;
        boolean truncatedByTimeout = false;
        int entriesProcessed = 0;
        int resultCount = 0;
    }

    private BoardAdapter.ListingResult listSample(BoardAdapter adapter, BoardAdapter.BoardRef board,
                                                   BoardAdapter.CrawlContext context, String domain,
                                                   UUID sourceId, PlatformKind kind, int freeHireOffset) {
        try {
            BoardAdapter.ListingResult listing = (freeHireOffset >= 0 && adapter instanceof FreeHireAdapter freeHire)
                    ? freeHire.listPage(board, context, freeHireOffset)
                    : adapter.list(board, context);
            if (listing.failure() == FailureCategory.RATE_LIMITED) {
                rateLimiter.onRateLimited(domain);
            } else if (listing.failure() == null) {
                rateLimiter.onSuccess(domain);
            }
            return listing;
        } catch (SafeHttpClient.FetchException e) {
            if (e.category() == FailureCategory.RATE_LIMITED) {
                rateLimiter.onRateLimited(domain);
            }
            log.warn("Adapter {} fetch failed for source {}: category={} message={}", kind, sourceId, e.category(), e.getMessage());
            return BoardAdapter.ListingResult.failed(e.category(), e.getMessage());
        } catch (RuntimeException e) {
            // An adapter bug must not take the sweep down; it is recorded, never hidden.
            log.warn("Adapter {} failed for source {}: {}", kind, sourceId, e.getClass().getSimpleName());
            return BoardAdapter.ListingResult.failed(FailureCategory.MALFORMED_RESPONSE, e.getClass().getSimpleName());
        }
    }

    private void processEntries(UUID sourceId, BoardAdapter adapter, BoardAdapter.BoardRef board,
                                BoardAdapter.CrawlContext context, PlatformKind kind, String domain,
                                String employerName, Mode mode, UUID searchPlanId, UUID executionOwnerToken,
                                Integer maxResults, Long timeoutMs, long deadlineNanos, long checkLatestNanos,
                                boolean authoritative, Set<String> known, int detailBudget, int maxEntriesToProcess,
                                List<BoardAdapter.ListingEntry> entries, int offset,
                                Map<String, Object> counts, List<JobDiscoveryService.IngestResult> ingested,
                                ScanProgress progress) {
        int totalEntries = entries.size();
        for (int i = 0; i < totalEntries; i++) {
            if (maxResults != null && maxResults > 0 && progress.resultCount >= maxResults) {
                progress.truncatedByBudget = true;
                log.info("Search plan {} source {} reached max results budget ({} new/updated jobs); ceasing further ingestion",
                        searchPlanId, sourceId, maxResults);
                break;
            }
            if (progress.entriesProcessed >= maxEntriesToProcess) {
                progress.truncatedByBudget = true;
                log.info("Search plan {} source {} reached max entry inspection cap ({}); halting",
                        searchPlanId, sourceId, maxEntriesToProcess);
                break;
            }
            if (System.nanoTime() >= deadlineNanos) {
                progress.truncatedByTimeout = true;
                log.warn("Search plan {} source {} exceeded timeout ({}ms); ceasing further ingestion",
                        searchPlanId, sourceId, timeoutMs);
                break;
            }

            int entryIndex = (offset + i) % totalEntries;
            BoardAdapter.ListingEntry entry = entries.get(entryIndex);
            progress.entriesProcessed++;

            try {
                if (!entry.needsDetail() && authoritative) {
                    if (System.nanoTime() >= deadlineNanos) {
                        progress.truncatedByTimeout = true;
                        break;
                    }
                    JobDiscoveryService.IngestResult res = ingest(sourceId, kind, entry.job(), employerName, counts, ingested, searchPlanId, executionOwnerToken);
                    if (res != null && ("INSERTED".equals(res.action()) || "UPDATED".equals(res.action()))) {
                        progress.resultCount++;
                    }
                } else if (authoritative && known.contains(entry.externalId())) {
                    if (System.nanoTime() >= deadlineNanos) {
                        progress.truncatedByTimeout = true;
                        break;
                    }
                    touch(sourceId, entry.externalId(), authoritative, searchPlanId, executionOwnerToken);
                    bump(counts, "unchanged");
                } else if (!progress.detailBudgetGone && progress.detailsUsed < detailBudget) {
                    if (System.nanoTime() >= deadlineNanos) {
                        progress.truncatedByTimeout = true;
                        break;
                    }
                    if (!authoritative && !rateLimiter.siteCanTake(domain, AGGREGATOR_REQUESTS_PER_CHECK, checkLatestNanos)) {
                        deferForSiteLimit(counts, totalEntries - i, sourceId, kind, domain);
                        progress.entriesProcessed--;
                        progress.truncatedByBudget = true;
                        break;
                    }
                    progress.detailsUsed++;
                    try {
                        rateLimiter.acquire(domain, authoritative ? deadlineNanos : checkLatestNanos);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        progress.truncatedByTimeout = true;
                        break;
                    } catch (SafeHttpClient.FetchException e) {
                        if (e.category() == FailureCategory.TIMEOUT && !authoritative) {
                            deferForSiteLimit(counts, totalEntries - i, sourceId, kind, domain);
                            progress.entriesProcessed--;
                            progress.truncatedByBudget = true;
                            break;
                        }
                        if (e.category() == FailureCategory.TIMEOUT) {
                            progress.truncatedByTimeout = true;
                            break;
                        }
                        throw e;
                    }
                    NormalizedJob job = entry.needsDetail() ? adapter.detail(board, entry, context) : entry.job();
                    if (!authoritative && job != null && !Boolean.FALSE.equals(job.active())) {
                        EmployerDestination.Result checked = EmployerDestination.check(kind, job, context);
                        job = checked.job();
                        switch (checked.outcome()) {
                            case RESOLVED -> bump(counts, "resolved_employer_url");
                            case THIRD_PARTY_JOB_SITE -> bump(counts, "destination_job_board");
                            case DESTINATION_UNREACHABLE -> bump(counts, "destination_unreachable");
                            case UNVERIFIED -> bump(counts, "destination_unverified");
                            case CLOSED -> bump(counts, "destination_closed");
                        }
                    }
                    rateLimiter.onSuccess(domain);
                    if (System.nanoTime() >= deadlineNanos) {
                        progress.truncatedByTimeout = true;
                        break;
                    }
                    JobDiscoveryService.IngestResult res = ingest(sourceId, kind, job, employerName, counts, ingested, searchPlanId, executionOwnerToken);
                    if (res != null && ("INSERTED".equals(res.action()) || "UPDATED".equals(res.action()))) {
                        progress.resultCount++;
                    }
                } else {
                    if (!authoritative) {
                        counts.put("deferred", totalEntries - i);
                        progress.entriesProcessed--;
                        progress.truncatedByBudget = true;
                        break;
                    }
                    bump(counts, "deferred");
                }
            } catch (ExecutionFencedException e) {
                log.warn("Search plan {} execution fenced out during ingestion: {}", searchPlanId, e.getMessage());
                throw e;
            } catch (SafeHttpClient.FetchException e) {
                bump(counts, "detail_failures");
                log.warn("Source {} ({}): detail check of listing {} failed: {} {} at {}", sourceId, kind,
                        entry.externalId(), e.category(), e.getMessage(), e.uri());
                if (e.category() == FailureCategory.TIMEOUT) {
                    progress.truncatedByTimeout = true;
                    break;
                }
                if (e.category() == FailureCategory.RATE_LIMITED) {
                    rateLimiter.onRateLimited(domain);
                }
                if (e.category() == FailureCategory.BUDGET_EXHAUSTED || e.category() == FailureCategory.RATE_LIMITED
                        || e.category() == FailureCategory.ACCESS_DENIED) {
                    progress.detailBudgetGone = true;
                }
            } catch (Parsing.MalformedException | BoardConfigException | UnsupportedOperationException e) {
                bump(counts, "detail_failures");
            }
        }
    }

    private JobDiscoveryService.IngestResult ingest(UUID sourceId, PlatformKind kind, NormalizedJob job, String employer,
                                                    Map<String, Object> counts, List<JobDiscoveryService.IngestResult> ingested) {
        return ingest(sourceId, kind, job, employer, counts, ingested, null, null);
    }

    private JobDiscoveryService.IngestResult ingest(UUID sourceId, PlatformKind kind, NormalizedJob job, String employer,
                                                    Map<String, Object> counts, List<JobDiscoveryService.IngestResult> ingested,
                                                    UUID searchPlanId, UUID executionOwnerToken) {
        if (job == null || job.externalId() == null || job.title() == null) {
            bump(counts, "skipped_invalid");
            return null;
        }
        if (Boolean.FALSE.equals(job.active())) {
            closeObservation(sourceId, job.externalId(), !kind.isAggregator(), searchPlanId, executionOwnerToken);
            bump(counts, "closed");
            return null;
        }
        if (kind.isAggregator() && (job.applicationUrl() == null || JobIdentity.isJobBoardUrl(job.applicationUrl()))) {
            // Without the employer's own application URL the posting cannot be
            // applied to honestly; it is not stored with an aggregator URL instead.
            bump(counts, "skipped_no_employer_url");
            return null;
        }
        JobDiscoveryService.IngestJobCommand cmd = new JobDiscoveryService.IngestJobCommand(
                sourceId, job.externalId(), null, Normalize.first(employer, job.employerName()), job.title(),
                job.locationRaw(), job.city(), job.country(), job.remoteType(), job.employmentType(), null,
                job.salaryMin(), job.salaryMax(), job.salaryCurrency(),
                job.descriptionText() == null ? "" : job.descriptionText(), job.skills(),
                job.applicationUrl(), job.sourceUrl(), job.postedAt(), job.salaryPeriod(), job.requisitionId());
        JobDiscoveryService.IngestResult result = (searchPlanId != null && executionOwnerToken != null)
                ? ingestion.ingestJob(cmd, searchPlanId, executionOwnerToken)
                : ingestion.ingestJob(cmd);
        if (result == null) {
            return null;
        }
        ingested.add(result);
        switch (result.action()) {
            case "INSERTED" -> bump(counts, "created");
            case "UPDATED" -> bump(counts, "updated");
            default -> bump(counts, "unchanged");
        }
        if (result.crossSource()) bump(counts, "duplicates");
        if (metrics != null) {
            metrics.recordJobIngestion(kind.name(), result.action(), result.crossSource());
        }
        return result;
    }

    private Set<String> knownExternalIds(UUID sourceId) {
        Set<String> known = new HashSet<>();
        for (Map<String, Object> r : db.queryForList("""
                select external_job_id from job_source_observations
                where source_id = ? and source_status = 'SEEN'
                  and last_detail_at > now() - interval '1 day'
                """, sourceId)) {
            Object id = r.get("external_job_id");
            if (id != null) known.add(String.valueOf(id));
        }
        return known;
    }

    private void touch(UUID sourceId, String externalId, boolean authoritative) {
        touch(sourceId, externalId, authoritative, null, null);
    }

    private void touch(UUID sourceId, String externalId, boolean authoritative, UUID searchPlanId, UUID executionOwnerToken) {
        Runnable block = () -> {
            if (searchPlanId != null || executionOwnerToken != null) {
                if (searchPlanId == null || executionOwnerToken == null) {
                    throw new IllegalArgumentException("searchPlanId and executionOwnerToken must both be non-null when running with search plan fencing");
                }
                if (searchPlanRepository == null) {
                    throw new IllegalStateException("SearchPlanRepository is required for search plan lease fencing but is null (failing closed)");
                }
                searchPlanRepository.assertLeaseOwnership(searchPlanId, executionOwnerToken);
            }
            db.update("update job_source_observations set last_seen_at = now() where source_id = ? and external_job_id = ?",
                    sourceId, externalId);
            db.update("""
                    update jobs set last_seen_at = now(), status = case when status = 'ARCHIVED' then 'DISCOVERED' else status end,
                        deleted_at = case
                            when ? then null
                            when exists (
                                select 1 from job_source_observations o
                                join job_sources s on s.id = o.source_id
                                where o.job_id = jobs.id
                                  and s.kind not in ('TSENTA', 'FREEHIRE', 'ARBEITNOW', 'ADZUNA')
                                  and o.source_status in ('MISSING', 'CLOSED')
                            ) then deleted_at
                            else null
                        end
                    where id in (select job_id from job_source_observations where source_id = ? and external_job_id = ?)
                    """, authoritative, sourceId, externalId);
        };
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> block.run());
        } else {
            block.run();
        }
    }

    /** The source itself says the posting is closed. */
    private void closeObservation(UUID sourceId, String externalId, boolean authoritative) {
        closeObservation(sourceId, externalId, authoritative, null, null);
    }

    private void closeObservation(UUID sourceId, String externalId, boolean authoritative, UUID searchPlanId, UUID executionOwnerToken) {
        Runnable block = () -> {
            if (searchPlanId != null || executionOwnerToken != null) {
                if (searchPlanId == null || executionOwnerToken == null) {
                    throw new IllegalArgumentException("searchPlanId and executionOwnerToken must both be non-null when running with search plan fencing");
                }
                if (searchPlanRepository == null) {
                    throw new IllegalStateException("SearchPlanRepository is required for search plan lease fencing but is null (failing closed)");
                }
                searchPlanRepository.assertLeaseOwnership(searchPlanId, executionOwnerToken);
            }
            db.update("""
                    update job_source_observations set source_status = 'CLOSED', removed_at = now()
                    where source_id = ? and external_job_id = ? and source_status <> 'CLOSED'
                    """, sourceId, externalId);
            if (authoritative) {
                db.update("""
                        update jobs j set deleted_at = now()
                        where j.deleted_at is null
                          and j.id in (select job_id from job_source_observations where source_id = ? and external_job_id = ?)
                          and not exists (select 1 from job_source_observations o
                                          join job_sources s on s.id = o.source_id
                                          where o.job_id = j.id
                                            and o.source_status = 'SEEN'
                                            and s.kind not in ('TSENTA', 'FREEHIRE', 'ARBEITNOW', 'ADZUNA'))
                        """, sourceId, externalId);
            } else {
                db.update("""
                        update jobs j set deleted_at = now()
                        where j.deleted_at is null
                          and j.id in (select job_id from job_source_observations where source_id = ? and external_job_id = ?)
                          and not exists (select 1 from job_source_observations o
                                          where o.job_id = j.id and o.source_id is not null and o.source_status = 'SEEN')
                        """, sourceId, externalId);
            }
        };
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> block.run());
        } else {
            block.run();
        }
    }

    /**
     * After a COMPLETE listing: this source's postings not seen since the run
     * started are no longer listed by it. If this source is authoritative,
     * aggregator observations cannot keep the job alive.
     */
    private int markUnlisted(UUID sourceId, Instant runStart, boolean authoritative) {
        return markUnlisted(sourceId, runStart, authoritative, null, null);
    }

    private int markUnlisted(UUID sourceId, Instant runStart, boolean authoritative, UUID searchPlanId, UUID executionOwnerToken) {
        java.util.function.Supplier<Integer> block = () -> {
            if (searchPlanId != null || executionOwnerToken != null) {
                if (searchPlanId == null || executionOwnerToken == null) {
                    throw new IllegalArgumentException("searchPlanId and executionOwnerToken must both be non-null when running with search plan fencing");
                }
                if (searchPlanRepository == null) {
                    throw new IllegalStateException("SearchPlanRepository is required for search plan lease fencing but is null (failing closed)");
                }
                searchPlanRepository.assertLeaseOwnership(searchPlanId, executionOwnerToken);
            }
            java.sql.Timestamp since = java.sql.Timestamp.from(runStart);
            db.update("""
                    update job_source_observations set source_status = 'MISSING', removed_at = now()
                    where source_id = ? and source_status = 'SEEN' and last_seen_at < ?
                    """, sourceId, since);
            if (authoritative) {
                return db.update("""
                        update jobs j set deleted_at = now()
                        where j.deleted_at is null
                          and exists (select 1 from job_source_observations o
                                      where o.job_id = j.id and o.source_id = ? and o.source_status in ('MISSING','CLOSED'))
                          and not exists (select 1 from job_source_observations o
                                          join job_sources s on s.id = o.source_id
                                          where o.job_id = j.id
                                            and o.source_status = 'SEEN'
                                            and s.kind not in ('TSENTA', 'FREEHIRE', 'ARBEITNOW', 'ADZUNA'))
                        """, sourceId);
            } else {
                return db.update("""
                        update jobs j set deleted_at = now()
                        where j.deleted_at is null
                          and exists (select 1 from job_source_observations o
                                      where o.job_id = j.id and o.source_id = ? and o.source_status in ('MISSING','CLOSED'))
                          and not exists (select 1 from job_source_observations o
                                      where o.job_id = j.id and o.source_id is not null and o.source_status = 'SEEN')
                        """, sourceId);
            }
        };
        if (transactionTemplate != null) {
            Integer res = transactionTemplate.execute(status -> block.get());
            return res != null ? res : 0;
        } else {
            return block.get();
        }
    }

    private Instant dbNow() {
        try {
            java.sql.Timestamp ts = db.queryForObject("select clock_timestamp()", java.sql.Timestamp.class);
            return ts == null ? Instant.now() : ts.toInstant();
        } catch (RuntimeException e) {
            return Instant.now();
        }
    }

    private SourceRunReport finish(UUID sourceId, PlatformKind kind, String correlationId, long startedNanos,
                                   Map<String, Object> counts, List<JobDiscoveryService.IngestResult> ingested,
                                   boolean complete, FailureCategory failure, String detail, Mode mode) {
        return finish(sourceId, kind, correlationId, startedNanos, counts, ingested, complete, failure, detail, mode, null);
    }

    private SourceRunReport finish(UUID sourceId, PlatformKind kind, String correlationId, long startedNanos,
                                   Map<String, Object> counts, List<JobDiscoveryService.IngestResult> ingested,
                                   boolean complete, FailureCategory failure, String detail, Mode mode,
                                   UUID searchPlanId) {
        long durationMs = Duration.ofNanos(System.nanoTime() - startedNanos).toMillis();
        String checkedAt = Instant.now().toString();
        counts.put("duration_ms", durationMs);
        counts.put("checked_at", checkedAt);
        counts.put("complete", complete);
        // A run that stopped before processing its listing (configuration error, timeout, rate limit) never reconciled.
        counts.putIfAbsent("reconciliation", failure == FailureCategory.TIMEOUT ? "SKIPPED_TRUNCATED" : "SKIPPED_INCOMPLETE");
        int resolvedEmployerUrl = intCount(counts, "resolved_employer_url");
        int destJobBoard = intCount(counts, "destination_job_board");
        int destUnverified = intCount(counts, "destination_unverified");
        int destUnreachable = intCount(counts, "destination_unreachable");
        int destClosed = intCount(counts, "destination_closed");
        int sampleSize = resolvedEmployerUrl + destJobBoard + destUnverified + destUnreachable + destClosed;
        boolean ok = failure == null;
        boolean noVerifiableListings = ok && kind.isAggregator() && intCount(counts, "listed") > 0
                && sampleSize > 0 && resolvedEmployerUrl == 0;

        Map<String, Integer> rejectionReasons = new LinkedHashMap<>();
        rejectionReasons.put("third_party_job_site", destJobBoard);
        rejectionReasons.put("unverified", destUnverified);
        rejectionReasons.put("unreachable", destUnreachable);
        rejectionReasons.put("closed", destClosed);

        counts.put("sample_size", sampleSize);
        counts.put("verified_count", resolvedEmployerUrl);
        counts.put("rejection_reasons", rejectionReasons);

        // Listings found but every check deferred to a later run (budget or the site's allowance): nothing was judged.
        boolean allDeferred = kind.isAggregator() && intCount(counts, "listed") > 0 && sampleSize == 0
                && intCount(counts, "deferred") > 0;
        String verificationOutcome = !ok ? failure.name()
                : noVerifiableListings ? "NO_VERIFIABLE_LISTINGS"
                : allDeferred ? "DEFERRED"
                : (kind.isAggregator() && resolvedEmployerUrl == 0 ? "EMPTY_LISTING" : "VERIFIED");
        String sourceHealth = noVerifiableListings ? "NO_VERIFIABLE_LISTINGS" : (ok ? "HEALTHY" : "DEGRADED");
        counts.put("verification_outcome", verificationOutcome);
        counts.put("source_health", sourceHealth);

        String status = !ok ? (ingested.isEmpty() ? "failed" : "degraded") : "ok";
        Map<String, Object> lastRun = new LinkedHashMap<>(counts);
        lastRun.put("mode", mode.name());
        lastRun.put("status", status);
        if (failure != null) lastRun.put("failure_category", failure.name());
        if (detail != null) lastRun.put("detail", truncate(detail));
        String lastRunJson = toJson(lastRun);
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("status", status);
        health.put("checked_at", checkedAt);
        health.put("duration_ms", durationMs);
        health.put("detail", summary(counts));
        health.put("source_health", sourceHealth);
        health.put("verification_outcome", verificationOutcome);
        health.put("sample_size", sampleSize);
        health.put("verified_count", resolvedEmployerUrl);
        health.put("rejection_reasons", rejectionReasons);
        if (failure != null) health.put("error", failure.name() + (detail == null ? "" : ": " + truncate(detail)));

        Runnable persistAction = () -> {
            if (db == null) {
                return;
            }
            if (ok) {
                String healthCol = noVerifiableListings ? "'DEGRADED'" : "'HEALTHY'";
                db.update("""
                        update job_sources set last_run_at = now(), last_attempted_at = now(), last_success_at = now(),
                            failure_streak = 0,
                            last_run = ?::jsonb || jsonb_build_object('plan_offsets', coalesce(last_run->'plan_offsets', '{}'::jsonb)),
                            health = ?::jsonb || jsonb_build_object('failure_streak', 0, 'circuit', 'closed'),
                            health_status = %s, consecutive_failures = 0, last_successful_run_at = now(), error_summary = null
                        where id = ?
                        """.formatted(healthCol), lastRunJson, toJson(health), sourceId);
            } else {
                String errSummary = failure.name() + (detail == null ? "" : ": " + truncate(detail));
                db.update("""
                        update job_sources set last_run_at = now(), last_attempted_at = now(),
                            failure_streak = failure_streak + 1,
                            last_run = ?::jsonb || jsonb_build_object('plan_offsets', coalesce(last_run->'plan_offsets', '{}'::jsonb)),
                            health = ?::jsonb || jsonb_build_object('failure_streak', failure_streak + 1,
                                'circuit', case when failure_streak + 1 >= %d then 'open' else 'closed' end),
                            health_status = case when failure_streak + 1 >= %d then 'UNHEALTHY' else 'DEGRADED' end,
                            consecutive_failures = consecutive_failures + 1,
                            error_summary = ?
                        where id = ?
                        """.formatted(circuitOpenAfter, circuitOpenAfter),
                        lastRunJson, toJson(health), errSummary, sourceId);
            }

            if (searchPlanId != null && counts.containsKey("scan_offset")) {
                db.update("""
                        update job_sources set
                            last_run = jsonb_set(
                                coalesce(last_run, '{}'::jsonb),
                                '{plan_offsets}',
                                coalesce(last_run->'plan_offsets', '{}'::jsonb) || jsonb_build_object(?::text, ?::int)
                            )
                        where id = ?
                        """, searchPlanId.toString(), counts.get("scan_offset"), sourceId);
            }
        };

        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(txStatus -> persistAction.run());
        } else {
            persistAction.run();
        }

        // Write newly calculated offset to local cache only after successful persistence
        if (counts.containsKey("scan_offset")) {
            String memoryKey = (searchPlanId != null) ? searchPlanId + ":" + sourceId : sourceId.toString();
            scanOffsets.put(memoryKey, (Integer) counts.get("scan_offset"));
        }

        // V055 run history
        long startedEpochMs = System.currentTimeMillis() - durationMs;
        UUID runId = com.personal.jobagent.common.UuidV7.generate();
        try {
            db.update("""
                    insert into discovery_runs (id, source_id, kind, mode, started_at, finished_at, duration_ms,
                                                status, failure_category, detail, counters, complete)
                    values (?, ?, ?, ?, ?::timestamptz, ?::timestamptz, ?, ?, ?, ?, ?::jsonb, ?)
                    """, runId, sourceId, kind.name(), mode.name(),
                    java.sql.Timestamp.from(Instant.ofEpochMilli(startedEpochMs)),
                    java.sql.Timestamp.from(Instant.now()), durationMs, status,
                    failure != null ? failure.name() : null, detail != null ? truncate(detail) : null,
                    lastRunJson, complete);
        } catch (Exception e) {
            log.debug("Run history persistence skipped: {}", e.getMessage());
        }

        if (metrics != null) {
            metrics.recordRun(kind.name(), mode.name(), status);
        }

        List<String> errors = failure == null ? List.of() : List.of(kind.name().toLowerCase() + ":" + failure.name());
        return new SourceRunReport(correlationId, sourceId, kind.name(), status, complete, counts,
                failure == null ? null : failure.name(), detail == null ? null : truncate(detail), ingested, errors);
    }

    private static Map<String, Object> newCounts() {
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String key : List.of("listed", "created", "updated", "unchanged", "duplicates", "deferred",
                "deferred_site_limit", "closed",
                "removed", "resolved_employer_url", "destination_job_board", "destination_unverified",
                "destination_unreachable", "destination_closed",
                "skipped_no_employer_url", "skipped_invalid",
                "detail_failures", "pages", "requests", "samples_checked", "processed")) {
            counts.put(key, 0);
        }
        return counts;
    }

    private static int intCount(Map<String, Object> counts, String key) {
        Object v = counts.get(key);
        return v instanceof Number n ? n.intValue() : 0;
    }

    private static void deferForSiteLimit(Map<String, Object> counts, int remaining, UUID sourceId, PlatformKind kind,
                                          String domain) {
        counts.put("deferred", remaining);
        counts.put("deferred_site_limit", remaining);
        log.info("Source {} ({}): {} cannot take another check before this run ends; {} listing(s) wait for the next run",
                sourceId, kind, domain, remaining);
    }

    private static void bump(Map<String, Object> counts, String key) {
        counts.merge(key, 1, (a, b) -> ((Integer) a) + ((Integer) b));
    }

    private static String summary(Map<String, Object> c) {
        return c.get("listed") + " listed, " + c.get("created") + " new, " + c.get("updated") + " updated, "
                + c.get("unchanged") + " unchanged, " + c.get("duplicates") + " cross-source duplicates"
                + (Integer.valueOf(0).equals(c.get("deferred")) ? "" : ", " + c.get("deferred") + " deferred")
                + ("SKIPPED_SAMPLE".equals(c.get("reconciliation"))
                        ? "; sampled " + c.get("processed") + " of " + c.get("listed") + "; nothing removed" : "");
    }

    private static String truncate(String value) {
        return value.length() > 300 ? value.substring(0, 300) : value;
    }

    private static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return "{}";
        }
    }
}
