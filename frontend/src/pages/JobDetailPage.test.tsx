// @vitest-environment jsdom
import React from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { cleanup, render, screen } from '@testing-library/react';
import { apiFetch } from '../api/client';
import { JobDetailPage } from './JobDetailPage';

vi.mock('../api/client', () => ({
  apiFetch: vi.fn(),
  setIdTokenProvider: vi.fn(),
  API_BASE: 'http://test/api/v1',
}));

const mockedApiFetch = vi.mocked(apiFetch);

const baseJob = {
  id: 'job-1',
  source_id: 'source-1',
  external_id: 'ext-1',
  company_name_raw: 'Acme',
  title: 'Backend Engineer',
  location_raw: null,
  remote_type: 'UNKNOWN',
  description_text: 'Build services in Java.',
  skills_extracted: ['Java'],
  status: 'SCORED',
  first_seen_at: '2026-09-01T10:00:00Z',
  last_seen_at: '2026-10-01T10:00:00Z',
  stale: false,
  removed: false,
  // Legacy provenance fields (older API payloads): the page must ignore them.
  source_name: 'Acme Careers (Greenhouse)',
  source_kind: 'GREENHOUSE',
  canonical_url: 'https://boards.greenhouse.io/acme/jobs/1',
  match_score: 64,
  match_recommendation: 'REVIEW',
};

function detail(jobOverrides: Record<string, unknown> = {}, match: unknown = {
  score: 64,
  recommendation: 'REVIEW',
  breakdown: { skill_overlap: 70, remote_fit: 50, salary_fit: 50, why: 'Matched Java.' },
  scoredAt: '2026-10-01T10:00:00Z',
}) {
  return { job: { ...baseJob, ...jobOverrides }, analysis: null, score: null, match, decision_trace: [] };
}

function renderAt(path = '/jobs/job-1') {
  return render(
    React.createElement(MemoryRouter, { initialEntries: [path] },
      React.createElement(Routes, null,
        React.createElement(Route, { path: '/jobs/:id', element: React.createElement(JobDetailPage) }))),
  );
}

let jobResponse: unknown;

describe('JobDetailPage FIND detail', () => {
  afterEach(() => cleanup());

  beforeEach(() => {
    vi.clearAllMocks();
    jobResponse = detail();
    mockedApiFetch.mockImplementation(async (path: string) => {
      if (path === '/jobs/job-1') {
        if (jobResponse instanceof Error) throw jobResponse;
        return jobResponse;
      }
      if (path === '/cover-letters/job/job-1') return [];
      if (path === '/application-answers/job/job-1') return [];
      if (path === '/prep/jobs/job-1/readiness') {
        return {
          jobId: 'job-1', applicationId: null, applicationStatus: null, overall: 'NOT_STARTED', overallLabel: 'Not started',
          cv: { state: 'MISSING' }, coverLetter: { state: 'NOT_GENERATED', requirement: 'UNKNOWN', versions: 0 },
          answers: { total: 0, confirmed: 0, unconfirmed: 0, needsInput: 0, requiredQuestionsKnown: false },
          blockers: [], actions: [{ area: 'CV', code: 'CV_MISSING', message: 'Generate a tailored CV for this job.' }],
          notChecked: [], note: '', computedAt: '2026-10-10T00:00:00Z',
        };
      }
      if (path.startsWith('/resume-intelligence/job/job-1')) return { cv: null };
      throw new Error('Unexpected API path: ' + path);
    });
  });

  it('shows the caller match from the API and missing posting data as missing', async () => {
    renderAt();
    expect(await screen.findByRole('heading', { name: 'Backend Engineer' })).toBeTruthy();
    expect(screen.getByText('64')).toBeTruthy();
    expect(screen.getByText('70%')).toBeTruthy();
    expect(screen.getByText('Matched Java.')).toBeTruthy();
    expect(screen.getByText('Not listed')).toBeTruthy();
    expect(screen.getByText('Not stated')).toBeTruthy();
    expect(screen.getByText('Salary not listed')).toBeTruthy();
    expect(screen.getByText('Not stated by the board')).toBeTruthy();
    // Source hiding (Phase 8.2.5): no source name, platform or discovery URL is shown.
    expect(screen.queryByText(/Acme Careers|GREENHOUSE|Greenhouse/)).toBeNull();
    expect(screen.queryByText('Source')).toBeNull();
    for (const invented of ['United Kingdom', 'HYBRID', 'Competitive', 'Recently']) {
      expect(screen.queryByText(invented)).toBeNull();
    }
  });

  it('never claims a Home Office cross-check or a sponsorship assessment that does not exist', async () => {
    renderAt();
    expect(await screen.findByText('Sponsorship signal')).toBeTruthy();
    // The API sends analysis: null (nothing in Robin performs a sponsorship assessment yet).
    expect(screen.queryByText('Home Office cross-check')).toBeNull();
    expect(screen.getByText(/Robin has not checked the\s+employer against the Home Office sponsor register/)).toBeTruthy();
    expect(screen.getByText(/This is not evidence that the employer sponsors\./)).toBeTruthy();
  });

  it('says plainly when the posting has not been scored for this candidate', async () => {
    jobResponse = detail({ match_score: null, match_recommendation: null }, null);
    renderAt();
    expect(await screen.findByText(/Not scored for you yet/)).toBeTruthy();
    expect(screen.queryByText('Create application anyway')).toBeNull();
  });

  it('warns that a stale posting will be refused by the review queue', async () => {
    jobResponse = detail({ stale: true });
    renderAt();
    expect(await screen.findByText(/Discovery has not seen this posting for 30\+ days/)).toBeTruthy();
  });

  it('flags a removed posting', async () => {
    jobResponse = detail({ removed: true });
    renderAt();
    expect(await screen.findByText(/This posting has been removed from the catalogue/)).toBeTruthy();
  });

  it('links onward only to existing review, application and preparation workflows', async () => {
    renderAt();
    await screen.findByRole('heading', { name: 'Backend Engineer' });
    expect(screen.getByRole('link', { name: 'APPLY · Open review queue' }).getAttribute('href')).toBe('/review-queue');
    expect(screen.getByRole('link', { name: 'TRACK · Open applications' }).getAttribute('href')).toBe('/applications');
    expect(screen.getByRole('link', { name: 'PREP · Documents for this job' }).getAttribute('href')).toBe('#application-package');
  });

  it('embeds the PREP workspace with readiness derived from the API', async () => {
    renderAt();
    expect(await screen.findByText('Prepare this application')).toBeTruthy();
    expect(await screen.findByText('Not started')).toBeTruthy();
    expect(await screen.findByText(/Generate a tailored CV for this job\./)).toBeTruthy();
    expect(await screen.findByRole('button', { name: 'Generate job-specific CV' })).toBeTruthy();
  });

  it('shows an API failure instead of an empty job', async () => {
    jobResponse = new Error('No job with that id');
    renderAt();
    expect(await screen.findByText('No job with that id')).toBeTruthy();
    expect(screen.getByRole('link', { name: /Back to Jobs Feed/ })).toBeTruthy();
  });

  it('renders strengths and gaps when breakdown contains highlights and concerns', async () => {
    jobResponse = detail({}, {
      score: 75,
      recommendation: 'APPLY',
      breakdown: {
        skill_overlap: 80,
        remote_fit: 100,
        salary_fit: 100,
        why: 'Matched Java.',
        highlights: ['Matched 4 of 4 required skills', 'Workplace type aligns with preference'],
        concerns: ['No salary declared on posting'],
      },
      scoredAt: '2026-10-01T10:00:00Z',
    });
    renderAt();
    expect(await screen.findByText('Strengths & Alignment')).toBeTruthy();
    expect(screen.getByText('Matched 4 of 4 required skills')).toBeTruthy();
    expect(screen.getByText('Workplace type aligns with preference')).toBeTruthy();
    expect(screen.getByText('Gaps & Points to Consider')).toBeTruthy();
    expect(screen.getByText('No salary declared on posting')).toBeTruthy();
  });

  it('shows each stored factor with its weight, score and basis, and marks unscored factors', async () => {
    jobResponse = detail({}, {
      score: 81,
      recommendation: 'APPLY',
      scoredAt: '2026-10-01T10:00:00Z',
      breakdown: {
        formula: 'round(100 × Σ(weight × score) ÷ Σ(weight)) over the applied factors; 50 when no factor applies',
        factors: [
          { key: 'skill', label: 'Skills', weight: 30, applied: true, score: 50, value: 0.5,
            basis: 'Matched 1 of the 2 skills the posting lists, using only skills confirmed on your profile.' },
          { key: 'salary', label: 'Salary', weight: 10, applied: false, score: null, value: null,
            basis: 'Salary was not scored: the salary is in USD and Robin does not convert currencies.' },
        ],
        why: 'Scored 81/100 (APPLY).',
      },
    });
    renderAt();
    const factors = await screen.findByTestId('match-factors');
    expect(factors.textContent).toContain('Skills');
    expect(factors.textContent).toContain('weight 30');
    expect(factors.textContent).toContain('50%');
    expect(factors.textContent).toContain('not scored');
    expect(factors.textContent).toContain('Robin does not convert currencies');
    expect(factors.textContent).toContain('Score = round(100');
  });

  it('shows the actual reasons a job was excluded for this candidate', async () => {
    jobResponse = detail({}, {
      score: 0,
      recommendation: 'FILTERED_OUT',
      scoredAt: '2026-10-01T10:00:00Z',
      breakdown: {
        filtered_out: true,
        reasons: [{ criterion: 'SALARY_MIN', expected: '>= 60000 GBP a year', actual: '54000 GBP a year',
          message: 'Job salary (54000 GBP a year, monthly GBP salary × 12) is below your minimum (60000 GBP a year).' }],
      },
    });
    renderAt();
    const reasons = await screen.findByTestId('match-exclusion-reasons');
    expect(reasons.textContent).toContain('Why this job was excluded for you');
    expect(reasons.textContent).toContain('is below your minimum (60000 GBP a year)');
    expect(screen.queryByTestId('match-factors')).toBeNull();
  });

  it('shows which confirmed skill each posting skill matched, and that AI similarity is not scored', async () => {
    jobResponse = detail({}, {
      score: 72,
      recommendation: 'APPLY',
      scoredAt: '2026-10-01T10:00:00Z',
      breakdown: {
        factors: [{ key: 'skill', label: 'Skills', weight: 30, applied: true, score: 50, value: 0.5,
          basis: "Matched 1 of the 2 skills the posting lists, using only skills confirmed on your profile (0 by the same name, 1 via Robin's curated synonym list). AI similarity between different skills is not used in this score." }],
        skill_matches: [{ posting_skill: 'ReactJS', confirmed_skill: 'React', how: 'SYNONYM' }],
        skill_matching: "Only skills you have confirmed on your profile count, matched by the same name or Robin's curated synonym list. AI similarity between different skills is not used in this score.",
        missing_skills: ['Kotlin'],
      },
    });
    renderAt();
    const evidence = await screen.findByTestId('match-skill-evidence');
    expect(evidence.textContent).toContain('ReactJS: matched to your confirmed React (curated synonym)');
    expect(evidence.textContent).not.toContain('Kotlin');
    expect(screen.getByText(/Only skills you have confirmed on your profile count/)).toBeTruthy();
  });
});
