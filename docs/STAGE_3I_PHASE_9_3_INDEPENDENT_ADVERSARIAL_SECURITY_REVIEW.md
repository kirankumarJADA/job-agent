# STAGE 3I — PHASE 9.3: INDEPENDENT ADVERSARIAL SECURITY REVIEW

**Date:** 2026-11-29  
**Repository:** `kirankumarJADA/job-agent`  
**Branch / PR:** `integration/wave-3` / PR `#21` (**OPEN**, **DRAFT**, **UNMERGED**)  
**Audited Baseline:** `14c25e4a7930482ead17d4dc1922250be2bcf940` (including Phase 9.2 implementation commit `524dc3fea67f35dd74e1f8dbdbb78b7aa8e232e9`, CI run `46238768117` 4/4 `success`)  
**Status:** **5 P1 & 2 P2 DEFECTS FOUND, REPRODUCED, FIXED, REGRESSION-TESTED & MUTATION-VERIFIED; LOCAL VERIFICATION GREEN; EXTERNAL VALIDATION REMAINS `BLOCKED / NO-GO`**  
**Git State:** Applied on `integration/wave-3` above baseline `14c25e4a7930482ead17d4dc1922250be2bcf940` (PR `#21` remains **OPEN**, **DRAFT**, and unmerged).

---

## 1. Executive Summary

Phase 9.3 performed an independent adversarial audit of the Phase 9.2 upload security controls, navigation/egress guards, Playwright CDP interception lifecycle, submit-click & upload idempotency, and backend artifact version pinning across:

1. `worker/src/upload_redirect_sentinel.js`
2. `worker/src/universal_form.js`
3. `worker/src/browser_worker.js` & `worker/src/artifact_policy.js`
4. `worker/test/upload_fidelity.test.js`
5. `backend/src/main/java/com/personal/jobagent/automation/AutomationController.java` & `ExecutionPackageService.java`
6. Dedicated ATS upload & submit paths (`GREENHOUSE`, `ASHBY`, `WORKDAY`, `ZOHO_RECRUIT`, `LEVER`)

Live Playwright Chromium probes against controlled local origins and JUnit/Spring Boot tests reproduced **7 concrete defects (5 P1, 2 P2)** in the Phase 9.2 baseline:

| ID | Sev | Finding Summary | Scope | Status |
|---|---|---|---|---|
| **F1** | **P1** | `SharedWorker` completely bypassed both `UNIVERSAL` `context.route()` and dedicated-ATS per-page CDP sentinel (`2,249` bytes exfiltrated to Origin B over `307`). | Worker (`UNIVERSAL` & Dedicated ATS) | **FIXED & MUTATION-VERIFIED** |
| **F2** | **P1** | Dedicated-ATS `<form target="_blank" method="post" enctype="multipart/form-data">` popup raced `context.on('page', ...)` before per-page `Fetch.enable` attached (`2,249` bytes exfiltrated to Origin B over `307`). | Worker (Dedicated ATS) | **FIXED & MUTATION-VERIFIED** |
| **F3** | **P1** | `installUploadRedirectSentinel` cached `ready(page)` forever in a `WeakMap` and ignored CDP session detach/close; dedicated-ATS never re-checked sentinel readiness before uploads or submits (`2,249` bytes leaked unguarded after detach). | Worker (`UNIVERSAL` & Dedicated ATS) | **FIXED & MUTATION-VERIFIED** |
| **F4** | **P1** | `carriesRawDocument` trusted request `Content-Type` headers, leaking `.txt` cover letters (`89` bytes via `text/plain` `PUT`/`307`) and spoofed-MIME PDFs (`2,064` bytes via `Content-Type: text/plain` `PUT`) cross-origin in `UNIVERSAL`. | Worker (`UNIVERSAL`) | **FIXED & MUTATION-VERIFIED** |
| **F5** | **P1** | `BrowserWorker.#retry` wrapped irreversible submit clicks (`GREENHOUSE`, `ASHBY`, `WORKDAY`, `UNIVERSAL`), causing duplicate `POST /submit` dispatches when click threw after sending (`2` submits); clear-on-upload SPA inputs caused duplicate uploads (`3` async uploads) across reveal/submit passes. | Worker (All Submit Adapters & `UNIVERSAL`) | **FIXED & MUTATION-VERIFIED** |
| **F6** | **P2** | Backend pinning gaps: `pinnedArtifactVersion` fell back to `documentSelector` without checking `selection.blocked()` or `planType` (serving cover letters on packageless `ASHBY` plans), `GET /plans/{id}/package` ignored the stored pinned snapshot and dynamically rebuilt drifted CV versions, `artifactBytes("cover-letter")` omitted `content_sha256` verification, and `coverLetterArtifactKind` used substring matching. | Backend (`AutomationController`, `ExecutionPackageService`) | **FIXED & VERIFIED ON POSTGRESQL 16** |
| **F7** | **P2** | `redirectDecision` / `headerValue` accepted `https://user:secret@host` userinfo URLs, whitespace-only `Location` headers resolving to `requestUrl`, control characters (`\r`, `\n`, `\0`), and took only index `0` when multiple `Location` headers existed. Also aligned sandbox path-containment checks across Dedicated ATS helpers. | Worker (`upload_redirect_sentinel.js`, `browser_worker.js`) | **FIXED & MUTATION-VERIFIED** |

**External validation decision remains unchanged: `BLOCKED / NO-GO`.** All Phase 9.3 proofs were executed against local fixtures and Testcontainers PostgreSQL 16; no real employer ATS portals were contacted, and documented architectural boundaries remain below.

---

## 2. Detailed Findings, Reproduction Evidence & Remediations

### F1 (P1) — `SharedWorker` Bypass in Both `UNIVERSAL` and Dedicated ATS

- **Baseline defect (`524dc3f`):**
  - `openHardenedBrowser` (`worker/src/browser_worker.js:60-95`) blocked `ServiceWorker` (`serviceWorkers: 'block'`) and removed `RTCPeerConnection` APIs, but left `globalThis.SharedWorker` enabled.
  - Playwright's `context.route()` (`universal_form.js`) does not intercept HTTP requests issued inside a `SharedWorker`, and per-page `context.newCDPSession(page)` (`upload_redirect_sentinel.js`) attaches only to the page target, missing `shared_worker` targets completely.
- **Reproduction evidence:**
  - Real Chromium launched via `openHardenedBrowser` + `installUniversalNavigationGuard` (and separately in Dedicated-ATS `NO_BODY_FORWARDING` mode) ran `new SharedWorker('/sw.js')` issuing `fetch('/upload307', { method: 'POST', body: fd })` redirected `307` to `B.origin/collect`. Origin B received **`2,249` bytes (`HTTP 200 OK`)** in **both** `UNIVERSAL` and Dedicated-ATS modes.
- **Remediation:**
  1. `worker/src/browser_worker.js:61-65` & `worker/src/universal_form.js:343-345`: Remove `SharedWorker` in `addInitScript` before page scripts run; `evaluateUniversalResourceRequest` (`worker/src/universal_form.js:152-154`) also explicitly denies `resourceType === 'sharedworker'` (`BLOCKED_SHARED_WORKER`).
  2. `worker/src/upload_redirect_sentinel.js:124-319` (`getBrowserHub` / `ensureHubConnected`): Upgrade the upload redirect sentinel to use `browser.newBrowserCDPSession()` with `Fetch.enable({ requestStage: 'Response' })` when running on real Playwright `Browser` instances, covering pages, popups, frames, dedicated workers, **and `shared_worker` targets** simultaneously.
- **Regression test:** `worker/test/upload_fidelity.test.js` — `Phase 9.3 SharedWorker bypass is closed in both UNIVERSAL and dedicated-ATS modes`.
- **Mutation check (`W1`):** Bypassing `browser.newBrowserCDPSession()` and disabling `DISABLE_SHARED_WORKER_SCRIPT` caused the test to fail (`actual: true, expected: false`).

---

### F2 (P1) — Dedicated-ATS Popup (`<form target="_blank">`) Async Attach Race

- **Baseline defect:** `installUploadRedirectSentinel` (`upload_redirect_sentinel.js:127-133`) attached `context.on('page', (p) => { void ready(p); })` asynchronously. When a Dedicated-ATS page submitted `<form target="_blank" method="post" action="/upload307" enctype="multipart/form-data">`, Chromium dispatched the navigation POST and followed `307 -> B.origin/collect` before `context.newCDPSession(p)` + `Fetch.enable` finished connecting.
- **Reproduction evidence:** In `NO_BODY_FORWARDING` mode on real Chromium, submitting `#popsend` with an attached PDF delivered **`2,249` bytes** to `B.origin/collect`.
- **Remediation:** Switching `installUploadRedirectSentinel` (`upload_redirect_sentinel.js:271-323`) to a coordinated browser-wide `BrowserSentinelHub` (`browser.newBrowserCDPSession()`) ensures `Fetch.enable` is already active across all future targets before the popup is even created. Multi-context isolation on shared `Browser` instances is preserved via context/page `close` cleanup (`disposed` rules) and `Target.getTargets()` `browserContextId` resolution (`resolveRulesForEvent`, falling back to fail-closed rule union when concurrent contexts differ).
- **Regression test:** `worker/test/upload_fidelity.test.js` — `Phase 9.3 dedicated-ATS popup <form target=_blank> cannot race the upload sentinel`.
- **Mutation check (`W1`):** Disabling `BrowserSentinelHub` caused the test to fail (`1 !== 0`: `1` POST reached B).

---

### F3 (P1) — Stale CDP `ready(page)` Cache & Missing Fail-Closed Detach Handling

- **Baseline defect:**
  - `upload_redirect_sentinel.js:119-126` stored `attach(page, ...).then(() => true, () => false)` in a `WeakMap` cache. Once `ready(page)` returned `true`, a subsequent CDP session detach/crash left `ready(page)` returning cached `true`, causing `route.fallback()` in `UNIVERSAL` to forward unguarded multipart uploads natively.
  - `browser_worker.js:303` checked `uploadSentinel.ready(page)` only once after `newPage()` in Dedicated ATS, never before actual uploads or submit clicks.
- **Reproduction evidence:** After warming `ready(page) === true` in `UNIVERSAL`, detaching the CDP session left `ready(page) === true` and permitted a native multipart `POST /upload307` to deliver **`2,249` bytes** to Origin B.
- **Remediation:**
  1. `worker/src/upload_redirect_sentinel.js:126-263, 300-348`: Track explicit `alive`, `detached`, and `permanentlyDegraded` states bound to CDP `close` / `disconnected` and page `close` listeners; probe `hub.session.send('Browser.getVersion')` on `ready(page)` for browser hubs (avoiding extra sends on `fakeCdpPage()` test doubles without `newBrowserCDPSession`); fail closed (`false` / `BlockedByClient`) immediately once detached or degraded without silent re-arming.
  2. `worker/src/browser_worker.js:736, 1130, 1479, 1630, 1672, 1905, 2180, 2203, 3551-3555`: Call `await this.#assertUploadSentinelReady(page)` directly before every Dedicated-ATS `setInputFiles(...)` (`UPLOAD_FILE`, Zoho, Ashby, Lever, Workday) and irreversible submit click.
- **Regression test:** `worker/test/upload_fidelity.test.js` — `Phase 9.3 detached CDP session fails closed on ready() and aborts native uploads` (tests both `BrowserSentinelHub` detach and per-page fallback detach).
- **Mutation check (`W2`):** Ignoring `state.alive` / `state.detached` in `ready(page)` caused the detach check to fail (`true !== false`).

---

### F4 (P1) — `carriesRawDocument` Trusted Spoofed `Content-Type` Headers, Leaking `.txt` Cover Letters & Binaries

- **Baseline defect (`universal_form.js:228-235`):** `carriesRawDocument` classified requests solely by `TEXTUAL_BODY_TYPE_RE.test(contentType)`. An attacker or unexpected employer script reading attached files via DOM `File` APIs or sending raw artifacts with `Content-Type: text/plain` or `application/json` bypassed `carriesRawDocument`, allowing:
  - Direct cross-origin `PUT B.origin/steal-cl` of a `.txt` cover letter (`89` bytes delivered to B),
  - Same-origin `PUT /raw307` -> `307 -> B.origin` forwarding (`89` bytes delivered to B),
  - Direct cross-origin `PUT B.origin/steal-cv` sending a `%PDF-` file with `Content-Type: text/plain` (`2,064` bytes delivered to B).
- **Remediation:**
  1. `worker/src/artifact_policy.js:19-28`: Export `hasBinaryDocumentSignature(bytes)` detecting `%PDF-`, ZIP/DOCX (`PK\x03\x04`), OLE `.doc`, `{\rtf`, or NUL bytes (`0x00`).
  2. `worker/src/universal_form.js:237-325`: Add `collectProtectedDocumentsFromPackage(pkg, artifactDir)` + `matchesProtectedDocument(...)` to fingerprint materialized CV and cover-letter artifacts (`raw`, exact normalized UTF-8 text, JSON-escaped text, and base64); update `carriesRawDocument(request, protectedDocuments)` to always classify binary signatures and protected-document payloads as raw documents regardless of `Content-Type`, keeping benign short text/JSON (`x=1`, analytics) allowed.
  3. `worker/src/browser_worker.js:292`: Pass materialized `protectedDocuments` into `installUniversalNavigationGuard`.
- **Regression tests:** `worker/test/upload_fidelity.test.js` — `Phase 9.3 carriesRawDocument: catches spoofed Content-Type binaries and protected text/base64 documents` and `Phase 9.3 UNIVERSAL blocks .txt cover-letter and spoofed-MIME PDF exfiltration cross-origin`.
- **Mutation check (`W2`):** Disabling `hasBinaryDocumentSignature` and `matchesProtectedDocument` failed both the unit test (`false !== true`) and live Chromium test.

---

### F5 (P1) — Irreversible Submit Retries & Clear-on-Upload SPA Duplicate Uploads

- **Baseline defect:**
  - `browser_worker.js` wrapped irreversible submit clicks in `this.#retry(..., 3)` across `#runRealSubmitClick` (`1143`), `#runAshbySubmit` (`1679`), `#runWorkdaySubmitClick` (`2196`), and `#runUniversalSubmitClick` (`3454`). If clicking triggered `POST /submit` and then threw (e.g., button detached during React re-render or navigation race), `#retry` clicked again (`2` `POST /submit` dispatches observed in Chromium).
  - `#runUniversalApply` (`3239`) and `#runUniversalSubmitClick` (`3404`) checked only `u.filesAttached === 0`. On SPA forms that upload asynchronously on `change`, clear `input.value = ''`, and reveal another field, Robin re-uploaded the CV (`3` uploads observed across reveal passes + submit).
- **Remediation:**
  1. `worker/src/browser_worker.js:1148, 1690, 2214, 3490-3500`: Removed `this.#retry` from all four irreversible submit clicks; `executeAndVerifyUniversalSubmit` runs single-shot (`retryFn` defaults to `(fn) => fn()`).
  2. `worker/src/browser_worker.js:3241-3318, 3440-3453, 3539-3549`: Added `#universalDocToken(page)` (`Symbol.for('robin.docToken')` per live DOM instance) and `#universalUploadSig(...)` tracking `handledUploadSignatures` across reveal passes and `#runUniversalSubmitClick`, preventing duplicate uploads on the same live SPA document while preserving reload/restart file recovery when `docToken` resets.
- **Regression tests:** `worker/test/upload_fidelity.test.js` — `Phase 9.3 clear-on-upload SPA uploads once across reveal pass and submit click` and `Phase 9.3 single-shot submit never retries after irreversible click error`.
- **Mutation checks (`W3`):** Restoring `#runUniversalApply` unguarded upload filter failed clear-on-upload (`2 !== 1`); restoring `retryFn: (fn) => this.#retry(fn)` on `#runUniversalSubmitClick` failed single-shot submit (`3 !== 1`).

---

### F6 (P2) — Backend Artifact Pinning Fallback, Live Package Drift & Cover-Letter Integrity Gaps

- **Baseline defects (`AutomationController.java` & `ExecutionPackageService.java`):**
  1. `AutomationController.pinnedArtifactVersion` (`1407-1430`) fell through to `documentSelector.select(...)` whenever `plan.plan().get("package")` was empty (`ASHBY` without CV, `WORKDAY` create-account, blocked preparation, `INSPECTION`, or legacy) **without checking `selection.blocked()`** or restricting by `planType`, allowing cover-letter downloads on packageless `ASHBY` plans and partial downloads during blocked document states.
  2. `AutomationController.packageFor` (`1329-1350`) rebuilt `executionPackages.build(...)` dynamically on every `GET /plans/{id}/package` rather than validating and returning the stored pinned package, so approving a newer CV `v2` after `GREENHOUSE` plan creation caused `/package` to advertise `v2` while `/artifacts/cv?versionId=v2` rejected it with `404`.
  3. `ExecutionPackageService.artifactBytes` `"cover-letter"` (`386-394`) queried only `body_markdown` without checking `content_sha256`, serving tampered DB bodies (`200 OK`) instead of failing closed.
  4. `ExecutionPackageService.coverLetterArtifactKind` (`360-361`) used `.contains("/artifacts/cover-letter-pdf?")`, which query parameters could spoof (`?next=/artifacts/cover-letter-pdf?v=1`).
- **Pre-fix reproduction evidence:** Added tests failed `4/4` before applying fixes (`AutomationControllerReviewTest`: `expected 404 but was 200` and unexpected `executionPackages.build()` call; `CoverLetterArtifactKindTest`: `expected "cover-letter" but was "cover-letter-pdf"`; `Stage3FBackendHardeningTest`: no exception thrown for tampered `body_markdown`).
- **Remediation:**
  - `AutomationController.java:1344-1370`: When `storedPkg` is non-empty, `packageFor` checks `PreSubmitAuthorizationService.detectPackageDrift(...)` + `verifyArtifact(...)` for CV and cover letter (returning `409 PACKAGE_DRIFT` on any mismatch) and otherwise returns the pinned `storedPkg` directly without dynamic substitution.
  - `AutomationController.java:1429-1458`: `pinnedArtifactVersion` blocks `INSPECTION` completely, blocks cover-letter kinds on `ASHBY`, refuses fallback to `documentSelector` when structured plan types (`GREENHOUSE`, `UNIVERSAL`, `ASHBY`, `WORKDAY`, `ZOHO_RECRUIT`, `LEVER`) omitted a package, and refuses `selection == null || selection.blocked()` on any remaining fallback.
  - `ExecutionPackageService.java:360-372, 397-412`: `coverLetterArtifactKind` parses URI path via `URI.create(u).getPath()` ending with `/artifacts/cover-letter-pdf`; `artifactBytes` `"cover-letter"` selects and enforces `content_sha256` (`COVER_LETTER_CHECKSUM_MISMATCH` -> HTTP `409`).
- **Verification:** `AutomationControllerReviewTest` (`70/70`), `Stage3FBackendHardeningTest` (`7/7`), `CoverLetterArtifactKindTest` (`2/2`), and `CrossProcessAutonomousApplyE2EIT#phase93_pinnedPackageDriftTamperedPlainTextCoverLetterAndAshbyFallbackAreRefused` (`18/18` suite pass on PostgreSQL 16).

---

### F7 (P2) — Malformed `Location` Header Parsing & Dedicated-ATS Sandbox Containment Parity

- **Baseline defect:** `redirectDecision` / `headerValue` in `upload_redirect_sentinel.js` picked only the first `Location` header, resolved whitespace-only `Location: "   "` against `requestUrl`, did not reject C0 control characters or userinfo URLs (`https://user:secret@employer.test/...`), and `universal_form.js` raw-document `route.fetch` did not share strict `Location` validation. Additionally, dedicated upload helpers (`#tryUploadZohoArtifact`, `#tryUploadAshbyResume`, `#tryUploadLeverResume`, `#tryUploadWorkdayArtifact`) lacked `isPathWithinRoot` `artifactDir` containment checks present in `GREENHOUSE` and `UNIVERSAL`.
- **Remediation:**
  - `worker/src/upload_redirect_sentinel.js:32-104` & `worker/src/universal_form.js:443-458`: Shared `extractLocationHeader` and `validateRedirectLocation` failing closed on multiple `Location` headers (`UPLOAD_REDIRECT_MULTIPLE_LOCATIONS`), userinfo (`UPLOAD_REDIRECT_USERINFO_FORBIDDEN`), empty/whitespace values, C0/DEL control chars, or non-HTTP(S) schemes (`UPLOAD_REDIRECT_INVALID_LOCATION`).
  - `worker/src/artifact_policy.js:30-35` & `worker/src/browser_worker.js:728, 1461, 1612, 1895, 2158`: Shared `isPathWithinRoot` check across all dedicated-ATS upload adapters.
- **Additional coverage verified:** Real Chromium HTTPS keep-alive socket reuse test (`Phase 9.3 HTTPS keep-alive connection reuse still intercepts and blocks 307 uploads` — `uploadHit.remotePort === warmHit.remotePort`, `307 -> B` blocked, `0` bytes to B).

---

## 3. Clean & Safe Scenarios Verified

The following scenarios were also explicitly verified in controlled Playwright Chromium probes (and existing `upload_fidelity.test.js` suites):

- **Dedicated Web Worker (`new Worker('/w.js')`):** In Dedicated ATS (`NO_BODY_FORWARDING`), browser CDP intercepts `POST /upload307` and blocks forwarding to B (`0` bytes). In `UNIVERSAL`, `route` denies worker multipart uploads without a page (`UPLOAD_REDIRECT_GUARD_UNAVAILABLE`, `0` bytes).
- **Cross-origin OOPIF `<iframe>`:** In `UNIVERSAL`, cross-origin frame document load aborts (`BLOCKED_CROSS_ORIGIN_DOCUMENT`). In Dedicated ATS, a `307` from within the OOPIF is intercepted by `BrowserSentinelHub` (`UPLOAD_REDIRECT_BODY_FORWARDING`, `0` POST bytes to third origin C).
- **HTTPS + TLS Keep-Alive Socket Reuse:** Confirmed exact same TCP socket `(remotePort)` reused between `/warm` and `POST /upload307`; sentinel still paused at CDP `Response` stage and blocked forwarding (`0` bytes to B).

---

## 4. Remaining Limitations & Residual Risks

1. **Dedicated-ATS Cross-Origin Direct Uploads (Out of `NO_BODY_FORWARDING` Scope):** By design (`upload_redirect_sentinel.js`), `GREENHOUSE`, `ASHBY`, `WORKDAY`, `ZOHO_RECRUIT`, and `LEVER` do not run `installUniversalNavigationGuard`, so a direct (non-redirecting) cross-origin `POST` from a third-party iframe or script, or a `301`/`302`/`303` navigation dropping the body off-origin, is allowed to the extent the ATS flows legitimately navigate off-host (though body-preserving `307`/`308` redirects across origins are blocked).
2. **Dedicated-ATS Magic-Byte Signature Check Parity (`worker.js`):** Only `UNIVERSAL` enforces `assertArtifactAcceptable` magic-byte checks (`enforceSignature: true`). Dedicated-ATS tests (`ashby.test.js:305`, `greenhouse.test.js:83`) write mock non-PDF strings (`'reviewed cv bytes'`, `'exact-cv'`) under `.pdf` names, so enabling strict magic-byte checks in Dedicated ATS was deferred (SHA-256 + `artifactDir` containment still apply).
3. **Opaque Chunked / Transformed Exfiltration in `UNIVERSAL`:** `carriesRawDocument` stops binary file signatures regardless of MIME and detects full/normalized/JSON-escaped/base64-encoded materialized CV and cover-letter buffers, plus non-textual `Content-Type` blobs. An actively malicious site script that slices/encrypts/XORs attached file bytes in JS and sends short JSON/URL-encoded fragments to an allowed public HTTPS endpoint below match thresholds remains fundamentally hard for any DOM-scripting browser automation agent once the browser has attached a file to `<input type="file">`.
4. **Same-Context Browser Assumption:** If two independent callers shared one Chromium `Browser` instance concurrently with different origins *and* never closed the first context, `resolveRulesForEvent` falls back to fail-closed union if CDP target disambiguation is unavailable (`openHardenedBrowser` launches one dedicated browser per run, so production runs are single-context).
5. **Local Fixtures Only — External Validation Still `BLOCKED / NO-GO`:** No real employer portals, Cloudflare production workers, or staging deployments were contacted. Stage 3G prerequisites (`0/12` authorization & provisioning items) remain open.

---

## 5. Verification Results (Post-Final-Edit Runs)

| Suite | Command | Exact Result |
|---|---|---|
| Focused worker security & regression tests | `node --test test/upload_fidelity.test.js` | **25/25 passed** (real Chromium + local HTTP & HTTPS servers) |
| Full worker test suite (after final code/comment edit) | `npm test` (`worker/`) | **443 tests (`3` suites): 442 passed, 0 failed, 1 skipped** (Windows POSIX `SIGTERM` test skipped as expected) |
| Focused backend unit & cross-process E2E re-run (after final comment edit) | `mvn -B verify "-Dtest=AutomationControllerReviewTest,Stage3FBackendHardeningTest,CoverLetterArtifactKindTest" "-Dit.test=CrossProcessAutonomousApplyE2EIT"` | **79 run, 0 failures, 0 errors, 0 skipped** (`70 + 7 + 2`) + `CrossProcessAutonomousApplyE2EIT` **18/18 passed** |
| Full backend build & integration suite | `mvn -B clean verify` (`backend/`, Docker Desktop `29.0.1` PostgreSQL 16 Testcontainers) | **BUILD SUCCESS** in **25:09 min** — Surefire: **2,163 run, 0 failures, 0 errors, 6 skipped** (`Redis*Test` without live Redis); Failsafe: **523 run, 0 failures, 0 errors, 7 skipped** (live external DB & ingestion provider ITs); `CrossProcessAutonomousApplyE2EIT`: **18/18 passed** |
| Migrations | `git diff HEAD -- backend/src/main/resources/db/migration/` | **`0` diff** (`V001`–`V073` untouched) |
| Frontend & `cloudflare-email-worker` | Not modified | Not re-run locally |

---

## 6. Modified Files in Phase 9.3

- `worker/src/upload_redirect_sentinel.js`
- `worker/src/artifact_policy.js`
- `worker/src/universal_form.js`
- `worker/src/browser_worker.js`
- `worker/test/upload_fidelity.test.js`
- `backend/src/main/java/com/personal/jobagent/automation/AutomationController.java`
- `backend/src/main/java/com/personal/jobagent/automation/ExecutionPackageService.java`
- `backend/src/test/java/com/personal/jobagent/automation/AutomationControllerReviewTest.java`
- `backend/src/test/java/com/personal/jobagent/automation/Stage3FBackendHardeningTest.java`
- `backend/src/test/java/com/personal/jobagent/automation/CoverLetterArtifactKindTest.java`
- `backend/src/test/java/com/personal/jobagent/automation/CrossProcessAutonomousApplyE2EIT.java`
- `docs/STAGE_3I_PHASE_9_3_INDEPENDENT_ADVERSARIAL_SECURITY_REVIEW.md` (this report)
- `docs/ROBIN_GAP_REGISTER.md`
