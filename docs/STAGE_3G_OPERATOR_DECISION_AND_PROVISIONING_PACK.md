# Stage 3G — Operator Decision & Provisioning Pack

**Date:** 2026-11-29 · **Branch:** `integration/wave-3` · **Baseline:** `f3d15ba39b7b5bcb093e6f573fa6b5485ded53fb` · **PR #21:** OPEN / DRAFT / unmerged

> **Assessment: NO-GO.** No decision has been signed, no checklist item has evidence, and no staging environment
> exists. Nothing in this pack is an approval. Every "approved", "done" or "provisioned" state below is a state to be
> evidenced by a named person, not one that has been reached.

**Sources of truth:**
- Phase 9 report §3 (the 12-item checklist, wording preserved), §5 (D1–D3) and §9;
- `docs/STAGE_3G_EXECUTION_PACKAGE.md` (P1, P2, the journey);
- the fixture `RUNBOOK.md` §1–§5;
- `staging/harness/*`;
- `docs/ROBIN_GAP_REGISTER.md`.

**Baseline CI:** run [46280565866](https://github.com/kirankumarJADA/job-agent/actions/runs/46280565866) on `f3d15ba`.
All 4 jobs succeeded: backend Surefire 2,163 and Failsafe 523 (0 failures), worker 454/454, Cloudflare email worker
25 + 8, frontend success.

---

## 1. Roles

The repository names no people. These roles come from the documents. **Who fills each role is missing information**
(§5).

| Role | Defined by | Holds authority over |
|---|---|---|
| **Robin project owner** | owner of the repository and the author of the phase briefs | Robin's own security and trust policy (D2, D3), changes to standing instructions (P2), data sent to third parties (P1) |
| **Test environment owner** | RUNBOOK §1: the "operator-owned zone that serves no production users" | the hostname and Cloudflare zone, the staging hosting and database; signs `approval.approvedBy` in the authorisation record |
| **Named test operator** | authorisation record `operator` | runs provisioning, the seed SQL, the journey and teardown inside the window |
| **Production secret holder** | RUNBOOK §4 | computes `secretFingerprint()` of the production secrets for the deny-list without disclosing them |

One person may hold several roles. The sign-off must then say so. The synthetic candidate is fictional, so there is no
data subject whose consent is needed. The named test operator acts as that candidate when opting in to standing
permission and when approving the R3 submission, and the sign-off must record this explicitly.

## 2. Operator decision sheet

Recorded exactly as documented: D1–D3 in the Phase 9 report §5.1, §5.2 and §5.7; P1 and P2 in execution package §3.

| | **D1: source registration for seeding** |
|---|---|
| Decision required | How the fixture's `job_sources` row is registered on staging: (a) an operator-run SQL insert recorded with the authorisation record, or (b) a new operator-only source-registration endpoint |
| Recommendation | **(a).** One `COMPANY_SITE`, `DISCOVERY_ONLY` row via `stage3g-staging-seed.sql.template`. This is the shape the cross-process E2E already uses, and it is not a scheduler kind. No new endpoint, no new attack surface, removed with the database |
| Authority | Test environment owner (it is their database). The Robin project owner must agree if (b) is chosen, because (b) is new product code |
| Approval evidence | Written, dated choice of (a) or (b), kept with the authorisation record; for (a), the execution log of the seed script (time, database fingerprint, row counts) |
| Unblocks | Execution step 4 (seed); FIND (R1–R4 ingest); with P2, the driver design |

| | **D2: UNIVERSAL sandbox receipt trust** |
|---|---|
| Decision required | Whether a synthetic operator fixture may produce `SANDBOX_VERIFIED` at all, and under which registration rules |
| Recommendation | **Defer; change nothing.** The first test accepts Track `APPLIED`, basis `UNVERIFIED`, `BROWSER_OBSERVED` as the correct result. Evidence is Robin's encrypted submission record cross-checked against the fixture's own diagnostics. Receipt trust is a security boundary and needs its own reviewed design |
| Authority | Robin project owner |
| Approval evidence | Written statement: "`Unverified` is the expected Track result for the first controlled test; receipt-trust policy is unchanged" |
| Unblocks | The TRACK acceptance criterion. Without it, a truthful `Unverified` result could be misread as a failure |

| | **D3: enterprise SSO on a sibling sub-domain** |
|---|---|
| Decision required | Whether to allow named sibling SSO hosts per employer (e.g. an operator-approved allow-list entry tied to one registrable domain) |
| Recommendation | **No change.** Keep exact-host credential binding. The first test has no portal login, and its authentication blocker (MFA, R2) needs no credential |
| Authority | Robin project owner |
| Approval evidence | Written statement: "exact-host binding only; no sibling SSO hosts" |
| Unblocks | Nothing new. It confirms that scenario 7 and checklist item 7 stay out of the first test |

| | **P1: language model for PREP** |
|---|---|
| Decision required | Whether staging has a language-model key |
| Recommendation | **No key.** The CV is tailored without a model, and the cover letter is optional in the package. If one is wanted, the operator (as the candidate) writes it through `/corrections`, and the fact validator still gates it. A key would send synthetic profile and job text to a third-party vendor |
| Authority | Robin project owner. If a key is chosen, the vendor account owner as well, plus the test environment owner's agreement to the extra external party |
| Approval evidence | Written choice. If "key", the vendor, the staging-only key's owner, and that only synthetic text is sent |
| Unblocks | A final backend environment (the key-name lines in `staging-backend.env.template` stay unset); the PREP step of R1–R4 |

| | **P2: build the scenario driver locally before authorisation** |
|---|---|
| Decision required | Whether the staging scenario driver may be built and tested locally (Node fixture, no network) before an authorisation record exists |
| Recommendation | **Yes, once D1 is decided.** It contacts nothing, and it lets the window be spent running rather than coding. It reverses the Phase 9 brief ("the driver must not be implemented or executed" without authorisation), so it needs the author of that brief |
| Authority | Robin project owner |
| Approval evidence | An explicit instruction in the project's normal channel (chat, issue or PR comment) that supersedes the Phase 9 brief |
| Unblocks | Driver implementation and its local tests. **Not** started in this pack |

## 3. Provisioning tracker: the 12-item checklist

Item IDs and requirement wording are copied from the Phase 9 report §3. **Status is "Open" for all 12, because none has
evidence.** For each item the tracker gives:
- **Implemented:** what already exists in code;
- **Operator action:** what a person must do;
- **Evidence:** what must be recorded before the item may be marked done;
- **First test:** whether the item is needed for the first test (execution package §5).

| # | Required item (Phase 9 §3) | Implemented | Operator action | Evidence to mark done | First test | Status |
|---:|---|---|---|---|---|---|
| 1 | Written operator permission | `validateAuthorisation`; template `authorisation.example.json` (fails as committed) | Environment owner writes and signs the record outside the repository | Record passes `validateAuthorisation` with the current time inside the window; the signed decision sheet (§2) | Required | Open |
| 2 | Operator-owned HTTPS staging hostname | Fixture Worker (refuses any other `Host`, HSTS, `workers_dev = false`); `wrangler.toml.example` | Choose a non-production hostname on an owned zone; deploy per RUNBOOK §2 | Zone ownership; RUNBOOK §2 step 5 smoke-check results (no form data) | Required | Open |
| 3 | Exact hostname + permitted path prefix | `checkAuthorisedTarget`; sandbox allow-list; staging contract (`…_NOT_EXACT`) | Put the same host and prefix in the record and in the backend environment | Harness staging-config gate passes | Required | Open |
| 4 | Written non-production + synthetic-only confirmation | Record fields; contract requires `APP_SEED_UK_JOBS_ENABLED=false`; seed SQL refuses a database the real-employer seed has touched | Attest `nonProduction` and `syntheticDataOnly` truthfully | Signed record; the seed SQL ran without refusal | Required | Open |
| 5 | Named operator + approved test window | Record validator (window ≤ 14 days, approval dated before it, refused outside it) | Name the operator; set the window | Record passes inside the window | Required | Open |
| 6 | Synthetic candidate + synthetic documents | Profile and PREP APIs; `DocumentFactValidator`; `POST /profile/complete` | Draft the fictional persona (execution package §5.1); create it through Robin's APIs | `setup_status = READY`; record `syntheticCandidate.realPersonalData: false`; documents generated from the persona | Required | Open |
| 7 | Host-scoped test portal account | Exact-host credential binding; `testAccount` is optional in the validator | None for the first test | Only before scenario 7: credential stored via `employer-credentials-api` for the exact host | **Not required for the first controlled test** (scenario 7 excluded; D3) | Open |
| 8 | Dedicated staging mailbox (if scenarios need it) | Managed mail, fail-closed (`TRUSTED_AUTHSERV_IDS` empty) | None for the first test | Only before an email scenario: verified sending domain and `record.mailbox` | **Not required for the first controlled test** (no scenario needs it; D2) | Open |
| 9 | Staging backend, worker, isolated database | Dockerfiles; `staging-backend.env.template`, `staging-worker.env.template`, `stage3g-staging-seed.sql.template`; contract requires the scheduler and startup seed off | Provision backend, worker and a disposable PostgreSQL 16; create the two accounts (seed SQL) | `stagingDatabaseFingerprint` matches; harness staging-config gate passes; seed log | Required | Open |
| 10 | Secret provisioning + production-secret separation | Contract: presence, length, deny-list comparison; worker refuses to start without a session key or the explicit opt-in | Generate staging-only secrets; production secret holder writes `production-fingerprints.json` | Harness passes with `--production-fingerprints` (no `*_REUSES_A_PRODUCTION_SECRET`, no `…DENYLIST_ABSENT`) | Required | Open |
| 11 | Host-level egress restrictions | In-process proxy (Chromium and Playwright only) | Apply a deny policy on the worker host (RFC 1918, 169.254.0.0/16, `fd00:ec2::254`, loopback) | In-container probe result: those unreachable, the fixture host reachable | Required | Open |
| 12 | Teardown procedure + retention deadline | RUNBOOK §5; execution package §7; fixture TTL; `purge-my-data` | Put `retentionDeadline` in the record; execute §7 after the run | Teardown recorded `VERIFIED` in the ledger before the deadline | Required (deadline before the run; execution after) | Open |

**Gate result today:** `run.mjs` exits 2 at the authorisation gate (`AUTHORISATION_RECORD_ABSENT`; 15/15 scenarios
`BLOCKED`). The tracker cannot advance past item 1 until a record exists.

## 4. Operator-owned inputs for the first controlled test

| Input | Supplied by | Form | Feeds |
|---|---|---|---|
| Test environment ownership | Environment owner | Hostname on an owned, non-production zone; Cloudflare account; staging hosting account; disposable PostgreSQL 16 | Items 2, 3, 9 |
| Test employer authorisation | Environment owner | The "employer" is the operator's own synthetic fixture. Authorisation is the signed record with `scenariosAuthorised: [8, 9, 13, 15]` and at most two submissions | Items 1, 4, 5 |
| Candidate consent | Environment owner + named operator | No real person: `realPersonalData: false`, a fictional persona, and a signed note that the operator acts as that candidate for the standing-permission opt-in and the R3 approval | Item 6 |
| Source registration | Named operator (after D1) | Filled seed SQL executed inside the window; log of rows created | D1, item 9 |
| Staging access | Environment owner | Who may access the staging database, hosting, Cloudflare zone and fixture admin token; operator and candidate accounts (Argon2id hashes generated locally) | Items 9, 10 |
| Production-secret deny-list | Production secret holder | `production-fingerprints.json` (fingerprints only), kept outside the repository | Item 10 |
| Egress evidence | Environment owner | Worker-host deny policy plus the in-container probe output | Item 11 |
| Window and retention | Environment owner | ISO-8601 window ≤ 14 days; `retentionDeadline` ≤ window end + 7 days | Items 5, 12 |
| Decisions | Per §2 | Signed D1, D2, D3, P1, P2 | §2 |

## 5. Missing information (not guessed)

1. **Names:**
   - who holds each role in §1;
   - whether the Robin project owner and the environment owner are the same person.
2. **The environment:**
   - the hostname and path prefix;
   - the hosting provider for the staging backend and worker;
   - the test window.
3. **Production secrets:** who can compute the production fingerprints, and whether production uses a
   `ROBIN_WORKER_SESSION_KEY` at all. The deny-list covers only the secrets that exist.
4. **Pipeline reliance:** whether the operator will drive R1–R4 by hand, or wait for the driver (P2).
5. **The persona:** whether it has been drafted. None is in the repository.
6. **Backend egress:** whether the operator wants a backend-host egress allow-list in addition to the worker's. The
   checklist's item 11 covers the worker. See §6, "Limit of the configuration".

## 6. Validation performed for this pack (existing tests reused)

| Check | Command | Result |
|---|---|---|
| Real-board polling refused | `node --test test/staging_harness.test.js` (scheduler case) | pass: any value other than `false` gives `DISCOVERY_SCHEDULER_NOT_DISABLED`. `SearchPlanScheduler` reads the same `app.discovery.scheduler-enabled` flag, so it is covered too |
| Real-employer startup seed refused | same file (new case, §7) | pass: `REAL_EMPLOYER_JOB_SEED_NOT_DISABLED`; mutation check: without the rule the case fails (15/16) |
| Whole harness suite | same file | **16/16** pass |
| Harness without a record | `node staging/harness/run.mjs --commit <HEAD>` | exit **2**, `AUTHORISATION_RECORD_ABSENT`, 15/15 `BLOCKED`, nothing contacted |
| Harness with the committed template | `--authorisation staging/harness/authorisation.example.json` | exit **2**: `PLACEHOLDER_VALUE_PRESENT`, `WRITTEN_APPROVAL_MISSING`, `NON_PRODUCTION_NOT_CONFIRMED`, `SYNTHETIC_DATA_ONLY_NOT_CONFIRMED`, `TEST_WINDOW_INVALID`, `STAGING_DATABASE_FINGERPRINT_MISSING` and more |

**Limit of the configuration (finding, not fixed here).** The contract stops automatic real-job intake: scheduled
polling, search-plan sweeps and the startup seed. It does **not** stop an authenticated user from triggering on-demand
intake. These endpoints remain callable:
- operator: `/api/v1/discovery/run`, `/api/v1/discovery/linkedin/**`, `/api/v1/sources/{id}/run`;
- any signed-in user: `/api/v1/jobs/import-url` (fetches supported boards) and `/api/v1/search-plans/{id}/run`;
- **any signed-in user:** `POST /api/v1/jobs/seed-uk`, which calls the real-employer seeder directly and ignores
  `app.seed.uk-jobs.enabled`.

For the first test the control is procedural: the journey calls none of these. The evidence log must show no
request to them, and the seed SQL refuses a database the real-employer seed has touched. `seed-uk` behaves the same in
production, so it is recorded as a separate defect for the project owner, not changed in a Stage 3G docs pack.

## 7. Change made (one demonstrated defect)

`JobSeedService` runs at startup with `app.seed.uk-jobs.enabled` defaulting to `true`. On a database holding two jobs or
fewer, it inserts 25 postings and 10 sources for real employers (Monzo, Revolut and others) with
`boards.greenhouse.io` URLs. A freshly migrated staging database holds exactly V002's two jobs, so this always fires.
After that, `syntheticDataOnly: true` (item 4) could not be attested truthfully.

- `staging/harness/staging_config.js`: requires `APP_SEED_UK_JOBS_ENABLED=false` (`REAL_EMPLOYER_JOB_SEED_NOT_DISABLED`).
- `worker/test/staging_harness.test.js`: new case; the shared valid environment now sets the flag.
- `stage3g-staging-seed.sql.template`:
  - refuses to run if the real-employer seed ran (recreate the database instead);
  - deletes V002's two example jobs (fictional companies on real ATS hostnames). The delete rolls back if anything
    references them.
- `staging-backend.env.template` and RUNBOOK §3: the flag, set before the backend first starts.

No backend, worker runtime or migration code changed.

## 8. Execution readiness

**Ready (implemented and locally proven):**
- every journey step's code path (execution package §1);
- the fixture package (undeployed);
- the authorisation, target, staging-config and evidence gates;
- the templates for the backend and worker environment and the seed;
- the teardown procedure;
- CI green on `f3d15ba`.

**Blocked:**
- all 10 checklist items required for the first test (1–6, 9–12);
- all five decisions;
- the staging scenario driver (proven missing; waits on D1 and P2);
- any external run.

**Who must act:**

| Actor | Action |
|---|---|
| Robin project owner | Sign D2, D3 and P1; decide P2; agree D1 if (b) is chosen |
| Test environment owner | Sign D1 and the authorisation record; provision items 2, 3, 9 and 11; set the window and retention |
| Production secret holder | Supply the deny-list (item 10) |
| Named test operator | Persona and seed (items 6, 9); later, the run and teardown |

**Evidence required to change NO-GO to GO** (all of them, for the first controlled test only):

1. The signed decision sheet (D1, D2, D3, P1, P2), dated before the window, naming each signer and role.
2. An authorisation record that passes `validateAuthorisation` with the current time inside its window,
   `scenariosAuthorised: [8, 9, 13, 15]`, and no placeholder or secret.
3. RUNBOOK §2 smoke-check results for the deployed fixture on the authorised host.
4. `node staging/harness/run.mjs --authorisation <record> --commit <sha> --production-fingerprints <file>` exiting
   **3 (DRIVER)**. That means both gates pass, including the scheduler and seed rules and the production deny-list.
5. The seed SQL execution log: it ran without refusal; one D1 source; two accounts.
6. The worker in-container egress probe result (item 11).
7. A way to run the journey: the driver (after P2) passing its local tests, or a written decision to run R1–R4 by hand
   with the §5.3 evidence captured manually.
8. The exact commit SHA to be tested, with green CI on it.

Until all eight exist, the assessment stays **NO-GO**.
