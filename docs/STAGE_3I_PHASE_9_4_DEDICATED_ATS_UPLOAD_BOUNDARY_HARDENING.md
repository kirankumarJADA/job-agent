# STAGE 3I — PHASE 9.4: DEDICATED ATS UPLOAD BOUNDARY HARDENING

**Date:** 2026-11-29  
**Repository:** `kirankumarJADA/job-agent`  
**Branch / PR:** `integration/wave-3` / PR `#21` (**OPEN**, **DRAFT**, **UNMERGED**)  
**Baseline:** `6764b93f1eca88ccadaa631827010f69607bf53c` (Phase 9.3 baseline on `integration/wave-3`)  
**Status:** **REMEDIATED, REGRESSION-TESTED & MUTATION-VERIFIED; LOCAL VERIFICATION GREEN; EXTERNAL VALIDATION STILL `BLOCKED / NO-GO`**

---

## 1. Objective & Scope

Phase 9.4 closes the two remaining dedicated-ATS upload security residuals documented in Phase 9.3 (`docs/STAGE_3I_PHASE_9_3_INDEPENDENT_ADVERSARIAL_SECURITY_REVIEW.md` §4 & `docs/ROBIN_GAP_REGISTER.md`):

1. **Dedicated-ATS cross-origin upload protection (`GREENHOUSE`, `ASHBY`, `WORKDAY`, `ZOHO_RECRUIT`, `LEVER`):**
   - Inspect all five dedicated ATS upload and submission flows (`plan.js`, `AtsAdapters.java`, `AshbyAdapter.java`, `GreenhouseAdapter.java`, `browser_worker.js`, `*ExecutionPlanService.java`).
   - Identify legitimate cross-origin endpoints per ATS platform and enforce explicit, narrowly scoped origin authorization without wildcards or broad allowlists.
   - Block direct cross-origin document uploads (`multipart/form-data` file parts, raw/spoofed-MIME binary documents, `navigator.sendBeacon`, Dedicated/Shared `Worker`, cross-origin `iframe`, `<form>`/`<form target="_blank">` popups, and protected-document smuggling) as well as off-origin `307`/`308` forwarding, failing closed against unrecognized origins.
2. **Dedicated-ATS artifact integrity parity with `UNIVERSAL`:**
   - Enforce magic-byte / document-signature validation (`assertArtifactAcceptable`) consistently across `worker.js` (`materializeArtifacts` / `downloadArtifact`) and `browser_worker.js` (`#validateGreenhouseArtifacts`, `StepType.UPLOAD_FILE`, `#tryUploadZohoArtifact`, `#tryUploadAshbyResume`, `#tryUploadLeverResume`, `#tryUploadWorkdayArtifact`).
   - Preserve SHA-256 verification and `isPathWithinRoot` sandbox containment.
   - Replace invalid mock non-PDF fixtures in dedicated-ATS worker tests with valid `%PDF-1.4` test bytes without weakening any security check.

---

## 2. Dedicated ATS Upload Flow Audit & Authorized Origins

| Adapter | Page Host Identity (`plan.js`) | Upload & Submit Flow | Authorized Origins (`resolveAuthorizedUploadOrigins`) | Notes |
|---|---|---|---|---|
| `GREENHOUSE` | `https://boards.greenhouse.io` or `https://job-boards.greenhouse.io` | `#resume` / `#cover_letter` via `StepType.UPLOAD_FILE`; form post/confirmation on Greenhouse board origins (`boards` 301-redirects to `job-boards`) | Target origin + exact pair `['https://boards.greenhouse.io', 'https://job-boards.greenhouse.io']` (only when `targetUrl` matches Greenhouse identity) + validated `authorizedUploadOrigins` | No `*.greenhouse.io` or third-party hostnames permitted by default; `GreenhouseExecutionPlanService` emits `authorizedUploadOrigins` explicitly. |
| `ASHBY` | `https://jobs.ashbyhq.com/.../application` | `#_systemfield_resume` via `#tryUploadAshbyResume`; React form submits to `https://api.ashbyhq.com/applicationForm.submit` (`#captureAshbySubmissionDuringClick`) | Target origin (`https://jobs.ashbyhq.com`) + exact `['https://api.ashbyhq.com']` (only when `targetUrl` matches Ashby identity) + validated `authorizedUploadOrigins` | Subdomains like `sub.api.ashbyhq.com` or `evil.ashbyhq.com` stay blocked; `AshbyExecutionPlanService` emits `authorizedUploadOrigins` explicitly. |
| `WORKDAY` | `https://<tenant>.wd<N>.myworkdayjobs.com` | `[data-automation-id="file-upload-input-file"]` / `#tryUploadWorkdayArtifact`; same-tenant form/API upload | Target origin only (exact tenant) + validated `authorizedUploadOrigins` | Cross-tenant `*.myworkdayjobs.com` blocked. |
| `ZOHO_RECRUIT` | `https://<tenant>.zohorecruit.com` or `.zohorecruit.in` | `[data-robin-zoho-index]` via `#tryUploadZohoArtifact`; same-tenant form upload | Target origin only (exact tenant) + validated `authorizedUploadOrigins` | Cross-tenant `*.zohorecruit.com` / `.in` blocked. |
| `LEVER` | `https://jobs.lever.co` or `https://jobs.eu.lever.co` | `[name="resume"]` via `#tryUploadLeverResume`; same-origin regional form upload | Target origin only (exact regional host) + validated `authorizedUploadOrigins` | Cross-region US <-> EU (`jobs.lever.co` <-> `jobs.eu.lever.co`) blocked. |

Per-plan `authorizedUploadOrigins` is parsed fail-closed by `normalizeAuthorizedOrigin` (`worker/src/plan.js`): strings containing wildcards (`*`), whitespace, control characters, query/hash/path suffixes (`/?`, `/.`, `/path`), userinfo credentials, private/loopback/metadata hosts (except explicit loopback when `allowLocalTestHosts` is enabled), non-HTTPS schemes (except explicit loopback HTTP when `allowLocalTestHosts` is enabled), or non-443 ports reject with `INVALID_AUTHORIZED_UPLOAD_ORIGIN` prior to browser launch. `UNIVERSAL` continues to reject any `authorizedUploadOrigins` overrides in `#validateUniversalPlan` (`INVALID_AUTHORIZED_UPLOAD_ORIGIN`).

---

## 3. Shared Implementation Summary

1. **Shared request-body classification (`worker/src/artifact_policy.js`, `worker/src/universal_form.js`):**
   - Moved `collectProtectedDocumentsFromPackage`, `normalizeDocumentMatchers`, `matchesProtectedDocument`, and header/buffer classification into `artifact_policy.js`, re-exporting them from `universal_form.js` so `UNIVERSAL` and dedicated-ATS guards share one implementation without duplication.
   - Added `classifyDocumentUploadRequest` catching `multipart/form-data` file parts (including CDP `postDataEntries` where Chromium omits raw file `.bytes` on disk-backed inputs), binary signatures ignoring spoofed `Content-Type`, opaque non-textual payloads, and protected document payloads (including inside multipart text fields and `application/x-www-form-urlencoded` values).
2. **Browser-level CDP Request + Response sentinel (`worker/src/upload_redirect_sentinel.js`, `worker/src/browser_worker.js`):**
   - Added `uploadRequestDecision` and `blockCrossOriginUploads` mode to `BrowserSentinelHub` (`browser.newBrowserCDPSession()`) and per-page CDP fallback (`attachPageFallback`).
   - Intercepts outgoing document-bearing requests at `requestStage: 'Request'` across main pages, popups, cross-origin OOPIF iframes, `navigator.sendBeacon`, Dedicated `Worker`s, and `SharedWorker`s, aborting unrecognized cross-origin destinations (`BlockedByClient`, emitting `UPLOAD_DESTINATION_BLOCKED`) while letting legitimate telemetry JSON and explicitly authorized native uploads pass byte-identical without modifying request bodies.
   - Extended `redirectDecision` in `NO_BODY_FORWARDING` mode to verify `307`/`308` redirect destinations against the plan's exact `allowedOrigins` set while preserving bodyless `301`/`302`/`303` ATS confirmation navigations.
   - Fixed `resolveRulesForEvent` policy deduplication key (`policyKey`) so distinct multi-context origin allowlists/document sets never coalesce.
3. **Magic-byte & artifact integrity parity (`worker/src/worker.js`, `worker/src/browser_worker.js`):**
   - Changed `downloadArtifact` default `enforceSignature` to `true` and updated `materializeArtifacts` to enforce `assertArtifactAcceptable` across all plan types (`UNIVERSAL`, `GREENHOUSE`, `ASHBY`, `WORKDAY`, `ZOHO_RECRUIT`, `LEVER`).
   - Added shared `BrowserWorker.#assertDedicatedArtifactAcceptable` enforced after correlation, `isPathWithinRoot` sandbox containment, and SHA-256 verification across `#validateGreenhouseArtifacts`, `StepType.UPLOAD_FILE`, `#tryUploadZohoArtifact`, `#tryUploadAshbyResume`, `#tryUploadLeverResume`, and `#tryUploadWorkdayArtifact`.
4. **Explicit backend origin emission (`AshbyExecutionPlanService.java`, `GreenhouseExecutionPlanService.java`):**
   - Emitted top-level `"authorizedUploadOrigins"` (`["https://api.ashbyhq.com"]` on `ASHBY`, `["https://boards.greenhouse.io", "https://job-boards.greenhouse.io"]` on `GREENHOUSE`) on persisted worker plans while leaving `Workday`, `ZohoRecruit`, and `Lever` strictly same-origin by default.
5. **Invalid mock PDF test fixture cleanup & regression suite:**
   - Replaced invalid plain-text bytes under `cv.pdf` in `worker/test/ashby.test.js`, `worker/test/greenhouse.test.js`, `worker/test/lever.test.js`, `worker/test/workday.test.js`, and `worker/test/zoho_recruit.test.js` with valid `%PDF-1.4` test bytes while keeping negative tampered-checksum tests intact.
   - Added `worker/test/dedicated_ats_upload_security.test.js` (`10` tests) covering strict origin scoping, wildcard/unsafe origin rejection, real Chromium cross-origin `fetch`/form/popup/`sendBeacon`/Worker/`iframe`/`307`/HTTPS-keepalive blocking, permitted `api.ashbyhq.com` & Greenhouse sibling uploads, server error propagation, CDP detach fail-closed behavior, `materializeArtifacts` magic-byte rejection across all 5 ATS, and `BrowserWorker` signature + sandbox containment across all 5 ATS.

---

## 4. Mutation & Post-Final-Edit Verification

- **Mutation Check M1 (cross-origin Request-stage block disabled in `upload_redirect_sentinel.js`):** `3/3` targeted cross-origin Chromium/Ashby/Greenhouse tests failed (`'sent' !== 'blocked'`, `1 !== 0`, `true !== false`); restored cleanly.
- **Mutation Check M2 (dedicated-ATS signature check bypassed in `worker.js` + `browser_worker.js`):** `2/2` magic-byte tests failed (`Missing expected rejection` on `materializeArtifacts` and `BrowserWorker` across dedicated ATS); restored cleanly.

| Suite | Command | Exact Observed Result (After Final Code Edit) |
|---|---|---|
| Focused Phase 9.4 security & regression suite | `node --test test/dedicated_ats_upload_security.test.js` (`worker/`) | **10/10 passed**, 0 failed |
| Phase 9.2/9.3 upload fidelity suite | `node --test test/upload_fidelity.test.js` (`worker/`) | **25/25 passed**, 0 failed |
| Full worker test suite | `npm test` (`worker/`) | **453 tests (`3` suites): 452 passed, 0 failed, 1 skipped** (Windows POSIX `SIGTERM` signal test), `82,138.7ms` |
| Targeted backend unit & PostgreSQL 16 integration suite | `mvn -B verify "-Dtest=AshbyExecutionPlanServiceTest,GreenhouseExecutionPlanServiceTest,WorkdayExecutionPlanServiceTest,ZohoRecruitExecutionPlanServiceTest,LeverExecutionPlanServiceTest,Stage3FBackendHardeningTest" "-Dit.test=AshbyExecutionPlanServiceIT,PreSubmitFenceParityIT,GreenhouseSandboxE2EIT,CrossProcessAutonomousApplyE2EIT" "-DfailIfNoTests=false"` (`backend/`) | **BUILD SUCCESS** in `03:48 min` — Surefire: **74 run, 0 failures, 0 errors, 0 skipped** (`15 + 5 + 7 + 7 + 24 + 16`); Failsafe: **55 run, 0 failures, 0 errors, 0 skipped** (`7 + 18 + 22 + 8`) |
| Database migrations | `git diff HEAD -- backend/src/main/resources/db/migration/` | **`0` diff** (`V001`–`V073` untouched) |

---

## 5. Honest Remaining Limitations

1. **Client-Side JS Transforming File Slices Before Send:** Once the browser attaches a file to `<input type="file">`, an actively malicious script on a third-party/employer page that slices, XORs, or encrypts file chunks below `matchesProtectedDocument` thresholds and sends them inside JSON/text requests to another origin cannot be distinguished from ordinary telemetry without disabling page scripting.
2. **Test-Route Mocking Boundary:** In Playwright mock tests that intercept `'**/*'` via `page.route(...)` and call `route.fulfill(...)` directly inside the Page CDP target, requests fulfilled in-memory do not reach the Browser-level CDP session (`BrowserSentinelHub`); real network/socket isolation must use `openHardenedBrowser` + loopback servers (as verified in `dedicated_ats_upload_security.test.js` and `upload_fidelity.test.js`). Production `worker.js` never registers `onPageCreated` or mock routes.
3. **Unrelated Java Test Mocks Not Running Worker Materialization:** Non-worker backend tests (e.g., `AutomationControllerReviewTest`, `ApplyDocumentSelectorTest`, `AshbyExecutionPlanServiceIT`, `PreSubmitFenceParityIT`) seed placeholder byte arrays for DB/package-metadata assertions without invoking Node worker `materializeArtifacts` and were preserved untouched; all cross-process backend-to-worker E2E tests (`CrossProcessAutonomousApplyE2EIT`, `GreenhouseSandboxE2EIT`, `UniversalBrowserE2EIT`) already use valid `%PDF-` bytes.
4. **Full Backend `mvn clean verify` Not Re-Run Locally Beyond Targeted Suites:** The targeted 74 unit + 55 PostgreSQL 16 IT / cross-process E2E suite passed after all Phase 9.4 edits; full 2,600+ backend suite execution relies on the pushed GitHub Actions CI workflow.
5. **External Validation Remains `BLOCKED / NO-GO`:** No real employer ATS portals were contacted during Phase 9.4; Stage 3G external authorization and staging provisioning remain open (`0/12`).
