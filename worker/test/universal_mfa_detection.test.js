import test from 'node:test';
import assert from 'node:assert/strict';
import { chromium } from '@playwright/test';
import { inspectLiveFormDom } from '../src/universal_form.js';

// Real Chromium pages, read by the same in-page scan the worker runs on every application step.
async function securitySignals(browser, bodyHtml) {
  const page = await browser.newPage();
  try {
    await page.setContent(`<!doctype html><html><body>${bodyHtml}</body></html>`);
    return (await inspectLiveFormDom(page)).securitySignals;
  } finally {
    await page.close();
  }
}

test('MFA detection: an id or file name containing 2fa, authy or totp is not a second-factor prompt', async () => {
  const browser = await chromium.launch();
  try {
    // The page that stopped a CI run: the employer's step-2 summary names the uploaded CV, whose file name
    // carries a random id ("cv-<uuid>.pdf"); this one contains "2fa".
    const stepTwo = await securitySignals(browser, `
      <p id="step1-summary">Step 1 saved for Ada Lovelace (cv-01a23870-c2fa-7d3e-9b1a-4e5b6c7d8e9f.pdf)</p>
      <form><label for="notice">Notice period</label><input id="notice" name="notice" type="text"></form>`);
    assert.equal(stepTwo.mfaPresent, false, 'a CV file name containing 2fa must not stop the application as MFA');

    const references = await securitySignals(browser, `
      <p>Application reference XQ2FA7, batch TOTP42, partner code AUTHYX9</p>
      <form><label for="city">City</label><input id="city" name="city" type="text"></form>`);
    assert.equal(references.mfaPresent, false, 'reference codes containing 2fa, totp or authy are not MFA prompts');
  } finally {
    await browser.close();
  }
});

test('MFA detection: genuine 2FA, two-factor and authenticator prompts still stop the worker', async () => {
  const browser = await chromium.launch();
  try {
    const prompts = {
      '2FA code': '<h2>Enter your 2FA code</h2><input name="code" type="text" inputmode="numeric">',
      'two-factor': '<h2>Two-factor authentication required</h2><input name="code" type="text">',
      'authenticator app': '<p>Open your authenticator app and type the code it shows.</p><input name="code" type="text">',
      Authy: '<p>Approve this sign-in in Authy, or enter the code it shows.</p><input name="code" type="text">',
      TOTP: '<label for="t">TOTP</label><input id="t" name="totp" type="text">',
    };
    for (const [name, html] of Object.entries(prompts)) {
      const signals = await securitySignals(browser, html);
      assert.equal(signals.mfaPresent, true, `"${name}" must still be treated as a second-factor prompt`);
    }
  } finally {
    await browser.close();
  }
});
