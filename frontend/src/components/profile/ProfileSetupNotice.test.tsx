// @vitest-environment jsdom
import React from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter } from 'react-router-dom';
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { apiFetch } from '../../api/client';
import { ProfilePage } from '../../pages/ProfilePage';
import { AutoApplyPage } from '../../pages/AutoApplyPage';
import { ApprovalRulesPage } from '../../pages/ApprovalRulesPage';
import {
  ProfileSetupNotice,
  SETUP_PAUSED_TEXT,
  SETUP_RECOVERY_TEXT,
  SETUP_RESET_TEXT,
  missingSetupText,
} from './ProfileSetupNotice';

vi.mock('../../api/client', () => ({
  ApiError: class ApiError extends Error {
    status: number;
    body?: unknown;
    constructor(status: number, message: string, body?: unknown) {
      super(message);
      this.status = status;
      this.body = body;
    }
  },
  apiFetch: vi.fn(),
  setIdTokenProvider: vi.fn(),
  API_BASE: 'http://test/api/v1',
}));

const mockedApiFetch = vi.mocked(apiFetch);
afterEach(() => cleanup());

function profileResponse(setup: 'READY' | 'INCOMPLETE') {
  return {
    profile: {
      id: 'prof-1', user_id: 'user-1', headline: 'Engineer', location: 'London', phone: '+44 7700 900111',
      professional_summary: 'Summary', work_eligibility: { visaStatus: 'SETTLED_OR_CITIZEN', rightToWork: true },
      career_goals: {}, master_revision: 3, setup_status: setup,
    },
    evidence: [], experiences: [], education: [], projects: [], skills: [], certifications: [],
  };
}

describe('setup wording', () => {
  it('never implies Robin keeps submitting while setup is incomplete', () => {
    expect(SETUP_PAUSED_TEXT).toContain('Automatic applications are paused');
    expect(SETUP_PAUSED_TEXT).toContain('will not create applications automatically or submit any application on its own');
    expect(SETUP_RECOVERY_TEXT).toContain('Mark Master Profile complete');
  });

  it('turns the API missing list into the action required', () => {
    expect(missingSetupText(['headline', 'skills'])).toBe(
      'Setup cannot be completed yet. Add a headline and skills first, then press “Mark Master Profile complete” again.');
    expect(missingSetupText(['education', 'workExperience', 'skills'])).toContain('Add education, work experience and skills first');
    expect(missingSetupText([])).toBeNull();
    expect(missingSetupText(undefined)).toBeNull();
  });
});

describe('ProfileSetupNotice on pages that configure automatic behaviour', () => {
  beforeEach(() => vi.clearAllMocks());

  it('shows what is paused and how to resume when setup is incomplete', async () => {
    mockedApiFetch.mockImplementation(async (path: string) => (path === '/profile' ? profileResponse('INCOMPLETE') : {}));
    render(React.createElement(ProfileSetupNotice));
    const banner = await screen.findByTestId('profile-setup-banner');
    expect(banner.textContent).toContain(SETUP_PAUSED_TEXT);
    expect(banner.textContent).toContain(SETUP_RECOVERY_TEXT);
    expect(screen.getByRole('link', { name: 'Go to Master Profile' }).getAttribute('href')).toBe('/profile');
  });

  it('shows nothing when setup is complete or the profile cannot be read', async () => {
    mockedApiFetch.mockImplementation(async () => profileResponse('READY'));
    const ready = render(React.createElement(ProfileSetupNotice));
    await waitFor(() => expect(mockedApiFetch).toHaveBeenCalledWith('/profile'));
    expect(screen.queryByTestId('profile-setup-banner')).toBeNull();
    ready.unmount();

    mockedApiFetch.mockImplementation(async () => { throw new Error('offline'); });
    render(React.createElement(ProfileSetupNotice));
    await waitFor(() => expect(mockedApiFetch).toHaveBeenCalledTimes(2));
    expect(screen.queryByTestId('profile-setup-banner')).toBeNull();
  });

  it('appears on Auto Apply and Auto-Approval Rules when setup is incomplete', async () => {
    mockedApiFetch.mockImplementation(async (path: string) => {
      if (path === '/profile') return profileResponse('INCOMPLETE');
      if (path === '/approval-rules') {
        return { availability: 'CONFIGURED', configured: true, autoApproveEnabled: true, minScore: 85,
          applicationMode: 'ASSISTED', assistedFloor: 85 };
      }
      if (path === '/auto-apply/settings') {
        return { enabled: true, configured: true, minScore: 75, dailyCap: 10, maxBatchSize: 25, remoteType: null,
          location: null, employmentType: null, salaryMin: null };
      }
      if (String(path).startsWith('/auto-apply/runs')) return { items: [] };
      return {};
    });
    for (const page of [AutoApplyPage, ApprovalRulesPage]) {
      const view = render(React.createElement(MemoryRouter, null, React.createElement(page)));
      const banner = await screen.findByTestId('profile-setup-banner');
      expect(banner.textContent).toContain('Automatic applications are paused');
      view.unmount();
    }
  });
});

describe('ProfilePage readiness reset and recovery', () => {
  beforeEach(() => vi.clearAllMocks());

  it('tells the candidate when their edit reset setup, and clears it once setup is completed again', async () => {
    const user = userEvent.setup();
    let setup: 'READY' | 'INCOMPLETE' = 'READY';
    mockedApiFetch.mockImplementation(async (path: string, init?: RequestInit) => {
      if (path === '/profile' && init?.method === 'PUT') { setup = 'INCOMPLETE'; return {}; } // the backend resets READY
      if (path === '/profile/complete') { setup = 'READY'; return { setupStatus: 'READY' }; }
      if (path === '/profile') return profileResponse(setup);
      return [];
    });
    render(React.createElement(ProfilePage));
    await screen.findByText('Setup complete');
    expect(screen.queryByTestId('profile-setup-banner')).toBeNull();

    await user.click(screen.getByRole('button', { name: 'Save Master Profile' }));
    const banner = await screen.findByTestId('profile-setup-banner');
    expect(banner.textContent).toContain(SETUP_RESET_TEXT);
    expect(banner.textContent).toContain(SETUP_PAUSED_TEXT);
    expect(banner.textContent).toContain(SETUP_RECOVERY_TEXT);
    expect(screen.getByText('Setup incomplete')).toBeTruthy();

    await user.click(screen.getByRole('button', { name: 'Mark Master Profile complete' }));
    await screen.findByText('Setup complete');
    expect(screen.queryByTestId('profile-setup-banner')).toBeNull();
    expect(screen.getByText(/Automatic applications can resume within your approval rules/)).toBeTruthy();
  });

  it('an already-incomplete profile shows the pause and recovery guidance without claiming this edit reset it', async () => {
    mockedApiFetch.mockImplementation(async (path: string) => (path === '/profile' ? profileResponse('INCOMPLETE') : []));
    render(React.createElement(ProfilePage));
    const banner = await screen.findByTestId('profile-setup-banner');
    expect(banner.textContent).toContain(SETUP_PAUSED_TEXT);
    expect(banner.textContent).not.toContain(SETUP_RESET_TEXT);
  });

  it('when completion is refused, says exactly what to add instead of restoring READY', async () => {
    const user = userEvent.setup();
    mockedApiFetch.mockImplementation(async (path: string) => {
      if (path === '/profile/complete') {
        throw Object.assign(new Error('{"setupStatus":"INCOMPLETE"}'), {
          status: 400, body: { setupStatus: 'INCOMPLETE', missing: ['headline', 'skills'] } });
      }
      if (path === '/profile') return profileResponse('INCOMPLETE');
      return [];
    });
    render(React.createElement(ProfilePage));
    await user.click(await screen.findByRole('button', { name: 'Mark Master Profile complete' }));
    expect(await screen.findByText(/Add a headline and skills first/)).toBeTruthy();
    expect(screen.getByText('Setup incomplete')).toBeTruthy();
    expect(screen.getByTestId('profile-setup-banner')).toBeTruthy();
  });
});
