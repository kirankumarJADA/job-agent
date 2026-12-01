import http from 'node:http';
import { createUniversalEmployerApp } from '../../../staging/universal-employer-fixture/src/app.js';

function createMemoryStore() {
  const map = new Map();
  return {
    async get(key) {
      return map.has(key) ? map.get(key) : null;
    },
    async put(key, val) {
      map.set(key, val);
    },
    async deleteAll() {
      map.clear();
    },
  };
}

let config = {
  basePath: '/careers',
  confirmationId: 'CONF-2026-8801',
  captchaMode: 'none',
  securityMode: 'none',
  includeProhibitedDeclaration: false,
  includeUnknownQuestion: true,
  postingClosedHttpStatus: 200,
  postingClosedBanner: false,
  loginWallOnGet: false,
  redirectTarget: null,
  offOriginRedirect: null,
  // Stage 3I Phase 9.1: document-upload proof (all off by default, so earlier scenarios are unchanged).
  includeCoverLetterField: false,
  coverLetterAccept: '.txt,.pdf',
  cvAccept: '.pdf',
  multipartUploads: false,
  coverLetterFieldFirst: false,
  coverLetterRequired: false,
  // Ordinary-employer wording: the work-authorisation options are sentences with non-Yes/No values (off by default).
  verboseWorkAuthOptions: false,
};

let appInstance = null;
let server = null;

function rebuildApp(origin) {
  const baseApp = createUniversalEmployerApp({
    basePath: config.basePath,
    store: createMemoryStore(),
    confirmationId: config.confirmationId,
    captchaMode: config.captchaMode,
    securityMode: config.securityMode,
    redirectTarget: config.redirectTarget,
    includeStartDateShadow: false,
    includePortalCombobox: false,
    includeSalaryQuestion: false,
    includeCoverLetterField: Boolean(config.includeCoverLetterField),
    coverLetterAccept: config.coverLetterAccept,
    cvAccept: config.cvAccept,
    multipartUploads: Boolean(config.multipartUploads),
    coverLetterFieldFirst: Boolean(config.coverLetterFieldFirst),
    coverLetterRequired: Boolean(config.coverLetterRequired),
  });

  appInstance = {
    baseApp,
    origin,
    async handle(request) {
      const url = new URL(request.url);
      if (request.method === 'GET' && url.pathname === baseApp.paths.applyPath) {
        if (config.offOriginRedirect) {
          return new Response(null, {
            status: 302,
            headers: { Location: config.offOriginRedirect, 'Content-Type': 'text/html; charset=utf-8' },
          });
        }
        if (config.postingClosedHttpStatus && config.postingClosedHttpStatus !== 200) {
          return new Response('Job closed', {
            status: config.postingClosedHttpStatus,
            headers: { 'Content-Type': 'text/html; charset=utf-8' },
          });
        }
        if (config.loginWallOnGet) {
          return new Response(
            '<html><body><form id="login"><label>Password</label><input type="password" name="password"/></form></body></html>',
            { status: 200, headers: { 'Content-Type': 'text/html; charset=utf-8' } }
          );
        }
        if (config.postingClosedBanner) {
          return new Response(
            '<html><body><main><h1>This job is no longer accepting applications.</h1></main></body></html>',
            { status: 200, headers: { 'Content-Type': 'text/html; charset=utf-8' } }
          );
        }
      }

      const response = await baseApp.handle(request);
      if (config.verboseWorkAuthOptions && request.method === 'GET' && url.pathname === baseApp.paths.applyPath
          && response.status === 200) {
        const html = (await response.text()).replace(
          /(<select id="f_auth"[^>]*>)[\s\S]*?(<\/select>)/,
          '$1<option value="">Select...</option>'
            + '<option value="authorised">Yes, I am authorised to work in the UK</option>'
            + '<option value="sponsorship">No, I will need sponsorship</option>$2'
        );
        const headers = new Headers(response.headers);
        headers.delete('content-length');
        return new Response(html, { status: response.status, headers });
      }
      if (request.method === 'GET' && url.pathname === baseApp.paths.step2Path && response.status === 200) {
        let html = await response.text();
        if (!config.includeUnknownQuestion) {
          html = html.replace(
            '<input id="f_notice" name="notice_period" type="text" required />',
            '<input id="f_notice" name="notice_period" type="text" value="4 weeks" required />'
          );
        }
        if (config.includeProhibitedDeclaration) {
          html = html.replace(
            '<button type="submit" id="final-submit">',
            `<div class="field"><label><input id="f_decl" name="certify_accuracy" type="checkbox" required /> ` +
              `I certify under penalty of perjury that all statements are true and accurate</label></div>` +
              `<button type="submit" id="final-submit">`
          );
        }
        const headers = new Headers(response.headers);
        headers.delete('content-length');
        return new Response(html, { status: response.status, headers });
      }
      return response;
    },
  };
}

// Stage 3I Phase 9.1: bodies stay binary. Decoding as UTF-8 (as before) would corrupt multipart file bytes.
function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

server = http.createServer(async (req, res) => {
  try {
    const addr = server.address();
    const origin = `http://127.0.0.1:${addr.port}`;
    const url = new URL(req.url, origin);

    if (req.method === 'POST' && url.pathname === '/__test/config') {
      const raw = (await readBody(req)).toString('utf8');
      config = { ...config, ...JSON.parse(raw || '{}') };
      rebuildApp(origin);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true, config }));
      return;
    }

    if (req.method === 'POST' && url.pathname === '/__test/reset') {
      await appInstance.baseApp.reset();
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true }));
      return;
    }

    if (req.method === 'GET' && url.pathname === '/__test/diagnostics') {
      const diag = await appInstance.baseApp.diagnostics();
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify(diag));
      return;
    }

    // Test-only: every file the employer page actually received, with its bytes, plus which uploads each
    // accepted submission's session carried. The Cloudflare staging package exposes none of this.
    if (req.method === 'GET' && url.pathname === '/__test/uploads') {
      const base = appInstance.baseApp;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        uploads: base.uploads.map((u) => ({
          field: u.field, fileName: u.fileName, contentType: u.contentType, size: u.size, sha256: u.sha256,
          sessionId: u.sessionId, base64: Buffer.from(u.bytes).toString('base64'),
        })),
        submissions: base.submissions.map((s) => ({
          reference: s.reference, sessionId: s.sessionId, uploads: s.step1?.uploads ?? [],
          noticePeriod: s.step2?.noticePeriod ?? null,
          workAuth: s.step1?.auth ?? null,
        })),
      }));
      return;
    }

    const body = (req.method !== 'GET' && req.method !== 'HEAD') ? await readBody(req) : undefined;
    const webReq = new Request(url, {
      method: req.method,
      headers: req.headers,
      body: body && body.length > 0 ? body : undefined,
    });
    const webRes = await appInstance.handle(webReq);
    res.writeHead(webRes.status, Object.fromEntries(webRes.headers.entries()));
    res.end(Buffer.from(await webRes.arrayBuffer()));
  } catch (err) {
    res.writeHead(500, { 'Content-Type': 'text/plain' });
    res.end(String(err));
  }
});

server.listen(0, '127.0.0.1', () => {
  const { port } = server.address();
  const origin = `http://127.0.0.1:${port}`;
  rebuildApp(origin);
  process.stdout.write(`READY ${origin}\n`);
});

process.on('SIGTERM', () => server.close(() => process.exit(0)));
process.on('SIGINT', () => server.close(() => process.exit(0)));
