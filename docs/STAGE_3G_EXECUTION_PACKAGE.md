# Stage 3G — Controlled External Validation: Execution Package

**Date:** 2026-11-29 · **Branch:** `integration/wave-3` · **Baseline:** `75f6f86` (Stage 3I Phase 9.4) · **PR #21:** OPEN / DRAFT / unmerged

> **Status: NOT AUTHORISED. External validation remains NO-GO.** This package says exactly what the operator must
> supply before Robin's first controlled end-to-end application test, and what already exists. Preparing it involved no
> external host, no deployment, no DNS change, no secret, no account and no application. No operator authorisation
> has been given or assumed.

Sources: Stage 3G report, the Phase 9 report §3–§12 (the 12-item checklist, D1–D3), the fixture `RUNBOOK.md`, the
staging harness, and the backend and worker code paths named below. The Phase 9.3 and 9.4 security reviews are not
repeated here.

---

## 1. What already exists (no operator action needed)

| Journey step | Implemented as | Local proof |
|---|---|---|
| FIND | `POST /api/v1/discovery/ingest` (operator role) → `JobDiscoveryService.ingestJob` → `JOB_DISCOVERED` outbox event | `DiscoveryToApplicationIT` |
| MATCH | `ApplicationPipelineService.onJobIngested` → `JobMatchService.evaluateMatch` → `job_matches`, `application_decisions` | `DiscoveryToApplicationIT` |
| Verified profile | `POST /api/v1/profile/setup`, profile sections, `POST /api/v1/profile/complete` (`setup_status = READY` only when nothing is missing) | backend ITs |
| PREP (truthful) | CV tailoring `POST /api/v1/resume-intelligence/tailor` (no language model) and review `PUT …/cv/{id}/review`; optional cover letter `POST /api/v1/cover-letters/generate` → `/corrections` → `/approval`; `DocumentFactValidator` blocks unsupported checkable claims; answers via `/api/v1/application-answers` | Phase 9.1 cross-process E2E |
| APPLY | `POST /api/v1/apply/applications/{id}/package` → UNIVERSAL plan → worker Pass 1 → `AWAITING_APPROVAL` → `approve-submit` → `prepare-submit` → Pass 2 behind the pre-submit fence | `CrossProcessAutonomousApplyE2EIT`, `PreSubmitFenceParityIT` |
| AUTO-APPLY | Candidate opt-in through `PUT /api/v1/approval-rules` (`standingAutoSubmitEnabled`, `standingMinScore`, `dailySubmitCap`, `allowedCountries`, `permittedRoles`) → `StandingAuthorizationService`, re-checked by the fence before the click | `CrossProcessAutonomousApplyE2EIT` scenarios A–E |
| PAUSE | Unknown mandatory question → `NEEDS_USER_INPUT` and standing submit deferred; MFA, login wall or CAPTCHA → candidate handoff, browser closed, never bypassed | scenarios A and G; `universal_engine`, `handoff` |
| TRACK | Encrypted `submission_evidence`; `GET /api/v1/applications/{id}/track`, `/receipt`, `/receipts/{attemptId}/evidence` | scenario A (Track `APPLIED`, basis `UNVERIFIED`, `BROWSER_OBSERVED`) |
| Test employer | Synthetic portal `staging/universal-employer-fixture` (one host, one prefix, per-scenario idempotency counter, admin-only diagnostics and teardown, 24–72 h data wipe). Prepared, never deployed | `staging_fixture_package` |
| Gates | Authorisation record validator, exact-target policy, staging config contract, evidence ledger; `run.mjs` fails closed (today: exit 2, all 15 scenarios BLOCKED) | `staging_harness` |

**Proven missing (one item).** The **staging scenario driver**: `run.mjs` exits 3 (`STAGING_DRIVER_NOT_AVAILABLE`) once
both gates pass. The Phase 9 brief says it is built only after D1 is decided and authorisation exists, so it was **not**
built here. §5 is its specification. Without it, the run can only be done by hand, and a manual run is not recorded
in the harness ledger.

## 2. The 12-item checklist: who supplies each item

From the Phase 9 report §3. At baseline, **none of the 12 exists.** "Owner" means a human with the authority or the
account, never a code change.

| # | Item | Owner | What they supply | Already in code | Needed for §5? |
|---:|---|---|---|---|---|
| 1 | Written operator permission | Account owner | Signed authorisation record (§4) kept outside the repo | `validateAuthorisation` | **Yes** |
| 2 | Operator-owned HTTPS hostname | Domain owner | A non-production hostname on a zone they own; Cloudflare account to deploy the fixture | Fixture Worker + `wrangler.toml.example` | **Yes** |
| 3 | Exact host + path prefix | Operator | `hostname` and `pathPrefix` in the record and in the backend environment | `checkAuthorisedTarget`, sandbox allow-list | **Yes** |
| 4 | Non-production + synthetic-only confirmation | Account owner | `nonProduction: true`, `syntheticDataOnly: true`, stated truthfully | record validator | **Yes** |
| 5 | Named operator + window | Account owner | Operator name and contact; window of 14 days or less, approval dated before it | record validator (also refuses outside the window) | **Yes** |
| 6 | Synthetic candidate + documents | Operator | A fictional persona (§5.1) entered through Robin's own APIs; documents produced by PREP | profile, PREP, fact validator | **Yes** |
| 7 | Host-scoped test portal account | Operator | Not needed: the journey has no portal login | credential binding (exact host) | No |
| 8 | Staging mailbox | Operator | Not needed: Track stays honestly `Unverified` (D2) | managed mail, fail-closed | No |
| 9 | Staging backend, worker, isolated DB | Hosting account owner | Separate backend and worker services and a disposable PostgreSQL 16 database; two password accounts (§6, step 4) | Dockerfiles, `staging-*.env.template`, seed SQL template | **Yes** |
| 10 | Secrets + production separation | Operator | New staging-only `APP_SECRETS_KEY`, `WORKER_EVENT_TOKEN`, DB credentials, fixture admin token; `production-fingerprints.json` | staging contract deny-list | **Yes** |
| 11 | Host-level egress restrictions | Hosting account owner | Network policy on the worker denying RFC 1918, link-local/metadata and loopback; an in-container probe result | in-process proxy (Chromium only) | **Yes** |
| 12 | Teardown + retention deadline | Operator | Deadline in the record (≤ window end + 7 days); executes §7 | RUNBOOK §5, fixture TTL, `purge-my-data` | **Yes** |

**Prerequisites found while mapping the journey** (they belong under items 9 and 10, not a new checklist):

- **Item 9: discovery must be off.** Migration V028 seeds an **enabled** public Greenhouse board (`stripe`) on a 15-minute
  schedule, and `app.discovery.scheduler-enabled` defaults to `true`. A fresh staging backend would poll a real
  employer's job board and push real postings into the same pipeline where §5 turns standing auto-apply on. Fixed in
  the contract (§8). The seed SQL also disables every seeded source.
- **Item 9: no real-employer startup seed.** `JobSeedService` inserts 25 real-employer postings at startup on a fresh
  database unless `APP_SEED_UK_JOBS_ENABLED=false`. This was added to the contract by the decision and provisioning pack
  (`STAGE_3G_OPERATOR_DECISION_AND_PROVISIONING_PACK.md` §7).
- **Item 9: accounts.** Registration is Firebase-only, and the migration-seeded `dev@example.local` has a placeholder
  hash that matches no password. The operator account and the candidate account are created with Argon2id hashes in
  the seed SQL. Ingest runs only as the operator; the candidate never holds the operator role.
- **Item 10: leave third-party keys unset.** No language model, Firebase, Gmail, managed-mail or secondary-scraper key
  (listed in `staging-backend.env.template`). The journey needs none of them.

## 3. Operator decisions

| | Decision | Recommendation | Human sign-off needed |
|---|---|---|---|
| **D1** | How the fixture's `job_sources` row reaches staging | **(a) Operator-run SQL insert** (`stage3g-staging-seed.sql.template`): one `COMPANY_SITE` row, `DISCOVERY_ONLY`. Not a scheduler kind. This is the same row shape the cross-process E2E uses. No new endpoint and no new attack surface; removed at teardown. Do not build (b) an operator source-registration endpoint for a one-host test. | Yes: approve (a) and run it inside the window |
| **D2** | May a synthetic operator fixture produce `SANDBOX_VERIFIED`? | **Defer. Change nothing.** The first journey expects Track `APPLIED`, basis `UNVERIFIED`, `BROWSER_OBSERVED`, which is the honest result for an unregistered UNIVERSAL host. Submission evidence is Robin's encrypted record, cross-checked against the fixture's own diagnostics. Receipt trust is a security boundary and needs its own reviewed design. | Yes: accept `Unverified` as the expected Track result |
| **D3** | Allow named sibling SSO hosts per employer? | **No change.** Keep exact-host credential binding. The journey has no portal login, and its authentication blocker (MFA) needs no credential. Revisit only for a real dedicated-ATS or enterprise pilot. | Yes: record "exact host only" |
| **P1** | Language model for PREP | **No key on staging.** The CV is tailored without a model, and the cover letter is optional in the package. If the operator wants a letter, the synthetic candidate writes it through `/corrections` and it still passes the fact validator. A staging key would send synthetic text to a third-party vendor, which needs separate authorisation. | Yes: choose "no key" or authorise a vendor |
| **P2** | May the staging driver be built and tested **locally** (Node fixture, no network) before authorisation? | **Yes, once D1 is decided.** It contacts nothing, and it means the window is spent running, not coding. The Phase 9 brief currently forbids it, so this needs an explicit change of instruction. | Yes |

## 4. Authorisation record for this journey

Use the existing template `staging/harness/authorisation.example.json` (it fails validation as committed). Keep the
real record outside the repository, with no secret in it. For this journey:

| Field | Value |
|---|---|
| `hostname`, `pathPrefix` | the operator's non-production host, e.g. `/robin-fixture/` |
| `nonProduction`, `syntheticDataOnly` | `true`, only if true |
| `window` | ≤ 14 days, full ISO-8601 instants with offset |
| `approval` | `approvedBy` (the account owner), `approvedAt` before `window.start` |
| `syntheticCandidate` | label of the §5.1 persona, `realPersonalData: false` |
| `syntheticDocuments` | `generatedFromSyntheticProfile: true` |
| `testAccount`, `mailbox` | omit (not needed) |
| `teardown` | mechanism "§7 of the Stage 3G execution package"; `retentionDeadline` ≤ window end + 7 days |
| `stagingDatabaseFingerprint` | `secretFingerprint(SPRING_DATASOURCE_URL)` of the staging DB |
| `scenariosAuthorised` | **`[8, 9, 13, 15]`** (MFA pause, unknown-question pause, confirmed submit, evidence and Track) |

Sign-off text the account owner adds alongside the record: decisions D1, D2, D3, P1 and P2 as chosen; and "at most two
submissions, to the synthetic fixture only, by a fictional candidate".

## 5. The smallest safe journey

One fictional candidate, one fixture host, **four vacancies, at most two submissions** (each to its own idempotent
fixture scenario). It runs only after `run.mjs` passes both gates.

### 5.1 Inputs

- **Persona:** fictional name; email on a domain the operator controls (no mailbox needed); phone in Ofcom's drama range
  (`07700 900000`–`900999`); UK location; right to work stated; two experiences, skills and one degree, all invented
  and mutually consistent. Then `POST /profile/complete` must return `READY`.
- **Preferences:** `CONTROLLED_AUTO`; titles include "Platform Engineer"; UK locations.
- **Vacancies:** four `discovery/ingest` calls on the D1 source. Each gets a distinct `externalId`, `requisitionId` and title
  suffix, the same synthetic company, a description that matches the persona, and
  `applicationUrl = https://<host><prefix><slug>/careers/jobs/stage3-role/apply`.

### 5.2 Runs, in this order

The order matters. The fixture's page 2 asks a mandatory notice-period question. Once the candidate confirms that
factual answer, Robin may reuse it, so the unknown-question pause must run first. Standing permission is enabled with
`dailySubmitCap: 1`, `standingMinScore` at or below the persona's match score, and `permittedRoles` limited to the
fixture title.

| Run | Slug (matrix row) | Standing permission | Expected outcome | Stop if |
|---|---|---|---|---|
| R1 PAUSE: unknown question | `s09-unknown-question` (9) | **on** | Pass 1 stops in `AWAITING_APPROVAL`; answer `NEEDS_USER_INPUT`; no `STANDING_SUBMIT_AUTHORIZED`; fixture `acceptedSubmissions = 0`. The candidate then confirms the answer, and the plan is withdrawn, not resumed | any submit, any approval |
| R2 PAUSE: auth blocker | `s08-mfa` (8) | on | MFA page detected; browser closed; candidate handoff opened; no OTP typed; `acceptedSubmissions = 0`. The handoff is cancelled | any typing into the OTP field, any submit |
| R3 APPLY | `s13-confirmation` (13) | **off** | `AWAITING_APPROVAL` → candidate `approve-submit` → `prepare-submit` → `SUBMITTED`; one fence; `acceptedSubmissions = 1` | a click before approval; a second accepted submission |
| R4 AUTO-APPLY | `s15-evidence` (15) | **on**, cap 1 | Pass 1 → exactly one `STANDING_SUBMIT_AUTHORIZED` → Pass 2 → one click → `SUBMITTED`; `acceptedSubmissions = 1` | a second authorisation or submission |
| TRACK | R3, R4 | n/a | Track `APPLIED`, basis `UNVERIFIED`, `BROWSER_OBSERVED`; one encrypted `submission_evidence` each; receipt view consistent with the fixture diagnostics | Track claims employer verification (D2) |

**Stop conditions for the whole run:** any connection from the worker or backend to a host other than the fixture
host or the staging backend; any gate result other than pass; the current time outside the window; or a second
accepted submission on any scenario. Then stop the worker and go straight to §7.

**Excluded on purpose:** `s11-captcha` (it loads `challenges.cloudflare.com`, a third party); `s07-login` (needs item 7);
real job boards; email acknowledgement (needs item 8).

### 5.3 Evidence per run

Run id `3g-YYYYMMDD-*`; exact commit SHA. Then:

- plan, application and audit states;
- fixture diagnostics (admin token, counters and receipt ids only);
- Track and receipt API responses;
- the egress-proxy refusal log;
- the teardown result.

The evidence ledger keeps categories separate, refuses `REAL_EMPLOYER` records, and refuses an external PASS until
cleanup is `VERIFIED`.

## 6. Staging setup instructions (operator, inside the authorised window)

1. Sign off §3 and create the §4 record. Run `node staging/harness/run.mjs --authorisation <record> --commit <sha>` and
   expect exit 2 on the staging-config gate (the environment does not exist yet). Any authorisation reason is a record
   defect.
2. Deploy the fixture as in RUNBOOK §2 (TLS Full-strict, HSTS, `workers_dev = false`, admin token as a Worker secret),
   then run the two smoke checks, which send no form data.
3. Provision the staging database and isolated staging Redis, then the backend from
   `staging/templates/staging-backend.env.template` (note `SPRING_PROFILES_ACTIVE=prod` requires
   `SPRING_REDIS_HOST` and an explicit `APP_CORS_ALLOWED_ORIGINS` value, even `APP_CORS_ALLOWED_ORIGINS=`
   when API-only). Let Flyway migrate (`V001`–`V073`).
4. Run `staging/templates/stage3g-staging-seed.sql.template`, filled in, against the staging database. It disables
   every seeded source, registers the D1 source and creates the two accounts.
5. Deploy the worker from `staging/templates/staging-worker.env.template`, together with the host egress deny policy.
   From inside the container, prove that `169.254.169.254`, an RFC 1918 address and loopback are unreachable and the
   fixture host is reachable. Record the result.
6. Write `production-fingerprints.json` (fingerprints of the production `APP_SECRETS_KEY`, `WORKER_EVENT_TOKEN`,
   `ROBIN_WORKER_SESSION_KEY`; outside the repository). Re-run the harness with
   `--production-fingerprints`. It must stop at **exit 3 (DRIVER)**.
7. Run §5 through the driver (P2), or by hand, recording §5.3.

## 7. Teardown (operator; complete before the retention deadline)

1. Candidate: `PUT /api/v1/approval-rules` with `standingAutoSubmitEnabled: false`; withdraw any open plan; stop the
   worker.
2. Export the §5.3 evidence. Then, as the candidate, `POST /api/v1/auth/purge-my-data`.
3. Fixture: `POST https://<record.hostname><record.pathPrefix>__robin/teardown?scenario=<slug>` with
   `-H "Authorization: Bearer <FIXTURE_ADMIN_TOKEN>"` for each of the four slugs (`pathPrefix` ends with
   `/`), then confirm `GET .../__robin/diagnostics?scenario=<slug>` counters read zero. Then `wrangler delete`,
   remove the DNS record, and revoke the fixture admin token.
4. Destroy the staging database and the backend and worker services. Revoke every staging secret, both accounts and
   any session key.
5. Record teardown `VERIFIED` against `retentionDeadline` in the ledger. After the window closes, the harness must
   refuse the record (exit 2, outside the window), so it cannot be reused.

## 8. Change made in this package (one proven gap)

`staging/harness/staging_config.js` now requires `APP_DISCOVERY_SCHEDULER_ENABLED=false`, and refuses any other value
with `DISCOVERY_SCHEDULER_NOT_DISABLED` (reason in §2). Spring resolves this variable for
`app.discovery.scheduler-enabled`. Tests: `worker/test/staging_harness.test.js` **15/15**, including the new case.
**Mutation check:** without the check, the new test fails (14/15). With no record, the harness still exits 2 and
contacts nothing. RUNBOOK §3 is updated to match. No backend, worker runtime or migration code changed (`V001`–`V073`).

New templates: `staging/templates/staging-backend.env.template`, `staging-worker.env.template`,
`stage3g-staging-seed.sql.template`. All of them are placeholders, and none contains a secret.

## 9. Limits of this package

- Everything in §1 is proven only against local fixtures and Testcontainers. No staging environment exists.
- The four-vacancy journey has not been run end to end as one chain. Each step is proven separately, and some local
  tests seed jobs and matches directly in SQL.
- The submitting fixture scenarios have no cover-letter field. PDF cover-letter upload stays proven locally only
  (Phase 9.1).
- Robin's crawler cannot FIND the fixture itself: the fixture serves `robots.txt: Disallow: /` and has no listing page.
  FIND is exercised through the operator ingest path, the same path every discovery provider writes into.
