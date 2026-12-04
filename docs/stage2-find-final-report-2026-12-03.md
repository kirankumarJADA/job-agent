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

---

## 7. Review and completion pass (2026-12-04)

`5b92990` was reviewed before any change:
- **New adapters** (BambooHR, Polymer, ADP, CareerPlug, Hireology) build provider-hosted posting URLs from each platform's own public URL scheme, as the existing ATS adapters do. They are authoritative sources, and no employer URL is guessed.
- **Greenhouse employer extraction** applies only to hosted Greenhouse postings with an ATS key. The destination is still verified by `EmployerDestination` on the page itself.
- **Quality endpoints** sit under `/api/v1/sources/**`, which `SecurityConfig` restricts to OPERATOR and ADMIN.

One defect was found and fixed in `DiscoveryQualityService`. A run whose detail checks failed, or that deferred all its listings unchecked, counted as a "clean zero-yield" run. Two harms followed:
- A source whose parser broke was classified `SOURCE_QUALITY_DEGRADED` instead of `IMPORTER_DEFECT`.
- `POST /api/v1/sources/quality/enforce?disableDegraded=true` could disable it, along with a source that was merely rate-deferred.

Such a run now ends the zero-yield streak. The regression test `DiscoveryQualityBenchmarkTest#failedOrDeferredChecksNeverCountAsLowYieldSoTheyCannotDisableASourceOrHideADefect` fails against the old rule.

Alert rules were added to the existing observability stack (`infra/grafana/provisioning/alerts.yml`, loaded by `infra/docker-compose.obs.yml`): backend down, a platform failing every run for 6 hours, and no discovery run for 24 hours.

## 8. Stage 2 acceptance matrix

| | Criterion | Status | Evidence |
|---|---|---|---|
| A | Discovery coverage | **PASS** (code), live coverage partial | 30 ATS kinds + 4 aggregators registered through `PlatformRegistry`. `PlatformLiveIT` 30/30 live (2026-12-03). Bounded pages, details and requests per run (`max-pages` 50, `max-details-per-run` 150, `max-requests-per-run` 400). Generic URL importer with RFC 9309 robots (`5d3d06d`). Unsupported sites are reported, never guessed: BrassRing, Dover and Dayforce BLOCKED; SAP SuccessFactors UNVERIFIED; Tsenta 410. |
| B | Normalisation | **PASS** | `NormalizedJob` keeps missing fields null. Adapter fixture tests (`PlatformAdapterFixtureTest`) and live parse checks per board. `job_source_observations` keeps source id, external id, source URL and verified URL. |
| C | Employer URL verification | **PASS** | `EmployerDestination` for aggregator and generic paths, third-party job sites rejected, SSRF guard, redirect validation, robots and rate limits. MATCH reads only through `findForDiscoveryMatch` (verified, fresh, not third-party). Covered by `EmployerDestinationTest`, `DiscoveryOrchestratorTest`, `OurOwnWebScraperSsrfTest`, `OurOwnWebScraperCrawlTest` and `CrossSourceDiscoveryIT`; mutation-checked. |
| D | Dedup and identity | **PASS** | `CrossSourceDiscoveryIT`: cross-source merge with both provenances, promotion, distinct roles kept apart, idempotent re-ingest, concurrent ingestion creating one job. Live repeat runs (Arbeitnow, FreeHire) created no duplicates. |
| E | Freshness and lifecycle | **PASS** (tests), production NOT VERIFIED | Unlisting only after a complete listing with no deferral or detail failure. Aggregator outage cannot remove a job. Re-observed archived jobs revive. Candidate history is kept by V074. `last_detail_at` (V075) bounds re-verification. |
| F | Scheduling and reliability | **PASS** (tests), multi-instance production run BLOCKED | Atomic claim lease (`scheduled_owner`/`scheduled_until`); search-plan heartbeat and fencing (`SearchPlanConcurrencyAndRecoveryIT` 15/15, including competing schedulers in separate contexts on PostgreSQL 16). Retries with backoff, jitter and `Retry-After` in `SafeHttpClient`; shared `DomainRateLimiter`. |
| G | Quality and source health | **PASS** after the fix above | `DiscoveryQualityService` (yield, verification rate, duplicates, freshness, rejection reasons, defect vs low quality); `DiscoveryQualityBenchmarkTest` and `DiscoveryQualityBenchmarkIT`; operator-only endpoints. |
| H | Stage 3 handoff | **PASS**, one limitation | See section 9. |

BLOCKED, needing access outside the code:
- Adzuna live (operator keys).
- Production deploy and migration of V074/V075.
- Multi-instance scheduling against the production database.
- Production alerting (no production Prometheus exists).

## 9. Stage 3 handoff contract

1. **Event.** Each insert or meaningful update writes `job.discovered` to the outbox in the same transaction as the job row. The payload is `{job_id, action, source_id}`, where `action` is `INSERTED`, `UPDATED` or a rate-limited `TOUCHED`. `OutboxProcessor` retries in order and dead-letters. Tests: `JobDiscoveryServiceTest`, `OutboxDiscoveryExclusionIT`, `DiscoveryToApplicationIT`.
2. **Read.** MATCH obtains a job only through `JobRepository.findForDiscoveryMatch(id)`, which returns a `JobRecord` only when:
   - the job is not deleted or archived;
   - it was seen within 30 days;
   - its `application_url` is present and is not a third-party job site;
   - for aggregator and generic-web sources, that URL was verified by a current observation.

   Otherwise it returns empty.
3. **Fields** (`JobRecord`):
   - id, source id, external id, company id and raw company name;
   - title, location, city, country, remote type, employment type, experience level;
   - salary min, max and currency;
   - description, extracted skills;
   - verified `applicationUrl`, provenance `canonicalUrl`;
   - `postedAt`, status.

   Fields a source does not supply stay null.

   **Limitation:** freshness timestamps (`first_seen_at`, `last_seen_at`, `last_detail_at`), `salary_period` and per-source verification status are enforced by the gate above but not carried in `JobRecord`. A consumer that needs them must read `jobs` and `job_source_observations`. Adding them changes a record that downstream code constructs, so that is left to Stage 3.

## 10. Production rollout and rollback (not executed; each step needs approval)

Facts from the repository:
- **Backend** is deployed to Render as a Docker image (`backend/Dockerfile`) configured in the Render dashboard, with no `render.yaml`. Whether a merge to `master` auto-deploys is a Render dashboard setting: **check it before merging.**
- **Frontend** is on Vercel (`frontend/vercel.json`).
- **CI** (`.github/workflows/ci.yml`) tests only; it does not deploy.
- **The prod profile sets `spring.flyway.enabled: true`**, so V074 and V075 run automatically when the new image starts. Deploying is migrating.

Steps:
1. **Gate 1 (approval):** turn off Render auto-deploy for the backend, or confirm it is off, so that merging PR #29 cannot migrate production by itself.
2. **Backup:** take a Supabase backup or point-in-time recovery mark, and confirm it can be restored to a scratch database.
3. **Pre-migration counts** (read-only): `select count(*) from jobs where deleted_at is null`, plus the count V074 will hide. That count is the V074 predicate run as a `select`: aggregator source, aggregator-host `application_url`, no applications, CV versions, cover letters, answers, ATS analyses, bookmarks or auto-apply items. Also record each table holding candidate history.
4. **Gate 2 (approval):** merge PR #29, then deploy that commit manually.
5. **After migration:**
   - `flyway_schema_history` shows 74 and 75 successful.
   - Hidden jobs equal the pre-count.
   - No job referenced by `applications`, `cv_versions`, `cover_letters`, `application_answers`, `resume_ats_analyses`, `job_bookmarks` or `auto_apply_run_items` gained `deleted_at`.
   - Every hidden job has `application_url is null` and kept its old URL in `canonical_url`.
   - Tsenta sources show `health.status = 'unavailable'`.
6. **V075 first pass:** existing observations have NULL `last_detail_at`, so each source re-checks its known postings, at most 150 details and 400 requests per run, through the shared per-site rate limiter. Watch `discovery_runs` for `detail_failures`, `deferred` and HTTP 429 for the first day; a long pass resumes on the next run.
7. **Scheduler:** run two backend instances against a production-equivalent database. Confirm that each source occurrence is claimed once (`job_sources.scheduled_owner`) and that killing one instance lets its lease expire (`scheduled_until`) and the other take over.
8. **Monitoring:** decide where production metrics go. `/actuator/prometheus` is currently reachable **without authentication** in every profile (`/actuator/**` is `permitAll`); restrict it or protect it before relying on it.
9. **Rollback:** Flyway has no down migrations here. Rolling back means redeploying the previous image **and** restoring the backup from step 2. The previous image alone cannot read past V075 safely: its Hibernate `ddl-auto: validate` tolerates extra columns, but V074's hidden rows would stay hidden.

## 11. Verification on the final commit

Local, Windows, Docker Desktop, Testcontainers PostgreSQL 16, on the code of this commit:
- **Backend `mvn -B verify`** (23 min 16 s): 2,281 unit tests (0 failures, 6 skipped) and 563 integration tests (0 failures, 12 skipped).
  - The 6 unit skips are Redis diagnostics that need a local Redis.
  - The 12 integration skips are 3 external-database tests and 9 live tests that run only with `-Dlive.discovery=true`.
  - This includes `DiscoveryQualityBenchmarkIT` 1/1, the first local run of the PostgreSQL tests added in `5b92990`.
- **Mutation check:** the old zero-yield rule fails the new `DiscoveryQualityBenchmarkTest` case.
- **promtool** (Prometheus v2.54.1) accepts `alerts.yml` (3 rules) and the config that loads it.
- **Frontend, worker and email worker** are unchanged since `5b92990`, whose CI run 47166307633 passed them. The PR #29 description records the CI run on this commit.

## 12. Production-readiness closure pass (2026-12-04)

No production system was touched: no deploy, no migration, no setting change and no test notification. All evidence below comes from local tests on Testcontainers PostgreSQL 16, the same major version as the Supabase production database, or from bounded public probes.

| Item | Result | Evidence | Still needed |
|---|---|---|---|
| 1. V074/V075 | **Code: PASS. Production: NOT VALIDATED.** | `V074DiscoveryDestinationMigrationIT` now migrates a populated V073 database through 74 **and 75**. Every kind of candidate history (applications, CVs, cover letters, answers, ATS analyses, bookmarks, auto-apply items) keeps its job untouched. Provenance stays in `canonical_url`. Existing observations get no invented `last_detail_at`, so none counts as freshly detailed and the first run re-checks them within the per-run budget (150 details, 400 requests). New observations do get one. A second `migrate()` executes 0 migrations, `validate()` passes, and 074 and 075 are recorded as successful. Unverified URLs cannot reach MATCH (`CrossSourceDiscoveryIT#aListingHiddenByV074ReturnsOnlyOnceItsEmployerVacancyIsVerified`). | Approved production run of the section 10 procedure. |
| 2. Multi-instance scheduling | **Code: PASS. Production: NOT VALIDATED.** | New `DiscoverySchedulerLeaseIT` on real PostgreSQL:<br>• two scheduler instances racing for one occurrence ran it exactly once in each of 10 rounds, never twice at once, and released the lease;<br>• an expired lease left by a "crashed" instance is taken over, while a live lease is respected;<br>• a failing source is recorded (`failure_streak`, `health.status = failed`) and released, and the sweep still runs the healthy one.<br>Removing the lease condition from the claim fails 2 of the 3 tests. Search-plan fencing: `SearchPlanConcurrencyAndRecoveryIT` 15/15. | Two backend instances against a production-equivalent database, with approval. |
| 3. Rate limiting | **Code: PASS. Sustained live load: NOT VALIDATED.** | Existing tests cover `Retry-After` with bounded backoff, the attempt cap, the request budget, deadlines, redirect revalidation, SSRF and DNS rebinding, and per-site isolation. New `DomainRateLimiterTest` cases:<br>• sustained 429s halve the pace down to a 0.5 req/s floor with a cooldown, for that site only, and recovery is additive (one step per 3 successes, never above base);<br>• 8 concurrent workers × 50 attempts against a burst of 10 got exactly 10.<br>Deferred runs no longer count as zero-yield (`b1a4bce`). | No staging environment exists; no load was sent to third-party sites. |
| 4. Alerts | **Rules: PASS. Delivery: BLOCKED.** | `promtool` v2.54.1 (`check rules`, `test rules infra/grafana/provisioning/alerts.test.yml`):<br>• `DiscoveryPlatformFailing` fires on a platform failing every run for 6 hours and clears after successful runs return;<br>• it does not fire for ok (including deferring), degraded or partly failing platforms;<br>• `DiscoveryStalled` fires after 24 hours without a run;<br>• `BackendDown` respects its 5-minute `for`. | No Alertmanager or notification route exists in the repository, and production has no Prometheus. A recipient and channel need deciding. The backend exposes no metric for zero-yield streaks, importer defects, lease contention or 429 counts, so those can only be read from `GET /api/v1/sources/quality` and `discovery_runs` today. `/actuator/prometheus` is unauthenticated in prod (section 10). |
| 5. Adzuna | **BLOCKED** (stays `FIXTURE_VALIDATED`) | No `APP_DISCOVERY_ADZUNA_APP_ID`/`APP_DISCOVERY_ADZUNA_APP_KEY` in the process, user or machine environment. Operator setup: set both as environment variables on the backend (Render) and locally, then run `AdzunaLiveIngestionIT` with `-Dlive.discovery=true`. The test skips itself without keys, and keys never reach logs (`FetchException` drops query strings). | Operator credentials. |
| 6. SAP SuccessFactors | **UNVERIFIED** (unchanged, with evidence) | `career4.successfactors.com` serves a UI5 client shell (`5b92990`). A bounded probe of SAP's own `jobs.sap.com` found job pages with JSON-LD `JobPosting` and a public jobs sitemap, but no SuccessFactors markers, so it is not evidence for the platform. No documented public SuccessFactors listing endpoint was found, so no adapter was added. An employer page that carries JSON-LD can still be imported through the generic URL importer. One probe request used `?q=`, which jobs.sap.com's robots.txt disallows; it was not repeated. | A documented public endpoint, or a decision to leave it unsupported. |

**Stage 2 status: CODE COMPLETE, NOT PRODUCTION VALIDATED.** The production gates in section 10 remain: backup, approved deploy and migration, post-migration invariants, a multi-instance check, and a monitoring destination. Adzuna credentials are also still needed.
