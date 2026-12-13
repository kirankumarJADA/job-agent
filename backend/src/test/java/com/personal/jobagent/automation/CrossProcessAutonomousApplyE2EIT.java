package com.personal.jobagent.automation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.common.UuidV7;
import com.personal.jobagent.documents.DocumentFactValidator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stage 3I Phase 8: Real cross-process E2E integration test suite.
 *
 * <p>Spawns:
 * <ul>
 *   <li>Real Spring Boot HTTP backend ({@code RANDOM_PORT}) + PostgreSQL 16 Testcontainers</li>
 *   <li>Real Node controlled employer fixture HTTP server ({@code cross_process_fixture_server.mjs})</li>
 *   <li>Real Node worker OS subprocess(es) ({@code worker/src/worker.js}) driving real headless Chromium</li>
 * </ul>
 *
 * <p>Covers Scenarios A–H, apply-time posting liveness checks, prohibited-declaration blocking,
 * unknown-question human resume, pre-fence withdrawal return to {@code AWAITING_APPROVAL}, and
 * lock/withdrawal concurrency without any simulated in-process shortcuts.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.flyway.placeholders.remove_seed_dev_account=false",
                "app.discovery.scheduler-enabled=false",
                "app.rate-limit.enabled=false",
                "app.worker-event-token=" + CrossProcessAutonomousApplyE2EIT.WORKER_TOKEN,
                "app.secrets.encryption-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "app.sandbox.allow-local-test-hosts=true",
                "app.automation.universal-enabled=true",
                "app.automation.liveness-check-enabled=true"
        }
)
@Testcontainers
class CrossProcessAutonomousApplyE2EIT {

    static final String WORKER_TOKEN = "xproc-stage3i-phase8-worker-token";
    private static final String SESSION_KEY_B64 = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private static final UUID GENERIC_SOURCE = UUID.fromString("00000000-0000-7000-8000-000000008801");

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    private static FixtureProcess fixtureA;
    private static FixtureProcess fixtureB;

    @LocalServerPort
    private int serverPort;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private AutomationPlanRepository planRepository;

    @Autowired
    private org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    private UUID devProfileId;
    private HttpClient candidateHttp;
    private CookieManager cookieManager;
    private final HttpClient workerHttp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<Process> spawnedWorkers = new ArrayList<>();
    private final List<Path> tempDirs = new ArrayList<>();

    @BeforeAll
    static void startFixtures() throws Exception {
        fixtureA = FixtureProcess.start();
        fixtureB = FixtureProcess.start();
    }

    @AfterAll
    static void stopFixtures() {
        if (fixtureA != null) fixtureA.close();
        if (fixtureB != null) fixtureB.close();
    }

    @BeforeEach
    void setUp() throws Exception {
        fixtureA.reset();
        fixtureA.configure(Map.ofEntries(
                Map.entry("captchaMode", "none"),
                Map.entry("securityMode", "none"),
                Map.entry("includeProhibitedDeclaration", false),
                Map.entry("includeUnknownQuestion", true),
                Map.entry("postingClosedHttpStatus", 200),
                Map.entry("postingClosedBanner", false),
                Map.entry("loginWallOnGet", false),
                Map.entry("offOriginRedirect", ""),
                // Stage 3I Phase 9.1 document-upload options: off unless a test turns them on (config persists).
                Map.entry("includeCoverLetterField", false),
                Map.entry("multipartUploads", false),
                Map.entry("coverLetterFieldFirst", false),
                Map.entry("coverLetterRequired", false),
                Map.entry("coverLetterAccept", ".txt,.pdf"),
                Map.entry("verboseWorkAuthOptions", false)
        ));
        fixtureB.reset();
        fixtureB.configure(Map.of(
                "captchaMode", "none",
                "includeProhibitedDeclaration", false,
                "includeUnknownQuestion", false,
                "postingClosedHttpStatus", 200
        ));

        // Retire any stale PREPARED plans from prior tests before spawning workers
        jdbc.update("update automation_plans set status = 'FAILED', submit_approved = false where status in ('PREPARED','RUNNING')");
        jdbc.update("delete from usage_quotas where quota_key = 'standing_auto_submit_daily'");

        devProfileId = jdbc.queryForObject(
                "select p.id from profiles p join users u on u.id = p.user_id where u.email = 'dev@example.local'",
                UUID.class);
        jdbc.update("update users set display_name = 'Ada Lovelace' where email = 'dev@example.local'");
        jdbc.update("""
                update profiles set phone = '+44 7700 900077', location = 'London, United Kingdom',
                    links = '{"linkedin":"https://linkedin.com/in/adalovelace"}'::jsonb,
                    work_eligibility = '{"rightToWork":true,"eligible":true,"visaStatus":"SETTLED_OR_CITIZEN"}'::jsonb,
                    setup_status = 'READY'
                where id = ?
                """, devProfileId);

        Integer prefCount = jdbc.queryForObject(
                "select count(*) from preference_sets where profile_id = ? and is_active = true",
                Integer.class, devProfileId);
        if (prefCount == null || prefCount == 0) {
            jdbc.update("""
                    insert into preference_sets (
                        id, profile_id, titles, locations_allowed, remote_types, employment_types,
                        experience_levels, salary_min_gbp, sponsorship_policy, application_mode,
                        scoring_weights, extra_filters, is_active
                    ) values (
                        ?, ?, array['Software Engineer','Platform Engineer']::text[],
                        array['London','United Kingdom','UK']::text[],
                        array['HYBRID','REMOTE']::text[],
                        array['FULL_TIME']::text[],
                        array['MID','SENIOR']::text[],
                        60000, 'SHOW_ALL', 'CONTROLLED_AUTO',
                        '{"skill":70,"experience":10,"visa":5,"location":5,"salary":5,"career":5,"difficulty":0}'::jsonb,
                        '{}'::jsonb, true
                    )
                    """, UUID.randomUUID(), devProfileId);
        } else {
            jdbc.update("""
                    update preference_sets
                    set titles = array['Software Engineer','Platform Engineer']::text[],
                        locations_allowed = array['London','United Kingdom','UK']::text[],
                        remote_types = array['HYBRID','REMOTE']::text[],
                        employment_types = array['FULL_TIME']::text[],
                        experience_levels = array['MID','SENIOR']::text[],
                        salary_min_gbp = 60000,
                        sponsorship_policy = 'SHOW_ALL',
                        application_mode = 'CONTROLLED_AUTO',
                        extra_filters = '{}'::jsonb,
                        updated_at = now()
                    where profile_id = ? and is_active = true
                    """, devProfileId);
        }

        jdbc.update("""
                insert into job_sources (id, kind, org_identifier, display_name, capabilities, policy)
                values (?, 'COMPANY_SITE', 'xproc-acme', 'XProc Acme Careers', '{}', 'DISCOVERY_ONLY')
                on conflict (kind, org_identifier) do nothing
                """, GENERIC_SOURCE);

        cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        candidateHttp = HttpClient.newBuilder().cookieHandler(cookieManager).connectTimeout(Duration.ofSeconds(5)).build();
        loginAsCandidate();

        // Explicit opt-in for standing autonomous submission via public HTTP API
        HttpResponse<String> ruleRes = candidatePut("/api/v1/approval-rules", Map.of(
                "autoApproveEnabled", true,
                "minScore", 80,
                "standingAutoSubmitEnabled", true,
                "standingMinScore", 85,
                "dailySubmitCap", 10,
                "allowedCountries", List.of("United Kingdom", "UK"),
                "permittedRoles", List.of("Software Engineer", "Platform Engineer")
        ));
        assertThat(ruleRes.statusCode()).isEqualTo(200);
    }

    @AfterEach
    void tearDownWorkers() {
        for (Process p : spawnedWorkers) {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
                try { p.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            }
        }
        spawnedWorkers.clear();
        jdbc.update("update automation_plans set status = 'FAILED', submit_approved = false where status in ('PREPARED','RUNNING')");
        for (Path dir : tempDirs) {
            try {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                    });
                }
            } catch (IOException ignored) {}
        }
        tempDirs.clear();
    }

    @Test
    void scenarioA_standingAutoApplySubmitsOnceWithRealWorkerAndChromiumAndHaltsOnDeclarationOrUnknownQuestion() throws Exception {
        // 1. Prohibited declaration checkbox stops standing automation cleanly in AWAITING_APPROVAL (0 clicks)
        String declUrl = fixtureA.origin + "/careers/apply?role=xproc-decl";
        fixtureA.configure(Map.of("includeProhibitedDeclaration", true, "includeUnknownQuestion", false));
        SeededApp declApp = seedEligibleApplication("xproc-decl", declUrl, true);
        UUID declPlanId = createPackage(declApp.appId());
        Process declWorker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(declPlanId, "AWAITING_APPROVAL", Duration.ofSeconds(25));
        awaitCondition(() -> {
            Integer n = jdbc.queryForObject(
                    "select count(*) from audit_logs where entity_id = ? and action = 'STANDING_SUBMIT_DEFERRED' and after_state->>'reasonCode' = 'PROHIBITED_DECLARATION'",
                    Integer.class, declPlanId);
            return n != null && n >= 1;
        }, Duration.ofSeconds(5), "STANDING_SUBMIT_DEFERRED audit entry");
        declWorker.destroyForcibly();

        assertThat(submitApproved(declPlanId)).isFalse();
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);

        // 2. Unknown mandatory question pauses in AWAITING_APPROVAL until human answers; then pre-confirmed app runs standing Pass1 -> auto-authorize -> Pass2 -> 1 click!
        fixtureA.reset();
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", true));

        String gapUrl = fixtureA.origin + "/careers/apply?role=xproc-gap";
        SeededApp gapApp = seedEligibleApplication("xproc-gap", gapUrl, false);
        UUID gapPlanId = createPackage(gapApp.appId());
        Process gapWorker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(gapPlanId, "AWAITING_APPROVAL", Duration.ofSeconds(25));
        awaitCondition(() -> {
            Integer n = jdbc.queryForObject(
                    "select count(*) from application_answers where application_id = ? and status = 'NEEDS_USER_INPUT'",
                    Integer.class, gapApp.appId());
            return n != null && n >= 1;
        }, Duration.ofSeconds(5), "NEEDS_USER_INPUT answer recorded");
        gapWorker.destroyForcibly();

        assertThat(submitApproved(gapPlanId)).isFalse();
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);
        retirePlan(gapPlanId);

        // 3. Full verified standing autonomous apply: all mandatory Q&As pre-confirmed -> Pass 1 -> auto STANDING_AUTO_SUBMIT -> Pass 2 -> 1 click -> SUBMITTED -> TRACK receipt!
        fixtureA.reset();
        SeededApp happyApp = seedEligibleApplication("xproc-happy", fixtureA.origin + "/careers/apply?role=xproc-happy", true);
        UUID happyPlanId = createPackage(happyApp.appId());
        Process happyWorker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(happyPlanId, "SUBMITTED", Duration.ofSeconds(35));
        awaitCondition(() -> "APPLICATION_SUBMITTED".equals(jdbc.queryForObject(
                "select status from applications where id = ?", String.class, happyApp.appId())),
                Duration.ofSeconds(5), "application APPLICATION_SUBMITTED mirror update");
        happyWorker.destroyForcibly();

        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        assertThat(fenceCount(happyPlanId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from submission_evidence where application_id = ?", Integer.class, happyApp.appId()))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_logs where entity_id = ? and action = 'STANDING_SUBMIT_AUTHORIZED'",
                Integer.class, happyPlanId)).isEqualTo(1);

        // Verify TRACK and receipt surfaces preserve trust & honest scope
        HttpResponse<String> trackRes = candidateGet("/api/v1/applications/" + happyApp.appId() + "/track");
        assertThat(trackRes.statusCode()).as("track body=%s", trackRes.body()).isEqualTo(200);
        Map<?, ?> track = json.readValue(trackRes.body(), Map.class);
        assertThat(track.get("status")).isEqualTo("APPLIED");
        assertThat(track.get("basis")).isEqualTo("UNVERIFIED");
        Map<?, ?> submission = (Map<?, ?>) track.get("submission");
        assertThat(submission.get("state")).isEqualTo("UNVERIFIED");
        assertThat(submission.get("verificationLevel")).isEqualTo("BROWSER_OBSERVED");
        Map<?, ?> scope = (Map<?, ?>) track.get("reconciliationScope");
        assertThat(scope.get("employerStatusSource")).isEqualTo("EMAIL_AND_RECEIPT_ONLY");
        assertThat(scope.get("employerPortalPollingSupported")).isEqualTo(false);

        HttpResponse<String> receiptRes = candidateGet("/api/v1/applications/" + happyApp.appId() + "/receipt");
        assertThat(receiptRes.statusCode()).as("receipt body=%s", receiptRes.body()).isEqualTo(200);
        Map<?, ?> receipt = json.readValue(receiptRes.body(), Map.class);
        assertThat(receipt.get("verificationLevel")).isEqualTo("BROWSER_OBSERVED");
        assertThat(((Map<?, ?>) receipt.get("reconciliation")).get("required")).isEqualTo(false);
    }

    @Test
    void scenarioB_revokedAuthorizationPreFenceReturnsCleanlyToAwaitingApprovalWithZeroClicksOrReconciliation() throws Exception {
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", false));
        String targetUrl = fixtureA.origin + "/careers/apply?role=xproc-revoke";
        SeededApp app = seedEligibleApplication("xproc-revoke", targetUrl, true);
        UUID planId = createPackage(app.appId());

        // Fast-forward Pass 1 outcome cleanly and standing-authorize Pass 2 so worker picks up UNIVERSAL_SUBMIT_CLICK
        promoteToStandingPass2(planId, app, targetUrl);

        // Intercept the pre-submit fence POST /steps: disable standing auto-submit BEFORE forwarding to backend -> backend returns 409 STANDING_PERMISSION_WITHDRAWN
        AtomicBoolean revokedTriggered = new AtomicBoolean(false);
        try (ProxyServer proxy = ProxyServer.start(serverPort, req -> {
            if (req.method.equals("POST") && req.path.endsWith("/steps")
                    && req.body.contains("PRE_SUBMIT_ATTEMPTING")
                    && revokedTriggered.compareAndSet(false, true)) {
                candidatePut("/api/v1/approval-rules", Map.of(
                        "autoApproveEnabled", true,
                        "minScore", 80,
                        "standingAutoSubmitEnabled", false
                ));
            }
            return ProxyServer.Action.forward();
        })) {
            Process worker = startWorkerProcess("http://127.0.0.1:" + proxy.port() + "/api/v1/automation/plans/claim-next");
            awaitPlanStatus(planId, "AWAITING_APPROVAL", Duration.ofSeconds(30));
            worker.destroyForcibly();
        }

        assertThat(revokedTriggered.get()).isTrue();
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);
        assertThat(fenceCount(planId)).isZero();
        assertThat(submitApproved(planId)).isFalse();
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId))
                .isEqualTo("AWAITING_APPROVAL");
        assertThat(jdbc.queryForObject("select status from applications where id = ?", String.class, app.appId()))
                .isNotEqualTo("APPLICATION_SUBMITTED");
        assertThat(jdbc.queryForObject("select count(*) from audit_logs where entity_id = ? and action = 'AUTOMATION_PLAN_PRE_FENCE_WITHDRAWN'",
                Integer.class, planId)).isEqualTo(1);
    }

    @Test
    void scenarioC_duplicateWorkerProcessesAndSecondApplicationForSameJobSubmitOnceOnly() throws Exception {
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", false));
        String targetUrl = fixtureA.origin + "/careers/apply?role=xproc-dup";
        SeededApp app = seedEligibleApplication("xproc-dup", targetUrl, true);
        UUID planId = createPackage(app.appId());
        promoteToStandingPass2(planId, app, targetUrl);

        Process w1 = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        Process w2 = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(35));
        w1.destroyForcibly();
        w2.destroyForcibly();

        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        assertThat(fenceCount(planId)).isEqualTo(1);

        // 1. Database partial unique index applications_profile_job_live_uq prevents a second live application row for the same (profile_id, job_id)
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update("""
                insert into applications (id, job_id, profile_id, mode, identity_key, status)
                values (?, ?, ?, 'CONTROLLED_AUTO', ?, 'READY_TO_APPLY')
                """, UUID.randomUUID(), app.jobId(), devProfileId, "dup-live-" + UUID.randomUUID()))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);

        // 2. Even if a second RUNNING/approved plan is inserted for the SAME application/job, pre-submit fence blocks with 409 APPLICATION_ALREADY_SUBMITTED
        UUID secondPlanId = UuidV7.generate();
        Map<String, Object> dupPlanJson = json.readValue(
                jdbc.queryForObject("select plan::text from automation_plans where id = ?", String.class, planId), Map.class);
        jdbc.update("""
                insert into automation_plans (id, application_id, profile_id, target_url, status, plan, submit_approved, idempotency_key, created_at, updated_at)
                values (?, ?, ?, ?, 'RUNNING', ?::jsonb, true, ?, now(), now())
                """, secondPlanId, app.appId(), devProfileId, targetUrl,
                json.writeValueAsString(dupPlanJson), "dup-plan-" + secondPlanId);

        HttpResponse<String> dupFence = workerPost("/api/v1/automation/plans/" + secondPlanId + "/steps", Map.of(
                "index", 99,
                "stepId", "pre-submit-attempting",
                "status", "RUNNING",
                "result", Map.of(
                        "phase", "PRE_SUBMIT_ATTEMPTING",
                        "atsPlatform", "UNIVERSAL",
                        "stepType", "UNIVERSAL_SUBMIT_CLICK",
                        "currentUrl", targetUrl)));
        assertThat(dupFence.statusCode()).isEqualTo(409);
        assertThat(dupFence.body()).containsAnyOf("APPLICATION_ALREADY_SUBMITTED", "APPLICATION_NOT_ELIGIBLE");
        assertThat(fenceCount(secondPlanId)).isZero();
        retirePlan(secondPlanId);
    }

    @Test
    void scenarioD_workerCrashAfterFenceQuarantinesSafelyAndRestartNeverClicksSecondTime() throws Exception {
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", false));
        String targetUrl = fixtureA.origin + "/careers/apply?role=xproc-crash";
        SeededApp app = seedEligibleApplication("xproc-crash", targetUrl, true);
        UUID planId = createPackage(app.appId());
        promoteToStandingPass2(planId, app, targetUrl);

        Path sharedState = Files.createTempDirectory("xproc-crash-state-").resolve("worker-state.json");
        tempDirs.add(sharedState.getParent());

        AtomicReference<Process> activeWorker = new AtomicReference<>();
        AtomicBoolean crashTriggered = new AtomicBoolean(false);
        try (ProxyServer proxy = ProxyServer.start(serverPort, req -> {
            // Once PRE_SUBMIT_ATTEMPTING fence commits to Postgres (when worker next hits /complete), kill worker before /complete commits!
            if (req.method.equals("POST") && req.path.endsWith("/complete") && crashTriggered.compareAndSet(false, true)) {
                Process p = activeWorker.get();
                if (p != null) p.destroyForcibly();
                return ProxyServer.Action.dropConnection();
            }
            return ProxyServer.Action.forward();
        })) {
            Process w1 = startWorkerProcessWithState("http://127.0.0.1:" + proxy.port() + "/api/v1/automation/plans/claim-next", sharedState);
            activeWorker.set(w1);
            awaitCondition(() -> crashTriggered.get(), Duration.ofSeconds(30), "worker crash at /complete after fence");
        }

        assertThat(fenceCount(planId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId))
                .isEqualTo("RUNNING");
        int clicksAfterCrash = (int) fixtureA.diagnostics().get("acceptedSubmissions");

        // Crash recovery quarantines into RECONCILIATION_REQUIRED (never re-clicks, never re-approves)
        jdbc.update("update automation_plans set heartbeat_at = now() - interval '30 minutes' where id = ?", planId);
        var recovery = planRepository.recoverStaleDetailed(Instant.now().minusSeconds(60));
        assertThat(recovery.quarantined()).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId))
                .isEqualTo("RECONCILIATION_REQUIRED");
        assertThat(submitApproved(planId)).isFalse();

        // Even starting a second fresh worker process pointing at the same state file yields 0 new clicks
        Process w2 = startWorkerProcessWithState(backendBaseUrl() + "/api/v1/automation/plans/claim-next", sharedState);
        Thread.sleep(800);
        w2.destroyForcibly();
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(clicksAfterCrash);
    }

    @Test
    void scenarioE_backendUnreachableForFenceFailsClosedWithZeroClicks() throws Exception {
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", false));
        String targetUrl = fixtureA.origin + "/careers/apply?role=xproc-unavail";
        SeededApp app = seedEligibleApplication("xproc-unavail", targetUrl, true);
        UUID planId = createPackage(app.appId());
        promoteToStandingPass2(planId, app, targetUrl);

        AtomicBoolean droppedFence = new AtomicBoolean(false);
        try (ProxyServer proxy = ProxyServer.start(serverPort, req -> {
            if (req.method.equals("POST") && req.path.endsWith("/steps")
                    && req.body.contains("PRE_SUBMIT_ATTEMPTING")) {
                droppedFence.set(true);
                return ProxyServer.Action.dropConnection();
            }
            return ProxyServer.Action.forward();
        })) {
            Process worker = startWorkerProcess("http://127.0.0.1:" + proxy.port() + "/api/v1/automation/plans/claim-next");
            awaitCondition(droppedFence::get, Duration.ofSeconds(25), "worker fence connection drop");
            // Give worker retries brief window to abort and terminate fail-closed without clicking submit
            Thread.sleep(2500);
            worker.destroyForcibly();
        }

        assertThat(fenceCount(planId)).isZero();
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);
    }

    @Test
    void scenarioF_wrongEmployerDomainOrOffOriginTargetRefusesSubmission() throws Exception {
        // Application bound to fixtureA, but pre-submit fence reports currentUrl on fixtureB (different port/origin)
        String targetUrl = fixtureA.origin + "/careers/apply?role=xproc-domain";
        String wrongUrl = fixtureB.origin + "/careers/apply?role=xproc-domain";
        SeededApp app = seedEligibleApplication("xproc-domain", targetUrl, true);
        UUID planId = createPackage(app.appId());
        promoteToStandingPass2(planId, app, targetUrl);
        assertThat(planRepository.claim(planId)).isTrue();

        HttpResponse<String> refused = workerPost("/api/v1/automation/plans/" + planId + "/steps", Map.of(
                "index", 99,
                "stepId", "pre-submit-attempting",
                "status", "RUNNING",
                "result", Map.of(
                        "phase", "PRE_SUBMIT_ATTEMPTING",
                        "atsPlatform", "UNIVERSAL",
                        "stepType", "UNIVERSAL_SUBMIT_CLICK",
                        "currentUrl", wrongUrl)));

        assertThat(refused.statusCode()).isEqualTo(409);
        Map<?, ?> errBody = json.readValue(refused.body(), Map.class);
        assertThat(errBody.get("code")).isEqualTo("TARGET_DOMAIN_MISMATCH");
        assertThat(fenceCount(planId)).isZero();
        assertThat(fixtureB.diagnostics().get("acceptedSubmissions")).isEqualTo(0);
    }

    @Test
    void scenarioG_captchaPausesWithHandoffWithoutBypassAndResumesSafely() throws Exception {
        fixtureA.configure(Map.of("captchaMode", "page2", "includeUnknownQuestion", false));
        String targetUrl = fixtureA.origin + "/careers/apply?role=xproc-captcha";
        SeededApp app = seedEligibleApplication("xproc-captcha", targetUrl, true);
        UUID planId = createPackage(app.appId());

        Process worker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(planId, "HANDOFF_REQUIRED", Duration.ofSeconds(30));
        worker.destroyForcibly();

        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);
        assertThat(fenceCount(planId)).isZero();

        String sessionId = jdbc.queryForObject(
                "select id::text from automation_handoff_sessions where plan_id = ? order by created_at desc limit 1",
                String.class, planId);
        assertThat(sessionId).isNotBlank();

        // Candidate resolves CAPTCHA and clicks resume -> safely returns plan to PREPARED (still requires clean finish / submit)
        fixtureA.configure(Map.of("captchaMode", "none"));
        HttpResponse<String> resumeRes = candidatePost("/api/v1/handoff/" + sessionId + "/resume", Map.of());
        assertThat(resumeRes.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId))
                .isEqualTo("PREPARED");
    }

    @Test
    void scenarioH_tamperedAndOffOriginSubmissionEvidenceIsRefusedNeverMarkingSubmitted() throws Exception {
        // 1. Forged off-origin finalOrigin (even when canonically self-signed with valid evidenceSha256) -> 422, NEVER SUBMITTED
        String offOriginUrl = fixtureA.origin + "/careers/apply?role=xproc-tamper-1";
        SeededApp app1 = seedEligibleApplication("xproc-tamper-1", offOriginUrl, true);
        UUID offOriginPlanId = createPackage(app1.appId());
        promoteToStandingPass2(offOriginPlanId, app1, offOriginUrl);
        assertThat(planRepository.claim(offOriginPlanId)).isTrue();
        assertThat(planRepository.recordPreSubmitAttemptIfAbsent(
                offOriginPlanId, 99, "RUNNING", Map.of("phase", "PRE_SUBMIT_ATTEMPTING"), null)).isTrue();

        Map<String, Object> offOriginBody = new LinkedHashMap<>();
        offOriginBody.put("schemaVersion", "robin-submission-evidence-v2");
        offOriginBody.put("atsPlatform", "UNIVERSAL");
        offOriginBody.put("attemptCorrelation", Map.of(
                "planId", offOriginPlanId.toString(),
                "applicationId", app1.appId().toString(),
                "jobId", app1.jobId().toString()));
        offOriginBody.put("observedAt", Instant.now().toString());
        offOriginBody.put("redirectChain", List.of(Map.of("host", "127.0.0.1", "status", 302)));
        offOriginBody.put("finalOrigin", fixtureB.origin);
        offOriginBody.put("confirmationNumber", "CONF-FORGED-01");
        offOriginBody.put("employerVerification", "NOT_VERIFIED_BY_BROWSER");
        offOriginBody.put("documents", Map.of());
        String offOriginRaw = signEvidenceV2(offOriginBody);

        assertForgeRefused422(offOriginPlanId, app1.appId(), offOriginRaw, "Spoofed off-origin finalOrigin");

        // 2. Replayed/mismatched attemptCorrelation (valid digest + same fixtureA origin, wrong jobId/applicationId) -> 422, NEVER SUBMITTED
        String replayUrl = fixtureA.origin + "/careers/apply?role=xproc-tamper-2";
        SeededApp app2 = seedEligibleApplication("xproc-tamper-2", replayUrl, true);
        UUID replayPlanId = createPackage(app2.appId());
        promoteToStandingPass2(replayPlanId, app2, replayUrl);
        assertThat(planRepository.claim(replayPlanId)).isTrue();
        assertThat(planRepository.recordPreSubmitAttemptIfAbsent(
                replayPlanId, 99, "RUNNING", Map.of("phase", "PRE_SUBMIT_ATTEMPTING"), null)).isTrue();

        Map<String, Object> replayBody = new LinkedHashMap<>();
        replayBody.put("schemaVersion", "robin-submission-evidence-v2");
        replayBody.put("atsPlatform", "UNIVERSAL");
        replayBody.put("attemptCorrelation", Map.of(
                "planId", replayPlanId.toString(),
                "applicationId", UUID.randomUUID().toString(),
                "jobId", UUID.randomUUID().toString()));
        replayBody.put("observedAt", Instant.now().toString());
        replayBody.put("redirectChain", List.of(Map.of("host", "127.0.0.1", "status", 200)));
        replayBody.put("finalOrigin", fixtureA.origin);
        replayBody.put("confirmationNumber", "CONF-REPLAY-02");
        replayBody.put("employerVerification", "NOT_VERIFIED_BY_BROWSER");
        replayBody.put("documents", Map.of());
        String replayRaw = signEvidenceV2(replayBody);

        assertForgeRefused422(replayPlanId, app2.appId(), replayRaw, "Replayed cross-application correlation");

        // 3. Unsealed v2 payload missing evidenceSha256 (fake "digest" key) -> 422, NEVER SUBMITTED
        String unsealedUrl = fixtureA.origin + "/careers/apply?role=xproc-tamper-3";
        SeededApp app3 = seedEligibleApplication("xproc-tamper-3", unsealedUrl, true);
        UUID unsealedPlanId = createPackage(app3.appId());
        promoteToStandingPass2(unsealedPlanId, app3, unsealedUrl);
        assertThat(planRepository.claim(unsealedPlanId)).isTrue();
        assertThat(planRepository.recordPreSubmitAttemptIfAbsent(
                unsealedPlanId, 99, "RUNNING", Map.of("phase", "PRE_SUBMIT_ATTEMPTING"), null)).isTrue();

        String unsealedRaw = json.writeValueAsString(Map.of(
                "schemaVersion", "robin-submission-evidence-v2",
                "digest", "0".repeat(64),
                "attemptCorrelation", Map.of(
                        "planId", unsealedPlanId.toString(),
                        "applicationId", app3.appId().toString(),
                        "jobId", app3.jobId().toString()),
                "finalOrigin", fixtureA.origin,
                "documents", Map.of()));
        assertForgeRefused422(unsealedPlanId, app3.appId(), unsealedRaw, "Unsealed v2 payload missing evidenceSha256");

        // 4. Candidate browser session with CSRF cannot self-report SUBMITTED -> 403
        String selfUrl = fixtureA.origin + "/careers/apply?role=xproc-tamper-4";
        SeededApp app4 = seedEligibleApplication("xproc-tamper-4", selfUrl, true);
        UUID selfReportPlanId = createPackage(app4.appId());
        promoteToStandingPass2(selfReportPlanId, app4, selfUrl);
        assertThat(planRepository.claim(selfReportPlanId)).isTrue();
        HttpResponse<String> candidateForge = candidatePost("/api/v1/automation/plans/" + selfReportPlanId + "/complete", Map.of(
                "outcome", "SUBMITTED",
                "detail", "Candidate forged self-submit"));
        assertThat(candidateForge.statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("select status from applications where id = ?", String.class, app4.appId()))
                .isNotEqualTo("APPLICATION_SUBMITTED");
        assertThat(jdbc.queryForObject("select count(*) from submission_evidence where application_id = ?", Integer.class, app4.appId()))
                .isZero();
    }

    private void assertForgeRefused422(UUID planId, UUID appId, String rawEvidence, String detail) throws Exception {
        HttpResponse<String> res = workerPost("/api/v1/automation/plans/" + planId + "/complete", Map.of(
                "outcome", "SUBMITTED",
                "detail", detail,
                "result", List.of(Map.of(
                        "type", "SUBMISSION_EVIDENCE",
                        "planType", "UNIVERSAL",
                        "confirmed", true,
                        "category", "CONFIRMED",
                        "signals", List.of("UNIVERSAL_CONFIRMATION_DOM_MATCHED"),
                        "evidence", detail,
                        "rawEvidence", rawEvidence,
                        "observedAt", Instant.now().toString()))));
        assertThat(res.statusCode()).as("complete body=%s", res.body()).isEqualTo(422);
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId))
                .isEqualTo("RECONCILIATION_REQUIRED");
        assertThat(jdbc.queryForObject("select status from applications where id = ?", String.class, appId))
                .isNotEqualTo("APPLICATION_SUBMITTED");
        assertThat(jdbc.queryForObject("select count(*) from submission_evidence where application_id = ?", Integer.class, appId))
                .isZero();
    }

    private String signEvidenceV2(Map<String, Object> body) throws Exception {
        String unsignedCanonical = com.personal.jobagent.track.receipt.CanonicalJson.write(json.valueToTree(body));
        String sha = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(unsignedCanonical.getBytes(StandardCharsets.UTF_8)));
        Map<String, Object> signed = new LinkedHashMap<>(body);
        signed.put("evidenceSha256", sha);
        return com.personal.jobagent.track.receipt.CanonicalJson.write(json.valueToTree(signed));
    }

    @Test
    void applyTimeLivenessAndLockConcurrencyBehaveCorrectlyEndToEnd() throws Exception {
        // 1. Apply-time liveness: HTTP 404 closed posting -> claim-next marks FAILED (JOB_POSTING_CLOSED), returns 204
        fixtureA.configure(Map.of("postingClosedHttpStatus", 404));
        SeededApp closedApp = seedEligibleApplication("xproc-404", fixtureA.origin + "/careers/apply?role=xproc-404", true);
        UUID closedPlanId = createPackage(closedApp.appId());
        HttpResponse<String> claim404 = workerPost("/api/v1/automation/plans/claim-next", Map.of());
        assertThat(claim404.statusCode()).isEqualTo(204);
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, closedPlanId))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_logs where entity_id = ? and action = 'AUTOMATION_LIVENESS_FAILED'",
                Integer.class, closedPlanId)).isEqualTo(1);

        // 2. Apply-time liveness: login wall -> INCONCLUSIVE, claims cleanly without marking closed
        fixtureA.configure(Map.of("postingClosedHttpStatus", 200, "loginWallOnGet", true));
        SeededApp loginApp = seedEligibleApplication("xproc-login", fixtureA.origin + "/careers/apply?role=xproc-login", true);
        UUID loginPlanId = createPackage(loginApp.appId());
        HttpResponse<String> claimLogin = workerPost("/api/v1/automation/plans/claim-next", Map.of());
        assertThat(claimLogin.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, loginPlanId))
                .isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_logs where entity_id = ? and action = 'AUTOMATION_LIVENESS_INCONCLUSIVE'",
                Integer.class, loginPlanId)).isEqualTo(1);
        retirePlan(loginPlanId);

        // 3. Deterministic concurrency: withdraw-approval racing pre-submit fence preserves mutual exclusion
        fixtureA.configure(Map.of("loginWallOnGet", false));
        String raceUrl = fixtureA.origin + "/careers/apply?role=xproc-race";
        SeededApp raceApp = seedEligibleApplication("xproc-race", raceUrl, true);
        UUID racePlanId = createPackage(raceApp.appId());
        promoteToStandingPass2(racePlanId, raceApp, raceUrl);
        assertThat(planRepository.claim(racePlanId)).isTrue();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<HttpResponse<String>> withdrawTask = () -> {
            start.await(5, TimeUnit.SECONDS);
            return candidatePost("/api/v1/automation/plans/" + racePlanId + "/withdraw-approval", Map.of());
        };
        Callable<HttpResponse<String>> fenceTask = () -> {
            start.await(5, TimeUnit.SECONDS);
            return workerPost("/api/v1/automation/plans/" + racePlanId + "/steps", Map.of(
                    "index", 99, "stepId", "pre-submit-attempting", "status", "RUNNING",
                    "result", Map.of("phase", "PRE_SUBMIT_ATTEMPTING", "atsPlatform", "UNIVERSAL",
                            "stepType", "UNIVERSAL_SUBMIT_CLICK", "currentUrl", fixtureA.origin + "/careers/apply")));
        };
        Future<HttpResponse<String>> fWithdraw = pool.submit(withdrawTask);
        Future<HttpResponse<String>> fFence = pool.submit(fenceTask);
        start.countDown();
        HttpResponse<String> rWithdraw = fWithdraw.get(15, TimeUnit.SECONDS);
        HttpResponse<String> rFence = fFence.get(15, TimeUnit.SECONDS);
        pool.shutdownNow();

        // Mutual exclusion: either withdraw won (200 OK & fence got 409 SUBMIT_APPROVAL_WITHDRAWN & 0 fences)
        // or fence won (204 No Content & withdraw got 409 PRE_SUBMIT_ATTEMPT_ALREADY_STARTED & 1 fence).
        boolean withdrawWon = rWithdraw.statusCode() == 200 && rFence.statusCode() == 409 && fenceCount(racePlanId) == 0;
        boolean fenceWon = rFence.statusCode() == 204 && rWithdraw.statusCode() == 409 && fenceCount(racePlanId) == 1;
        assertThat(withdrawWon ^ fenceWon)
                .as("withdraw=%s fence=%s fences=%s", rWithdraw.statusCode(), rFence.statusCode(), fenceCount(racePlanId))
                .isTrue();
    }

    // ── Stage 3I Phase 9.1: PDF cover-letter selection → upload proof (Phase 9 gap #5) ──────
    //
    // Real Spring Boot + PostgreSQL 16 + spawned worker.js + real Chromium + local fixture. The cover letter is
    // created through the real correction and approval APIs (CoverLetterService renders and stores the PDF), the
    // real ApplyDocumentSelector chooses it, the real package names it, the real worker downloads and re-verifies
    // it, Chromium attaches it, and the fixture page sends the actual File objects as multipart. The fixture only
    // records what it received; it never reports success on its own.

    /** No checkable claims (no dates, figures, degrees or credentials), so the real validator passes it. */
    private static final String P91_LETTER_BODY = "Dear Hiring Team,\n\n"
            + "I am writing to apply for the Software Engineer role. I enjoy building reliable backend services "
            + "and would welcome the chance to discuss how I could contribute to your team.\n\n"
            + "Kind regards,\nAda Lovelace\n";

    private record StoredLetter(UUID letterId, UUID pdfFileId, String sha256, byte[] bytes) {}

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * An approved cover letter made through the real service path: a seeded draft (v1), then the candidate's
     * correction API (a new version; CoverLetterService renders and stores its immutable PDF), then the
     * approval API (re-validation by the current validator). Returns the PDF exactly as the owner-scoped PDF
     * endpoint serves it, cross-checked against storage and its ownership binding.
     */
    private StoredLetter approvedCoverLetterThroughService(SeededApp app) throws Exception {
        UUID draftId = UuidV7.generate();
        String draftBody = "Dear Hiring Team, I would like to apply for this role. Kind regards, Ada Lovelace";
        jdbc.update("""
                insert into cover_letters (id, profile_id, job_id, application_id, version, title, body_markdown,
                                           content_sha256, claims_validation, is_approved, created_at, updated_at)
                values (?, ?, ?, ?, 1, 'Cover Letter v1 - Software Engineer', ?, ?, '{}'::jsonb, false, now(), now())
                """, draftId, devProfileId, app.jobId(), app.appId(), draftBody,
                sha256Hex(draftBody.getBytes(StandardCharsets.UTF_8)));
        HttpResponse<String> corrected = candidatePost("/api/v1/cover-letters/" + draftId + "/corrections",
                Map.of("bodyMarkdown", P91_LETTER_BODY));
        assertThat(corrected.statusCode()).as("correction body=%s", corrected.body()).isEqualTo(201);
        Map<?, ?> result = json.readValue(corrected.body(), Map.class);
        assertThat(result.get("passedValidation")).as("validator findings=%s", result.get("issues")).isEqualTo(true);
        UUID letterId = UUID.fromString(String.valueOf(((Map<?, ?>) result.get("coverLetter")).get("id")));
        HttpResponse<String> approved = candidatePut("/api/v1/cover-letters/" + letterId + "/approval", Map.of("approved", true));
        assertThat(approved.statusCode()).as("approval body=%s", approved.body()).isEqualTo(200);

        HttpResponse<byte[]> pdf = candidateHttp.send(HttpRequest.newBuilder(URI.create(backendBaseUrl()
                + "/api/v1/cover-letters/" + letterId + "/pdf")).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(pdf.statusCode()).isEqualTo(200);
        byte[] bytes = pdf.body();
        String sha = sha256Hex(bytes);
        assertThat(pdf.headers().firstValue("X-Content-SHA256")).contains(sha);
        assertThat(new String(bytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        Map<String, Object> stored = jdbc.queryForMap("""
                select c.pdf_file_id, f.sha256, f.content, c.profile_id, c.application_id, c.job_id, c.is_approved
                from cover_letters c join files f on f.id = c.pdf_file_id where c.id = ?
                """, letterId);
        assertThat(stored.get("sha256")).isEqualTo(sha);
        assertThat((byte[]) stored.get("content")).isEqualTo(bytes);
        assertThat(stored.get("profile_id")).isEqualTo(devProfileId);
        assertThat(stored.get("application_id")).isEqualTo(app.appId());
        assertThat(stored.get("job_id")).isEqualTo(app.jobId());
        assertThat(stored.get("is_approved")).isEqualTo(true);
        System.out.printf("P91_EVIDENCE letter=%s pdfFile=%s bytes=%d sha256=%s%n", letterId, stored.get("pdf_file_id"), bytes.length, sha);
        return new StoredLetter(letterId, (UUID) stored.get("pdf_file_id"), sha, bytes);
    }

    private void configureDocumentFixture(Map<String, Object> extra) throws Exception {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("includeCoverLetterField", true);
        cfg.put("multipartUploads", true);
        cfg.put("coverLetterAccept", ".pdf");
        cfg.put("includeProhibitedDeclaration", false);
        cfg.put("includeUnknownQuestion", true);
        cfg.putAll(extra);
        fixtureA.reset();
        fixtureA.configure(cfg);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> receivedFiles() throws Exception {
        return (List<Map<String, Object>>) fixtureA.uploads().get("uploads");
    }

    private List<Map<String, Object>> receivedFiles(String field) throws Exception {
        return receivedFiles().stream().filter(u -> field.equals(u.get("field"))).toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> planJson(UUID planId) throws Exception {
        return json.readValue(jdbc.queryForObject("select plan::text from automation_plans where id = ?", String.class, planId), Map.class);
    }

    private String planResult(UUID planId) {
        return jdbc.queryForObject("select coalesce(result::text, '') from automation_plans where id = ?", String.class, planId);
    }

    private HttpResponse<byte[]> workerGetBytes(String path) throws Exception {
        return workerHttp.send(HttpRequest.newBuilder(URI.create(backendBaseUrl() + path))
                .header("Authorization", "Bearer " + WORKER_TOKEN).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    /** Simulates a tampered package: the plan names a different cover-letter artifact than the one Robin selected. */
    @SuppressWarnings("unchecked")
    private void rewritePackageCoverLetter(UUID planId, String versionId, String kindPath, String sha, long byteSize,
                                           String fileName, String contentType) throws Exception {
        Map<String, Object> plan = planJson(planId);
        Map<String, Object> pkg = (Map<String, Object>) plan.get("package");
        String url = "/api/v1/automation/plans/" + planId + "/artifacts/" + kindPath + "?versionId=" + versionId;
        Map<String, Object> replacement = Map.of("versionId", versionId, "sha256", sha, "url", url, "byteSize", byteSize,
                "fileName", fileName, "contentType", contentType);
        Map<String, Object> letter = new LinkedHashMap<>((Map<String, Object>) pkg.get("coverLetter"));
        letter.putAll(replacement);
        pkg.put("coverLetter", letter);
        List<Map<String, Object>> artifacts = new ArrayList<>();
        for (Map<String, Object> artifact : (List<Map<String, Object>>) pkg.get("artifacts")) {
            Map<String, Object> copy = new LinkedHashMap<>(artifact);
            if ("coverLetter".equals(copy.get("kind"))) copy.putAll(replacement);
            artifacts.add(copy);
        }
        pkg.put("artifacts", artifacts);
        jdbc.update("update automation_plans set plan = ?::jsonb where id = ?", json.writeValueAsString(plan), planId);
    }

    /** Byte-for-byte: every cover-letter part the employer page received is exactly the selected stored PDF. */
    private void assertCoverLetterReceivedExactly(StoredLetter letter, SeededApp app) throws Exception {
        List<Map<String, Object>> letters = receivedFiles("coverLetter");
        List<Map<String, Object>> cvs = receivedFiles("cv");
        assertThat(letters).as("cover-letter parts received by the employer page").isNotEmpty();
        for (Map<String, Object> u : letters) {
            byte[] received = java.util.Base64.getDecoder().decode(String.valueOf(u.get("base64")));
            assertThat(received).as("received cover-letter bytes").isEqualTo(letter.bytes());
            assertThat(sha256Hex(received)).isEqualTo(letter.sha256());
            assertThat(u.get("sha256")).isEqualTo(letter.sha256());
            assertThat(u.get("fileName")).isEqualTo("cover-letter-" + letter.letterId() + ".pdf");
            assertThat(u.get("contentType")).isEqualTo("application/pdf");
            assertThat(((Number) u.get("size")).intValue()).isEqualTo(letter.bytes().length);
        }
        assertThat(cvs).as("CV parts").isNotEmpty();
        for (Map<String, Object> u : cvs) {
            assertThat(u.get("sha256")).isEqualTo(app.cvSha()).isNotEqualTo(letter.sha256());
            assertThat(u.get("fileName")).isEqualTo("cv-" + app.cvVersionId() + ".pdf");
        }
        // Per request (browser session): exactly one CV part and one cover-letter part, never swapped.
        Map<Object, List<Map<String, Object>>> bySession = new LinkedHashMap<>();
        for (Map<String, Object> u : receivedFiles()) {
            bySession.computeIfAbsent(u.get("sessionId"), k -> new ArrayList<>()).add(u);
        }
        for (List<Map<String, Object>> parts : bySession.values()) {
            assertThat(parts).extracting(p -> p.get("field") + ":" + p.get("sha256"))
                    .containsExactlyInAnyOrder("cv:" + app.cvSha(), "coverLetter:" + letter.sha256());
        }
        System.out.printf("P91_EVIDENCE received letter=%s expected=%s parts=%d received=%s%n", letter.letterId(),
                letter.sha256(), letters.size(), letters.stream().map(u -> String.valueOf(u.get("sha256"))).distinct().toList());
    }

    private void assertNothingSubmitted(UUID planId, SeededApp app) throws Exception {
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId)).isNotEqualTo("SUBMITTED");
        assertThat(jdbc.queryForObject("select status from applications where id = ?", String.class, app.appId()))
                .isNotEqualTo("APPLICATION_SUBMITTED");
        assertThat(jdbc.queryForObject("select count(*) from submission_evidence where application_id = ?", Integer.class, app.appId()))
                .isZero();
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);
    }

    @Test
    void phase91_A_selectedCoverLetterPdfIsUploadedByteForByteIntoTheCoverLetterFieldAndSubmittedOnce() throws Exception {
        configureDocumentFixture(Map.of());
        SeededApp app = seedEligibleApplication("p91-a", fixtureA.origin + "/careers/apply?role=p91-a", true);
        StoredLetter letter = approvedCoverLetterThroughService(app);
        UUID planId = createPackage(app.appId());

        // The package names exactly this letter version, its checksum and the PDF artifact kind.
        @SuppressWarnings("unchecked")
        Map<String, Object> pkg = (Map<String, Object>) planJson(planId).get("package");
        Map<?, ?> cl = (Map<?, ?>) pkg.get("coverLetter");
        assertThat(cl.get("versionId")).isEqualTo(letter.letterId().toString());
        assertThat(cl.get("sha256")).isEqualTo(letter.sha256());
        assertThat(cl.get("contentType")).isEqualTo("application/pdf");
        assertThat(cl.get("fileName")).isEqualTo("cover-letter-" + letter.letterId() + ".pdf");
        assertThat(cl.get("url")).isEqualTo("/api/v1/automation/plans/" + planId + "/artifacts/cover-letter-pdf?versionId=" + letter.letterId());
        assertThat(cl.get("applicationId")).isEqualTo(app.appId().toString());
        assertThat(cl.get("jobId")).isEqualTo(app.jobId().toString());
        assertThat(((Map<?, ?>) pkg.get("cv")).get("versionId")).isEqualTo(app.cvVersionId().toString());
        assertThat(jdbc.queryForObject("select profile_id from automation_plans where id = ?", UUID.class, planId)).isEqualTo(devProfileId);

        Process worker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(60));
        awaitCondition(() -> "APPLICATION_SUBMITTED".equals(jdbc.queryForObject(
                "select status from applications where id = ?", String.class, app.appId())), Duration.ofSeconds(5), "APPLICATION_SUBMITTED");
        worker.destroyForcibly();

        assertCoverLetterReceivedExactly(letter, app);
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        assertThat(fenceCount(planId)).isEqualTo(1);
        // The single accepted submission came from a session that uploaded exactly these two documents.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> submissions = (List<Map<String, Object>>) fixtureA.uploads().get("submissions");
        assertThat(submissions).hasSize(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> submitted = (List<Map<String, Object>>) submissions.get(0).get("uploads");
        assertThat(submitted).extracting(u -> u.get("field") + ":" + u.get("sha256"))
                .containsExactlyInAnyOrder("cv:" + app.cvSha(), "coverLetter:" + letter.sha256());
        // Robin's own record stays browser-observed: an upload is never employer verification.
        Map<?, ?> track = json.readValue(candidateGet("/api/v1/applications/" + app.appId() + "/track").body(), Map.class);
        assertThat(((Map<?, ?>) track.get("submission")).get("verificationLevel")).isEqualTo("BROWSER_OBSERVED");
    }

    @Test
    void phase91_B_aCvOrANonPdfIsNeverAcceptedOrUploadedAsTheCoverLetter() throws Exception {
        configureDocumentFixture(Map.of("coverLetterRequired", true));
        // B1: artifact kinds are not interchangeable at the backend boundary.
        SeededApp kinds = seedEligibleApplication("p91-b1", fixtureA.origin + "/careers/apply?role=p91-b1", true);
        StoredLetter letter = approvedCoverLetterThroughService(kinds);
        UUID kindsPlan = createPackage(kinds.appId());
        String artifacts = "/api/v1/automation/plans/" + kindsPlan + "/artifacts/";
        assertThat(workerGetBytes(artifacts + "cover-letter-pdf?versionId=" + kinds.cvVersionId()).statusCode())
                .as("a CV version is never served as the cover-letter PDF").isEqualTo(404);
        assertThat(workerGetBytes(artifacts + "cv?versionId=" + letter.letterId()).statusCode())
                .as("a cover letter is never served as the CV").isEqualTo(404);
        HttpResponse<byte[]> genuine = workerGetBytes(artifacts + "cover-letter-pdf?versionId=" + letter.letterId());
        assertThat(genuine.statusCode()).isEqualTo(200);
        assertThat(genuine.body()).isEqualTo(letter.bytes());
        assertThat(genuine.headers().firstValue("X-Artifact-Sha256")).contains(letter.sha256());
        retirePlan(kindsPlan);

        // B2: a stored "PDF" that is not a PDF (checksum made consistent). The package builder refuses to ship it as a
        // PDF and falls back to the plain-text export, which the required PDF-only field refuses: the application
        // stops for the candidate and no file is sent.
        fixtureA.reset();
        SeededApp spoofApp = seedEligibleApplication("p91-b2", fixtureA.origin + "/careers/apply?role=p91-b2", true);
        StoredLetter spoof = approvedCoverLetterThroughService(spoofApp);
        byte[] notPdf = "MZ this is not a PDF document\n".getBytes(StandardCharsets.UTF_8);
        jdbc.update("update files set content = ?, sha256 = ?, byte_size = ? where id = ?",
                notPdf, sha256Hex(notPdf), (long) notPdf.length, spoof.pdfFileId());
        UUID spoofPlan = createPackage(spoofApp.appId());
        Map<?, ?> spoofLetter = (Map<?, ?>) ((Map<?, ?>) planJson(spoofPlan).get("package")).get("coverLetter");
        assertThat(spoofLetter.get("contentType")).as("not packaged as a PDF").isEqualTo("text/plain; charset=utf-8");
        assertThat(String.valueOf(spoofLetter.get("fileName"))).endsWith(".txt");
        Process spoofWorker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(spoofPlan, "AWAITING_APPROVAL", Duration.ofSeconds(30));
        spoofWorker.destroyForcibly();
        assertThat(planResult(spoofPlan)).contains("does not match accepted format");
        assertThat(receivedFiles()).as("no file of any kind was sent").isEmpty();
        assertNothingSubmitted(spoofPlan, spoofApp);
        retirePlan(spoofPlan);

        // B3: a tampered package that declares the plain-text export as application/pdf is refused by the worker's
        // own magic-byte check before the browser is opened.
        fixtureA.reset();
        SeededApp tampered = seedEligibleApplication("p91-b3", fixtureA.origin + "/careers/apply?role=p91-b3", true);
        StoredLetter real = approvedCoverLetterThroughService(tampered);
        UUID tamperedPlan = createPackage(tampered.appId());
        byte[] markdown = jdbc.queryForObject("select body_markdown from cover_letters where id = ?", String.class, real.letterId())
                .getBytes(StandardCharsets.UTF_8);
        rewritePackageCoverLetter(tamperedPlan, real.letterId().toString(), "cover-letter", sha256Hex(markdown), markdown.length,
                "cover-letter-" + real.letterId() + ".pdf", "application/pdf");
        Process tamperedWorker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(tamperedPlan, "FAILED", Duration.ofSeconds(30));
        tamperedWorker.destroyForcibly();
        assertThat(planResult(tamperedPlan)).contains("ARTIFACT_SIGNATURE_MISMATCH:coverLetter");
        assertThat(receivedFiles()).isEmpty();
        assertNothingSubmitted(tamperedPlan, tampered);
    }

    @Test
    void phase91_C_aTamperedStoredPdfIsRefusedByChecksumBeforeAnyUpload() throws Exception {
        configureDocumentFixture(Map.of());
        // C1: stored bytes changed after the package was built; the recorded checksum no longer matches.
        SeededApp c1 = seedEligibleApplication("p91-c1", fixtureA.origin + "/careers/apply?role=p91-c1", true);
        StoredLetter l1 = approvedCoverLetterThroughService(c1);
        UUID p1 = createPackage(c1.appId());
        byte[] mutated = l1.bytes().clone();
        mutated[mutated.length - 3] ^= 0x01;
        jdbc.update("update files set content = ? where id = ?", mutated, l1.pdfFileId());
        Process w1 = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(p1, "FAILED", Duration.ofSeconds(30));
        w1.destroyForcibly();
        assertThat(planResult(p1)).contains("ARTIFACT_DOWNLOAD_FAILED:coverLetter:409");
        assertThat(receivedFiles()).isEmpty();
        assertNothingSubmitted(p1, c1);

        // C2: bytes AND recorded checksum replaced consistently (a storage-level substitution): the backend serves the
        // new bytes, but they do not match the checksum the package was built with, so the worker refuses them.
        fixtureA.reset();
        SeededApp c2 = seedEligibleApplication("p91-c2", fixtureA.origin + "/careers/apply?role=p91-c2", true);
        StoredLetter l2 = approvedCoverLetterThroughService(c2);
        UUID p2 = createPackage(c2.appId());
        byte[] substitute = "%PDF-1.4\n% a different letter\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
        jdbc.update("update files set content = ?, sha256 = ?, byte_size = ? where id = ?",
                substitute, sha256Hex(substitute), (long) substitute.length, l2.pdfFileId());
        Process w2 = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(p2, "FAILED", Duration.ofSeconds(30));
        w2.destroyForcibly();
        assertThat(planResult(p2)).contains("ARTIFACT_CHECKSUM_MISMATCH:coverLetter");
        assertThat(receivedFiles()).isEmpty();
        assertNothingSubmitted(p2, c2);
    }

    @Test
    void phase91_D_anotherCandidatesCoverLetterCanNeverBeObtainedOrUploaded() throws Exception {
        configureDocumentFixture(Map.of());
        // Candidate B owns an intact, approved PDF cover letter for B's own application.
        UUID userB = UUID.randomUUID();
        UUID profileB = UUID.randomUUID();
        jdbc.update("insert into users (id, email, password_hash, display_name, auth_provider) values (?, ?, null, 'Candidate B', 'LOCAL')",
                userB, "p91-b-" + userB + "@example.local");
        jdbc.update("insert into profiles (id, user_id) values (?, ?)", profileB, userB);
        UUID jobB = UUID.randomUUID();
        jdbc.update("""
                insert into jobs (id, source_id, external_id, dedup_key, company_name_raw, title, location_raw, description_text,
                                  skills_extracted, status, content_hash, application_url)
                values (?, ?, ?, ?, 'Other Co', 'Engineer', 'Remote', 'x', '{}'::text[], 'DISCOVERED', ?, ?)
                """, jobB, GENERIC_SOURCE, "p91-d-b-" + jobB, "dedup-p91-d-b-" + jobB, "hash-p91-d-b-" + jobB,
                fixtureA.origin + "/careers/apply?role=p91-d-b");
        UUID appB = UUID.randomUUID();
        jdbc.update("insert into applications (id, job_id, profile_id, mode, identity_key, status) values (?, ?, ?, 'ASSISTED', ?, 'READY_TO_APPLY')",
                appB, jobB, profileB, "identity-" + appB);
        byte[] pdfB = "%PDF-1.4\n% candidate B private letter\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
        String shaB = sha256Hex(pdfB);
        UUID fileB = UuidV7.generate();
        jdbc.update("insert into files(id, object_key, sha256, content_type, byte_size, purpose, content) values (?, ?, ?, 'application/pdf', ?, 'COVER_LETTER', ?)",
                fileB, "cover-letters/" + fileB + ".pdf", shaB, (long) pdfB.length, pdfB);
        UUID letterB = UuidV7.generate();
        jdbc.update("""
                insert into cover_letters (id, profile_id, job_id, application_id, version, title, body_markdown,
                                           content_sha256, claims_validation, is_approved, created_at, updated_at)
                values (?, ?, ?, ?, 1, 'B letter', 'B private body', ?, '{}'::jsonb, true, now(), now())
                """, letterB, profileB, jobB, appB, sha256Hex("B private body".getBytes(StandardCharsets.UTF_8)));
        jdbc.update("update cover_letters set pdf_file_id = ? where id = ?", fileB, letterB);

        SeededApp a = seedEligibleApplication("p91-d", fixtureA.origin + "/careers/apply?role=p91-d", true);
        approvedCoverLetterThroughService(a);
        UUID planA = createPackage(a.appId());
        // D1: candidate A's plan can never fetch B's letter, whatever version id is asked for.
        assertThat(workerGetBytes("/api/v1/automation/plans/" + planA + "/artifacts/cover-letter-pdf?versionId=" + letterB).statusCode())
                .isEqualTo(404);
        // D2: even a package rewritten to name B's letter (and B's true checksum) cannot obtain or upload it.
        rewritePackageCoverLetter(planA, letterB.toString(), "cover-letter-pdf", shaB, pdfB.length,
                "cover-letter-" + letterB + ".pdf", "application/pdf");
        Process w = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(planA, "FAILED", Duration.ofSeconds(30));
        w.destroyForcibly();
        assertThat(planResult(planA)).contains("ARTIFACT_DOWNLOAD_FAILED:coverLetter:404");
        assertThat(receivedFiles()).isEmpty();
        assertThat(receivedFiles()).noneMatch(u -> shaB.equals(u.get("sha256")));
        assertNothingSubmitted(planA, a);
    }

    @Test
    void phase91_E_coverLetterAndCvNeverCrossFieldsEvenWhenTheCoverLetterFieldComesFirst() throws Exception {
        // Both inputs accept PDF and the cover-letter input is rendered first, so neither the accept attribute nor
        // field order can be what keeps the documents apart: only the field's own label.
        configureDocumentFixture(Map.of("coverLetterFieldFirst", true, "cvAccept", ".pdf", "coverLetterAccept", ".pdf"));
        // This scenario uses the candidate's own two-step approval instead of standing authorisation, so the human
        // approve-submit path is proven with a PDF letter too (before Phase 9.1 it refused every PDF letter).
        HttpResponse<String> rules = candidatePut("/api/v1/approval-rules", Map.of(
                "autoApproveEnabled", true, "minScore", 80, "standingAutoSubmitEnabled", false, "standingMinScore", 85,
                "dailySubmitCap", 10, "allowedCountries", List.of("United Kingdom", "UK"),
                "permittedRoles", List.of("Software Engineer", "Platform Engineer")));
        assertThat(rules.statusCode()).isEqualTo(200);
        SeededApp app = seedEligibleApplication("p91-e", fixtureA.origin + "/careers/apply?role=p91-e", true);
        StoredLetter letter = approvedCoverLetterThroughService(app);
        UUID planId = createPackage(app.appId());
        Process worker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(planId, "AWAITING_APPROVAL", Duration.ofSeconds(40));
        HttpResponse<String> approve = candidatePost("/api/v1/automation/plans/" + planId + "/approve-submit", Map.of());
        assertThat(approve.statusCode()).as("approve-submit body=%s", approve.body()).isEqualTo(200);
        HttpResponse<String> queue = candidatePost("/api/v1/automation/plans/" + planId + "/prepare-submit", Map.of());
        assertThat(queue.statusCode()).as("prepare-submit body=%s", queue.body()).isEqualTo(200);
        awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(60));
        worker.destroyForcibly();
        assertThat(jdbc.queryForObject("select count(*) from audit_logs where entity_id = ? and action = 'UNIVERSAL_SUBMIT_APPROVED'",
                Integer.class, planId)).isEqualTo(1);
        assertCoverLetterReceivedExactly(letter, app);
        assertThat(receivedFiles("cv")).noneMatch(u -> letter.sha256().equals(u.get("sha256")));
        assertThat(receivedFiles("coverLetter")).noneMatch(u -> app.cvSha().equals(u.get("sha256")));
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
    }

    @Test
    void phase91_F_anUnavailableStoredPdfFailsClosedWithoutUploadOrSubmission() throws Exception {
        configureDocumentFixture(Map.of());
        SeededApp app = seedEligibleApplication("p91-f", fixtureA.origin + "/careers/apply?role=p91-f", true);
        StoredLetter letter = approvedCoverLetterThroughService(app);
        UUID planId = createPackage(app.appId());
        jdbc.update("update files set content = null where id = ?", letter.pdfFileId()); // storage lost the bytes
        Process worker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(planId, "FAILED", Duration.ofSeconds(30));
        worker.destroyForcibly();
        assertThat(planResult(planId)).contains("ARTIFACT_DOWNLOAD_FAILED:coverLetter:404");
        assertThat(receivedFiles()).isEmpty();
        assertNothingSubmitted(planId, app);
        Map<?, ?> track = json.readValue(candidateGet("/api/v1/applications/" + app.appId() + "/track").body(), Map.class);
        assertThat(track.get("status")).isNotEqualTo("APPLIED");
    }

    @Test
    void phase91_G_anInterruptedCoverLetterTransferIsRetriedWithTheSameBytesAndSubmittedExactlyOnce() throws Exception {
        configureDocumentFixture(Map.of());
        SeededApp app = seedEligibleApplication("p91-g", fixtureA.origin + "/careers/apply?role=p91-g", true);
        StoredLetter letter = approvedCoverLetterThroughService(app);
        UUID planId = createPackage(app.appId());
        java.util.concurrent.atomic.AtomicInteger letterRequests = new java.util.concurrent.atomic.AtomicInteger();
        AtomicBoolean dropped = new AtomicBoolean(false);
        try (ProxyServer proxy = ProxyServer.start(serverPort, req -> {
            if ("GET".equals(req.method()) && req.path().endsWith("/artifacts/cover-letter-pdf")) {
                letterRequests.incrementAndGet();
                if (dropped.compareAndSet(false, true)) return ProxyServer.Action.dropConnection();
            }
            return ProxyServer.Action.forward();
        })) {
            Process worker = startWorkerProcess("http://127.0.0.1:" + proxy.port() + "/api/v1/automation/plans/claim-next");
            awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(75));
            worker.destroyForcibly();
        }
        assertThat(dropped.get()).as("the first cover-letter transfer was interrupted").isTrue();
        assertThat(letterRequests.get()).as("the worker's own retry fetched it again").isGreaterThanOrEqualTo(2);
        assertCoverLetterReceivedExactly(letter, app);
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        assertThat(fenceCount(planId)).isEqualTo(1);

        // Repeated execution after the submission: a fresh worker finds nothing to run, sends nothing, submits nothing.
        int partsBefore = receivedFiles().size();
        Process again = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        Thread.sleep(3000);
        again.destroyForcibly();
        assertThat(receivedFiles()).hasSize(partsBefore);
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from automation_plans where application_id = ? and status = 'SUBMITTED'",
                Integer.class, app.appId())).isEqualTo(1);
    }

    // ── Stage 3I Phase 9.2: the artifact endpoint serves only the version pinned in the plan's package ──

    @Test
    void phase92_theArtifactEndpointServesOnlyTheVersionAndKindPinnedInThePlansPackage() throws Exception {
        SeededApp app = seedEligibleApplication("p92-pin", fixtureA.origin + "/careers/apply?role=p92-pin", true);
        StoredLetter letter = approvedCoverLetterThroughService(app); // v2: approved, PDF; v1: an unapproved draft
        UUID draftV1 = jdbc.queryForObject("select id from cover_letters where application_id = ? and version = 1",
                UUID.class, app.appId());
        // An older CV version bound to the same application, owner and job (immutable, with its own PDF).
        byte[] olderPdf = "%PDF-1.4\n% an older CV version\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
        UUID olderFile = UuidV7.generate();
        UUID olderCv = UuidV7.generate();
        jdbc.update("insert into files(id, object_key, sha256, content_type, byte_size, purpose, content) values(?,?,?,?,?,?,?)",
                olderFile, "cv/" + olderCv + ".pdf", sha256Hex(olderPdf), "application/pdf", (long) olderPdf.length, "TAILORED_CV", olderPdf);
        jdbc.update("""
                insert into cv_versions (id, job_id, application_id, profile_id, kind, title, body_markdown,
                                         claims_validation, approved, profile_revision, profile_snapshot_hash,
                                         content_sha256, immutable, pdf_file_id, created_at)
                values (?, ?, ?, ?, 'TAILORED', 'Older CV', 'Older CV text', '{}', false, 1, 'snap', ?, true, ?, now() - interval '1 day')
                """, olderCv, app.jobId(), app.appId(), devProfileId, sha256Hex(olderPdf), olderFile);
        UUID planId = createPackage(app.appId());
        String base = "/api/v1/automation/plans/" + planId + "/artifacts/";

        // The pinned versions, in their pinned kinds, are served byte for byte.
        HttpResponse<byte[]> cv = workerGetBytes(base + "cv?versionId=" + app.cvVersionId());
        assertThat(cv.statusCode()).isEqualTo(200);
        assertThat(sha256Hex(cv.body())).isEqualTo(app.cvSha());
        HttpResponse<byte[]> pdf = workerGetBytes(base + "cover-letter-pdf?versionId=" + letter.letterId());
        assertThat(pdf.statusCode()).isEqualTo(200);
        assertThat(pdf.body()).isEqualTo(letter.bytes());

        // Everything else bound to the same application is refused: an older CV, the unapproved draft letter, the
        // pinned letter in the wrong kind (its text export), and the draft as a PDF.
        for (String other : List.of("cv?versionId=" + olderCv, "cover-letter?versionId=" + draftV1,
                "cover-letter?versionId=" + letter.letterId(), "cover-letter-pdf?versionId=" + draftV1)) {
            HttpResponse<byte[]> refused = workerGetBytes(base + other);
            assertThat(refused.statusCode()).as(other).isEqualTo(404);
            assertThat(new String(refused.body(), StandardCharsets.UTF_8)).as(other).contains("ARTIFACT_VERSION_NOT_PINNED");
        }
        retirePlan(planId);
    }

    @Test
    void phase93_pinnedPackageDriftTamperedPlainTextCoverLetterAndAshbyFallbackAreRefused() throws Exception {
        SeededApp app = seedEligibleApplication("p93-pin", fixtureA.origin + "/careers/apply?role=p93-pin", true);
        // Seed an approved plain-text cover letter (no PDF stored) with valid V027 content_sha256.
        UUID letterId = UuidV7.generate();
        String letterBody = "Plain text tailored cover letter for Phase 9.3 E2E";
        String letterSha = sha256Hex(letterBody.getBytes(StandardCharsets.UTF_8));
        jdbc.update("""
                insert into cover_letters (id, profile_id, job_id, application_id, version, title, body_markdown,
                                           content_sha256, claims_validation, is_approved, origin, created_at, updated_at)
                values (?, ?, ?, ?, 1, 'Cover Letter v1', ?, ?, ?::jsonb, true, 'GENERATED', now(), now())
                """, letterId, devProfileId, app.jobId(), app.appId(), letterBody, letterSha,
                json.writeValueAsString(Map.of("passed", true, "validator_version", DocumentFactValidator.VERSION)));

        UUID planId = createPackage(app.appId());
        // Intact pinned package snapshot returns 200 with original CV version.
        HttpResponse<String> intactPkg = workerHttp.send(
                HttpRequest.newBuilder(URI.create(backendBaseUrl() + "/api/v1/automation/plans/" + planId + "/package"))
                        .header("Authorization", "Bearer " + WORKER_TOKEN).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(intactPkg.statusCode()).isEqualTo(200);
        Map<?, ?> pkgBody = json.readValue(intactPkg.body(), Map.class);
        assertThat(((Map<?, ?>) pkgBody.get("cv")).get("versionId")).isEqualTo(app.cvVersionId().toString());

        // Intact plain-text cover letter artifact returns 200 initially.
        String clUrl = "/api/v1/automation/plans/" + planId + "/artifacts/cover-letter?versionId=" + letterId;
        assertThat(workerGetBytes(clUrl).statusCode()).isEqualTo(200);

        // Tampering cover_letters.body_markdown in DB must fail closed (409 COVER_LETTER_CHECKSUM_MISMATCH).
        jdbc.update("update cover_letters set body_markdown = 'Tampered body text' where id = ?", letterId);
        HttpResponse<byte[]> tampered = workerGetBytes(clUrl);
        assertThat(tampered.statusCode()).isEqualTo(409);
        assertThat(new String(tampered.body(), StandardCharsets.UTF_8)).contains("COVER_LETTER_CHECKSUM_MISMATCH");

        // Restoring original body makes package intact again, then replacing application's CV version triggers 409 PACKAGE_DRIFT.
        jdbc.update("update cover_letters set body_markdown = ? where id = ?", letterBody, letterId);
        byte[] newerPdf = "%PDF-1.4\n% newer CV v2\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
        String newerSha = sha256Hex(newerPdf);
        UUID newerFile = UuidV7.generate();
        UUID newerCv = UuidV7.generate();
        jdbc.update("insert into files(id, object_key, sha256, content_type, byte_size, purpose, content) values(?,?,?,?,?,?,?)",
                newerFile, "cv/" + newerCv + ".pdf", newerSha, "application/pdf", (long) newerPdf.length, "TAILORED_CV", newerPdf);
        jdbc.update("""
                insert into cv_versions (id, job_id, application_id, profile_id, kind, title, body_markdown,
                                         claims_validation, approved, profile_revision, profile_snapshot_hash,
                                         content_sha256, immutable, pdf_file_id, created_at)
                values (?, ?, ?, ?, 'TAILORED', 'Newer CV', 'Newer CV text', '{}', false, 1, 'snap', ?, true, ?, now())
                """, newerCv, app.jobId(), app.appId(), devProfileId, newerSha, newerFile);
        jdbc.update("""
                insert into resume_ats_analyses (id, profile_id, job_id, application_id, input_hash, role, domain,
                    required_skills, preferred_skills, normalized_skills, verified_evidence, gaps, ats_report,
                    cv_version_id, profile_revision, profile_snapshot_hash)
                values (?, ?, ?, ?, ?, 'Software Engineer', 'Tech', '[]'::jsonb, '[]'::jsonb, '{}'::jsonb,
                        '[]'::jsonb, '[]'::jsonb, ?::jsonb, ?, 1, 'snap')
                """, UuidV7.generate(), devProfileId, app.jobId(), app.appId(), "hash-" + newerCv,
                json.writeValueAsString(Map.of("validation", Map.of(
                        "passed", true, "validator_version", DocumentFactValidator.VERSION))), newerCv);
        jdbc.update("insert into cv_version_reviews (cv_version_id, profile_id, approved, decided_by, content_sha256) values (?, ?, true, 'owner', ?)",
                newerCv, devProfileId, newerSha);
        jdbc.update("update applications set cv_version_id = ? where id = ?", newerCv, app.appId());

        HttpResponse<String> driftedPkg = workerHttp.send(
                HttpRequest.newBuilder(URI.create(backendBaseUrl() + "/api/v1/automation/plans/" + planId + "/package"))
                        .header("Authorization", "Bearer " + WORKER_TOKEN).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(driftedPkg.statusCode()).isEqualTo(409);
        assertThat(driftedPkg.body()).contains("PACKAGE_DRIFT");

        // An ASHBY plan without an embedded package must refuse cover-letter artifact downloads (404).
        UUID ashbyPlanId = UuidV7.generate();
        String ashbyJson = json.writeValueAsString(Map.of(
                "planType", "ASHBY",
                "correlation", Map.of("jobId", app.jobId().toString(), "applicationId", app.appId().toString()),
                "steps", List.of(Map.of("id", "ashby-apply", "type", "ASHBY_APPLY", "policy", "AUTO", "params", Map.of()))));
        jdbc.update("""
                insert into automation_plans (id, application_id, profile_id, target_url, status, submit_approved, idempotency_key, plan, result)
                values (?, ?, ?, 'https://jobs.ashbyhq.com/acme/role/application', 'PREPARED', false, ?, ?::jsonb, '[]'::jsonb)
                """, ashbyPlanId, app.appId(), devProfileId, "ashby-p93-" + ashbyPlanId, ashbyJson);
        assertThat(workerGetBytes("/api/v1/automation/plans/" + ashbyPlanId + "/artifacts/cover-letter?versionId=" + letterId).statusCode())
                .isEqualTo(404);
        retirePlan(planId);
    }

    /**
     * Exception recovery, end to end with the real worker and Chromium: a run that pauses on an unknown mandatory
     * question must be able to finish once the candidate answers it, without re-seeding or a new plan. The answer
     * reaches the employer exactly as the candidate confirmed it, and the application is submitted exactly once.
     */
    @Test
    void phase10_unknownQuestionAnsweredByCandidateResumesAndTheRealWorkerSubmitsOnceWithThatAnswer() throws Exception {
        fixtureA.reset();
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", true));
        String applyUrl = fixtureA.origin + "/careers/apply?role=xproc-recover";
        SeededApp app = seedEligibleApplication("xproc-recover", applyUrl, false);
        UUID planId = createPackage(app.appId());
        Process worker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");

        // 1. PAUSE: the notice-period question has no confirmed answer, so nothing is submitted.
        awaitPlanStatus(planId, "AWAITING_APPROVAL", Duration.ofSeconds(25));
        awaitCondition(() -> {
            Integer n = jdbc.queryForObject(
                    "select count(*) from application_answers where application_id = ? and status = 'NEEDS_USER_INPUT'",
                    Integer.class, app.appId());
            return n != null && n >= 1;
        }, Duration.ofSeconds(5), "NEEDS_USER_INPUT answer recorded");
        assertThat(submitApproved(planId)).isFalse();
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);
        UUID answerId = jdbc.queryForObject(
                "select id from application_answers where application_id = ? and status = 'NEEDS_USER_INPUT' order by created_at limit 1",
                UUID.class, app.appId());

        // 2. The candidate answers truthfully and confirms it for autofill, then resumes the same plan.
        HttpResponse<String> answered = candidatePut("/api/v1/application-answers/" + answerId, Map.of(
                "status", "ANSWERED", "answerText", "6 weeks", "confirmForAutofill", true));
        assertThat(answered.statusCode()).as("answer body=%s", answered.body()).isEqualTo(200);
        HttpResponse<String> resumed = candidatePost("/api/v1/automation/plans/" + planId + "/resume", Map.of());
        assertThat(resumed.statusCode()).as("resume body=%s", resumed.body()).isEqualTo(200);

        // 3. The same worker picks the plan up again; standing permission (setUp) authorises the single submit.
        awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(45));
        worker.destroyForcibly();

        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        assertThat(fenceCount(planId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_logs where entity_id = ? and action = 'STANDING_SUBMIT_AUTHORIZED'",
                Integer.class, planId)).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> submissions = (List<Map<String, Object>>) fixtureA.uploads().get("submissions");
        assertThat(submissions).hasSize(1);
        assertThat(submissions.get(0).get("noticePeriod")).isEqualTo("6 weeks");
        assertThat(jdbc.queryForObject("select count(*) from submission_evidence where application_id = ?",
                Integer.class, app.appId())).isEqualTo(1);
    }

    // ── Stage 7: resuming an application whose employer session was not restored ──────────────────────────

    /**
     * The worker's encrypted session vault keeps the employer's cookies for 2 hours. A candidate who answers the
     * step-2 question after that resumes in a new employer session that holds none of step 1. The real worker
     * starts again at the application entry, and the one submission carries step 1 as well as the answer. Before
     * the fix the run continued on step 2 and the employer received an application without step 1.
     */
    @Test
    void stage7_anExpiredEmployerSessionDuringAStepTwoPauseRestartsFromTheEntryAndSubmitsEveryStepOnce() throws Exception {
        fixtureA.reset();
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", true));
        String applyUrl = fixtureA.origin + "/careers/apply?role=xproc-expired-session";
        SeededApp app = seedEligibleApplication("xproc-expired-session", applyUrl, false);
        UUID planId = createPackage(app.appId());
        Path statePath = Files.createTempDirectory("xproc-expired-session-").resolve("worker-state.json");
        tempDirs.add(statePath.getParent());
        Process worker = startWorkerProcessWithState(backendBaseUrl() + "/api/v1/automation/plans/claim-next", statePath);

        // 1. Pass 1 fills step 1 and pauses on step 2's unanswered notice period.
        awaitPlanStatus(planId, "AWAITING_APPROVAL", Duration.ofSeconds(25));
        awaitCondition(() -> {
            Integer n = jdbc.queryForObject(
                    "select count(*) from application_answers where application_id = ? and status = 'NEEDS_USER_INPUT'",
                    Integer.class, app.appId());
            return n != null && n >= 1;
        }, Duration.ofSeconds(5), "NEEDS_USER_INPUT answer recorded");
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);

        // 2. Time passes: the vault entry is past its TTL, which the vault treats exactly like a missing entry.
        Path vaultEntry = statePath.getParent().resolve("artifacts").resolve("sessions").resolve(app.appId().toString());
        assertThat(vaultEntry).as("the pause kept the employer session").isDirectory();
        deleteRecursively(vaultEntry);

        // 3. The candidate answers and resumes the same plan.
        UUID answerId = jdbc.queryForObject(
                "select id from application_answers where application_id = ? and status = 'NEEDS_USER_INPUT' order by created_at limit 1",
                UUID.class, app.appId());
        HttpResponse<String> answered = candidatePut("/api/v1/application-answers/" + answerId, Map.of(
                "status", "ANSWERED", "answerText", "6 weeks", "confirmForAutofill", true));
        assertThat(answered.statusCode()).as("answer body=%s", answered.body()).isEqualTo(200);
        HttpResponse<String> resumed = candidatePost("/api/v1/automation/plans/" + planId + "/resume", Map.of());
        assertThat(resumed.statusCode()).as("resume body=%s", resumed.body()).isEqualTo(200);

        // 4. Standing permission (setUp) authorises the single submit once preparation is complete again.
        awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(60));
        worker.destroyForcibly();

        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        assertThat(fenceCount(planId)).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> submissions = (List<Map<String, Object>>) fixtureA.uploads().get("submissions");
        assertThat(submissions).hasSize(1);
        assertThat(submissions.get(0).get("workAuth")).as("step 1 reached the employer").isEqualTo("Yes");
        assertThat(submissions.get(0).get("noticePeriod")).isEqualTo("6 weeks");
        assertResumeRestartRecorded(planId);
    }

    /**
     * A worker killed between form steps (step 1 saved at the employer, step 2 on screen) is reclaimed by the stale
     * sweeper. The replacement worker has an empty local store and no employer session, so the progress the
     * backend recorded (page 1 completed) is not true in its session: it starts again at the entry and submits once.
     */
    @Test
    void stage7_aWorkerKilledMidFormIsReclaimedAndAFreshWorkerRestartsFromTheEntryAndSubmitsOnce() throws Exception {
        fixtureA.reset();
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", false));
        String applyUrl = fixtureA.origin + "/careers/apply?role=xproc-killed-midform";
        SeededApp app = seedEligibleApplication("xproc-killed-midform", applyUrl, true);
        UUID planId = createPackage(app.appId());

        AtomicReference<Process> first = new AtomicReference<>();
        AtomicBoolean killed = new AtomicBoolean(false);
        try (ProxyServer proxy = ProxyServer.start(serverPort, req -> {
            // Step 1 is saved at the employer and step 2 is being inspected: the worker dies here.
            if (req.method().equals("POST") && req.path().endsWith("/steps")
                    && req.body().contains("phase-inspecting-p2") && killed.compareAndSet(false, true)) {
                Process p = first.get();
                if (p != null) p.destroyForcibly();
                return ProxyServer.Action.dropConnection();
            }
            return ProxyServer.Action.forward();
        })) {
            first.set(startWorkerProcess("http://127.0.0.1:" + proxy.port() + "/api/v1/automation/plans/claim-next"));
            awaitCondition(killed::get, Duration.ofSeconds(30), "worker killed on step 2");
            first.get().waitFor(10, TimeUnit.SECONDS);
        }
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId))
                .isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("""
                select count(*) from automation_steps where plan_id = ? and (result->>'completedPage')::int = 1
                """, Integer.class, planId)).as("the backend recorded step 1 as completed").isEqualTo(1);
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);
        assertThat(fenceCount(planId)).isZero();

        // The stale sweeper reclaims the pre-fence plan (no submit step, not approved) back to PREPARED.
        jdbc.update("update automation_plans set heartbeat_at = now() - interval '30 minutes' where id = ?", planId);
        var recovery = planRepository.recoverStaleDetailed(Instant.now().minusSeconds(60));
        assertThat(recovery.recovered()).isGreaterThanOrEqualTo(1);
        assertThat(recovery.quarantined()).isZero();
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId))
                .isEqualTo("PREPARED");

        // A replacement worker (another host: empty local store, no employer session) finishes the application.
        Process second = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
        awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(60));
        second.destroyForcibly();

        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        assertThat(fenceCount(planId)).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> submissions = (List<Map<String, Object>>) fixtureA.uploads().get("submissions");
        assertThat(submissions).hasSize(1);
        assertThat(submissions.get(0).get("workAuth")).as("step 1 reached the employer").isEqualTo("Yes");
        assertThat(submissions.get(0).get("noticePeriod")).isEqualTo("4 weeks");
        assertResumeRestartRecorded(planId);
    }

    /** The restart is on the plan's step timeline and in the candidate-attributed worker event log. */
    private void assertResumeRestartRecorded(UUID planId) {
        Map<String, Object> checkpoint = jdbc.queryForMap("""
                select result->>'phase' as phase, result->>'reason' as reason from automation_steps
                where plan_id = ? and step_key = 'resume-restarted-from-entry'
                """, planId);
        assertThat(checkpoint.get("phase")).isEqualTo("RESUME_RESTARTED_FROM_ENTRY");
        assertThat(checkpoint.get("reason")).isEqualTo("EMPLOYER_SESSION_NOT_RESTORED");
        assertThat(jdbc.queryForObject("""
                select count(*) from worker_events
                where plan_id = ? and event_type = 'UNIVERSAL_RESUME_RESTARTED_FROM_ENTRY' and profile_id = ?
                """, Integer.class, planId, devProfileId)).isGreaterThanOrEqualTo(1);
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    /**
     * The pipeline defers an application's execution package while its tailored CV is unreviewed and tells the
     * candidate "Package deferred until your documents are reviewed". Approving the CV must be enough: Robin then
     * builds the package itself and the journey continues to a single submission under standing permission.
     * Before the fix nothing acted on the review, so the application stalled until someone found "Build package".
     */
    @Test
    void phase10_aDeferredPackageIsBuiltOnceTheCandidateApprovesTheCvAndTheRealWorkerSubmitsOnce() throws Exception {
        fixtureA.reset();
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", false));
        String applyUrl = fixtureA.origin + "/careers/apply?role=xproc-deferred";
        SeededApp app = seedEligibleApplication("xproc-deferred", applyUrl, true);
        // The state ApplicationPipelineEventHandler leaves when every preparation step succeeded but the
        // document selection was blocked: the tailored CV has no review yet, so no plan was built.
        jdbc.update("delete from cv_version_reviews where cv_version_id = ?", app.cvVersionId());
        for (String step : List.of("CV", "COVER_LETTER", "ANSWERS")) {
            jdbc.update("insert into application_events (id, application_id, type, payload, actor) values (?, ?, 'PREPARATION', ?::jsonb, 'SYSTEM')",
                    UuidV7.generate(), app.appId(), json.writeValueAsString(Map.of("step", step, "status", "OK")));
        }
        jdbc.update("insert into application_events (id, application_id, type, payload, actor) values (?, ?, 'EXECUTION_PACKAGE_DEFERRED', ?::jsonb, 'SYSTEM')",
                UuidV7.generate(), app.appId(), json.writeValueAsString(Map.of("blockers", List.of("CV_REVIEW_REQUIRED"))));
        HttpResponse<String> refused = candidatePost("/api/v1/apply/applications/" + app.appId() + "/package", Map.of());
        assertThat(refused.statusCode()).as("package before review body=%s", refused.body()).isEqualTo(409);
        assertThat(jdbc.queryForObject("select count(*) from automation_plans where application_id = ?",
                Integer.class, app.appId())).isZero();
        Process worker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");

        // The candidate approves the tailored CV, and does nothing else.
        HttpResponse<String> review = candidatePut("/api/v1/resume-intelligence/cv/" + app.cvVersionId() + "/review",
                Map.of("approved", true));
        assertThat(review.statusCode()).as("review body=%s", review.body()).isEqualTo(200);

        awaitCondition(() -> {
            Integer n = jdbc.queryForObject("select count(*) from automation_plans where application_id = ?",
                    Integer.class, app.appId());
            return n != null && n == 1;
        }, Duration.ofSeconds(20), "the deferred package to be built after the CV review");
        UUID planId = jdbc.queryForObject("select id from automation_plans where application_id = ?", UUID.class, app.appId());
        awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(45));
        worker.destroyForcibly();

        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        assertThat(fenceCount(planId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_logs where entity_id = ? and action = 'STANDING_SUBMIT_AUTHORIZED'",
                Integer.class, planId)).isEqualTo(1);
        // Preparation was not repeated: the retry reused the succeeded steps instead of generating new documents.
        assertThat(jdbc.queryForObject("select count(*) from cv_versions where application_id = ?",
                Integer.class, app.appId())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from application_events where application_id = ? and type = 'PREPARATION'",
                Integer.class, app.appId())).isEqualTo(3);
    }

    /**
     * Ordinary employer forms word their options as sentences ("Yes, I am authorised to work in the UK") with opaque
     * values. A candidate's confirmed "Yes" then matches no option, and Robin must not guess which sentence they meant.
     * It must turn the question back into an open question carrying the employer's real options, so the candidate
     * picks one once and the same plan then submits with exactly that option.
     */
    @Test
    void phase10_aConfirmedAnswerThatMatchesNoEmployerOptionIsReopenedWithThoseOptionsAndThenSubmitted() throws Exception {
        String question = "Are you legally authorized to work in the United Kingdom?";
        String yesOption = "Yes, I am authorised to work in the UK";
        fixtureA.reset();
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", false,
                "verboseWorkAuthOptions", true));
        SeededApp app = seedEligibleApplication("xproc-options", fixtureA.origin + "/careers/apply?role=xproc-options", true);
        UUID planId = createPackage(app.appId());
        Process worker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");

        // 1. The confirmed "Yes" is not one of the employer's options: nothing is guessed and nothing is submitted.
        awaitPlanStatus(planId, "AWAITING_APPROVAL", Duration.ofSeconds(25));
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);

        // 2. The candidate is asked again, with the options the employer actually offers.
        awaitCondition(() -> {
            Integer n = jdbc.queryForObject("""
                    select count(*) from application_answers
                    where application_id = ? and lower(question_text) like 'are you legally authorized to work%'
                      and status = 'NEEDS_USER_INPUT'
                    """, Integer.class, app.appId());
            return n != null && n == 1;
        }, Duration.ofSeconds(5), "the work-authorisation question to be reopened for the candidate");
        Map<String, Object> reopened = jdbc.queryForMap("""
                select id, validation_notes::text as notes from application_answers
                where application_id = ? and status = 'NEEDS_USER_INPUT'
                """, app.appId());
        assertThat(String.valueOf(reopened.get("notes"))).contains(yesOption).contains("No, I will need sponsorship");

        // 3. The candidate picks the employer's own wording and resumes the same plan.
        HttpResponse<String> answered = candidatePut("/api/v1/application-answers/" + reopened.get("id"), Map.of(
                "status", "ANSWERED", "answerText", yesOption, "confirmForAutofill", true));
        assertThat(answered.statusCode()).as("answer body=%s", answered.body()).isEqualTo(200);
        HttpResponse<String> resumed = candidatePost("/api/v1/automation/plans/" + planId + "/resume", Map.of());
        assertThat(resumed.statusCode()).as("resume body=%s", resumed.body()).isEqualTo(200);

        awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(45));
        worker.destroyForcibly();
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> submissions = (List<Map<String, Object>>) fixtureA.uploads().get("submissions");
        assertThat(submissions).hasSize(1);
        assertThat(submissions.get(0).get("workAuth")).isEqualTo("authorised");
        // One question row, the candidate's own, now confirmed with the employer's wording.
        Map<String, Object> row = jdbc.queryForMap("""
                select question_text, answer_text, status, human_confirmed from application_answers
                where application_id = ? and lower(question_text) like 'are you legally authorized to work%'
                """, app.appId());
        assertThat(row.get("question_text")).isEqualTo(question);
        assertThat(row.get("answer_text")).isEqualTo(yesOption);
        assertThat(row.get("status")).isEqualTo("ANSWERED");
        assertThat(row.get("human_confirmed")).isEqualTo(true);
    }

    /**
     * Complete synthetic end-to-end journey through Robin's real HTTP APIs, PostgreSQL outbox,
     * real Node worker process, and real headless Chromium — without direct SQL shortcuts for jobs,
     * matches, applications, or CVs:
     *   1. FIND (operator POST /discovery/ingest) -> MATCH (outbox pipeline) -> PREP (tailor/review CV)
     *      -> EXCEPTIONS & RESUME (NEEDS_USER_INPUT pause -> candidate answer -> /resume)
     *      -> APPLY (explicit approve-submit + prepare-submit) -> TRACK
     *   2. FIND -> MATCH -> PREP -> AUTO-APPLY (explicit standing permission) -> TRACK.
     */
    @Test
    void completeSyntheticJourney_findMatchPrepExceptionsResumeApplyAutoApplyAndTrack() throws Exception {
        fixtureA.reset();
        fixtureA.configure(Map.of("includeProhibitedDeclaration", false, "includeUnknownQuestion", true));

        // Ensure verified skills & work history exist for deterministic MATCH score (>= 80) and PREP fact validation.
        jdbc.update("delete from skills where profile_id = ?", devProfileId);
        jdbc.update("insert into skills (id, profile_id, name, category, mastery) values (?, ?, 'Java', 'Backend', 4)",
                UuidV7.generate(), devProfileId);
        jdbc.update("insert into skills (id, profile_id, name, category, mastery) values (?, ?, 'Spring', 'Backend', 4)",
                UuidV7.generate(), devProfileId);
        Integer expCount = jdbc.queryForObject(
                "select count(*) from work_experiences where profile_id = ?", Integer.class, devProfileId);
        if (expCount == null || expCount == 0) {
            jdbc.update("""
                    insert into work_experiences (id, profile_id, company, title, start_month, end_month, location, bullets, sort_order)
                    values (?, ?, 'Synthetic Works', 'Backend Engineer', date '2021-01-01', null, 'London',
                            '[{"text":"Designed resilient Java and Spring platform services."}]'::jsonb, 1)
                    """, UuidV7.generate(), devProfileId);
        }
        // A complete (READY) Master Profile: the precondition for automatic decisions and standing submission.
        jdbc.update("update profiles set setup_status = 'READY' where id = ?", devProfileId);

        // Provision a distinct OPERATOR account for FIND (/api/v1/discovery/ingest).
        String operatorEmail = "operator-journey@example.local";
        jdbc.update("""
                insert into users (id, email, password_hash, display_name, role, auth_provider)
                values (?, ?, ?, 'Stage Journey Operator', 'OPERATOR', 'LOCAL')
                on conflict (email) do update set password_hash = excluded.password_hash, role = 'OPERATOR'
                """, UuidV7.generate(), operatorEmail, passwordEncoder.encode("OperatorPass1!"));
        CookieManager opCookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient opHttp = HttpClient.newBuilder().cookieHandler(opCookies).connectTimeout(Duration.ofSeconds(5)).build();
        opHttp.send(HttpRequest.newBuilder(URI.create(backendBaseUrl() + "/api/v1/auth/registration-policy")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> opLogin = opHttp.send(buildJsonPost(opCookies, "/api/v1/auth/login",
                        Map.of("email", operatorEmail, "password", "OperatorPass1!")),
                HttpResponse.BodyHandlers.ofString());
        assertThat(opLogin.statusCode()).as("operator login body=%s", opLogin.body()).isEqualTo(200);
        // Materialize fresh authenticated XSRF cookie for operator session.
        opHttp.send(HttpRequest.newBuilder(URI.create(backendBaseUrl() + "/api/v1/sources")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        // Vacancy 1: Standing auto-submit OFF -> exercises EXCEPTIONS & RESUME + explicit human-approved APPLY.
        HttpResponse<String> disableStanding = candidatePut("/api/v1/approval-rules", Map.of(
                "autoApproveEnabled", true,
                "minScore", 70,
                "standingAutoSubmitEnabled", false,
                "standingMinScore", 80,
                "dailySubmitCap", 2,
                "allowedCountries", List.of("United Kingdom", "UK"),
                "permittedRoles", List.of("Platform Engineer")));
        assertThat(disableStanding.statusCode()).isEqualTo(200);

        String applyUrl1 = fixtureA.origin + "/careers/apply?role=journey-apply";
        HttpResponse<String> ingest1Res = opHttp.send(buildJsonPost(opCookies, "/api/v1/discovery/ingest", Map.ofEntries(
                Map.entry("sourceId", GENERIC_SOURCE.toString()),
                Map.entry("externalId", "journey-apply-1"),
                Map.entry("companyNameRaw", "Acme Synthetic One"),
                Map.entry("title", "Platform Engineer"),
                Map.entry("locationRaw", "London, United Kingdom"),
                Map.entry("city", "London"),
                Map.entry("country", "United Kingdom"),
                Map.entry("remoteType", "HYBRID"),
                Map.entry("employmentType", "FULL_TIME"),
                Map.entry("experienceLevel", "MID"),
                Map.entry("salaryMin", 75000),
                Map.entry("salaryMax", 95000),
                Map.entry("salaryCurrency", "GBP"),
                Map.entry("salaryPeriod", "YEAR"), // annual GBP, stated as the providers state it
                Map.entry("descriptionText", "Build scalable Java and Spring platform services in London."),
                Map.entry("skillsExtracted", List.of("Java", "Spring")),
                Map.entry("applicationUrl", applyUrl1),
                Map.entry("canonicalUrl", applyUrl1))),
                HttpResponse.BodyHandlers.ofString());
        assertThat(ingest1Res.statusCode()).as("ingest1 body=%s", ingest1Res.body()).isEqualTo(201);
        UUID jobId1 = UUID.fromString(String.valueOf(json.readValue(ingest1Res.body(), Map.class).get("jobId")));

        // MATCH: Outbox job.discovered creates job_matches & application automatically (or via POST /jobs/{id}/apply if REVIEW).
        awaitCondition(() -> {
            Integer m = jdbc.queryForObject(
                    "select count(*) from job_matches where profile_id = ? and job_id = ?",
                    Integer.class, devProfileId, jobId1);
            return m != null && m == 1;
        }, Duration.ofSeconds(20), "MATCH job_matches row for job1");
        List<UUID> app1List = jdbc.queryForList(
                "select id from applications where profile_id = ? and job_id = ?", UUID.class, devProfileId, jobId1);
        UUID appId1;
        if (app1List.isEmpty()) {
            HttpResponse<String> createApp1 = candidatePost("/api/v1/jobs/" + jobId1 + "/apply", Map.of());
            assertThat(createApp1.statusCode()).isIn(200, 201);
            appId1 = UUID.fromString(String.valueOf(json.readValue(createApp1.body(), Map.class).get("application_id")));
        } else {
            appId1 = app1List.get(0);
        }

        // PREP: Wait for outbox preparation (EXECUTION_PACKAGE_DEFERRED on unreviewed CV), then tailor/review CV via HTTP.
        awaitCondition(() -> {
            Integer d = jdbc.queryForObject(
                    "select count(*) from application_events where application_id = ? and type = 'EXECUTION_PACKAGE_DEFERRED'",
                    Integer.class, appId1);
            return d != null && d >= 1;
        }, Duration.ofSeconds(20), "outbox PREP deferred event for job1");
        HttpResponse<String> tailor1 = candidatePost("/api/v1/resume-intelligence/tailor", Map.of(
                "jobId", jobId1.toString(), "applicationId", appId1.toString()));
        assertThat(tailor1.statusCode()).as("tailor1 body=%s", tailor1.body()).isEqualTo(200);
        UUID cv1 = UUID.fromString(String.valueOf(json.readValue(tailor1.body(), Map.class).get("cvVersionId")));
        HttpResponse<String> review1 = candidatePut("/api/v1/resume-intelligence/cv/" + cv1 + "/review", Map.of("approved", true));
        assertThat(review1.statusCode()).as("review1 body=%s", review1.body()).isEqualTo(200);
        HttpResponse<String> readiness1 = candidateGet("/api/v1/prep/jobs/" + jobId1 + "/readiness?applicationId=" + appId1);
        assertThat(readiness1.statusCode()).isEqualTo(200);

        awaitCondition(() -> {
            Integer p = jdbc.queryForObject("select count(*) from automation_plans where application_id = ?",
                    Integer.class, appId1);
            return p != null && p >= 1;
        }, Duration.ofSeconds(15), "automation_plan creation after CV approval for job1");
        UUID planId1 = jdbc.queryForObject(
                "select id from automation_plans where application_id = ? order by created_at desc limit 1",
                UUID.class, appId1);

        Process worker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");

        // EXCEPTIONS & RESUME: Multi-step forms may discover questions page-by-page.
        // Pass 1 fills step 1, discovers mandatory questions, and pauses cleanly at AWAITING_APPROVAL.
        awaitPlanStatus(planId1, "AWAITING_APPROVAL", Duration.ofSeconds(30));
        awaitCondition(() -> {
            Integer q = jdbc.queryForObject(
                    "select count(*) from application_answers where application_id = ? and status = 'NEEDS_USER_INPUT'",
                    Integer.class, appId1);
            return q != null && q >= 1;
        }, Duration.ofSeconds(10), "NEEDS_USER_INPUT answers from real worker Pass 1");
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);

        // Answer all NEEDS_USER_INPUT questions discovered so far, resume, and repeat
        // until no new NEEDS_USER_INPUT questions remain (handles multi-page form discovery).
        for (int round = 1; round <= 3; round++) {
            HttpResponse<String> qListRes = candidateGet("/api/v1/application-answers/job/" + jobId1);
            assertThat(qListRes.statusCode()).isEqualTo(200);
            List<Map<String, Object>> qRows = json.readValue(qListRes.body(),
                    json.getTypeFactory().constructCollectionType(List.class, Map.class));
            boolean answeredAny = false;
            for (Map<String, Object> qRow : qRows) {
                if ("NEEDS_USER_INPUT".equals(qRow.get("status")) || !Boolean.TRUE.equals(qRow.get("humanConfirmed"))) {
                    String qText = String.valueOf(qRow.get("questionText")).toLowerCase();
                    String ans = qText.contains("notice") ? "6 weeks" : "Yes";
                    // The candidate opts only the work-authorisation answer in to reuse on other jobs.
                    boolean reuse = qText.matches(".*authori[sz]ed to work.*");
                    HttpResponse<String> upd = candidatePut("/api/v1/application-answers/" + qRow.get("id"), Map.of(
                            "status", "ANSWERED", "answerText", ans, "confirmForAutofill", true,
                            "reuseAcrossJobs", reuse));
                    assertThat(upd.statusCode()).as("answer update round %d body=%s", round, upd.body()).isEqualTo(200);
                    answeredAny = true;
                }
            }
            if (!answeredAny) break; // All questions answered — ready for approval.
            HttpResponse<String> resumeRes = candidatePost("/api/v1/automation/plans/" + planId1 + "/resume", Map.of());
            assertThat(resumeRes.statusCode()).as("resume round %d body=%s", round, resumeRes.body()).isEqualTo(200);
            awaitPlanStatus(planId1, "AWAITING_APPROVAL", Duration.ofSeconds(35));
        }
        assertThat(submitApproved(planId1)).isFalse();
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(0);

        // APPLY: Candidate explicitly approves & queues Pass 2 submission.
        HttpResponse<String> approve1 = candidatePost("/api/v1/automation/plans/" + planId1 + "/approve-submit", Map.of());
        assertThat(approve1.statusCode()).as("approve1 body=%s", approve1.body()).isEqualTo(200);
        HttpResponse<String> prepare1 = candidatePost("/api/v1/automation/plans/" + planId1 + "/prepare-submit", Map.of());
        assertThat(prepare1.statusCode()).as("prepare1 body=%s", prepare1.body()).isEqualTo(200);
        awaitPlanStatus(planId1, "SUBMITTED", Duration.ofSeconds(45));
        assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(1);
        assertThat(fenceCount(planId1)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_logs where entity_id = ? and action = 'STANDING_SUBMIT_AUTHORIZED'",
                Integer.class, planId1)).isZero();

        // TRACK (Vacancy 1): Honest BROWSER_OBSERVED / UNVERIFIED receipt & durable evidence.
        Map<?, ?> track1 = json.readValue(candidateGet("/api/v1/applications/" + appId1 + "/track").body(), Map.class);
        assertThat(track1.get("status")).isEqualTo("APPLIED");
        assertThat(track1.get("basis")).isEqualTo("UNVERIFIED");
        assertThat(((Map<?, ?>) track1.get("submission")).get("verificationLevel")).isEqualTo("BROWSER_OBSERVED");
        HttpResponse<String> receipt1 = candidateGet("/api/v1/applications/" + appId1 + "/receipt");
        assertThat(receipt1.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from submission_evidence where application_id = ?",
                Integer.class, appId1)).isEqualTo(1);

        // Vacancy 2: Standing auto-submit ON -> FIND -> MATCH -> PREP -> AUTO-APPLY -> TRACK.
        fixtureA.configure(Map.of("includeUnknownQuestion", false));
        // configure() rebuilds the fixture app with a fresh store, so job2 submissions are counted from here.
        Object acceptedBeforeJob2 = fixtureA.diagnostics().get("acceptedSubmissions");
        HttpResponse<String> enableStanding = candidatePut("/api/v1/approval-rules", Map.of(
                "autoApproveEnabled", true,
                "minScore", 70,
                "standingAutoSubmitEnabled", true,
                "standingMinScore", 80,
                "dailySubmitCap", 2,
                "allowedCountries", List.of("United Kingdom", "UK"),
                "permittedRoles", List.of("Platform Engineer")));
        assertThat(enableStanding.statusCode()).isEqualTo(200);

        String applyUrl2 = fixtureA.origin + "/careers/apply?role=journey-auto";
        HttpResponse<String> ingest2Res = opHttp.send(buildJsonPost(opCookies, "/api/v1/discovery/ingest", Map.ofEntries(
                Map.entry("sourceId", GENERIC_SOURCE.toString()),
                Map.entry("externalId", "journey-auto-2"),
                Map.entry("companyNameRaw", "Acme Synthetic Two"),
                Map.entry("title", "Platform Engineer"),
                Map.entry("locationRaw", "London, United Kingdom"),
                Map.entry("city", "London"),
                Map.entry("country", "United Kingdom"),
                Map.entry("remoteType", "HYBRID"),
                Map.entry("employmentType", "FULL_TIME"),
                Map.entry("experienceLevel", "MID"),
                Map.entry("salaryMin", 75000),
                Map.entry("salaryMax", 95000),
                Map.entry("salaryCurrency", "GBP"),
                Map.entry("salaryPeriod", "YEAR"), // annual GBP, stated as the providers state it
                Map.entry("descriptionText", "Build scalable Java and Spring platform services in London."),
                Map.entry("skillsExtracted", List.of("Java", "Spring")),
                Map.entry("applicationUrl", applyUrl2),
                Map.entry("canonicalUrl", applyUrl2))),
                HttpResponse.BodyHandlers.ofString());
        assertThat(ingest2Res.statusCode()).as("ingest2 body=%s", ingest2Res.body()).isEqualTo(201);
        UUID jobId2 = UUID.fromString(String.valueOf(json.readValue(ingest2Res.body(), Map.class).get("jobId")));

        awaitCondition(() -> {
            Integer m = jdbc.queryForObject(
                    "select count(*) from job_matches where profile_id = ? and job_id = ?",
                    Integer.class, devProfileId, jobId2);
            return m != null && m == 1;
        }, Duration.ofSeconds(20), "MATCH job_matches row for job2");
        List<UUID> app2List = jdbc.queryForList(
                "select id from applications where profile_id = ? and job_id = ?", UUID.class, devProfileId, jobId2);
        UUID appId2;
        if (app2List.isEmpty()) {
            HttpResponse<String> createApp2 = candidatePost("/api/v1/jobs/" + jobId2 + "/apply", Map.of());
            assertThat(createApp2.statusCode()).isIn(200, 201);
            appId2 = UUID.fromString(String.valueOf(json.readValue(createApp2.body(), Map.class).get("application_id")));
        } else {
            appId2 = app2List.get(0);
        }

        // PREP: nothing is written to job2's answers. The only carried-over answer is job1's work-authorisation
        // answer, which the candidate confirmed and explicitly opted in to reuse; the notice period was not.
        awaitCondition(() -> {
            Integer d = jdbc.queryForObject(
                    "select count(*) from application_events where application_id = ? and type = 'EXECUTION_PACKAGE_DEFERRED'",
                    Integer.class, appId2);
            return d != null && d >= 1;
        }, Duration.ofSeconds(20), "outbox PREP deferred event for job2");
        HttpResponse<String> tailor2 = candidatePost("/api/v1/resume-intelligence/tailor", Map.of(
                "jobId", jobId2.toString(), "applicationId", appId2.toString()));
        assertThat(tailor2.statusCode()).isEqualTo(200);
        UUID cv2 = UUID.fromString(String.valueOf(json.readValue(tailor2.body(), Map.class).get("cvVersionId")));

        HttpResponse<String> review2 = candidatePut("/api/v1/resume-intelligence/cv/" + cv2 + "/review", Map.of("approved", true));
        assertThat(review2.statusCode()).isEqualTo(200);

        awaitCondition(() -> {
            Integer p = jdbc.queryForObject("select count(*) from automation_plans where application_id = ?",
                    Integer.class, appId2);
            return p != null && p >= 1;
        }, Duration.ofSeconds(15), "automation_plan creation after CV approval for job2");
        UUID planId2 = jdbc.queryForObject(
                "select id from automation_plans where application_id = ? order by created_at desc limit 1",
                UUID.class, appId2);

        // EXCEPTIONS (job2). Step 1's work-authorisation question is filled from the reused confirmed answer, so the
        // real worker passes step 1 unaided and asks only for step 2's notice period (the employer's prefilled
        // default is never treated as the candidate's answer). Standing permission must not submit, or reach the
        // pre-submit fence, while that question is unresolved.
        String[][] job2Rounds = {
                {"notice period", "6 weeks"},
        };
        for (int round = 0; round < job2Rounds.length; round++) {
            String expectedPattern = job2Rounds[round][0];
            final int r = round + 1;
            awaitCondition(() -> {
                String status = jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId2);
                Integer q = jdbc.queryForObject(
                        "select count(*) from application_answers where application_id = ? and status = 'NEEDS_USER_INPUT'",
                        Integer.class, appId2);
                return "AWAITING_APPROVAL".equals(status) && q != null && q >= 1;
            }, Duration.ofSeconds(35), "job2 round " + r + ": real worker paused on a step with an unanswered question");
            assertThat(submitApproved(planId2)).isFalse();
            assertThat(fixtureA.diagnostics().get("acceptedSubmissions")).isEqualTo(acceptedBeforeJob2);
            assertThat(fenceCount(planId2)).isZero();

            HttpResponse<String> qList2Res = candidateGet("/api/v1/application-answers/job/" + jobId2);
            assertThat(qList2Res.statusCode()).isEqualTo(200);
            List<Map<String, Object>> qRows2 = json.readValue(qList2Res.body(),
                    json.getTypeFactory().constructCollectionType(List.class, Map.class));
            List<Map<String, Object>> pending2 = qRows2.stream()
                    .filter(q -> "NEEDS_USER_INPUT".equals(q.get("status")))
                    .toList();
            assertThat(pending2).as("job2 round %d asks only for the visible step's question", r).hasSize(1);
            assertThat(String.valueOf(pending2.get(0).get("questionText")).toLowerCase()).containsPattern(expectedPattern);
            HttpResponse<String> upd = candidatePut("/api/v1/application-answers/" + pending2.get(0).get("id"), Map.of(
                    "status", "ANSWERED", "answerText", job2Rounds[round][1], "confirmForAutofill", true));
            assertThat(upd.statusCode()).as("job2 round %d answer body=%s", r, upd.body()).isEqualTo(200);
            HttpResponse<String> resume2 = candidatePost("/api/v1/automation/plans/" + planId2 + "/resume", Map.of());
            assertThat(resume2.statusCode()).as("job2 round %d resume body=%s", r, resume2.body()).isEqualTo(200);
        }

        // AUTO-APPLY: Standing authorization triggers automatically after Pass 1 and submits once behind pre-submit fence!
        awaitPlanStatus(planId2, "SUBMITTED", Duration.ofSeconds(60));
        worker.destroyForcibly();

        assertThat(((Number) fixtureA.diagnostics().get("acceptedSubmissions")).intValue())
                .isEqualTo(((Number) acceptedBeforeJob2).intValue() + 1);
        // The one accepted submission carries the step-1 and step-2 answers the candidate gave.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> job2Submissions = (List<Map<String, Object>>) fixtureA.uploads().get("submissions");
        Map<String, Object> job2Submission = job2Submissions.get(job2Submissions.size() - 1);
        assertThat(job2Submission.get("workAuth")).isEqualTo("Yes");
        // ...and the work-authorisation answer came from the reused confirmed answer: job2 never asked for it.
        assertThat(jdbc.queryForObject("""
                select count(*) from application_answers
                where application_id = ? and lower(question_text) ~ 'authori[sz]ed to work'
                """, Integer.class, appId2)).isZero();
        assertThat(job2Submission.get("noticePeriod")).isEqualTo("6 weeks");
        assertThat(fenceCount(planId2)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from audit_logs where entity_id = ? and action = 'STANDING_SUBMIT_AUTHORIZED'",
                Integer.class, planId2)).isEqualTo(1);
        Map<?, ?> track2 = json.readValue(candidateGet("/api/v1/applications/" + appId2 + "/track").body(), Map.class);
        assertThat(track2.get("status")).isEqualTo("APPLIED");
        assertThat(track2.get("basis")).isEqualTo("UNVERIFIED");
        assertThat(((Map<?, ?>) track2.get("submission")).get("verificationLevel")).isEqualTo("BROWSER_OBSERVED");
        assertThat(jdbc.queryForObject("select count(*) from submission_evidence where application_id = ?",
                Integer.class, appId2)).isEqualTo(1);
    }

    /**
     * Cross-process backend + PostgreSQL + real Node worker + real Chromium test for a traditional
     * server-rendered multi-page HTML {@code <form method="POST">} employer with HTTP 303 PRG redirects,
     * unknown mandatory questions across Step 1 &amp; Step 2, multipart CV + approved Cover Letter SHA-256
     * verification at the employer, pre-submit fence, /track receipt, and duplicate-submit protection.
     */
    @Test
    void traditionalMpa_post303Redirect_crossProcess_lifecycle_pauseResume_fence_and_employerVerification() throws Exception {
        HttpResponse<String> disableStanding = candidatePut("/api/v1/approval-rules", Map.of(
                "autoApproveEnabled", true,
                "minScore", 80,
                "standingAutoSubmitEnabled", false,
                "dailySubmitCap", 5
        ));
        assertThat(disableStanding.statusCode()).isEqualTo(200);

        try (FixtureProcess mpa = FixtureProcess.start("test/fixtures/distinct_employer_patterns.js", "--serve", "traditional-mpa")) {
            String targetUrl = mpa.origin + "/mpa/apply/step-1";
            SeededApp app = seedEligibleApplication("xproc-mpa", targetUrl, false);
            StoredLetter letter = approvedCoverLetterThroughService(app);
            UUID planId = createPackage(app.appId());

            Process worker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
            awaitPlanStatus(planId, "AWAITING_APPROVAL", Duration.ofSeconds(30));

            for (int round = 1; round <= 3; round++) {
                HttpResponse<String> qListRes = candidateGet("/api/v1/application-answers/job/" + app.jobId());
                assertThat(qListRes.statusCode()).isEqualTo(200);
                List<Map<String, Object>> qRows = json.readValue(qListRes.body(),
                        json.getTypeFactory().constructCollectionType(List.class, Map.class));
                boolean answeredAny = false;
                for (Map<String, Object> qRow : qRows) {
                    if ("NEEDS_USER_INPUT".equals(qRow.get("status")) || !Boolean.TRUE.equals(qRow.get("humanConfirmed"))) {
                        String qText = String.valueOf(qRow.get("questionText")).toLowerCase();
                        String ans = qText.contains("office") ? "London, UK"
                                : qText.contains("notice") ? "6 weeks"
                                : "Yes";
                        HttpResponse<String> upd = candidatePut("/api/v1/application-answers/" + qRow.get("id"), Map.of(
                                "status", "ANSWERED", "answerText", ans, "confirmForAutofill", true));
                        assertThat(upd.statusCode()).as("mpa answer round %d body=%s", round, upd.body()).isEqualTo(200);
                        answeredAny = true;
                    }
                }
                if (!answeredAny) break;
                assertThat(mpa.diagnostics().get("acceptedSubmissions")).isEqualTo(0);
                HttpResponse<String> resumeRes = candidatePost("/api/v1/automation/plans/" + planId + "/resume", Map.of());
                assertThat(resumeRes.statusCode()).as("mpa resume round %d body=%s", round, resumeRes.body()).isEqualTo(200);
                awaitPlanStatus(planId, "AWAITING_APPROVAL", Duration.ofSeconds(35));
            }
            assertThat(submitApproved(planId)).isFalse();
            assertThat(mpa.diagnostics().get("acceptedSubmissions")).isEqualTo(0);

            HttpResponse<String> approveRes = candidatePost("/api/v1/automation/plans/" + planId + "/approve-submit", Map.of());
            assertThat(approveRes.statusCode()).as("mpa approve body=%s", approveRes.body()).isEqualTo(200);
            HttpResponse<String> prepareRes = candidatePost("/api/v1/automation/plans/" + planId + "/prepare-submit", Map.of());
            assertThat(prepareRes.statusCode()).as("mpa prepare body=%s", prepareRes.body()).isEqualTo(200);

            awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(45));
            worker.destroyForcibly();

            assertThat(fenceCount(planId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from submission_evidence where application_id = ?",
                    Integer.class, app.appId())).isEqualTo(1);

            Map<?, ?> track = json.readValue(candidateGet("/api/v1/applications/" + app.appId() + "/track").body(), Map.class);
            assertThat(track.get("status")).isEqualTo("APPLIED");
            assertThat(track.get("basis")).isEqualTo("UNVERIFIED");
            assertThat(((Map<?, ?>) track.get("submission")).get("verificationLevel")).isEqualTo("BROWSER_OBSERVED");
            assertThat(candidateGet("/api/v1/applications/" + app.appId() + "/receipt").statusCode()).isEqualTo(200);

            // Verify exact employer-received fields & uploaded document SHA-256 digests
            Map<String, Object> diag = mpa.diagnostics();
            assertThat(diag.get("acceptedSubmissions")).isEqualTo(1);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> submissions = (List<Map<String, Object>>) diag.get("submissions");
            assertThat(submissions).hasSize(1);
            @SuppressWarnings("unchecked")
            Map<String, Object> fields = (Map<String, Object>) submissions.get(0).get("fields");
            assertThat(fields.get("first_name")).isEqualTo("Ada");
            assertThat(fields.get("last_name")).isEqualTo("Lovelace");
            assertThat(fields.get("email")).isEqualTo("dev@example.local");
            assertThat(fields.get("office_location")).isEqualTo("London, UK");
            assertThat(fields.get("work_auth")).isEqualTo("Yes");
            assertThat(fields.get("notice_period")).isEqualTo("6 weeks");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> files = (List<Map<String, Object>>) submissions.get(0).get("files");
            assertThat(files).extracting(f -> f.get("field") + ":" + f.get("sha256"))
                    .containsExactlyInAnyOrder("resume_file:" + app.cvSha(), "cover_letter_file:" + letter.sha256());

            // Duplicate-submit protection: a second plan for the same application is blocked at the pre-submit fence
            assertDuplicatePreSubmitFenceBlocked(planId, app.appId(), targetUrl);
        }
    }

    /**
     * Cross-process backend + PostgreSQL + real Node worker + real Chromium test for a React-style
     * application with custom ARIA {@code role="radiogroup"}, {@code role="checkbox"}, body-portal
     * {@code role="combobox"}, and async typeahead widgets.
     */
    @Test
    void reactCustomControls_ariaWidgets_crossProcess_lifecycle_pauseResume_fence_and_employerVerification() throws Exception {
        HttpResponse<String> disableStanding = candidatePut("/api/v1/approval-rules", Map.of(
                "autoApproveEnabled", true,
                "minScore", 80,
                "standingAutoSubmitEnabled", false,
                "dailySubmitCap", 5
        ));
        assertThat(disableStanding.statusCode()).isEqualTo(200);

        try (FixtureProcess react = FixtureProcess.start("test/fixtures/distinct_employer_patterns.js", "--serve", "react-custom-controls")) {
            String targetUrl = react.origin + "/react/apply";
            SeededApp app = seedEligibleApplication("xproc-react", targetUrl, false);
            UUID planId = createPackage(app.appId());

            Process worker = startWorkerProcess(backendBaseUrl() + "/api/v1/automation/plans/claim-next");
            awaitPlanStatus(planId, "AWAITING_APPROVAL", Duration.ofSeconds(30));
            awaitCondition(() -> {
                Integer q = jdbc.queryForObject(
                        "select count(*) from application_answers where application_id = ? and status = 'NEEDS_USER_INPUT'",
                        Integer.class, app.appId());
                return q != null && q >= 2;
            }, Duration.ofSeconds(10), "NEEDS_USER_INPUT answers for React combobox + typeahead");
            assertThat(react.diagnostics().get("acceptedSubmissions")).isEqualTo(0);

            HttpResponse<String> qListRes = candidateGet("/api/v1/application-answers/job/" + app.jobId());
            assertThat(qListRes.statusCode()).isEqualTo(200);
            List<Map<String, Object>> qRows = json.readValue(qListRes.body(),
                    json.getTypeFactory().constructCollectionType(List.class, Map.class));
            for (Map<String, Object> qRow : qRows) {
                if ("NEEDS_USER_INPUT".equals(qRow.get("status")) || !Boolean.TRUE.equals(qRow.get("humanConfirmed"))) {
                    String qText = String.valueOf(qRow.get("questionText")).toLowerCase();
                    String ans = qText.contains("arrangement") ? "Hybrid"
                            : qText.contains("language") ? "Java"
                            : "Yes";
                    HttpResponse<String> upd = candidatePut("/api/v1/application-answers/" + qRow.get("id"), Map.of(
                            "status", "ANSWERED", "answerText", ans, "confirmForAutofill", true));
                    assertThat(upd.statusCode()).as("react answer body=%s", upd.body()).isEqualTo(200);
                }
            }
            HttpResponse<String> resumeRes = candidatePost("/api/v1/automation/plans/" + planId + "/resume", Map.of());
            assertThat(resumeRes.statusCode()).as("react resume body=%s", resumeRes.body()).isEqualTo(200);
            awaitPlanStatus(planId, "AWAITING_APPROVAL", Duration.ofSeconds(35));
            assertThat(submitApproved(planId)).isFalse();
            assertThat(react.diagnostics().get("acceptedSubmissions")).isEqualTo(0);

            HttpResponse<String> approveRes = candidatePost("/api/v1/automation/plans/" + planId + "/approve-submit", Map.of());
            assertThat(approveRes.statusCode()).as("react approve body=%s", approveRes.body()).isEqualTo(200);
            HttpResponse<String> prepareRes = candidatePost("/api/v1/automation/plans/" + planId + "/prepare-submit", Map.of());
            assertThat(prepareRes.statusCode()).as("react prepare body=%s", prepareRes.body()).isEqualTo(200);

            awaitPlanStatus(planId, "SUBMITTED", Duration.ofSeconds(45));
            worker.destroyForcibly();

            assertThat(fenceCount(planId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from submission_evidence where application_id = ?",
                    Integer.class, app.appId())).isEqualTo(1);

            Map<?, ?> track = json.readValue(candidateGet("/api/v1/applications/" + app.appId() + "/track").body(), Map.class);
            assertThat(track.get("status")).isEqualTo("APPLIED");
            assertThat(track.get("basis")).isEqualTo("UNVERIFIED");
            assertThat(((Map<?, ?>) track.get("submission")).get("verificationLevel")).isEqualTo("BROWSER_OBSERVED");
            assertThat(candidateGet("/api/v1/applications/" + app.appId() + "/receipt").statusCode()).isEqualTo(200);

            Map<String, Object> diag = react.diagnostics();
            assertThat(diag.get("acceptedSubmissions")).isEqualTo(1);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> submissions = (List<Map<String, Object>>) diag.get("submissions");
            assertThat(submissions).hasSize(1);
            @SuppressWarnings("unchecked")
            Map<String, Object> fields = (Map<String, Object>) submissions.get(0).get("fields");
            assertThat(fields.get("firstName")).isEqualTo("Ada");
            assertThat(fields.get("lastName")).isEqualTo("Lovelace");
            assertThat(fields.get("email")).isEqualTo("dev@example.local");
            assertThat(fields.get("workAuth")).isEqualTo("Yes");
            assertThat(fields.get("arrangement")).isEqualTo("Hybrid");
            assertThat(fields.get("language")).isEqualTo("Java");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> files = (List<Map<String, Object>>) submissions.get(0).get("files");
            assertThat(files).extracting(f -> f.get("field") + ":" + f.get("sha256"))
                    .containsExactly("cv:" + app.cvSha());

            assertDuplicatePreSubmitFenceBlocked(planId, app.appId(), targetUrl);
        }
    }

    private void assertDuplicatePreSubmitFenceBlocked(UUID existingPlanId, UUID appId, String targetUrl) throws Exception {
        UUID secondPlanId = UuidV7.generate();
        Map<String, Object> dupPlanJson = json.readValue(
                jdbc.queryForObject("select plan::text from automation_plans where id = ?", String.class, existingPlanId), Map.class);
        jdbc.update("""
                insert into automation_plans (id, application_id, profile_id, target_url, status, plan, submit_approved, idempotency_key, created_at, updated_at)
                values (?, ?, ?, ?, 'RUNNING', ?::jsonb, true, ?, now(), now())
                """, secondPlanId, appId, devProfileId, targetUrl,
                json.writeValueAsString(dupPlanJson), "dup-plan-" + secondPlanId);
        HttpResponse<String> dupFence = workerPost("/api/v1/automation/plans/" + secondPlanId + "/steps", Map.of(
                "index", 99,
                "stepId", "pre-submit-attempting",
                "status", "RUNNING",
                "result", Map.of(
                        "phase", "PRE_SUBMIT_ATTEMPTING",
                        "atsPlatform", "UNIVERSAL",
                        "stepType", "UNIVERSAL_SUBMIT_CLICK",
                        "currentUrl", targetUrl)));
        assertThat(dupFence.statusCode()).isEqualTo(409);
        assertThat(dupFence.body()).containsAnyOf("APPLICATION_ALREADY_SUBMITTED", "APPLICATION_NOT_ELIGIBLE");
        assertThat(fenceCount(secondPlanId)).isZero();
        retirePlan(secondPlanId);
    }

    private HttpRequest buildJsonPost(CookieManager cm, String path, Map<String, Object> body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(backendBaseUrl() + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        for (HttpCookie c : cm.getCookieStore().getCookies()) {
            if ("XSRF-TOKEN".equals(c.getName())) {
                b.header("X-XSRF-TOKEN", c.getValue());
                break;
            }
        }
        return b.build();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private record SeededApp(UUID jobId, UUID appId, UUID cvVersionId, String cvSha) {}

    private SeededApp seedEligibleApplication(String tag, String applyUrl, boolean preConfirmNotice) throws Exception {
        UUID jobId = UUID.randomUUID();
        jdbc.update("""
                insert into jobs (
                    id, source_id, external_id, dedup_key, company_name_raw, title,
                    location_raw, city, country, remote_type, employment_type, experience_level,
                    salary_min, salary_max, salary_currency, salary_period, description_text, skills_extracted,
                    status, last_seen_at, content_hash, application_url
                ) values (
                    ?, ?, ?, ?, 'XProc Acme', 'Software Engineer',
                    'London, United Kingdom', 'London', 'United Kingdom', 'HYBRID', 'FULL_TIME', 'MID',
                    75000, 95000, 'GBP', 'YEAR', 'Senior backend role.', '{Java}'::text[],
                    'SCORED', now(), ?, ?
                )
                """, jobId, GENERIC_SOURCE, tag, "dedup-" + tag, "hash-" + tag, applyUrl);

        jdbc.update("""
                insert into job_matches (profile_id, job_id, score, recommendation, breakdown, scored_at)
                values (?, ?, 92, 'APPLY', '{}'::jsonb, now())
                on conflict (profile_id, job_id) do update set score = 92, recommendation = 'APPLY', scored_at = now()
                """, devProfileId, jobId);

        jdbc.update("""
                insert into application_decisions (id, profile_id, job_id, match_score, recommendation, application_mode, decision, reason)
                values (?, ?, ?, 92, 'APPLY', 'CONTROLLED_AUTO', 'AUTO_APPLY', 'Standing eligible')
                on conflict (profile_id, job_id) do update set decision = 'AUTO_APPLY', match_score = 92, updated_at = now()
                """, UUID.randomUUID(), devProfileId, jobId);

        UUID appId = UUID.randomUUID();
        jdbc.update("""
                insert into applications (id, job_id, profile_id, mode, identity_key, status)
                values (?, ?, ?, 'CONTROLLED_AUTO', ?, 'READY_TO_APPLY')
                """, appId, jobId, devProfileId, "identity-" + appId);

        byte[] pdf = ("%PDF-1.4\n% " + tag + "\n%%EOF\n").getBytes(StandardCharsets.UTF_8);
        String pdfSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pdf));
        UUID fileId = UuidV7.generate();
        UUID cvId = UuidV7.generate();
        jdbc.update("insert into files(id, object_key, sha256, content_type, byte_size, purpose, content) values(?,?,?,?,?,?,?)",
                fileId, "cv/" + cvId + ".pdf", pdfSha, "application/pdf", (long) pdf.length, "TAILORED_CV", pdf);
        jdbc.update("""
                insert into cv_versions (id, job_id, application_id, profile_id, kind, title, body_markdown,
                                         claims_validation, approved, profile_revision, profile_snapshot_hash,
                                         content_sha256, immutable, pdf_file_id, created_at)
                values (?, ?, ?, ?, 'TAILORED', 'Tailored CV', 'CV text', '{}', false, 1, 'snap', ?, true, ?, now())
                """, cvId, jobId, appId, devProfileId, pdfSha, fileId);
        jdbc.update("update applications set cv_version_id = ? where id = ?", cvId, appId);
        jdbc.update("""
                insert into resume_ats_analyses (id, profile_id, job_id, application_id, input_hash, role, domain,
                    required_skills, preferred_skills, normalized_skills, verified_evidence, gaps, ats_report,
                    cv_version_id, profile_revision, profile_snapshot_hash)
                values (?, ?, ?, ?, ?, 'Software Engineer', 'Tech', '[]'::jsonb, '[]'::jsonb, '{}'::jsonb,
                        '[]'::jsonb, '[]'::jsonb, ?::jsonb, ?, 1, 'snap')
                """, UuidV7.generate(), devProfileId, jobId, appId, "hash-" + cvId,
                json.writeValueAsString(Map.of("validation", Map.of(
                        "passed", true, "validator_version", DocumentFactValidator.VERSION))), cvId);
        jdbc.update("""
                insert into cv_version_reviews (cv_version_id, profile_id, approved, decided_by, content_sha256)
                values (?, ?, true, 'owner', ?)
                on conflict (cv_version_id) do nothing
                """, cvId, devProfileId, pdfSha);

        insertConfirmedAnswer(appId, jobId, "Are you legally authorized to work in the United Kingdom?", "Yes");
        if (preConfirmNotice) {
            insertConfirmedAnswer(appId, jobId, "What is your current notice period?", "4 weeks");
        }
        return new SeededApp(jobId, appId, cvId, pdfSha);
    }

    private void insertConfirmedAnswer(UUID appId, UUID jobId, String qText, String answerText) throws Exception {
        jdbc.update("""
                insert into application_answers (id, profile_id, job_id, application_id, question_text, question_type,
                                                 answer_text, confidence, status, validation_notes, human_confirmed,
                                                 answer_origin, created_at, updated_at)
                values (?, ?, ?, ?, ?, 'STRUCTURED_FIELD', ?, 1.0, 'ANSWERED', ?::jsonb, true, 'CANDIDATE_CONFIRMED', now(), now())
                """, UuidV7.generate(), devProfileId, jobId, appId, qText, answerText,
                json.writeValueAsString(Map.of("reusable", false)));
    }

    private UUID createPackage(UUID appId) throws Exception {
        HttpResponse<String> res = candidatePost("/api/v1/apply/applications/" + appId + "/package", Map.of());
        assertThat(res.statusCode()).as("create package body=%s", res.body()).isEqualTo(200);
        return UUID.fromString(String.valueOf(json.readValue(res.body(), Map.class).get("planId")));
    }

    private void promoteToStandingPass2(UUID planId, SeededApp app, String targetUrl) throws Exception {
        assertThat(planRepository.claim(planId)).isTrue();
        HttpResponse<String> pass1Complete = workerPost("/api/v1/automation/plans/" + planId + "/complete", Map.of(
                "outcome", "HUMAN_REQUIRED",
                "detail", "Pass 1 ready",
                "result", List.of(Map.of(
                        "type", "UNIVERSAL_OUTCOME",
                        "planType", "UNIVERSAL",
                        "filled", List.of("First Name", "Last Name", "Email"),
                        "requiredGaps", List.of(),
                        "currentUrl", targetUrl))));
        assertThat(pass1Complete.statusCode()).isEqualTo(204);
        assertThat(jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId))
                .isEqualTo("PREPARED");
        assertThat(submitApproved(planId)).isTrue();
    }

    private Process startWorkerProcess(String pollUrl) throws IOException {
        Path tmp = Files.createTempDirectory("xproc-worker-");
        tempDirs.add(tmp);
        return startWorkerProcessWithState(pollUrl, tmp.resolve("worker-state.json"));
    }

    private Process startWorkerProcessWithState(String pollUrl, Path statePath) throws IOException {
        Path workerDir = resolveWorkerDir();
        Path artifactDir = statePath.getParent().resolve("artifacts");
        Files.createDirectories(artifactDir);
        URI pollUri = URI.create(pollUrl);
        String apiRoot = pollUri.getScheme() + "://" + pollUri.getAuthority() + "/api/v1/automation";

        ProcessBuilder pb = new ProcessBuilder("node", "src/worker.js");
        pb.directory(workerDir.toFile());
        Map<String, String> env = pb.environment();
        env.put("WORKER_POLL_URL", pollUrl);
        env.put("WORKER_COMPLETE_URL", apiRoot + "/plans/{id}/complete");
        env.put("WORKER_HEARTBEAT_URL", apiRoot + "/plans/{id}/heartbeat");
        env.put("WORKER_EVENT_URL", apiRoot + "/events");
        env.put("WORKER_EVENT_TOKEN", WORKER_TOKEN);
        env.put("WORKER_POLL_INTERVAL_MS", "120");
        env.put("WORKER_STATE_PATH", statePath.toAbsolutePath().toString());
        env.put("WORKER_ARTIFACT_DIR", artifactDir.toAbsolutePath().toString());
        env.put("ROBIN_WORKER_SESSION_KEY", SESSION_KEY_B64);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        spawnedWorkers.add(p);
        // Drain stdout asynchronously so OS pipe never blocks worker
        Thread.ofVirtual().start(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                while (br.readLine() != null) { /* drain */ }
            } catch (IOException ignored) {}
        });
        return p;
    }

    private static Path resolveWorkerDir() {
        Path p1 = Path.of("../worker").toAbsolutePath().normalize();
        if (Files.isDirectory(p1)) return p1;
        Path p2 = Path.of("worker").toAbsolutePath().normalize();
        if (Files.isDirectory(p2)) return p2;
        throw new IllegalStateException("Cannot resolve worker directory from " + Path.of("").toAbsolutePath());
    }

    private String backendBaseUrl() {
        return "http://127.0.0.1:" + serverPort;
    }

    private void loginAsCandidate() throws Exception {
        candidateHttp.send(
                HttpRequest.newBuilder(URI.create(backendBaseUrl() + "/api/v1/profile")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> loginRes = candidatePost("/api/v1/auth/login", Map.of(
                "email", "dev@example.local", "password", "DevPassword123!"));
        assertThat(loginRes.statusCode()).isEqualTo(200);
        // Materialize fresh authenticated XSRF cookie
        candidateGet("/api/v1/profile");
    }

    private HttpResponse<String> candidateGet(String path) throws Exception {
        return candidateHttp.send(
                HttpRequest.newBuilder(URI.create(backendBaseUrl() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> candidatePost(String path, Map<String, Object> body) throws Exception {
        return candidateMutate("POST", path, body);
    }

    private HttpResponse<String> candidatePut(String path, Map<String, Object> body) throws Exception {
        return candidateMutate("PUT", path, body);
    }

    private HttpResponse<String> candidateMutate(String method, String path, Map<String, Object> body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(backendBaseUrl() + path))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        String xsrf = xsrfToken();
        if (xsrf != null) {
            b.header("X-XSRF-TOKEN", xsrf);
        }
        return candidateHttp.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String xsrfToken() {
        for (HttpCookie c : cookieManager.getCookieStore().getCookies()) {
            if ("XSRF-TOKEN".equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }

    private HttpResponse<String> workerPost(String path, Map<String, Object> body) throws Exception {
        return workerHttp.send(
                HttpRequest.newBuilder(URI.create(backendBaseUrl() + path))
                        .header("Authorization", "Bearer " + WORKER_TOKEN)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private boolean submitApproved(UUID planId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select submit_approved from automation_plans where id = ?", Boolean.class, planId));
    }

    private int fenceCount(UUID planId) {
        Integer n = jdbc.queryForObject("""
                select count(*) from automation_steps
                where plan_id = ? and (step_key = 'pre-submit-attempting' or coalesce(result->>'phase', '') = 'PRE_SUBMIT_ATTEMPTING')
                """, Integer.class, planId);
        return n == null ? 0 : n;
    }

    private void retirePlan(UUID planId) {
        jdbc.update("update automation_plans set status = 'FAILED', submit_approved = false where id = ?", planId);
    }

    private void awaitPlanStatus(UUID planId, String expectedStatus, Duration timeout) throws Exception {
        try {
            awaitCondition(() -> {
                String st = jdbc.queryForObject("select status from automation_plans where id = ?", String.class, planId);
                return expectedStatus.equals(st);
            }, timeout, "plan " + planId + " to reach " + expectedStatus);
        } catch (AssertionError timedOut) {
            // Say where the plan actually stopped, so a timeout is diagnosable without the worker's own output.
            Map<String, Object> row = jdbc.queryForMap("select status, submit_approved, coalesce(result::text, '') as result from automation_plans where id = ?", planId);
            List<String> audit = jdbc.queryForList("""
                    select action || coalesce(' ' || after_state::text, '') from audit_logs
                    where entity_id = ? order by created_at desc limit 6
                    """, String.class, planId);
            String result = String.valueOf(row.get("result"));
            throw new AssertionError(timedOut.getMessage() + " — actual status=" + row.get("status")
                    + " submitApproved=" + row.get("submit_approved")
                    + " result=" + (result.length() > 1500 ? result.substring(0, 1500) + "…" : result)
                    + " recentAudit=" + audit);
        }
    }

    private void awaitCondition(Callable<Boolean> check, Duration timeout, String desc) throws Exception {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (Boolean.TRUE.equals(check.call())) return;
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for " + desc);
    }

    // ── Controlled Node Fixture Process Handle ───────────────────────────────

    private static final class FixtureProcess implements AutoCloseable {
        final Process process;
        final String origin;
        private final HttpClient http = HttpClient.newHttpClient();
        private final ObjectMapper json = new ObjectMapper();

        private FixtureProcess(Process process, String origin) {
            this.process = process;
            this.origin = origin;
        }

        static FixtureProcess start() throws Exception {
            return start("test/fixtures/cross_process_fixture_server.mjs");
        }

        static FixtureProcess start(String... scriptAndArgs) throws Exception {
            Path workerDir = resolveWorkerDir();
            List<String> cmd = new ArrayList<>();
            cmd.add("node");
            cmd.addAll(List.of(scriptAndArgs));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(workerDir.toFile());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String origin = null;
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline) {
                String line = reader.readLine();
                if (line == null) break;
                if (line.startsWith("READY ")) {
                    origin = line.substring("READY ".length()).trim();
                    break;
                }
            }
            if (origin == null) {
                p.destroyForcibly();
                throw new IllegalStateException("Fixture server did not emit READY origin");
            }
            Thread.ofVirtual().start(() -> {
                try { while (reader.readLine() != null) {} } catch (IOException ignored) {}
            });
            return new FixtureProcess(p, origin);
        }

        void configure(Map<String, Object> cfg) throws Exception {
            http.send(HttpRequest.newBuilder(URI.create(origin + "/__test/config"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(cfg)))
                    .build(), HttpResponse.BodyHandlers.ofString());
        }

        void reset() throws Exception {
            http.send(HttpRequest.newBuilder(URI.create(origin + "/__test/reset"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> diagnostics() throws Exception {
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(origin + "/__test/diagnostics"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            return json.readValue(res.body(), Map.class);
        }

        /** Stage 3I Phase 9.1: every file the employer page received (with bytes) and each accepted submission's uploads. */
        @SuppressWarnings("unchecked")
        Map<String, Object> uploads() throws Exception {
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(origin + "/__test/uploads"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            return json.readValue(res.body(), Map.class);
        }

        @Override
        public void close() {
            process.destroyForcibly();
            try { process.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        }
    }

    // ── Deterministic HTTP Intercept Proxy for Process Crash / Network Drop ──

    private static final class ProxyServer implements AutoCloseable {
        enum Type { FORWARD, DROP }
        record Action(Type type) {
            static Action forward() { return new Action(Type.FORWARD); }
            static Action dropConnection() { return new Action(Type.DROP); }
        }
        record RequestInfo(String method, String path, String body) {}
        @FunctionalInterface
        interface Interceptor { Action intercept(RequestInfo req) throws Exception; }

        private final com.sun.net.httpserver.HttpServer server;
        private final HttpClient upstream = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        private ProxyServer(com.sun.net.httpserver.HttpServer server) {
            this.server = server;
        }

        static ProxyServer start(int targetPort, Interceptor interceptor) throws Exception {
            var s = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ProxyServer ps = new ProxyServer(s);
            s.createContext("/", ex -> {
                byte[] reqBytes = ex.getRequestBody().readAllBytes();
                String body = new String(reqBytes, StandardCharsets.UTF_8);
                String path = ex.getRequestURI().getRawPath();
                String query = ex.getRequestURI().getRawQuery();
                String fullPath = query != null ? path + "?" + query : path;
                try {
                    Action action = interceptor.intercept(new RequestInfo(ex.getRequestMethod(), path, body));
                    if (action.type() == Type.DROP) {
                        ex.close();
                        return;
                    }
                    URI targetUri = URI.create("http://127.0.0.1:" + targetPort + fullPath);
                    HttpRequest.Builder rb = HttpRequest.newBuilder(targetUri)
                            .method(ex.getRequestMethod(), reqBytes.length > 0
                                    ? HttpRequest.BodyPublishers.ofByteArray(reqBytes)
                                    : HttpRequest.BodyPublishers.noBody());
                    ex.getRequestHeaders().forEach((k, vals) -> {
                        if (!"host".equalsIgnoreCase(k) && !"content-length".equalsIgnoreCase(k) && !"connection".equalsIgnoreCase(k)) {
                            for (String v : vals) rb.header(k, v);
                        }
                    });
                    HttpResponse<byte[]> upRes = ps.upstream.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
                    upRes.headers().map().forEach((k, vals) -> {
                        if (!"transfer-encoding".equalsIgnoreCase(k)
                                && !"content-length".equalsIgnoreCase(k)
                                && !k.startsWith(":")) {
                            ex.getResponseHeaders().put(k, vals);
                        }
                    });
                    byte[] respBytes = upRes.body();
                    ex.sendResponseHeaders(upRes.statusCode(), upRes.statusCode() == 204 ? -1 : respBytes.length);
                    if (upRes.statusCode() != 204 && respBytes.length > 0) {
                        try (OutputStream os = ex.getResponseBody()) {
                            os.write(respBytes);
                        }
                    }
                } catch (Exception e) {
                    ex.close();
                } finally {
                    ex.close();
                }
            });
            s.setExecutor(Executors.newCachedThreadPool());
            s.start();
            return ps;
        }

        int port() { return server.getAddress().getPort(); }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
