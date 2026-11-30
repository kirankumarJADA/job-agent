import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { BrowserWorker, HardStopError } from '../src/browser_worker.js';
import { computePlanOutcome } from '../src/outcome.js';
import { StepType } from '../src/plan.js';

// Universal multi-step navigation: a click on Continue only asks the employer's page to move on. These
// single-page wizards keep one URL across steps, save each step over a slow request, and either render
// the next step, reject the step with validation errors, or ignore the click, so a step counts as done
// only once the page really shows the next one.

function buildPlan(root, targetUrl, { planId, confirmedAnswers = [], completedSteps = [] } = {}) {
  const cvPath = path.join(root, `${planId}-cv.pdf`);
  fs.writeFileSync(cvPath, '%PDF-1.4\n%% universal multistep cv\n');
  const sha256 = crypto.createHash('sha256').update(fs.readFileSync(cvPath)).digest('hex');
  return {
    planId,
    planType: 'UNIVERSAL',
    version: 1,
    correlation: { applicationId: `app-${planId}`, jobId: `job-${planId}` },
    targetUrl,
    safetyContract: 'STEP_ALLOWLIST_NO_AUTO_SUBMIT',
    completedSteps,
    steps: [
      { id: 'navigate-application', type: StepType.NAVIGATE, policy: 'AUTO', params: { url: targetUrl } },
      { id: 'screenshot-landing', type: StepType.SCREENSHOT, policy: 'AUTO', params: {} },
      { id: 'universal-apply', type: StepType.UNIVERSAL_APPLY, policy: 'AUTO', params: { expectedUrl: targetUrl } },
    ],
    package: {
      expectedUrl: targetUrl,
      allowLocalTestHosts: true,
      profileFacts: {
        firstName: 'Ada',
        lastName: 'Lovelace',
        fullName: 'Ada Lovelace',
        email: 'ada@inbox.example',
        phone: '+44 7700 900077',
        linkedin: 'https://linkedin.com/in/adalovelace',
      },
      confirmedAnswers,
      cv: {
        kind: 'cv',
        versionId: 'cv-v-1',
        sha256,
        jobId: `job-${planId}`,
        applicationId: `app-${planId}`,
        path: cvPath,
        filename: 'cv.pdf',
        contentType: 'application/pdf',
      },
      artifacts: [{ kind: 'cv', versionId: 'cv-v-1', sha256 }],
    },
  };
}

const NOTICE_ANSWER = {
  answerId: 'ans-notice',
  questionText: 'What is your current notice period?',
  answerText: '4 weeks',
  source: 'application_answers (human-confirmed)',
};

// Step 1 asks for contact details and saves them over a request that takes ~2s, with Continue disabled
// meanwhile. Step 2 then replaces the fields in place (same URL) with a mandatory notice-period question
// and the final Submit button. An empty field is rejected with an alert that editing the field clears.
function slowSpaWizard() {
  return `<!doctype html><html><body><main>
    <div class="step-indicator" id="ind">Step 1 of 2</div>
    <form id="wizard" novalidate>
      <div id="step-body">
        <div class="field"><label for="fn">First name*</label><input id="fn" name="firstName" required></div>
        <div class="field"><label for="ln">Last name*</label><input id="ln" name="lastName" required></div>
        <div class="field"><label for="em">Email*</label><input id="em" name="email" type="email" required></div>
        <div id="err"></div>
      </div>
      <button type="button" id="nav">Continue</button>
    </form>
  </main>
  <script>
    const err = document.getElementById('err');
    document.querySelectorAll('#step-body input').forEach((el) => el.addEventListener('input', () => { err.innerHTML = ''; }));
    const wizard = document.getElementById('wizard');
    wizard.addEventListener('submit', (e) => {
      e.preventDefault();
      fetch('/api/submit', { method: 'POST', body: '{}' });
    });
    document.getElementById('nav').addEventListener('click', async () => {
      const btn = document.getElementById('nav');
      const values = { firstName: fn.value, lastName: ln.value, email: em.value };
      if (!values.firstName || !values.lastName || !values.email) {
        err.innerHTML = '<div role="alert" class="field-error">Please complete every required field</div>';
        return;
      }
      btn.disabled = true;
      btn.textContent = 'Saving...';
      await fetch('/api/step1', { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(values) });
      document.getElementById('ind').textContent = 'Step 2 of 2';
      document.getElementById('step-body').innerHTML = '<div class="field"><label for="np">What is your current notice period?*</label>'
        + '<input id="np" name="noticePeriod" required></div>';
      btn.remove();
      const submit = document.createElement('button');
      submit.type = 'submit';
      submit.textContent = 'Submit application';
      wizard.appendChild(submit);
    });
  </script></body></html>`;
}

// Step 1 checks the LinkedIn URL on Continue and rejects it in place with an alert; it never advances.
function rejectingWizard() {
  return `<!doctype html><html><body><main>
    <div class="step-indicator">Step 1 of 2</div>
    <form id="wizard" novalidate>
      <div class="field"><label for="fn">First name*</label><input id="fn" name="firstName" required></div>
      <div class="field"><label for="li">LinkedIn profile</label><input id="li" name="linkedin"></div>
      <div id="err"></div>
      <button type="button" id="nav">Continue</button>
    </form>
  </main>
  <script>
    document.getElementById('nav').addEventListener('click', () => {
      fetch('/api/click', { method: 'POST', body: '{}' });
      if (!/^https:\\/\\/www\\.linkedin\\.com\\//.test(document.getElementById('li').value)) {
        document.getElementById('err').innerHTML = '<div role="alert" class="field-error">LinkedIn URL must start with https://www.linkedin.com/</div>';
        return;
      }
      fetch('/api/step1', { method: 'POST', body: '{}' });
    });
  </script></body></html>`;
}

// Continue is wired to nothing the candidate can see: the click is recorded and the step stays as it was.
function inertWizard() {
  return `<!doctype html><html><body><main>
    <form id="wizard" novalidate>
      <div class="field"><label for="fn">First name*</label><input id="fn" name="firstName" required></div>
      <button type="button" id="nav">Next</button>
    </form>
  </main>
  <script>
    document.getElementById('nav').addEventListener('click', () => { fetch('/api/click', { method: 'POST', body: '{}' }); });
  </script></body></html>`;
}

async function startWizardServer() {
  const step1Posts = [];
  const submissions = [];
  let clicks = 0;
  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = Buffer.concat(chunks).toString('utf8');
    const page = (html) => { res.writeHead(200, { 'Content-Type': 'text/html' }); res.end(html); };
    const ok = () => { res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('{"ok":true}'); };
    if (req.method === 'GET' && req.url === '/slow-spa') return page(slowSpaWizard());
    if (req.method === 'GET' && req.url === '/rejecting') return page(rejectingWizard());
    if (req.method === 'GET' && req.url === '/inert') return page(inertWizard());
    if (req.method === 'POST' && req.url === '/api/step1') {
      step1Posts.push(body ? JSON.parse(body) : {});
      await new Promise((resolve) => setTimeout(resolve, 2000));
      return ok();
    }
    if (req.method === 'POST' && req.url === '/api/click') { clicks += 1; return ok(); }
    if (req.method === 'POST' && req.url === '/api/submit') { submissions.push(body); return ok(); }
    res.writeHead(404);
    res.end();
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const origin = `http://127.0.0.1:${server.address().port}`;
  return {
    origin,
    step1Posts,
    submissions,
    get clicks() { return clicks; },
    close: () => new Promise((resolve) => server.close(resolve)),
  };
}

function newWorker(root, planId, { steps = [], questions = [] } = {}) {
  return new BrowserWorker({
    statePath: path.join(root, `${planId}-state.json`),
    artifactDir: root,
    stepsReporter: async (id, body) => { steps.push({ planId: id, ...body }); return { ok: true }; },
    discoveredQuestionsReporter: async (id, body) => { questions.push({ planId: id, ...body }); return { ok: true }; },
  });
}

test('a step saved over a slow request is finished only when the next step renders, so its mandatory question is found', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'univ-multistep-slow-'));
  const site = await startWizardServer();
  try {
    const steps = [];
    const questions = [];
    const plan = buildPlan(root, `${site.origin}/slow-spa`, { planId: 'plan-slow-spa' });
    const run = await newWorker(root, plan.planId, { steps, questions }).execute(plan, { approve: false, headless: true });
    const out = computePlanOutcome(plan, run);
    const univ = out.result[0];

    assert.equal(site.step1Posts.length, 1, 'Step 1 is saved exactly once');
    assert.deepEqual(site.step1Posts[0], { firstName: 'Ada', lastName: 'Lovelace', email: 'ada@inbox.example' });
    assert.ok(univ.requiredGaps.some((g) => /notice period/i.test(g.questionText)),
      `Step 2's mandatory question must be discovered, got gaps ${JSON.stringify(univ.requiredGaps)}`);
    assert.match(out.detail, /mandatory question/);
    assert.ok(questions.some((q) => q.questions.some((g) => /notice period/i.test(g.questionText))));
    assert.deepEqual(univ.completedPages, [1]);
    assert.equal(univ.pageIndex, 2);
    assert.deepEqual(steps.filter((s) => s.result?.phase === 'COMPLETED').map((s) => s.result.completedPage), [1]);
    assert.equal(site.submissions.length, 0, 'The final Submit is never clicked');

    // Resume: reloading the single-page wizard starts again at an empty step 1, which a previous pass
    // recorded as completed. Its Continue is rejected, so the step is filled again before advancing.
    const resumed = buildPlan(root, `${site.origin}/slow-spa`, {
      planId: plan.planId,
      confirmedAnswers: [NOTICE_ANSWER],
      completedSteps: steps,
    });
    const run2 = await newWorker(root, plan.planId, { steps, questions }).execute(resumed, { approve: false, headless: true });
    const univ2 = computePlanOutcome(resumed, run2).result[0];
    assert.equal(site.step1Posts.length, 2);
    assert.deepEqual(site.step1Posts[1], { firstName: 'Ada', lastName: 'Lovelace', email: 'ada@inbox.example' });
    assert.deepEqual(univ2.requiredGaps, []);
    assert.deepEqual(univ2.validationErrors, []);
    assert.ok(univ2.filled.some((f) => /notice period/i.test(f)));
    assert.deepEqual(univ2.completedPages, [1]);
    assert.equal(site.submissions.length, 0, 'The final Submit is never clicked');
  } finally {
    await site.close();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('a step the page rejects after Continue is reported with its errors and never recorded as completed', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'univ-multistep-reject-'));
  const site = await startWizardServer();
  try {
    const steps = [];
    const plan = buildPlan(root, `${site.origin}/rejecting`, { planId: 'plan-rejecting' });
    const run = await newWorker(root, plan.planId, { steps }).execute(plan, { approve: false, headless: true });
    const univ = computePlanOutcome(plan, run).result[0];

    assert.equal(site.clicks, 1, 'Continue is clicked once, not again on a step that did not move');
    assert.equal(site.step1Posts.length, 0);
    assert.ok(univ.validationErrors.some((e) => /LinkedIn URL must start/.test(e)));
    assert.deepEqual(univ.completedPages, []);
    assert.equal(univ.pageIndex, 1);
    assert.equal(steps.filter((s) => s.result?.phase === 'COMPLETED').length, 0, 'No COMPLETED checkpoint for a rejected step');
    assert.ok(steps.some((s) => s.result?.phase === 'PAUSED'));
  } finally {
    await site.close();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('a Continue click that changes nothing stops after one click instead of clicking until the page limit', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'univ-multistep-inert-'));
  const site = await startWizardServer();
  try {
    const steps = [];
    const plan = buildPlan(root, `${site.origin}/inert`, { planId: 'plan-inert' });
    await assert.rejects(
      () => newWorker(root, plan.planId, { steps }).execute(plan, { approve: false, headless: true }),
      (err) => {
        assert.ok(err instanceof HardStopError);
        assert.equal(err.reason, 'UNIVERSAL_STEP_NOT_ADVANCED');
        return true;
      },
    );
    assert.equal(site.clicks, 1);
    assert.equal(steps.filter((s) => s.result?.phase === 'COMPLETED').length, 0);
  } finally {
    await site.close();
    fs.rmSync(root, { recursive: true, force: true });
  }
});
