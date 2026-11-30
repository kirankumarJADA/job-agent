// Contract: worker -> POST /api/v1/automation/events.
//
// The backend binds the body to AutomationController.WorkerEvent
// (eventId, planId, applicationId, jobId, type, payload), returns 400 when
// planId is missing, returns 400 for a worker event whose applicationId/jobId
// do not match the plan (workerEventCorrelates), and stores only `payload`
// (unknown top-level keys are ignored by Jackson). These tests pin the bodies
// the worker actually sends against that record.
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import * as workerModule from '../src/worker.js';
import { BrowserWorker } from '../src/browser_worker.js';

const { buildWorkerEventBody, createEventSink, executePollCycle, DeadLetterRegistry } = workerModule;

const here = path.dirname(fileURLToPath(import.meta.url));
const CONTROLLER = path.join(here, '..', '..', 'backend', 'src', 'main', 'java', 'com', 'personal', 'jobagent',
  'automation', 'AutomationController.java');

const PLAN_ID = 'plan-evt-contract';
const APPLICATION_ID = '11111111-1111-4111-8111-111111111111';
const JOB_ID = '22222222-2222-4222-8222-222222222222';
const POLL_URL = 'http://backend.invalid/api/v1/automation/plans/claim-next';

/** The record components of AutomationController.WorkerEvent, read from the backend source. */
function backendWorkerEventFields() {
  const source = fs.readFileSync(CONTROLLER, 'utf8');
  const match = source.match(/record WorkerEvent\(([^)]*)\)/);
  assert.ok(match, 'AutomationController.WorkerEvent record not found');
  let components = match[1];
  while (/<[^<>]*>/.test(components)) components = components.replace(/<[^<>]*>/g, '');
  return components.split(',').map((component) => component.trim().split(/\s+/).at(-1));
}

/** A real createEventSink whose HTTP POST bodies are captured instead of sent. */
function capturingEventSink() {
  const bodies = [];
  const sink = createEventSink({
    eventUrlVal: 'http://backend.invalid/api/v1/automation/events',
    authHeadersFn: () => ({}),
    fetchWithRetryFn: async (_url, options) => {
      bodies.push(JSON.parse(options.body));
      return { ok: true, status: 200 };
    },
    stdoutWrite: () => {},
  });
  return { sink, bodies };
}

/** What the backend's /events handler would accept and keep, per its own checks. */
function assertAcceptedByBackend(body, { applicationId = APPLICATION_ID, jobId = JOB_ID } = {}) {
  for (const field of backendWorkerEventFields()) {
    assert.ok(field in body, `${body.type}: body lacks WorkerEvent.${field}`);
  }
  assert.equal(body.planId, PLAN_ID, `${body.type}: planId is required (else 400 "event correlation required")`);
  assert.equal(body.applicationId, applicationId, `${body.type}: applicationId must match the plan (else 400)`);
  assert.equal(body.jobId, jobId, `${body.type}: jobId must match the plan (else 400)`);
  assert.ok(body.payload && typeof body.payload === 'object' && !Array.isArray(body.payload),
    `${body.type}: payload must be an object (it is the only part the backend stores)`);
}

function universalClaim() {
  return {
    id: PLAN_ID,
    applicationId: APPLICATION_ID,
    plan: {
      planType: 'UNIVERSAL',
      targetUrl: 'https://careers.example.test/apply',
      correlation: { applicationId: APPLICATION_ID, jobId: JOB_ID },
      steps: [{ id: 'universal-apply', type: 'UNIVERSAL_APPLY', policy: 'AUTO', params: {} }],
    },
  };
}

test('buildWorkerEventBody nests the event details under payload, the field WorkerEvent stores', () => {
  const body = buildWorkerEventBody({
    planId: PLAN_ID, applicationId: APPLICATION_ID, jobId: JOB_ID, passId: 'pass-1',
    type: 'HARD_STOP', reason: 'CAPTCHA_PRESENT', stepId: 'navigate-application',
  });
  assertAcceptedByBackend(body);
  assert.equal(body.payload.reason, 'CAPTCHA_PRESENT');
  assert.equal(body.payload.stepId, 'navigate-application');
  for (const envelopeKey of ['eventId', 'planId', 'applicationId', 'jobId', 'type']) {
    assert.equal(envelopeKey in body.payload, false, `${envelopeKey} stays out of payload`);
  }
});

test('BrowserWorker events (no planId of their own) reach /events with the plan correlation', async () => {
  const { sink, bodies } = capturingEventSink();
  const page = {
    goto: async () => { throw new Error('SIMULATED_STEP_ERROR'); },
    url: () => 'https://jobs.lever.co/company/job',
    screenshot: async () => Buffer.from('shot'),
    locator: () => ({ count: async () => 0 }),
  };
  const context = { newPage: async () => page, close: async () => {}, storageState: async () => ({}) };
  const browser = { newContext: async () => context, close: async () => {} };
  const statePath = path.join(os.tmpdir(), `evt-contract-${process.pid}-${Date.now()}.json`);
  const artifactDir = fs.mkdtempSync(path.join(os.tmpdir(), 'evt-contract-'));
  const worker = new BrowserWorker({
    statePath,
    artifactDir,
    chromium: { launch: async () => browser },
    eventSink: workerModule.createPassEventSink({
      planId: PLAN_ID,
      correlation: { applicationId: APPLICATION_ID, jobId: JOB_ID },
      eventSinkFn: sink,
    }),
  });
  const originalError = console.error;
  console.error = () => {};
  try {
    await assert.rejects(() => worker.execute({
      planId: PLAN_ID,
      planType: 'LEVER',
      targetUrl: 'https://jobs.lever.co/company/job',
      correlation: { applicationId: APPLICATION_ID, jobId: JOB_ID },
      fields: [],
      steps: [{ id: 'step-nav', type: 'NAVIGATE', policy: 'AUTO', params: { url: 'https://jobs.lever.co/company/job' } }],
    }), /SIMULATED_STEP_ERROR/);
  } finally {
    console.error = originalError;
    fs.rmSync(statePath, { force: true });
    fs.rmSync(artifactDir, { recursive: true, force: true });
  }
  await new Promise((resolve) => setImmediate(resolve));

  const failed = bodies.find((body) => body.type === 'WORKER_FAILED');
  assert.ok(failed, `WORKER_FAILED must be posted; saw ${bodies.map((b) => b.type).join(', ')}`);
  for (const body of bodies) assertAcceptedByBackend(body);
  assert.equal(failed.payload.stepId, 'step-nav');
  assert.match(String(failed.payload.error), /SIMULATED_STEP_ERROR/);
  assert.ok(failed.eventId.startsWith(`${PLAN_ID}:`), 'eventId is scoped to the real plan id, not "plan:"');
});

test('HUMAN_REVIEW_REQUIRED keeps its requiredGaps in the stored payload', async () => {
  const { sink, bodies } = capturingEventSink();
  const gap = { questionKey: 'q_visa', questionText: 'Do you need a visa?', htmlType: 'radio', requiredState: 'REQUIRED' };
  const result = await executePollCycle({
    pollUrl: POLL_URL,
    apiCallFn: async () => universalClaim(),
    runner: {
      execute: async () => ({ status: 'COMPLETED', universalResult: { requiredGaps: [gap], filled: ['Email'] } }),
      requestAbort: () => {},
    },
    reportOutcomeFn: async () => null,
    eventSinkFn: sink,
    deadLetterRegistry: new DeadLetterRegistry({ persistPath: null }),
  });
  assert.equal(result.status, 'COMPLETED');
  const review = bodies.find((body) => body.type === 'HUMAN_REVIEW_REQUIRED');
  assert.ok(review, 'HUMAN_REVIEW_REQUIRED must be posted');
  assertAcceptedByBackend(review);
  assert.deepEqual(review.payload.requiredGaps, [gap]);
  assert.deepEqual(review.payload.filled, ['Email']);
});

test('PLAN_ENDED (RECONCILIATION_REQUIRED) carries applicationId and jobId so the backend accepts it', async () => {
  const { sink, bodies } = capturingEventSink();
  const result = await executePollCycle({
    pollUrl: POLL_URL,
    apiCallFn: async () => universalClaim(),
    runner: { execute: async () => ({ status: 'COMPLETED', universalResult: {} }), requestAbort: () => {} },
    reportOutcomeFn: async () => {
      throw Object.assign(new Error('BACKEND_REQUEST_FAILED:422'), {
        status: 422, body: { code: 'SUBMISSION_EVIDENCE_REQUIRED', reason: 'no structured evidence' },
      });
    },
    eventSinkFn: sink,
    deadLetterRegistry: new DeadLetterRegistry({ persistPath: null }),
  });
  assert.equal(result.status, 'RECONCILIATION_REQUIRED');
  const ended = bodies.find((body) => body.type === 'PLAN_ENDED');
  assert.ok(ended, 'PLAN_ENDED must be posted');
  assertAcceptedByBackend(ended);
  assert.equal(ended.payload.outcome, 'RECONCILIATION_REQUIRED');
  assert.equal(ended.payload.code, 'SUBMISSION_EVIDENCE_REQUIRED');
});

test('PLAN_DEAD_LETTER_ISOLATED carries the claimed plan correlation so the backend accepts it', async () => {
  const { sink, bodies } = capturingEventSink();
  const registry = new DeadLetterRegistry({ persistPath: null });
  registry.markDeadLetter(PLAN_ID, 'POISON_PILL_PLAN');
  const result = await executePollCycle({
    pollUrl: POLL_URL,
    apiCallFn: async () => universalClaim(),
    reportOutcomeFn: async () => null,
    eventSinkFn: sink,
    deadLetterRegistry: registry,
  });
  assert.equal(result.status, 'DEAD_LETTER');
  const isolated = bodies.find((body) => body.type === 'PLAN_DEAD_LETTER_ISOLATED');
  assert.ok(isolated, 'PLAN_DEAD_LETTER_ISOLATED must be posted');
  assertAcceptedByBackend(isolated);
  assert.match(String(isolated.payload.reason), /POISON_PILL_PLAN/);
});
