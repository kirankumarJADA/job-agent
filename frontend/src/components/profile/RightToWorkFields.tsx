import React from 'react';
import { WorkEligibility } from '../../types';
import { Alert, Select } from '../ui';

/**
 * What Robin actually does with right-to-work and sponsorship questions on employer forms (the Greenhouse, Lever and
 * Universal field mappers): it reuses only an answer the candidate already confirmed for an identically worded
 * question, and leaves every other such question for the candidate. Kept in one place so the UI never overstates it.
 */
export const LEGAL_ANSWER_RULE =
  'Robin never invents, infers or declares a right-to-work or sponsorship answer for you: it only reuses an answer you ' +
  'have already confirmed for an identically worded question, and any other such question is left for you to answer.';

/** The VisaStatus values the backend accepts (profile.VisaStatus). */
export const VISA_STATUS_OPTIONS: Array<{ value: string; label: string }> = [
  { value: 'NOT_REQUIRED', label: 'I do not need a visa to work in the UK' },
  { value: 'SETTLED_OR_CITIZEN', label: 'UK/Irish citizen, or settled / pre-settled status' },
  { value: 'REQUIRES_SPONSORSHIP', label: 'I need employer visa sponsorship' },
  { value: 'VISA_HELD', label: 'I hold a visa (e.g. Graduate, dependant, other)' },
];

const VISA_KEYS = ['visaStatus', 'visa_status'];
const RIGHT_TO_WORK_KEYS = ['rightToWork', 'right_to_work', 'rightToWorkUk', 'right_to_work_uk'];

/** Same normalisation as WorkEligibility.normalise on the server (so the seed's `requires_sponsorship` reads). */
function normalise(raw: unknown): string {
  return String(raw).trim().toUpperCase().replace(/-/g, '_').replace(/ /g, '_');
}

/** What the stored value says, without guessing: '' = not stated; `unrecognised` keeps an invalid legacy value visible. */
export function readEligibility(value: WorkEligibility | null | undefined): {
  visaStatus: string;
  unrecognisedVisa: string | null;
  rightToWork: '' | 'yes' | 'no';
} {
  const map = (value ?? {}) as Record<string, unknown>;
  const rawVisa = VISA_KEYS.map((k) => map[k]).find((v) => v !== undefined && v !== null);
  let visaStatus = '';
  let unrecognisedVisa: string | null = null;
  if (rawVisa !== undefined) {
    const n = normalise(rawVisa);
    if (VISA_STATUS_OPTIONS.some((o) => o.value === n)) visaStatus = n;
    else unrecognisedVisa = String(rawVisa);
  }
  const rawRtw = RIGHT_TO_WORK_KEYS.map((k) => map[k]).find((v) => v !== undefined && v !== null);
  const rightToWork = rawRtw === true ? 'yes' : rawRtw === false ? 'no' : '';
  return { visaStatus, unrecognisedVisa, rightToWork };
}

/**
 * A new work_eligibility map from the candidate's explicit choices. Every other key in the stored map is kept; only
 * the visa and right-to-work keys are replaced (all spellings, so old and new keys can never disagree). A choice of
 * "Not stated" removes the key: nothing is ever filled in on the candidate's behalf.
 */
export function buildEligibility(
  current: WorkEligibility | null | undefined,
  visaStatus: string,
  rightToWork: '' | 'yes' | 'no',
): WorkEligibility {
  const next: Record<string, unknown> = { ...(current ?? {}) };
  for (const k of [...VISA_KEYS, ...RIGHT_TO_WORK_KEYS]) delete next[k];
  if (visaStatus) next.visaStatus = visaStatus;
  if (rightToWork) next.rightToWork = rightToWork === 'yes';
  return next as WorkEligibility;
}

/** The contradiction the server rejects (WorkEligibility.validationError), shown before saving. */
export function eligibilityContradiction(visaStatus: string, rightToWork: '' | 'yes' | 'no'): string | null {
  if (visaStatus === 'REQUIRES_SPONSORSHIP' && rightToWork === 'yes') {
    return 'You said you need visa sponsorship and also that you have the right to work in the UK without it. Choose one.';
  }
  if ((visaStatus === 'NOT_REQUIRED' || visaStatus === 'SETTLED_OR_CITIZEN') && rightToWork === 'no') {
    return 'You said you do not need a visa but also that you do not have the right to work in the UK. Choose one.';
  }
  return null;
}

interface Props {
  value: WorkEligibility | null | undefined;
  onChange: (next: WorkEligibility) => void;
}

export const RightToWorkFields: React.FC<Props> = ({ value, onChange }) => {
  const { visaStatus, unrecognisedVisa, rightToWork } = readEligibility(value);
  const contradiction = eligibilityContradiction(visaStatus, rightToWork);
  const unknown = !visaStatus && !rightToWork;

  return (
    <fieldset className="space-y-3 rounded-lg border border-line p-4" aria-label="Right to work in the UK">
      <legend className="px-1 text-xs font-semibold uppercase tracking-wider text-ink-muted">Right to work in the UK</legend>
      <div className="grid gap-4 md:grid-cols-2">
        <div>
          <label htmlFor="visa-status" className="mb-1 block text-xs font-semibold text-ink-soft">Visa status</label>
          <Select
            id="visa-status"
            value={unrecognisedVisa !== null ? '__unrecognised__' : visaStatus}
            onChange={(e) => onChange(buildEligibility(value, e.target.value === '__unrecognised__' ? '' : e.target.value, rightToWork))}
          >
            <option value="">Not stated</option>
            {unrecognisedVisa !== null && (
              <option value="__unrecognised__" disabled>{`Unrecognised saved value: "${unrecognisedVisa}"`}</option>
            )}
            {VISA_STATUS_OPTIONS.map((o) => (
              <option key={o.value} value={o.value}>{o.label}</option>
            ))}
          </Select>
        </div>
        <div>
          <label htmlFor="right-to-work" className="mb-1 block text-xs font-semibold text-ink-soft">
            Do you have the right to work in the UK without sponsorship?
          </label>
          <Select
            id="right-to-work"
            value={rightToWork}
            onChange={(e) => onChange(buildEligibility(value, unrecognisedVisa !== null ? '' : visaStatus, e.target.value as '' | 'yes' | 'no'))}
          >
            <option value="">Not stated</option>
            <option value="yes">Yes</option>
            <option value="no">No</option>
          </Select>
        </div>
      </div>
      {unrecognisedVisa !== null && (
        <Alert tone="warn">
          Your saved visa status is not one Robin recognises, so Robin treats your eligibility as unknown. It has not been
          changed. Choose your status above to replace it.
        </Alert>
      )}
      {unknown && unrecognisedVisa === null && (
        <p className="text-xs text-ink-muted" data-testid="rtw-unknown-note">
          Not stated: Robin will not assume you can work without restriction. Automatic applications stay off until you
          state your status. {LEGAL_ANSWER_RULE}
        </p>
      )}
      {visaStatus === 'VISA_HELD' && (
        <Alert tone="warn">
          Holding a visa does not by itself establish an unrestricted right to work. Robin treats this as unverified: it
          will not submit applications automatically for you. {LEGAL_ANSWER_RULE}
        </Alert>
      )}
      {contradiction && <Alert tone="error">{contradiction}</Alert>}
    </fieldset>
  );
};
