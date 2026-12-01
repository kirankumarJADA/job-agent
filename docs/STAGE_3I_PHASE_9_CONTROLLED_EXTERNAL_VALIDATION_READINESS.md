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

### 5.5 PDF cover-letter selection → upload end-to-end proof — **CLOSED locally in Stage 3I Phase 9.1 (§13); two P1 defects found and fixed on the way**

- **At Phase 9:** unit level only (`Stage3FBackendHardeningTest`); every `pdf_file_id` match in the ITs was a CV.
- **Phase 9.1:** proven with real processes, byte for byte, in seven scenarios (§13). Getting there exposed two defects
  that made the PDF path impossible or silently corrupting:
  1. approval and standing authorisation always re-verified the letter as the plain-text kind, so a UNIVERSAL application
     with a PDF letter could **never be approved or submitted**;
  2. the worker's navigation guard replayed intercepted multipart bodies, so employers received every uploaded file
     (**CV and cover letter**) with **zero bytes**, while Robin recorded it as attached.
- **Still not proven:** behaviour on any real employer portal (local fixture only).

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

**Local work that may start before then (no authorisation needed):** the PDF cover-letter cross-process E2E (§5.5;
done in Phase 9.1, §13), and moving the remaining fixed-host fetchers onto `SafeHttpClient` (§5.4 residual). Neither
is external validation, and neither changes the NO-GO above.

---

## 13. Stage 3I Phase 9.1 — PDF cover-letter selection → upload proof

**Starting HEAD:** `73dbf5e3dbc91f3fc6559a90031023f39a827797` (PR #21 OPEN / DRAFT / unmerged; clean tree). The final
commits and their CI runs are recorded in §13.8. **External validation remains NO-GO** (§4); nothing here touched an
external host.

### 13.1 Call path proven (all real, no mocked service boundary)

| Step | Component | Evidence in the test |
|---|---|---|
| 1. Candidate and application | `seedEligibleApplication` (existing E2E seeding) | real PostgreSQL 16 rows |
| 2. Cover letter created | a seeded draft, then `POST /api/v1/cover-letters/{id}/corrections` → `CoverLetterService.correct` (new version, PDF rendered by `PdfDocumentRenderer`, stored with its SHA-256), then `PUT /{id}/approval` (re-validated by the current `DocumentFactValidator`) | validation passed; approved |
| 3. Identifier and checksum recorded | `GET /api/v1/cover-letters/{id}/pdf` (owner-scoped) | bytes start `%PDF-`; `X-Content-SHA256` = SHA-256(bytes) = `files.sha256`; letter bound to the same profile, application and job |
| 4. Selected | `ApplyDocumentSelector` (newest approved, integrity-checked version) | — |
| 5. Package built | `POST /api/v1/apply/applications/{id}/package` → `UniversalBrowserPlanService` | package `coverLetter`: exact `versionId`, `sha256`, `application/pdf`, `cover-letter-<id>.pdf`, `/artifacts/cover-letter-pdf?versionId=<id>`, same `applicationId`/`jobId`; CV is the reviewed version |
| 6. Worker | spawned `node src/worker.js`; `materializeArtifacts` → `GET /plans/{id}/artifacts/cover-letter-pdf` (`ExecutionPackageService.artifactBytes`: ownership, application and job binding, stored-checksum check) → SHA-256, size and magic-byte check | — |
| 7. Browser | real headless Chromium behind the egress proxy and the navigation guard | — |
| 8. Employer page | fixture with a real `<input type=file>` labelled "Cover Letter" (`includeCoverLetterField`) plus the CV input | — |
| 9. Upload | Robin's `applyUniversalControlActions`: label-based field mapping, re-hash of the local file, then `setInputFiles` | `coverLetterUploadState: ATTACHED` |
| 10. Received | the fixture page sends the real `File` objects as multipart (`multipartUploads`); the fixture records each part's field, name, browser MIME type, size, SHA-256 and bytes | compared byte for byte (below) |

### 13.2 Scenarios

All in `CrossProcessAutonomousApplyE2EIT` (Spring Boot `RANDOM_PORT`, PostgreSQL 16 Testcontainers, spawned worker,
headless Chromium, local fixture process).

| # | Method | Outcome |
|---|---|---|
| A | `phase91_A_selectedCoverLetterPdfIsUploadedByteForByteIntoTheCoverLetterFieldAndSubmittedOnce` | **PASS.** The cover-letter part received is byte-identical to the stored PDF: same SHA-256, `cover-letter-<id>.pdf`, `application/pdf`, same size. The CV part carries the CV. The plan is SUBMITTED via standing authorisation; exactly 1 fixture submission and 1 fence; the accepted submission's session uploaded exactly `{cv, coverLetter}`; TRACK stays `BROWSER_OBSERVED` |
| B | `phase91_B_aCvOrANonPdfIsNeverAcceptedOrUploadedAsTheCoverLetter` | **PASS.** B1: the artifact endpoint returns 404 for a CV version requested as `cover-letter-pdf`, and for the letter requested as `cv`. B2: a stored "PDF" that is not a PDF (checksum made consistent) is not packaged as a PDF, and the plain-text fallback is refused by the required PDF-only field, so the plan goes to `AWAITING_APPROVAL` with 0 files sent. B3: a tampered package declaring the text export as `application/pdf` is refused by the worker's `ARTIFACT_SIGNATURE_MISMATCH:coverLetter`, so the plan FAILS with 0 files sent |
| C | `phase91_C_aTamperedStoredPdfIsRefusedByChecksumBeforeAnyUpload` | **PASS.** C1: bytes changed after packaging gives `ARTIFACT_DOWNLOAD_FAILED:coverLetter:409`. C2: bytes and recorded checksum replaced consistently gives `ARTIFACT_CHECKSUM_MISMATCH:coverLetter`. Both FAIL with 0 files and no submission |
| D | `phase91_D_anotherCandidatesCoverLetterCanNeverBeObtainedOrUploaded` | **PASS.** Candidate A's plan gets 404 for candidate B's letter id. A package rewritten to name B's letter (with B's true checksum) FAILS with `ARTIFACT_DOWNLOAD_FAILED:coverLetter:404`; B's bytes never appear; no submission |
| E | `phase91_E_coverLetterAndCvNeverCrossFieldsEvenWhenTheCoverLetterFieldComesFirst` | **PASS.** The cover-letter input is rendered first and both inputs accept `.pdf`, so only labels can separate them. Each request carries exactly one CV part (CV hash) and one cover-letter part (letter hash). Uses the **human** two-step path: `approve-submit` is 200 (it was 409 for any PDF letter before 13.3), then `prepare-submit`, then SUBMITTED once |
| F | `phase91_F_anUnavailableStoredPdfFailsClosedWithoutUploadOrSubmission` | **PASS.** Stored bytes removed (`files.content = null`) gives `ARTIFACT_DOWNLOAD_FAILED:coverLetter:404`; plan FAILED, 0 files sent, no `submission_evidence`, TRACK not APPLIED |
| G | `phase91_G_anInterruptedCoverLetterTransferIsRetriedWithTheSameBytesAndSubmittedExactlyOnce` | **PASS.** An intercept proxy drops the first cover-letter download; the worker's own retry fetches it again (≥ 2 requests), and the received part is still byte-identical. SUBMITTED once, 1 fence. A second worker started afterwards sends nothing and submits nothing; exactly 1 SUBMITTED plan |

**Hashes.** The real renderer is deterministic for the same profile and body. Every scenario's stored letter was
**11,595 bytes**, SHA-256 `390a47cd4eccb891551e539eb8f554493e70cf1a75e7c3a4298214f5a57515dc`. The fixture received
exactly that SHA-256 (and identical bytes) in A, E and G (`P91_EVIDENCE` lines in the test output).

### 13.3 Defect 1 (P1, fixed): a PDF cover letter could never be approved or submitted (UNIVERSAL)

`AutomationController` (Greenhouse, Workday and **UNIVERSAL** approval preconditions) and
`StandingAuthorizationService.verifyPackageArtifacts` re-verified every cover letter as the plain-text kind
(`"cover-letter"`). A UNIVERSAL package carrying the letter's immutable PDF records the **PDF's** checksum, so the
comparison could never match. `approve-submit` answered 409 ("checksum does not match the stored version"), and
standing authorisation deferred with `ARTIFACT_VERIFICATION_FAILED`. This was found when scenario A stopped at
`AWAITING_APPROVAL`.

**Fix:** `ExecutionPackageService.coverLetterArtifactKind(meta)` derives the kind from the package's own artifact URL,
which is what the worker downloads. All four call sites use it. Greenhouse and Workday packages never carry a
`cover-letter-pdf` URL, so their behaviour is unchanged. A URL naming the wrong kind still fails the checksum comparison.
`CoverLetterArtifactKindTest` (2 tests) covers the helper.

### 13.4 Defect 2 (P1, fixed): every file upload through the UNIVERSAL guard arrived empty

`installUniversalNavigationGuard` re-issued every request with `route.fetch({ postData: request.postDataBuffer() })`,
so it could walk redirects hop by hop. Chromium's request interception does not expose the bytes of file parts in a
multipart body. The employer therefore received the CV and cover-letter parts with their names and **0 bytes**, while
Robin's DOM check said `ATTACHED`. This was found when scenario A received an empty part.

Before the fix was written, the cause was proven in isolation:

- the fixture server alone handled binary multipart correctly;
- plain Chromium delivered the bytes;
- a negative-control test shows the `route.fetch` replay loses them.

**Fix:** `carriesFileParts(request)` detects multipart bodies with file parts, or with a body that isn't exposed.

- **Same origin as the application:** `route.fallback()`, so Chromium sends the real bytes natively, still through the
  egress proxy.
- **Any other origin:** refused, and recorded as `CROSS_ORIGIN_FILE_UPLOAD`.

The destination policy still runs first, so a file upload to a private or metadata address is refused before anything
else. Replayable bodies (JSON, URL-encoded, multipart without files) keep the manual redirect walk.

**Tests:** `worker/test/upload_fidelity.test.js` (4).

- Decision logic through the real guard.
- Real hardened Chromium (egress proxy and guard) delivers byte-identical CV and cover-letter files for both a
  `fetch(FormData)` upload and a native multipart form submit.
- The negative control described above.
- **Mutation check:** with the fix disabled, the fidelity test fails (`/upload: CV bytes identical`).

**Disclosed residuals of this fix:**

1. **Redirects on uploads.** A same-origin upload request is no longer redirect-walked by the guard. A 307/308 from the
   employer's own upload endpoint to another **public** origin would be followed by Chromium. Private, loopback and
   metadata destinations stay blocked by the egress proxy. **Resolved in Phase 9.2 (§14):** measured with real
   Chromium, the second origin did receive the full document. That is now prevented and proven.
2. **Raw-Blob uploads.** Uploads sent as a raw Blob body (not multipart, e.g. a presigned `PUT`) were untested.
   **Resolved in Phase 9.2 (§14):** they are supported byte for byte and are pinned to the employer's origin.

### 13.5 Test-infrastructure changes (no production behaviour)

- `staging/universal-employer-fixture/src/app.js` gains three **opt-in** options, all off by default, so existing
  fixtures, tests and the undeployed staging package behave identically:
  - `multipartUploads`: send the attached files as multipart and record the bytes in memory, never in diagnostics;
  - `coverLetterFieldFirst`;
  - `coverLetterRequired`.

  Two new tests cover it in `staging_fixture_package.test.js`.
- `worker/test/fixtures/cross_process_fixture_server.mjs`:
  - request bodies stay binary (UTF-8 decoding would have corrupted file bytes);
  - the new options pass through;
  - a test-only `GET /__test/uploads` returns what the page received.
- `CrossProcessAutonomousApplyE2EIT`:
  - the seven scenarios and their helpers;
  - `setUp` resets the new fixture options, because fixture config persists between tests;
  - a timeout in `awaitPlanStatus` now reports the plan's actual status, result and recent audit actions.

### 13.6 Limitations (honest scope)

- **Local fixture proof only.** This is not proof of compatibility with any real employer portal, and it is not an
  employer-confirmed submission. TRACK stays `BROWSER_OBSERVED`.
- **Robin's own evidence vs the byte proof.** Robin's v2 evidence records a document as file-part-observed only when the
  file travels in the **final submit** request (`summarizeDocumentUploads` only sees the submit click's captured
  requests). This fixture, like many portals, uploads on step 1, so Robin's own receipt never reports
  `FILE_PART_OBSERVED` for these files. The byte-for-byte proof here is the fixture's, not Robin's.
- **Optional-field fallback.** With an *optional* PDF-only cover-letter field and no usable PDF, the worker refuses the
  text fallback and the application can proceed without the letter. Scenario B2 covers the *required* case only. This
  is existing behaviour, not changed here.

### 13.7 Verification (local: Windows 11, Docker Desktop 29.0.1, final Phase 9.1 code)

| Suite | Result |
|---|---|
| Focused: the 7 Phase 9.1 scenarios | 7/7 pass (`-Dit.test=CrossProcessAutonomousApplyE2EIT#phase91*`, about 61 s). Before the two fixes, A, E and G failed: first at `AWAITING_APPROVAL` (Defect 1), then with an empty received part (Defect 2). B, C, D and F passed from the start |
| Backend unit (Surefire), `mvn -B clean verify` | **2,160 run, 0 failures, 0 errors, 6 skipped** (Redis diagnostics that need a real Redis) |
| Backend integration (Failsafe, PostgreSQL 16 Testcontainers) | **521 run, 0 failures, 0 errors, 7 skipped** (external-database and live-provider ITs). `BUILD SUCCESS` in 20:29; 61 `postgres:16` containers. Includes `CrossProcessAutonomousApplyE2EIT` **16/16** (9 Phase 8 + 7 Phase 9.1), `PreSubmitFenceParityIT` 22/22, `AutomationLifecycleIT` 22/22, `UniversalBrowserE2EIT` 9/9, `ApplyWorkflowIT` 11/11, `Stage3FBackendHardeningTest` 6/6, `CoverLetterArtifactKindTest` 2/2 |
| Worker `npm test` | **422 tests: 421 passed, 0 failed, 1 skipped** (the POSIX SIGTERM test, which runs on Linux CI). Includes `upload_fidelity` 4/4 and the 2 new fixture tests |
| Frontend, Cloudflare email worker | not re-run: no file in either changed in Phase 9.1 (CI runs them on the pushed commit) |
| Mutation checks | guard fix disabled: the fidelity test fails (`/upload: CV bytes identical`). Without either backend fix, A, E and G fail as described above |
| Migrations | `V001`–`V073` unchanged; no `V074` |

### 13.8 Commits and CI

| Item | Value |
|---|---|
| Starting HEAD | `73dbf5e3dbc91f3fc6559a90031023f39a827797` |
| **Phase 9.1 implementation commit** | `2522283b831d2d561a6e38786debdfb965c2882a`: the two fixes, seven E2E scenarios, upload-fidelity tests, fixture options, this section and the gap register |
| CI on `2522283` | run [46232096234](https://github.com/kirankumarJADA/job-agent/actions/runs/46232096234), `ubuntu-latest`, **completed / success** |

| Job | Result on `2522283` (GitHub Actions) |
|---|---|
| `backend` | **success**. Surefire **2,160 run, 0 failures, 0 errors, 6 skipped**; Failsafe **521 run, 0 failures, 0 errors, 7 skipped**; `CrossProcessAutonomousApplyE2EIT` **16/16** (including the 7 Phase 9.1 scenarios); `CoverLetterArtifactKindTest` 2/2; `BUILD SUCCESS` |
| `worker` | **success**. **422 / 422 passed, 0 failed, 0 skipped** (the POSIX SIGTERM test runs on Linux), including `upload_fidelity` |
| `frontend` | **success**. 49 files, **492 / 492** (unchanged code) |
| `cloudflare-email-worker` | **success**. **25 / 25** plus Phase 20 probes **8 / 8** (unchanged code) |

The commit that adds this table is documentation-only. Its own CI run is the final-HEAD check, recorded in the hand-off.

---

## 14. Stage 3I Phase 9.2 — Secure native upload redirects

**Starting HEAD:** `60924587b317c9b3bf557c55ef5af17f94ff79a2` (PR #21 OPEN / DRAFT / unmerged; clean tree). The final
commits and CI are recorded in §14.8. **External validation remains NO-GO** (§4).

### 14.1 The vulnerability, measured first

With real Chromium and two local origins, an upload sent natively (as the Phase 9.1 guard does) and answered by:

- a **307 or 308** to origin B: **B received the whole 5,183-byte body**;
- a **302**: B received a body-less GET.

Playwright never called the route handler for those redirects, and the guard saw only the first URL. An egress-proxy
"upload lock" was rejected as the fix: over HTTPS, Chromium can reuse an already-open tunnel to B, which the proxy
never sees.

### 14.2 The fix: an upload redirect sentinel (`worker/src/upload_redirect_sentinel.js`)

A dedicated CDP session per page enables `Fetch` interception at the **Response stage**. Every response is paused
before Chromium acts on a redirect, so each hop of a body-bearing request's redirect chain is judged before it is
followed: over HTTPS, on reused connections, and for every subsequent hop. The body is never read, replayed or
reconstructed. A refused hop is failed with `BlockedByClient`, so the next origin receives nothing.

| Mode | Used for | Rule |
|---|---|---|
| `STRICT_ORIGIN` | UNIVERSAL plans (inside `installUniversalNavigationGuard`) | A body-bearing request may be redirected only within the authorised employer origin (the plan's target URL); **any** 3xx to another origin is refused (`UPLOAD_REDIRECT_CROSS_ORIGIN`). Missing or unparseable origin or `Location`: refused |
| `NO_BODY_FORWARDING` | dedicated ATS plans, which run without the guard (`browser_worker.js`) | A **307/308** (which re-sends the body) may not change origin (`UPLOAD_REDIRECT_BODY_FORWARDING`). 301/302/303 drop the body, so ATS confirmation redirects are unaffected |

The guard now handles the three upload shapes like this:

| Upload | Original request | Redirects |
|---|---|---|
| Multipart with files | Employer origin only (`CROSS_ORIGIN_FILE_UPLOAD`); sent natively **only on a page whose sentinel is active**, otherwise refused (`UPLOAD_REDIRECT_GUARD_UNAVAILABLE`, including worker requests with no page) | Every hop judged by the sentinel |
| Raw document body (a File or Blob as the whole body, e.g. `PUT`; any non-textual content type) | Employer origin only (`CROSS_ORIGIN_FILE_UPLOAD`); Chromium exposes these bodies in full, so the existing replay path sends them byte for byte | Every hop of the manual redirect walk is pinned to the employer origin (`UPLOAD_REDIRECT_CROSS_ORIGIN`) |
| JSON, URL-encoded, text, multipart without files | Unchanged | Unchanged (the existing per-hop policy) |

Dedicated-ATS plans fail closed (`UPLOAD_REDIRECT_GUARD_UNAVAILABLE`) when real Chromium cannot arm the sentinel for
the page. Contexts without CDP at all exist only as test doubles.

**Chosen same-origin behaviour (scenario E):** a redirect that stays within the employer's origin is followed, and a
307/308 re-sends the bytes to that same authorised origin. Each further hop is judged again.

### 14.3 Tests (`worker/test/upload_fidelity.test.js`, 16 tests; real Chromium wherever a browser is involved)

Three independent local origins are used. A is the employer; B and C are separate servers that the egress proxy is told
to **allow**, so they stand in for public hosts that would receive the bytes if a redirect were followed.

| # | Test | Result |
|---|---|---|
| A + H | native multipart upload (fetch and native form) to the employer origin | CV and cover letter byte-identical (SHA-256) |
| B | 307 to B | B receives **no request**; the employer received the upload intact; `UPLOAD_REDIRECT_CROSS_ORIGIN` |
| C | 308 to B | same |
| D | 302 and 303 to B, plus a native multipart **form navigation** 307 to B | B receives nothing (not even the body-less GET) |
| E | same-origin 307 | followed; `/upload2` receives byte-identical CV and cover letter |
| F | chains A → B → C, and A → A → B | B and C receive nothing; the second hop off the origin is refused |
| G | 307 to `169.254.169.254`, `10.0.0.1` and `localhost` | refused |
| raw-Blob | same-origin `PUT` of a File, and the same redirected to B, and sent directly to B | first is byte-identical; the other two refused; B receives nothing |
| dedicated | `NO_BODY_FORWARDING`: 307 to B refused; 303 to B only a body-less GET | B receives no body |
| control | the native send without the sentinel, 307 to B | B **does** receive the whole document, proving the harness and the threat are real |
| I | negative control: `route.fetch` replay loses multipart file bytes | the bytes are lost (the reason native send is needed) |
| decision | classification, `redirectDecision` (all statuses, both modes, unknown and unparseable origin fail closed), guard routing with and without an armed sentinel | pass |

**Mutation check:** with `redirectDecision` forced to never block, **all 8 redirect tests fail** (B, C, D ×3, F, G,
dedicated).

### 14.4 Version-binding audit (`artifactBytes`)

**Not fixed before this phase** (verified): `ExecutionPackageService.artifactBytes` checks ownership, application,
job, kind and the stored checksum, but not that the requested `versionId` is the one the plan's package pins. Any
version bound to the same application could be served, such as an older CV or an unapproved draft letter.

**Fixed:** `AutomationController.artifact` now serves only the version pinned in the plan's stored package, and for the
cover letter only in the kind that package's URL names (PDF or text). Every submit-capable plan type embeds its
package; a legacy plan without one falls back to the application's current document selection. A mismatch returns
**404 `ARTIFACT_VERSION_NOT_PINNED`**. Ownership, application, candidate, kind and checksum checks run unchanged after
it.

**Regression test:**
`CrossProcessAutonomousApplyE2EIT#phase92_theArtifactEndpointServesOnlyTheVersionAndKindPinnedInThePlansPackage`.

- The pinned CV and the pinned cover-letter PDF are served byte for byte.
- These are each refused with 404:
  - an older CV version bound to the same application;
  - the unapproved draft letter;
  - the pinned letter requested as its text export;
  - the draft requested as a PDF.
- **Mutation check:** without the pin check, the older CV is served (`expected: 404 but was: 200`).

### 14.5 Raw-Blob support status

**Supported.** Measured with real Chromium, the guard sees raw File and Blob bodies in full (5,000 of 5,000 bytes for
both `PUT` and `POST`), so the replay path sends them byte for byte. Phase 9.2 adds the origin pin to the request and to
every redirect hop, and a real-Chromium fidelity test. No new upload mechanism was added.

### 14.6 Remaining limitations

- **Dedicated-ATS plans (no guard):**
  - a 302/303 after an upload may move to another origin, but its body is dropped, so no document is forwarded;
  - uploads made from a cross-origin iframe or from a dedicated worker run outside the page's CDP session and are not
    covered by the sentinel.

  UNIVERSAL plans are not affected by either: the guard refuses cross-origin frames, a same-origin frame runs in the
  page's process, and an upload from a worker has no page and is refused.
- **Non-document bodies.** JSON and other non-document request bodies keep their existing redirect policy (outside this
  phase's document scope).
- **Local proof only.** Everything here is proven on local fixtures, not against any real employer portal.

### 14.7 Verification

Local: Windows 11, Docker Desktop 29.0.1, final Phase 9.2 code.

| Suite | Result |
|---|---|
| Focused worker: `node --test test/upload_fidelity.test.js` | **16/16** (real Chromium). Mutation (sentinel never blocks): all 8 redirect tests fail |
| Focused backend: `CrossProcessAutonomousApplyE2EIT#phase9*` | **8/8** (7 Phase 9.1 scenarios plus the version-pin test). Mutation (pin check disabled): the pin test fails |
| Worker `npm test` | **434 tests: 433 passed, 0 failed, 1 skipped** (the POSIX SIGTERM test, which runs on Linux CI). The dedicated-ATS browser suites (Greenhouse, Ashby, Workday, Lever, Zoho) pass with the `NO_BODY_FORWARDING` sentinel installed |
| Backend unit (Surefire), `mvn -B clean verify` | **2,160 run, 0 failures, 0 errors, 6 skipped** (Redis diagnostics that need a real Redis) |
| Backend integration (Failsafe, PostgreSQL 16 Testcontainers) | **522 run, 0 failures, 0 errors, 7 skipped** (external-database and live-provider ITs). `BUILD SUCCESS` in 22:25; 61 `postgres:16` containers. Includes `CrossProcessAutonomousApplyE2EIT` **17/17**, `PreSubmitFenceParityIT` 22/22, `AutomationLifecycleIT` 22/22, `UniversalBrowserE2EIT` 9/9, `ApplyWorkflowIT` 11/11, `AshbyExecutionPlanServiceIT` 7/7, `WorkdayExecutionPlanServiceIT` 6/6 |
| Frontend, Cloudflare email worker | not re-run: no file in either changed (CI runs them on the pushed commit) |
| Migrations | `V001`–`V073` unchanged; no `V074` |

### 14.8 Commits and CI

| Item | Value |
|---|---|
| Starting HEAD | `60924587b317c9b3bf557c55ef5af17f94ff79a2` |
| Phase 9.2 implementation commit | `524dc3fea67f35dd74e1f8dbdbb78b7aa8e232e9` |
| GitHub Actions run on it | [46237327644](https://github.com/kirankumarJADA/job-agent/actions/runs/46237327644): **all 4 jobs succeeded** |
| `backend` (job 141266138277) | Surefire **2,160 run, 0 failures, 0 errors, 6 skipped**; Failsafe **522 run, 0 failures, 0 errors, 7 skipped**, including `CrossProcessAutonomousApplyE2EIT` **17/17**; `BUILD SUCCESS` |
| `worker` (job 141266138063) | **434 tests, 434 passed, 0 failed, 0 skipped** (on Linux the POSIX SIGTERM test runs too) |
| `frontend` (job 141266138085) | **492 passed** |
| `cloudflare-email-worker` (job 141266138194) | **25 + 8 passed, 0 failed** |

This table was added by a documentation-only follow-up commit, because a commit cannot cite its own SHA. That
commit changes only this report and `docs/ROBIN_GAP_REGISTER.md`; its own CI run is reported with the phase result.
