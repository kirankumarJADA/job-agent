// Stage 3I Phase 9.1 — file uploads through the UNIVERSAL navigation guard reach the employer byte for byte.
//
// Root cause found by the PDF cover-letter E2E: Chromium's request interception exposes multipart post data
// WITHOUT the bytes of file parts. The guard re-issued every request with route.fetch(postDataBuffer()), so
// employers received the CV / cover-letter parts with their names but zero bytes, while the page (and Robin)
// showed them attached. File-bearing requests to the employer's own origin now pass through natively (still
// behind the egress proxy); file-bearing requests to any other origin are refused.
import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { chromium } from '@playwright/test';
import { installUniversalNavigationGuard, carriesFileParts } from '../src/universal_form.js';
import { openHardenedBrowser } from '../src/browser_worker.js';

const sha = (b) => crypto.createHash('sha256').update(b).digest('hex');

// ── decision logic, driven through the real guard with a fake route ─────────────────────────────

function fakeRequest({ url, method = 'POST', resourceType = 'fetch', navigation = false, headers = {}, body = null }) {
  return {
    url: () => url, method: () => method, resourceType: () => resourceType, isNavigationRequest: () => navigation,
    redirectedFrom: () => null, headers: () => headers, postDataBuffer: () => body,
  };
}

async function guardHandler(expectedUrl) {
  let handler = null;
  const target = { route: async (_pattern, h) => { handler = h; } };
  const guard = await installUniversalNavigationGuard(target, expectedUrl, { allowLocalTestHosts: false });
  return {
    guard,
    async run(request) {
      const calls = [];
      const route = {
        request: () => request,
        fallback: async () => { calls.push('fallback'); },
        abort: async (code) => { calls.push(`abort:${code}`); },
        fetch: async () => { calls.push('fetch'); return { status: () => 200, headers: () => ({}) }; },
        fulfill: async () => { calls.push('fulfill'); },
      };
      await handler(route);
      return calls;
    },
  };
}

const MULTIPART = 'multipart/form-data; boundary=----robin';
const withFile = Buffer.from('------robin\r\nContent-Disposition: form-data; name="cv"; filename="cv-1.pdf"\r\n'
  + 'Content-Type: application/pdf\r\n\r\n\r\n------robin--\r\n', 'latin1');
const fieldsOnly = Buffer.from('------robin\r\nContent-Disposition: form-data; name="firstName"\r\n\r\nAda\r\n------robin--\r\n', 'latin1');

test('carriesFileParts recognises multipart bodies that cannot be replayed from intercepted post data', () => {
  assert.equal(carriesFileParts(fakeRequest({ url: 'x', headers: { 'content-type': MULTIPART }, body: withFile })), true);
  assert.equal(carriesFileParts(fakeRequest({ url: 'x', headers: { 'content-type': MULTIPART }, body: null })), true,
    'a multipart body Chromium does not expose at all cannot be replayed either');
  assert.equal(carriesFileParts(fakeRequest({ url: 'x', headers: { 'content-type': MULTIPART }, body: fieldsOnly })), false);
  assert.equal(carriesFileParts(fakeRequest({ url: 'x', headers: { 'content-type': 'application/json' }, body: Buffer.from('{}') })), false);
  assert.equal(carriesFileParts(fakeRequest({ url: 'x', headers: {}, body: null })), false);
});

test('a same-origin file upload passes natively; a cross-origin one is refused; other POSTs keep the manual path', async () => {
  const g = await guardHandler('https://careers.employer.test/jobs/1/apply');
  // Same origin, file parts: native (Chromium sends the real bytes through the egress proxy).
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://careers.employer.test/jobs/1/upload',
    headers: { 'content-type': MULTIPART }, body: withFile })), ['fallback']);
  // Same origin, native multipart form navigation: native as well.
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://careers.employer.test/jobs/1/apply', resourceType: 'document',
    navigation: true, headers: { 'content-type': MULTIPART }, body: withFile })), ['fallback']);
  // Another (public, otherwise allowed) origin with file parts: refused, recorded, never sent.
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://uploads.cdn-thirdparty.test/put',
    headers: { 'content-type': MULTIPART }, body: withFile })), ['abort:blockedbyclient']);
  assert.ok(g.guard.getDiagnostics().blockedResources.some((b) => b.reason === 'CROSS_ORIGIN_FILE_UPLOAD'));
  // Multipart without files and JSON bodies are replayable: unchanged manual path (route.fetch + per-hop checks).
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://careers.employer.test/jobs/1/step-1',
    headers: { 'content-type': MULTIPART }, body: fieldsOnly })), ['fetch', 'fulfill']);
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://careers.employer.test/jobs/1/step-1',
    headers: { 'content-type': 'application/json' }, body: Buffer.from('{"a":1}') })), ['fetch', 'fulfill']);
  // The destination policy still runs first: a file upload to a private address is refused before anything else.
  assert.deepEqual(await g.run(fakeRequest({ url: 'http://169.254.169.254/latest/meta-data/',
    headers: { 'content-type': MULTIPART }, body: withFile })), ['abort:blockedbyclient']);
});

// ── real hardened Chromium: bytes arrive intact ─────────────────────────────────────────────────

async function uploadSite() {
  const received = [];
  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = Buffer.concat(chunks);
    if (req.method === 'POST' && (req.url === '/upload' || req.url === '/form-upload')) {
      const form = await new Request('http://local/upload', { method: 'POST', headers: req.headers, body }).formData();
      for (const [field, value] of form.entries()) {
        if (typeof value !== 'string') received.push({ via: req.url, field, name: value.name, bytes: Buffer.from(await value.arrayBuffer()) });
      }
      res.writeHead(req.url === '/form-upload' ? 200 : 200, { 'Content-Type': 'text/html' });
      res.end('<html><body>received</body></html>');
      return;
    }
    res.writeHead(200, { 'Content-Type': 'text/html' });
    res.end(`<!doctype html><html><body>
      <form id="native" method="post" action="/form-upload" enctype="multipart/form-data">
        <label for="cv">Resume / CV</label><input id="cv" name="cv" type="file" />
        <label for="cl">Cover Letter</label><input id="cl" name="coverLetter" type="file" />
        <button id="send" type="submit">Send</button>
      </form></body></html>`);
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const { port } = server.address();
  return { origin: `http://127.0.0.1:${port}`, port, received, close: () => new Promise((r) => server.close(r)) };
}

function tempFiles() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'upload-fidelity-'));
  // Bytes that would not survive any text round trip.
  const cv = Buffer.concat([Buffer.from('%PDF-1.4\n'), crypto.randomBytes(4096), Buffer.from('\n%%EOF\n')]);
  const cl = Buffer.concat([Buffer.from('%PDF-1.7\n'), crypto.randomBytes(3000), Buffer.from([0, 255, 0, 254]), Buffer.from('\n%%EOF\n')]);
  const cvPath = path.join(dir, 'cv-1.pdf');
  const clPath = path.join(dir, 'cover-letter-1.pdf');
  fs.writeFileSync(cvPath, cv);
  fs.writeFileSync(clPath, cl);
  return { dir, cv, cl, cvPath, clPath };
}

test('through the hardened browser and guard, fetch and native-form uploads deliver every byte', async () => {
  const site = await uploadSite();
  const files = tempFiles();
  const opened = await openHardenedBrowser({ chromiumImpl: chromium, headless: true,
    egressPolicy: { allowLocalTestHosts: true, localTestPorts: [site.port] } });
  try {
    await installUniversalNavigationGuard(opened.context, `${site.origin}/apply`, { allowLocalTestHosts: true });
    const page = await opened.context.newPage();
    await page.goto(`${site.origin}/apply`);
    await page.setInputFiles('#cv', files.cvPath);
    await page.setInputFiles('#cl', files.clPath);
    // 1. A script upload (FormData over fetch), the pattern multi-step career sites use.
    const status = await page.evaluate(async () => {
      const fd = new FormData();
      fd.append('cv', document.getElementById('cv').files[0]);
      fd.append('coverLetter', document.getElementById('cl').files[0]);
      return (await fetch('/upload', { method: 'POST', body: fd })).status;
    });
    assert.equal(status, 200);
    // 2. A native multipart form submission (document navigation).
    await Promise.all([page.waitForURL(/form-upload/), page.click('#send')]);

    for (const via of ['/upload', '/form-upload']) {
      const parts = Object.fromEntries(site.received.filter((r) => r.via === via).map((r) => [r.field, r]));
      assert.ok(parts.cv && parts.coverLetter, `both files arrived via ${via}`);
      assert.equal(sha(parts.cv.bytes), sha(files.cv), `${via}: CV bytes identical`);
      assert.equal(sha(parts.coverLetter.bytes), sha(files.cl), `${via}: cover-letter bytes identical`);
      assert.equal(parts.coverLetter.name, 'cover-letter-1.pdf');
    }
  } finally {
    await opened.context.close().catch(() => {});
    await opened.browser.close().catch(() => {});
    await opened.egress.close();
    await site.close();
    fs.rmSync(files.dir, { recursive: true, force: true });
  }
});

test('negative control: replaying intercepted multipart post data through route.fetch loses the file bytes', async () => {
  // Proves the root cause independently of Robin's guard: the bytes are simply not in postDataBuffer().
  const site = await uploadSite();
  const files = tempFiles();
  const browser = await chromium.launch({ headless: true });
  try {
    const context = await browser.newContext();
    await context.route('**/upload', async (route) => {
      const r = route.request();
      const resp = await route.fetch({ method: r.method(), headers: r.headers(), postData: r.postDataBuffer() });
      await route.fulfill({ response: resp });
    });
    const page = await context.newPage();
    await page.goto(`${site.origin}/apply`);
    await page.setInputFiles('#cv', files.cvPath);
    await page.evaluate(async () => {
      const fd = new FormData();
      fd.append('cv', document.getElementById('cv').files[0]);
      return (await fetch('/upload', { method: 'POST', body: fd })).status;
    });
    const cv = site.received.find((r) => r.field === 'cv');
    assert.ok(cv, 'the part itself still arrives');
    assert.notEqual(cv.bytes.length, files.cv.length, 'but its bytes do not: replay cannot be trusted for files');
  } finally {
    await browser.close().catch(() => {});
    await site.close();
    fs.rmSync(files.dir, { recursive: true, force: true });
  }
});
