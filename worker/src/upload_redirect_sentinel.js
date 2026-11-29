/**
 * Stage 3I Phase 9.2 — upload redirect sentinel.
 *
 * Chromium sends a multipart file upload natively (Phase 9.1: replaying intercepted post data loses the file
 * bytes), and Playwright's route handler is never called for the redirects of a natively sent request. So a
 * 307/308 from the employer's upload endpoint could forward the candidate's documents to another origin, and
 * a 302/303 could move the flow off the employer's site, without the navigation guard ever seeing the hop.
 *
 * The sentinel closes that at the browser level: when available, a browser-wide CDP session intercepts every
 * response at the Response stage (before Chromium acts on a redirect) across all pages, popups, frames,
 * dedicated workers and shared workers, over HTTPS and on reused connections (falling back to a per-page
 * CDP session when only context.newCDPSession is available). No request body is ever read, replayed or
 * reconstructed; a refused hop is failed (BlockedByClient), so the next origin receives nothing. Any CDP
 * detach or degradation fails closed so unguarded native uploads are refused.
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
const CONTROL_CHAR_RE = /[\u0000-\u001f\u007f]/;

export function extractLocationHeader(headers) {
  const matches = [];
  for (const h of Array.isArray(headers) ? headers : []) {
    if (String(h?.name ?? '').toLowerCase() === 'location') {
      matches.push(h?.value);
    }
  }
  if (matches.length === 0) return { present: false, multiple: false, value: null };
  if (matches.length > 1) return { present: true, multiple: true, value: matches };
  return { present: true, multiple: false, value: matches[0] };
}

function originOf(url) {
  try {
    const u = new URL(url);
    return u.protocol === 'http:' || u.protocol === 'https:' ? u.origin : null;
  } catch {
    return null;
  }
}

export function validateRedirectLocation(rawLocation, requestUrl) {
  const raw = rawLocation === null || rawLocation === undefined ? '' : String(rawLocation);
  if (CONTROL_CHAR_RE.test(raw) || raw.trim() === '') {
    return { valid: false, reason: 'UPLOAD_REDIRECT_INVALID_LOCATION', nextUrl: null };
  }
  let next;
  try {
    next = new URL(raw.trim(), requestUrl);
  } catch {
    return { valid: false, reason: 'UPLOAD_REDIRECT_INVALID_LOCATION', nextUrl: null };
  }
  if (next.username || next.password) {
    return { valid: false, reason: 'UPLOAD_REDIRECT_USERINFO_FORBIDDEN', nextUrl: next.href };
  }
  if (!originOf(next.href)) {
    return { valid: false, reason: 'UPLOAD_REDIRECT_INVALID_LOCATION', nextUrl: next.href };
  }
  return { valid: true, nextUrl: next.href };
}

/**
 * Pure decision for one intercepted response. Returns `{ block: false }` or
 * `{ block: true, reason, next }`. Anything that cannot be established fails closed for body-bearing requests.
 */
export function redirectDecision({ method, hasPostData, requestUrl, status, location, locations, allowedOrigin, mode }) {
  const code = Number(status ?? 0);
  if (!(code >= 300 && code < 400)) return { block: false };
  const hasMultipleLocations = Boolean(locations?.multiple);
  const locationPresent = locations ? Boolean(locations.present) : (location !== null && location !== undefined);
  if (!locationPresent) return { block: false };
  const bodyBearing = Boolean(hasPostData) || !BODYLESS_METHODS.has(String(method ?? 'GET').toUpperCase());
  if (!bodyBearing) return { block: false };
  if (hasMultipleLocations) {
    return { block: true, reason: 'UPLOAD_REDIRECT_MULTIPLE_LOCATIONS', next: '' };
  }
  const rawLocation = locations ? locations.value : location;
  const validated = validateRedirectLocation(rawLocation, requestUrl);
  if (!validated.valid) {
    return { block: true, reason: validated.reason, next: validated.nextUrl || '' };
  }
  const nextOrigin = originOf(validated.nextUrl);
  if (mode === SentinelMode.STRICT_ORIGIN) {
    if (!allowedOrigin) return { block: true, reason: 'UPLOAD_REDIRECT_ORIGIN_UNKNOWN', next: validated.nextUrl };
    return nextOrigin === allowedOrigin ? { block: false }
      : { block: true, reason: 'UPLOAD_REDIRECT_CROSS_ORIGIN', next: validated.nextUrl };
  }
  const currentOrigin = originOf(requestUrl);
  if (!currentOrigin) return { block: true, reason: 'UPLOAD_REDIRECT_ORIGIN_UNKNOWN', next: validated.nextUrl };
  if (BODY_PRESERVING_STATUSES.has(code) && nextOrigin !== currentOrigin) {
    return { block: true, reason: 'UPLOAD_REDIRECT_BODY_FORWARDING', next: validated.nextUrl };
  }
  return { block: false };
}

function evaluatePausedEvent(event, { allowedOrigin, mode }) {
  try {
    const locHeader = extractLocationHeader(event?.responseHeaders);
    return redirectDecision({
      method: event?.request?.method,
      hasPostData: event?.request?.hasPostData,
      requestUrl: event?.request?.url,
      status: event?.responseStatusCode,
      locations: locHeader,
      allowedOrigin,
      mode,
    });
  } catch {
    return { block: true, reason: 'UPLOAD_REDIRECT_UNDECIDABLE', next: '' };
  }
}

const browserHubs = new WeakMap();

function markHubDegraded(hub) {
  hub.alive = false;
  hub.session = null;
  hub.connectPromise = null;
  hub.permanentlyDegraded = true;
}

function getBrowserHub(browser) {
  let hub = browserHubs.get(browser);
  if (!hub) {
    hub = {
      browser,
      rules: new Set(),
      session: null,
      alive: false,
      permanentlyDegraded: false,
      connectPromise: null,
    };
    if (typeof browser.on === 'function') {
      browser.on('disconnected', () => markHubDegraded(hub));
    }
    browserHubs.set(browser, hub);
  }
  return hub;
}

async function resolveRulesForEvent(hub, activeRules, event) {
  if (activeRules.length <= 1) return activeRules;
  const distinctPolicies = new Set(activeRules.map((r) => `${r.mode}|${r.allowedOrigin ?? ''}`));
  if (distinctPolicies.size === 1) return [activeRules[0]];
  if (hub.session && event?.frameId) {
    try {
      const { targetInfos } = await hub.session.send('Target.getTargets');
      const target = (targetInfos ?? []).find((t) => t.targetId === event.frameId);
      if (target?.browserContextId) {
        const ctxMatches = activeRules.filter((r) => r.browserContextId === target.browserContextId);
        if (ctxMatches.length > 0) return ctxMatches;
      }
    } catch {
      // Fall through to evaluating all active rules (fail-closed union).
    }
  }
  return activeRules;
}

async function ensureHubConnected(hub) {
  if (hub.permanentlyDegraded) return false;
  if (hub.session && hub.alive) return true;
  if (!hub.connectPromise) {
    hub.connectPromise = (async () => {
      try {
        const session = await hub.browser.newBrowserCDPSession();
        session.on?.('close', () => {
          if (hub.session === session) markHubDegraded(hub);
        });
        session.on('Fetch.requestPaused', (event) => {
          void (async () => {
            if (!hub.alive || hub.permanentlyDegraded) {
              try {
                await session.send('Fetch.failRequest', { requestId: event.requestId, errorReason: 'BlockedByClient' });
              } catch { /* session closed */ }
              return;
            }
            const activeRules = [...hub.rules].filter((r) => !r.disposed && !(r.page?.isClosed?.()));
            let blockedDecision = null;
            let blockingRule = null;
            if (activeRules.length > 0) {
              const candidateRules = await resolveRulesForEvent(hub, activeRules, event);
              for (const rule of candidateRules) {
                const decision = evaluatePausedEvent(event, rule);
                if (decision.block) {
                  blockedDecision = decision;
                  blockingRule = rule;
                  break;
                }
              }
            }
            try {
              if (blockedDecision) {
                try { blockingRule?.onBlocked?.(blockedDecision); } catch { /* diagnostics only */ }
                await session.send('Fetch.failRequest', { requestId: event.requestId, errorReason: 'BlockedByClient' });
              } else {
                await session.send('Fetch.continueRequest', { requestId: event.requestId });
              }
            } catch {
              // The page, target or session closed while paused; nothing left to forward.
            }
          })();
        });
        await session.send('Fetch.enable', { patterns: [{ urlPattern: '*', requestStage: 'Response' }] });
        if (hub.permanentlyDegraded) {
          await session.detach?.().catch(() => {});
          return false;
        }
        hub.session = session;
        hub.alive = true;
        return true;
      } catch {
        markHubDegraded(hub);
        return false;
      }
    })();
  }
  return hub.connectPromise;
}

async function attachPageFallback(page, { allowedOrigin, mode, onBlocked }) {
  const context = typeof page?.context === 'function' ? page.context() : null;
  if (!context || typeof context.newCDPSession !== 'function') throw new Error('UPLOAD_REDIRECT_SENTINEL_UNSUPPORTED');
  const session = await context.newCDPSession(page);
  const state = { session, alive: true, detached: false };
  session.on?.('close', () => {
    state.alive = false;
    state.detached = true;
  });
  page.on?.('close', () => {
    state.alive = false;
    state.detached = true;
  });
  session.on('Fetch.requestPaused', (event) => {
    void (async () => {
      const decision = (!state.alive || state.detached)
        ? { block: true, reason: 'UPLOAD_REDIRECT_GUARD_UNAVAILABLE', next: '' }
        : evaluatePausedEvent(event, { allowedOrigin, mode });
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
  return state;
}

/**
 * Installs the sentinel on a BrowserContext (every current and future page) or on a single Page.
 * Returns `{ ready(page) → Promise<boolean>, allowedOrigin, supported }`. `ready` resolves true only once
 * interception is live and healthy, so callers refuse any upload if the CDP session detached or degraded.
 */
export function installUploadRedirectSentinel(target, authorisedUrl, { mode = SentinelMode.STRICT_ORIGIN, onBlocked = () => {} } = {}) {
  const allowedOrigin = originOf(authorisedUrl);
  const isContext = typeof target?.pages === 'function';
  const context = isContext ? target : (typeof target?.context === 'function' ? target.context() : null);
  const browser = typeof context?.browser === 'function' ? context.browser() : null;

  if (browser && typeof browser.newBrowserCDPSession === 'function') {
    const hub = getBrowserHub(browser);
    const rule = {
      context,
      page: isContext ? null : target,
      allowedOrigin,
      mode,
      onBlocked,
      disposed: false,
      browserContextId: null,
    };
    hub.rules.add(rule);
    const disposeRule = () => {
      rule.disposed = true;
      hub.rules.delete(rule);
    };
    if (context && typeof context.on === 'function') context.on('close', disposeRule);
    if (!isContext && typeof target?.on === 'function') target.on('close', disposeRule);
    void ensureHubConnected(hub);

    const ready = async (page) => {
      if (!page || typeof page !== 'object' || rule.disposed || hub.permanentlyDegraded) return false;
      if (typeof page.isClosed === 'function' && page.isClosed()) return false;
      if (!isContext && page !== target) return false;
      if (isContext && typeof page.context === 'function' && page.context() !== target) return false;
      const connected = await ensureHubConnected(hub);
      if (!connected || !hub.alive || hub.permanentlyDegraded || rule.disposed || !hub.session) return false;
      if (typeof page.isClosed === 'function' && page.isClosed()) return false;
      try {
        await hub.session.send('Browser.getVersion');
        if (hub.rules.size > 1 && !rule.browserContextId && context && typeof context.newCDPSession === 'function') {
          try {
            const probe = await context.newCDPSession(page);
            const info = await probe.send('Target.getTargetInfo');
            if (info?.targetInfo?.browserContextId) rule.browserContextId = info.targetInfo.browserContextId;
            await probe.detach?.().catch(() => {});
          } catch {
            // Optional disambiguation hint only.
          }
        }
        return true;
      } catch {
        markHubDegraded(hub);
        return false;
      }
    };
    return { ready, allowedOrigin, supported: true };
  }

  const states = new WeakMap();
  const ready = async (page) => {
    if (!page || typeof page !== 'object') return false;
    if (typeof page.isClosed === 'function' && page.isClosed()) return false;
    if (!states.has(page)) {
      const pending = attachPageFallback(page, { allowedOrigin, mode, onBlocked })
        .then((state) => ({ ok: true, state }), () => ({ ok: false, state: null }));
      states.set(page, pending);
    }
    const resolved = await states.get(page);
    if (!resolved?.ok || !resolved.state || !resolved.state.alive || resolved.state.detached) return false;
    if (typeof page.isClosed === 'function' && page.isClosed()) return false;
    return true;
  };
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
