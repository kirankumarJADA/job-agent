# Stage 3G — Operator Action Sheet

**Baseline:** `integration/wave-3` pushed PR `#21` head `10377406299b3b21bc51f138c5607a94c712a5c2` (CI run
[46362719209](https://github.com/kirankumarJADA/job-agent/actions/runs/46362719209), 4/4) · local branch has unpushed commits ahead (`integration/wave-3`; push & verify CI before referencing local HEAD as test target) · **PR #21:** OPEN / DRAFT / unmerged

**Status: NO-GO.** All five decisions are unsigned, and all 12 checklist items are `Open` with no evidence. This sheet
lists only what has to come from you or another person. The reasoning behind each item is in
`STAGE_3G_OPERATOR_DECISION_AND_PROVISIONING_PACK.md` (§2 decisions, §3 tracker, §8 GO evidence) and is not repeated.
Nothing here is an approval.

---

## 0. One reply first: who holds each role

You own this repository, so this sheet treats you as the **Robin project owner**. The other three roles may also be
you, but only you can say so.

| Role | Holder |
|---|---|
| Robin project owner | you |
| Environment owner (owns a non-production domain, its Cloudflare zone, and the staging hosting and database) | **?** |
| Named test operator (runs provisioning, the journey and teardown) | **?** |
| Production secret holder (can read the production `APP_SECRETS_KEY`, `WORKER_EVENT_TOKEN` and, if it exists, `ROBIN_WORKER_SESSION_KEY`) | **?** |

## 1. What you can complete now, as project owner (no environment needed)

| # | Action | Evidence to hand back | Unblocks |
|---|---|---|---|
| A1 | Sign **D2**: `Unverified` is the expected Track result; receipt-trust policy unchanged | The signed line in the §5 block | TRACK acceptance |
| A2 | Sign **D3**: exact-host credential binding only; no sibling SSO hosts | Signed line | Confirms items 7 and 8 stay out |
| A3 | Choose **P1**: no language-model key on staging (recommended), or name a vendor authorised for synthetic text only | Signed line | Final backend environment; the PREP step |
| A4 | Decide **P2**: may the scenario driver be built and tested locally before authorisation? Also say how the journey will be run: by the driver, or by hand | Signed line, plus an explicit instruction in chat (it supersedes the Phase 9 brief) | GO condition 7 |
| A5 | Fill in §0 | Your reply | Who signs D1 and the record |
| A6 | Supply or approve the fictional candidate persona `stage3g-candidate-01` (execution package §5.1: fictional name, an email on a domain the operator controls, a phone number in `07700 900000`–`900999`, UK location, invented but consistent history) | The persona text. I can draft it if you ask | Checklist item 6 |

## 2. What needs the environment owner (you, only if you own a domain and hosting)

| # | Checklist item / decision | Action | Evidence to hand back |
|---|---|---|---|
| E1 | **D1** | Approve the operator-run SQL source row, option (a) | Signed line in §5 |
| E2 | Items 2, 3 | Choose a hostname on a zone you own that serves no production users; deploy the fixture per RUNBOOK §2 | The hostname; zone ownership; output of the two RUNBOOK §2 step 5 smoke checks (no form data) |
| E3 | Item 9 | Provision the staging backend, worker and a disposable PostgreSQL 16 from `staging/templates/staging-*.env.template`. Set `APP_SEED_UK_JOBS_ENABLED=false` and `APP_DISCOVERY_SCHEDULER_ENABLED=false` **before the first start** | The staging database fingerprint (§4, command 1) |
| E4 | Items 6, 9 | Run the filled `stage3g-staging-seed.sql.template` against the staging database | Its log: run time, no refusal, one source row, two account rows. No password or hash |
| E5 | Item 10 | Generate staging-only secrets in the staging secret store; never print them | Nothing to hand back; the harness gate proves separation (E8) |
| E6 | Item 11 | Apply a worker-host egress deny policy (RFC 1918, `169.254.0.0/16`, `fd00:ec2::254`, loopback) | In-container probe output: those unreachable, the fixture host reachable |
| E7 | Items 1, 4, 5, 12 | Fill in and sign the authorisation record (§3) outside the repository: window ≤ 14 days, retention ≤ window end + 7 days | The record file, kept outside the repository |
| E8 | Gate | Run `node staging/harness/run.mjs --authorisation <record> --commit <sha> --production-fingerprints <file>` inside the window | Exit code **3** (`DRIVER`). Any exit-2 reason is a provisioning defect to fix |

**Test employer authorisation.** The first test has no third-party employer. The "employer" is the synthetic fixture
the environment owner deploys on their own hostname. Its authorisation is the environment owner's signed record (E7)
together with D1 (E1). Testing against a real employer's own test environment would need that employer's written
permission, and it is not part of this plan.

**Production secret holder (item 10):** produce `production-fingerprints.json` with §4 command 2 and keep it outside
the repository. Only fingerprints leave their machine.

## 3. The authorisation record (existing harness schema, version 1)

**Prepared:** `staging/templates/authorisation.stage3g-first-test.json`. Copy it outside the repository, then fill it in.

| Field | In the draft | Who completes it |
|---|---|---|
| `version`, `pathPrefix` (`/robin-fixture/`), `scenariosAuthorised` (`[8, 9, 13, 15]`), `syntheticCandidate.label`, `syntheticDocuments.cv` and `coverLetter`, `teardown.mechanism` | Filled, from the agreed plan | Change only if the plan changes |
| `hostname`, `window.start` and `end`, `operator.name` and `contact`, `approval.approvedBy` and `approvedAt`, `teardown.retentionDeadline`, `stagingDatabaseFingerprint` | `REPLACE` | Environment owner and operator |
| `nonProduction`, `syntheticDataOnly` (`false`), `syntheticCandidate.realPersonalData` (`true`), `syntheticDocuments.generatedFromSyntheticProfile` (`false`) | Left in their failing state on purpose | The environment owner sets them only if they are true when signing |
| `testAccount`, `mailbox` | Omitted (items 7 and 8 not required) | — |

**Checked against `validateAuthorisation`:**
- As committed, the draft fails with 10 reasons (`PLACEHOLDER_VALUE_PRESENT`, `HOSTNAME_NOT_AN_EXACT_OPERATOR_FQDN`, `NON_PRODUCTION_NOT_CONFIRMED`, `SYNTHETIC_DATA_ONLY_NOT_CONFIRMED`, `TEST_WINDOW_INVALID`, `WRITTEN_APPROVAL_MISSING`, `SYNTHETIC_CANDIDATE_NOT_DECLARED`, `SYNTHETIC_DOCUMENTS_NOT_DECLARED`, `STAGING_DATABASE_FINGERPRINT_MISSING`, `TEARDOWN_NOT_DEFINED`). The harness exits 2 on it.
- An in-memory copy filled with the test suite's sample values passes with no reasons. That copy was never saved and
  is not an authorisation; it only shows that filling the placeholders is all that is needed.

## 4. Commands (run from the repository root; each prints a fingerprint or writes a file, never a secret)

1. **Staging database fingerprint** (for `stagingDatabaseFingerprint`), in a shell where the staging
   `SPRING_DATASOURCE_URL` is set:

   ```powershell
   node --input-type=module -e "import { secretFingerprint } from './staging/harness/staging_config.js'; console.log(secretFingerprint(process.env.SPRING_DATASOURCE_URL))"
   ```

2. **Production deny-list** (production secret holder), with the production values in `PROD_APP_SECRETS_KEY`,
   `PROD_WORKER_EVENT_TOKEN` and, if it exists, `PROD_ROBIN_WORKER_SESSION_KEY`:

   ```powershell
   node --input-type=module -e "import fs from 'node:fs'; import { secretFingerprint as f } from './staging/harness/staging_config.js'; const names = ['PROD_APP_SECRETS_KEY', 'PROD_WORKER_EVENT_TOKEN', 'PROD_ROBIN_WORKER_SESSION_KEY']; const set = names.filter((n) => process.env[n]); fs.writeFileSync(process.argv[1], JSON.stringify(set.map((n) => f(process.env[n])))); console.log('fingerprints written:', set.length)" "<path outside the repository>\production-fingerprints.json"
   ```

## 5. Sign-off block (copy, fill in and keep with the record; dated before `window.start`)

```
Stage 3G first controlled test: decision sign-off (commit <40-char tested SHA with green CI>)
Role holders: project owner <name>; environment owner <name>; test operator <name>; production secret holder <name>
D1: option (a), operator-run SQL source row. Approved by <environment owner>, <ISO date>
D2: "Unverified" is the expected Track result; receipt-trust policy unchanged. <project owner>, <ISO date>
D3: exact-host credential binding only; no sibling SSO hosts. <project owner>, <ISO date>
P1: no language-model key on staging | vendor <name> authorised for synthetic text only. <project owner>, <ISO date>
P2: the scenario driver MAY | MAY NOT be built and tested locally before authorisation; the journey is run by DRIVER | HAND. <project owner>, <ISO date>
The test operator acts as the fictional candidate stage3g-candidate-01 for the standing-permission opt-in and the R3 approval.
At most two submissions, to the synthetic fixture only. No real employer, no real person's data.
```

## 6. Evidence that turns NO-GO into GO (all eight; pack §8)

| # | Evidence | From |
|---|---|---|
| 1 | The §5 block, signed and dated before the window | You + environment owner |
| 2 | A record that passes `validateAuthorisation` inside its window, with `scenariosAuthorised: [8, 9, 13, 15]` | Environment owner (E7) |
| 3 | RUNBOOK §2 smoke-check output for the fixture | Environment owner (E2) |
| 4 | Harness exit **3** with `--production-fingerprints` | Operator (E8) |
| 5 | Seed SQL log (no refusal; one source; two accounts) | Operator (E4) |
| 6 | Worker in-container egress probe output | Environment owner (E6) |
| 7 | A way to run the journey: the driver passing its local tests (after A4 = "may"), or A4 = "by hand" | You (A4); the driver build follows only on your instruction |
| 8 | The exact commit SHA to be tested, with green CI | Current pushed candidate: `1037740` (CI `46362719209` 4/4); local `integration/wave-3` commits must be pushed + green CI if tested from HEAD |

For condition 8: any documentation/template/batch commit must be pushed and have its own green CI before the record binds `--commit <sha>`.

**On my side, once evidence arrives (nothing else is pending):**
- check the evidence against this table. E8 runs in the staging environment, so the operator runs it, not me: staging
  secrets never come to me;
- build the driver locally, only if A4 says "may" and you ask.

No other work is waiting.
