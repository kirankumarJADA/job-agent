// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter } from 'react-router-dom';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { apiFetch, ApiError } from '../api/client';
import type { ApplicationSummary } from '../types';
import { ApplicationsPage } from './ApplicationsPage';

vi.mock('../api/client', () => {
  class ApiError extends Error {
    status: number;
    constructor(status: number, message: string) {
      super(message);
      this.status = status;
    }
  }
  return { apiFetch: vi.fn(), ApiError };
});

const mocked = vi.mocked(apiFetch);

function application(overrides: Partial<ApplicationSummary> = {}): ApplicationSummary {
  return {
    id: 'app-1',
    jobId: 'job-1',
    status: 'READY_TO_APPLY',
    mode: 'ASSISTED',
    createdAt: '2026-10-01T09:00:00Z',
    updatedAt: '2026-10-01T09:00:00Z',
    jobTitle: 'Platform Engineer',
    company: 'Fixture Co',
    jobLocation: 'London',
    matchScore: 82,
    matchRecommendation: 'APPLY',
    planId: 'plan-1',
    planStatus: null,
    planType: 'UNIVERSAL',
    ...overrides,
  };
}

/**
 * GET /automation/plans/{id}/package for a UNIVERSAL plan returns the stored package
 * verbatim, as UniversalBrowserPlanService#assembleWorkerPlanPayload built it: candidate
 * facts live under `profileFacts`; there is no `candidate`, `fields`, `human`,
 * `unsupported`, `requiredGaps` or `answers`.
 */
const universalStoredPackage = {
  planId: 'plan-1',
  applicationId: 'app-1',
  jobId: 'job-1',
  expectedUrl: 'https://careers.fixture.test/apply',
  hasSavedCredential: false,
  accountCreationAuthorized: false,
  safetyContract: 'NO_SUBMIT_WITHOUT_APPROVAL',
  allowLocalTestHosts: false,
  profileFacts: {
    fullName: 'Ada Fixture',
    firstName: 'Ada',
    lastName: 'Fixture',
    email: 'ada@fixture.test',
    phone: '+44 20 0000 0000',
    location: 'London',
  },
  confirmedAnswers: [
    { questionText: 'Notice period?', questionType: 'FACTUAL', answerText: 'One month', source: 'application_answers (human-confirmed)' },
  ],
  cv: { versionId: 'cv-1', sha256: 'abc', fileName: 'cv-cv-1.pdf', url: '/x', byteSize: 10 },
  coverLetter: null,
  artifacts: [{ kind: 'cv', versionId: 'cv-1', sha256: 'abc', fileName: 'cv-cv-1.pdf', url: '/x', byteSize: 10 }],
  documentSelection: { cv: {}, coverLetterRequirement: 'OPTIONAL', warnings: [] },
};

function serve(pkg: unknown) {
  mocked.mockImplementation((async (path: string) => {
    if (path === '/applications') return { items: [application()] };
    if (path === '/track/reviews') return { items: [], mailboxConnected: false };
    if (path === '/managed-mail/address') return { readiness: 'NOT_CONFIGURED', usableForRegistration: false, missing: [] };
    if (path === '/automation/plans/plan-1/package') return pkg;
    if (path === '/applications/app-1/timeline') return { items: [] };
    throw new ApiError(503, `not served in this test: ${path}`);
  }) as never);
}

describe('Applications page — decision record for a non-Greenhouse package', () => {
  beforeEach(() => vi.clearAllMocks());
  afterEach(() => cleanup());

  it('renders a UNIVERSAL plan package (profileFacts, no candidate) instead of crashing', async () => {
    serve(universalStoredPackage);
    render(
      <MemoryRouter>
        <ApplicationsPage />
      </MemoryRouter>,
    );
    const card = (await screen.findByText('Platform Engineer')).closest('section') as HTMLElement;
    fireEvent.click(within(card).getByRole('button', { name: /What Robin did, could not determine/ }));

    expect(await within(card).findByText(/Ada Fixture · ada@fixture\.test/)).toBeTruthy();
    expect(within(card).getByText(/tailored CV attached/)).toBeTruthy();
    expect(within(card).getByText(/No required gaps/)).toBeTruthy();
    expect(screen.getByText('Platform Engineer')).toBeTruthy();
  });
});
