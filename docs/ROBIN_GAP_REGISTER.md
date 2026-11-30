# ROBIN — Gap Register

Each entry records evidence and status. Severity: **P0** user-facing truthfulness/safety defect; **P1** blocks a core promise or phase exit; **P2** genuine but not a current phase blocker.

**Updated 2026-11-17** after PR #11 merged (`199e051`); appended **2026-11-26** with Stage 3G preparation, Stage 3H receipt architecture audit findings, Stage 3I Phase 0 security remediation, Stage 3I Phase 1 Cloudflare `message.headers` trust-boundary hardening + multi-channel receipt architecture, Stage 3I Phase 2 durable receipt linking & reconciliation (V071), and **2026-11-27/29** Stage 3I Phase 3 (`V072`), Phase 4 independent audit (`2a762af`), **Stage 3I Phase 5 critical remediation (`V073`)**, **Stage 3I Phase 6 independent verification**, **Stage 3I Phase 7 universal pre-submit authorization fence parity**, **Stage 3I Phase 8 cross-process integration, standing authorization & autonomous apply readiness**, **Stage 3I Phase 9 controlled external validation readiness**, **Stage 3I Phase 9.3 independent adversarial security review**, and **Stage 3I Phase 9.4 dedicated ATS upload boundary hardening** on `integration/wave-3`. Dated production observations below are historical evidence, not a statement of current production state.

---

## P1 — Parallel batch: eight reproduced gaps fixed across forms, navigation, resume, evidence and contracts (2026-11-30) — **FIXED**

Each item failed a new test before its fix and passes after it.

- **Dropdowns** (`universal_form.js`):
  - A custom combobox could click a match in another question's hidden, keep-mounted listbox, overwriting the earlier
    answer. Options now come only from the combobox's own listbox.
  - No selection was checked. Every native and custom choice is now verified in the live page; a choice that does not
    show becomes `selectionGaps`.
  - Tests: `universal_dropdowns.test.js` 3/3.
- **Unreflected selections** (`browser_worker.js`): those `selectionGaps` were ignored, so a reverted select counted as
  filled. They now pause the page as required gaps, and the submit pass refuses before the fence.
  `universal_selection_gap_wiring.test.js`.
- **Multi-step** (`browser_worker.js`): a step was marked completed before Next took effect.
  - On a slow SPA save, step 2's mandatory question was missed and the form was offered for review.
  - A rejected step still counted as completed.
  - An inert Next button was clicked until the step limit stopped the run.

  A step now completes only once the page shows a different step. A rejection pauses with its errors; no change stops
  with `UNIVERSAL_STEP_NOT_ADVANCED`. `universal_multistep.test.js` 3/3.
- **Resume after a pre-fence handoff** (`AtsHandoffService`): a CAPTCHA or MFA challenge during the approved submit
  pass, before the fence, left the plan stuck. The handoff resume returned 409. Resume now withdraws the unattempted
  submit step, and the same plan returns to review, then exactly one submission. `HandoffResumeIT` 2/2.
- **Worker failure after the fence** (`AutomationController.complete`): the plan was set to FAILED, and Track said
  "no evidence" and offered a retry. It now goes to `RECONCILIATION_REQUIRED` with
  `WORKER_OUTCOME_AFTER_PRE_SUBMIT_FENCE`, and a retry is refused. `PostFenceWorkerFailureReconciliationIT` 5/5.
- **Contracts:**
  - Worker events were sent flat, without `payload` or `planId`, and `POST /events` rejected almost all of them
    with 400.
  - A plan's second outcome notification was deduplicated onto its first (`…:none` key).
  - The "What Robin did" panel crashed on every non-Greenhouse package.

  Tests: `worker_event_contract.test.js`, `PlanOutcomeNotificationContractTest`, `ApplicationsPage.decisionPanel.test.tsx`.
- **Open follow-ups:**
  - `#runUniversalSubmitClick` plans without hydrating comboboxes.
  - Typeahead `<input role="combobox">` is still filled as free text.
  - `inspectLiveFormDom` misses `aria-invalid` plus `aria-errormessage` errors.
  - `HandoffController.resumeAfterHandoff` returns 500 (rolled back) on `ExecutionPackageBlockedException`.
  - `StandingAuthorizationService` checks six flags no worker sends (Greenhouse pause after `ApprovalRequiredError`).
    Unconfirmed.

---

## P1 — Inputs sharing one heading took the heading as their label (2026-11-30) — **FOUND, REPRODUCED & FIXED**

- **Gap:** the universal engine's last label fallback took the first heading or paragraph in the nearest wrapper,
  even when that wrapper held several placeholder-only inputs, a common pattern on ordinary employer sites. With
  real Chromium, both inputs under "A few questions" were labelled "A few questions". Once the questions collapsed
  into one, the candidate's "4 weeks" was filled into the salary field too. Under "Your name and contact details",
  the email box received the full name.
- **Fix:** `inspectLiveFormDom` → `resolveLabel` uses a wrapper's heading only when the element is that wrapper's
  only visible field (a radio or checkbox group counts as one). Otherwise the input falls through to its own
  placeholder, name or id. Explicit `for=`, wrapping-label, `aria-labelledby` and `aria-label` paths are unchanged.
- **Proof:**
  - `universal_label_scope.test.js` (2 real-Chromium tests) failed before the fix. After it, each input has its own
    label; notice gets "4 weeks", salary becomes its own gap, and email gets the email.
  - Single-field wrappers, an invisible trap input and a radio group keep their labels.

---

## P1 — Confirmed answer that matches no employer option looped forever (2026-11-30) — **FOUND, REPRODUCED & FIXED**

- **Gap:** ordinary employer forms word their options as sentences with opaque values ("Yes, I am authorised to work
  in the UK" = `authorised`). A confirmed "Yes" matched no option, so the planner correctly refused to guess and
  paused. But the stored question showed no open item. The live label `…Kingdom?*` was also treated as a different
  question from the confirmed `…Kingdom?`, which created a duplicate row. Even after the candidate answered it with
  the exact option, the stale "Yes" kept being filled, and every resume paused again.
- **Reproduced:** `CrossProcessAutonomousApplyE2EIT#phase10_aConfirmedAnswerThatMatchesNoEmployerOption…` with the
  real worker. The resumed plan stayed in `AWAITING_APPROVAL` with the same "does not match any form option" gap.
- **Fix:** `ApplicationAnswerRepository.upsertUniversalDiscoveredQuestion` now:
  - identifies a question the way the answer mapper does (a trailing `*` or "(required)" is ignored), so no
    duplicate row is created;
  - for select, radio or combobox fields only, reopens a confirmed answer the form does not offer as
    `NEEDS_USER_INPUT`, carrying the employer's options and the previous answer.

  Nothing is mapped or guessed.
- **Proof:**
  - the same test passes: one question row, the candidate picks the employer's wording, one submission with `authorised`;
  - `ApplicationAnswerDiscoveredOptionsTest` 4/4.

---

## P1 — Deferred execution package never built after document review (2026-11-30) — **FOUND, REPRODUCED & FIXED**

- **Gap:** when preparation succeeded but the tailored CV or letter was still unreviewed, the pipeline recorded
  `EXECUTION_PACKAGE_DEFERRED` ("Package deferred until your documents are reviewed"). Nothing acted on the review,
  so the application stalled, even under standing permission, until the candidate found "Build package".
- **Reproduced:** `CrossProcessAutonomousApplyE2EIT#phase10_aDeferredPackage…` timed out waiting for a plan after a
  successful CV approval.
- **Fix:** `ApplyPackageGuard.cvApproved` / `letterApproved`. For a deferred application with no plan, they re-queue
  the existing `APPLICATION_REPREPARATION_REQUESTED` event: succeeded steps are skipped, and the plan is built
  idempotently through the unchanged readiness, document-selection and submit gates.
- **Proof:**
  - the same test now passes with the real worker and Chromium: plan built, one standing submit, no new documents;
  - `ApplyPackageGuardDeferredRetryTest` 6/6;
  - `…phase10_unknownQuestion…` proves pause → answer → resume → one submission carrying the confirmed answer.

---

## P1 — `POST /api/v1/jobs/seed-uk` Operator-Only and Flag-Bound (2026-11-29) — **CLOSED; MUTATION-VERIFIED**

**Closes:** the "P1 OPEN — `POST /api/v1/jobs/seed-uk`" item in the Stage 3G Operator Decision & Provisioning Pack entry below.
**Branch:** `fix/wave3-seed-uk-endpoint-guard` (from `integration/wave-3` `82ef2c0`).

- **Defect (reproduced):** any signed-in user, candidates included, could call `JobSeedService.seedRealUkJobs()`, which
  inserts 25 postings, 10 `job_sources` and 10 companies attributed to real employers with made-up board URLs. The
  endpoint ignored `app.seed.uk-jobs.enabled`, which only the startup path checked.
- **Scope correction:** `JobSeedService` is `@Profile("local")`. Under `SPRING_PROFILES_ACTIVE=prod` (the Dockerfile
  default and the staging template) the bean does not exist, so the endpoint answered `200 SEEDER_NOT_AVAILABLE` and
  wrote nothing. The exposure was any deployment running the `local` profile, where the flag defaults to `true`.
- **Fix:** `SecurityConfig` restricts `/api/v1/jobs/seed-uk` to `OPERATOR`/`ADMIN` (403 for candidates and
  workers). `seedRealUkJobs()` now refuses with `SeedingDisabledException` when the flag is false, before any
  database access, so every caller is bound. The controller maps that refusal to `409 SEED_UK_JOBS_DISABLED`.
- **Tests:** `JobSeedServiceFlagGateTest` (2), `SeedUkEndpointAuthorizationIT` (4, flag on: candidate 403, worker 403,
  unauthenticated 401, all with row counts unchanged; operator 200 inserts 25/10/10 as the positive control), and
  `SeedUkEndpointDisabledFlagIT` (3, flag off: startup wrote nothing, operator 409, candidate 403, nothing inserted).
  Both ITs run under the real `local` profile so the seeder exists.
- **Mutation:** M1, role rule removed → 3 failed. M2, flag guard removed → 2 failed. Both removed (the original
  behaviour) → 5 failed, including a candidate seeding with the flag off. All were restored cleanly.
- **Verification:** full backend `mvn -B verify` **BUILD SUCCESS**: Surefire **2165** run, 0 failed, 6 skipped;
  Failsafe **530** run, 0 failed, 7 skipped (PostgreSQL 16 Testcontainers, cross-process worker and Chromium E2E
  18/18). Two earlier attempts failed for reasons outside this change. One had no `worker/node_modules`, so 13
  cross-process E2E tests failed. The other stopped on a `PostingLivenessServiceTest` timing flake, which then
  passed 3 out of 3 times in isolation.
- **Recommendation (not done; needs owner approval):** remove the endpoint. The frontend never calls it, the startup
  path already seeds a local database, and it puts made-up URLs for real employers into the shared catalogue.
- **Still open (P2):** the on-demand path does not check maintenance mode; only the startup path does.

---

## P1 — Stage 3G Operator Decision & Provisioning Pack (2026-11-29) — **NO-GO; DECISIONS AND 12-ITEM TRACKER READY FOR SIGNATURE; STARTUP REAL-EMPLOYER SEED GATED**

**Evidence:** `docs/STAGE_3G_OPERATOR_DECISION_AND_PROVISIONING_PACK.md` (baseline `f3d15ba`, CI run `46280565866` 4/4).

- **Decision sheet:** D1, D2, D3, P1 and P2, each with authority, approval evidence and what it unblocks. None is signed.
- **Tracker:** the 12 checklist items with their original wording. All 12 are `Open` (no evidence); items 7 and 8 are
  not required for the first test. There are eight evidence conditions for GO.
- **P1 FOUND & FIXED (staging contract):** `JobSeedService` inserts 25 real-employer postings at startup on a fresh
  database (`app.seed.uk-jobs.enabled` defaults to true), so staging could not be attested synthetic-only. The
  contract now requires `APP_SEED_UK_JOBS_ENABLED=false`, and the seed SQL refuses a database the seed has touched.
  Test plus mutation check.
- **P1 OPEN (not fixed; production too):** `POST /api/v1/jobs/seed-uk` lets any signed-in user insert those
  real-employer postings, ignoring the flag. On-demand discovery endpoints are not stopped by configuration; in
  Stage 3G they are controlled by procedure only.
- **Missing information:** the people in each role, the hostname, the window, the hosting provider, the
  production-fingerprint holder, the persona.

---

## P1 — Stage 3G Execution Package (2026-11-29) — **OPERATOR INPUTS DEFINED; ONE STAGING-CONTRACT GAP FIXED; EXTERNAL VALIDATION STILL `NO-GO`**

**Evidence:** `docs/STAGE_3G_EXECUTION_PACKAGE.md` (`integration/wave-3`, baseline `75f6f86`, PR `#21` `OPEN` / `DRAFT`).

- **Operator items:** 10 of the 12 checklist items are needed for the first journey. Items 7 (portal account) and 8
  (mailbox) are not. None exists yet. Each item now has a named owner and a template where one applies.
- **P1 FOUND & FIXED (staging contract):** migration V028 seeds an enabled public Greenhouse board on a 15-minute cron,
  and the discovery scheduler is on by default. A staging backend would therefore have polled a real employer's board
  into the pipeline where the journey enables standing auto-apply. `staging_config.js` now requires
  `APP_DISCOVERY_SCHEDULER_ENABLED=false` (`DISCOVERY_SCHEDULER_NOT_DISABLED`), with a test and a mutation check.
- **Decisions:** D1 → operator SQL source row (recommended); D2 → defer, Track stays `Unverified`; D3 → exact host only.
  Two new sign-offs: P1 (no language-model key on staging) and P2 (build the scenario driver locally before
  authorisation). All five await a human.
- **Journey:** four synthetic vacancies on the fixture and at most two submissions (scenario rows 8, 9, 13, 15).
- **Still open:** the staging scenario driver (proven missing; gated on D1 and P2); every external step.

---

## P1 — Stage 3I Phase 9.4 Dedicated ATS Upload Boundary Hardening (2026-11-29) — **CLOSED PHASE 9.3 DEDICATED-ATS RESIDUALS; MUTATION-VERIFIED; EXTERNAL VALIDATION STILL `NO-GO`**

**Evidence:** `docs/STAGE_3I_PHASE_9_4_DEDICATED_ATS_UPLOAD_BOUNDARY_HARDENING.md` (`integration/wave-3`, PR `#21` `OPEN` / `DRAFT`, applied above `6764b93f1eca88ccadaa631827010f69607bf53c`).

- **Dedicated-ATS cross-origin upload boundary CLOSED (`plan.js`, `artifact_policy.js`, `upload_redirect_sentinel.js`, `browser_worker.js`, `AshbyExecutionPlanService`, `GreenhouseExecutionPlanService`):**
  - Scoped `resolveAuthorizedUploadOrigins` per ATS without wildcards: `GREENHOUSE` (`https://boards.greenhouse.io` <-> `https://job-boards.greenhouse.io`), `ASHBY` (`https://jobs.ashbyhq.com` -> `https://api.ashbyhq.com`), `WORKDAY` / `ZOHO_RECRUIT` / `LEVER` (exact plan target tenant/region origin only). Strict `normalizeAuthorizedOrigin` validation rejects wildcards, userinfo, non-HTTPS (unless explicit test loopback), private/IP literals, paths, and non-443 ports (`INVALID_AUTHORIZED_UPLOAD_ORIGIN`).
  - Upgraded `BrowserSentinelHub` (`browser.newBrowserCDPSession()`) and per-page CDP fallback to enforce `uploadRequestDecision` at `requestStage: 'Request'` alongside `redirectDecision` at `requestStage: 'Response'` across pages, popups, cross-origin OOPIF iframes, `navigator.sendBeacon`, Dedicated Workers, and SharedWorkers — blocking direct cross-origin document uploads, spoofed MIME binaries, and `protectedDocuments` smuggling to unrecognized origins while preserving authorized ATS uploads, telemetry JSON, and bodyless `301`/`302`/`303` redirects.
- **Dedicated-ATS magic-byte / signature integrity parity CLOSED (`worker.js`, `browser_worker.js`, `artifact_policy.js`):**
  - Enabled `assertArtifactAcceptable` magic-byte validation unconditionally in `worker.js:materializeArtifacts` / `downloadArtifact` and via shared `BrowserWorker.#assertDedicatedArtifactAcceptable` across `GREENHOUSE`, `ASHBY`, `WORKDAY`, `ZOHO_RECRUIT`, and `LEVER` before `setInputFiles`, preserving SHA-256 checksum and `isPathWithinRoot` sandbox containment checks.
  - Replaced invalid non-PDF mock byte fixtures in `worker/test/{ashby,greenhouse,lever,workday,zoho_recruit}.test.js` with valid `%PDF-1.4` bytes without weakening checks.
- **Verification & Mutation:** Mutation checks M1 (Request-stage bypass -> `3/3` failed) and M2 (signature bypass -> `2/2` failed) passed and were restored cleanly. Worker `dedicated_ats_upload_security.test.js` **10/10**, `upload_fidelity.test.js` **25/25**, full worker `npm test` **453 tests (`452` passed, `0` failed, `1` Windows POSIX skip)**; targeted backend `mvn -B verify` **BUILD SUCCESS** (**Surefire 74/74, Failsafe 55/55** on PostgreSQL 16 Testcontainers + spawned Chromium E2E). Migrations `V001`–`V073` unchanged (`0` diff).
- **Remaining Residuals:** Client-side JS encrypting/slicing bytes below matcher thresholds before sending JSON/text remains out of scope; external validation remains **`BLOCKED / NO-GO`** (`0/12` Stage 3G items provisioned).

---

## P1 — Stage 3I Phase 9.3 Independent Adversarial Security Review (2026-11-29) — **5 P1 & 2 P2 BYPASSES FOUND, FIXED & MUTATION-VERIFIED LOCALLY; EXTERNAL VALIDATION STILL `NO-GO`**

**Evidence:** `docs/STAGE_3I_PHASE_9_3_INDEPENDENT_ADVERSARIAL_SECURITY_REVIEW.md` (`integration/wave-3`, PR `#21` `OPEN` / `DRAFT`, applied above `14c25e4a7930482ead17d4dc1922250be2bcf940`).

- **5 P1 DEFECTS FOUND, REPRODUCED IN REAL CHROMIUM & FIXED:**
  1. **`SharedWorker` complete bypass (`F1`):** `SharedWorker` bypassed both `UNIVERSAL` `context.route()` and dedicated-ATS per-page CDP (`2,249` bytes leaked over `307`). Closed by removing `SharedWorker` in init scripts + `BLOCKED_SHARED_WORKER` in `universal_form.js`, and upgrading `upload_redirect_sentinel.js` to `browser.newBrowserCDPSession()` (`BrowserSentinelHub`).
  2. **Dedicated-ATS `<form target="_blank">` popup async race (`F2`):** Popup form submission raced `context.on('page', ...)` before per-page `Fetch.enable` attached (`2,249` bytes leaked over `307`). Closed by pre-armed `BrowserSentinelHub`.
  3. **Stale CDP `ready(page)` cache & unguarded detach (`F3`):** Detached CDP sessions kept returning cached `true`; dedicated ATS never re-checked sentinel readiness before uploads or submits (`2,249` bytes leaked unguarded). Fixed with live detach/disconnect tracking, `Browser.getVersion` liveliness ping, and `#assertUploadSentinelReady(page)` prior to every dedicated-ATS upload and submit.
  4. **Spoofed-MIME / `.txt` cover-letter leak in `UNIVERSAL` (`F4`):** `carriesRawDocument` trusted `Content-Type`, allowing `text/plain` / `application/json` exfiltration of `.txt` cover letters (`89` bytes) and spoofed-MIME PDFs (`2,064` bytes). Fixed with `hasBinaryDocumentSignature` (`artifact_policy.js`) and `protectedDocuments` content matching (`universal_form.js`, `browser_worker.js`).
  5. **Submit-click `#retry` duplicate submission & SPA clear-on-upload duplicate uploads (`F5`):** Removed `this.#retry` around all four irreversible submit clicks (`GREENHOUSE`, `ASHBY`, `WORKDAY`, `UNIVERSAL`) and added live-DOM `docToken` + `handledUploadSignatures` deduplication across reveal passes and `UNIVERSAL_SUBMIT_CLICK`.
- **2 P2 DEFECTS FOUND, REPRODUCED & FIXED:**
  6. **Backend artifact pinning & cover-letter integrity (`F6`):** `AutomationController#pinnedArtifactVersion` failed to reject `selection.blocked()` and `ASHBY` cover-letter fallback; `packageFor` dynamically rebuilt drifted CV versions instead of enforcing `PACKAGE_DRIFT` (`409`) or serving the stored snapshot; `ExecutionPackageService.artifactBytes("cover-letter")` now verifies `content_sha256`; `coverLetterArtifactKind` now validates normalized URI path rather than substring matching.
  7. **`Location` header parsing & dedicated sandbox path parity (`F7`):** `redirectDecision` / `validateRedirectLocation` now fail closed on multiple `Location` headers, userinfo URLs, whitespace-only values, and control characters; `isPathWithinRoot` sandbox containment added across Zoho, Ashby, Lever, and Workday upload helpers.
- **Verification & Mutation:** All 5 worker/backend mutation checks failed against their target bypasses and were restored clean. Final post-fix local verification: `upload_fidelity.test.js` **25/25**, full worker `npm test` **443 tests (`442` passed, `0` failed, `1` Windows POSIX skip)**, backend `mvn -B clean verify` (PostgreSQL 16 Testcontainers) **BUILD SUCCESS** (**Surefire 2,163 run, 0 failures, 6 skipped; Failsafe 523 run, 0 failures, 7 skipped**, including `CrossProcessAutonomousApplyE2EIT` **18/18**). Migrations `V001`–`V073` unchanged (`0` diff).
- **Remaining Residuals & Gate:** Dedicated-ATS non-redirecting cross-origin direct uploads / `302`/`303` drops remain outside `NO_BODY_FORWARDING`; dedicated-ATS lacks magic-byte signature enforcement due to mock text fixtures (`ashby.test.js`, `greenhouse.test.js`); DOM-script JS transforming file slices before exfiltration remains out of scope; local fixtures only (`NO-GO` for external portals).

---

## P1 — Stage 3I Phase 9.2 Secure Native Upload Redirects (2026-11-29) — **UPLOAD-REDIRECT LEAK FIXED & PROVEN; ARTIFACT VERSION PINNING FIXED; RAW-BLOB SUPPORTED; EXTERNAL VALIDATION STILL `NO-GO`**

**Evidence:** `docs/STAGE_3I_PHASE_9_CONTROLLED_EXTERNAL_VALIDATION_READINESS.md` §14 (`integration/wave-3`, PR `#21` `OPEN` / `DRAFT`).

- **P1 FOUND & FIXED — documents could be forwarded off the employer's site by an upload redirect:**
  - **Measured first:** a natively sent upload answered by 307/308 delivered the whole document to another origin,
    because Playwright never routes the redirect.
  - **Fix:** the upload redirect sentinel (`upload_redirect_sentinel.js`) intercepts every response at the Response
    stage over CDP and judges each redirect hop before Chromium follows it.
    - UNIVERSAL plans (`STRICT_ORIGIN`): no 3xx off the employer origin.
    - Dedicated ATS plans (`NO_BODY_FORWARDING`): no 307/308 that changes origin.
  - **Fail-closed rules:** native uploads are refused without an armed sentinel, and raw document bodies are pinned to
    the employer origin at every hop.
  - **Proof:** `upload_fidelity.test.js`, 16 tests, real Chromium, three origins. Every redirect scenario (307, 308,
    302, 303, a form navigation, the A→B→C and A→A→B chains, metadata and private addresses) sends B and C zero bytes;
    native and raw-Blob uploads stay byte-identical. A control proves the leak without the sentinel; the mutation check
    fails all 8 redirect tests.
- **P2 FOUND & FIXED — the artifact endpoint did not enforce the package-pinned version:** an older CV or an
  unapproved draft letter for the same application could be served. It now serves only the pinned version and kind
  (404 `ARTIFACT_VERSION_NOT_PINNED`). Covered by `CrossProcessAutonomousApplyE2EIT#phase92_…`, with a mutation check.
- **Raw-Blob uploads:** supported (the body is exposed in full and replayed byte for byte), now origin-pinned, and
  tested.
- **Residuals:**
  - P2 — dedicated-ATS uploads from cross-origin iframes or workers are outside the sentinel's CDP session;
  - dedicated-ATS 302/303 cross-origin redirects are allowed (the body is dropped);
  - non-document bodies are unchanged;
  - local fixture proof only.
- **CI:** implementation commit `524dc3f`, run
  [46237327644](https://github.com/kirankumarJADA/job-agent/actions/runs/46237327644), all 4 jobs succeeded (backend
  Surefire 2,160 / Failsafe 522, 0 failures; worker 434/434; frontend 492; Cloudflare email worker 25 + 8).

---

## P1 — Stage 3I Phase 9.1 PDF Cover-Letter Selection → Upload Proof (2026-11-29) — **GAP #5 CLOSED LOCALLY; 2 P1 DEFECTS FOUND & FIXED; EXTERNAL VALIDATION STILL `NO-GO`**

**Evidence:** `docs/STAGE_3I_PHASE_9_CONTROLLED_EXTERNAL_VALIDATION_READINESS.md` §13 (`integration/wave-3`, PR `#21` `OPEN` / `DRAFT`).

- **Proven, real processes:** Spring Boot, PostgreSQL 16, a spawned worker, Chromium and a local fixture. A cover letter
  created through the real correction and approval APIs is selected, packaged, downloaded and re-verified, attached to
  the "Cover Letter" input, and received by the fixture **byte for byte**: 11,595 bytes, SHA-256
  `390a47cd…57515dc` expected and received. This is `CrossProcessAutonomousApplyE2EIT#phase91_A…G`, 7/7: happy path,
  wrong kind and MIME spoof, tampered storage, cross-candidate substitution, field isolation, storage loss, and
  retry/duplicate safety.
- **P1 FOUND & FIXED — PDF letters could never be approved or submitted (UNIVERSAL):** approval preconditions and
  standing authorisation re-verified every letter as the plain-text kind. They now verify the kind the package URL names
  (`ExecutionPackageService.coverLetterArtifactKind`).
- **P1 FOUND & FIXED — every file upload through the UNIVERSAL guard arrived with 0 bytes (CV and cover letter):**
  replaying intercepted multipart bodies drops file contents. Same-origin file uploads now go natively (still behind the
  egress proxy), and cross-origin file uploads are refused (`upload_fidelity.test.js`, 4 tests, with a negative control
  and a mutation check).
- **Residuals:**
  - P2 — redirect hops on same-origin file uploads are no longer walked by the guard (the egress proxy still blocks
    non-public addresses).
  - P2 — raw-Blob uploads are untested.
  - Robin's own evidence cannot observe step-1 file uploads.
  - Local fixture only; no real employer portal.

---

## P1 — Stage 3I Phase 9 Controlled External Validation Readiness (2026-11-28) — **EXTERNAL VALIDATION `NO-GO` (0 / 12 authorisation & provisioning items exist); 2 SAFE LOCAL FIXES; 3 OPERATOR DECISIONS OPEN**

**Evidence:** `docs/STAGE_3I_PHASE_9_CONTROLLED_EXTERNAL_VALIDATION_READINESS.md` (`integration/wave-3`, PR `#21` `OPEN` / `DRAFT`).

- **Authorisation gate:** none of the twelve items exists. That includes the written permission, an operator-owned host,
  the staging stack, the secrets and production-secret separation, host egress rules and the teardown record. Items were
  checked by name and presence only. The harness still fails closed (exit 2, `AUTHORISATION_RECORD_ABSENT`, 15/15 BLOCKED),
  and nothing external was contacted.
- **Gate defects FOUND & FIXED (`staging/harness`):**
  - lenient `Date.parse` accepted `"REPLACE-ISO-8601"` (year 8601) and free text as timestamps, and rolled impossible
    dates such as `2026-02-31` forward (the latter was found in this phase's own security review);
  - `"REPLACE"` passed as an operator, approver, label, CV and teardown mechanism;
  - the CLI never supplied the production-secret deny-list, so reuse could not be detected;
  - `stagingDatabaseFingerprint` was optional;
  - the contract treated a missing `ROBIN_WORKER_SESSION_KEY` as a warning, although the worker refuses to start without it.

  All are now strict and fail closed. The mutation check fails 5/14 on the old code.
- **SSRF FOUND & FIXED (`OurOwnWebScraper`):** the always-enabled primary URL-discovery provider used a bare JDK client
  with automatic redirects and no `AddressGuard`. It followed links taken from fetched content (sitemap `<loc>`,
  `rel=next`, job-like links) to any address. It now goes through the pinned `SafeHttpClient`, so every URL and hop is
  checked and pinned. `OurOwnWebScraperSsrfTest` has 7 tests, including socket-level evidence (0 requests reach a local
  service, with a positive control) and real JDK hostile DNS.
- **Correction to Stage 3G:** an operator-only job-creation API exists (`POST /api/v1/discovery/ingest`); what is missing is
  a way to register a `job_sources` row for an arbitrary host (decision **D1**).
- **Still open:**
  - the staging driver (after authorisation and D1);
  - the UNIVERSAL sandbox-verified receipt (decision **D2**; no migration needed);
  - host-level worker egress (deployment);
  - the PDF cover-letter E2E (completable locally);
  - SSO sibling hosts (decision **D3**);
  - the acknowledgement-email path (`TRUSTED_AUTHSERV_IDS = ""` on the deployed router);
  - fixed-host fetchers not yet on `SafeHttpClient` (lower risk).
- **Migrations:** `V001`–`V073` unchanged; no `V074`.

---

## P1 — Stage 3I Phase 8 Cross-Process Autonomous Apply Readiness & Lifecycle Gaps (2026-11-28) — **PHASE 8 GAPS REMEDIATED & VERIFIED CROSS-PROCESS ON `integration/wave-3` (UNMERGED); EXTERNAL VALIDATION `NO-GO`**

**Evidence:** `docs/STAGE_3I_PHASE_8_CROSS_PROCESS_AUTONOMOUS_APPLY_READINESS.md` (`integration/wave-3`, PR `#21` `OPEN` / `DRAFT`; commit `52fd00dd`, CI run `46159971337` 4/4 `success` + full local `mvn -B verify` with PostgreSQL 16 Testcontainers & Chromium).

- **Real cross-process E2E proven (`CrossProcessAutonomousApplyE2EIT`, 9/9 pass locally & on Linux CI):** Real Spring Boot (`RANDOM_PORT`) + PostgreSQL 16 Testcontainers + spawned `node src/worker.js` subprocesses + real headless Playwright Chromium against `cross_process_fixture_server.mjs` verify Scenarios A–H, prohibited-declaration halts, unknown-question pause, pre-fence revocation recovery, duplicate-worker/application exclusion, post-fence crash quarantine, unreachable-fence fail-closed behavior, off-origin domain refusal, CAPTCHA handoff/resume, forged/off-origin evidence refusal, and apply-time posting liveness + withdraw-vs-fence concurrency.
- **Explicit opt-in standing autonomous submission (`StandingAutoApplyPolicy`, `StandingAuthorizationService`, `ApprovalRulesController`, `PreSubmitAuthorizationService`, `JdbcReceiptTrustStore`):** Disabled by default (`standingAutoSubmit.enabled = false`). When opted in under `CONTROLLED_AUTO`, Pass-1 prepared plans cleanly promote to `PREPARED` (`STANDING_AUTO_SUBMIT`) only when strict eligibility, permitted role, standing min score, daily submit cap, package integrity, liveness, and duplicate checks pass, and strict approval receipts require both `STANDING_SUBMIT_AUTHORIZED` and the candidate's own opt-in `APPROVAL_RULE_UPDATED` audit record.
- **Forged / off-origin completion refusal (`SubmissionCompletionService`):** Rejects `UNPARSEABLE` / unknown-schema payloads, missing `evidenceSha256` on v2 evidence, mismatched `attemptCorrelation`, and missing/off-origin `finalOrigin` at `/complete` with `422 RECONCILIATION_REQUIRED` and `0` `submission_evidence` rows (`applications.status != APPLICATION_SUBMITTED`), while `ReceiptReconciliationIT` (`14/14`) continues verifying read-time digest/hop downgrades (`ATTEMPT_RECORDED`).
- **Residual Phase 6 P2/P3 items closed:**
  - **SSRF-safe apply-time posting liveness:** `PostingLivenessService` + `SafeHttpClient.forGuard` + `AddressGuard.allowingLoopbackForTesting` check `deleted_at`/`ARCHIVED` and (when `app.automation.liveness-check-enabled=true`) distinguish `LIVE`, `CLOSED`, `UNSAFE_TARGET`, and conservative `INCONCLUSIVE`.
  - **Strict auto-apply matching:** Fixed `"REQUIRED"`/`"SPONSORSHIP_REQUIRED"` bug across `HardFilterService` and `JobMatchService` and wired `HardFilterService#evaluateStrict` into `AutoApplyBatchService`, `ApplicationDecisionService`, `StandingAuthorizationService`, and `PreSubmitAuthorizationService`.
  - **Pre-fence withdrawal classification (`P3`) & prohibited declarations:** Pre-fence `AUTHORIZATION_REFUSED` (`clicked: false`) returns cleanly to `AWAITING_APPROVAL`; mandatory certification/legal/background/terms checkboxes flag `PROHIBITED_DECLARATION` and halt autonomous submission cleanly.
  - **TRACK scope honesty:** `ApplicationTrackingService#view` exposes `reconciliationScope` (`EMAIL_AND_RECEIPT_ONLY`, `employerPortalPollingSupported: false`).
  - **Loopback handoff test compatibility:** `AtsHandoffService` & `HandoffController` permit `http://` on explicit loopback hosts only when `app.sandbox.allow-local-test-hosts=true`.
- **Migrations & Gate:** `V001`–`V073` remain byte-identical (`0` diff). External validation, live employer portals, and production deployment remain **`BLOCKED / NO-GO`** pending Stage 3G authorization and provisioning.

---

## P1 — Stage 3I Phase 7 Pre-Submit Authorization Fence Parity (2026-11-28) — **LEGACY-ADAPTER P1 FENCE GAP REMEDIATED ON `integration/wave-3` (UNMERGED); EXTERNAL VALIDATION `NO-GO`**

**Evidence:** `docs/STAGE_3I_PHASE_7_PRE_SUBMIT_AUTHORIZATION_FENCE_PARITY.md` (`integration/wave-3`, PR `#21` `OPEN` / `DRAFT`).

- **Shared backend pre-submit authority (`PreSubmitAuthorizationService` + `AutomationController#step`):** All four submit-capable adapters (`GREENHOUSE`, `ASHBY`, `WORKDAY`, `UNIVERSAL`) now converge on one transactional, row-locked backend authorization fence (`PRE_SUBMIT_ATTEMPTING`) immediately before irreversible browser submission, enforcing worker authentication (`machineOrLocalDev`), plan/application/job/profile binding, employer domain / `currentUrl` origin consistency, non-submit adapter rejection (`ZOHO_RECRUIT`, `LEVER`, `INSPECTION`), live `ApplyReadinessService` + `ApplyDocumentSelector` + `ExecutionPackageService` package integrity, standing auto-apply / eligibility rules (`HardFilterService`, `user_approval_rules`, `work_eligibility`), and fail-closed `503` behavior when backend verification dependencies are unavailable or in maintenance mode.
- **Symmetric invalidation & candidate withdrawal (`AutomationPlanRepository` + `ApplyPackageGuard`):** Removed the `planType = 'UNIVERSAL'` filter on `invalidateApproval` so running pre-fence plans across `GREENHOUSE`, `ASHBY`, `WORKDAY`, and `UNIVERSAL` all withdraw `submit_approved=false` atomically. Added candidate `POST /api/v1/automation/plans/{id}/withdraw-approval` plus `ApplyPackageGuard` invalidation hooks on `ApplicationStatusService` (`WITHDRAWN`/`FAILED`), `PreferencesController#update`, `ApprovalRulesController#put` (disabled/tightened threshold), and `ProfileController#updateProfile` (`workEligibility` changes).
- **Worker fence parity (`BrowserWorker.#acquireBackendPreSubmitFence` + `worker.js`):** Extracted one shared pre-click fence helper invoked before browser click across `#runRealSubmitClick` (`GREENHOUSE`), `#runAshbySubmit` (`ASHBY`), `#runWorkdaySubmitClick` (`WORKDAY`), and `#runUniversalSubmitClick` (`UNIVERSAL`), plus `#hasBackendPreSubmitAttempt(plan)` crash-recovery short-circuiting in the execution loop for all four adapters, `reportPlanStep` 409 error code forwarding, automatic `stepsReporter` attachment on injected runners in `executePollCycle`, and fail-closed `PRE_SUBMIT_AUTHORIZATION_UNAVAILABLE` whenever `stepsReporter` is omitted.
- **Migrations:** `V001`–`V073` are byte-identical (`0` diff); no `V074` migration required.
- **CI `46099578732` Failure Repair (`d7662f0` -> post-`d7662f0` repair):** Baseline Phase 7 push `d7662f0` passed `cloudflare-email-worker`, `worker`, and `frontend`, and failed 23 backend Failsafe ITs in run `46099578732` (22 `PreSubmitFenceParityIT` `403`s from legacy `X-Worker-Token` header instead of `Authorization: Bearer <token>`, plus 1 `UniversalBrowserE2EIT:858` lock-wait marker mismatch). Repaired strictly without weakening production auth (`PreSubmitFenceParityIT` switched to `Authorization: Bearer <WORKER_TOKEN>` + negative missing/wrong/legacy-header rejection tests; `PreSubmitAuthorizationService#loadAndLockContext` annotated with `/* pre-submit-authorization-lock */` and matched by `UniversalBrowserE2EIT.awaitLockWait("pre-submit-authorization-lock")`).
- **Residual & Gate:** No real employer portal has been exercised. External validation remains **`BLOCKED / NO-GO`** until Stage 3G operator authorization, synthetic staging, and secrets are provisioned.

---

## P1 — Stage 3I Phase 6 Independent Verification (2026-11-27) — **P1 FIXES REPRODUCED; 1 NEW P1 FOUND & FIXED (UNIVERSAL); LEGACY-ADAPTER P1 REMEDIATED IN PHASE 7; EXTERNAL VALIDATION `NO-GO`**

**Evidence:** `docs/STAGE_3I_PHASE_6_INDEPENDENT_VERIFICATION_AND_INTEGRATION_AUDIT.md` (`integration/wave-3`, not merged; PR `#21` `OPEN` / `DRAFT`). PostgreSQL 16 `*IT` suites were run locally in this phase as well as in CI.

- **A1 identity lifecycle and A3 OTP isolation: VERIFIED** by a new test, `CloudflareTrustedAuthOtpIT#stage3iPhase6_…`.
- **A2 managed-mail retention: VERIFIED after 2 fixes** (`ManagedMailRetentionConcurrencyIT`, 6 tests with real row locks):
  - a concurrent `/resolve` loser got 404 instead of the active lease. This needed two fixes: CI exposed a second interleaving, where the winner commits between the loser's Path A and Path B, which the first fix missed. It is now covered on both paths and proven with a forced interleaving test plus a mutation check;
  - the retention sweep used the JVM clock instead of the database clock.
- **A4 redaction: VERIFIED after fixes.** Backend `LogScrubber` missed credential headers (`x-api-key`, `x-auth-token`, `proxy-authorization`, CSRF), unquoted `key: value` secrets, numeric `code:` values and bare JWTs; worker `scrubString` missed numeric `code:` values and bare JWTs. `ROBIN_WORKER_SESSION_KEY` fails closed: verified.
- **A5 (P1-5) SSRF pinning: PROVEN at the socket level** with a JDK hostile-DNS resolver SPI, 0 attacker connections and a positive control (`SafeHttpClientTransportPinningTest`). `AddressGuard` also refused too few address classes: TEST-NET, Teredo and discard prefixes, and NAT64/6to4 addresses embedding a private IPv4. Fixed, with 53 cases.
- **A6 mailbox authorization: VERIFIED after a fix.** A missing binding failed open; it now returns 503 and an audit.
- **P2-7 FIXED:** Universal `submittedIdentity` now comes from the prepared package's `profileFacts`, carries a `source` provenance and keeps `BROWSER_OBSERVED`. **P2-8 FIXED:** a SUBMITTED plan always represents the application in TRACK (`TrackPlanSelectionIT`).
- **NEW P1 FOUND & FIXED (UNIVERSAL):** an approval withdrawn after the worker claimed the submit pass, but before the `PRE_SUBMIT_ATTEMPTING` fence, did not stop the click. The fence now requires `submit_approved` under a plan-row lock, and `invalidateApproval` withdraws RUNNING pre-fence approvals. Proven on real PostgreSQL in both lock orders, with a mutation check.
- **Worker navigation race FOUND BY CI & FIXED:** `inspectLiveFormDom` threw `Execution context was destroyed` when a navigation committed mid-inspection, which aborted the run. It now retries the read-only inspection on the settled page, at most 3 times and for navigation errors only.
- **Still open (as of Phase 6 baseline; legacy-adapter P1 resolved in Phase 7 above):**
  - **P1 (Resolved in Phase 7)** — Greenhouse, Ashby and Workday lacked a backend pre-submit fence; now enforced across all four submit-capable adapters (`GREENHOUSE`, `ASHBY`, `WORKDAY`, `UNIVERSAL`).
  - **P2** — no cross-process worker-plus-backend end-to-end test; no apply-time posting liveness check; hard filters are lenient on missing data; employer status comes from email only.
  - **P3** — a withdrawn-approval fence is reported as reconciliation.
- **Gate:** auto-apply never submits; every real submission needs `approve-submit` plus `prepare-submit` for that application. No real employer site has been exercised. External validation remains **`BLOCKED / NO-GO`**. No migration was added; `V001`–`V073` are untouched.

---

## P1 — Stage 3I Phase 4 Audit Findings (`P1-1`–`P1-6`, `P2-1`–`P2-6`) — **REMEDIATED IN STAGE 3I PHASE 5 (`V073`, NOT MERGED); EXTERNAL VALIDATION STILL BLOCKED (`NO-GO`)**

**Evidence:** `docs/STAGE_3I_PHASE_4_INDEPENDENT_SECURITY_INTEGRATION_AUDIT.md` & `docs/STAGE_3I_PHASE_5_CRITICAL_SECURITY_REMEDIATION.md` (`integration/wave-3`, PR `#21` remains `OPEN` / `DRAFT`). Local suites pass (`mvn test`: `2,051 run, 0 failures, 6 skipped`; `worker test`: `404 run, 403 passed, 1 skipped`; `cloudflare-email-worker`: `25/25`; `phase20`: `8/8`; `frontend`: `491/491` + `vite build`); PostgreSQL 16 `*IT` suites run via GitHub Actions `mvn -B verify` on push.
- **P1-1 FIXED (`RegistrationIdentityService`, `V073`, `UniversalBrowserPlanService`, `WorkdayExecutionPlanService`, `MailboxVerificationController`, `browser_worker.js`, `worker.js`):** Stopped `resolveApplicationContactEmail` pre-inserting `applicant_identities`, widened `account_status` (`PENDING`|`ACTIVE`|`DISABLED`), added `prepareForAccountCreation`, added worker-only `POST /registration-identity/confirm`, and kept `existing: false` while `PENDING`.
- **P1-2 FIXED (`ManagedMailRetentionJob`):** Transactional `TransactionTemplate` batches with `FOR UPDATE SKIP LOCKED` + outer `WHERE` re-checks, `reserved_until = null` on expiry, active-lease guard on 30-day metadata deletion, terminal `EXPIRED`/`RELEASED` `mailbox_verifications` age-out, and `VERIFICATION_CODE` subject/body scrubbing.
- **P1-3 FIXED (`EmailController`, `EmailIntelligenceService`, `ManagedInboundService`):** Retired candidate/legacy `/api/v1/emails/verification/extract` and `/{id}/resolve` (`403`/`410`), added `CLOSED_SESSION_STATES` + `MAILBOX_CONNECTOR` `sender_authentication` guards, and scrubbed OTPs/links from `emails.subject` on managed-connector / `VERIFICATION_CODE` messages.
- **P1-4 FIXED (`LogScrubber`, Logback converters, `logback-spring.xml`, `secret_redaction.js`, `universal_confirmation.js`, `store.js`, `worker.js`, `browser_worker.js`):** Wired `LogScrubber` converters + Logstash JSON decorator into Logback; expanded JS redaction (numeric JSON, `activation_code=`, `sig`/`jwt`/`sid`/`pin`, `Error`/object recursion, `serverRejected.errorMessage`); removed default plaintext `identity.email` fallback in `StateStore`; fail-closed startup check without 32-byte `ROBIN_WORKER_SESSION_KEY` (`assertWorkerSessionKeyConfigured`); clean lease release & unwind on navigation errors.
- **P1-5 FIXED (`AddressGuard.checkAndResolve`, `SafeHttpClient.JdkTransport` / `PinnedTunnel`):** Single-lookup DNS resolution per hop socket-pinned via loopback TLS/HTTP tunnel preserving native JDK `HttpClient` TLS/SNI/SAN verification without second DNS resolution.
- **P1-6, P2-1..P2-6 FIXED:** Resolved effective `applications.account_session_id` when `sessionId` is omitted and enforced `EmployerCredentialService.bindingFor` (`409` non-running / `403` unbound domain) across `/mailbox-verification/*` (`registration-identity`, `/confirm`, `/resolve`, `/release`); added `V073` active-lease partial unique index + Postgres `now()` deadlines + `AuditLogWriter` telemetry + `/release` `reserved_until` expiry check (`409`) + `usableAddressForAutomatedVerification()`; fixed `JobDiscoveryService`/`OutboxProcessor`/`BenchmarkRunner`/`SchedulerDatabaseGuard`/`TestcontainersContextCleanupListener` lifecycle guards; hardened worker `SessionVault.save` order, `409`-tolerant `confirmLease`, `universalSignupSucceeded` persistence, and `ACCOUNT_VERIFY_OTP` redirect guards.
- **Phase 6 update:** `P2-7` and `P2-8` are now **FIXED**, and P1-1…P1-6 were independently reproduced (see the Phase 6 entry above).
- **Still Deferred (Non-Blocking for Phase 5 Scope) & Gate Decision:** `P2-7` (`ApplicationReceiptService.extractIdentity` Universal `profileFacts` fallback), `P2-8` (`TrackRepository.snapshotParts` ordering), `P3-1`–`P3-5` polish, plus all Stage 3G external provisioning gates (`TRUSTED_AUTHSERV_IDS`, `ROBIN_WORKER_SESSION_KEY`, deployed synthetic staging fixture/driver, written operator authorisation, live Cloudflare routing verification) remain open. Controlled external validation and PR `#21` merge remain **`BLOCKED / NO-GO`**.

---

## P0 — Managed Mail (Cloudflare / Mailgun) DKIM authentication bypass & `dkimDomain` aliasing in TRACK receipts — **REMEDIATED ON `integration/wave-3` (Stage 3I Phase 0 + Phase 1 + Phase 3, 2026-11-26/27), NOT YET MERGED/DEPLOYED**

**Original Evidence (`4fe3642` on `integration/wave-3`):**
1. `cloudflare-email-worker/src/mime_parser.js:39-48` extracted `Authentication-Results` without verifying a trusted receiver `authserv-id`, took only the first matching header, and fell back to treating any `DKIM-Signature` header presence as `dkim=pass`.
2. `ManagedInboundService.java` copied `message.senderDomain()` (the unauthenticated `From:` domain) into `SenderAuthentication.dkimDomain` and passed `null` for `dmarc`.
3. `track/ReceiptVerificationPolicy.java` checked `fromDomain` alignment against `dkimDomain` without server-owned employer-domain binding.

**Remediation (`docs/STAGE_3I_PHASE_0_RECEIPT_TRUST_SECURITY_REMEDIATION.md`, `docs/STAGE_3I_PHASE_1_MULTI_CHANNEL_RECEIPT_ARCHITECTURE.md`):**
- Removed the `DKIM-Signature` existence fallback in `cloudflare-email-worker/src/mime_parser.js`, bound `Authentication-Results` strictly to explicit `TRUSTED_AUTHSERV_IDS` (topmost header only, conflicting headers fail closed), and forwarded extracted `dkimDomain` (`header.d`/`header.i`), `dmarc`, `authServId`, `authTrusted`, and `authConflict`.
- **Stage 3I Phase 1 `message.headers` follow-up:** Updated `cloudflare-email-worker/src/index.js` and `mime_parser.js` so `worker.email` derives authentication verdicts (`spf`, `dkim`, `dkimDomain`, `dmarc`, `authServId`, `authTrusted`, `authConflict`) **exclusively** from Cloudflare's documented `ForwardableEmailMessage.headers` interface (`message.headers.get('authentication-results')`), ignoring sender-injected auth headers in `message.raw` and failing closed when `message.headers` is missing/untrusted/conflicting, while continuing to parse MIME body and standard headers from `message.raw`.
- Removed `message.senderDomain()` aliasing in `ManagedInboundService.java`, wired `app.managed-mail.cloudflare.trusted-authserv-ids` in `application.yml` aligned with `cloudflare-email-worker/wrangler.toml` (`TRUSTED_AUTHSERV_IDS`, both fail-closed empty by default), and hardened `CloudflareInboundParser` to require explicit `"authTrusted": true` alongside valid `dkimDomain` and `authServId`.
- Added `EmployerDomainPolicy` (`track/ReceiptVerificationPolicy.java`, `TrackRepository.java`, `TrackEvidenceRecorder.java`) binding verified email receipts to employer corporate registrable domains, vetted ATS notification domains, or server-configured `app.track.vetted-sender-mappings`.

**Remaining deployment/operational condition:** Deployments relying on Cloudflare Email Routing DKIM verification must configure matching `TRUSTED_AUTHSERV_IDS` / `app.managed-mail.cloudflare.trusted-authserv-ids` (e.g. `mx.cloudflare.net`) and verify live Cloudflare Edge `Authentication-Results` delivery once authorized; live Cloudflare Email Routing delivery has **not** been tested in Stage 3I Phases 0–3 (Stage 3I Phase 3 added separated readiness reporting `transportReadiness` / `senderAuthenticationReadiness` / `employerVerificationReadiness` so UI and operators see loudly when automated OTP verification is paused due to empty `trusted-authserv-ids`, while `CloudflareInboundParser` drops ambiguous `From:` fallback to `envelopeSender` and untrusted `spf: pass`, `ManagedMailVerificationProvider` enforces `auth_trusted = true` + DKIM alignment + keyset pagination, and `EmailIntelligenceService` skips `body_text` retention for Managed Mail OTP messages). PR `#21` remains `OPEN` / `DRAFT` (not merged to `master` or deployed).

---

## P1 — Universal receipt verification & evidence trust architecture (Stage 3H → Stage 3I Phases 0–3, 2026-11-26/27) — **PARTIALLY REMEDIATED (Phases 0–3 IMPLEMENTED ON `integration/wave-3`, NOT MERGED; Phase 4 and live validation open)**

**Evidence:** `docs/STAGE_3H_UNIVERSAL_RECEIPT_VERIFICATION_ARCHITECTURE_AUDIT.md`, `docs/STAGE_3I_PHASE_0_RECEIPT_TRUST_SECURITY_REMEDIATION.md`, `docs/STAGE_3I_PHASE_1_MULTI_CHANNEL_RECEIPT_ARCHITECTURE.md`, `docs/STAGE_3I_PHASE_2_DURABLE_RECEIPT_LINKING_IMPLEMENTATION.md`.

**Gate 0B–0F Remediations Implemented ON `integration/wave-3`:**
- **Approval attestation mismatch:** `JdbcReceiptTrustStore.STRICT_APPROVAL_SQL` now includes `'UNIVERSAL_SUBMIT_APPROVED'` while keeping `'UNIVERSAL'` excluded from `track/receipt/ReceiptVerificationPolicy.ALLOWED_ATS_PLATFORMS`.
- **Level B / `RECONCILIATION_REQUIRED` conflation:** `ApplicationReceiptService.SubmissionReceipt`, `frontend/src/types.ts`, contract fixtures, and `SubmissionReceiptModal.tsx` now distinguish clean `BROWSER_OBSERVED` (`confirmed = false`, `reconciliation.required = false`) from genuine `RECONCILIATION_REQUIRED` / tampered evidence errors.
- **Managed Mail visibility:** `ApplicationTrackingService.mailboxConnected()` now recognises active, domain-configured `managed_mail_addresses` entries (`status = 'ACTIVE'`) for the owning profile and fails closed when disabled/misconfigured.
- **Timeline projection gaps:** Added `UNIVERSAL_FORM_REVIEWED`, `UNIVERSAL_SUBMIT_APPROVED`, `UNIVERSAL_SUBMIT_APPROVAL_REFUSED`, `UNIVERSAL_SUBMIT_QUEUED`, `AUTOMATION_PLAN_SUBMITTED`, and `AUTOMATION_PLAN_RECONCILIATION_REQUIRED` to `TrackRepository.PROJECTED_AUDIT_ACTIONS` and `TrackTimelineMapper#fromAudit`.
- **Worker Universal evidence hardening:** `worker/src/universal_confirmation.js` now shares `greenhouse_evidence.js` validation (`isDisqualifiedIdentifier`, `sanitizeContainerHtml`, `sanitizeEvidenceText`, `canonicalJson`), drops `data.id`, disqualifies `MOCK-*`/`REQ-*`/internal IDs and negative/generic banners, and emits canonical `robin-submission-evidence-v1` payloads.

**Stage 3I Phase 1 Architecture Completed (`docs/STAGE_3I_PHASE_1_MULTI_CHANNEL_RECEIPT_ARCHITECTURE.md`):**
- Formalised the 5-level evidence trust model (`ATTEMPT_RECORDED`, `BROWSER_OBSERVED`, `EMPLOYER_EMAIL_VERIFIED`, `SANDBOX_VERIFIED`, `EMPLOYER_STATUS_RECONCILED`), unified 7-channel ingestion contract, deterministic correlation + `TrackVocabulary`-reusing reconciliation state machine, additive `V071+` schema proposal (`V001`–`V070` untouched), and 15-scenario adversarial test plan.

**Stage 3I Phase 2 Implemented ON `integration/wave-3` (`docs/STAGE_3I_PHASE_2_DURABLE_RECEIPT_LINKING_IMPLEMENTATION.md`):**
- **V071 `application_receipt_links`:** additive, append-only correlation decisions linking each employer receipt to its application and, when Robin submitted it, to the plan and `submission_evidence` row; both original confirmation references, channel, provider, receipt fingerprint, evidence digest, evidence time + source, submission anchor + source and skew allowance are stored. One current row per receipt (unique root + unique supersede); isolation trigger rejects cross-profile/cross-application rows; UPDATE and direct DELETE refused; fail-closed schema precheck; historical receipts backfilled `V071_BACKFILL` / `NOT_ASSESSED` only. `V001`–`V070` byte-identical; V069 `submission_receipts` unchanged and still sandbox-only.
- **Reconciler progression (`track-reconcile-v2`):** Robin's own submission is now an ordinary signal, so a verified C1 acknowledgement advances a SUBMITTED application to ACKNOWLEDGED and confirmed Level D evidence advances it further; rejection/withdrawal end progress without erasing the submission record; conflicts take priority (NEEDS_REVIEW); results are order-independent (inputs sorted, total tie-break). Level B stays `Applied — not verified` with no mandatory review item; sandbox receipts are labelled `(sandbox)`.
- **`SUBMISSION_REFERENCE_CONFLICT`:** a VERIFIED acknowledgement whose reference differs from intact, worker-recorded browser evidence (or matches another application's) needs review and is never counted as verified; candidate confirm/reject resolves it through the existing receipt review and appends a superseding link row.
- **Temporal policy (`track-temporal-policy-v1`, `track-receipt-policy-v2`):** acknowledgements are checked against the PRE_SUBMIT_ATTEMPTING fence time (else the strict submit-approval time, else the candidate's reported submission date) with a 5-minute skew; earlier → UNVERIFIED + `RECEIPT_TEMPORAL_CONFLICT`; future beyond skew → REJECTED; no provider-assigned time → never VERIFIED.
- **Universal evidence `robin-submission-evidence-v2`:** correlation, redirect chain (host + status), final origin, identifier source, per-document upload proof (`FILE_PART_OBSERVED` / `ATTACHED_NOT_CONFIRMED` / `NOT_ATTACHED` / `NO_FIELD`), personal-data redaction and a canonical self-digest re-derived by the backend (`CanonicalJson.java`, cross-language contract fixture); off-origin redirect hops, missing `finalOrigin`, unknown `schemaVersion` values (`Kind.UNKNOWN_VERSION`), and unparseable payloads (`Kind.UNPARSEABLE`) fail closed (`clean = false`); v1 and schema-less JSON object historical evidence still accepted.
- **UI truthfulness & conflict consistency:** `ApplicationsPage` `SubmittedPlanNotice` renders green only for live employer-verified `CONFIRMED` (`!sandbox`), showing amber for `BROWSER_OBSERVED`/`ATTEMPT_RECORDED`, sky for sandbox, and red for `CONFLICTING`; `TrackStatusPill` and `ApplicationTrackPanel` consistently style conflicts red and sandbox receipts sky (never emerald/forest).

**Stage 3I Phase 3 Implemented ON `integration/wave-3` (`docs/STAGE_3I_PHASE_3_MANAGED_APPLICATION_EMAIL_AND_OTP_IMPLEMENTATION.md`):**
- **V072 bounded verification lease & Cloudflare trust columns:** additive migration `V072__managed_mail_verification_lease_and_auth.sql` (`V001`–`V071` untouched) adds `dkim_domain`, `dmarc_result`, `auth_serv_id`, `auth_trusted`, bounded reservation metadata (`reserved_for_application_id`, `reserved_for_session_id`, `reserved_at`, `reservation_expires_at`, `reservation_token_sha256`) on `managed_inbound_messages`, and `status` (`RESERVED|CONSUMED|RELEASED|EXPIRED`), `reserved_until`, `reservation_token_sha256` on `mailbox_verifications`. `/resolve` acquires a bounded recoverable lease without erasing `content_encrypted` before employer submission succeeds; `POST /confirm` consumes permanently and erases `content_encrypted`; `POST /release` returns the message cleanly on rejection/crash; `ManagedMailRetentionJob` expires overdue leases and protects active leases.
- **Private application email & Universal sign-up boundaries:** `RegistrationIdentityService` eliminates the `alreadyRegistered` check-then-insert race, fails closed on disabled identities or active DB errors without swapping personal email, and checks `ROBIN_MANAGED` active status; `IdentityService` refuses overwriting `ROBIN_MANAGED` emails; `ApplyController` maps `ManagedMailboxNotReadyException` -> `409 MANAGED_MAILBOX_NOT_READY` on `/package` and adds explicit `POST /api/v1/apply/applications/{id}/universal-account`; `UniversalBrowserPlanService` propagates normalized `employerDomain`, open `sessionId`, and `accountCreationAuthorized=false` by default; `BrowserObservationPolicy` requires non-null matching `(planId, applicationId, jobId)`.
- **Worker Universal sign-up, OTP/link resume & secret hygiene:** `BrowserWorker` handles email OTP / same-origin links + `/confirm` / `/release`, explicit `accountCreationAuthorized` sign-up + confirm-password + auth switching without duplicating existing accounts, `SessionVault` AES-256-GCM identity (`identity.enc`) & cookie (`session.enc`) persistence across Universal pause/resume, `ApprovalRequiredError` -> `HUMAN_REQUIRED` pause handling in `executePollCycle`, and `secret_redaction.js` scrubbing of `?code=`, `?key=`, `?magic=`, `?email=`, `?username=`.
- **UI readiness clarity:** `RobinMailboxCard` renders separated transport, sender authentication, and employer verification readiness and displays an amber alert when Cloudflare transport is active while automated verification is paused (`TRUSTED_AUTHSERV_REQUIRED`).

**Still open (Stage 3I Phase 4 audit residuals — see P1 entry above & `docs/STAGE_3I_PHASE_4_INDEPENDENT_SECURITY_INTEGRATION_AUDIT.md`):**
- Stage 3I Phase 4 independent audit on `2a762af` identified **6 P1**, **8 P2**, and **6 P3** findings blocking Stage 3G external validation until resolved in Stage 3I Phase 5.
- Future Outlook/IMAP/webhook adapters (`ExternalMailboxProviders.Outlook`/`Imap` remain fail-closed stubs; no employer webhook endpoint exists); `WEBHOOK_CONNECTOR` channel not added.
- A browser cannot observe multipart file bytes (Chromium omits them even with route interception), so document upload proof tops out at `FILE_PART_OBSERVED`; files uploaded by a separate request on an earlier page are reported `ATTACHED_NOT_CONFIRMED`, never as sent.
- Applications Robin never attempted and the candidate gave no submission date have no temporal anchor (`NO_SUBMISSION_ANCHOR`): only the future-dated rule applies.
- `UNIVERSAL` remains excluded from trusted receipt policy (no Level C2 for Universal). Universal receipts used to return an empty `submittedIdentity` (`P2-7`); this was **fixed in Stage 3I Phase 6**, where the identity comes from the prepared package's `profileFacts` and is labelled as prepared by Robin, not as the employer's copy. C1 depends on mailbox connectors whose live delivery is unverified (see the P0 and Stage 3G entries).
- Receipts recorded before V071 keep `policy_version = track-receipt-policy-v1`; ones verified without a provider time are now shown as not verified at reconcile time.

---

## P2 — Robin's own submission mirror was read as a candidate report — **FIXED AT READ TIME ON `integration/wave-3` (Stage 3I Phase 2, 2026-11-26)**

**Evidence:** `AutomationController#markApplicationSubmitted` mirrors a real submission onto the pre-8.3 application status (`STATUS_CHANGED`, actor `worker`, `payload.event_key = automation.real_submit[.start]:<planId>`). The V038 `application_events_guard` trigger classifies every non-email `STATUS_CHANGED` row as `CANDIDATE_REPORTED`. Before Phase 2 the reconciler returned early for SUBMITTED plans, hiding it; once Robin's submission became an ordinary signal, a browser-observed submission read `Applied — reported by you` (found by `ReceiptReconciliationIT`).

**Fix:** `TrackRepository#snapshotParts` ignores `STATUS_CHANGED` rows whose `event_key` starts with `automation.` (Robin's submission is represented by its plan and evidence). Historical rows are not rewritten and V038 is unchanged; the trigger still mislabels these rows for any other reader of `application_events.classification`.

---

## P1 — Controlled external validation (Stage 3G) — **BLOCKED: no operator authorisation (2026-11-26)**

**Evidence:** `docs/STAGE_3G_CONTROLLED_EXTERNAL_VALIDATION.md`. Repository configuration, deployment docs and environment names contain no authorisation record, no staging hostname and no sandbox allow-list; the harness (`staging/harness/run.mjs`) refuses with `AUTHORISATION_RECORD_ABSENT` and records all 15 matrix scenarios as external BLOCKED. No external host was contacted and no external submission occurred.

**Prepared (not deployed):** one shared synthetic fixture (`staging/universal-employer-fixture/src/app.js`, also used by local tests), a Cloudflare Worker + Durable Object package with host gate, admin-token diagnostics/teardown, HSTS and data expiry, a staging configuration contract, and the authorisation-gated harness.

**Still open:** operator authorisation and provisioning; the staging scenario driver/seeding contract; UNIVERSAL verified-receipt design; host-level egress policy; backend AddressGuard connection pinning; SSO sub-domain policy; PDF cover-letter end-to-end proof; `ROBIN_WORKER_SESSION_KEY` provisioning.

---

## P1 — Universal browser network isolation and credential scoping (Stage 3E SEC-1 … SEC-8) — **IMPLEMENTED ON `integration/wave-3` (Stage 3F), NOT MERGED**

**Evidence:** Stage 3E (`docs/STAGE_3E_EXTERNAL_VALIDATION_READINESS_AUDIT.md`) demonstrated live bypasses of the worker's `page.route` guard (WebSocket, Service Worker, popup), no DNS-rebinding protection, plaintext `storage.json` sessions, and a `/employer-credentials/resolve` endpoint without employer-domain binding.

**Fix (Stage 3F, `docs/STAGE_3F_SECURITY_HARDENING_IMPLEMENTATION.md`):** connection-level loopback egress proxy (DNS resolved and pinned by the worker, private/metadata/special ranges refused), context-level guard with WebSocket routing, Service Workers blocked, popups closed, no plaintext session files (optional encrypted vault), exact-host credential binding to the application's job/plan host with an active run, 10 MiB artifact cap, cross-origin header stripping, URL redaction.

**Still open:** proven only against local fixtures and injected DNS answers; no authorised external test environment exists, so external validation (Stage 3G) remains blocked; host-level egress control is not deployed; backend `AddressGuard` fetches still resolve before connecting.

---

## P0 — Workday capability was overstated — **FIXED IN MERGED MASTER BASELINE**

**Evidence:** the former `AtsCapabilityRegistry.WORKDAY` row reported form-filling capability even though `WorkdayExecutionPlanService` only verifies a saved credential against the real sign-in page and does not reach or fill the application form.

**Fix:** commit `610d574` sets the Workday form/submission dimensions to `NONE`, so the API returns `SIGN_IN_READINESS_ONLY`. The fix is included in merged master. This source-level correction does not prove a real Workday application submission; Robin does not claim that capability.

---

## P1 — Phase 20 managed-mail production verification remains open

A real inbound email (2026-11-03) reached Cloudflare → Worker → Render → Postgres, was encrypted and appeared in Robin. Unit/integration tests also cover signature verification, replay protection and deduplication.

**Still not production-proven:** live candidate tenant isolation, live duplicate webhook redelivery/idempotency, association of a received message to the correct specific application, actual automatic OTP extraction/use in a supported employer verification flow, and the complete recruiter-communication lifecycle. A single real email or an isolated Testcontainers run does not prove these live flows. See `ROBIN_PHASE20_VERIFICATION.md` §5 (status matrix) and §6.0–§6.4 (operator procedures).

Encryption-key continuity and the initial end-to-end delivery are resolved; do not conflate that with full Phase 20 closure.

---

## P0 — Production database write outage (opened 2026-11-05 00:57 UTC; root cause confirmed 2026-11-06) — **HISTORICAL INCIDENT RECORD**

**Status note (2026-11-17):** this is retained as historical incident evidence, not asserted as the current live production condition on 2026-11-17. Do not infer current database health or write availability from this historical entry. The operational backup-first migration work and later production database cutover are recorded in the separate database migration/operations documents; in this repository, `ROBIN_DB_MIGRATION_PHASE2_PLAN.md` holds the plan and its dated execution records through 9 Nov 2026 (including the Render backend suspension on 7 Nov, §10.13), and the production-cutover branch merged to `master` as `c2ffe8d` on 16 Nov 2026.

**Historical evidence (public `/actuator/prometheus` counters since the 2026-11-05 00:22 UTC deploy; no logs available to that review):**
- `POST /api/v1/auth/firebase/session`: 500 `UncategorizedSQLException` on all 5 attempts — two invalid-token probes (whose only write is the audit-row insert) and three of the operator's real page loads. The SPA swallows this failure (`AuthContext` falls back to the bearer token), so the UI looks healthy.
- `POST /api/v1/automation/plans/claim-next` (worker poll; a `SELECT … FOR UPDATE SKIP LOCKED` plus one `UPDATE`): 204 ×52 early after the deploy, then 500 `UncategorizedSQLException` ×128; between 00:55:51 and 00:57:08 UTC it failed 7 times and succeeded 0 times.
- Every GET observed returns 200; `/actuator/health` (db `UP`) only proves connectivity.

**Impact while it lasts (as recorded 2026-11-05):** new sign-ups cannot be provisioned (only the exchange creates accounts); the automation worker cannot claim plans; inbound managed mail cannot be stored — the webhook's first statement is an insert, so it answers 503 and Cloudflare retries until its retry window ends; any user write in the UI fails.

**Root cause (confirmed 2026-11-06): Supabase Free-plan read-only mode.**

- The project's disk is fixed at 2 GB.
- Supabase switches the database to read-only at 95 % disk use and switches it back automatically below 95 %. Read-only queries on 6 Nov returned `default_transaction_read_only = on` with source `configuration file`.
- Writes therefore succeed only in short windows. In between they fail, which per Supabase's docs raises SQLSTATE `25006`, a class Spring cannot categorise.
- The disk filled after the discovery surge that began on 2 Nov: about 60,000 jobs and about 774,000 outbox rows.
- The Render log line itself has not been read.

The organisation's grace period was recorded (2026-11-06) as ending on 12 Nov 2026. The evidence and the backup-first migration plan are in `ROBIN_DB_MIGRATION_PHASE2_PLAN.md` §0–§1.

---

## P2 — Errors on public endpoints reach anonymous callers as 401 (opened 2026-11-05)

**Evidence (recorded 2026-11-05):** `GET /actuator/does-not-exist` answers 401 `"instance":"/error"`, and the failing session exchange above answered anonymous callers 401 *"Authentication is required"* instead of 500: the error dispatch to `/error` is not permitted, so any 4xx/5xx raised inside a `permitAll` endpoint is replaced by the entry point's 401. It hid this incident from an unauthenticated probe (an authenticated browser saw the real 500). Permitting the `ERROR` dispatch would make failures legible but would also let anonymous callers tell missing paths (404) from protected ones (401) — a deliberate trade-off to decide, not a one-line fix.

**Status (2026-11-17):** recorded as an observability/API error-reporting concern; current behavior requires fresh verification before treating it as active.

---

## Resolved — Firebase revocation hardening deployed (2026-11-05 00:22 UTC, `f3204f0`)

**Historical deployment record (2026-11-05):** Render served `f3204f0` (`/actuator/info` `deployment.commit`); bearer-authenticated requests worked on the fresh JVM, so revocation lookups succeeded with the production service account. The session-exchange failure is tracked under the P0 above. This is not a statement of the current production deployment.

---

## Resolved (was P1) — Firebase revocation hardening was on `master` but not deployed (opened 2026-11-04)

**Evidence (2026-11-04):** `a442f9b`/`484c5c5` (revocation-aware verification, session isolation) and `e3f19c4` (revocation-lookup fault classification, deleted-account session termination) change `backend/src/main`. Render's `/actuator/info` still reports `build.time` `2026-11-03T21:20:48.844Z`, which predates all three, and nine later pushes produced no new build — Render auto-deploy is evidently off. Production therefore still accepts revoked/disabled-account bearer tokens for as long as their signature is valid.

**Fix:** operator triggers a manual Render deploy of current `master`, then confirms `deployment.commit` in `/actuator/info` (added by `5cd8238`) equals `origin/master`. Procedure: `ROBIN_PHASE20_VERIFICATION.md` §3.4. Resolved by the 2026-11-05 deploy recorded above.

---

## P2 — Revocation is checked per bearer request only (opened 2026-11-04)

**Evidence (2026-11-04):** `FirebaseAuthenticationFilter` verifies with `checkRevoked=true` only when an `Authorization: Bearer` header is present. The SPA's `apiFetch` attaches one to every request, so normal traffic is checked; a request carrying only the session cookie is not, and stays valid until the in-memory session's idle timeout (Tomcat default, 30 minutes). Each checked request also costs one authenticated Identity Toolkit lookup — expect added per-request latency after the deploy above; measure it before deciding whether a short-TTL cache is warranted.

**Status (2026-11-17):** treat measured latency and session behavior as areas for current verification rather than assume the historical observation is unchanged.

---

## P2 — Receipts list answers a foreign application id with `200 {"items":[]}` (opened 2026-11-04)

**Evidence (2026-11-04):** `TrackController#receiptsList` → `ApplicationReceiptService.getAttempts` filters by `profile_id` and returns an empty list, whereas every other application-scoped GET answers 404. Not a leak (no foreign row is returned), but inconsistent; the isolation probe treats an empty owner-filtered list as a refusal.

**Status (2026-11-17):** current behavior should be verified before treating it as an active defect.

---

## P2 — Gmail-ingested mail is not threaded (opened 2026-11-04)

**Evidence (2026-11-04):** `GmailMessageMapper.fromApi` stores Gmail's API message id (not the RFC Message-ID) in `emails.message_id` and captures `threadId` without passing it on, so `In-Reply-To`/`References` threading (`131823a`) cannot match Gmail-ingested messages. Managed-mail (Cloudflare) replies are threaded. A Gmail design would key on `threadId` or store the RFC Message-ID alongside.

**Status (2026-11-17):** re-check the current Gmail mapper before scheduling a fix.

---

## Resolved — recruiter replies follow their thread (managed mail), `131823a`

Until `131823a` neither the Worker nor the backend read `In-Reply-To`/`References`, so a follow-up that did not repeat the job link or requisition fell to a weak, review-only match. Replies now carry a `THREAD_REPLY` strong signal when an earlier message of the same owner's thread is LINKED/CONFIRMED; proven by `CloudflareRecruiterLifecycleIT` scenarios 5 and 6. Worker redeployed 2026-11-04 23:36 UTC (version `579c2681…`); live effect still requires the Render deploy (`ROBIN_PHASE20_VERIFICATION.md` §3.4). *(Recorded 2026-11-04. The 2026-11-05 Render deploy of `f3204f0` includes `131823a` — `ROBIN_PHASE20_VERIFICATION.md` §3.4 — but live thread-reply behavior has not been exercised in production; see §6.4 there.)*

---

## P1 — Candidate document-fact validation hardening — **IMPLEMENTED, CI-VERIFIED AND MERGED (PR #11)**

The Phase 21 review found concrete weaknesses in the prior validator: experience years derived from earliest start year to present; numeric figures could match by digits alone despite a different unit/currency; work-authorisation statements were not compared against specific structured eligibility values; and a target employer/school/project/skill could be mistaken for a previous employer.

PR #11 (`phase21-candidate-knowledge-integrity`) addresses these and adds:
- merged work-month interval calculations that respect end dates and gaps;
- exact figure matching including unit/currency;
- explicit structured UK right-to-work and sponsorship contradiction blockers;
- prior-employer evidence limited to recorded work-experience employers;
- additional persisted profile evidence in cover-letter generation context;
- validator version `fact-validator-2`, with stale CV rejection in API/application packaging and explicit stale-state/revalidation handling in PREP.

**Test evidence:** PR #11 CI run #75 passed all four jobs on its recorded code head `cd668c6`. `DocumentFactValidatorTest` 13/13, `CoverLetterReviewTest` 8/8 and PostgreSQL-backed `PrepWorkflowIT` 7/7 passed. Full backend Surefire: 1,397 tests, 0 failures, 6 skipped; Failsafe: 272 tests, 0 failures, 25 skipped. These run #75 counts do not substitute for CI on the final branch head: the final PR head `0825275` passed CI run #122 on all four jobs (backend, browser worker, frontend, Cloudflare email worker); its per-suite counts are not restated here.

**Merge record:** PR #11 merged into `master` on 2026-11-17 as merge commit `199e051d908c552ee7bc6db283998fea85a394d6`, whose tree is identical to `0825275`; the push-triggered run #123 on `199e051` completed successfully. Phase 21 is now part of `master`. This is not a production deployment claim.

**Residual limitations:** the validator is bounded and cannot semantically prove every sentence. `USER_VERIFIED` means candidate-attested, not third-party verified. Employer/requirement extraction includes heuristics. Work eligibility is UK-shaped, not a global country-by-country rights engine. Textual unit/currency matching may reject equivalent formatting and needs future boundary/normalisation work. No aggregate CV factual-accuracy rate has been measured.

**Residual risks:** cover-letter prose remains LLM-generated and must be reviewed by the candidate; validation does not make it inherently reliable. CVs validated under `fact-validator-1` are intentionally stale and must be regenerated and reviewed (older cover letters revalidated) before application use. Skipped tests are not executed proof: run #75 skipped `UserDataIsolationIT` by its environment assumption, along with four live-ingestion tests. No production deployment of Phase 21 is recorded, so its behavior on production data is unverified.

Full trace and limitations: `docs/ROBIN_PHASE21_VERIFICATION.md`.

---

## P1 — Cloudflare email worker CI coverage — **RESOLVED BY MERGED PR #10 (`6c3a72a`)**

PR #10 added a Node 22 GitHub Actions job that runs `npm test --prefix cloudflare-email-worker` — the fourth CI job, mirroring the `frontend`/`worker` pattern, that this entry originally called for. The merged workflow includes this gate. As recorded on 2026-11-04, it had passed on every `master` run since `6c3a72a` (runs #63, #81–#88); `b2be7e0` adds a step in the same job for the Phase 20 operator-probe tests. PR #11's final CI run #122 also passed this job. Keep the CI coverage status distinct from live production verification of the entire mail lifecycle.

---

## P1 — ATS submission is not yet production-verified

No ATS adapter is assigned `SUBMISSION_VERIFIED` by design. The registry's rules forbid real-employer test submissions. Greenhouse has a guarded submit path tested against fixtures, but this is not a verified production or candidate-owned sandbox submission. Any product messaging that implies submission has been independently confirmed would be false.

---

## P2 — Lever / Zoho Recruit: real submission is blocked or partial by design

Lever: hCaptcha is enforced in both the backend plan-type gate and browser worker plan validator. Zoho: identity-field filling is partial and most custom questions remain surfaced as gaps; no real submission occurs. Keep capability labels honest; do not remove safety gates to improve a raw ATS count.

---

## P2 — Workday account-creation verification is unknown

`AtsCapabilityRegistry` records that the real post-creation verification mechanism (OTP, link, or neither) has not been established. It is honestly labelled `PARTIAL`; resolve only with safe evidence before expanding Workday claims.

---

## P2 — Tsenta ATS-count inconsistency not reproduced

A direct check on 2026-11-03 found both `tsenta.com` and `help.tsenta.com` consistently claimed "30+ ATSes". Do not repeat the earlier "15+ vs 30+" inconsistency absent new evidence.

---

## Not yet independently gap-analysed

Discovery freshness/dedup accuracy, matching/ranking quality, hard-filter integrity under adversarial scores, broader CV factual-accuracy rates, automation-intelligence limits, review-before-send diff quality, UX/accessibility and commercial readiness remain unscored or only partially explored. Services existing in the codebase is not proof that their outputs meet the intended product standard. Follow the evidence passes in `ROBIN_BUILD_ROADMAP.md`.
