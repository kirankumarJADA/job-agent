// @vitest-environment jsdom
import React from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { apiFetch } from '../api/client';
import { JobDetailPage } from '../pages/JobDetailPage';
import { ReviewQueuePage } from '../pages/ReviewQueuePage';
import { SPONSORSHIP_ACK_CODE, sponsorshipAckPrompt } from './SponsorshipAcknowledgement';

vi.mock('../api/client', () => ({
  apiFetch: vi.fn(),
  setIdTokenProvider: vi.fn(),
  API_BASE: 'http://test/api/v1',
}));

const mockedApiFetch = vi.mocked(apiFetch);
afterEach(() => cleanup());

const ACK_BODY = JSON.stringify({ acknowledgeUnverifiedSponsorship: true });

/** The server's acknowledgement text (ApplicationPipelineService.SPONSORSHIP_ACK_TEXT), shown verbatim. */
const ACK_TEXT =
  "I understand that Robin has not verified this employer's visa sponsorship. Continuing does not confirm sponsorship " +
  'or my right to work. Robin never invents, infers or declares a right-to-work or sponsorship answer for me: it only ' +
  'reuses an answer I have already confirmed for an identically worded question, and any other such question is left ' +
  'for me to answer.';

/** The 409 the backend sends when only the candidate's acknowledgement is missing. */
function ackRequired() {
  return Object.assign(new Error('conflict'), {
    status: 409,
    body: {
      code: SPONSORSHIP_ACK_CODE,
      error: 'Employer sponsorship has not been verified for this job.',
      acknowledgement: ACK_TEXT,
      policyVersion: 'sponsorship-unverified-ack-v2',
    },
  });
}

describe('sponsorshipAckPrompt', () => {
  it('recognises only the acknowledgement 409', () => {
    expect(sponsorshipAckPrompt(ackRequired())?.policyVersion).toBe('sponsorship-unverified-ack-v2');
    expect(sponsorshipAckPrompt(Object.assign(new Error('x'), { status: 409, body: { error: 'no licence' } }))).toBeNull();
    expect(sponsorshipAckPrompt(Object.assign(new Error('x'), { status: 400, body: { code: SPONSORSHIP_ACK_CODE } }))).toBeNull();
    expect(sponsorshipAckPrompt(new Error('plain'))).toBeNull();
  });
});

describe('Job detail: manual apply with unverified sponsorship', () => {
  let applyCalls: Array<RequestInit | undefined>;

  beforeEach(() => {
    vi.clearAllMocks();
    applyCalls = [];
    mockedApiFetch.mockImplementation(async (path: string, options?: RequestInit) => {
      if (path === '/jobs/job-1') {
        return {
          job: { id: 'job-1', title: 'Backend Engineer', company_name_raw: 'Acme', status: 'SCORED',
            description_text: 'Java', skills_extracted: ['Java'], remote_type: 'UNKNOWN', stale: false, removed: false },
          analysis: null, score: null, decision_trace: [],
          match: { score: 0, recommendation: 'SKIP', breakdown: { why: 'Filtered.' }, scoredAt: '2026-10-01T10:00:00Z' },
        };
      }
      if (path === '/jobs/job-1/apply') {
        applyCalls.push(options);
        if (!options?.body) throw ackRequired();
        return { created: true, status: 'READY_TO_APPLY' };
      }
      if (path === '/cover-letters/job/job-1') return [];
      if (path === '/application-answers/job/job-1') return [];
      if (path === '/prep/jobs/job-1/readiness') {
        return {
          jobId: 'job-1', applicationId: null, applicationStatus: null, overall: 'NOT_STARTED', overallLabel: 'Not started',
          cv: { state: 'MISSING' }, coverLetter: { state: 'NOT_GENERATED', requirement: 'UNKNOWN', versions: 0 },
          answers: { total: 0, confirmed: 0, unconfirmed: 0, needsInput: 0, requiredQuestionsKnown: false },
          blockers: [], actions: [], notChecked: [], note: '', computedAt: '2026-10-10T00:00:00Z',
        };
      }
      if (path.startsWith('/resume-intelligence/job/job-1')) return { cv: null };
      throw new Error('Unexpected API path: ' + path);
    });
  });

  function renderJob() {
    render(React.createElement(MemoryRouter, { initialEntries: ['/jobs/job-1'] },
      React.createElement(Routes, null,
        React.createElement(Route, { path: '/jobs/:id', element: React.createElement(JobDetailPage) }))));
  }

  it('asks for the acknowledgement, sends nothing until it is ticked, then creates the application', async () => {
    const user = userEvent.setup();
    renderJob();
    await user.click(await screen.findByText('Create application anyway'));

    expect(await screen.findByText('Employer sponsorship has not been verified.')).toBeTruthy();
    // The candidate is shown the server's exact statement, which describes answer reuse truthfully.
    expect(screen.getByText(ACK_TEXT)).toBeTruthy();
    expect(screen.queryByText(/will not answer/i)).toBeNull();
    expect(applyCalls).toHaveLength(1);
    expect(applyCalls[0]?.body).toBeUndefined();
    const continueButton = screen.getByRole('button', { name: 'Continue with this application' }) as HTMLButtonElement;
    expect(continueButton.disabled).toBe(true);
    await user.click(continueButton);
    expect(applyCalls).toHaveLength(1);

    await user.click(screen.getByRole('checkbox'));
    await user.click(screen.getByRole('button', { name: 'Continue with this application' }));

    await waitFor(() => expect(applyCalls).toHaveLength(2));
    expect(applyCalls[1]?.body).toBe(ACK_BODY);
    expect(await screen.findByText(/Application created/)).toBeTruthy();
    expect(screen.queryByRole('checkbox')).toBeNull();
  });

  it('cancelling leaves no application and no acknowledgement', async () => {
    const user = userEvent.setup();
    renderJob();
    await user.click(await screen.findByText('Create application anyway'));
    await user.click(await screen.findByRole('button', { name: 'Cancel' }));
    expect(screen.queryByText('Employer sponsorship has not been verified.')).toBeNull();
    expect(applyCalls).toHaveLength(1);
  });
});

describe('Review queue: approval with unverified sponsorship', () => {
  let approveCalls: Array<RequestInit | undefined>;

  beforeEach(() => {
    vi.clearAllMocks();
    approveCalls = [];
    const item = {
      decisionId: 'd-1', jobId: 'job-1', jobTitle: 'Backend Engineer', companyName: 'Acme', location: 'London',
      applicationUrl: 'https://boards.greenhouse.io/acme/1', matchScore: 78, decision: 'NEEDS_REVIEW',
      reason: 'Score 78 in review range', createdAt: '2026-01-01T00:00:00Z',
    };
    mockedApiFetch.mockImplementation(async (path: string, options?: RequestInit) => {
      if (path === '/review-queue?includePaused=true') {
        return approveCalls.some((c) => c?.body) ? { items: [], pendingCount: 0 } : { items: [item], pendingCount: 1 };
      }
      if (path === '/review-queue/d-1/approve') {
        approveCalls.push(options);
        if (!options?.body) throw ackRequired();
        return { application_id: 'app-1', created: true, status: 'READY_TO_APPLY' };
      }
      if (path === '/review-queue/d-1') return { ...item, applicationId: null };
      throw new Error('unexpected ' + path);
    });
  });

  it('requires the acknowledgement before approving and sends it only when ticked', async () => {
    const user = userEvent.setup();
    render(React.createElement(MemoryRouter, null, React.createElement(ReviewQueuePage)));
    await user.click(await screen.findByText('Inspect'));
    await user.click(await screen.findByText('Approve & create application'));

    expect(await screen.findByText('Employer sponsorship has not been verified.')).toBeTruthy();
    expect(approveCalls).toHaveLength(1);
    expect(approveCalls[0]?.body).toBeUndefined();
    expect((screen.getByRole('button', { name: 'Continue with this application' }) as HTMLButtonElement).disabled).toBe(true);

    await user.click(screen.getByRole('checkbox'));
    await user.click(screen.getByRole('button', { name: 'Continue with this application' }));

    await waitFor(() => expect(approveCalls).toHaveLength(2));
    expect(approveCalls[1]?.body).toBe(ACK_BODY);
    await waitFor(() => expect(screen.queryByText('Approve & create application')).toBeNull());
  });
});
