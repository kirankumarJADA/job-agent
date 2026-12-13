import React, { useEffect, useState } from 'react';
import { apiFetch } from '../../api/client';
import { Alert } from '../ui';

/**
 * What an incomplete Master Profile means, stated once so every page says the same thing. It matches the backend:
 * automatic decisions, standing authorization and the pre-submit fence all require setup to be READY, and any
 * profile or evidence edit resets it (V013), while applications the candidate starts and approves are unaffected.
 */
export const SETUP_PAUSED_TEXT =
  'Automatic applications are paused: Robin will not create applications automatically or submit any application ' +
  'on its own until your Master Profile setup is complete. Applications you start and approve yourself are not affected.';

export const SETUP_RECOVERY_TEXT =
  'To resume, review your Master Profile and press “Mark Master Profile complete” on the Master Profile page.';

export const SETUP_RESET_TEXT =
  'This change reset your Master Profile setup to incomplete, because Robin re-checks your profile after every edit.';

const MISSING_LABELS: Record<string, string> = {
  headline: 'a headline',
  professionalSummary: 'a professional summary',
  education: 'education',
  workExperience: 'work experience',
  skills: 'skills',
};

/** "Add a headline, education and skills first." from the API's `missing` list; null when nothing is listed. */
export function missingSetupText(missing: unknown): string | null {
  if (!Array.isArray(missing) || missing.length === 0) return null;
  const items = missing.map((m) => MISSING_LABELS[String(m)] ?? String(m));
  const list = items.length === 1 ? items[0] : `${items.slice(0, -1).join(', ')} and ${items[items.length - 1]}`;
  return `Setup cannot be completed yet. Add ${list} first, then press “Mark Master Profile complete” again.`;
}

interface BannerProps {
  /** True when the incomplete state was caused by an edit the candidate just saved. */
  justReset?: boolean;
  /** Shown on pages other than the profile page: where to go to restore READY. */
  linkToProfile?: boolean;
}

/** The incomplete-setup banner: what is paused and how to resume. */
export const ProfileSetupBanner: React.FC<BannerProps> = ({ justReset, linkToProfile }) => (
  <div data-testid="profile-setup-banner">
    <Alert tone="warn">
      <strong>Master Profile setup is incomplete.</strong> {justReset ? `${SETUP_RESET_TEXT} ` : ''}
      {SETUP_PAUSED_TEXT} {SETUP_RECOVERY_TEXT}
      {linkToProfile && (
        <>
          {' '}
          <a href="/profile" className="font-semibold underline">Go to Master Profile</a>
        </>
      )}
    </Alert>
  </div>
);

/**
 * For pages that configure automatic behaviour: loads the candidate's profile and shows the banner when setup is not
 * READY. Shows nothing while loading or if the profile cannot be read (it never claims a state it has not seen).
 */
export const ProfileSetupNotice: React.FC = () => {
  const [status, setStatus] = useState<string | null>(null);
  useEffect(() => {
    let live = true;
    // Wrapped so a failed or absent response can never break the page hosting the notice.
    Promise.resolve()
      .then(() => apiFetch<Record<string, unknown>>('/profile'))
      .then((res) => {
        const p = (res?.profile ?? res) as Record<string, unknown> | undefined;
        const s = p?.setup_status ?? p?.setupStatus;
        if (live && typeof s === 'string') setStatus(s);
      })
      .catch(() => undefined);
    return () => {
      live = false;
    };
  }, []);
  if (status === null || status === 'READY') return null;
  return <ProfileSetupBanner linkToProfile />;
};
