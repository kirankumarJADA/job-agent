import test from 'node:test';
import assert from 'node:assert/strict';
import { chromium } from '@playwright/test';
import { inspectLiveFormDom, planUniversalControls } from '../src/universal_form.js';

/**
 * Ordinary employer forms often put several placeholder-only inputs under one heading. A heading names a field only
 * when it is that wrapper's only field; otherwise every input took the heading as its label, distinct questions
 * collapsed into one, and a heading that mentions "name" sent the candidate's full name into the email box.
 */
const PAGE = `<!doctype html><html><body><form>
  <div class="form-section">
    <h3>A few questions</h3>
    <input name="notice" placeholder="Notice period" required>
    <input name="salary" placeholder="Expected salary" required>
  </div>
  <div class="form-row">
    <p>Your name and contact details</p>
    <input type="text" name="given" placeholder="First name" required>
    <input type="email" name="mail" placeholder="Email address" required>
  </div>
  <div class="field"><label>Phone</label><input type="tel" name="phone" required></div>
  <div class="field"><p>Current city</p><input name="city" required>
    <input name="hp_trap" style="display:none"></div>
  <div class="field"><p>Do you have a driving licence?</p>
    <input type="radio" name="licence" value="yes"> Yes <input type="radio" name="licence" value="no"> No</div>
  <button type="submit">Submit application</button>
</form></body></html>`;

const PKG = {
  profileFacts: {
    firstName: 'Ada', lastName: 'Lovelace', fullName: 'Ada Lovelace',
    email: 'ada@example.test', phone: '+44 7700 900077', location: 'London',
  },
  confirmedAnswers: [{ questionText: 'Notice period', answerText: '4 weeks', source: 'application_answers' }],
};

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

const byName = (dom, name) => dom.controls.find((c) => c.nameAttr === name);

test('inputs that share a heading are labelled by their own placeholder, never by the shared heading', async () => {
  const dom = await inspect(PAGE);
  assert.equal(byName(dom, 'notice').label, 'Notice period');
  assert.equal(byName(dom, 'salary').label, 'Expected salary');
  assert.equal(byName(dom, 'given').label, 'First name');
  assert.equal(byName(dom, 'mail').label, 'Email address');
  // A wrapper holding a single field keeps its heading as the label (an invisible trap input does not count),
  // and a radio group still counts as one field.
  assert.equal(byName(dom, 'phone').label, 'Phone');
  assert.equal(byName(dom, 'city').label, 'Current city');
  assert.match(byName(dom, 'licence').label, /driving licence/i);
});

test('each question gets its own answer or its own gap, and no fact lands in the wrong field', async () => {
  const dom = await inspect(PAGE);
  const planned = planUniversalControls(dom, PKG);
  const action = (name) => planned.actions.find((a) => a.controlId === byName(dom, name).controlId);

  assert.equal(action('notice')?.value, '4 weeks');
  assert.equal(action('salary'), undefined, 'the notice-period answer must not be reused for the salary question');
  assert.ok(planned.requiredGaps.some((g) => g.questionText === 'Expected salary'));
  assert.equal(planned.requiredGaps.filter((g) => g.questionText === 'Notice period').length, 0);

  assert.equal(action('given')?.value, 'Ada');
  assert.equal(action('mail')?.value, 'ada@example.test', 'the email box must receive the email, not the full name');
  assert.equal(action('phone')?.value, '+44 7700 900077');
  assert.equal(action('city')?.value, 'London');

  const gapTexts = planned.requiredGaps.map((g) => g.questionText);
  assert.equal(new Set(gapTexts).size, gapTexts.length, 'two different questions must never share one question text');
});

test('a confirmed answer matches its option exactly, ignoring case and repeated spaces, never partially', () => {
  const control = (options) => ({
    controlId: 'c1', htmlType: 'select', tagName: 'select', label: 'Preferred office', nameAttr: 'office', required: true,
    options: options.map((o) => o.label), rawOptions: options,
  });
  const plan = (options, answer) => planUniversalControls({ controls: [control(options)] },
    { profileFacts: {}, confirmedAnswers: [{ questionText: 'Preferred office', answerText: answer }] });

  const spaced = plan([{ value: 'ny', label: 'New York' }, { value: 'nj', label: 'New Jersey' }], 'new  YORK ');
  assert.equal(spaced.actions[0]?.value, 'ny');
  assert.equal(spaced.requiredGaps.length, 0);

  const partial = plan([{ value: 'nyc', label: 'New York City' }], 'New York');
  assert.equal(partial.actions.length, 0, 'a merely similar option is never selected');
  assert.equal(partial.requiredGaps.length, 1);
});
