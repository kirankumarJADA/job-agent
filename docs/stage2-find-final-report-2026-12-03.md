# Robin Stage 2 FIND — Final Engineering & Verification Report (2026-12-03)

**Repository:** `kirankumarJADA/job-agent`  
**Branch / PR:** `feat/stage2-find-evidence` (`#29` targeting `master`, unmerged)  
**Scope:** Stage 2 FIND reliability, Greenhouse employer identification, ATS source coverage, reproducible discovery quality benchmarks, and production readiness evidence.

---

## 1. FreeHire Reliability (Bounded Adaptive Verification)

### Problem Addressed
FreeHire's `/api/v1/agent/jobs/search` API sorts newest-first (`sort=posted_at&order=desc`) and frequently contains bursts of referral-only listings redirecting to third-party job boards (`WhatJobs`, `LinkedIn`). Previously:
- `BoardDiscoveryService` ran up to `pageCap` pages upfront or stopped at `maxPages=1` (`FreeHireLiveIngestionIT`), without bounded adaptive escalation when the newest 100 yielded 0 verifiable employer URLs.
- `FreeHireLiveIngestionIT` hard-asserted `created > 0`, turning temporary referral-only feed composition into a CI failure.
- `BoardDiscoveryService` did not break out `destination_unverified` / `destination_closed`, `sample_size`, `samples_checked`, `verified_count`, `rejection_reasons`, or `NO_VERIFIABLE_LISTINGS`.

### Implemented Changes
- [`FreeHireAdapter.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/main/java/com/personal/jobagent/discovery/platform/adapters/FreeHireAdapter.java): Added `listPage(BoardRef, CrawlContext, int offset)` and `pageSize()` for single-page bounded fetching while honoring pagination depth ceiling (`MAX_PAGINATION_DEPTH = 10_000`).
- [`BoardDiscoveryService.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/main/java/com/personal/jobagent/discovery/platform/BoardDiscoveryService.java):
  - Checks Sample 1 (`offset = 0`, newest `<= 100` listings) against strict `EmployerDestination.check(...)` without weakening destination rules.
  - Escalates to at most **one** bounded Sample 2 (`offset = pageSize`, up to `100` additional listings) **only** when Sample 1 verifies `0` employer destinations (`resolved_employer_url == 0`), within request (`SafeHttpClient` budget), time (`deadlineNanos`, `AGGREGATOR_CHECK_MARGIN_NANOS`), and rate (`DomainRateLimiter.siteCanTake`) limits.
  - Records `sample_size`, `samples_checked`, `verified_count`, structured `rejection_reasons` (`third_party_job_site`, `unverified`, `unreachable`, `closed`), `checked_at`, `duration_ms`, `verification_outcome` (`VERIFIED`, `NO_VERIFIABLE_LISTINGS`, or failure category), and `source_health` (`HEALTHY`, `NO_VERIFIABLE_LISTINGS`, `DEGRADED`) in run reports, `job_sources.last_run`, `job_sources.health`, and `discovery_runs`.
  - Reports `NO_VERIFIABLE_LISTINGS` cleanly with `failure_streak = 0` when bounded sampling succeeds at HTTP level but yields 0 verified destinations, keeping `health_status = 'DEGRADED'` without tripping transport circuit breakers or failing CI.
- [`FreeHireLiveIngestionIT.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/test/java/com/personal/jobagent/discovery/platform/FreeHireLiveIngestionIT.java) & [`BoardDiscoveryServiceTest.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/test/java/com/personal/jobagent/discovery/platform/BoardDiscoveryServiceTest.java): Added deterministic Sample 1 -> Sample 2 and `NO_VERIFIABLE_LISTINGS` unit tests and updated live IT assertions.

### Observed Live Evidence (`2026-12-03T17:38:51Z`)
- Live run on `FREEHIRE` (`backend`) via `PlatformLiveIT#freeHireBoundedAdaptiveLiveProbeReportsOutcomeHonestly`:
  - `listed = 100`, `sample_size = 100`, `samples_checked = 1`, `pages = 1`, `requests = 266`, `duration_ms = 98809`
  - `verified_count = 13` (`resolved_employer_url = 13`, `created = 13`)
  - `rejection_reasons = {third_party_job_site=76, unverified=11, unreachable=0, closed=0}`
  - `verification_outcome = VERIFIED`, `source_health = HEALTHY`

---

## 2. Greenhouse Employer Identification (Non-JSON-LD Pages)

### Problem Addressed
`job-boards.greenhouse.io` pages (observed live on `freenow` and fixture `greenhouse-monzo-job.html`) currently omit schema.org `JobPosting` JSON-LD. `DiscoveryExtractionParser.fromHtml` extracted `company` only from JSON-LD `hiringOrganization.name`, leaving `company == null` so `EmployerDestination.verifyExtracted` rejected every extracted Greenhouse vacancy as `UNVERIFIED_EMPLOYER_DESTINATION`.

### Implemented Changes
- [`DiscoveryExtractionParser.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/main/java/com/personal/jobagent/discovery/DiscoveryExtractionParser.java):
  - Scoped strictly to hosted Greenhouse job postings verified by `JobIdentity.atsKey(...)` (`greenhouse:{board}:{id}` on `boards.greenhouse.io`, `job-boards.greenhouse.io`, `boards.eu.greenhouse.io`, `job-boards.eu.greenhouse.io`) where page URL, `og:url`, and `<link rel="canonical">` do not conflict. Index pages (`/freenow`) never trigger vacancy employer extraction.
  - Reads legitimate employer identity without slug guessing from:
    1. Embedded `window.__remixContext` (`state.loaderData.*.jobPost`: verifies `public_url` ATS key match, checks title consistency against `og:title`/`<h1>`, reads `company_name`, `job_post_location`, `published_at`, `content`, and HTTPS `public_url`).
    2. Greenhouse DOM & `<title>` / `og:title` / `<h1>` corroboration (`.company-name`, or `"Job Application for {Role} at {Employer}"` only when `{Role}` matches `og:title` or `<h1>` and `{Employer}` is non-generic).
    3. Rejects safely (`company = null`) when evidence is missing, uncorroborated, generic (`"Greenhouse"`, `"Careers"`, etc.), or contradictory across signals.
  - Preserves `https://` `applicationUrl` / `canonicalUrl` when `og:url` or `public_url` uses `https://` alongside an `http://` canonical tag.
- [`DiscoveryExtractionParserTest.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/test/java/com/personal/jobagent/discovery/DiscoveryExtractionParserTest.java) & [`GenericImporterLiveIT.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/test/java/com/personal/jobagent/discovery/GenericImporterLiveIT.java): Added offline unit tests (Remix `freenow`, `greenhouse-monzo-job.html`, roles containing `" at "`, index rejection, conflicting/generic rejection) and enabled live Greenhouse board testing in `GenericImporterLiveIT`.

### Observed Live Evidence (`2026-12-03`)
- `PlatformLiveIT#greenhouseFreenowVacancyAndIndexExtractVerifiedEmployerLive` extracted `"Freenow by Lyft"` from live `https://job-boards.greenhouse.io/freenow` job pages and verified **4/4** postings through `EmployerDestination.verifyExtracted` (`7858209`, `7984701`, `8359109`, `8410076`) while keeping `/freenow` excluded.

---

## 3. Stage 2 ATS Source Coverage (30 ATS Platforms + 4 Aggregators)

Each of the 8 previously `UNVERIFIED` ATS platforms was probed live on 2026-12-03 against public endpoints (`GET` only, no challenge bypassing):

| Platform | Previous | Updated Status | Live Evidence & Endpoint / Block Reason |
|---|---|---|---|
| **BambooHR** | `UNVERIFIED` | **`VERIFIED` (`LIVE_VALIDATED`)** | Added `DetailFetchAdapters.BambooHr`; live `coople.bamboohr.com/careers/list` + `/careers/{id}/detail` JSON (`9` listed, title/city/country/description parsed). |
| **Polymer** | `UNVERIFIED` | **`VERIFIED` (`LIVE_VALIDATED`)** | Added `DetailFetchAdapters.Polymer`; live `api.polymer.co/v1/hire/organizations/knowt-inc/jobs` + `/jobs/{id}` JSON (`5` listed). |
| **ADP** | `UNVERIFIED` | **`VERIFIED` (`LIVE_VALIDATED`)** | Added `DetailFetchAdapters.Adp`; live Workforce Now `job-requisitions` + detail API for `3596e582-3d6f-4ff5-9ad4-e1274c4b619c/19000101_000001` (`19` listed on page, salary & requisition ID parsed). |
| **CareerPlug** | `UNVERIFIED` | **`VERIFIED` (`LIVE_VALIDATED`)** | Added `DetailFetchAdapters.CareerPlug`; live `comfort-keepers.careerplug.com/jobs` + JSON-LD detail pages (`30` listed). |
| **Hireology** | `UNVERIFIED` | **`VERIFIED` (`LIVE_VALIDATED`)** | Added `DetailFetchAdapters.Hireology`; live `careers.hireology.com/seminoletoyota` + JSON-LD detail pages (`3` listed). |
| **Dover** | `UNVERIFIED` | **`BLOCKED`** | Live `jobs.dover.com/ambi` embeds `challenges.cloudflare.com/turnstile/v0/api.js`; no public unauthenticated listing API (`/api/v1/careers-page/...` returned HTTP 404). |
| **Dayforce** | `UNVERIFIED` | **`BLOCKED`** | Live `jobs.dayforcehcm.com/en-US/latruck/candidateportal` serves an empty Next.js shell (`site-info` only in `__NEXT_DATA__`) and `/api/CandidatePortal/v1/.../jobs` returns `HTTP 403`. |
| **SAP SuccessFactors** | `UNVERIFIED` | **`UNVERIFIED`** | Live `career4.successfactors.com/career?company=sap` renders a 3,486-byte SAP UI5 client shell; custom RMK sites (`jobs.tetrapak.com`) sit on employer-specific domains. |
| **BrassRing** | `BLOCKED` | **`BLOCKED`** | Unchanged (requires session-bound `__RequestVerificationToken`). |
| **Tsenta** | `BLOCKED` | **`BLOCKED` / `UNAVAILABLE`** | Unchanged; live `PlatformLiveIT` confirmed `HTTP 410 Gone` (`NOT_FOUND`). |
| **Adzuna** | `FIXTURE_VALIDATED` | **`FIXTURE_VALIDATED` (`UNVERIFIED` live)** | Requires operator credentials (`ADZUNA_APP_ID`, `ADZUNA_APP_KEY`); never fabricated live. |

**Updated totals across the 30 ATS platforms:** **26 `LIVE_VALIDATED`**, **3 `BLOCKED`** (`BrassRing`, `Dover`, `Dayforce`), **1 `UNVERIFIED`** (`SAP SuccessFactors`). Updated [`PlatformKind.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/main/java/com/personal/jobagent/discovery/platform/PlatformKind.java), [`PlatformRegistry.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/main/java/com/personal/jobagent/discovery/platform/PlatformRegistry.java), [`DomainRateLimiter.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/main/java/com/personal/jobagent/discovery/platform/DomainRateLimiter.java), [`JobIdentity.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/main/java/com/personal/jobagent/discovery/platform/JobIdentity.java), [`PlatformCoverageAuditTest.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/test/java/com/personal/jobagent/discovery/platform/PlatformCoverageAuditTest.java), [`PlatformAdapterFixtureTest.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/test/java/com/personal/jobagent/discovery/platform/PlatformAdapterFixtureTest.java), [`PlatformLiveIT.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/test/java/com/personal/jobagent/discovery/platform/PlatformLiveIT.java), and [`PHASE8_FIND_WORKFLOW.md`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/docs/PHASE8_FIND_WORKFLOW.md), with 10 real captured fixtures under `backend/src/test/resources/discovery/platforms/`.

---

## 4. Reproducible Discovery Quality Benchmarks & Source Degradation Handling

- Added [`DiscoveryQualityService.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/main/java/com/personal/jobagent/discovery/DiscoveryQualityService.java) and exposed operator-only endpoints in [`SourcesController.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/main/java/com/personal/jobagent/sources/SourcesController.java) (`/api/v1/sources/quality` and `/api/v1/sources/quality/enforce`):
  - Computes reproducible per-source and overall **source yield** (`listed`, `created`, `updated`, `unchanged`, `yieldRate`), **employer URL resolution rate**, **cross-source duplicate rate**, **freshness** (`totalJobs`, `withPostedAt`, `freshWithin7d`, `recentWithin30d`, `staleOver30d`, `medianAgeHours`), and **rejection reasons breakdown** (`third_party_job_site`, `unverified`, `unreachable`, `closed`, `detail_failures`).
  - Separates **`SOURCE_QUALITY_DEGRADED`** (clean HTTP run with `NO_VERIFIABLE_LISTINGS` / zero-yield streak) from **`IMPORTER_DEFECT`** (`MALFORMED_RESPONSE`, `RESPONSE_REJECTED`, `CONFIGURATION`, or detail parsing failures).
  - Supports downgrading or disabling persistently low-yield sources (`enforceQualityPolicy`) without disrupting or modifying healthy discovery sources.
- Verified with [`DiscoveryQualityBenchmarkTest.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/test/java/com/personal/jobagent/discovery/DiscoveryQualityBenchmarkTest.java) (unit determinism & mock policy enforcement) and [`DiscoveryQualityBenchmarkIT.java`](file:///C:/Users/jadak/Documents/antigravity/peaceful-chandrasekhar/.claude/worktrees/youthful-edison-f06cf7/backend/src/test/java/com/personal/jobagent/discovery/DiscoveryQualityBenchmarkIT.java) (PostgreSQL 16 end-to-end verification).

---

## 5. Production Readiness Evidence Matrix

| Area | Proven in Local Tests & CI | Requires Production / Post-Deploy Validation |
|---|---|---|
| **Scheduling & Locking** | `DiscoveryScheduler` atomic claim lease (`scheduled_owner`, `scheduled_until`), malformed cron isolation, `MaintenanceModeService` pause guard, per-source `rate_limit_per_min` (`DiscoverySchedulerTest`). Search-plan heartbeat lease & fail-closed fencing (`SearchPlanExecutionCoordinator`). | Multi-instance 24h cron cadence on production DB & worker/backend concurrency under real job volume. |
| **Retries & Rate Limiting** | `SafeHttpClient` (3 retries + backoff/jitter, `Retry-After` cap, SSRF `AddressGuard`, 3 redirects) and `DomainRateLimiter` shared site token bucket + adaptive AIMD (`DomainRateLimiterTest`, `SafeHttpClientTest`, live Arbeitnow/FreeHire probes). | Sustained external traffic limits over hours/days against live CDN edges (e.g. Arbeitnow/Cloudflare, FreeHire). |
| **Persistence & Migrations** | `V001`–`V075` Flyway chain on PostgreSQL 16; `V074` backfill hides unverified aggregator URLs while preserving user history (`V074DiscoveryDestinationMigrationIT`); `V075` `last_detail_at` freshness; advisory-locked strong identity dedup (`JobIdentity`, `CrossSourceDiscoveryIT`). | Production Flyway apply of `V074` / `V075` and first post-deploy re-verification pass of existing known observations (`V075`). |
| **Provenance & Safety** | `application_url` (verified employer destination) vs `canonical_url` (referral/provenance) separation; third-party job boards (`WhatJobs`, `LinkedIn`) rejected as destinations; completeness-gated removal (`markUnlisted` skipped on partial/truncated/aggregators). | Production audit of `job_sources` / `jobs` rows after first post-deploy sweep. |
| **Observability & Quality** | `discovery_runs` (`V055`), `job_sources.health`/`health_status`, Micrometer counters (`DiscoveryMetrics`, `AutomationMetrics`), and `/api/v1/sources/quality` benchmarks & degradation classification (`DiscoveryQualityBenchmarkTest`, `DiscoveryQualityBenchmarkIT`). | Prometheus scrape/alert thresholds in production and operator credentials for `Adzuna` (`ADZUNA_APP_ID` / `ADZUNA_APP_KEY`). |

---

## 6. Verification Executed

- **Backend full unit suite (`mvn -B -f backend/pom.xml test`):** `2,280` run, `0` failures, `0` errors, `6` skipped (local Redis diagnostic tests skipped without local Redis).
- **Live public-board suite (`PlatformLiveIT`, `-Dlive.discovery=true`):** `30/30` passed (`26` ATS boards including `BambooHR`, `Polymer`, `ADP`, `CareerPlug`, and `Hireology` + `FreeHire` board listing + `FreeHire` bounded adaptive probe + `Greenhouse FREENOW` non-JSON-LD extraction + `Tsenta` HTTP 410 `NOT_FOUND`).
- **Docker/Testcontainers integration tests (`mvn -B verify`):** Local Docker daemon unavailable on Windows host; full IT suite (including `DiscoveryQualityBenchmarkIT`) verified via GitHub Actions CI on `feat/stage2-find-evidence`.

