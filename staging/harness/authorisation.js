/**
 * Stage 3G — the operator authorisation record and the gate built on it.
 *
 * Nothing in the external harness runs unless a record passes every check
 * below AND the current time is inside its test window. A reachable URL, a DNS
 * record or an environment variable is never treated as permission.
 *
 * The record is a JSON file kept OUTSIDE the repository (it names an operator);
 * `authorisation.example.json` documents the shape with placeholders only.
 */
import net from 'node:net';

export const MAX_WINDOW_DAYS = 14;
export const MAX_RETENTION_AFTER_WINDOW_DAYS = 7;
const DAY = 86_400_000;

const HOST_RE = /^(?=.{4,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/;
const FORBIDDEN_HOST_PARTS = ['localhost', '.local', '.internal', '.lan', '.home.arpa', 'workers.dev', 'pages.dev',
  'example.com', 'example.net', 'example.org'];

// Stage 3I Phase 9: only a full ISO-8601 instant with an explicit offset is a timestamp. Date.parse alone is
// lenient: it read the template's "REPLACE-ISO-8601" as the year 8601 and "approved sometime 2026" as 2026-01-01.
const ISO_INSTANT_RE = /^\d{4}-(0[1-9]|1[0-2])-(0[1-9]|[12]\d|3[01])T([01]\d|2[0-3]):[0-5]\d(:[0-5]\d(\.\d{1,3})?)?(Z|[+-]([01]\d|2[0-3]):[0-5]\d)$/;

// Placeholder text a template leaves behind. A record still carrying any of it is not an authorisation.
const PLACEHOLDER_RE = /\b(REPLACE|CHANGE[-_ ]?ME|PLACEHOLDER|TODO|TBD|FIXME|XXX+)\b|^<[^>]*>$/i;

function iso(v) {
  if (typeof v !== 'string' || !ISO_INSTANT_RE.test(v)) return null;
  // Date.parse rolls impossible calendar dates forward ("2026-02-31" becomes 3 March); refuse them instead.
  const year = Number(v.slice(0, 4));
  const month = Number(v.slice(5, 7));
  const day = Number(v.slice(8, 10));
  if (day > new Date(Date.UTC(year, month, 0)).getUTCDate()) return null;
  const t = Date.parse(v);
  return Number.isFinite(t) ? t : null;
}

function present(v) {
  return typeof v === 'string' && v.trim().length > 0;
}

/** Dotted paths of every string value that is still template placeholder text (keys starting with `_` are notes). */
function placeholderFields(value, prefix = '') {
  if (typeof value === 'string') return PLACEHOLDER_RE.test(value.trim()) ? [prefix || '(root)'] : [];
  if (Array.isArray(value)) return value.flatMap((v, i) => placeholderFields(v, `${prefix}[${i}]`));
  if (value && typeof value === 'object') {
    return Object.entries(value)
      .filter(([k]) => !k.startsWith('_'))
      .flatMap(([k, v]) => placeholderFields(v, prefix ? `${prefix}.${k}` : k));
  }
  return [];
}

/**
 * Validates an authorisation record. Returns { valid, reasons, record } where
 * `reasons` lists every failed check (never any secret or contact detail).
 */
export function validateAuthorisation(record, { now = Date.now() } = {}) {
  const reasons = [];
  if (!record || typeof record !== 'object') {
    return { valid: false, reasons: ['AUTHORISATION_RECORD_ABSENT'], record: null };
  }
  if (record.version !== 1) reasons.push('UNSUPPORTED_RECORD_VERSION');
  if (placeholderFields(record).length > 0) reasons.push('PLACEHOLDER_VALUE_PRESENT');

  const host = String(record.hostname ?? '');
  if (host !== host.toLowerCase() || !HOST_RE.test(host) || net.isIP(host) || host.includes('*')
      || FORBIDDEN_HOST_PARTS.some((p) => host === p.replace(/^\./, '') || host.endsWith(p))) {
    reasons.push('HOSTNAME_NOT_AN_EXACT_OPERATOR_FQDN');
  }
  const prefix = String(record.pathPrefix ?? '');
  if (!/^\/[a-z0-9-]+(\/[a-z0-9-]+)*\/$/.test(prefix)) reasons.push('PATH_PREFIX_INVALID');

  if (record.nonProduction !== true) reasons.push('NON_PRODUCTION_NOT_CONFIRMED');
  if (record.syntheticDataOnly !== true) reasons.push('SYNTHETIC_DATA_ONLY_NOT_CONFIRMED');

  const start = iso(record.window?.start);
  const end = iso(record.window?.end);
  if (start === null || end === null || end <= start) reasons.push('TEST_WINDOW_INVALID');
  else {
    if (end - start > MAX_WINDOW_DAYS * DAY) reasons.push('TEST_WINDOW_TOO_LONG');
    if (now < start) reasons.push('TEST_WINDOW_NOT_STARTED');
    if (now > end) reasons.push('TEST_WINDOW_EXPIRED');
  }

  if (!present(record.operator?.name) || !present(record.operator?.contact)) reasons.push('TEST_OPERATOR_MISSING');
  if (!present(record.approval?.approvedBy) || iso(record.approval?.approvedAt) === null) reasons.push('WRITTEN_APPROVAL_MISSING');
  else if (start !== null && iso(record.approval.approvedAt) > start) reasons.push('APPROVAL_AFTER_WINDOW_START');

  if (!present(record.syntheticCandidate?.label) || record.syntheticCandidate?.realPersonalData !== false) {
    reasons.push('SYNTHETIC_CANDIDATE_NOT_DECLARED');
  }
  if (!present(record.syntheticDocuments?.cv) || record.syntheticDocuments?.generatedFromSyntheticProfile !== true) {
    reasons.push('SYNTHETIC_DOCUMENTS_NOT_DECLARED');
  }
  // Stage 3I Phase 9: the isolated staging database is part of the authorisation, not optional. Without its
  // fingerprint the configuration gate could not tell the staging database from any other.
  if (!/^[0-9a-f]{16}$/.test(String(record.stagingDatabaseFingerprint ?? ''))) {
    reasons.push('STAGING_DATABASE_FINGERPRINT_MISSING');
  }
  if (record.testAccount) {
    if (record.testAccount.host !== host || record.testAccount.storedVia !== 'employer-credentials-api') {
      reasons.push('TEST_ACCOUNT_NOT_SCOPED_TO_HOST');
    }
    if ('password' in record.testAccount || 'secret' in record.testAccount) reasons.push('SECRET_IN_AUTHORISATION_RECORD');
  }
  if (record.mailbox && !/^[^@\s]+@[a-z0-9.-]+$/.test(String(record.mailbox.address ?? ''))) reasons.push('MAILBOX_INVALID');

  const retention = iso(record.teardown?.retentionDeadline);
  if (!present(record.teardown?.mechanism) || retention === null) reasons.push('TEARDOWN_NOT_DEFINED');
  else if (end !== null && retention > end + MAX_RETENTION_AFTER_WINDOW_DAYS * DAY) reasons.push('RETENTION_TOO_LONG');

  const scenarios = record.scenariosAuthorised;
  if (!Array.isArray(scenarios) || scenarios.length === 0
      || scenarios.some((n) => !Number.isInteger(n) || n < 1 || n > 15) || new Set(scenarios).size !== scenarios.length) {
    reasons.push('SCENARIOS_NOT_AUTHORISED');
  }
  return { valid: reasons.length === 0, reasons, record: reasons.length === 0 ? record : null };
}

/** Scenario-level gate: submission scenarios (13–15) must be explicitly listed. */
export function scenarioPermitted(validation, scenario) {
  return Boolean(validation?.valid && validation.record.scenariosAuthorised.includes(scenario));
}
