import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { chromium } from '@playwright/test';
import {
  inspectLiveFormDom,
  hydrateDynamicComboboxOptions,
  planUniversalControls,
  applyUniversalControlActions,
} from '../src/universal_form.js';
import { BrowserWorker } from '../src/browser_worker.js';
import { StepType } from '../src/plan.js';
import { computePlanOutcome } from '../src/outcome.js';

/**
 * Universal-engine dropdowns in real Chromium: inspect -> hydrate -> plan -> apply, then read the live DOM.
 * The rule under test: a select or combobox action counts only when the chosen option is reflected in the
 * page. Otherwise it is a required gap, never a silent "filled", and it never lands in another question.
 */

async function runEngine(html, confirmedAnswers, readState) {
  const browser = await chromium.launch();
  try {
    const page = await browser.newPage();
    await page.setContent(html);
    const dom = await inspectLiveFormDom(page);
    await hydrateDynamicComboboxOptions(page, dom);
    const pkg = { profileFacts: {}, confirmedAnswers };
    const planned = planUniversalControls(dom, pkg);
    const applied = await applyUniversalControlActions(page, planned, pkg);
    const state = await page.evaluate(readState);
    return { dom, planned, applied, state };
  } finally {
    await browser.close();
  }
}

const gapFor = (applied, questionText) => (applied?.selectionGaps ?? []).filter((g) => g.questionText === questionText);

// Like Element UI's el-select or MUI's keepMounted Popper: each dropdown is mounted into <body> the first time it
// opens and is only hidden when it closes, so every question's listbox stays in the DOM. The triggers carry no
// aria-controls, as many Vue/React select libraries ship them.
const KEEP_MOUNTED_PORTALS = `<!doctype html><html><head><style>
  .menu { position: absolute; margin: 0; padding: 4px 0; list-style: none; background: #fff; border: 1px solid #ccc; }
  .menu[hidden] { display: none; }
  .menu li { padding: 4px 12px; cursor: pointer; }
  .select__trigger { display: inline-block; min-width: 160px; padding: 4px 8px; border: 1px solid #999; }
</style></head><body>
<form id="apply" onsubmit="return false">
  <div class="field">
    <span id="relocate-label">Are you willing to relocate?*</span>
    <div class="select">
      <div class="select__trigger" role="combobox" aria-haspopup="listbox" aria-expanded="false"
           aria-labelledby="relocate-label" aria-required="true" tabindex="0">Choose...</div>
      <input type="hidden" name="relocate" value="">
    </div>
  </div>
  <div class="field">
    <span id="licence-label">Do you hold a full UK driving licence?*</span>
    <div class="select">
      <div class="select__trigger" role="combobox" aria-haspopup="listbox" aria-expanded="false"
           aria-labelledby="licence-label" aria-required="true" tabindex="0">Choose...</div>
      <input type="hidden" name="licence" value="">
    </div>
  </div>
  <button type="submit">Submit application</button>
</form>
<script>
  const OPTIONS = [{ value: 'yes', label: 'Yes' }, { value: 'no', label: 'No' }];
  let open = null;
  const close = () => {
    if (!open) return;
    open.menu.hidden = true;
    open.trigger.setAttribute('aria-expanded', 'false');
    open = null;
  };
  document.querySelectorAll('.select').forEach((wrapper) => {
    const trigger = wrapper.querySelector('[role="combobox"]');
    const hidden = wrapper.querySelector('input[type="hidden"]');
    let menu = null;
    trigger.addEventListener('click', (event) => {
      event.stopPropagation();
      if (open && open.trigger === trigger) { close(); return; }
      close();
      if (!menu) {
        menu = document.createElement('ul');
        menu.className = 'menu';
        menu.setAttribute('role', 'listbox');
        for (const option of OPTIONS) {
          const li = document.createElement('li');
          li.setAttribute('role', 'option');
          li.dataset.value = option.value;
          li.textContent = option.label;
          li.addEventListener('click', (e) => {
            e.stopPropagation();
            trigger.textContent = option.label;
            hidden.value = option.value;
            close();
          });
          menu.appendChild(li);
        }
        document.body.appendChild(menu);
      }
      const rect = trigger.getBoundingClientRect();
      menu.style.left = rect.left + 'px';
      menu.style.top = (rect.bottom + window.scrollY) + 'px';
      menu.hidden = false;
      trigger.setAttribute('aria-expanded', 'true');
      open = { trigger, menu };
    });
  });
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape') close(); });
  document.addEventListener('click', close);
</script></body></html>`;

test('each combobox answer lands in its own listbox, never in another question\'s still-mounted one', async () => {
  const { planned, applied, state } = await runEngine(KEEP_MOUNTED_PORTALS, [
    { questionText: 'Are you willing to relocate?', answerText: 'No' },
    { questionText: 'Do you hold a full UK driving licence?', answerText: 'Yes' },
  ], () => {
    const fields = Array.from(document.querySelectorAll('.select'));
    return fields.map((w) => ({
      shown: w.querySelector('[role="combobox"]').textContent.trim(),
      value: w.querySelector('input[type="hidden"]').value,
    }));
  });

  assert.equal(planned.actions.filter((a) => a.kind === 'select').length, 2, 'both comboboxes are planned from hydrated options');
  assert.deepEqual(state[0], { shown: 'No', value: 'no' }, 'relocation keeps the candidate\'s own answer');
  assert.deepEqual(state[1], { shown: 'Yes', value: 'yes' }, 'the licence question gets its answer from its own listbox');
  assert.deepEqual(applied.selectionGaps ?? [], [], 'both selections are reflected in the live DOM');
});

// Like vue-select, this dropdown commits a choice on mousedown. Whatever the engine does to pick the option, the
// result must be honest: either the widget shows the answer and there is no gap, or it shows none and the question
// is a required gap carrying the employer's options.
const MOUSEDOWN_COMMIT = `<!doctype html><html><body>
<form onsubmit="return false">
  <div class="field">
    <span id="notice-label">Notice period*</span>
    <div class="dropdown">
      <div id="notice-toggle" role="combobox" aria-labelledby="notice-label" aria-required="true" aria-expanded="false"
           aria-controls="notice-listbox" tabindex="0"
           style="display:inline-block;min-width:160px;border:1px solid #999;padding:4px 8px"><span class="selected"></span><span class="placeholder">Select</span></div>
      <input type="hidden" name="notice" value="">
    </div>
  </div>
  <button type="submit">Submit application</button>
</form>
<script>
  const toggle = document.getElementById('notice-toggle');
  const hidden = document.querySelector('input[name="notice"]');
  let list = null;
  const close = () => { if (list) { list.remove(); list = null; toggle.setAttribute('aria-expanded', 'false'); } };
  const choose = (label) => {
    toggle.querySelector('.selected').textContent = label;
    toggle.querySelector('.placeholder').textContent = '';
    hidden.value = label;
    close();
  };
  toggle.addEventListener('mousedown', (event) => {
    event.preventDefault();
    if (list) { close(); return; }
    list = document.createElement('ul');
    list.id = 'notice-listbox';
    list.setAttribute('role', 'listbox');
    for (const label of ['2 weeks', '4 weeks', '8 weeks']) {
      const li = document.createElement('li');
      li.setAttribute('role', 'option');
      li.textContent = label;
      li.addEventListener('mousedown', (e) => { e.preventDefault(); e.stopPropagation(); choose(label); });
      list.appendChild(li);
    }
    toggle.parentElement.appendChild(list);
    toggle.setAttribute('aria-expanded', 'true');
  });
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape') close(); });
</script></body></html>`;

test('a combobox choice the widget does not take is a required gap, never a silent fill', async () => {
  const { planned, applied, state } = await runEngine(MOUSEDOWN_COMMIT, [
    { questionText: 'Notice period', answerText: '4 weeks' },
  ], () => ({
    shown: document.querySelector('#notice-toggle .selected').textContent.trim(),
    value: document.querySelector('input[name="notice"]').value,
  }));

  assert.equal(planned.actions.length, 1, 'the confirmed answer is an offered option, so a selection is planned');
  const gaps = gapFor(applied, 'Notice period*');
  if (state.value === '') {
    assert.equal(state.shown, '', 'nothing is displayed as chosen');
    assert.equal(gaps.length, 1, 'an unreflected selection must be reported as a required gap');
    assert.equal(gaps[0].requiredState, 'REQUIRED');
    assert.equal(gaps[0].htmlType, 'combobox');
    assert.deepEqual(gaps[0].options, ['2 weeks', '4 weeks', '8 weeks']);
  } else {
    assert.deepEqual(state, { shown: '4 weeks', value: '4 weeks' });
    assert.equal(gaps.length, 0);
  }
});

// A React-style controlled <select value={state}> whose onChange never updates state: React restores the old value
// synchronously after every change event, so the page never takes the choice.
const CONTROLLED_NATIVE_SELECTS = `<!doctype html><html><body>
<form onsubmit="return false">
  <label for="pattern">Preferred working pattern*</label>
  <select id="pattern" name="pattern" required>
    <option value="">Select...</option><option>Remote</option><option>Hybrid</option><option>On-site</option>
  </select>
  <label for="start">Earliest start*</label>
  <select id="start" name="start" required>
    <option value="">Select...</option><option value="asap">Immediately</option><option value="1m">Within a month</option>
  </select>
  <button type="submit">Submit application</button>
</form>
<script>
  const pattern = document.getElementById('pattern');
  pattern.addEventListener('change', () => { pattern.value = ''; });
</script></body></html>`;

test('a native select is verified after selection: a taken choice is filled, a reverted one is a required gap', async () => {
  const { applied, state } = await runEngine(CONTROLLED_NATIVE_SELECTS, [
    { questionText: 'Preferred working pattern', answerText: 'Hybrid' },
    { questionText: 'Earliest start', answerText: 'Within a month' },
  ], () => ({
    pattern: document.getElementById('pattern').value,
    start: document.getElementById('start').value,
  }));

  assert.equal(state.start, '1m');
  assert.equal(gapFor(applied, 'Earliest start*').length, 0, 'a reflected native selection is not a gap');

  assert.equal(state.pattern, '', 'the controlled select reverted the choice');
  const gaps = gapFor(applied, 'Preferred working pattern*');
  assert.equal(gaps.length, 1, 'a reverted native selection must be reported as a required gap');
  assert.equal(gaps[0].htmlType, 'select');
  assert.equal(gaps[0].questionKey, 'pattern');
  assert.deepEqual(gaps[0].options, ['Remote', 'Hybrid', 'On-site']);
});

test('Pass 2 UNIVERSAL_SUBMIT_CLICK hydrates lazy comboboxes (even with placeholder text) and submits the confirmed selection', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'univ-submit-combobox-'));
  const submissions = [];
  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = Buffer.concat(chunks).toString('utf8');
    if (req.method === 'GET' && req.url === '/apply') {
      res.writeHead(200, { 'Content-Type': 'text/html' });
      return res.end(KEEP_MOUNTED_PORTALS.replace(
        '<button type="submit">Submit application</button>',
        `<button type="submit">Submit application</button>`
      ).replace(
        "document.addEventListener('click', close);",
        `document.addEventListener('click', close);
         document.getElementById('apply').addEventListener('submit', async (e) => {
           e.preventDefault();
           const relocate = document.querySelector('input[name="relocate"]').value;
           const licence = document.querySelector('input[name="licence"]').value;
           const r = await fetch('/submit', {
             method: 'POST',
             headers: { 'Content-Type': 'application/json' },
             body: JSON.stringify({ relocate, licence }),
           });
           if (r.ok) {
             document.body.innerHTML = '<main class="confirmation" data-confirmation-id="CONF-CB-1">Thank you, your application was received. Confirmation CONF-CB-1.</main>';
             history.pushState({}, '', '/confirmation');
           }
         });`
      ));
    }
    if (req.method === 'POST' && req.url === '/submit') {
      const parsed = JSON.parse(body || '{}');
      if (!parsed.relocate || !parsed.licence) {
        res.writeHead(422, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ ok: false, error: 'Missing required combobox selections' }));
      }
      submissions.push(parsed);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ ok: true, reference: 'CONF-CB-1' }));
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  try {
    const targetUrl = `http://127.0.0.1:${server.address().port}/apply`;
    const cvBytes = Buffer.from('%PDF-1.4\n% minimal\n%%EOF\n');
    const sha256 = crypto.createHash('sha256').update(cvBytes).digest('hex');
    const cvPath = path.join(root, 'cv.pdf');
    fs.writeFileSync(cvPath, cvBytes);
    const plan = {
      planId: 'plan-submit-cb-1',
      planType: 'UNIVERSAL',
      version: 1,
      targetUrl,
      correlation: { jobId: 'job-cb-1', applicationId: 'app-cb-1', employerDomain: '127.0.0.1' },
      safetyContract: 'STEP_ALLOWLIST_NO_AUTO_SUBMIT',
      submitApproved: true,
      completedSteps: [{ stepId: 'universal-apply', status: 'COMPLETED', result: { completedPage: 1 } }],
      steps: [
        { id: 'navigate-application', type: StepType.NAVIGATE, policy: 'AUTO', params: { url: targetUrl } },
        { id: 'universal-apply', type: StepType.UNIVERSAL_APPLY, policy: 'AUTO', params: { expectedUrl: targetUrl } },
        { id: 'universal-submit-click', type: StepType.UNIVERSAL_SUBMIT_CLICK, policy: 'AUTO', params: { selector: '[data-robin-submit]' } },
      ],
      package: {
        planId: 'plan-submit-cb-1',
        applicationId: 'app-cb-1',
        jobId: 'job-cb-1',
        expectedUrl: targetUrl,
        safetyContract: 'STEP_ALLOWLIST_NO_AUTO_SUBMIT',
        allowLocalTestHosts: true,
        profileFacts: {},
        confirmedAnswers: [
          { questionText: 'Are you willing to relocate?', answerText: 'No' },
          { questionText: 'Do you hold a full UK driving licence?', answerText: 'Yes' },
        ],
        cv: { kind: 'cv', versionId: 'cv-v-1', sha256, jobId: 'job-cb-1', applicationId: 'app-cb-1', path: cvPath, filename: 'cv.pdf', contentType: 'application/pdf' },
        artifacts: [{ kind: 'cv', versionId: 'cv-v-1', sha256, fileName: 'cv.pdf' }],
      },
    };
    const worker = new BrowserWorker({
      statePath: path.join(root, 'state.json'),
      artifactDir: root,
      stepsReporter: async () => ({ ok: true }),
    });
    const run = await worker.execute(plan, { approve: true, headless: true });
    const outcome = computePlanOutcome(plan, run);
    assert.equal(outcome.outcome, 'SUBMITTED', outcome.detail);
    assert.deepEqual(submissions, [{ relocate: 'no', licence: 'yes' }]);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
