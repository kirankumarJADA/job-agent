// @vitest-environment jsdom
import React from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { apiFetch } from '../api/client';
import { PreferencesPage } from './PreferencesPage';

afterEach(() => cleanup());

vi.mock('../api/client', () => ({
  apiFetch: vi.fn(),
  setIdTokenProvider: vi.fn(),
  API_BASE: 'http://test/api/v1',
}));

const mockedApiFetch = vi.mocked(apiFetch);

const BASE_PREFS = {
  id: 'pref-1',
  profileId: 'profile-1',
  titles: ['Backend Engineer'],
  keywordsInclude: [],
  keywordsExclude: [],
  requiredSkills: ['Java'],
  locationsAllowed: ['UK'],
  remoteTypes: ['REMOTE', 'HYBRID'],
  employmentTypes: ['FULL_TIME'],
  experienceLevels: [],
  salaryMinGbp: 60000,
  sponsorshipPolicy: 'SHOW_ALL' as const,
  applicationMode: 'ASSISTED' as const,
  scoringWeights: { skill: 30, experience: 15, visa: 20, location: 10, salary: 10, career: 10, difficulty: 5 },
  isActive: true,
};

describe('PreferencesPage Phase 9 country/region selection', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mockedApiFetch.mockImplementation(async (path: string) => {
      if (path === '/preferences') return { ...BASE_PREFS, extraFilters: { countries: ['GB'] } };
      throw new Error('Unexpected API path: ' + path);
    });
  });

  it('selects no country when the candidate has never set one, and says the UK is searched by default', async () => {
    mockedApiFetch.mockImplementation(async (path: string) => {
      if (path === '/preferences') return { ...BASE_PREFS, extraFilters: {} };
      throw new Error('Unexpected API path: ' + path);
    });
    render(React.createElement(PreferencesPage));
    await screen.findByText('Countries to search');

    expect(screen.getByRole('button', { name: 'United Kingdom' }).getAttribute('aria-pressed')).toBe('false');
    expect(screen.getByRole('button', { name: 'United States' }).getAttribute('aria-pressed')).toBe('false');
    expect(screen.getByText(/Robin searches the United Kingdom by default/)).toBeTruthy();
  });

  it('shows the United Kingdom selected when the candidate saved it', async () => {
    render(React.createElement(PreferencesPage));
    await screen.findByText('Countries to search');

    expect(screen.getByRole('button', { name: 'United Kingdom' }).getAttribute('aria-pressed')).toBe('true');
    expect(screen.getByRole('button', { name: 'United States' }).getAttribute('aria-pressed')).toBe('false');
  });

  it('loads the candidate\'s previously saved countries from extraFilters', async () => {
    mockedApiFetch.mockImplementation(async (path: string) => {
      if (path === '/preferences') return { ...BASE_PREFS, extraFilters: { countries: ['GB', 'DE'] } };
      throw new Error('Unexpected API path: ' + path);
    });
    render(React.createElement(PreferencesPage));
    await screen.findByText('Countries to search');

    expect(screen.getByRole('button', { name: 'United Kingdom' }).getAttribute('aria-pressed')).toBe('true');
    expect(screen.getByRole('button', { name: 'Germany' }).getAttribute('aria-pressed')).toBe('true');
    expect(screen.getByRole('button', { name: 'United States' }).getAttribute('aria-pressed')).toBe('false');
  });

  it('saving sends the selected countries inside extraFilters, never replacing other extraFilters keys', async () => {
    mockedApiFetch.mockImplementation(async (path: string) => {
      if (path === '/preferences') return { ...BASE_PREFS, extraFilters: { countries: ['GB'], other: 'kept' } };
      throw new Error('Unexpected API path: ' + path);
    });
    render(React.createElement(PreferencesPage));
    await screen.findByText('Countries to search');

    await userEvent.click(screen.getByRole('button', { name: 'Germany' }));
    mockedApiFetch.mockImplementation(async (path: string, options?: RequestInit) => {
      if (path === '/preferences' && options?.method === 'PUT') return { ...BASE_PREFS, extraFilters: { countries: ['GB', 'DE'], other: 'kept' } };
      if (path === '/preferences') return { ...BASE_PREFS, extraFilters: { countries: ['GB'], other: 'kept' } };
      throw new Error('Unexpected API path: ' + path);
    });

    await userEvent.click(screen.getByRole('button', { name: 'Save job search preferences' }));

    const putCall = await vi.waitFor(() => {
      const call = mockedApiFetch.mock.calls.find(([p, o]) => p === '/preferences' && (o as RequestInit | undefined)?.method === 'PUT');
      if (!call) throw new Error('PUT not yet called');
      return call;
    });
    const body = JSON.parse(String((putCall[1] as RequestInit).body));
    expect(body.extraFilters).toEqual({ countries: ['GB', 'DE'], other: 'kept' });
  });

  it('deselecting every country saves no country restriction (the backend searches GB by default)', async () => {
    render(React.createElement(PreferencesPage));
    await screen.findByText('Countries to search');

    await userEvent.click(screen.getByRole('button', { name: 'United Kingdom' }));
    expect(await screen.findByText(/Robin searches the United Kingdom by default/)).toBeTruthy();

    const body = await saveAndCapturePutBody();
    expect(body.extraFilters).toEqual({});
  });
});

/** Clicks Save and returns the parsed PUT /preferences body. */
async function saveAndCapturePutBody(): Promise<Record<string, any>> {
  const loaded = mockedApiFetch.getMockImplementation();
  mockedApiFetch.mockImplementation(async (path: string, options?: RequestInit) => {
    if (path === '/preferences' && options?.method === 'PUT') return JSON.parse(String(options.body));
    return loaded ? loaded(path, options) : undefined;
  });
  await userEvent.click(screen.getByRole('button', { name: 'Save job search preferences' }));
  const putCall = await vi.waitFor(() => {
    const call = mockedApiFetch.mock.calls.find(([p, o]) => p === '/preferences' && (o as RequestInit | undefined)?.method === 'PUT');
    if (!call) throw new Error('PUT not yet called');
    return call;
  });
  return JSON.parse(String((putCall[1] as RequestInit).body));
}

function loadPreferences(prefs: Record<string, unknown>) {
  mockedApiFetch.mockImplementation(async (path: string) => {
    if (path === '/preferences') return prefs;
    throw new Error('Unexpected API path: ' + path);
  });
}

/** A preference set the candidate has never filled in: every restriction empty, no salary floor. */
const UNSET_PREFS = {
  id: 'pref-2',
  profileId: 'profile-1',
  titles: [],
  keywordsInclude: [],
  keywordsExclude: [],
  requiredSkills: [],
  locationsAllowed: [],
  remoteTypes: [],
  employmentTypes: [],
  experienceLevels: [],
  companySizePref: [],
  industryPref: [],
  salaryMinGbp: null,
  sponsorshipPolicy: 'SHOW_ALL' as const,
  applicationMode: 'ASSISTED' as const,
  scoringWeights: { skill: 30, experience: 15, visa: 20, location: 10, salary: 10, career: 10, difficulty: 5 },
  extraFilters: {},
  isActive: true,
};

describe('PreferencesPage never saves a restriction the candidate did not choose', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('an untouched page over unset preferences saves no location, employment, salary, workplace or country restriction', async () => {
    loadPreferences(UNSET_PREFS);
    render(React.createElement(PreferencesPage));
    await screen.findByText('Countries to search');

    const body = await saveAndCapturePutBody();

    expect(body.locationsAllowed).toEqual([]);
    expect(body.employmentTypes).toEqual([]);
    expect(body.salaryMinGbp).toBeNull();
    expect(body.remoteTypes).toEqual([]);
    expect(body.experienceLevels).toEqual([]);
    expect(body.companySizePref).toEqual([]);
    expect(body.industryPref).toEqual([]);
    expect(body.extraFilters).toEqual({});
    expect(body.locationsAllowed).not.toContain('UK');
    expect(body.employmentTypes).not.toContain('FULL_TIME');
    expect(body.salaryMinGbp).not.toBe(60000);
  });

  it('an unset salary floor is shown as empty, not as 60000', async () => {
    loadPreferences(UNSET_PREFS);
    render(React.createElement(PreferencesPage));
    await screen.findByText('Countries to search');

    const salary = screen.getByLabelText(/Minimum base salary/) as HTMLInputElement;
    expect(salary.value).toBe('');
  });

  it('existing saved preferences, including ones this page has no control for, survive a load and save unchanged', async () => {
    const saved = {
      ...UNSET_PREFS,
      titles: ['Platform Engineer'],
      keywordsInclude: ['payments'],
      keywordsExclude: ['unpaid'],
      requiredSkills: ['Go'],
      locationsAllowed: ['London', 'Manchester'],
      remoteTypes: ['HYBRID'],
      employmentTypes: ['CONTRACT'],
      experienceLevels: ['SENIOR'],
      companySizePref: ['STARTUP'],
      industryPref: ['Fintech'],
      salaryMinGbp: 75000,
      sponsorshipPolicy: 'SPONSORSHIP_REQUIRED' as const,
      applicationMode: 'CONTROLLED_AUTO' as const,
      extraFilters: { countries: ['DE'], other: 'kept' },
    };
    loadPreferences(saved);
    render(React.createElement(PreferencesPage));
    await screen.findByText('Countries to search');

    const body = await saveAndCapturePutBody();

    expect(body).toMatchObject({
      titles: ['Platform Engineer'],
      keywordsInclude: ['payments'],
      keywordsExclude: ['unpaid'],
      requiredSkills: ['Go'],
      locationsAllowed: ['London', 'Manchester'],
      remoteTypes: ['HYBRID'],
      employmentTypes: ['CONTRACT'],
      experienceLevels: ['SENIOR'],
      companySizePref: ['STARTUP'],
      industryPref: ['Fintech'],
      salaryMinGbp: 75000,
      sponsorshipPolicy: 'SPONSORSHIP_REQUIRED',
      applicationMode: 'CONTROLLED_AUTO',
      extraFilters: { countries: ['DE'], other: 'kept' },
    });
  });

  it('explicitly selected salary, workplace and country persist', async () => {
    loadPreferences(UNSET_PREFS);
    render(React.createElement(PreferencesPage));
    await screen.findByText('Countries to search');

    const salary = screen.getByLabelText(/Minimum base salary/);
    await userEvent.clear(salary);
    await userEvent.type(salary, '85000');
    await userEvent.click(screen.getByRole('button', { name: 'ONSITE' }));
    await userEvent.click(screen.getByRole('button', { name: 'United States' }));

    const body = await saveAndCapturePutBody();

    expect(body.salaryMinGbp).toBe(85000);
    expect(body.remoteTypes).toEqual(['ONSITE']);
    expect(body.extraFilters).toEqual({ countries: ['US'] });
    // Choosing these never adds the restrictions this page has no control for.
    expect(body.locationsAllowed).toEqual([]);
    expect(body.employmentTypes).toEqual([]);
  });

  it('clearing an existing salary floor saves no floor', async () => {
    loadPreferences({ ...UNSET_PREFS, salaryMinGbp: 70000 });
    render(React.createElement(PreferencesPage));
    await screen.findByText('Countries to search');

    await userEvent.clear(screen.getByLabelText(/Minimum base salary/));
    const body = await saveAndCapturePutBody();

    expect(body.salaryMinGbp).toBeNull();
  });
});
