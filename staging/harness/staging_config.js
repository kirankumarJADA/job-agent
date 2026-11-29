/**
 * Stage 3G — the staging environment configuration contract.
 *
 * Validates the environment a staging backend + worker would run with, against
 * the authorisation record, WITHOUT ever returning or printing a secret value:
 * secrets are only checked for presence, shape and that their SHA-256
 * fingerprint is not on the operator's production deny-list (required since
 * Stage 3I Phase 9: without it production-secret separation cannot be shown).
 */
import crypto from 'node:crypto';

const fingerprint = (v) => crypto.createHash('sha256').update(String(v)).digest('hex').slice(0, 16);

function list(value) {
  return String(value ?? '').split(',').map((s) => s.trim()).filter(Boolean);
}

/**
 * @param env     the staging environment (process.env shape)
 * @param record  a VALID authorisation record (validateAuthorisation(...).record)
 * @param options.productionSecretFingerprints  sha256[0..16] of production secrets (operator-supplied)
 * @returns { ok, violations: string[], warnings: string[] } — names and codes only
 */
export function validateStagingConfig(env, record, { productionSecretFingerprints = [] } = {}) {
  const violations = [];
  const warnings = [];
  if (!record) return { ok: false, violations: ['NO_VALID_AUTHORISATION'], warnings };

  // Stage 3I Phase 9: production-secret separation must be checked, not assumed. With an empty deny-list the
  // reuse checks below can never fire, so an absent or malformed list is itself a violation.
  const denyList = Array.isArray(productionSecretFingerprints) ? productionSecretFingerprints : [];
  if (denyList.length === 0) violations.push('PRODUCTION_SECRET_DENYLIST_ABSENT');
  else if (denyList.some((f) => !/^[0-9a-f]{16}$/.test(String(f)))) violations.push('PRODUCTION_SECRET_DENYLIST_INVALID');

  if (env.ROBIN_ENVIRONMENT !== 'staging') violations.push('ROBIN_ENVIRONMENT_NOT_STAGING');

  const domains = list(env.APP_SANDBOX_ALLOWED_DOMAINS);
  if (domains.length !== 1 || domains[0] !== record.hostname) violations.push('APP_SANDBOX_ALLOWED_DOMAINS_NOT_EXACT');
  const prefixes = list(env.APP_SANDBOX_ALLOWED_PATH_PREFIXES);
  if (prefixes.length !== 1 || prefixes[0] !== record.pathPrefix) violations.push('APP_SANDBOX_ALLOWED_PATH_PREFIXES_NOT_EXACT');
  if (env.APP_SANDBOX_ALLOW_LOCAL_TEST_HOSTS !== 'false') violations.push('APP_SANDBOX_ALLOW_LOCAL_TEST_HOSTS_NOT_FALSE');
  if (env.APP_SANDBOX_REQUIRE_HTTPS !== 'true') violations.push('APP_SANDBOX_REQUIRE_HTTPS_NOT_TRUE');

  const db = String(env.SPRING_DATASOURCE_URL ?? '');
  if (!db) violations.push('STAGING_DATABASE_URL_MISSING');
  else if (!record.stagingDatabaseFingerprint || fingerprint(db) !== record.stagingDatabaseFingerprint) {
    violations.push('DATABASE_IS_NOT_THE_AUTHORISED_STAGING_DATABASE');
  }

  for (const name of ['APP_SECRETS_KEY', 'WORKER_EVENT_TOKEN']) {
    const v = env[name];
    if (!v) { violations.push(`${name}_MISSING`); continue; }
    if (String(v).length < 32) violations.push(`${name}_TOO_SHORT`);
    if (denyList.includes(fingerprint(v))) violations.push(`${name}_REUSES_A_PRODUCTION_SECRET`);
  }

  // Stage 3I Phase 9: mirrors the worker's own startup rule (worker.js assertWorkerSessionKeyConfigured). The
  // worker refuses to start without a valid key unless memory-only sessions were explicitly allowed, so an
  // absent key is a violation here too, and only the explicit opt-in turns it into a (fail-safe) warning.
  const sessionKey = env.ROBIN_WORKER_SESSION_KEY;
  if (!sessionKey) {
    if (env.ROBIN_ALLOW_EPHEMERAL_WORKER_SESSION === '1') {
      warnings.push('ROBIN_WORKER_SESSION_KEY_ABSENT_EPHEMERAL_SESSIONS_EXPLICITLY_ALLOWED');
    } else {
      violations.push('ROBIN_WORKER_SESSION_KEY_ABSENT_WORKER_WILL_NOT_START');
    }
  } else {
    let ok = false;
    try { ok = Buffer.from(String(sessionKey).trim(), 'base64').length === 32; } catch { ok = false; }
    if (!ok) violations.push('ROBIN_WORKER_SESSION_KEY_NOT_32_BYTES_BASE64');
    if (denyList.includes(fingerprint(sessionKey))) violations.push('ROBIN_WORKER_SESSION_KEY_REUSES_A_PRODUCTION_SECRET');
  }

  // Stage 3G execution package: migration V028 seeds an ENABLED public Greenhouse board on a 15-minute cron, and
  // app.discovery.scheduler-enabled defaults to true. A fresh staging backend would therefore poll a real
  // employer's board and feed real postings into the same pipeline the test turns standing auto-apply on for.
  // Only an explicit "false" is accepted (Spring resolves APP_DISCOVERY_SCHEDULER_ENABLED for that property).
  if (env.APP_DISCOVERY_SCHEDULER_ENABLED !== 'false') violations.push('DISCOVERY_SCHEDULER_NOT_DISABLED');

  // Stage 3G decision pack: JobSeedService runs at startup (app.seed.uk-jobs.enabled defaults to true) and, on a
  // database holding <= 2 jobs (a fresh migration holds V002's two), inserts 25 postings and 10 sources for real
  // employers. Staging could then not truthfully be attested synthetic-only. Only an explicit "false" is accepted.
  if (env.APP_SEED_UK_JOBS_ENABLED !== 'false') violations.push('REAL_EMPLOYER_JOB_SEED_NOT_DISABLED');

  // The worker egress proxy has no off switch; any of these would indicate an attempt to bypass it.
  for (const name of ['HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'NO_PROXY', 'PLAYWRIGHT_DISABLE_FORCED_CHROMIUM_PROXIED_LOOPBACK']) {
    if (env[name]) violations.push(`${name}_SET_ON_WORKER`);
  }
  warnings.push('IN_PROCESS_EGRESS_PROXY_COVERS_CHROMIUM_ONLY_NOT_OTHER_HOST_PROCESSES');
  return { ok: violations.length === 0, violations, warnings };
}

export { fingerprint as secretFingerprint };
