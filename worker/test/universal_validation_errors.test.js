import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { chromium } from '@playwright/test';
import { BrowserWorker, HardStopError } from '../src/browser_worker.js';
import { computePlanOutcome } from '../src/outcome.js';
import { StepType } from '../src/plan.js';
import { inspectLiveFormDom } from '../src/universal_form.js';

/**
 * Validation errors the universal engine must read back from a rejected step: accessible error messages
 * (aria-invalid with aria-errormessage or aria-describedby), messages rendered next to their field, and
 * form-level rejection banners. Each is reported with its real text and tied to its question, while helper
 * text on a valid field, hidden error templates and other page text never count as errors.
 */
const PAGE = `<!doctype html><html><body><main>
  <div class="error-summary" aria-live="assertive">Your application could not be saved. Fix the errors below.</div>
  <form novalidate>
    <div class="field">
      <label for="em">Email*</label>
      <input id="em" name="email" type="email" aria-invalid="true" aria-errormessage="em-err">
      <span id="em-err">Enter an email address like name@example.com</span>
    </div>
    <div class="field">
      <label for="ph">Phone</label>
      <input id="ph" name="phone" aria-invalid="true" aria-describedby="ph-hint ph-msg">
      <p id="ph-hint">Include your country code</p>
      <p id="ph-msg" class="msg msg--error">Phone number is required</p>
    </div>
    <div class="field">
      <label for="pc">Postcode</label>
      <input id="pc" name="postcode" aria-invalid="true" aria-describedby="pc-desc">
      <p id="pc-desc">Postcode is not recognised</p>
    </div>
    <div class="field">
      <label for="ct">City</label>
      <input id="ct" name="city" class="is-invalid">
      <div class="error-text">City is required</div>
    </div>
    <div class="field">
      <label for="li">LinkedIn profile</label>
      <input id="li" name="linkedin" aria-describedby="li-hint" aria-errormessage="li-err" aria-invalid="false">
      <p id="li-hint">Paste the full profile URL</p>
      <span id="li-err">LinkedIn URL must start with https://</span>
    </div>
    <div class="field">
      <label for="np">Notice period</label>
      <input id="np" name="notice">
      <span class="error-message" hidden>Notice period is required</span>
      <span class="field-error" style="display:none">Notice period must be a number</span>
      <div class="error-message"></div>
    </div>
    <p class="intro">Errors in your application can delay a decision.</p>
    <button type="button">Continue</button>
  </form>
</main></body></html>`;

async function inspect(html) {
  const browser = await chromium.launch();
  try {
    const page = await browser.newPage();
    await page.setContent(html);
    return await inspectLiveFormDom(page);
  } finally {
    await browser.close();
  }
}

test('accessible, field-level and form-level errors are collected with their real text and their question', async () => {
  const dom = await inspect(PAGE);
  const errors = dom.validationErrors;
  const has = (re) => errors.some((e) => re.test(e));

  assert.ok(has(/Enter an email address like name@example\.com/), `aria-errormessage missed: ${JSON.stringify(errors)}`);
  assert.ok(has(/Phone number is required/), `aria-describedby error missed: ${JSON.stringify(errors)}`);
  assert.ok(has(/Postcode is not recognised/), `aria-describedby on an invalid field missed: ${JSON.stringify(errors)}`);
  assert.ok(has(/City is required/), `field-level message missed: ${JSON.stringify(errors)}`);
  assert.ok(has(/Your application could not be saved/), `form-level banner missed: ${JSON.stringify(errors)}`);

  // Never errors: helper text, an error message on a field that is not invalid, hidden or empty templates, page copy.
  assert.ok(!has(/Include your country code/), 'Helper text beside an error is not an error');
  assert.ok(!has(/Paste the full profile URL/), 'Helper text on a valid field is not an error');
  assert.ok(!has(/LinkedIn URL must start/), 'aria-errormessage of a field that is not invalid is not shown');
  assert.ok(!has(/Notice period/), 'Hidden error templates do not count');
  assert.ok(!has(/delay a decision/), 'Unrelated page text does not count');
  assert.ok(!errors.includes(''), 'No empty messages');

  // Every field error names its question, both in the message list and in the structured details.
  const details = dom.validationErrorDetails;
  assert.ok(Array.isArray(details));
  const detailFor = (key) => details.find((d) => d.questionKey === key);
  assert.equal(detailFor('email')?.message, 'Enter an email address like name@example.com');
  assert.equal(detailFor('email')?.label, 'Email*');
  assert.equal(detailFor('email')?.scope, 'field');
  assert.equal(detailFor('phone')?.message, 'Phone number is required');
  assert.equal(detailFor('postcode')?.message, 'Postcode is not recognised');
  assert.equal(detailFor('city')?.message, 'City is required');
  assert.equal(detailFor('city')?.label, 'City');
  assert.equal(dom.controls.find((c) => c.nameAttr === 'city').controlId, detailFor('city').controlId);
  assert.ok(has(/^Email: Enter an email address/), `Field errors carry their label: ${JSON.stringify(errors)}`);
  assert.ok(errors.includes('City: City is required'), `Field errors carry their label: ${JSON.stringify(errors)}`);
  assert.ok(errors.includes('Your application could not be saved. Fix the errors below.'), 'Form-level messages carry no label');
  const formLevel = details.filter((d) => d.scope === 'form');
  assert.deepEqual(formLevel.map((d) => d.message), ['Your application could not be saved. Fix the errors below.']);
  assert.equal(formLevel[0].questionKey, null);
  for (const key of ['linkedin', 'notice']) assert.equal(detailFor(key), undefined, `${key} has no error`);
  assert.equal(details.length, errors.length);
});

test('a page with only helper text and hidden templates reports no validation errors', async () => {
  const dom = await inspect(`<!doctype html><html><body><form>
    <div class="field"><label for="li">LinkedIn</label>
      <input id="li" name="linkedin" aria-describedby="li-hint" aria-errormessage="li-err">
      <p id="li-hint">Paste the full profile URL</p>
      <span id="li-err" class="error-message" hidden>LinkedIn URL must start with https://</span></div>
    <div class="field has-error"><label for="fn">First name</label><input id="fn" name="firstName"></div>
    <template><div role="alert">Something went wrong</div></template>
    <button type="button">Continue</button>
  </form></body></html>`);
  assert.deepEqual(dom.validationErrors, []);
  assert.deepEqual(dom.validationErrorDetails, []);
});

// ---- end to end: the multi-step loop pauses with the real message instead of stopping ----

function buildPlan(root, targetUrl, planId) {
  const cvPath = path.join(root, `${planId}-cv.pdf`);
  fs.writeFileSync(cvPath, '%PDF-1.4\n%% universal validation cv\n');
  const sha256 = crypto.createHash('sha256').update(fs.readFileSync(cvPath)).digest('hex');
  return {
    planId,
    planType: 'UNIVERSAL',
    version: 1,
    correlation: { applicationId: `app-${planId}`, jobId: `job-${planId}` },
    targetUrl,
    safetyContract: 'STEP_ALLOWLIST_NO_AUTO_SUBMIT',
    completedSteps: [],
    steps: [
      { id: 'navigate-application', type: StepType.NAVIGATE, policy: 'AUTO', params: { url: targetUrl } },
      { id: 'universal-apply', type: StepType.UNIVERSAL_APPLY, policy: 'AUTO', params: { expectedUrl: targetUrl } },
    ],
    package: {
      expectedUrl: targetUrl,
      allowLocalTestHosts: true,
      profileFacts: {
        firstName: 'Ada', lastName: 'Lovelace', fullName: 'Ada Lovelace',
        email: 'ada@inbox.example', phone: '+44 7700 900077',
      },
      confirmedAnswers: [],
      cv: {
        kind: 'cv', versionId: 'cv-v-1', sha256, jobId: `job-${planId}`, applicationId: `app-${planId}`,
        path: cvPath, filename: 'cv.pdf', contentType: 'application/pdf',
      },
      artifacts: [{ kind: 'cv', versionId: 'cv-v-1', sha256 }],
    },
  };
}

// Continue rejects a non-US phone number by marking the field aria-invalid and revealing the error that
// aria-errormessage points to; the message element has no error class and no alert role.
const REJECTING_STEP = `<!doctype html><html><body><main>
  <div class="step-indicator">Step 1 of 2</div>
  <form id="wizard" novalidate>
    <div class="field"><label for="fn">First name*</label><input id="fn" name="firstName" required></div>
    <div class="field"><label for="ph">Phone*</label>
      <input id="ph" name="phone" required aria-invalid="false" aria-describedby="ph-hint" aria-errormessage="ph-err">
      <p id="ph-hint">We only call about this application</p>
      <span id="ph-err" hidden>Enter a US phone number starting with +1</span></div>
    <button type="button" id="nav">Continue</button>
  </form>
</main>
<script>
  document.getElementById('nav').addEventListener('click', () => {
    fetch('/api/click', { method: 'POST', body: '{}' });
    const ph = document.getElementById('ph');
    if (!/^\\+1/.test(ph.value)) {
      ph.setAttribute('aria-invalid', 'true');
      document.getElementById('ph-err').hidden = false;
      return;
    }
    fetch('/api/step1', { method: 'POST', body: '{}' });
  });
</script></body></html>`;

test('a step rejected only through aria-invalid and aria-errormessage pauses with the message on its question', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'univ-validation-'));
  let clicks = 0;
  let step1Posts = 0;
  const server = http.createServer(async (req, res) => {
    for await (const _ of req) { /* drain */ }
    if (req.method === 'GET' && req.url === '/apply') {
      res.writeHead(200, { 'Content-Type': 'text/html' });
      return res.end(REJECTING_STEP);
    }
    if (req.method === 'POST' && req.url === '/api/click') clicks += 1;
    if (req.method === 'POST' && req.url === '/api/step1') step1Posts += 1;
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end('{"ok":true}');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  try {
    const plan = buildPlan(root, `http://127.0.0.1:${server.address().port}/apply`, 'plan-aria-invalid');
    const steps = [];
    const worker = new BrowserWorker({
      statePath: path.join(root, 'state.json'),
      artifactDir: root,
      stepsReporter: async (id, body) => { steps.push({ planId: id, ...body }); return { ok: true }; },
      discoveredQuestionsReporter: async () => ({ ok: true }),
    });
    let run;
    try {
      run = await worker.execute(plan, { approve: false, headless: true });
    } catch (err) {
      if (err instanceof HardStopError) assert.fail(`The rejected step stopped the run with ${err.reason} instead of pausing`);
      throw err;
    }
    const out = computePlanOutcome(plan, run);
    const univ = out.result[0];
    assert.equal(clicks, 1, 'Continue is clicked once');
    assert.equal(step1Posts, 0);
    assert.deepEqual(univ.validationErrors, ['Phone: Enter a US phone number starting with +1']);
    assert.equal(univ.validationErrorDetails.length, 1);
    assert.deepEqual(
      {
        message: univ.validationErrorDetails[0].message,
        label: univ.validationErrorDetails[0].label,
        questionKey: univ.validationErrorDetails[0].questionKey,
        scope: univ.validationErrorDetails[0].scope,
        source: univ.validationErrorDetails[0].source,
      },
      {
        message: 'Enter a US phone number starting with +1',
        label: 'Phone*',
        questionKey: 'phone',
        scope: 'field',
        source: 'aria-errormessage',
      }
    );
    assert.match(out.detail, /validation error\(s\)/i);
    assert.deepEqual(univ.completedPages, []);
    assert.equal(univ.pageIndex, 1);
    const pausedStep = steps.find((s) => s.result?.phase === 'PAUSED');
    assert.ok(pausedStep);
    assert.deepEqual(pausedStep.result.validationErrors, ['Phone: Enter a US phone number starting with +1']);
    assert.equal(pausedStep.result.validationErrorDetails.length, 1);
    assert.equal(pausedStep.result.validationErrorDetails[0].questionKey, 'phone');
  } finally {
    await new Promise((resolve) => server.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('Pass 2 UNIVERSAL_SUBMIT_CLICK propagates structured validationErrorDetails before clicking or after 422 rejection', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'univ-submit-val-'));
  const SUBMIT_FORM = (preInvalid) => `<!doctype html><html><body><main>
    <form id="app" novalidate>
      <div class="field"><label for="fn">First name*</label><input id="fn" name="firstName" value="Ada" required></div>
      <div class="field"><label for="ph">Phone*</label>
        <input id="ph" name="phone" value="+44 7700 900077" required aria-invalid="${preInvalid ? 'true' : 'false'}" aria-errormessage="ph-err">
        <span id="ph-err" ${preInvalid ? '' : 'hidden'}>Enter a US phone number starting with +1</span></div>
      <button type="submit">Submit Application</button>
    </form>
    <script>
      document.getElementById('app').addEventListener('submit', async (e) => {
        e.preventDefault();
        const r = await fetch('/submit', { method: 'POST', body: '{}' });
        if (!r.ok) {
          document.getElementById('ph').setAttribute('aria-invalid', 'true');
          document.getElementById('ph-err').hidden = false;
        }
      });
    </script>
  </main></body></html>`;

  let fenceRequests = 0;
  let submitPosts = 0;
  let preInvalid = true;
  const server = http.createServer(async (req, res) => {
    for await (const _ of req) { /* drain */ }
    if (req.method === 'GET' && req.url === '/apply') {
      res.writeHead(200, { 'Content-Type': 'text/html' });
      return res.end(SUBMIT_FORM(preInvalid));
    }
    if (req.method === 'POST' && req.url === '/submit') {
      submitPosts += 1;
      res.writeHead(422, { 'Content-Type': 'application/json' });
      return res.end('{"ok":false,"error":"Phone invalid"}');
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  try {
    const targetUrl = `http://127.0.0.1:${server.address().port}/apply`;
    const makeSubmitPlan = (planId) => {
      const base = buildPlan(root, targetUrl, planId);
      base.submitApproved = true;
      base.completedSteps = [{ stepId: 'universal-apply', status: 'COMPLETED', result: { completedPage: 1 } }];
      base.steps.push({ id: 'universal-submit-click', type: StepType.UNIVERSAL_SUBMIT_CLICK, policy: 'AUTO', params: {} });
      return base;
    };

    // 1. Pre-click visible validation error blocks BEFORE pre-submit fence and propagates structured details
    const plan1 = makeSubmitPlan('plan-val-preclick');
    const worker1 = new BrowserWorker({
      statePath: path.join(root, 's1.json'),
      artifactDir: root,
      stepsReporter: async (_p, body) => {
        if (body.result?.phase === 'PRE_SUBMIT_ATTEMPTING') fenceRequests += 1;
        return { ok: true };
      },
    });
    const run1 = await worker1.execute(plan1, { approve: true, headless: true });
    const out1 = computePlanOutcome(plan1, run1);
    assert.equal(fenceRequests, 0, 'Pre-click visible validation error must not burn the pre-submit fence');
    assert.equal(submitPosts, 0);
    assert.deepEqual(out1.result[0].validationErrors, ['Phone: Enter a US phone number starting with +1']);
    assert.equal(out1.result[0].validationErrorDetails[0].questionKey, 'phone');
    assert.equal(out1.result[0].validationErrorDetails[0].scope, 'field');

    // 2. Post-click 422 revealing aria-errormessage propagates structured details through SUBMISSION_RECONCILIATION
    preInvalid = false;
    const plan2 = makeSubmitPlan('plan-val-postclick');
    const worker2 = new BrowserWorker({
      statePath: path.join(root, 's2.json'),
      artifactDir: root,
      stepsReporter: async () => ({ ok: true }),
    });
    const run2 = await worker2.execute(plan2, { approve: true, headless: true });
    const out2 = computePlanOutcome(plan2, run2);
    assert.equal(submitPosts, 1);
    assert.equal(out2.outcome, 'RECONCILIATION_REQUIRED');
    assert.equal(out2.result[0].category, 'VALIDATION_ERROR');
    assert.deepEqual(out2.result[0].validationErrors, ['Phone: Enter a US phone number starting with +1']);
    assert.equal(out2.result[0].validationErrorDetails[0].questionKey, 'phone');
    assert.equal(out2.result[0].validationErrorDetails[0].source, 'aria-errormessage');
  } finally {
    await new Promise((resolve) => server.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
