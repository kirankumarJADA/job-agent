import http from 'node:http';
import crypto from 'node:crypto';
import { pathToFileURL } from 'node:url';

function sha256Hex(buf) {
  return crypto.createHash('sha256').update(buf).digest('hex');
}

function escapeHtml(s) {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

/**
 * Minimal RFC-2046 multipart/form-data parser for local synthetic employer servers.
 * Extracts text fields and binary file parts (with byteLength and SHA-256).
 */
function parseMultipart(contentType, bodyBuf) {
  const m = String(contentType || '').match(/boundary=(?:"([^"]+)"|([^;\s]+))/i);
  const boundary = m ? (m[1] || m[2]) : null;
  if (!boundary || !bodyBuf) return { fields: {}, files: [] };

  const boundaryBuf = Buffer.from(`--${boundary}`, 'latin1');
  const fields = {};
  const files = [];
  let pos = bodyBuf.indexOf(boundaryBuf);
  while (pos !== -1) {
    const nextPos = bodyBuf.indexOf(boundaryBuf, pos + boundaryBuf.length);
    if (nextPos === -1) break;
    let part = bodyBuf.subarray(pos + boundaryBuf.length, nextPos);
    // Strip leading CRLF and trailing CRLF
    if (part.subarray(0, 2).toString('latin1') === '\r\n') part = part.subarray(2);
    if (part.subarray(part.length - 2).toString('latin1') === '\r\n') part = part.subarray(0, part.length - 2);
    const sep = part.indexOf(Buffer.from('\r\n\r\n', 'latin1'));
    if (sep !== -1) {
      const headers = part.subarray(0, sep).toString('utf8');
      const payload = part.subarray(sep + 4);
      const nameMatch = headers.match(/name="([^"]+)"/i);
      const fileMatch = headers.match(/filename="([^"]*)"/i);
      const ctMatch = headers.match(/content-type:\s*([^\r\n]+)/i);
      if (nameMatch) {
        if (fileMatch) {
          if (fileMatch[1]) {
            files.push({
              field: nameMatch[1],
              fileName: fileMatch[1],
              contentType: ctMatch ? ctMatch[1].trim() : 'application/octet-stream',
              size: payload.length,
              sha256: sha256Hex(payload),
            });
          }
        } else {
          fields[nameMatch[1]] = payload.toString('utf8');
        }
      }
    }
    pos = nextPos;
  }
  return { fields, files };
}

async function readBody(req) {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  return Buffer.concat(chunks);
}

function parseCookies(req) {
  const out = {};
  const raw = String(req.headers.cookie || '');
  for (const part of raw.split(';')) {
    const idx = part.indexOf('=');
    if (idx > 0) out[part.slice(0, idx).trim()] = part.slice(idx + 1).trim();
  }
  return out;
}

/**
 * Starts one of 5 structurally distinct synthetic employer applications on 127.0.0.1:0:
 *  1. 'traditional-mpa': Server-rendered HTML <form method="POST"> + 303 PRG across 3 pages (no JS).
 *  2. 'spa-conditional': Client-side hash-router SPA with async "Apply Now" mount & conditional required fields.
 *     options.revealDelayMs (default 35) delays the form's mount after "Apply Now"; options.routeRenderDelayMs
 *     (default 0) renders each route (form steps and confirmation) that long after its hashchange, so the address
 *     changes before the page does.
 *  3. 'react-custom-controls': Custom ARIA radiogroup, checkbox, body-portal combobox, and async typeahead.
 *  4. 'upload-validation-portal': Same-origin iframe + hidden dropzone + cover-letter-first + 422 validation.
 *  5. 'session-stateful-workflow': HttpOnly cookie-backed multi-step workflow with expireSessions() & idempotency.
 */
export async function startDistinctEmployerPattern(pattern, options = {}) {
  const state = {
    submissions: [],
    uploads: [],
    rejectedValidationCount: 0,
    rejectedDuplicates: 0,
    sessionResets: 0,
    sessions: new Map(),
    rejectFirstValidation: Boolean(options.rejectFirstValidation),
  };

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url, `http://${req.headers.host || '127.0.0.1'}`);
    const sendHtml = (status, html, extraHeaders = {}) => {
      res.writeHead(status, { 'Content-Type': 'text/html; charset=utf-8', ...extraHeaders });
      res.end(html);
    };
    const sendJson = (status, obj, extraHeaders = {}) => {
      res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', ...extraHeaders });
      res.end(JSON.stringify(obj));
    };

    const getOrCreateSession = (cookieName = 'emp_sid') => {
      const cookies = parseCookies(req);
      const existing = cookies[cookieName];
      if (existing && state.sessions.has(existing)) {
        return { sid: existing, data: state.sessions.get(existing), isNew: false };
      }
      const sid = crypto.randomBytes(8).toString('hex');
      const data = { step1: null, step2: null, submitted: false };
      state.sessions.set(sid, data);
      return { sid, data, isNew: true };
    };

    try {
      // =========================================================================
      // 1. TRADITIONAL SERVER-RENDERED MULTI-PAGE HTML FORM (PRG 303, NO JS)
      // =========================================================================
      if (pattern === 'traditional-mpa') {
        const s = getOrCreateSession('mpa_sid');
        const setCookie = `mpa_sid=${s.sid}; Path=/; HttpOnly; SameSite=Lax`;

        if (req.method === 'GET' && url.pathname === '/mpa/apply/step-1') {
          return sendHtml(200, `<!doctype html><html><body>
            <h1>Traditional Careers Portal — Step 1 of 2</h1>
            <form method="POST" action="/mpa/apply/step-1" enctype="multipart/form-data">
              <div><label for="f_fn">First Name*</label><input id="f_fn" name="first_name" type="text" required /></div>
              <div><label for="f_ln">Last Name*</label><input id="f_ln" name="last_name" type="text" required /></div>
              <div><label for="f_em">Email Address*</label><input id="f_em" name="email" type="email" required /></div>
              <div><label for="f_ph">Phone Number</label><input id="f_ph" name="phone" type="tel" /></div>
              <div><label for="f_li">LinkedIn URL</label><input id="f_li" name="linkedin" type="url" /></div>
              <div>
                <label for="f_loc">Preferred Office Location*</label>
                <select id="f_loc" name="office_location" required>
                  <option disabled selected>Choose one...</option>
                  <option value="London, UK">London, UK</option>
                  <option value="Manchester, UK">Manchester, UK</option>
                </select>
              </div>
              <fieldset>
                <legend>Are you legally authorized to work in the United Kingdom?*</legend>
                <label><input type="radio" name="work_auth" value="Yes" required /> Yes</label>
                <label><input type="radio" name="work_auth" value="No" required /> No</label>
              </fieldset>
              <div><label for="f_cv">Resume / CV (PDF)*</label><input id="f_cv" name="resume_file" type="file" accept=".pdf" required /></div>
              <div><label for="f_cl">Cover Letter</label><input id="f_cl" name="cover_letter_file" type="file" accept=".txt,.pdf" /></div>
              <button type="submit">Continue</button>
            </form>
          </body></html>`, { 'Set-Cookie': setCookie });
        }

        if (req.method === 'POST' && url.pathname === '/mpa/apply/step-1') {
          const body = await readBody(req);
          const { fields, files } = parseMultipart(req.headers['content-type'], body);
          if (!fields.first_name || !fields.email || !fields.work_auth || !files.some((f) => f.field === 'resume_file')) {
            return sendHtml(200, `<!doctype html><html><body>
              <div role="alert" class="error-summary">Please complete all required step 1 fields and attach your CV.</div>
              <form method="POST" action="/mpa/apply/step-1" enctype="multipart/form-data">
                <label for="f_fn">First Name*</label><input id="f_fn" name="first_name" type="text" value="${escapeHtml(fields.first_name || '')}" required />
                <button type="submit">Continue</button>
              </form>
            </body></html>`, { 'Set-Cookie': setCookie });
          }
          s.data.step1 = { fields, files };
          state.uploads.push(...files);
          res.writeHead(303, { Location: '/mpa/apply/step-2', 'Set-Cookie': setCookie });
          return res.end();
        }

        if (req.method === 'GET' && url.pathname === '/mpa/apply/step-2') {
          if (!s.data.step1) {
            res.writeHead(303, { Location: '/mpa/apply/step-1', 'Set-Cookie': setCookie });
            return res.end();
          }
          return sendHtml(200, `<!doctype html><html><body>
            <h1>Traditional Careers Portal — Step 2 of 2</h1>
            <form method="POST" action="/mpa/apply/submit">
              <div><label for="f_np">What is your current notice period?*</label><input id="f_np" name="notice_period" type="text" required /></div>
              <div><label><input type="checkbox" name="relocate_ok" value="yes" /> Open to hybrid attendance</label></div>
              <button type="submit">Submit Application</button>
            </form>
          </body></html>`, { 'Set-Cookie': setCookie });
        }

        if (req.method === 'POST' && url.pathname === '/mpa/apply/submit') {
          const body = await readBody(req);
          const params = new URLSearchParams(body.toString('utf8'));
          const notice = params.get('notice_period') || '';
          if (!notice.trim()) {
            state.rejectedValidationCount += 1;
            return sendHtml(200, `<!doctype html><html><body>
              <div role="alert" class="error-summary">Notice period is required before submitting.</div>
              <form method="POST" action="/mpa/apply/submit">
                <label for="f_np">What is your current notice period?*</label><input id="f_np" name="notice_period" type="text" required />
                <button type="submit">Submit Application</button>
              </form>
            </body></html>`, { 'Set-Cookie': setCookie });
          }
          const ref = `MPA-2026-${state.submissions.length + 1}`;
          s.data.submitted = true;
          state.submissions.push({
            pattern,
            reference: ref,
            fields: { ...s.data.step1.fields, notice_period: notice, relocate_ok: params.get('relocate_ok') || 'no' },
            files: s.data.step1.files,
          });
          res.writeHead(303, { Location: `/mpa/apply/confirmation?ref=${ref}`, 'Set-Cookie': setCookie });
          return res.end();
        }

        if (req.method === 'GET' && url.pathname === '/mpa/apply/confirmation') {
          const ref = url.searchParams.get('ref') || 'MPA-2026-1';
          return sendHtml(200, `<!doctype html><html><body>
            <main id="confirmation" class="confirmation" data-confirmation="true" data-confirmation-id="${escapeHtml(ref)}">
              <h1>Application Submitted</h1>
              <p>Thank you for applying. Your application reference is <strong>${escapeHtml(ref)}</strong>.</p>
            </main>
          </body></html>`);
        }
      }

      // =========================================================================
      // 2. HASH-ROUTER SPA WITH ASYNC MOUNT & CONDITIONAL QUESTIONS
      // =========================================================================
      if (pattern === 'spa-conditional') {
        if (req.method === 'GET' && url.pathname === '/spa/careers') {
          const revealDelayMs = Number(options.revealDelayMs ?? 35);
          const routeRenderDelayMs = Number(options.routeRenderDelayMs ?? 0);
          const onHashChange = routeRenderDelayMs > 0 ? `() => setTimeout(render, ${routeRenderDelayMs})` : 'render';
          return sendHtml(200, `<!doctype html><html><body>
            <div id="app">Loading...</div>
            <script>
              const state = { step1: {}, step2: {}, cvFile: null, ref: null };
              const root = document.getElementById('app');
              // Input on the step still on screen after the address has moved to the next route acts on fields
              // about to be replaced; such stale input is counted and sent with the submission.
              let shownRoute = null;
              let staleInteractions = 0;
              const countStale = () => { if ((location.hash || '#/intro') !== shownRoute) staleInteractions += 1; };
              root.addEventListener('input', countStale, true);
              root.addEventListener('change', countStale, true);

              function render() {
                const hash = location.hash || '#/intro';
                shownRoute = hash;
                if (hash === '#/intro') {
                  root.innerHTML = '<main><h1>Platform Engineer</h1><p>Join our distributed systems team.</p><button id="apply-now" type="button">Apply Now</button></main>';
                  document.getElementById('apply-now').addEventListener('click', () => {
                    root.innerHTML = '<p>Opening application...</p>';
                    setTimeout(() => { location.hash = '#/step-1'; }, ${revealDelayMs});
                  });
                  return;
                }
                if (hash === '#/step-1') {
                  root.innerHTML = \`
                    <div class="step-indicator" data-step="1">Step 1 of 2</div>
                    <form id="spa-s1">
                      <div><label for="s_name">Full Name*</label><input id="s_name" name="fullName" type="text" required value="\${state.step1.fullName || ''}" /></div>
                      <div><label for="s_email">Email*</label><input id="s_email" name="email" type="email" required value="\${state.step1.email || ''}" /></div>
                      <div><label for="s_loc">Location*</label><input id="s_loc" name="location" type="text" required value="\${state.step1.location || ''}" /></div>
                      <div>
                        <label for="s_spon">Will you require visa sponsorship?*</label>
                        <select id="s_spon" name="sponsorship" required>
                          <option value="">Select...</option>
                          <option value="Yes">Yes</option>
                          <option value="No">No</option>
                        </select>
                      </div>
                      <div id="conditional-slot"></div>
                      <button type="button" id="spa-next">Continue</button>
                    </form>\`;
                  const spon = document.getElementById('s_spon');
                  if (state.step1.sponsorship) spon.value = state.step1.sponsorship;
                  const mountConditional = () => {
                    const slot = document.getElementById('conditional-slot');
                    if (spon.value === 'Yes') {
                      slot.innerHTML = '<div class="field"><label for="s_visa">Current immigration or visa status?*</label><input id="s_visa" name="visaStatus" type="text" required /></div>';
                      if (state.step1.visaStatus) document.getElementById('s_visa').value = state.step1.visaStatus;
                    } else {
                      slot.innerHTML = '';
                    }
                  };
                  spon.addEventListener('change', mountConditional);
                  mountConditional();
                  document.getElementById('spa-next').addEventListener('click', () => {
                    state.step1.fullName = document.getElementById('s_name').value;
                    state.step1.email = document.getElementById('s_email').value;
                    state.step1.location = document.getElementById('s_loc').value;
                    state.step1.sponsorship = spon.value;
                    const visaEl = document.getElementById('s_visa');
                    state.step1.visaStatus = visaEl ? visaEl.value : '';
                    location.hash = '#/step-2';
                  });
                  return;
                }
                if (hash === '#/step-2') {
                  root.innerHTML = \`
                    <div class="step-indicator" data-step="2">Step 2 of 2</div>
                    <div id="spa-err" role="alert"></div>
                    <form id="spa-s2">
                      <div><label for="s_date">Earliest available start date*</label><input id="s_date" name="startDate" type="date" required value="\${state.step2.startDate || ''}" /></div>
                      <div><label for="s_port">Portfolio URL</label><input id="s_port" name="portfolio" type="url" value="\${state.step2.portfolio || ''}" /></div>
                      <div><label for="s_cv">Resume / CV (PDF)*</label><input id="s_cv" name="cv" type="file" accept=".pdf" required /></div>
                      <button type="submit" id="spa-submit">Submit Application</button>
                    </form>\`;
                  document.getElementById('spa-s2').addEventListener('submit', async (e) => {
                    e.preventDefault();
                    const fd = new FormData();
                    fd.append('fullName', state.step1.fullName || '');
                    fd.append('email', state.step1.email || '');
                    fd.append('location', state.step1.location || '');
                    fd.append('sponsorship', state.step1.sponsorship || '');
                    fd.append('visaStatus', state.step1.visaStatus || '');
                    fd.append('startDate', document.getElementById('s_date').value);
                    fd.append('portfolio', document.getElementById('s_port').value);
                    fd.append('staleInteractions', String(staleInteractions));
                    const file = document.getElementById('s_cv').files[0];
                    if (file) fd.append('cv', file);
                    const r = await fetch('/spa/api/submit', { method: 'POST', body: fd });
                    const data = await r.json();
                    if (!r.ok || data.ok === false) {
                      document.getElementById('spa-err').textContent = data.error || 'Submission failed';
                      return;
                    }
                    state.ref = data.reference;
                    location.hash = '#/done';
                  });
                  return;
                }
                if (hash === '#/done') {
                  root.innerHTML = \`<section id="confirmation" class="confirmation" data-confirmation="true" data-confirmation-id="\${state.ref}">
                    <h1>Application Submitted</h1>
                    <p>Thank you for applying. Reference: <strong>\${state.ref}</strong></p>
                  </section>\`;
                }
              }
              window.addEventListener('hashchange', ${onHashChange});
              render();
            </script>
          </body></html>`);
        }

        if (req.method === 'POST' && url.pathname === '/spa/api/submit') {
          const body = await readBody(req);
          const { fields, files } = parseMultipart(req.headers['content-type'], body);
          if (!fields.startDate || !files.some((f) => f.field === 'cv')) {
            state.rejectedValidationCount += 1;
            return sendJson(422, { ok: false, error: 'Start date and CV are required' });
          }
          const ref = `SPA-2026-${state.submissions.length + 1}`;
          state.uploads.push(...files);
          state.submissions.push({ pattern, reference: ref, fields, files });
          return sendJson(201, { ok: true, reference: ref });
        }
      }

      // =========================================================================
      // 3. REACT-STYLE CUSTOM ARIA WIDGETS (RADIOGROUP, CHECKBOX, COMBOBOX, TYPEAHEAD)
      // =========================================================================
      if (pattern === 'react-custom-controls') {
        if (req.method === 'GET' && url.pathname === '/react/apply') {
          return sendHtml(200, `<!doctype html><html><body>
            <div id="react-root"></div>
            <script>
              const model = {
                firstName: '', lastName: '', email: '',
                workAuth: '', arrangement: '', language: '', confirmContact: false,
                submittedRef: null,
              };
              const ARRANGEMENTS = ['Hybrid', 'Remote', 'On-site'];
              const LANGUAGES = ['Java', 'JavaScript', 'Python', 'TypeScript'];

              function renderApp() {
                const root = document.getElementById('react-root');
                if (model.submittedRef) {
                  root.innerHTML = \`<main id="confirmation" class="confirmation" data-confirmation="true" data-confirmation-id="\${model.submittedRef}">
                    <h1>Application Submitted</h1>
                    <p>Confirmation ID: <strong>\${model.submittedRef}</strong></p>
                  </main>\`;
                  return;
                }
                root.innerHTML = \`
                  <form id="react-form">
                    <div id="react-err" role="alert"></div>
                    <div><label for="r_fn">First Name*</label><input id="r_fn" name="first_name" type="text" required value="\${model.firstName}" /></div>
                    <div><label for="r_ln">Last Name*</label><input id="r_ln" name="last_name" type="text" required value="\${model.lastName}" /></div>
                    <div><label for="r_em">Email*</label><input id="r_em" name="email" type="email" required value="\${model.email}" /></div>

                    <div>
                      <span id="rg-auth-label">Are you legally authorized to work in the United Kingdom?*</span>
                      <div role="radiogroup" aria-labelledby="rg-auth-label" aria-required="true">
                        <button type="button" role="radio" aria-checked="\${model.workAuth === 'Yes'}" data-value="Yes">Yes</button>
                        <button type="button" role="radio" aria-checked="\${model.workAuth === 'No'}" data-value="No">No</button>
                      </div>
                    </div>

                    <div>
                      <label id="cb-arr-label" for="cb-arr">Preferred work arrangement*</label>
                      <button id="cb-arr" type="button" role="combobox" aria-labelledby="cb-arr-label" aria-expanded="false" aria-required="true" data-value="\${model.arrangement}">\${model.arrangement || 'Select arrangement...'}</button>
                    </div>

                    <div>
                      <label for="ta-lang">Primary programming language*</label>
                      <input id="ta-lang" type="text" role="combobox" aria-autocomplete="list" aria-controls="ta-lang-list" aria-required="true" value="\${model.language}" />
                      <ul id="ta-lang-list" role="listbox" style="display:none"></ul>
                    </div>

                    <div>
                      <button id="chk-contact" type="button" role="checkbox" aria-checked="\${model.confirmContact}" aria-label="Confirm contact accuracy">Confirm contact accuracy</button>
                    </div>

                    <div><label for="r_cv">Resume / CV (PDF)*</label><input id="r_cv" name="cv" type="file" accept=".pdf" required /></div>
                    <button type="submit" id="react-submit">Submit Application</button>
                  </form>\`;

                document.getElementById('r_fn').addEventListener('input', (e) => { model.firstName = e.target.value; });
                document.getElementById('r_ln').addEventListener('input', (e) => { model.lastName = e.target.value; });
                document.getElementById('r_em').addEventListener('input', (e) => { model.email = e.target.value; });

                document.querySelectorAll('[role="radio"]').forEach((btn) => {
                  btn.addEventListener('click', () => {
                    model.workAuth = btn.getAttribute('data-value');
                    document.querySelectorAll('[role="radio"]').forEach((b) => {
                      b.setAttribute('aria-checked', String(b === btn));
                    });
                  });
                });

                const cbArr = document.getElementById('cb-arr');
                cbArr.addEventListener('click', () => {
                  const existing = document.getElementById('portal-arr-listbox');
                  if (existing) { existing.remove(); cbArr.setAttribute('aria-expanded', 'false'); return; }
                  const lb = document.createElement('ul');
                  lb.id = 'portal-arr-listbox';
                  lb.setAttribute('role', 'listbox');
                  ARRANGEMENTS.forEach((opt) => {
                    const li = document.createElement('li');
                    li.setAttribute('role', 'option');
                    li.setAttribute('data-value', opt);
                    li.textContent = opt;
                    li.addEventListener('click', () => {
                      model.arrangement = opt;
                      cbArr.setAttribute('data-value', opt);
                      cbArr.textContent = opt;
                      cbArr.setAttribute('aria-expanded', 'false');
                      lb.remove();
                    });
                    lb.appendChild(li);
                  });
                  document.body.appendChild(lb);
                  cbArr.setAttribute('aria-expanded', 'true');
                });

                const ta = document.getElementById('ta-lang');
                const taList = document.getElementById('ta-lang-list');
                ta.addEventListener('input', () => {
                  const q = ta.value.trim().toLowerCase();
                  setTimeout(() => {
                    const matches = LANGUAGES.filter((l) => l.toLowerCase().includes(q));
                    taList.innerHTML = '';
                    matches.forEach((m) => {
                      const li = document.createElement('li');
                      li.setAttribute('role', 'option');
                      li.textContent = m;
                      li.addEventListener('click', (ev) => {
                        ev.preventDefault();
                        model.language = m;
                        ta.value = m;
                        taList.style.display = 'none';
                      });
                      taList.appendChild(li);
                    });
                    taList.style.display = matches.length ? 'block' : 'none';
                  }, 35);
                });

                const chk = document.getElementById('chk-contact');
                chk.addEventListener('click', () => {
                  model.confirmContact = !model.confirmContact;
                  chk.setAttribute('aria-checked', String(model.confirmContact));
                });

                document.getElementById('react-form').addEventListener('submit', async (e) => {
                  e.preventDefault();
                  const fd = new FormData();
                  fd.append('firstName', model.firstName);
                  fd.append('lastName', model.lastName);
                  fd.append('email', model.email);
                  fd.append('workAuth', model.workAuth);
                  fd.append('arrangement', model.arrangement);
                  fd.append('language', model.language);
                  fd.append('confirmContact', String(model.confirmContact));
                  const file = document.getElementById('r_cv').files[0];
                  if (file) fd.append('cv', file);
                  const res = await fetch('/react/api/submit', { method: 'POST', body: fd });
                  const data = await res.json();
                  if (!res.ok) {
                    document.getElementById('react-err').textContent = data.error || 'Invalid submission';
                    return;
                  }
                  model.submittedRef = data.reference;
                  renderApp();
                });
              }
              renderApp();
            </script>
          </body></html>`);
        }

        if (req.method === 'POST' && url.pathname === '/react/api/submit') {
          const body = await readBody(req);
          const { fields, files } = parseMultipart(req.headers['content-type'], body);
          if (!fields.workAuth || !fields.arrangement || !fields.language || !files.some((f) => f.field === 'cv')) {
            state.rejectedValidationCount += 1;
            return sendJson(422, { ok: false, error: 'All custom controls and CV are required' });
          }
          const ref = `RCT-2026-${state.submissions.length + 1}`;
          state.uploads.push(...files);
          state.submissions.push({ pattern, reference: ref, fields, files });
          return sendJson(200, { ok: true, reference: ref });
        }
      }

      // =========================================================================
      // 4. SAME-ORIGIN IFRAME + DROPZONE + COVER-LETTER-FIRST + 422 VALIDATION
      // =========================================================================
      if (pattern === 'upload-validation-portal') {
        if (req.method === 'GET' && url.pathname === '/portal/apply') {
          return sendHtml(200, `<!doctype html><html><body>
            <h1>Embedded Portal Application</h1>
            <iframe id="apply-frame" src="/portal/embed/form" width="800" height="700"></iframe>
          </body></html>`);
        }

        if (req.method === 'GET' && url.pathname === '/portal/embed/form') {
          return sendHtml(200, `<!doctype html><html><body>
            <form id="portal-form">
              <div><label for="p_fn">First Name*</label><input id="p_fn" name="firstName" type="text" required /></div>
              <div><label for="p_ln">Last Name*</label><input id="p_ln" name="lastName" type="text" required /></div>
              <div><label for="p_em">Email*</label><input id="p_em" name="email" type="email" required /></div>
              <div>
                <label for="p_np">Notice Period*</label>
                <input id="p_np" name="noticePeriod" type="text" required />
                <div id="p-np-err" class="field-error" style="display:none"></div>
              </div>
              <div class="dropzone" data-dropzone="cover">
                <label for="p_cl" data-upload-trigger="cover">Upload Cover Letter (.txt/.pdf)*</label>
                <input id="p_cl" name="coverLetter" type="file" accept=".txt,.pdf" style="display:none" required />
              </div>
              <div class="dropzone" data-dropzone="cv">
                <label for="p_cv" data-upload-trigger="cv">Upload Resume / CV (.pdf)*</label>
                <input id="p_cv" name="cv" type="file" accept=".pdf" style="display:none" required />
              </div>
              <button type="submit" id="portal-submit">Submit Application</button>
            </form>
            <script>
              document.getElementById('portal-form').addEventListener('submit', async (e) => {
                e.preventDefault();
                const npEl = document.getElementById('p_np');
                const errEl = document.getElementById('p-np-err');
                npEl.removeAttribute('aria-invalid');
                npEl.removeAttribute('aria-errormessage');
                errEl.style.display = 'none';

                const fd = new FormData();
                fd.append('firstName', document.getElementById('p_fn').value);
                fd.append('lastName', document.getElementById('p_ln').value);
                fd.append('email', document.getElementById('p_em').value);
                fd.append('noticePeriod', npEl.value);
                const cl = document.getElementById('p_cl').files[0];
                const cv = document.getElementById('p_cv').files[0];
                if (cl) fd.append('coverLetter', cl);
                if (cv) fd.append('cv', cv);

                const res = await fetch('/portal/api/submit', { method: 'POST', body: fd });
                const data = await res.json();
                if (!res.ok) {
                  npEl.setAttribute('aria-invalid', 'true');
                  npEl.setAttribute('aria-errormessage', 'p-np-err');
                  errEl.textContent = data.error || 'Validation error';
                  errEl.style.display = 'block';
                  return;
                }
                document.body.innerHTML = \`<main id="confirmation" class="confirmation" data-confirmation="true" data-confirmation-id="\${data.reference}">
                  <h1>Application Submitted</h1>
                  <p>Thank you! Reference: <strong>\${data.reference}</strong></p>
                </main>\`;
              });
            </script>
          </body></html>`);
        }

        if (req.method === 'POST' && url.pathname === '/portal/api/submit') {
          const body = await readBody(req);
          const { fields, files } = parseMultipart(req.headers['content-type'], body);
          if (state.rejectFirstValidation) {
            state.rejectFirstValidation = false;
            state.rejectedValidationCount += 1;
            return sendJson(422, { ok: false, error: 'Notice period must be confirmed cleanly (server validation)' });
          }
          if (!fields.noticePeriod || !files.some((f) => f.field === 'cv') || !files.some((f) => f.field === 'coverLetter')) {
            state.rejectedValidationCount += 1;
            return sendJson(422, { ok: false, error: 'Notice period, CV, and Cover Letter are required' });
          }
          const ref = `PRT-2026-${state.submissions.length + 1}`;
          state.uploads.push(...files);
          state.submissions.push({ pattern, reference: ref, fields, files });
          return sendJson(200, { ok: true, reference: ref });
        }
      }

      // =========================================================================
      // 5. SESSION-STATEFUL MULTI-STEP WORKFLOW (COOKIE EXPIRY + IDEMPOTENCY)
      // =========================================================================
      if (pattern === 'session-stateful-workflow') {
        const cookies = parseCookies(req);
        const existingSid = cookies.wf_sid;
        const validSession = existingSid && state.sessions.has(existingSid)
          ? { sid: existingSid, data: state.sessions.get(existingSid) }
          : null;

        if (req.method === 'GET' && url.pathname === '/wf/start') {
          const s = validSession || getOrCreateSession('wf_sid');
          return sendHtml(200, `<!doctype html><html><body>
            <div class="step-indicator" data-step="1">Step 1 of 2</div>
            <form id="wf-s1">
              <div><label for="w_fn">First Name*</label><input id="w_fn" name="firstName" type="text" required /></div>
              <div><label for="w_ln">Last Name*</label><input id="w_ln" name="lastName" type="text" required /></div>
              <div><label for="w_em">Email*</label><input id="w_em" name="email" type="email" required /></div>
              <div><label for="w_cv">Resume / CV (PDF)*</label><input id="w_cv" name="cv" type="file" accept=".pdf" required /></div>
              <button type="submit">Continue</button>
            </form>
            <script>
              document.getElementById('wf-s1').addEventListener('submit', async (e) => {
                e.preventDefault();
                const fd = new FormData();
                fd.append('firstName', document.getElementById('w_fn').value);
                fd.append('lastName', document.getElementById('w_ln').value);
                fd.append('email', document.getElementById('w_em').value);
                const cv = document.getElementById('w_cv').files[0];
                if (cv) fd.append('cv', cv);
                const r = await fetch('/wf/api/step-1', { method: 'POST', body: fd });
                if (r.ok) location.assign('/wf/step-2');
              });
            </script>
          </body></html>`, { 'Set-Cookie': `wf_sid=${s.sid}; Path=/; HttpOnly; SameSite=Lax` });
        }

        if (req.method === 'POST' && url.pathname === '/wf/api/step-1') {
          if (!validSession) return sendJson(401, { error: 'Session expired' });
          const body = await readBody(req);
          const { fields, files } = parseMultipart(req.headers['content-type'], body);
          validSession.data.step1 = { fields, files };
          return sendJson(200, { ok: true });
        }

        if (req.method === 'GET' && url.pathname === '/wf/step-2') {
          if (!validSession || !validSession.data.step1) {
            state.sessionResets += 1;
            res.writeHead(302, { Location: '/wf/start' });
            return res.end();
          }
          return sendHtml(200, `<!doctype html><html><body>
            <div class="step-indicator" data-step="2">Step 2 of 2</div>
            <div id="wf-err" role="alert"></div>
            <form id="wf-s2">
              <div><label for="w_np">What is your current notice period?*</label><input id="w_np" name="noticePeriod" type="text" required /></div>
              <button type="submit">Submit Application</button>
            </form>
            <script>
              document.getElementById('wf-s2').addEventListener('submit', async (e) => {
                e.preventDefault();
                const r = await fetch('/wf/api/submit', {
                  method: 'POST',
                  headers: { 'Content-Type': 'application/json' },
                  body: JSON.stringify({ noticePeriod: document.getElementById('w_np').value }),
                });
                const d = await r.json();
                if (!r.ok) {
                  document.getElementById('wf-err').textContent = d.error || 'Error';
                  return;
                }
                document.body.innerHTML = \`<main id="confirmation" class="confirmation" data-confirmation="true" data-confirmation-id="\${d.reference}">
                  <h1>Application Submitted</h1>
                  <p>Confirmation: <strong>\${d.reference}</strong></p>
                </main>\`;
              });
            </script>
          </body></html>`);
        }

        if (req.method === 'POST' && url.pathname === '/wf/api/submit') {
          if (!validSession || !validSession.data.step1) {
            return sendJson(401, { ok: false, error: 'Session expired' });
          }
          if (state.submissions.length >= 1) {
            state.rejectedDuplicates += 1;
            return sendJson(409, { ok: false, error: 'Duplicate submission rejected' });
          }
          const body = JSON.parse((await readBody(req)).toString('utf8') || '{}');
          const ref = `WF-2026-${state.submissions.length + 1}`;
          state.uploads.push(...validSession.data.step1.files);
          state.submissions.push({
            pattern,
            reference: ref,
            fields: { ...validSession.data.step1.fields, noticePeriod: body.noticePeriod },
            files: validSession.data.step1.files,
          });
          return sendJson(200, { ok: true, reference: ref });
        }
      }

      if (pattern === 'rich-text-contenteditable') {
        if (req.method === 'GET' && url.pathname === '/rich/apply') {
          return sendHtml(200, `<!doctype html><html><body>
            <form id="rich-form">
              <div><label for="rt_fn">First Name*</label><input id="rt_fn" name="firstName" type="text" required /></div>
              <div><label for="rt_ln">Last Name*</label><input id="rt_ln" name="lastName" type="text" required /></div>
              <div><label for="rt_em">Email*</label><input id="rt_em" name="email" type="email" required /></div>
              <div>
                <span id="rt-why-label">Why do you want to work at Acme?*</span>
                <div id="rt_why" role="textbox" contenteditable="true" aria-labelledby="rt-why-label" aria-required="true" style="min-height:48px;border:1px solid #999;"></div>
              </div>
              <div><label for="rt_cv">Resume / CV (PDF)*</label><input id="rt_cv" name="cv" type="file" accept=".pdf" required /></div>
              <button type="submit" id="rich-submit">Submit Application</button>
            </form>
            <script>
              document.getElementById('rich-form').addEventListener('submit', async (e) => {
                e.preventDefault();
                const fd = new FormData();
                fd.append('firstName', document.getElementById('rt_fn').value);
                fd.append('lastName', document.getElementById('rt_ln').value);
                fd.append('email', document.getElementById('rt_em').value);
                fd.append('whyAcme', document.getElementById('rt_why').innerText.trim());
                const cv = document.getElementById('rt_cv').files[0];
                if (cv) fd.append('cv', cv);
                const res = await fetch('/rich/api/submit', { method: 'POST', body: fd });
                const data = await res.json();
                if (!res.ok) return;
                document.body.innerHTML = \`<main id="confirmation" class="confirmation" data-confirmation="true" data-confirmation-id="\${data.reference}">
                  <h1>Application Submitted</h1>
                  <p>Confirmation: <strong>\${data.reference}</strong></p>
                </main>\`;
              });
            </script>
          </body></html>`);
        }

        if (req.method === 'POST' && url.pathname === '/rich/api/submit') {
          const body = await readBody(req);
          const { fields, files } = parseMultipart(req.headers['content-type'], body);
          if (!fields.whyAcme || !files.some((f) => f.field === 'cv')) {
            state.rejectedValidationCount += 1;
            return sendJson(422, { ok: false, error: 'Motivation and CV are required' });
          }
          const ref = `RCH-2026-${state.submissions.length + 1}`;
          state.uploads.push(...files);
          state.submissions.push({ pattern, reference: ref, fields, files });
          return sendJson(200, { ok: true, reference: ref });
        }
      }

      if (req.method === 'GET' && url.pathname === '/__test/diagnostics') {
        return sendJson(200, {
          pattern,
          acceptedSubmissions: state.submissions.length,
          submissions: state.submissions,
          uploads: state.uploads,
          rejectedValidationCount: state.rejectedValidationCount,
          rejectedDuplicates: state.rejectedDuplicates,
          sessionResets: state.sessionResets,
        });
      }

      if (req.method === 'POST' && url.pathname === '/__test/reset') {
        state.submissions = [];
        state.uploads = [];
        state.rejectedValidationCount = 0;
        state.rejectedDuplicates = 0;
        state.sessionResets = 0;
        state.sessions.clear();
        return sendJson(200, { ok: true });
      }

      res.writeHead(404, { 'Content-Type': 'text/plain' });
      res.end('Not found');
    } catch (err) {
      res.writeHead(500, { 'Content-Type': 'text/plain' });
      res.end(`Server error: ${err?.message || err}`);
    }
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;
  const entryPaths = {
    'traditional-mpa': '/mpa/apply/step-1',
    'spa-conditional': '/spa/careers',
    'react-custom-controls': '/react/apply',
    'upload-validation-portal': '/portal/apply',
    'session-stateful-workflow': '/wf/start',
    'rich-text-contenteditable': '/rich/apply',
  };

  return {
    baseUrl,
    targetUrl: `${baseUrl}${entryPaths[pattern]}`,
    expireSessions: () => state.sessions.clear(),
    diagnostics: () => ({
      pattern,
      acceptedSubmissions: state.submissions.length,
      submissions: state.submissions,
      uploads: state.uploads,
      rejectedValidationCount: state.rejectedValidationCount,
      rejectedDuplicates: state.rejectedDuplicates,
      sessionResets: state.sessionResets,
    }),
    close: () => new Promise((resolve) => server.close(resolve)),
  };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href && process.argv.includes('--serve')) {
  const idx = process.argv.indexOf('--serve');
  const pattern = process.argv[idx + 1];
  const fx = await startDistinctEmployerPattern(pattern);
  process.stdout.write(`READY ${fx.baseUrl}\n`);
  const shutdown = () => fx.close().then(() => process.exit(0));
  process.on('SIGTERM', shutdown);
  process.on('SIGINT', shutdown);
}
