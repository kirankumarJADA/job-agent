import React, { useState } from 'react';
import type { ApiError } from '../api/client';
import { Alert, PrimaryButton, SecondaryButton } from './ui';

/** The server's 409 body when only an acknowledgement of unverified sponsorship stands in the way. */
export interface SponsorshipAckPrompt {
  error: string;
  acknowledgement: string;
  policyVersion: string;
}

export const SPONSORSHIP_ACK_CODE = 'SPONSORSHIP_ACKNOWLEDGEMENT_REQUIRED';

/** The prompt to show when `err` is the server asking for an acknowledgement; otherwise null. */
export function sponsorshipAckPrompt(err: unknown): SponsorshipAckPrompt | null {
  // Read structurally (status + parsed body, as ApiError carries them) rather than by class identity.
  const e = err as Partial<Pick<ApiError, 'status' | 'body'>> | null;
  if (!e || typeof e !== 'object' || e.status !== 409) return null;
  const body = e.body as Record<string, unknown> | undefined;
  if (!body || body.code !== SPONSORSHIP_ACK_CODE) return null;
  return {
    error: String(body.error ?? 'Employer sponsorship has not been verified.'),
    acknowledgement: String(body.acknowledgement ?? ''),
    policyVersion: String(body.policyVersion ?? ''),
  };
}

interface Props {
  prompt: SponsorshipAckPrompt;
  busy?: boolean;
  onConfirm: () => void;
  onCancel: () => void;
}

/**
 * Asks the candidate to explicitly acknowledge that the employer's visa sponsorship is unverified before a manual
 * application is created. Continue stays disabled until the box is ticked; nothing is sent until they press it.
 */
export const SponsorshipAcknowledgementPanel: React.FC<Props> = ({ prompt, busy, onConfirm, onCancel }) => {
  const [checked, setChecked] = useState(false);
  return (
    <div className="space-y-3" role="group" aria-label="Unverified sponsorship acknowledgement">
      <Alert tone="warn">
        <strong>Employer sponsorship has not been verified.</strong> {prompt.error}
      </Alert>
      <label className="flex items-start gap-2 text-sm text-ink">
        <input
          type="checkbox"
          checked={checked}
          onChange={(e) => setChecked(e.target.checked)}
          className="mt-1"
        />
        <span>{prompt.acknowledgement}</span>
      </label>
      <div className="flex gap-2">
        <PrimaryButton type="button" disabled={!checked || busy} onClick={onConfirm}>
          {busy ? 'Continuing…' : 'Continue with this application'}
        </PrimaryButton>
        <SecondaryButton type="button" onClick={onCancel}>Cancel</SecondaryButton>
      </div>
    </div>
  );
};
