/**
 * Stage 3I Phase 9.2 — upload redirect sentinel.
 *
 * Chromium sends a multipart file upload natively (Phase 9.1: replaying intercepted post data loses the file
 * bytes), and Playwright's route handler is never called for the redirects of a natively sent request. So a
 * 307/308 from the employer's upload endpoint could forward the candidate's documents to another origin, and
 * a 302/303 could move the flow off the employer's site, without the navigation guard ever seeing the hop.
 *
 * The sentinel closes that at the browser level: a dedicated CDP session per page intercepts every response
 * at the Response stage (before Chromium acts on a redirect), so each hop of a body-bearing request's
 * redirect chain is judged before it is followed, including over HTTPS and on reused connections. No request
 * body is ever read, replayed or reconstructed; a refused hop is failed (BlockedByClient), so the next origin
 * receives nothing.
 *
 * Modes:
 *   STRICT_ORIGIN       (UNIVERSAL plans) a body-bearing request may only be redirected within the authorised
 *                       employer origin; any 3xx to another origin is refused.
 *   NO_BODY_FORWARDING  (dedicated ATS plans, which have no navigation guard) a 307/308, which re-sends the
 *                       body, may not change origin. 301/302/303 drop the body, so ATS confirmation redirects
 *                       are unaffected.
 */
export const SentinelMode = Object.freeze({
  STRICT_ORIGIN: 'STRICT_ORIGIN',
  NO_BODY_FORWARDING: 'NO_BODY_FORWARDING',
});

const BODY_PRESERVING_STATUSES = new Set([307, 308]);
const BODYLESS_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);

function headerValue(headers, name) {
  const wanted = name.toLowerCase();
  for (const h of Array.isArray(headers) ? headers : []) {
    if (String(h?.name ?? '').toLowerCase() === wanted) return h.value;
  }
  return null;
}

function originOf(url) {
  try {
    const u = new URL(url);
    return u.protocol === 'http:' || u.protocol === 'https:' ? u.origin : null;
  } catch {
    return null;
  }
}

/**
 * Pure decision for one intercepted response. Returns `{ block: false }` or
 * `{ block: true, reason, next }`. Anything that cannot be established fails closed for body-bearing requests.
 */
export function redirectDecision({ method, hasPostData, requestUrl, status, location, allowedOrigin, mode }) {
  const code = Number(status ?? 0);
  if (!(code >= 300 && code < 400) || !location) return { block: false };
  const bodyBearing = Boolean(hasPostData) || !BODYLESS_METHODS.has(String(method ?? 'GET').toUpperCase());
  if (!bodyBearing) return { block: false };
  let next;
  try {
    next = new URL(String(location), requestUrl);
  } catch {
    return { block: true, reason: 'UPLOAD_REDIRECT_INVALID_LOCATION', next: String(location) };
  }
  const nextOrigin = originOf(next.href);
  if (mode === SentinelMode.STRICT_ORIGIN) {
    if (!allowedOrigin) return { block: true, reason: 'UPLOAD_REDIRECT_ORIGIN_UNKNOWN', next: next.href };
    return nextOrigin === allowedOrigin ? { block: false }
      : { block: true, reason: 'UPLOAD_REDIRECT_CROSS_ORIGIN', next: next.href };
  }
  const currentOrigin = originOf(requestUrl);
  if (!currentOrigin) return { block: true, reason: 'UPLOAD_REDIRECT_ORIGIN_UNKNOWN', next: next.href };
  if (BODY_PRESERVING_STATUSES.has(code) && nextOrigin !== currentOrigin) {
    return { block: true, reason: 'UPLOAD_REDIRECT_BODY_FORWARDING', next: next.href };
  }
  return { block: false };
}

async function attach(page, { allowedOrigin, mode, onBlocked }) {
  const context = typeof page?.context === 'function' ? page.context() : null;
  if (!context || typeof context.newCDPSession !== 'function') throw new Error('UPLOAD_REDIRECT_SENTINEL_UNSUPPORTED');
  const session = await context.newCDPSession(page);
  session.on('Fetch.requestPaused', (event) => {
    void (async () => {
      let decision;
      try {
        decision = redirectDecision({
          method: event?.request?.method,
          hasPostData: event?.request?.hasPostData,
          requestUrl: event?.request?.url,
          status: event?.responseStatusCode,
          location: headerValue(event?.responseHeaders, 'location'),
          allowedOrigin,
          mode,
        });
      } catch {
        decision = { block: true, reason: 'UPLOAD_REDIRECT_UNDECIDABLE', next: '' };
      }
      try {
        if (decision.block) {
          try { onBlocked(decision); } catch { /* diagnostics only */ }
          await session.send('Fetch.failRequest', { requestId: event.requestId, errorReason: 'BlockedByClient' });
        } else {
          await session.send('Fetch.continueRequest', { requestId: event.requestId });
        }
      } catch {
        // The page or session closed while the response was paused; nothing left to forward.
      }
    })();
  });
  await session.send('Fetch.enable', { patterns: [{ urlPattern: '*', requestStage: 'Response' }] });
  return session;
}

/**
 * Installs the sentinel on a BrowserContext (every current and future page) or on a single Page.
 * Returns `{ ready(page) → Promise<boolean>, allowedOrigin, supported }`. `ready` resolves true only once that
 * page's interception is active, so callers can refuse an upload rather than send it unguarded.
 */
export function installUploadRedirectSentinel(target, authorisedUrl, { mode = SentinelMode.STRICT_ORIGIN, onBlocked = () => {} } = {}) {
  const allowedOrigin = originOf(authorisedUrl);
  const states = new WeakMap();
  const ready = (page) => {
    if (!page || typeof page !== 'object') return Promise.resolve(false);
    if (!states.has(page)) {
      states.set(page, attach(page, { allowedOrigin, mode, onBlocked }).then(() => true, () => false));
    }
    return states.get(page);
  };
  const isContext = typeof target?.pages === 'function';
  if (isContext) {
    for (const p of target.pages()) void ready(p);
    if (typeof target.on === 'function') target.on('page', (p) => { void ready(p); });
  } else if (target && typeof target.context === 'function') {
    void ready(target);
  }
  const supported = Boolean(isContext ? typeof target.newCDPSession === 'function'
    : typeof target?.context === 'function' && typeof target.context()?.newCDPSession === 'function');
  return { ready, allowedOrigin, supported };
}
