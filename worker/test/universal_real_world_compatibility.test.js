import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { BrowserWorker } from '../src/browser_worker.js';
import { StepType, Policy } from '../src/plan.js';
import { computePlanOutcome } from '../src/outcome.js';
import { startDistinctEmployerPattern } from './fixtures/distinct_employer_patterns.js';

function tempArtifactDir(prefix = 'robin-compat-') {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  const cvPath = path.join(dir, 'candidate-cv.pdf');
  const cvBytes = Buffer.from('%PDF-1.4\n% Synthetic Candidate CV\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n');
  fs.writeFileSync(cvPath, cvBytes);
  const cvSha = crypto.createHash('sha256').update(cvBytes).digest('hex');

  const clPath = path.join(dir, 'cover-letter.txt');
  const clBytes = Buffer.from('Dear Hiring Team,\nI am excited to apply for this engineering role.\n');
  fs.writeFileSync(clPath, clBytes);
  const clSha = crypto.createHash('sha256').update(clBytes).digest('hex');

  const statePath = path.join(dir, 'worker-state.json');
  return { dir, cvPath, cvSha, cvSize: cvBytes.length, clPath, clSha, clSize: clBytes.length, statePath };
}

function makePlan({ planId, targetUrl, artifacts, confirmedAnswers = [], pass = 1, completedSteps = [] }) {
  const steps = pass === 1
    ? [
        { id: 'nav-1', type: StepType.NAVIGATE, policy: Policy.AUTO, params: { url: targetUrl } },
        { id: 'univ-apply-1', type: StepType.UNIVERSAL_APPLY, policy: Policy.AUTO, params: { url: targetUrl } },
      ]
    : [
        { id: 'nav-1', type: StepType.NAVIGATE, policy: Policy.AUTO, params: { url: targetUrl } },
        { id: 'univ-apply-1', type: StepType.UNIVERSAL_APPLY, policy: Policy.AUTO, params: { url: targetUrl } },
        { id: 'univ-submit-1', type: StepType.UNIVERSAL_SUBMIT_CLICK, policy: Policy.REQUIRES_APPROVAL, params: { url: targetUrl } },
      ];
  return {
    planId,
    planType: 'UNIVERSAL',
    targetUrl,
    submitApproved: pass === 2,
    correlation: { applicationId: `${planId}-app`, jobId: `${planId}-job` },
    completedSteps,
    steps,
    package: {
      expectedUrl: targetUrl,
      allowLocalTestHosts: true,
      profileFacts: {
        fullName: 'Ada Lovelace',
        firstName: 'Ada',
        lastName: 'Lovelace',
        email: 'ada.lovelace@example.com',
        phone: '+44 7700 900123',
        location: 'London, UK',
        linkedin: 'https://linkedin.com/in/adalovelace',
        portfolio: 'https://adalovelace.dev',
      },
      cv: {
        path: artifacts.cvPath,
        filename: 'candidate-cv.pdf',
        contentType: 'application/pdf',
        sha256: artifacts.cvSha,
      },
      coverLetter: {
        path: artifacts.clPath,
        filename: 'cover-letter.txt',
        contentType: 'text/plain',
        sha256: artifacts.clSha,
      },
      confirmedAnswers,
    },
  };
}

function makeWorker(artifacts, fenceCalls = []) {
  return new BrowserWorker({
    statePath: artifacts.statePath,
    artifactDir: artifacts.dir,
    localTestNetwork: true,
    stepsReporter: async (planId, stepPayload) => {
      if (stepPayload?.result?.phase === 'PRE_SUBMIT_ATTEMPTING') {
        fenceCalls.push(stepPayload);
        return { ok: true };
      }
      return { ok: true };
    },
  });
}

test('Pattern 1 (traditional-mpa): server-rendered HTML <form method="POST"> + 303 PRG submits verified facts and multipart CV/CL', async () => {
  const artifacts = tempArtifactDir();
  const fixture = await startDistinctEmployerPattern('traditional-mpa');
  const fenceCalls = [];
  const worker = makeWorker(artifacts, fenceCalls);

  try {
    // Pass 1 without notice period -> pauses cleanly on step 2 unknown mandatory question
    const p1 = makePlan({
      planId: 'pat1-mpa',
      targetUrl: fixture.targetUrl,
      artifacts,
      confirmedAnswers: [
        { questionText: 'Preferred Office Location*', answerText: 'London, UK', humanConfirmed: true },
        { questionText: 'Are you legally authorized to work in the United Kingdom?*', answerText: 'Yes', humanConfirmed: true },
      ],
    });
    const r1 = await worker.execute(p1);
    const o1 = computePlanOutcome(p1, r1);
    assert.equal(o1.outcome, 'HUMAN_REQUIRED');
    assert.equal(fixture.diagnostics().acceptedSubmissions, 0);
    assert.ok(r1.universalResult.requiredGaps.some((g) => /notice period/i.test(g.questionText)));

    // Pass 2 with confirmed notice period -> fence + 303 PRG submit -> SUBMITTED + employer data verified
    const p2 = makePlan({
      planId: 'pat1-mpa',
      targetUrl: fixture.targetUrl,
      artifacts,
      pass: 2,
      completedSteps: [{ id: 'univ-apply-1', result: { phase: 'UPLOADING', cv: 'ATTACHED', coverLetter: 'ATTACHED' } }],
      confirmedAnswers: [
        { questionText: 'Preferred Office Location*', answerText: 'London, UK', humanConfirmed: true },
        { questionText: 'Are you legally authorized to work in the United Kingdom?*', answerText: 'Yes', humanConfirmed: true },
        { questionText: 'What is your current notice period?*', answerText: '4 weeks', humanConfirmed: true },
        { questionText: 'Open to hybrid attendance', answerText: 'Yes', humanConfirmed: true },
      ],
    });
    const r2 = await worker.execute(p2, { approve: true });
    const o2 = computePlanOutcome(p2, r2);
    assert.equal(o2.outcome, 'SUBMITTED', `Unexpected outcome: ${JSON.stringify(o2)}`);
    assert.equal(fenceCalls.length, 1);

    const diag = fixture.diagnostics();
    assert.equal(diag.acceptedSubmissions, 1);
    const sub = diag.submissions[0];
    assert.equal(sub.fields.first_name, 'Ada');
    assert.equal(sub.fields.last_name, 'Lovelace');
    assert.equal(sub.fields.email, 'ada.lovelace@example.com');
    assert.equal(sub.fields.office_location, 'London, UK');
    assert.equal(sub.fields.work_auth, 'Yes');
    assert.equal(sub.fields.notice_period, '4 weeks');
    assert.equal(sub.fields.relocate_ok, 'yes');
    const cvFile = sub.files.find((f) => f.field === 'resume_file');
    const clFile = sub.files.find((f) => f.field === 'cover_letter_file');
    assert.equal(cvFile?.sha256, artifacts.cvSha);
    assert.equal(cvFile?.size, artifacts.cvSize);
    assert.equal(clFile?.sha256, artifacts.clSha);
    assert.equal(clFile?.size, artifacts.clSize);
  } finally {
    await fixture.close();
    fs.rmSync(artifacts.dir, { recursive: true, force: true });
  }
});

test('Pattern 2 (spa-conditional): hash-router SPA reveals Apply Now, expands conditional visa question, and submits verified payload', async () => {
  const artifacts = tempArtifactDir();
  const fixture = await startDistinctEmployerPattern('spa-conditional');
  const fenceCalls = [];
  const worker = makeWorker(artifacts, fenceCalls);

  try {
    // Pass 1: Sponsorship = Yes reveals conditional "Current immigration or visa status?*" -> pauses safely
    const p1 = makePlan({
      planId: 'pat2-spa',
      targetUrl: fixture.targetUrl,
      artifacts,
      confirmedAnswers: [
        { questionText: 'Will you require visa sponsorship?*', answerText: 'Yes', humanConfirmed: true },
      ],
    });
    const r1 = await worker.execute(p1);
    const o1 = computePlanOutcome(p1, r1);
    assert.equal(o1.outcome, 'HUMAN_REQUIRED');
    assert.equal(fixture.diagnostics().acceptedSubmissions, 0);
    assert.ok(r1.universalResult.requiredGaps.some((g) => /visa status/i.test(g.questionText)));

    // Pass 2: Conditional visa status + step-2 date confirmed -> submits cleanly
    const p2 = makePlan({
      planId: 'pat2-spa',
      targetUrl: fixture.targetUrl,
      artifacts,
      pass: 2,
      confirmedAnswers: [
        { questionText: 'Will you require visa sponsorship?*', answerText: 'Yes', humanConfirmed: true },
        { questionText: 'Current immigration or visa status?*', answerText: 'Global Talent Visa', humanConfirmed: true },
        { questionText: 'Earliest available start date*', answerText: '2027-01-15', humanConfirmed: true },
      ],
    });
    const r2 = await worker.execute(p2, { approve: true });
    const o2 = computePlanOutcome(p2, r2);
    assert.equal(o2.outcome, 'SUBMITTED', `Unexpected outcome: ${JSON.stringify(o2)}`);
    assert.equal(fenceCalls.length, 1);

    const diag = fixture.diagnostics();
    assert.equal(diag.acceptedSubmissions, 1);
    const sub = diag.submissions[0];
    assert.equal(sub.fields.staleInteractions, '0', 'no field may be filled on a step whose route has already moved on');
    assert.equal(sub.fields.fullName, 'Ada Lovelace');
    assert.equal(sub.fields.email, 'ada.lovelace@example.com');
    assert.equal(sub.fields.location, 'London, UK');
    assert.equal(sub.fields.sponsorship, 'Yes');
    assert.equal(sub.fields.visaStatus, 'Global Talent Visa');
    assert.equal(sub.fields.startDate, '2027-01-15');
    assert.equal(sub.fields.portfolio, 'https://adalovelace.dev');
    assert.equal(sub.files[0]?.sha256, artifacts.cvSha);
  } finally {
    await fixture.close();
    fs.rmSync(artifacts.dir, { recursive: true, force: true });
  }
});

// The races behind a flaky CI run of Pattern 2: a hash router changes the address as soon as Continue or Submit
// is clicked and renders the next view on a later task, and its form mounts some time after "Apply Now". All of
// them are slowed here, well past the worker's old fixed pauses, so the timing is certain on any machine. The
// worker must wait for the view actually on screen; filling a step being replaced ended in a 30 s fill timeout,
// and reading the page before its confirmation rendered ended in an unconfirmed submit.
test('Pattern 2 (spa-conditional), slow routes: a late form mount and a route rendered after its address changes are waited for, never filled stale', async () => {
  const artifacts = tempArtifactDir();
  const fixture = await startDistinctEmployerPattern('spa-conditional', { revealDelayMs: 400, routeRenderDelayMs: 1000 });
  const fenceCalls = [];
  const worker = makeWorker(artifacts, fenceCalls);

  try {
    const plan = makePlan({
      planId: 'pat2-spa-slow',
      targetUrl: fixture.targetUrl,
      artifacts,
      pass: 2, // prepare and submit in one run
      confirmedAnswers: [
        { questionText: 'Will you require visa sponsorship?*', answerText: 'Yes', humanConfirmed: true },
        { questionText: 'Current immigration or visa status?*', answerText: 'Global Talent Visa', humanConfirmed: true },
        { questionText: 'Earliest available start date*', answerText: '2027-01-15', humanConfirmed: true },
      ],
    });
    const result = await worker.execute(plan, { approve: true });
    const outcome = computePlanOutcome(plan, result);
    assert.equal(outcome.outcome, 'SUBMITTED', `Unexpected outcome: ${JSON.stringify(outcome)}`);
    assert.equal(fenceCalls.length, 1);

    // Every field on both re-rendered steps was found again and filled, and none on a step being replaced
    // (the only way a fill can wait out its 30 s timeout here).
    const diag = fixture.diagnostics();
    assert.equal(diag.acceptedSubmissions, 1);
    const sub = diag.submissions[0];
    assert.equal(sub.fields.staleInteractions, '0', 'no field may be filled on a step whose route has already moved on');
    assert.equal(sub.fields.fullName, 'Ada Lovelace');
    assert.equal(sub.fields.email, 'ada.lovelace@example.com');
    assert.equal(sub.fields.location, 'London, UK');
    assert.equal(sub.fields.sponsorship, 'Yes');
    assert.equal(sub.fields.visaStatus, 'Global Talent Visa');
    assert.equal(sub.fields.startDate, '2027-01-15');
    assert.equal(sub.fields.portfolio, 'https://adalovelace.dev');
    assert.equal(sub.files[0]?.sha256, artifacts.cvSha);
  } finally {
    await fixture.close();
    fs.rmSync(artifacts.dir, { recursive: true, force: true });
  }
});

test('Pattern 3 (react-custom-controls): ARIA radiogroup, checkbox, portal combobox, and async typeahead submit exact values', async () => {
  const artifacts = tempArtifactDir();
  const fixture = await startDistinctEmployerPattern('react-custom-controls');
  const fenceCalls = [];
  const worker = makeWorker(artifacts, fenceCalls);

  try {
    const p2 = makePlan({
      planId: 'pat3-react',
      targetUrl: fixture.targetUrl,
      artifacts,
      pass: 2,
      confirmedAnswers: [
        { questionText: 'Are you legally authorized to work in the United Kingdom?*', answerText: 'Yes', humanConfirmed: true },
        { questionText: 'Preferred work arrangement*', answerText: 'Hybrid', humanConfirmed: true },
        { questionText: 'Primary programming language*', answerText: 'Java', humanConfirmed: true },
        { questionText: 'Confirm contact accuracy', answerText: 'Yes', humanConfirmed: true },
      ],
    });
    const r2 = await worker.execute(p2, { approve: true });
    const o2 = computePlanOutcome(p2, r2);
    assert.equal(o2.outcome, 'SUBMITTED', `Unexpected outcome: ${JSON.stringify(o2)}`);
    assert.equal(fenceCalls.length, 1);

    const diag = fixture.diagnostics();
    assert.equal(diag.acceptedSubmissions, 1);
    const sub = diag.submissions[0];
    assert.equal(sub.fields.firstName, 'Ada');
    assert.equal(sub.fields.lastName, 'Lovelace');
    assert.equal(sub.fields.email, 'ada.lovelace@example.com');
    assert.equal(sub.fields.workAuth, 'Yes');
    assert.equal(sub.fields.arrangement, 'Hybrid');
    assert.equal(sub.fields.language, 'Java');
    assert.equal(sub.fields.confirmContact, 'true');
    assert.equal(sub.files[0]?.sha256, artifacts.cvSha);
  } finally {
    await fixture.close();
    fs.rmSync(artifacts.dir, { recursive: true, force: true });
  }
});

test('Pattern 4 (upload-validation-portal): same-origin iframe + hidden dropzone + 422 validation rejection + retry with CV & CL SHA-256 proof', async () => {
  const artifacts = tempArtifactDir();
  const fixture = await startDistinctEmployerPattern('upload-validation-portal', { rejectFirstValidation: true });
  const fenceCalls = [];
  const worker = makeWorker(artifacts, fenceCalls);

  try {
    // First Pass 2 attempt triggers server 422 validation -> must pause as RECONCILIATION_REQUIRED / validationErrorDetails
    const pAttempt1 = makePlan({
      planId: 'pat4-iframe-1',
      targetUrl: fixture.targetUrl,
      artifacts,
      pass: 2,
      confirmedAnswers: [
        { questionText: 'Notice Period*', answerText: '4 weeks', humanConfirmed: true },
      ],
    });
    const r1 = await worker.execute(pAttempt1, { approve: true });
    const o1 = computePlanOutcome(pAttempt1, r1);
    assert.notEqual(o1.outcome, 'SUBMITTED');
    assert.equal(fixture.diagnostics().acceptedSubmissions, 0);
    assert.equal(fixture.diagnostics().rejectedValidationCount, 1);

    // Second plan succeeds with valid response and verifies both cover letter and CV inside iframe
    const pAttempt2 = makePlan({
      planId: 'pat4-iframe-2',
      targetUrl: fixture.targetUrl,
      artifacts,
      pass: 2,
      confirmedAnswers: [
        { questionText: 'Notice Period*', answerText: '4 weeks', humanConfirmed: true },
      ],
    });
    const r2 = await worker.execute(pAttempt2, { approve: true });
    const o2 = computePlanOutcome(pAttempt2, r2);
    assert.equal(o2.outcome, 'SUBMITTED', `Unexpected outcome: ${JSON.stringify(o2)}`);

    const diag = fixture.diagnostics();
    assert.equal(diag.acceptedSubmissions, 1);
    const sub = diag.submissions[0];
    assert.equal(sub.fields.firstName, 'Ada');
    assert.equal(sub.fields.noticePeriod, '4 weeks');
    const cvFile = sub.files.find((f) => f.field === 'cv');
    const clFile = sub.files.find((f) => f.field === 'coverLetter');
    assert.equal(cvFile?.sha256, artifacts.cvSha);
    assert.equal(clFile?.sha256, artifacts.clSha);
  } finally {
    await fixture.close();
    fs.rmSync(artifacts.dir, { recursive: true, force: true });
  }
});

test('Pattern 5 (session-stateful-workflow): session expiry mid-pause restarts from entry, re-fills step 1, and submits once only', async () => {
  const artifacts = tempArtifactDir();
  const fixture = await startDistinctEmployerPattern('session-stateful-workflow');
  const fenceCalls = [];
  const worker = makeWorker(artifacts, fenceCalls);

  try {
    // Pass 1 fills step 1, advances to step 2, pauses on missing notice period
    const p1 = makePlan({
      planId: 'pat5-sess',
      targetUrl: fixture.targetUrl,
      artifacts,
      confirmedAnswers: [],
    });
    const r1 = await worker.execute(p1);
    const o1 = computePlanOutcome(p1, r1);
    assert.equal(o1.outcome, 'HUMAN_REQUIRED');
    assert.equal(fixture.diagnostics().acceptedSubmissions, 0);

    // Expire employer session before Pass 2!
    fixture.expireSessions();

    const p2 = makePlan({
      planId: 'pat5-sess',
      targetUrl: fixture.targetUrl,
      artifacts,
      pass: 2,
      confirmedAnswers: [
        { questionText: 'What is your current notice period?*', answerText: '1 month', humanConfirmed: true },
      ],
    });
    const r2 = await worker.execute(p2, { approve: true });
    const o2 = computePlanOutcome(p2, r2);
    assert.equal(o2.outcome, 'SUBMITTED', `Unexpected outcome: ${JSON.stringify(o2)}`);
    assert.equal(fenceCalls.length, 1);

    const diag = fixture.diagnostics();
    assert.equal(diag.acceptedSubmissions, 1);
    const savedState = JSON.parse(fs.readFileSync(artifacts.statePath, 'utf8'));
    const events = savedState.plans?.['pat5-sess']?.events ?? [];
    assert.ok(events.some((e) => e.type === 'UNIVERSAL_RESUME_RESTARTED_FROM_ENTRY'),
      'Expected worker to restart cleanly from entry URL when employer session was not restored');
    const sub = diag.submissions[0];
    assert.equal(sub.fields.firstName, 'Ada');
    assert.equal(sub.fields.lastName, 'Lovelace');
    assert.equal(sub.fields.email, 'ada.lovelace@example.com');
    assert.equal(sub.fields.noticePeriod, '1 month');
    assert.equal(sub.files[0]?.sha256, artifacts.cvSha);
  } finally {
    await fixture.close();
    fs.rmSync(artifacts.dir, { recursive: true, force: true });
  }
});

test('Pattern 6 (rich-text-contenteditable): role="textbox" contenteditable="true" pauses when unanswered and submits confirmed text', async () => {
  const artifacts = tempArtifactDir();
  const fixture = await startDistinctEmployerPattern('rich-text-contenteditable');
  const fenceCalls = [];
  const worker = makeWorker(artifacts, fenceCalls);

  try {
    // Pass 1 without answer -> contenteditable required field pauses cleanly at HUMAN_REQUIRED
    const p1 = makePlan({
      planId: 'pat6-rich',
      targetUrl: fixture.targetUrl,
      artifacts,
      confirmedAnswers: [],
    });
    const r1 = await worker.execute(p1);
    const o1 = computePlanOutcome(p1, r1);
    assert.equal(o1.outcome, 'HUMAN_REQUIRED');
    assert.equal(fixture.diagnostics().acceptedSubmissions, 0);
    assert.ok(r1.universalResult.requiredGaps.some((g) => /why do you want to work at acme/i.test(g.questionText)));

    // Pass 2 with confirmed answer -> fills contenteditable div -> SUBMITTED + employer verified
    const motivation = 'I want to build reliable distributed systems with Acme.';
    const p2 = makePlan({
      planId: 'pat6-rich',
      targetUrl: fixture.targetUrl,
      artifacts,
      pass: 2,
      confirmedAnswers: [
        { questionText: 'Why do you want to work at Acme?*', answerText: motivation, humanConfirmed: true },
      ],
    });
    const r2 = await worker.execute(p2, { approve: true });
    const o2 = computePlanOutcome(p2, r2);
    assert.equal(o2.outcome, 'SUBMITTED', `Unexpected outcome: ${JSON.stringify(o2)}`);
    assert.equal(fenceCalls.length, 1);

    const diag = fixture.diagnostics();
    assert.equal(diag.acceptedSubmissions, 1);
    const sub = diag.submissions[0];
    assert.equal(sub.fields.firstName, 'Ada');
    assert.equal(sub.fields.whyAcme, motivation);
    assert.equal(sub.files[0]?.sha256, artifacts.cvSha);
  } finally {
    await fixture.close();
    fs.rmSync(artifacts.dir, { recursive: true, force: true });
  }
});

test('Pattern 7 (iframe-combobox-and-cross-origin): same-origin iframe lazy combobox hydrates and mixed cross-origin iframe is reported honestly', async () => {
  const artifacts = tempArtifactDir();
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, `http://${req.headers.host}`);
    if (url.pathname === '/apply') {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end(`<!doctype html><html><body>
        <iframe src="/embed" width="600" height="400"></iframe>
        <iframe src="https://third-party.example.com/embed" width="100" height="50"></iframe>
      </body></html>`);
      return;
    }
    if (url.pathname === '/embed') {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end(`<!doctype html><html><body>
        <form id="f">
          <label for="fn">First Name*</label><input id="fn" name="firstName" type="text" required />
          <label id="cb-l" for="cb">Work Arrangement*</label>
          <button id="cb" type="button" role="combobox" aria-labelledby="cb-l" aria-expanded="false" aria-required="true">Choose...</button>
          <button type="submit">Continue</button>
        </form>
        <script>
          const cb = document.getElementById('cb');
          cb.addEventListener('click', () => {
            if (document.getElementById('lb')) { document.getElementById('lb').remove(); cb.setAttribute('aria-expanded','false'); return; }
            const lb = document.createElement('ul'); lb.id = 'lb'; lb.setAttribute('role','listbox');
            ['Remote','Hybrid'].forEach(o => {
              const li = document.createElement('li'); li.setAttribute('role','option'); li.textContent = o;
              li.addEventListener('click', () => { cb.setAttribute('data-value', o); cb.textContent = o; cb.setAttribute('aria-expanded','false'); lb.remove(); });
              lb.appendChild(li);
            });
            document.body.appendChild(lb);
            cb.setAttribute('aria-expanded','true');
          });
        </script>
      </body></html>`);
      return;
    }
    res.writeHead(404); res.end();
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const targetUrl = `http://127.0.0.1:${server.address().port}/apply`;
  const worker = makeWorker(artifacts);

  try {
    const p1 = makePlan({ planId: 'pat7-iframe', targetUrl, artifacts, confirmedAnswers: [] });
    const r1 = await worker.execute(p1);
    const o1 = computePlanOutcome(p1, r1);
    assert.equal(o1.outcome, 'HUMAN_REQUIRED');
    const gap = r1.universalResult.requiredGaps.find((g) => /work arrangement/i.test(g.questionText));
    assert.ok(gap, 'Expected lazy combobox inside same-origin iframe to be discovered');
    assert.deepEqual(gap.options, ['Remote', 'Hybrid'], 'Expected lazy combobox options hydrated inside iframe');
    assert.ok(
      r1.universalResult.unsupported.some((u) => u.key === 'cross-origin-iframe'),
      'Expected cross-origin iframe to be reported honestly in unsupported'
    );
  } finally {
    await new Promise((r) => server.close(r));
    fs.rmSync(artifacts.dir, { recursive: true, force: true });
  }
});
