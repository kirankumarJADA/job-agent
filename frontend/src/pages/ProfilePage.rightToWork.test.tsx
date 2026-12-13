// @vitest-environment jsdom
import React from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { apiFetch } from '../api/client';
import { ProfilePage } from './ProfilePage';
import { buildEligibility, eligibilityContradiction, readEligibility } from '../components/profile/RightToWorkFields';

afterEach(() => cleanup());

vi.mock('../api/client', () => ({
  apiFetch: vi.fn(),
  setIdTokenProvider: vi.fn(),
  API_BASE: 'http://test/api/v1',
  ApiError: class ApiError extends Error {},
}));

const mockedApiFetch = vi.mocked(apiFetch);

/** A tiny in-memory backend: PUT /profile stores the body's fields, GET /profile returns them. */
function serverWith(initialEligibility: Record<string, unknown>) {
  const stored: Record<string, unknown> = {
    id: 'prof-1', user_id: 'user-1', headline: 'Engineer', location: 'London', phone: '+44 7700 900111',
    professional_summary: 'Summary', work_eligibility: initialEligibility, career_goals: {},
    master_revision: 1, setup_status: 'READY',
  };
  const puts: Array<Record<string, unknown>> = [];
  mockedApiFetch.mockImplementation(async (path: string, options?: RequestInit) => {
    if (path === '/profile' && options?.method === 'PUT') {
      const body = JSON.parse(String(options.body));
      puts.push(body);
      Object.assign(stored, {
        headline: body.headline, phone: body.phone, location: body.location,
        professional_summary: body.professionalSummary, work_eligibility: body.workEligibility,
      });
      return stored;
    }
    if (path === '/profile') {
      return { profile: { ...stored }, evidence: [], experiences: [], education: [], projects: [], skills: [], certifications: [] };
    }
    return {};
  });
  return { stored, puts };
}

async function renderLoaded() {
  render(React.createElement(ProfilePage));
  await waitFor(() => expect(screen.getByLabelText('Visa status')).toBeTruthy());
}

const visaSelect = () => screen.getByLabelText('Visa status') as HTMLSelectElement;
const rtwSelect = () => screen.getByLabelText(/right to work in the UK without sponsorship/) as HTMLSelectElement;

describe('Right-to-work helpers', () => {
  it('reads both key styles and never guesses a missing value', () => {
    expect(readEligibility({ visa_status: 'requires_sponsorship', right_to_work_uk: false }))
      .toEqual({ visaStatus: 'REQUIRES_SPONSORSHIP', unrecognisedVisa: null, rightToWork: 'no' });
    expect(readEligibility({})).toEqual({ visaStatus: '', unrecognisedVisa: null, rightToWork: '' });
    expect(readEligibility({ visa_status: 'Citizen' }).unrecognisedVisa).toBe('Citizen');
  });

  it('replaces every spelling of the visa and right-to-work keys and keeps unrelated keys', () => {
    expect(buildEligibility({ visa_status: 'x', right_to_work_uk: true, note: 'kept' }, 'VISA_HELD', ''))
      .toEqual({ note: 'kept', visaStatus: 'VISA_HELD' });
    expect(buildEligibility({ visaStatus: 'NOT_REQUIRED', rightToWork: true }, '', '')).toEqual({});
  });

  it('flags the same contradictions the server rejects', () => {
    expect(eligibilityContradiction('REQUIRES_SPONSORSHIP', 'yes')).toBeTruthy();
    expect(eligibilityContradiction('SETTLED_OR_CITIZEN', 'no')).toBeTruthy();
    expect(eligibilityContradiction('VISA_HELD', 'yes')).toBeNull();
    expect(eligibilityContradiction('', '')).toBeNull();
  });
});

describe('ProfilePage right-to-work controls', () => {
  beforeEach(() => vi.clearAllMocks());

  const states: Array<{ visa: string; rtw: '' | 'yes' | 'no'; expected: Record<string, unknown> }> = [
    { visa: '', rtw: '', expected: {} },
    { visa: 'NOT_REQUIRED', rtw: 'yes', expected: { visaStatus: 'NOT_REQUIRED', rightToWork: true } },
    { visa: 'SETTLED_OR_CITIZEN', rtw: 'yes', expected: { visaStatus: 'SETTLED_OR_CITIZEN', rightToWork: true } },
    { visa: 'REQUIRES_SPONSORSHIP', rtw: 'no', expected: { visaStatus: 'REQUIRES_SPONSORSHIP', rightToWork: false } },
    { visa: 'VISA_HELD', rtw: '', expected: { visaStatus: 'VISA_HELD' } },
  ];

  for (const state of states) {
    it(`saves and reloads ${state.visa || 'Not stated'} / ${state.rtw || 'not stated'}`, async () => {
      const user = userEvent.setup();
      // Start from a different state so every case is a real change.
      const server = serverWith({ visaStatus: 'NOT_REQUIRED', rightToWork: true, note: 'kept' });
      await renderLoaded();

      await user.selectOptions(visaSelect(), state.visa);
      await user.selectOptions(rtwSelect(), state.rtw);
      await user.click(screen.getByRole('button', { name: 'Save Master Profile' }));

      await waitFor(() => expect(server.puts).toHaveLength(1));
      expect(server.puts[0].workEligibility).toEqual({ ...state.expected, note: 'kept' });
      // Unrelated profile fields go back exactly as loaded.
      expect(server.puts[0]).toMatchObject({ headline: 'Engineer', phone: '+44 7700 900111', location: 'London' });

      // The page reloads from the server and shows the saved state.
      await waitFor(() => expect(visaSelect().value).toBe(state.visa));
      expect(rtwSelect().value).toBe(state.rtw);
    });
  }

  it('makes Not stated explicit and says Robin will not assume unrestricted permission', async () => {
    serverWith({});
    await renderLoaded();
    expect(visaSelect().value).toBe('');
    const note = screen.getByTestId('rtw-unknown-note').textContent ?? '';
    expect(note).toMatch(/will not assume you can work without restriction/);
    // Accurate about answer reuse, never a blanket "Robin never answers" promise.
    expect(note).toContain('only reuses an answer you have already confirmed for an identically worded question');
    expect(note).not.toMatch(/never answers/);
  });

  it('explains that holding a visa does not establish unrestricted permission', async () => {
    serverWith({ visaStatus: 'VISA_HELD' });
    await renderLoaded();
    expect(screen.getByText(/Holding a visa does not by itself establish an unrestricted right to work/)).toBeTruthy();
  });

  it('sends an unrecognised legacy value back untouched on an unrelated edit and says it was not changed', async () => {
    const user = userEvent.setup();
    const legacy = { visa_status: 'Citizen', right_to_work_uk: 'yes' };
    const server = serverWith(legacy);
    await renderLoaded();
    expect(screen.getByText(/saved visa status is not one Robin recognises/)).toBeTruthy();

    const headline = screen.getByLabelText('Headline');
    await user.clear(headline);
    await user.type(headline, 'Staff Engineer');
    await user.click(screen.getByRole('button', { name: 'Save Master Profile' }));

    await waitFor(() => expect(server.puts).toHaveLength(1));
    expect(server.puts[0].workEligibility).toEqual(legacy);
    expect(server.puts[0].headline).toBe('Staff Engineer');
  });

  it('refuses to save a contradictory choice', async () => {
    const user = userEvent.setup();
    const server = serverWith({});
    await renderLoaded();
    await user.selectOptions(visaSelect(), 'REQUIRES_SPONSORSHIP');
    await user.selectOptions(rtwSelect(), 'yes');
    await user.click(screen.getByRole('button', { name: 'Save Master Profile' }));
    expect(server.puts).toHaveLength(0);
    expect(screen.getAllByText(/need visa sponsorship and also that you have the right to work/).length).toBeGreaterThan(0);
  });
});
