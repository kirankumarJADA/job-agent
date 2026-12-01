import { classifyDocumentUploadRequest, normalizeDocumentMatchers } from './artifact_policy.js';

/**
 * Stage 3I Phase 9.2 / 9.4 — upload destination & redirect sentinel.
 *
 * Chromium sends a multipart file upload natively (Phase 9.1: replaying intercepted post data loses the file
 * bytes), and Playwright's route handler is never called for the redirects of a natively sent request. So a
 * 307/308 from the employer's upload endpoint could forward the candidate's documents to another origin, and
 * on dedicated ATS plans (Phase 9.4) direct cross-origin POST/PUT/beacon/worker/iframe uploads could target
 * an unauthorized destination without the navigation guard ever seeing them.
 *
 * The sentinel closes both at the browser level: when available, a browser-wide CDP session intercepts
 * outgoing document-bearing requests at the Request stage (when `blockCrossOriginUploads` is enabled) and
 * every redirect response at the Response stage (before Chromium acts on a redirect) across all pages,
 * popups, frames, dedicated workers and shared workers, over HTTPS and on reused connections (falling back
 * to a per-page CDP session when only context.newCDPSession is available). No request body is ever altered or
 * replayed; permitted native uploads proceed untouched while refused uploads/hops are failed (BlockedByClient),
 * so unrecognized origins receive zero bytes. Any CDP detach or degradation fails closed.
 *
 * Modes:
 *   STRICT_ORIGIN       (UNIVERSAL plans) a body-bearing request may only be redirected within the authorised
 *                       employer origin; any 3xx to another origin is refused.
 *   NO_BODY_FORWARDING  (dedicated ATS plans) direct cross-origin document uploads (`blockCrossOriginUploads`)
 *                       and 307/308 redirects that leave the authorized origin set are refused. 301/302/303
 *                       drop the body, so post-submit confirmation redirects remain unaffected.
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

function buildAllowedOriginsSet(allowedOrigin, allowedOrigins) {
  const set = new Set();
  if (allowedOrigins) {
    for (const candidate of allowedOrigins) {
      const o = originOf(candidate);
      if (o) set.add(o);
    }
  }
  if (allowedOrigin) {
    const o = originOf(allowedOrigin);
    if (o) set.add(o);
  }
  return set;
}

function extractCdpBody(request) {
  const entries = Array.isArray(request?.postDataEntries) ? request.postDataEntries : null;
  let hasOpaqueBody = false;
  if (entries && entries.length > 0) {
    const chunks = [];
    for (const entry of entries) {
      if (typeof entry?.bytes === 'string') {
        chunks.push(Buffer.from(entry.bytes, 'base64'));
      } else {
        hasOpaqueBody = true;
      }
    }
    return {
      body: chunks.length > 0 ? Buffer.concat(chunks) : null,
      hasOpaqueBody,
    };
  }
  if (typeof request?.postData === 'string') {
    return { body: Buffer.from(request.postData, 'latin1'), hasOpaqueBody: false };
  }
  return { body: null, hasOpaqueBody: false };
}

/**
 * Pure Stage 3I Phase 9.4 decision for an intercepted outgoing request at CDP Request stage.
 * Permits non-document traffic and document uploads targeting an explicitly authorized origin;
 * refuses all unrecognized or malformed cross-origin document upload destinations fail closed.
 */
export function uploadRequestDecision({
  method,
  requestUrl,
  headers,
  postData,
  postDataEntries,
  hasPostData,
  allowedOrigin,
  allowedOrigins,
  protectedMatchers = [],
}) {
  const urlStr = String(requestUrl ?? '');
  if (!urlStr || urlStr.startsWith('data:') || urlStr.startsWith('blob:') || urlStr.startsWith('about:')) {
    return { block: false };
  }
  const methodUpper = String(method ?? 'GET').toUpperCase();
  const { body, hasOpaqueBody } = extractCdpBody({ postData, postDataEntries });
  const hasAnyBody = Boolean(hasPostData) || hasOpaqueBody || (body !== null && body.length > 0);
  if (BODYLESS_METHODS.has(methodUpper) && !hasAnyBody) {
    return { block: false };
  }
  const classification = classifyDocumentUploadRequest({
    method: methodUpper,
    headers,
    body,
    hasOpaqueBody,
    hasPostData: Boolean(hasPostData),
    protectedDocuments: protectedMatchers,
  });
  if (!classification.isUpload) {
    return { block: false };
  }

  let parsed;
  try {
    parsed = new URL(urlStr);
  } catch {
    return { block: true, stage: 'request', reason: 'UPLOAD_DESTINATION_INVALID', next: '' };
  }
  if (parsed.username || parsed.password) {
    return { block: true, stage: 'request', reason: 'UPLOAD_USERINFO_FORBIDDEN', next: parsed.href };
  }
  const reqOrigin = originOf(parsed.href);
  const allowedSet = buildAllowedOriginsSet(allowedOrigin, allowedOrigins);
  if (!reqOrigin || allowedSet.size === 0) {
    return { block: true, stage: 'request', reason: 'UPLOAD_DESTINATION_UNKNOWN', next: parsed.href };
  }
  if (!allowedSet.has(reqOrigin)) {
    return { block: true, stage: 'request', reason: 'CROSS_ORIGIN_FILE_UPLOAD', next: parsed.href };
  }
  return { block: false };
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
export function redirectDecision({
  method,
  hasPostData,
  requestUrl,
  status,
  location,
  locations,
  allowedOrigin,
  allowedOrigins,
  mode,
}) {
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
  if (BODY_PRESERVING_STATUSES.has(code)) {
    if (allowedOrigins && allowedOrigins.size > 0) {
      if (!nextOrigin || !allowedOrigins.has(nextOrigin)) {
        return { block: true, reason: 'UPLOAD_REDIRECT_BODY_FORWARDING', next: validated.nextUrl };
      }
      return { block: false };
    }
    if (nextOrigin !== currentOrigin) {
      return { block: true, reason: 'UPLOAD_REDIRECT_BODY_FORWARDING', next: validated.nextUrl };
    }
  }
  return { block: false };
}

function evaluatePausedEvent(event, { allowedOrigin, allowedOrigins, blockCrossOriginUploads, protectedMatchers, mode }) {
  try {
    const isResponseStage = event?.responseStatusCode !== undefined && event?.responseStatusCode !== null;
    if (!isResponseStage) {
      if (!blockCrossOriginUploads) return { block: false };
      return uploadRequestDecision({
        method: event?.request?.method,
        requestUrl: event?.request?.url,
        headers: event?.request?.headers,
        postData: event?.request?.postData,
        postDataEntries: event?.request?.postDataEntries,
        hasPostData: event?.request?.hasPostData,
        allowedOrigin,
        allowedOrigins,
        protectedMatchers,
      });
    }
    const locHeader = extractLocationHeader(event?.responseHeaders);
    const decision = redirectDecision({
      method: event?.request?.method,
      hasPostData: event?.request?.hasPostData,
      requestUrl: event?.request?.url,
      status: event?.responseStatusCode,
      locations: locHeader,
      allowedOrigin,
      allowedOrigins,
      mode,
    });
    return decision.block ? { ...decision, stage: 'response' } : decision;
  } catch {
    return { block: true, stage: 'unknown', reason: 'UPLOAD_REDIRECT_UNDECIDABLE', next: '' };
  }
}

const browserHubs = new WeakMap();

function markHubDegraded(hub) {
  hub.alive = false;
  hub.session = null;
  hub.requestStageEnabled = false;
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
      requestStageEnabled: false,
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
  const distinctPolicies = new Set(activeRules.map((r) => r.policyKey));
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

function fetchPatternsForHub(hub) {
  const needsRequestStage = [...hub.rules].some((r) => !r.disposed && r.blockCrossOriginUploads);
  return needsRequestStage
    ? [{ urlPattern: '*', requestStage: 'Request' }, { urlPattern: '*', requestStage: 'Response' }]
    : [{ urlPattern: '*', requestStage: 'Response' }];
}

async function syncHubFetchPatterns(hub) {
  if (!hub.session || !hub.alive || hub.permanentlyDegraded) return;
  const needsRequestStage = [...hub.rules].some((r) => !r.disposed && r.blockCrossOriginUploads);
  if (needsRequestStage && !hub.requestStageEnabled) {
    await hub.session.send('Fetch.enable', {
      patterns: [{ urlPattern: '*', requestStage: 'Request' }, { urlPattern: '*', requestStage: 'Response' }],
    });
    hub.requestStageEnabled = true;
  }
}

async function ensureHubConnected(hub) {
  if (hub.permanentlyDegraded) return false;
  if (hub.session && hub.alive) {
    try {
      await syncHubFetchPatterns(hub);
      return true;
    } catch {
      markHubDegraded(hub);
      return false;
    }
  }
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
        const patterns = fetchPatternsForHub(hub);
        await session.send('Fetch.enable', { patterns });
        if (hub.permanentlyDegraded) {
          await session.detach?.().catch(() => {});
          return false;
        }
        hub.session = session;
        hub.alive = true;
        hub.requestStageEnabled = patterns.some((p) => p.requestStage === 'Request');
        return true;
      } catch {
        markHubDegraded(hub);
        return false;
      }
    })();
  }
  const ok = await hub.connectPromise;
  if (ok) {
    try {
      await syncHubFetchPatterns(hub);
    } catch {
      markHubDegraded(hub);
      return false;
    }
  }
  return ok;
}

async function attachPageFallback(page, { allowedOrigin, allowedOrigins, blockCrossOriginUploads, protectedMatchers, mode, onBlocked }) {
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
        : evaluatePausedEvent(event, { allowedOrigin, allowedOrigins, blockCrossOriginUploads, protectedMatchers, mode });
      try {
        if (decision.block) {
          try { onBlocked(decision); } catch { /* diagnostics only */ }
          await session.send('Fetch.failRequest', { requestId: event.requestId, errorReason: 'BlockedByClient' });
        } else {
          await session.send('Fetch.continueRequest', { requestId: event.requestId });
        }
      } catch {
        // The page or session closed while the request/response was paused; nothing left to forward.
      }
    })();
  });
  const patterns = blockCrossOriginUploads
    ? [{ urlPattern: '*', requestStage: 'Request' }, { urlPattern: '*', requestStage: 'Response' }]
    : [{ urlPattern: '*', requestStage: 'Response' }];
  await session.send('Fetch.enable', { patterns });
  return state;
}

/**
 * Installs the sentinel on a BrowserContext (every current and future page) or on a single Page.
 * Returns `{ ready(page) → Promise<boolean>, allowedOrigin, allowedOrigins, supported }`.
 * `ready` resolves true only once interception is live and healthy, so callers refuse any upload
 * if the CDP session detached or degraded.
 */
export function installUploadRedirectSentinel(
  target,
  authorisedUrl,
  {
    mode = SentinelMode.STRICT_ORIGIN,
    allowedOrigins = null,
    blockCrossOriginUploads = false,
    protectedDocuments = [],
    onBlocked = () => {},
  } = {},
) {
  const allowedOrigin = originOf(authorisedUrl);
  const allowedOriginsSet = buildAllowedOriginsSet(allowedOrigin, allowedOrigins);
  const protectedMatchers = normalizeDocumentMatchers(protectedDocuments);
  const policyKey = `${mode}|${blockCrossOriginUploads ? '1' : '0'}|${[...allowedOriginsSet].sort().join(',')}|${protectedMatchers.length}`;
  const isContext = typeof target?.pages === 'function';
  const context = isContext ? target : (typeof target?.context === 'function' ? target.context() : null);
  const browser = typeof context?.browser === 'function' ? context.browser() : null;

  if (browser && typeof browser.newBrowserCDPSession === 'function') {
    const hub = getBrowserHub(browser);
    const rule = {
      context,
      page: isContext ? null : target,
      allowedOrigin,
      allowedOrigins: allowedOriginsSet,
      blockCrossOriginUploads: Boolean(blockCrossOriginUploads),
      protectedMatchers,
      policyKey,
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
      if (rule.blockCrossOriginUploads && !hub.requestStageEnabled) return false;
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
    return { ready, allowedOrigin, allowedOrigins: [...allowedOriginsSet], supported: true };
  }

  const states = new WeakMap();
  const ready = async (page) => {
    if (!page || typeof page !== 'object') return false;
    if (typeof page.isClosed === 'function' && page.isClosed()) return false;
    if (!states.has(page)) {
      const pending = attachPageFallback(page, {
        allowedOrigin,
        allowedOrigins: allowedOriginsSet,
        blockCrossOriginUploads: Boolean(blockCrossOriginUploads),
        protectedMatchers,
        mode,
        onBlocked,
      }).then((state) => ({ ok: true, state }), () => ({ ok: false, state: null }));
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
  return { ready, allowedOrigin, allowedOrigins: [...allowedOriginsSet], supported };
}
