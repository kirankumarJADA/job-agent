import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { BrowserWorker } from '../src/browser_worker.js';
import { computePlanOutcome } from '../src/outcome.js';
import { StepType } from '../src/plan.js';

// End to end through BrowserWorker: a dropdown whose page refuses the candidate's confirmed choice (a React-style
// controlled select that restores its old value) must pause the run with that question as a required gap. It
// must never be reported as filled and the form must never be offered as ready for review.
const PAGE = `<!doctype html><html><body><main><form id="apply" onsubmit="return false">
  <label for="fn">First name*</label><input id="fn" name="first_name" required>
  <label for="ln">Last name*</label><input id="ln" name="last_name" required>
  <label for="em">Email*</label><input id="em" type="email" name="email" required>
  <label for="pattern">Preferred working pattern*</label>
  <select id="pattern" name="pattern" required>
    <option value="">Select...</option><option>Remote</option><option>Hybrid</option><option>On-site</option>
  </select>
  <button type="submit" id="final-submit">Submit application</button>
</form></main>
<script>
  const pattern = document.getElementById('pattern');
  pattern.addEventListener('change', () => { pattern.value = ''; });
</script></body></html>`;

function buildPlan(root, targetUrl) {
  const cvPath = path.join(root, 'cv.pdf');
  fs.writeFileSync(cvPath, '%PDF-1.4\n%% selection gap wiring cv\n');
  const sha256 = crypto.createHash('sha256').update(fs.readFileSync(cvPath)).digest('hex');
  return {
    planId: 'plan-selection-gap',
    planType: 'UNIVERSAL',
    version: 1,
    correlation: { applicationId: 'app-selection-gap', jobId: 'job-selection-gap' },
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
      profileFacts: { firstName: 'Ada', lastName: 'Lovelace', fullName: 'Ada Lovelace', email: 'ada@inbox.example' },
      confirmedAnswers: [{ answerId: 'ans-pattern', questionText: 'Preferred working pattern', answerText: 'Hybrid',
        source: 'application_answers (human-confirmed)' }],
      cv: { kind: 'cv', versionId: 'cv-v-1', sha256, jobId: 'job-selection-gap', applicationId: 'app-selection-gap',
        path: cvPath, filename: 'cv.pdf', contentType: 'application/pdf' },
      artifacts: [{ kind: 'cv', versionId: 'cv-v-1', sha256 }],
    },
  };
}

test('a selection the page did not take pauses the run as a required gap and is never reported as filled', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'univ-selection-gap-'));
  const server = http.createServer((req, res) => {
    if (req.method === 'GET' && req.url === '/apply') {
      res.writeHead(200, { 'Content-Type': 'text/html' });
      res.end(PAGE);
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  try {
    const plan = buildPlan(root, `http://127.0.0.1:${server.address().port}/apply`);
    const questions = [];
    const worker = new BrowserWorker({
      statePath: path.join(root, 'state.json'),
      artifactDir: root,
      stepsReporter: async () => ({ ok: true }),
      discoveredQuestionsReporter: async (id, body) => { questions.push(body); return { ok: true }; },
    });
    const run = await worker.execute(plan, { approve: false, headless: true });
    const universal = computePlanOutcome(plan, run).result[0];

    const gap = (universal.requiredGaps ?? []).find((g) => g.questionKey === 'pattern');
    assert.ok(gap, `expected a required gap for the reverted select, got ${JSON.stringify(universal.requiredGaps)}`);
    assert.equal(gap.category, 'SELECTION_NOT_REFLECTED');
    assert.ok(!(universal.filled ?? []).some((label) => /working pattern/i.test(label)),
      `the reverted select must not be reported as filled: ${JSON.stringify(universal.filled)}`);
    assert.ok((universal.filled ?? []).some((label) => /first name/i.test(label)), 'ordinary fields are still filled');
    assert.ok(questions.some((q) => (q.questions ?? []).some((g) => g.questionKey === 'pattern')),
      'the gap is reported to the backend as a discovered question');
  } finally {
    await new Promise((resolve) => server.close(resolve));
    fs.rmSync(root, { recursive: true, force: true });
  }
});
