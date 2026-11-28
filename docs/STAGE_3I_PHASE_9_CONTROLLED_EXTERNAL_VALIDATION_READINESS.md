# Stage 3I Phase 9 — Controlled External Validation Readiness: Authorisation Gate & Blocker Closure

**Date:** 2026-11-28 · **Branch:** `integration/wave-3` · **PR #21:** OPEN · DRAFT · unmerged (base `master`)

> **This is a readiness assessment, not external validation.** No external host was contacted, nothing was deployed, no
> account was created, no email was sent and no application was submitted (§10). Local fixtures and PostgreSQL
> Testcontainers runs are not evidence about any real employer portal.

---

## 1. Verified starting point

| Check | Evidence (observed this phase) |
|---|---|
| Worktree branch | `integration/wave-3`, working tree clean before any edit |
| Starting HEAD | `45b4167659ad4e9f97fedce05158bcc2db9e8ace` (Stage 3I Phase 8 docs commit) |
| `origin/integration/wave-3` | `45b4167…`, identical (0 ahead / 0 behind) |
| `origin/master` | `a45888d63bd2a893c7373ed44a6d17b930682a36` (untouched; wave-3 is 61 commits ahead, 0 behind) |
| Upstream tracking | the worktree branch tracks `origin/master`, not `origin/integration/wave-3`; every push in this phase names `HEAD:integration/wave-3` explicitly, so `master` cannot be written by accident |
| CI on the starting HEAD | run `46161225900`: backend, worker, frontend, cloudflare-email-worker all **success** |
| CI on Phase 6's final commit `ab854de` | run `46046248127`: all four **success** (its watch had been interrupted, so this is recorded here) |
| Migrations | `V001`–`V073`; none added or changed in this phase |
| Final implementation commit | `120c70f08cef98211ad6fd819cb0c953b5626326` (CI 4/4 success, §11) |

Read before editing: Stage 3G, Stage 3F, Stage 3I Phase 8 reports, the gap register, the fixture RUNBOOK, and the actual code
of the staging harness (`staging/harness/*`), the fixture package (`staging/universal-employer-fixture/src/*`), the worker
egress proxy (`worker/src/egress_proxy.js`), `AddressGuard`/`SafeHttpClient`, the receipt policies
(`ReceiptVerificationPolicy`, `SandboxRegistrationPolicy`, `JdbcReceiptTrustStore`) and the discovery fetchers.

## 2. PR #21

`gh pr view 21`: `state: OPEN`, `isDraft: true`, `mergedAt: null`, head `integration/wave-3`, base `master`. Not merged,
not marked ready, not modified other than by the pushed commits on its head branch.

---

## 3. Authorisation and provisioning checklist

Inspected by **name and presence only**; no value of any secret, token, credential, cookie, OTP or database URL was read
or printed. Sources: the environment of this machine (`compgen -e`, explicit presence checks), tracked and untracked files
in the repository, the project directory, GitHub environments/secret names/variable names for the repository, and the
CI workflow.

| # | Required item | Found | Evidence |
|---:|---|---|---|
| 1 | Written operator permission | **No** | no authorisation record anywhere: only `staging/harness/authorisation.example.json` (a failing template); `ROBIN_STAGE3G_AUTHORISATION` unset |
| 2 | Operator-owned HTTPS staging hostname | **No** | no record; `FIXTURE_HOSTNAME` unset; no fixture `wrangler.toml` (only the template); `wrangler` not installed |
| 3 | Exact hostname + permitted path prefix | **No** | `APP_SANDBOX_ALLOWED_DOMAINS` / `APP_SANDBOX_ALLOWED_PATH_PREFIXES` unset |
| 4 | Written non-production + synthetic-only confirmation | **No** | no record |
| 5 | Named operator + approved test window | **No** | no record |
| 6 | Synthetic candidate + synthetic documents | **No** | none designated for external use |
| 7 | Host-scoped test portal account | **No** | no record; nothing stored for any fixture host |
| 8 | Dedicated staging mailbox (if scenarios need it) | **No** | none; the only Cloudflare worker is the production email router (`cloudflare-email-worker/wrangler.toml`, `TRUSTED_AUTHSERV_IDS = ""`, fail-closed) |
| 9 | Staging backend, worker, isolated database | **No** | `ROBIN_ENVIRONMENT`, `SPRING_DATASOURCE_URL` unset; GitHub environments are only `Preview` and `Production`; no staging job in `.github/workflows/ci.yml` |
| 10 | Secret provisioning + production-secret separation | **No** | `APP_SECRETS_KEY`, `WORKER_EVENT_TOKEN`, `ROBIN_WORKER_SESSION_KEY`, `TRUSTED_AUTHSERV_IDS` unset; no production-fingerprint deny-list exists |
| 11 | Host-level egress restrictions | **No** | `worker/Dockerfile` (Playwright base, `USER pwuser`) and `infra/docker-compose*.yml` define no egress policy |
| 12 | Teardown procedure + retention deadline | **No** (procedure documented, not instantiated) | RUNBOOK §5 describes it; no record binds it to a window or deadline |

The only staging-like name present is `USE_STAGING_OAUTH`, which is unrelated to a test portal and is not authorisation.
No Cloudflare, Render or Vercel credential name is set.

**The harness still fails closed** (run this phase, nothing contacted):
`node staging/harness/run.mjs --commit <HEAD>` → exit **2**, `AUTHORISATION_RECORD_ABSENT`, **15 / 15** external
scenarios `BLOCKED`. With the committed template record → exit **2**, every placeholder refused (see §6.1).

## 4. Verdict

**External validation: NO-GO — BLOCKED (authorisation and provisioning absent).** None of the twelve items exists. No
external hostname was contacted, no infrastructure was deployed, no DNS was published, no account was created and no
external scenario was run. No placeholder was treated as valid, and no gate was weakened to make the harness pass.

---

## 5. Carried-forward gaps — evidence-based dispositions

### 5.1 Staging scenario driver and synthetic job/application seeding contract — **OPEN · after authorisation · one decision required**

- **Exists:** `staging/harness/run.mjs` accepts a `driver` but none exists; with valid gates and no driver it exits 3
  (`STAGING_DRIVER_NOT_AVAILABLE`), all 15 scenarios BLOCKED (tested). `scenarios.js` maps the 15-row matrix to fixture slugs.
- **Correction to Stage 3G:** the 3G report says "Robin has no job-creation API". That is inaccurate. `POST /api/v1/discovery/ingest`
  (`DiscoveryController.ingestJob` → `JobDiscoveryService.ingestJob`, fields include `applicationUrl`/`canonicalUrl`) creates a
  job, restricted to `OPERATOR`/`ADMIN` (`SecurityConfig` lines 217–224). It needs an existing `job_sources` row, and **no API
  creates a source for an arbitrary host**: `/api/v1/sources/**` (operator-only) has list/get/patch/run/health-check only, and
  `POST /api/v1/jobs/import-url` accepts supported boards only. Candidate-side steps already exist
  (`/jobs/{id}/apply`, PREP, `/apply/applications/{id}/package`, `approve-submit`, `prepare-submit`).
- **Proven:** the gates in front of the driver (tested); the application/PREP/apply APIs (backend ITs, cross-process E2E).
- **Unproven:** any driver; any seeding against a staging backend.
- **Decision required (D1):** how the fixture's `job_sources` row is registered on staging: (a) an operator-run SQL insert
  recorded in the authorisation record, or (b) a new operator-only source-registration endpoint. No endpoint was invented.
- **Security:** the driver must address only `checkAuthorisedTarget` hosts and run inside the window; seeding must use the
  operator role, never a candidate session.
- **Without authorisation:** the driver must not be implemented or executed (brief); it can be designed once D1 is decided.

### 5.2 UNIVERSAL verified receipt for an operator-owned sandbox — **OPEN · design decision required**

- **Exists:** `ReceiptVerificationPolicy.ALLOWED_ATS_PLATFORMS` = GREENHOUSE, WORKDAY, ASHBY, LEVER, ZOHO_RECRUIT (no
  UNIVERSAL → `UNSUPPORTED_ATS_PLATFORM`); `SandboxRegistrationPolicy.normalizePlatform` accepts **GREENHOUSE only**;
  `JdbcReceiptTrustStore.STRICT_APPROVAL_SQL` already accepts `UNIVERSAL_SUBMIT_APPROVED` and standing approvals; Universal
  submissions reach `BROWSER_OBSERVED` (v2 evidence) and `EMPLOYER_EMAIL_VERIFIED` only through authenticated mail.
- **Proven:** Universal receipts are never promoted (Phase 6/8 ITs: `ReceiptReconciliationIT` 14, `CrossProcessAutonomousApplyE2EIT`).
- **Unproven:** any sandbox-verified UNIVERSAL path.
- **Findings for the design:** no schema change is needed (`candidate_sandbox_registrations.ats_platform` is unconstrained
  text in V069/V070); the fixture's receipt ids (`FIX-0001-ABCD`) are not caught by `MOCK_PREFIXES` (`FIXTURE-`, `TEST-`, …).
- **Proposal (not implemented):** allow UNIVERSAL sandbox registration only for hosts in `app.sandbox.allowed-domains` +
  path prefixes; a fixture receipt may only ever yield `SANDBOX_VERIFIED`, bound to that registration, never an
  employer-verified level; keep `ALLOWED_ATS_PLATFORMS` unchanged for non-sandbox hosts.
- **Decision required (D2):** whether a synthetic operator fixture may produce `SANDBOX_VERIFIED` at all, and under which
  registration rules. Receipt trust policy was **not** changed.

### 5.3 Host-level worker egress enforcement — **OPEN · operator/deployment**

- **Exists:** `worker/src/egress_proxy.js`, an in-process loopback proxy for all Chromium and Playwright traffic. It
  canonicalises hosts, allows port 443 only, resolves names itself, refuses non-public answers and pins the socket.
  `staging_config.js` always warns `IN_PROCESS_EGRESS_PROXY_COVERS_CHROMIUM_ONLY_NOT_OTHER_HOST_PROCESSES` and refuses
  `HTTP(S)_PROXY`/`ALL_PROXY`/`NO_PROXY`/`PLAYWRIGHT_DISABLE_…` on the worker.
- **Proven:** `worker/test/egress_security.test.js` (19, real Chromium, negative controls).
- **Unproven:** any control for other processes on the worker host. No egress policy exists in `worker/Dockerfile` or compose.
- **Prerequisite:** a deployment-level deny policy (RFC 1918, 169.254.0.0/16, `fd00:ec2::254`, loopback) on the staging
  worker, verified by an in-container probe before host-level protection is claimed.
- **Without authorisation:** not completable. It is a property of the staging host, which does not exist.

### 5.4 Backend AddressGuard connect-time DNS pinning — **CLOSED for the generic scraper in this phase; residual noted**

- **Already proven (Phase 6):** `SafeHttpClient` + `AddressGuard.checkAndResolve` pin every connection to the validated
  IPs (`SafeHttpClientTransportPinningTest`, 4 socket-level tests with a hostile JDK resolver and a positive control).
  The board adapters and `PostingLivenessService` use it.
- **New finding (fixed):** `discovery/OurOwnWebScraper`, the always-enabled **PRIMARY** URL-discovery provider, used a bare
  JDK `HttpClient` with automatic redirects and **no** `AddressGuard`. It fetched the source URL and also links taken from
  the fetched content (sitemap `<loc>`, `rel=next`, any link containing "job"/"career"), with no scheme, host or address
  check. A hostile careers page or sitemap could therefore make the backend fetch loopback, private or metadata addresses,
  and a "job-like" response would be ingested as a job description. See §6.2.
- **Residual (inspected, lower risk):**
  - `GreenhouseProvider` and `AshbyProvider` are not Spring beans; they fetch URLs built from validated board tokens on
    fixed hosts (`boards-api.greenhouse.io`, `api.ashbyhq.com`).
  - `GreenhouseAdapter` and `AtsAdapters` restrict to fixed ATS hosts over HTTPS/443.
  - `Crawl4AiProvider`, `ScraplingProvider` and the configured secondaries post the URL to an operator-configured service.
  - LLM and Gmail clients reach fixed vendor hosts.
  - None of these is pinned, but none takes an arbitrary destination. Moving them onto `SafeHttpClient` is a follow-up.

### 5.5 PDF cover-letter selection → upload end-to-end proof — **OPEN · completable locally**

- **Exists:** `CoverLetterService` immutable PDF, `cover-letter-pdf` artifact kind with checksum re-verification
  (Stage 3F); the worker refuses `.txt` against PDF-only inputs.
- **Proven:** unit level only, in `Stage3FBackendHardeningTest` (serving + tamper refusal). Every `pdf_file_id` match in
  the ITs (`CrossProcessAutonomousApplyE2EIT`, `UniversalBrowserE2EIT`, `AutomationLifecycleIT`) is a **CV** version, not a
  cover letter.
- **Unproven:** approved letter with stored PDF → package selection → worker download (SHA-256) → upload into a PDF-only
  cover-letter input → evidence upload proof.
- **Without authorisation:** completable. Extend the cross-process E2E with a seeded approved cover letter + PDF and a
  PDF-only cover-letter fixture field. Not done in this phase; it is a new scenario rather than a fix (§12).

### 5.6 `ROBIN_WORKER_SESSION_KEY` staging provisioning — **OPEN · operator; contract drift fixed**

- **Exists:** the worker's main entry calls `assertWorkerSessionKeyConfigured` (`worker.js:1204`) and **refuses to start**
  without a valid base64 32-byte key unless `ROBIN_ALLOW_EPHEMERAL_WORKER_SESSION=1` (Phase 5; `phase5_security.test.js`).
- **Defect found (fixed, §6.1):** the staging contract (`staging_config.js`) still treated an absent key as a mere warning,
  and the RUNBOOK said "Optional — leave UNSET". A configuration the contract passed would have produced a worker that never
  starts.
- **Unproven:** any provisioned staging key. Generation and rotation stay operator steps (RUNBOOK §3), never in the repository.

### 5.7 Enterprise SSO on a sibling sub-domain — **OPEN by design · decision required**

- **Exists:** `EmployerCredentialService.bindingFor` permits exact canonical hosts only: the job's application URL host and
  the RUNNING plan's target host. There is no parent or sibling matching (Stage 3F SEC-7). A login wall elsewhere becomes a
  candidate handoff.
- **Proven:** `EmployerCredentialControllerTest` binding matrix; `UniversalBrowserE2EIT` (look-alikes, sub-domain, parent refused).
- **Decision required (D3):** whether to allow named sibling SSO hosts per employer (for example an operator-approved allow-list
  entry tied to one registrable domain). Any loosening of exact-host binding is a security-boundary change and was not made.
  For the synthetic fixture, a single exact host suffices.

### 5.8 Staging acknowledgement-email path — **OPEN · after authorisation (only if scenarios need it)**

- **Exists:** managed-mail inbound with DKIM/`message.headers` trust (Stage 3I Phases 0–3, 6), but the deployed router has
  `TRUSTED_AUTHSERV_IDS = ""` (fail-closed, so no acknowledgement can become employer-verified). The fixture sends no email.
- **Proven:** `cloudflare-email-worker` 25 tests; `ReceiptReconciliationIT` C1 path with authenticated fixtures.
- **Prerequisite:** an operator-verified sending domain + a managed-mail staging address in the record (`mailbox`).
  Scenarios 1–15 do not strictly require it; it is needed only to exercise `EMPLOYER_EMAIL_VERIFIED` externally.

---

## 6. Changes made in this phase, and why they are safe

Both changes **tighten** existing controls, reuse existing infrastructure, need no migration, contact nothing external and
are covered by new regression tests that fail on the previous code.

### 6.1 Authorisation and staging-configuration gates (`staging/harness/*`)

Defects found by running the gate against its own template:

| Defect | Evidence | Fix |
|---|---|---|
| Lenient timestamps | `Date.parse("REPLACE-ISO-8601")` = year **8601**; `"approved sometime 2026"` = 2026-01-01; `"Dec 1"` = 2001-12-01. The template run reported 9 reasons and **no** `WRITTEN_APPROVAL_MISSING` / `TEARDOWN_NOT_DEFINED` | window, approval and retention timestamps must be full ISO-8601 instants with an offset |
| Impossible calendar dates (found in this phase's own security review, §7) | after the regex fix, `Date.parse("2026-02-31T00:00:00Z")` still rolled forward to 3 March, and `2025-02-29` to 1 March | the day is checked against the real month length, including leap years; impossible dates are refused, and `2024-02-29` is accepted |
| Placeholder attestations accepted | `"REPLACE"` passed as operator name/contact, approver, candidate label, CV and teardown mechanism | any `REPLACE`/`TODO`/`TBD`/`CHANGEME`/`PLACEHOLDER`/`<…>` value → `PLACEHOLDER_VALUE_PRESENT`; blank strings no longer count as present |
| Production-secret separation inert in the CLI | `run.mjs` never passed a deny-list, so `*_REUSES_A_PRODUCTION_SECRET` could not fire | deny-list required (`PRODUCTION_SECRET_DENYLIST_ABSENT` / `_INVALID`); new `--production-fingerprints <file>` (or `ROBIN_STAGE3G_PRODUCTION_FINGERPRINTS`) |
| Staging database not bound | `stagingDatabaseFingerprint` optional; when absent only presence of a URL was checked | required in the record (`STAGING_DATABASE_FINGERPRINT_MISSING`) and always compared |
| Session-key rule contradicted the worker | §5.6 | absent key → `ROBIN_WORKER_SESSION_KEY_ABSENT_WORKER_WILL_NOT_START`, unless the explicit ephemeral opt-in (then a warning); trimming as in the worker |

The RUNBOOK (§1 table, §3 environment, §4 command) is updated to match. The gate order, exit codes, evidence categories,
target policy and teardown semantics are unchanged. **Mutation check:** with the three previous harness files restored, the
updated `staging_harness` suite fails **5 / 14**; with the fix, 14 / 14.

### 6.2 Generic scraper moved onto the pinned client (`OurOwnWebScraper`, `SafeHttpClient`)

`OurOwnWebScraper` now sends every request through `SafeHttpClient`: the source URL, robots.txt, and every link taken from
fetched content. That gives:

- an `AddressGuard` check on every URL and every redirect hop: HTTPS only, default port, no IP literal, no internal name,
  every resolved address public;
- each connection pinned to the address that was validated;
- manual redirects (at most 3), the existing size cap, content-type allowlist, retries and a per-run request budget.

A refused link taken from fetched content is **skipped**, so the rest of the site is still read. A refused source URL
fails the extraction with `UNSAFE_ADDRESS` before any request, including robots.txt. The historical `HTTP_<status>` error
codes and robots semantics (404 means no restrictions; any other failure disallows) are kept. One new `Accept` constant,
`ROBOTS_TXT` (text/plain or text/html), is added for robots files.

**Behaviour change (intended, disclosed):**

- Plain-`http://` and non-443 careers URLs are no longer fetched by this provider.
- Request headers from `DiscoveryRequest` are no longer forwarded. Every caller passes `Map.of()`, so nothing relied on them.

**Proof:** `OurOwnWebScraperSsrfTest` (7 tests).

- A recording pinned transport shows that hostile links are never handed to the transport, and that every exchange is
  pinned to the validated public IP. The hostile links cover:
  - metadata over http and https;
  - `metadata.google.internal`;
  - `localhost`;
  - a `10.x` literal;
  - a name rebound to private, and a mixed public+metadata answer;
  - port 8443;
  - userinfo.
- Public job links on the same page are still extracted.
- A sitemap pointing at internal addresses never reaches them.
- A redirect to an internal address is refused at the hop.
- An unsafe source fails with zero requests.
- **Socket-level evidence:** a real local HTTP service receives **0** requests through the production constructor. The
  positive control (the explicit loopback test guard) reaches it, so the zero is not vacuous. Before this phase the same
  production-constructor call fetched that URL; the existing `DiscoveryProviderHttpTest` depended on it and now opts into
  the loopback test guard explicitly.
- Real JDK DNS through the hostile `HostileDnsResolverProvider` SPI: resolved once by the guard, then refused.

---

## 7. Independent security review of the complete diff

The complete diff (`git diff 45b4167`, all 11 files) was reviewed, not only the edited methods.

| Area | Check | Result |
|---|---|---|
| Authorisation gate | invalid, free-text, date-only, offset-less and calendar-impossible timestamps refused | **Holds**, but only after the impossible-date fix. The first version of this phase's own fix still let `2026-02-31` roll over; found in this review and fixed (§6.1) |
| | placeholder attestations refused anywhere in the record (`_` notes excepted) | holds; the committed template now fails with `PLACEHOLDER_VALUE_PRESENT` among its reasons |
| | blank attestations (`"  "`) no longer count as present | holds |
| | no placeholder record can authorise execution | holds: the template and every placeholder variant fail, and the gate order is unchanged (authorisation, then config, then driver) |
| Production-secret separation | absent, empty, non-array, unreadable or malformed deny-list fails closed | holds (`…_ABSENT` / `…_INVALID`) |
| | the CLI cannot silently omit the deny-list | holds: no flag and no `ROBIN_STAGE3G_PRODUCTION_FINGERPRINTS` gives `PRODUCTION_SECRET_DENYLIST_ABSENT` at gate 2 |
| | **limit (disclosed):** the gate verifies that a well-formed list is supplied and that no staging secret is on it. It cannot prove the list is complete; that remains an operator attestation | — |
| Staging database | the record must carry the fingerprint, and the URL must match it | holds |
| `ROBIN_WORKER_SESSION_KEY` | contract equals the worker's startup rule (`isValidSessionKey`: trim, base64, 32 bytes; ephemeral only with `ROBIN_ALLOW_EPHEMERAL_WORKER_SESSION=1`) | holds; no worker source changed |
| | no production credentials or sessions reused in staging | the deny-list covers `APP_SECRETS_KEY`, `WORKER_EVENT_TOKEN` and `ROBIN_WORKER_SESSION_KEY`; the session vault binds sessions to application id + timestamp (Stage 3F) |
| SSRF: `OurOwnWebScraper` | no alternate HTTP client remains | holds: no `java.net.http`, URL or socket use; every request goes through `SafeHttpClient.get` |
| | caller-controlled and content-derived URLs cannot reach loopback, private, link-local or metadata addresses | holds; covered by tests over literals, internal names, rebound names, mixed answers, ports, userinfo, and non-HTTP schemes from `resolve()` (refused as non-https) |
| | redirects validated at every hop | holds (`SafeHttpClient` manual redirects, at most 3, `AddressGuard` per hop); tested |
| | DNS pinned consistently with the existing design | holds in production: no `AddressGuard` Spring bean exists in main code, so the scraper always uses a plain `new AddressGuard()` and the pinned `JdkTransport` path. A legacy guard *subclass* overriding `check()` would take `SafeHttpClient`'s documented unpinned path; none exists outside tests |
| | robots.txt is not a bypass | holds: robots is fetched through the same guard (an unsafe robots URL fails the source as `UNSAFE_ADDRESS`), and its content can only reduce fetching |
| | legitimate discovery still works | `DiscoveryProviderHttpTest` 3/3, `DiscoveryOrchestratorTest` 5/5, `GreenhouseDiscoveryIT` 5/5, full suites green. **Intended loss:** plain-http and non-443 careers URLs are no longer fetched by this provider |
| Receipt trust | UNIVERSAL still excluded from trusted receipt policy | holds: no file under `track/receipt` changed; `ALLOWED_ATS_PLATFORMS` and `SandboxRegistrationPolicy` (Greenhouse-only) untouched |
| Other gates | CAPTCHA, MFA, egress proxy, approval, pre-submit fence, revocation, duplicate prevention, evidence integrity | untouched (no file in those areas changed); covered by the green suites below |
| Migrations | `V001`–`V073` | byte-identical; no `V074` |

## 8. Tests and results

The evidence classes are kept apart:

- **Local fixture validation:** worker suites, real Chromium against loopback fixtures.
- **PostgreSQL/Testcontainers integration:** backend Failsafe.
- **GitHub Actions CI:** §11.
- **External staging validation:** none (15/15 BLOCKED).
- **Real employer submissions:** none.

All local runs were on Windows 11 with Docker Desktop 29.0.1, on the final code of this phase.

| Suite | Command | Result |
|---|---|---|
| Backend unit (Surefire) | `mvn -B clean verify` | **2,158 run, 0 failures, 0 errors, 6 skipped**. The skips are `RedisConnectivityDiagnosticsTest`, `RedisLettuceAbExperimentTest` and `RedisTlsBindingTest` (2 each), which need a real Redis |
| Backend integration (Failsafe, PostgreSQL 16 Testcontainers) | same run, `BUILD SUCCESS` in 22:07 min | **514 run, 0 failures, 0 errors, 7 skipped**. The skips are `ExternalDatabase{ActualReview,Compatibility,Flyway}IT` and `{Adzuna,Arbeitnow,FreeHire}LiveIngestionIT`/`PlatformLiveIT`, which need external databases or the internet (deliberately not contacted). 61 `postgres:16` containers started. Included: `CrossProcessAutonomousApplyE2EIT` 9/9, `PreSubmitFenceParityIT` 22/22, `UniversalBrowserE2EIT` 9/9, `ApplicationReceiptIT` 22/22, `ReceiptReconciliationIT` 14/14, `ManagedMailIT` 15/15, `SandboxRegistrationIT` 5/5, `GreenhouseDiscoveryIT` 5/5 |
| Worker | `npm test` | **416 tests: 415 passed, 0 failed, 1 skipped**. The skip is the POSIX SIGTERM test, which cannot run on Windows and runs on Linux CI. Includes the staging harness and fixture suites, **30/30** |
| Frontend | `npx tsc -b`, `npm test`, `npm run build` | tsc clean; **49 files / 492 tests passed**; production build succeeded (no frontend file changed) |
| Cloudflare email worker | `npm test --prefix cloudflare-email-worker` | **25/25 passed** |
| Phase 20 probes | `node --test scripts/phase20/*.test.mjs` | **8/8 passed** |
| Focused: SSRF | `OurOwnWebScraperSsrfTest` | **7/7**; plus `SafeHttpClientTest` 42, `SafeHttpClientTransportPinningTest` 4, `AddressGuardAddressClassTest` 53 |
| Harness CLI (no record) | `node staging/harness/run.mjs --commit <HEAD>` | exit **2**, `AUTHORISATION_RECORD_ABSENT`, 15/15 BLOCKED, nothing contacted |

**Mutation check:** with the three previous harness files restored, the updated harness suite failed **5/14** tests.

**Run interrupted, not counted:** the first full backend run of this phase was cut off in its integration phase when
the session and Docker Desktop stopped. It produced no Failsafe totals and is **not** counted. The table above comes
from a complete clean re-run.

## 9. Remaining operator actions, in execution order

1. **Decide D1–D3** (§5.1 source registration for seeding; §5.2 UNIVERSAL sandbox receipt trust; §5.7 SSO sibling hosts),
   in writing.
2. **Create the authorisation record** outside the repository, with every field in RUNBOOK §1. Use real ISO-8601 instants,
   and leave no placeholder and no secret in it. Confirm `validateAuthorisation` passes inside the window.
3. **Provision isolated staging:** an operator-owned zone and hostname; a staging backend, worker and disposable PostgreSQL;
   new staging-only secrets including `ROBIN_WORKER_SESSION_KEY` (or the explicit ephemeral opt-in); and the
   production-fingerprint deny-list file. Record `stagingDatabaseFingerprint`.
4. **Apply and verify host-level egress deny rules** on the staging worker (§5.3).
5. **Deploy the fixture** per RUNBOOK §2 (Full-strict TLS, HSTS, `workers_dev = false`), then run the no-form-data smoke checks.
6. **Run the harness** with `--production-fingerprints`. It must now stop at exit 3 (`DRIVER`). Any exit-2 reason is a
   provisioning defect to fix, not to bypass.
7. Only then: implement the staging driver (after D1), run the authorised scenarios inside the window, and verify teardown.

## 10. External-contact confirmation

| Action | Performed? |
|---|---|
| Contacted any external hostname (fixture, staging, employer) | **No** (only GitHub, via `gh`/`git`, for repository state, CI results and the push) |
| Deployed Cloudflare / Render / Vercel / any infrastructure | **No** |
| Published DNS | **No** |
| Created any account, trial or key | **No** |
| Sent any email | **No** |
| Ran an external submission scenario | **No** (15 / 15 BLOCKED) |
| Submitted any application to any employer | **No** |
| Accessed a production database or production secret | **No** |

## 11. Commits and GitHub Actions CI

| Item | Value |
|---|---|
| Starting HEAD | `45b4167659ad4e9f97fedce05158bcc2db9e8ace` (CI run `46161225900`, 4/4 success) |
| **Phase 9 implementation commit** | `120c70f08cef98211ad6fd819cb0c953b5626326`: harness gates, scraper SSRF fix, tests, RUNBOOK, this report and the gap register |
| CI on `120c70f` | run [46170133380](https://github.com/kirankumarJADA/job-agent/actions/runs/46170133380), `ubuntu-latest`, **completed / success** |

| Job | Result on `120c70f` (GitHub Actions) |
|---|---|
| `backend` | **success**. Surefire **2,158 run, 0 failures, 0 errors, 6 skipped**; Failsafe **514 run, 0 failures, 0 errors, 7 skipped**; `OurOwnWebScraperSsrfTest` 7/7; `CrossProcessAutonomousApplyE2EIT` 9/9; `BUILD SUCCESS` |
| `worker` | **success**. **416 / 416 passed, 0 failed, 0 skipped** (the POSIX SIGTERM test runs on Linux) |
| `frontend` | **success**. 49 test files, **492 / 492 passed**, `tsc -b` and `vite build` clean |
| `cloudflare-email-worker` | **success**. **25 / 25** plus Phase 20 probes **8 / 8** |

The commit that adds this section is documentation-only (this report). Its own CI run is the final-HEAD check, recorded
in the hand-off because a commit cannot cite its own SHA.

## 12. Next milestone

**Stage 3I Phase 10 — Staging Provisioning & Scenario Driver (operator-gated).**

Entry criteria, all required:

1. A written authorisation record that passes the hardened `validateAuthorisation` with the current time inside its window.
2. A staging environment that passes `validateStagingConfig` with a non-empty production-fingerprint deny-list.
3. Host-level egress rules verified on the staging worker.
4. Decisions D1–D3 recorded.

**Local work that may start before then (no authorisation needed):** the PDF cover-letter cross-process E2E (§5.5), and
moving the remaining fixed-host fetchers onto `SafeHttpClient` (§5.4 residual). Neither is external validation, and
neither changes the NO-GO above.
