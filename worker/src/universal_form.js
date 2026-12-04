import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { canonicalHost, evaluateHostName, EGRESS_BLOCKED_HEADER } from './egress_proxy.js';
import {
  installUploadRedirectSentinel,
  SentinelMode,
  extractLocationHeader,
  validateRedirectLocation,
} from './upload_redirect_sentinel.js';
import {
  hasBinaryDocumentSignature,
  isPathWithinRoot,
  collectProtectedDocumentsFromPackage,
  normalizeDocumentMatchers,
  matchesProtectedDocument,
  carriesFilePartsFromHeadersAndBody,
  carriesRawDocumentFromHeadersAndBody,
} from './artifact_policy.js';

export { collectProtectedDocumentsFromPackage };

class UniversalHardStopError extends Error {
  constructor(reason, details = {}) {
    super(reason);
    this.name = 'HardStopError';
    this.reason = reason;
    this.details = details;
  }
}

const MAX_LABEL_LEN = 300;
const CONTROL_CHARS_RE = /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g;

export function sanitizeDomText(raw) {
  if (raw === null || raw === undefined) return '';
  const cleaned = String(raw).replace(CONTROL_CHARS_RE, ' ').replace(/\s+/g, ' ').trim();
  return cleaned.length > MAX_LABEL_LEN ? cleaned.slice(0, MAX_LABEL_LEN) : cleaned;
}

export function normalizeQuestionLabel(raw) {
  return sanitizeDomText(raw)
    .replace(/\s*\*\s*$/, '')
    .replace(/\s*\(required\)\s*$/i, '')
    .toLowerCase()
    .replace(/\s+/g, ' ')
    .trim();
}

function isIpv4PrivateOrSpecial(host) {
  const parts = host.split('.');
  if (parts.length !== 4 || parts.some((p) => !/^\d{1,3}$/.test(p) || Number(p) > 255)) return false;
  const [a, b] = parts.map(Number);
  if (a === 0 || a === 10 || a === 127) return true;
  if (a === 100 && b >= 64 && b <= 127) return true; // CGNAT
  if (a === 169 && b === 254) return true; // Link-local / cloud metadata
  if (a === 172 && b >= 16 && b <= 31) return true;
  if (a === 192 && b === 168) return true;
  if (a === 192 && b === 0 && Number(parts[2]) === 0) return true;
  if (a === 198 && (b === 18 || b === 19)) return true;
  if (a >= 224) return true;
  return false;
}

export function isExplicitLoopbackHost(hostname) {
  // Stage 3F: canonicalise first, so `localhost.` / `127.0.0.1.` / `[::1]` are recognised.
  const h = canonicalHost(hostname);
  return h === 'localhost' || h === '127.0.0.1' || h === '::1';
}

/**
 * Name-level policy (no DNS). Stage 3F: delegates to the same canonicalising
 * evaluator the connection-level egress proxy uses, which closes the
 * trailing-dot bypass (`localhost.`, `127.0.0.1.`) and treats every IP literal
 * outside explicit test loopback as blocked. DNS-resolved addresses are
 * enforced at connection time by egress_proxy.js, not here.
 */
export function isBlockedHost(hostname, allowLocalTestHosts = false) {
  return !evaluateHostName(hostname, { allowLocalTestHosts }).allowed;
}

/** Stage 3F: subresource/WebSocket port policy — public destinations only on the default TLS port. */
export function isAllowedResourcePort(parsed, { allowLocalTestHosts = false } = {}) {
  if (allowLocalTestHosts && isExplicitLoopbackHost(parsed.hostname)) return true;
  const protocol = parsed.protocol.toLowerCase();
  if (protocol !== 'https:' && protocol !== 'wss:') return false;
  return parsed.port === '' || parsed.port === '443';
}

/** Request headers that must never follow a request across origins. */
export const CROSS_ORIGIN_STRIPPED_HEADERS = Object.freeze([
  'authorization', 'proxy-authorization', 'cookie', 'x-csrf-token', 'x-xsrf-token', 'x-api-key',
  'x-auth-token', 'x-amz-security-token',
]);

export function stripCrossOriginHeaders(headers) {
  const out = {};
  for (const [k, v] of Object.entries(headers ?? {})) {
    if (!CROSS_ORIGIN_STRIPPED_HEADERS.includes(String(k).toLowerCase())) out[k] = v;
  }
  return out;
}

/**
 * Verifies same-origin identity and SSRF bounds for an ordinary employer website.
 * Multi-step forms can transition paths within the SAME validated origin (e.g.
 * `/apply` -> `/apply/step-2` -> `/confirmation`), while any scheme downgrade,
 * userinfo credential, blocked IP, or cross-origin redirect returns false.
 */
export function universalPageIdentityMatches(expectedUrl, actualUrl, { allowLocalTestHosts = false } = {}) {
  try {
    const expected = new URL(expectedUrl);
    const actual = new URL(actualUrl);
    if (expected.username || expected.password || actual.username || actual.password) return false;
    const expectedAllowedScheme = expected.protocol === 'https:'
      || (allowLocalTestHosts && expected.protocol === 'http:' && isExplicitLoopbackHost(expected.hostname));
    const actualAllowedScheme = actual.protocol === 'https:'
      || (allowLocalTestHosts && actual.protocol === 'http:' && isExplicitLoopbackHost(actual.hostname));
    if (!expectedAllowedScheme || !actualAllowedScheme) return false;
    if (isBlockedHost(expected.hostname, allowLocalTestHosts)) return false;
    if (isBlockedHost(actual.hostname, allowLocalTestHosts)) return false;
    return expected.origin === actual.origin;
  } catch {
    return false;
  }
}

/**
 * Attaches a fail-closed network request guard against SSRF / cross-origin redirects
 * for real Chromium browser navigation on UNIVERSAL plans.
 */
export function sanitizeUrlForDiagnostic(rawUrl) {
  if (!rawUrl) return '';
  const text = String(rawUrl).trim();
  if (text.startsWith('data:') || text.startsWith('blob:')) {
    return text.slice(0, 32) + '...';
  }
  try {
    const parsed = new URL(text);
    return `${parsed.origin}${parsed.pathname}`;
  } catch {
    return text.split('?')[0].split('#')[0].slice(0, 200);
  }
}

/**
 * Evaluates network navigation and subresource requests for UNIVERSAL execution.
 * - Top-level documents remain restricted to same-origin (fail-closed) HTTPS (or explicit
 *   loopback HTTP when allowLocalTestHosts is enabled).
 * - Public HTTPS cross-origin subresources (CDNs, fonts, stylesheets, scripts, JSON APIs)
 *   are permitted so modern career sites load reliably.
 * - Private/loopback/metadata IPs, unsafe schemes, userinfo URLs, and redirect chains into
 *   disallowed hosts always fail closed.
 */
export function evaluateUniversalResourceRequest({
  reqUrl,
  expectedUrl,
  resourceType = 'other',
  isNavigation = false,
  allowLocalTestHosts = false,
  redirectChain = [],
} = {}) {
  const typeLower = String(resourceType ?? 'other').toLowerCase();
  if (typeLower === 'sharedworker') {
    return { allowed: false, reason: 'BLOCKED_SHARED_WORKER' };
  }
  const isDocument = typeLower === 'document' && Boolean(isNavigation);
  const urlStr = String(reqUrl ?? '');
  if (!urlStr) return { allowed: false, reason: 'EMPTY_URL' };

  if (urlStr.startsWith('data:') || urlStr.startsWith('blob:')) {
    if (isDocument) return { allowed: false, reason: 'BLOCKED_DOCUMENT_DATA_URI' };
    return { allowed: true, reason: 'DATA_OR_BLOB_SUBRESOURCE' };
  }

  const checkSingleUrl = (candidateUrl, asDocument) => {
    let parsed;
    try {
      parsed = new URL(candidateUrl);
    } catch {
      return { allowed: false, reason: 'INVALID_URL' };
    }
    if (parsed.username || parsed.password) {
      return { allowed: false, reason: 'BLOCKED_USERINFO_URL' };
    }
    if (isBlockedHost(parsed.hostname, allowLocalTestHosts)) {
      return { allowed: false, reason: 'BLOCKED_PRIVATE_OR_LOCAL_HOST' };
    }
    if (asDocument) {
      if (!universalPageIdentityMatches(expectedUrl, parsed.href, { allowLocalTestHosts })) {
        return { allowed: false, reason: 'BLOCKED_CROSS_ORIGIN_DOCUMENT' };
      }
      return { allowed: true, reason: 'SAME_ORIGIN_DOCUMENT' };
    }
    const protocol = parsed.protocol.toLowerCase();
    const isSecure = protocol === 'https:' || protocol === 'wss:';
    const isAllowedLocalTest = allowLocalTestHosts && (protocol === 'http:' || protocol === 'ws:')
      && isExplicitLoopbackHost(parsed.hostname);
    if (!isSecure && !isAllowedLocalTest) {
      return { allowed: false, reason: 'BLOCKED_INSECURE_SCHEME' };
    }
    if (!isAllowedResourcePort(parsed, { allowLocalTestHosts })) {
      return { allowed: false, reason: 'BLOCKED_PORT' };
    }
    return { allowed: true, reason: 'ALLOWED_SUBRESOURCE' };
  };

  for (const hopUrl of redirectChain ?? []) {
    const hopDecision = checkSingleUrl(hopUrl, isDocument);
    if (!hopDecision.allowed) {
      return { allowed: false, reason: `REDIRECT_HOP_${hopDecision.reason}` };
    }
  }
  return checkSingleUrl(urlStr, isDocument);
}

/**
 * Attaches a fail-closed network request guard against SSRF / cross-origin document redirects
 * for real Chromium browser navigation on UNIVERSAL plans, while allowing valid HTTPS CDN assets.
 *
 * Stage 3F: `target` should be the BrowserContext (a Page is still accepted for
 * focused tests). On a context the HTTP guard covers every page and popup the
 * context ever creates, from their first request, and `routeWebSocket` applies
 * the same destination policy to WebSocket handshakes (which `route()` never
 * sees). This is the policy layer; connection-level IP enforcement (DNS
 * rebinding) is egress_proxy.js, which Chromium is launched behind.
 */
/**
 * True when a request's body is multipart and carries at least one file part (or its body is not exposed at
 * all), i.e. when it cannot be replayed faithfully from the intercepted post data.
 */
export function carriesFileParts(request) {
  return carriesFilePartsFromHeadersAndBody(request.headers?.(), request.postDataBuffer?.());
}

const DISABLE_SHARED_WORKER_SCRIPT = `(() => {
  try { Object.defineProperty(globalThis, 'SharedWorker', { value: undefined, configurable: false, writable: false }); } catch (e) {}
})();`;

/**
 * Stage 3I Phase 9.2 / 9.3: true when a request carries a document body, whether opaque binary,
 * signature-sniffed (ignoring spoofed Content-Type), or matching materialized CV / cover letter artifacts.
 */
export function carriesRawDocument(request, protectedDocuments = []) {
  return carriesRawDocumentFromHeadersAndBody({
    method: request.method?.() ?? 'GET',
    headers: request.headers?.(),
    body: request.postDataBuffer?.(),
    protectedDocuments,
  });
}

function sameOrigin(a, b) {
  try {
    return new URL(a).origin === new URL(b).origin;
  } catch {
    return false;
  }
}

export async function installUniversalNavigationGuard(
  target,
  expectedUrl,
  { allowLocalTestHosts = false, protectedDocuments = [] } = {},
) {
  const page = target;
  try {
    new URL(expectedUrl);
  } catch {
    throw new UniversalHardStopError('UNSAFE_APPLICATION_URL');
  }
  const blockedResources = [];
  const recordBlocked = (reqUrl, resourceType, reason) => {
    if (blockedResources.length < 50) {
      blockedResources.push({
        url: sanitizeUrlForDiagnostic(reqUrl),
        resourceType: String(resourceType || 'other'),
        reason,
      });
    }
  };
  const protectedMatchers = normalizeDocumentMatchers(protectedDocuments);

  if (typeof page?.addInitScript === 'function') {
    await page.addInitScript(DISABLE_SHARED_WORKER_SCRIPT).catch(() => {});
  }

  // Stage 3I Phase 9.2: native uploads are only allowed on pages whose redirect sentinel is active.
  const allowedOrigin = new URL(expectedUrl).origin;
  const sentinel = installUploadRedirectSentinel(page, expectedUrl, {
    mode: SentinelMode.STRICT_ORIGIN,
    onBlocked: (d) => recordBlocked(d.next || '', 'upload-redirect', d.reason),
  });

  await page.route('**/*', async (route) => {
    const request = route.request();
    const reqUrl = request.url();
    const resourceType = request.resourceType();
    const isNavigation = request.isNavigationRequest();
    const isDocument = resourceType === 'document' && isNavigation;
    const redirectChain = [];
    let prev = request.redirectedFrom();
    while (prev) {
      redirectChain.push(prev.url());
      prev = prev.redirectedFrom();
    }
    const decision = evaluateUniversalResourceRequest({
      reqUrl,
      expectedUrl,
      resourceType,
      isNavigation,
      allowLocalTestHosts,
      redirectChain,
    });
    if (!decision.allowed) {
      recordBlocked(reqUrl, resourceType, decision.reason);
      await route.abort('blockedbyclient');
      return;
    }

    if (reqUrl.startsWith('data:') || reqUrl.startsWith('blob:')) {
      await route.fallback();
      return;
    }

    // Stage 3I Phase 9.1: Chromium's request interception does not expose the bytes of files inside a
    // multipart body: the parts keep their names but lose their content. Re-issuing such a request through
    // route.fetch() below therefore delivered EMPTY CV / cover-letter files to the employer while the page
    // showed them attached. A file-bearing request to the employer's own origin is let through natively
    // instead, so Chromium sends the real bytes. Its connection still goes through the egress proxy, which
    // resolves, validates and pins every destination (loopback, private and metadata stay unreachable); only
    // the manual redirect walk below is not applied to it. A file-bearing request to any other origin is
    // refused outright, so the candidate's documents are never sent anywhere but the employer's own site.
    //
    // Stage 3I Phase 9.2 / 9.3: Playwright never calls this handler for the redirects of a natively sent
    // request, so a 307/308 could otherwise forward the documents to another origin. A native upload is
    // therefore only allowed on a page whose upload redirect sentinel is active (upload_redirect_sentinel.js):
    // it judges every redirect hop at the browser level (including popups and workers) and fails closed if
    // detached. Raw document bodies (and spoofed-MIME or protected-document uploads) keep the manual path
    // below, with the same origin pin applied to the request and to every redirect hop.
    const fileParts = carriesFileParts(request);
    const rawDocument = !fileParts && carriesRawDocument(request, protectedMatchers);
    if ((fileParts || rawDocument) && !sameOrigin(reqUrl, expectedUrl)) {
      recordBlocked(reqUrl, resourceType, 'CROSS_ORIGIN_FILE_UPLOAD');
      await route.abort('blockedbyclient');
      return;
    }
    if (fileParts) {
      let ownerPage = null;
      try {
        ownerPage = request.frame()?.page?.() ?? null;
      } catch {
        ownerPage = null; // worker / service-worker requests have no page and therefore no sentinel
      }
      const guarded = ownerPage ? await sentinel.ready(ownerPage) : false;
      if (!guarded) {
        recordBlocked(reqUrl, resourceType, 'UPLOAD_REDIRECT_GUARD_UNAVAILABLE');
        await route.abort('blockedbyclient');
        return;
      }
      await route.fallback();
      return;
    }

    // Intercept HTTP 3xx redirects explicitly via maxRedirects: 0 so a hostile
    // 302 Location -> 169.254.169.254 or 10.0.0.1 is aborted before Chromium ever
    // opens a socket to the redirect target.
    try {
      let currentUrl = reqUrl;
      let currentMethod = request.method();
      const originalOrigin = (() => { try { return new URL(reqUrl).origin; } catch { return null; } })();
      let requestHeaders = request.headers();
      let currentPostData = request.postDataBuffer();
      const maxHops = 5;

      for (let hop = 0; hop <= maxHops; hop += 1) {
        const fetchOpts = {
          url: currentUrl,
          method: currentMethod,
          headers: requestHeaders,
          maxRedirects: 0,
        };
        if (currentPostData && currentMethod !== 'GET' && currentMethod !== 'HEAD') {
          fetchOpts.postData = currentPostData;
        }
        const resp = await route.fetch(fetchOpts);
        const status = resp.status();
        // Stage 3F: a refusal generated by the egress proxy (DNS answer, port or name
        // rejected at the connection boundary) becomes an explicit abort, never a
        // synthetic empty response handed to the page.
        const egressMarker = String(resp.headers()[EGRESS_BLOCKED_HEADER] ?? '');
        if (egressMarker.startsWith('blocked')) {
          const m = /reason=([A-Z_]+)/.exec(egressMarker);
          recordBlocked(currentUrl, resourceType, `EGRESS_${m ? m[1] : 'BLOCKED'}`);
          await route.abort('blockedbyclient');
          return;
        }
        const headerList = typeof resp.headersArray === 'function'
          ? resp.headersArray()
          : Object.entries(resp.headers?.() ?? {}).map(([name, value]) => ({ name, value }));
        const locationInfo = extractLocationHeader(headerList);
        if (status >= 300 && status < 400 && locationInfo.present) {
          if (locationInfo.multiple) {
            recordBlocked(currentUrl, resourceType, 'UPLOAD_REDIRECT_MULTIPLE_LOCATIONS');
            await route.abort('blockedbyclient');
            return;
          }
          const validatedLoc = validateRedirectLocation(locationInfo.value, currentUrl);
          if (!validatedLoc.valid) {
            recordBlocked(locationInfo.value || currentUrl, resourceType, validatedLoc.reason);
            await route.abort('blockedbyclient');
            return;
          }
          const nextUrl = validatedLoc.nextUrl;
          const hopDecision = evaluateUniversalResourceRequest({
            reqUrl: nextUrl,
            expectedUrl,
            resourceType,
            isNavigation,
            allowLocalTestHosts,
            redirectChain: [currentUrl],
          });
          if (!hopDecision.allowed) {
            recordBlocked(nextUrl, resourceType, `REDIRECT_${hopDecision.reason}`);
            await route.abort('blockedbyclient');
            return;
          }
          // Stage 3I Phase 9.2: a raw document upload never leaves the employer's origin, at any hop.
          if (rawDocument && new URL(nextUrl).origin !== allowedOrigin) {
            recordBlocked(nextUrl, resourceType, 'UPLOAD_REDIRECT_CROSS_ORIGIN');
            await route.abort('blockedbyclient');
            return;
          }
          if (isDocument) {
            // Same-origin document redirect validated safe; preserve browser URL semantics.
            await route.fulfill({ response: resp });
            return;
          }
          if (hop === maxHops) {
            recordBlocked(nextUrl, resourceType, 'TOO_MANY_REDIRECTS');
            await route.abort('blockedbyclient');
            return;
          }
          if (status === 301 || status === 302 || status === 303) {
            currentMethod = 'GET';
            currentPostData = null;
          }
          // Stage 3F: never carry credentials or CSRF tokens to another origin.
          if (new URL(nextUrl).origin !== originalOrigin) {
            requestHeaders = stripCrossOriginHeaders(requestHeaders);
          }
          currentUrl = nextUrl;
          continue;
        }
        await route.fulfill({ response: resp });
        return;
      }
    } catch {
      recordBlocked(reqUrl, resourceType, 'FETCH_ERROR');
      await route.abort('failed').catch(() => {});
    }
  });

  // Stage 3F (SEC-1): WebSocket handshakes are invisible to route(); apply the
  // same subresource destination policy here. Allowed sockets still connect
  // from Chromium, i.e. through the egress proxy.
  if (typeof page.routeWebSocket === 'function') {
    await page.routeWebSocket(() => true, (ws) => {
      const wsUrl = ws.url();
      const decision = evaluateUniversalResourceRequest({
        reqUrl: wsUrl, expectedUrl, resourceType: 'websocket', isNavigation: false, allowLocalTestHosts,
      });
      if (!decision.allowed) {
        recordBlocked(wsUrl, 'websocket', decision.reason);
        ws.close({ code: 1008, reason: 'blocked by policy' }).catch(() => {});
        return;
      }
      ws.connectToServer();
    });
  }

  return {
    getDiagnostics: () => ({ blockedResources: blockedResources.slice() }),
    recordBlocked,
  };
}

const NAVIGATION_RACE_RE = /Execution context was destroyed|Cannot find context with specified id|Frame was detached/i;

/** True when an evaluate failed only because the page navigated underneath it. */
export function isNavigationRaceError(error) {
  return NAVIGATION_RACE_RE.test(String(error?.message ?? error ?? ''));
}

/**
 * Passively inspects the live DOM (including accessible same-origin iframes and open Shadow DOM),
 * assigning ephemeral numeric `data-robin-control-id` attributes so page strings
 * are NEVER interpolated into Playwright selectors.
 *
 * Stage 3I Phase 6: `domcontentloaded` can resolve while the previous document is still live, so a
 * navigation (next page, redirect, client-side route) may commit mid-evaluate and destroy the
 * execution context. The inspection is read-only, so it is retried on the settled page (at most
 * `attempts` times); every caller's checks then run on that page exactly as if the navigation had
 * finished first. Any other error, or a page that never settles, still throws.
 */
export async function inspectLiveFormDom(page, { attempts = 3 } = {}) {
  for (let attempt = 1; ; attempt += 1) {
    try {
      return await inspectLiveFormDomOnce(page);
    } catch (error) {
      if (attempt >= attempts || !isNavigationRaceError(error)) throw error;
      await page.waitForLoadState('domcontentloaded').catch(() => {});
    }
  }
}

async function inspectLiveFormDomOnce(page) {
  return page.evaluate(() => {
    const clean = (s) => String(s ?? '').replace(/[\u0000-\u001F\u007F]/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 300);
    const docList = [{ doc: document, frameIndex: 0 }];
    let crossOriginFrames = 0;
    for (const iframe of Array.from(document.querySelectorAll('iframe'))) {
      try {
        if (iframe.contentDocument) {
          docList.push({ doc: iframe.contentDocument, frameIndex: docList.length });
        } else {
          crossOriginFrames += 1;
        }
      } catch {
        crossOriginFrames += 1;
      }
    }

    const closedShadowHosts = new Set();
    let openShadowRootCount = 0;

    const collectElements = (rootDoc) => {
      const results = [];
      const visited = new Set();
      const walk = (nodeRoot, inShadowDom) => {
        if (!nodeRoot || typeof nodeRoot.querySelectorAll !== 'function') return;
        for (const el of Array.from(nodeRoot.querySelectorAll('*'))) {
          if (!visited.has(el)) {
            visited.add(el);
            results.push({ el, rootNode: nodeRoot, inShadowDom });
          }
          if (el.shadowRoot) {
            openShadowRootCount += 1;
            walk(el.shadowRoot, true);
          } else if (el.tagName && el.tagName.includes('-')) {
            closedShadowHosts.add(el.tagName.toLowerCase());
          }
        }
      };
      walk(rootDoc, false);
      return results;
    };

    const isElementVisible = (el) => {
      if (!el || el.disabled) return false;
      if (el.getAttribute('aria-hidden') === 'true' || el.closest('[aria-hidden="true"]')) return false;
      const style = window.getComputedStyle(el);
      if (style && (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0')) return false;
      const rect = el.getBoundingClientRect();
      if (rect.width === 0 && rect.height === 0) return false;
      if (rect.left < -999 || rect.top < -999) return false;
      const tab = el.getAttribute('tabindex');
      if (tab === '-1' && (rect.width <= 2 || rect.height <= 2)) return false;
      return true;
    };

    const hasTrapMarkers = (el) => {
      if (!el) return true;
      if (el.getAttribute('aria-hidden') === 'true' || el.closest('[aria-hidden="true"]')) return true;
      if (el.getAttribute('data-honeypot') === 'true') return true;
      const signature = `${el.name || ''} ${el.id || ''} ${el.className || ''}`.toLowerCase();
      return /honeypot|beecatcher|decoy|url[-_]?trap/.test(signature);
    };

    const hasVisibleFileInteractionPath = (rootNode, el) => {
      if (!el || el.disabled || hasTrapMarkers(el)) return false;
      if (isElementVisible(el)) return true;
      if (el.id) {
        const directLabel = Array.from(rootNode.querySelectorAll('label')).find((l) => l.htmlFor === el.id);
        if (directLabel && isElementVisible(directLabel) && clean(directLabel.textContent)) return true;
      }
      const ancestorLabel = el.closest('label');
      if (ancestorLabel && isElementVisible(ancestorLabel)) return true;
      const dropzone = el.closest(
        '[data-dropzone], [data-upload], [class*="dropzone" i], [class*="upload" i], [class*="file-input" i], .field, .form-group'
      );
      if (dropzone && isElementVisible(dropzone)) {
        const isGenericWrapper = !dropzone.matches('[data-dropzone], [data-upload], [class*="dropzone" i], [class*="upload" i], [class*="file-input" i]');
        const triggers = Array.from(dropzone.querySelectorAll('button, [role="button"], label, a, [data-upload-trigger]'));
        if (triggers.some((t) => {
          if (!isElementVisible(t) || hasTrapMarkers(t)) return false;
          if (!isGenericWrapper) return true;
          const labelSig = `${clean(t.textContent)} ${clean(t.getAttribute('aria-label'))}`.toLowerCase();
          return /upload|attach|choose|browse|select\s*file|resume|cv|cover/.test(labelSig);
        })) {
          return true;
        }
      }
      return false;
    };

    const isHiddenHoneypot = (el, rootNode) => {
      if (!el || el.disabled) return true;
      const isFile = el.tagName === 'INPUT' && (el.type || '').toLowerCase() === 'file';
      if (isFile) {
        return !hasVisibleFileInteractionPath(rootNode, el);
      }
      if (el.tagName === 'INPUT' && (el.type || '').toLowerCase() === 'hidden') return true;
      if (el.getAttribute('aria-hidden') === 'true' || el.closest('[aria-hidden="true"]')) return true;
      if (hasTrapMarkers(el)) return true;
      return !isElementVisible(el);
    };

    // A wrapper's first heading or paragraph names a field only when that field is the wrapper's only visible field
    // (a radio or checkbox group counts as one). Several placeholder-only inputs under one heading ("A few
    // questions", "Your name and contact details") otherwise all took the heading as their label: distinct
    // questions collapsed into one, one answer was filled into all of them, and a heading mentioning "name" sent
    // the full name into the email box. Such inputs fall through to their own placeholder, name or id instead.
    const wrapperHoldsOnlyThisField = (wrapper, el) => {
      const ownType = (el.type || '').toLowerCase();
      const groupName = (ownType === 'radio' || ownType === 'checkbox') ? el.name : null;
      return !Array.from(wrapper.querySelectorAll('input, select, textarea')).some((other) => {
        if (other === el) return false;
        const type = (other.type || '').toLowerCase();
        if (other.tagName === 'INPUT' && ['hidden', 'submit', 'button', 'reset', 'image'].includes(type)) return false;
        if (groupName && other.name === groupName && type === ownType) return false;
        return type === 'file' || isElementVisible(other);
      });
    };

    const resolveLabel = (rootNode, el) => {
      if (el.id) {
        const direct = Array.from(rootNode.querySelectorAll('label')).find((l) => l.htmlFor === el.id);
        if (direct && clean(direct.textContent)) return clean(direct.textContent);
      }
      const ancestorLabel = el.closest('label');
      if (ancestorLabel) {
        const clone = ancestorLabel.cloneNode(true);
        clone.querySelectorAll('input, select, textarea').forEach((n) => n.remove());
        if (clean(clone.textContent)) return clean(clone.textContent);
      }
      const labelledBy = el.getAttribute('aria-labelledby');
      if (labelledBy) {
        const text = labelledBy.split(/\s+/).map((id) => rootNode.getElementById?.(id)?.textContent || document.getElementById(id)?.textContent || '').join(' ');
        if (clean(text)) return clean(text);
      }
      const ariaLabel = clean(el.getAttribute('aria-label'));
      if (ariaLabel) return ariaLabel;
      const fieldset = el.closest('fieldset');
      if (fieldset) {
        const legend = fieldset.querySelector('legend');
        if (legend && clean(legend.textContent)) return clean(legend.textContent);
      }
      if (el.tagName === 'INPUT' && (el.type || '').toLowerCase() === 'file') {
        const dropzone = el.closest('[data-dropzone], [data-upload], [class*="dropzone" i], [class*="upload" i], .field, .form-group');
        if (dropzone) {
          const trigger = dropzone.querySelector('label, button, [role="button"], .upload-label, h3, h4, p');
          if (trigger && !trigger.contains(el) && clean(trigger.textContent)) return clean(trigger.textContent);
        }
      }
      const fieldWrapper = el.closest('[class*="field"], [class*="question"], .form-group, .form-row, div');
      if (fieldWrapper && wrapperHoldsOnlyThisField(fieldWrapper, el)) {
        const labelEl = fieldWrapper.querySelector('label, .question-label, h3, h4, p');
        if (labelEl && !labelEl.contains(el) && clean(labelEl.textContent)) return clean(labelEl.textContent);
      }
      return clean(el.getAttribute('placeholder')) || clean(el.getAttribute('name')) || clean(el.id);
    };

    const controls = [];
    const seenRadioNames = new Set();
    let seq = 1;
    let nextButton = null;
    let submitButton = null;
    let applyRevealButton = null;

    const CONTROL_TAGS = new Set(['INPUT', 'SELECT', 'TEXTAREA']);
    const BUTTON_TAGS = new Set(['BUTTON']);
    const allErrors = [];
    const errorDetails = [];

    // Validation errors. A message counts only while it is visible and has text, so hidden or empty error
    // templates never do. Error-styled elements (alert role, error class) that hold no field are messages; the
    // nearest wrapper holding exactly one field ties a message to that field, otherwise it is form-level. A field
    // marked aria-invalid="true" also reports the elements its aria-errormessage names, or else those its
    // aria-describedby names (only the error-styled ones when some are); describedby text of a valid field is
    // helper text and never an error. Field errors name their question in the message and in the details.
    const ERROR_CLASS_SUFFIX = '(?:message|messages|msg|text|feedback|summary|list|banner|alert|notice|box|block|container|hint|detail|details)';
    const errorClassToken = new RegExp(`(?:^|[-_])(?:error|errors|invalid)(?:[-_]{0,2}${ERROR_CLASS_SUFFIX})?$`, 'i');
    const camelErrorClassToken = new RegExp(`[a-z0-9](?:Error|Errors|Invalid)(?:${ERROR_CLASS_SUFFIX.replace(/\b([a-z])/g, (m) => m.toUpperCase())})?$`);
    const hasErrorStyle = (el) => (el.getAttribute('role') || '').toLowerCase() === 'alert'
      || Array.from(el.classList || []).some((t) => t === 'invalid-feedback' || errorClassToken.test(t) || camelErrorClassToken.test(t));
    const isErrorMessageElement = (el) => {
      const tag = el.tagName.toUpperCase();
      if (CONTROL_TAGS.has(tag) || tag === 'LABEL' || tag === 'LEGEND' || tag === 'OPTION') return false;
      if (!(hasErrorStyle(el) || el.getAttribute('aria-invalid') === 'true')) return false;
      return !el.querySelector('input, select, textarea, [role="combobox"], [role="radiogroup"]');
    };
    const messageOf = (el) => (el && isElementVisible(el) ? clean(el.getAttribute('data-error-message') || el.textContent) : '');
    const questionLabel = (label) => clean(label).replace(/\s*\(required\)\s*$/i, '').replace(/\s*\*+\s*$/, '').trim();
    const recordError = (message, control, source) => {
      if (!message) return;
      const label = control ? control.label || '' : null;
      const shortLabel = control ? questionLabel(label) : '';
      const text = shortLabel ? `${shortLabel}: ${message}` : message;
      if (allErrors.includes(text)) return;
      allErrors.push(text);
      errorDetails.push({
        message,
        label,
        questionKey: control ? (control.nameAttr || control.idAttr || null) : null,
        controlId: control ? control.controlId : null,
        frameIndex: control ? control.frameIndex : null,
        scope: control ? 'field' : 'form',
        source,
      });
    };
    const collectValidationErrors = (collected, frameIndex) => {
      const byControlId = new Map();
      for (const c of controls) {
        if (c.frameIndex !== frameIndex) continue;
        byControlId.set(c.controlId, c);
        for (const o of c.radioOptions || []) byControlId.set(o.controlId, c);
      }
      const fieldEls = [];
      for (const { el, rootNode } of collected) {
        const control = byControlId.get(el.getAttribute('data-robin-control-id'));
        if (control && !isHiddenHoneypot(el, rootNode)) fieldEls.push({ el, rootNode, control });
      }
      const claimed = new Set();
      const isClaimed = (el) => Array.from(claimed).some((c) => c === el || c.contains(el) || el.contains(c));
      const byId = (rootNode, id) => rootNode.getElementById?.(id) || rootNode.ownerDocument?.getElementById(id) || null;
      const refs = (rootNode, attr, ...hosts) => hosts.flatMap((h) => (h?.getAttribute(attr) || '').split(/\s+/))
        .filter(Boolean).map((id) => byId(rootNode, id)).filter((r) => r && messageOf(r));

      for (const { el, rootNode, control } of fieldEls) {
        const group = el.closest('[role="radiogroup"], [role="group"], fieldset');
        const invalid = el.getAttribute('aria-invalid') === 'true' || group?.getAttribute('aria-invalid') === 'true';
        if (!invalid) continue;
        // A field that names its own error message never falls back to its description (helper text).
        const namesErrorMessage = Boolean(el.getAttribute('aria-errormessage') || group?.getAttribute('aria-errormessage'));
        const errorRefs = refs(rootNode, 'aria-errormessage', el, group);
        const describedRefs = namesErrorMessage ? [] : refs(rootNode, 'aria-describedby', el, group);
        const styledRefs = describedRefs.filter((r) => hasErrorStyle(r) || r.getAttribute('aria-live'));
        const chosen = errorRefs.length > 0 ? errorRefs : (styledRefs.length > 0 ? styledRefs : describedRefs);
        for (const r of chosen) {
          if (isClaimed(r)) continue;
          claimed.add(r);
          recordError(messageOf(r), control, errorRefs.length > 0 ? 'aria-errormessage' : 'aria-describedby');
        }
        if (chosen.length === 0 && el.getAttribute('data-error-message')) recordError(messageOf(el), control, 'data-error-message');
      }

      const STOP_TAGS = new Set(['FORM', 'BODY', 'HTML', 'MAIN', 'SECTION', 'ARTICLE', 'DIALOG']);
      const candidates = collected.map(({ el }) => el).filter((el) => isErrorMessageElement(el) && messageOf(el));
      for (const el of candidates) {
        if (isClaimed(el) || candidates.some((other) => other !== el && other.contains(el))) continue;
        claimed.add(el);
        let owner = null;
        for (let anc = el.parentElement, depth = 0; anc && depth < 4 && !STOP_TAGS.has(anc.tagName.toUpperCase())
            && anc.getAttribute('role') !== 'dialog'; anc = anc.parentElement, depth += 1) {
          const held = new Set(fieldEls.filter((f) => anc.contains(f.el)).map((f) => f.control));
          if (held.size === 0) continue;
          if (held.size === 1) owner = Array.from(held)[0];
          break;
        }
        recordError(messageOf(el), owner, owner ? 'field' : 'form');
      }
    };

    for (const { doc, frameIndex } of docList) {
      const collected = collectElements(doc);
      for (const { el, rootNode, inShadowDom } of collected) {
        const tag = el.tagName.toUpperCase();
        const roleAttr = (el.getAttribute('role') || '').toLowerCase();

        const isContentEditableRoot = Boolean(el.isContentEditable || el.getAttribute('contenteditable') === 'true')
          && !el.parentElement?.isContentEditable
          && !CONTROL_TAGS.has(tag);
        const isControl = CONTROL_TAGS.has(tag)
          || roleAttr === 'combobox'
          || roleAttr === 'radiogroup'
          || roleAttr === 'checkbox'
          || roleAttr === 'textbox'
          || isContentEditableRoot;
        if (isControl) {
          if (isHiddenHoneypot(el, rootNode)) continue;
          const lowerTag = tag.toLowerCase();
          const type = lowerTag === 'input' ? (el.type || 'text').toLowerCase()
            : lowerTag === 'select' ? 'select'
            : (lowerTag === 'textarea' || roleAttr === 'textbox' || isContentEditableRoot) ? 'textarea'
            : (roleAttr || 'custom');
          if (['submit', 'button', 'reset', 'image'].includes(type)) continue;

          if (type === 'radiogroup') {
            const peers = Array.from(el.querySelectorAll('[role="radio"]')).filter((r) => !isHiddenHoneypot(r, rootNode));
            if (peers.length > 0) {
              const optionControls = peers.map((r) => {
                const cid = String(seq++);
                r.setAttribute('data-robin-control-id', cid);
                const optLabel = clean(r.textContent) || clean(r.getAttribute('aria-label')) || clean(r.getAttribute('data-value'));
                return {
                  controlId: cid,
                  value: clean(r.getAttribute('data-value') || optLabel),
                  label: optLabel,
                  checked: r.getAttribute('aria-checked') === 'true' || r.getAttribute('data-state') === 'checked',
                };
              });
              const groupLabel = resolveLabel(rootNode, el)
                || clean(el.querySelector('legend, label, h3, h4, p, .question-label')?.textContent)
                || clean(el.getAttribute('aria-label'));
              const req = el.getAttribute('aria-required') === 'true'
                || peers.some((r) => r.getAttribute('aria-required') === 'true')
                || /\*\s*$/.test(groupLabel)
                || /\(required\)/i.test(groupLabel);
              controls.push({
                controlId: optionControls[0]?.controlId,
                frameIndex,
                inShadowDom,
                tagName: lowerTag,
                htmlType: 'radio',
                role: 'radiogroup',
                label: groupLabel,
                nameAttr: clean(el.getAttribute('name') || el.getAttribute('data-name')),
                idAttr: clean(el.id),
                placeholder: '',
                ariaLabel: clean(el.getAttribute('aria-label')),
                required: req,
                options: optionControls.map((o) => o.label),
                radioOptions: optionControls,
                currentValue: optionControls.find((o) => o.checked)?.label || '',
                filesAttached: 0,
              });
              continue;
            }
          }

          if (type === 'radio') {
            const name = el.getAttribute('name') || '';
            const groupKey = `${frameIndex}:${inShadowDom ? 'sh' : 'doc'}:${name || el.id || seq}`;
            if (seenRadioNames.has(groupKey)) continue;
            seenRadioNames.add(groupKey);
            const peers = name
              ? Array.from(rootNode.querySelectorAll('input[type="radio"]')).filter((r) => r.name === name && !isHiddenHoneypot(r, rootNode))
              : [el];
            const optionControls = peers.map((r) => {
              const cid = String(seq++);
              r.setAttribute('data-robin-control-id', cid);
              return {
                controlId: cid,
                value: clean(r.value),
                label: clean(resolveLabel(rootNode, r) || r.value),
                checked: Boolean(r.checked),
              };
            });
            const fieldset = el.closest('fieldset, [role="radiogroup"], .field, .form-group, div');
            const groupLabel = clean(fieldset?.querySelector('legend, label, h3, h4, p, .question-label')?.textContent)
              || clean(name);
            const req = peers.some((r) => r.required || r.getAttribute('aria-required') === 'true')
              || /\*\s*$/.test(groupLabel);
            controls.push({
              controlId: optionControls[0]?.controlId,
              frameIndex,
              inShadowDom,
              tagName: 'input',
              htmlType: 'radio',
              role: 'radio',
              label: groupLabel,
              nameAttr: clean(name),
              idAttr: clean(el.id),
              placeholder: '',
              ariaLabel: clean(el.getAttribute('aria-label')),
              required: req,
              options: optionControls.map((o) => o.label),
              radioOptions: optionControls,
              currentValue: optionControls.find((o) => o.checked)?.label || '',
              filesAttached: 0,
            });
            continue;
          }

          const cid = String(seq++);
          el.setAttribute('data-robin-control-id', cid);
          const label = resolveLabel(rootNode, el);
          const req = Boolean(el.required)
            || el.getAttribute('aria-required') === 'true'
            || /\*\s*$/.test(label)
            || /\(required\)/i.test(label)
            || Boolean(el.closest('.field, .form-group')?.querySelector('.requiredInput[required], [data-required="true"]'));

          let options = [];
          if (lowerTag === 'select') {
            options = Array.from(el.options)
              .filter((o) => !o.disabled && String(o.value ?? '') !== '')
              .map((o) => ({ value: clean(o.value), label: clean(o.textContent) }))
              .filter((o) => o.label && !/^(select|choose|please\s+select)\b/i.test(o.label));
          } else if (roleAttr === 'combobox') {
            const listId = el.getAttribute('aria-controls') || el.getAttribute('aria-owns');
            const listbox = (listId && (rootNode.getElementById?.(listId) || document.getElementById(listId)))
              || el.parentElement?.querySelector('[role="listbox"]');
            if (listbox) {
              options = Array.from(listbox.querySelectorAll('[role="option"], option, li')).map((o) => ({
                value: clean(o.getAttribute('data-value') || o.textContent),
                label: clean(o.textContent),
              }));
            }
          }

          // A text input that drives a suggestion popup (React Select, MUI Autocomplete, searchable dropdowns). It keeps
          // its text htmlType so a verified answer is still planned for it, but applyUniversalControlActions only
          // completes it by selecting a single exact rendered suggestion, never as free text.
          const typeahead = lowerTag === 'input' && ['text', 'search'].includes(type)
            && (roleAttr === 'combobox' || ['list', 'both'].includes((el.getAttribute('aria-autocomplete') || '').toLowerCase()));

          controls.push({
            controlId: cid,
            frameIndex,
            inShadowDom,
            tagName: lowerTag,
            htmlType: type,
            role: roleAttr,
            typeahead,
            label,
            nameAttr: clean(el.getAttribute('name')),
            idAttr: clean(el.id),
            placeholder: clean(el.getAttribute('placeholder')),
            ariaLabel: clean(el.getAttribute('aria-label')),
            ariaControls: clean(el.getAttribute('aria-controls') || el.getAttribute('aria-owns')),
            accept: clean(el.getAttribute('accept')),
            customTrigger: type === 'file' && !isElementVisible(el),
            required: req,
            options: options.map((o) => o.label),
            rawOptions: options,
            currentValue: type === 'checkbox'
              ? String(lowerTag === 'input'
                ? Boolean(el.checked)
                : (el.getAttribute('aria-checked') === 'true' || el.getAttribute('data-state') === 'checked'))
              : lowerTag === 'select'
                ? ((el.selectedOptions?.[0]?.disabled || el.value === '') ? '' : clean(el.value))
                : (roleAttr === 'combobox' && lowerTag !== 'input'
                  ? clean(el.getAttribute('data-value') || el.textContent)
                  : ((isContentEditableRoot || roleAttr === 'textbox') && !CONTROL_TAGS.has(tag)
                    ? clean(el.innerText || el.textContent)
                    : clean(el.value !== undefined ? el.value : ''))),
            filesAttached: type === 'file' ? (el.files ? el.files.length : 0) : 0,
          });
          continue;
        }
      }

      collectValidationErrors(collected, frameIndex);

      const buttons = collected
        .filter(({ el }) => BUTTON_TAGS.has(el.tagName.toUpperCase())
          || (el.tagName.toUpperCase() === 'INPUT' && ['submit', 'button'].includes((el.getAttribute('type') || '').toLowerCase()))
          || el.getAttribute('role') === 'button'
          || (el.tagName.toUpperCase() === 'A' && el.hasAttribute('data-apply-trigger')))
        .map(({ el, rootNode }) => ({ btn: el, rootNode }));

      for (const { btn, rootNode } of buttons) {
        if (isHiddenHoneypot(btn, rootNode) || btn.disabled) continue;
        const text = clean(btn.tagName === 'INPUT' ? btn.value : btn.textContent);
        const typeAttr = (btn.getAttribute('type') || '').toLowerCase();
        const isApplyRevealMatch = /^(apply(\s+now)?|apply\s+for\s+(this\s+)?(job|position|role)|start\s+application|begin\s+application)$/i.test(text);
        const isExplicitSubmitMatch = !isApplyRevealMatch
          && /\b(submit(\s+(my|your|this))?(\s+application)?|complete\s+(my\s+|your\s+)?application|send\s+application|finish\s*(&|and)\s*submit)\b/i.test(text);
        const isNextMatch = !isApplyRevealMatch && !isExplicitSubmitMatch
          && /^(continue|next|save\s*(&|and)?\s*continue|proceed|step\s*\d)/i.test(text);

        if (isApplyRevealMatch && !applyRevealButton) {
          const aid = String(seq++);
          btn.setAttribute('data-robin-apply-reveal', aid);
          applyRevealButton = { selector: `[data-robin-apply-reveal="${aid}"]`, label: text, frameIndex };
        } else if (isNextMatch && !nextButton) {
          const nid = String(seq++);
          btn.setAttribute('data-robin-next', nid);
          nextButton = { selector: `[data-robin-next="${nid}"]`, label: text, frameIndex };
        } else if ((isExplicitSubmitMatch || (typeAttr === 'submit' && !isApplyRevealMatch && !isNextMatch && !/sign\s*in|log\s*in/i.test(text))) && !submitButton) {
          const sid = String(seq++);
          btn.setAttribute('data-robin-submit', sid);
          submitButton = { selector: `[data-robin-submit="${sid}"]`, label: text || 'Submit', frameIndex };
        }
      }
    }

    const bodyText = String(document.body?.innerText || '').toLowerCase();
    const captchaPresent = document.querySelectorAll(
      'iframe[src*="captcha" i], iframe[src*="hcaptcha" i], iframe[src*="turnstile" i], [data-sitekey], .g-recaptcha, .h-captcha, .cf-turnstile'
    ).length > 0 || /verify you are human|complete the captcha|cloudflare turnstile/.test(bodyText);

    const passwordInputs = Array.from(document.querySelectorAll('input[type="password"]')).filter((el) => isElementVisible(el));
    // 2fa, authy and totp count only as whole words: a page showing an id or file name such as
    // "cv-01a23870-c2fa-....pdf" is not asking for a second factor (a CI run stopped on exactly that).
    const authenticatorMfaPresent = /two-factor|\b2fa\b|authenticator\s*(?:app|code)|google\s*authenticator|\bauthy\b|\btotp\b|security\s*key|sms\s*(?:code|otp|verification)|verification\s*code\s*(?:on|from)\s*(?:your\s*)?(?:phone|authenticator)/i.test(bodyText);
    const emailContextHint = /e-?mail|inbox|sent\s*(?:a|you\s*a|to)\s*(?:.*?)(?:code|link|otp)|verify\s*(?:your\s*)?e-?mail|confirm\s*(?:your\s*)?e-?mail|check\s*(?:your\s*)?e-?mail/i.test(bodyText);

    let emailVerification = { present: false, verified: false, ambiguous: false, hasOtpInput: false, waitingForLinkOnly: false };
    let emailOtpVerified = false;
    if (passwordInputs.length === 0 && !authenticatorMfaPresent) {
      const otpInputCandidates = Array.from(document.querySelectorAll('input'))
        .filter((el) => {
          const type = (el.type || 'text').toLowerCase();
          if (!['text', 'number', 'tel', ''].includes(type)) return false;
          if (!isElementVisible(el) || hasTrapMarkers(el)) return false;
          const ac = (el.getAttribute('autocomplete') || '').toLowerCase();
          const sig = `${ac} ${el.name || ''} ${el.id || ''} ${el.placeholder || ''} ${el.getAttribute('aria-label') || ''} ${resolveLabel(document, el)}`.toLowerCase();
          return ac === 'one-time-code' || /\b(?:otp|one[- ]time[-_\s]?code|verification[-_\s]?code|verify[-_\s]?code|email[-_\s]?code|passcode|pin)\b/.test(sig);
        });
      if (otpInputCandidates.length === 1) {
        const otpInput = otpInputCandidates[0];
        const otpForm = otpInput.closest('form') || otpInput.parentElement?.closest('div, section, main') || document.body;
        const otpSubmits = Array.from(otpForm.querySelectorAll('button[type="submit"], input[type="submit"], button'))
          .filter((btn) => isElementVisible(btn) && !btn.disabled)
          .filter((btn) => {
            const txt = clean(btn.tagName === 'INPUT' ? btn.value : btn.textContent);
            if (/resend|send\s*again|back|cancel|change\s*email/i.test(txt)) return false;
            return btn.getAttribute('type') === 'submit' || /^(verify|confirm|continue|submit|activate|next)(\s|$)/i.test(txt);
          });
        if (otpSubmits.length === 1 && (emailContextHint || /otp|verification|one-time-code|email/i.test(`${otpInput.name || ''} ${otpInput.id || ''} ${resolveLabel(document, otpInput)}`))) {
          otpInput.setAttribute('data-robin-email-otp-role', 'input');
          otpSubmits[0].setAttribute('data-robin-email-otp-role', 'submit');
          emailOtpVerified = true;
          emailVerification = { present: true, verified: true, ambiguous: false, hasOtpInput: true, waitingForLinkOnly: false };
        } else {
          emailVerification = { present: true, verified: false, ambiguous: true, hasOtpInput: true, waitingForLinkOnly: false };
        }
      } else if (otpInputCandidates.length > 1) {
        emailVerification = { present: true, verified: false, ambiguous: true, hasOtpInput: true, waitingForLinkOnly: false };
      } else if (
        /verify\s*(?:your\s*)?e-?mail|confirm\s*(?:your\s*)?e-?mail|check\s*(?:your\s*)?(?:e-?mail|inbox)|sent\s*(?:a|an|you)\s*(?:.*?)(?:verification\s*(?:link|e-?mail)|magic\s*link)/i.test(bodyText)
        && controls.length === 0
      ) {
        emailVerification = { present: true, verified: true, ambiguous: false, hasOtpInput: false, waitingForLinkOnly: true };
      }
    }

    const genericMfaPrompt = /one-time\s*(code|passcode)|enter\s*(the\s*)?(otp|verification\s*code)/i.test(bodyText);
    const mfaPresent = authenticatorMfaPresent || (genericMfaPrompt && !emailContextHint && !emailOtpVerified);

    let loginControls = null;
    let signupControls = null;
    let loginWallPresent = false;
    let signupWallPresent = false;

    if (passwordInputs.length >= 1 && passwordInputs.length <= 2) {
      const pw0 = passwordInputs[0];
      const authForm = pw0.closest('form') || pw0.parentElement?.closest('div, section, main') || document.body;
      const allPwInSameForm = passwordInputs.every((pw) => authForm.contains(pw));
      const candidateUsers = allPwInSameForm
        ? Array.from(authForm.querySelectorAll('input[type="email"], input[type="text"], input:not([type])'))
            .filter((el) => !passwordInputs.includes(el) && isElementVisible(el) && !hasTrapMarkers(el))
            .filter((el) => {
              const sig = `${el.type || ''} ${el.autocomplete || ''} ${el.name || ''} ${el.id || ''} ${el.placeholder || ''} ${resolveLabel(document, el)}`.toLowerCase();
              return /email|user|login|account|username/.test(sig);
            })
        : [];
      const allButtonsInForm = allPwInSameForm
        ? Array.from(authForm.querySelectorAll('button[type="submit"], input[type="submit"], button'))
            .filter((btn) => isElementVisible(btn) && !btn.disabled)
        : [];
      const signupButtons = allButtonsInForm.filter((btn) => {
        const text = clean(btn.tagName === 'INPUT' ? btn.value : btn.textContent);
        return /\b(?:sign\s*up|create\s*(?:an?\s*)?account|register|get\s*started|join)\b/i.test(text)
          && !/\b(?:sign\s*in|log\s*in)\b/i.test(text);
      });
      const loginSubmits = allButtonsInForm.filter((btn) => {
        const text = clean(btn.tagName === 'INPUT' ? btn.value : btn.textContent);
        return btn.getAttribute('type') === 'submit' || /^(sign\s*in|log\s*in|continue|next)$/i.test(text);
      });
      const headingText = clean(Array.from(authForm.querySelectorAll('h1, h2, h3, h4, legend')).map((h) => h.textContent).join(' ')).toLowerCase();
      const formHeadingIsSignup = /\b(?:create\s*(?:an?\s*)?account|sign\s*up|register|create\s*profile)\b/i.test(headingText)
        && !/\b(?:sign\s*in|log\s*in)\b/i.test(headingText);
      const formHasConfirmPw = passwordInputs.length === 2 && passwordInputs.some((pw) => {
        const sig = `${pw.name || ''} ${pw.id || ''} ${pw.placeholder || ''} ${pw.getAttribute('aria-label') || ''} ${resolveLabel(document, pw)}`.toLowerCase();
        return /confirm|re-?enter|retype|repeat|verify/.test(sig);
      });
      const signupSubmits = signupButtons.length === 1
        ? signupButtons
        : ((formHeadingIsSignup || formHasConfirmPw) ? loginSubmits : []);

      const isSignupForm = allPwInSameForm && candidateUsers.length === 1 && signupSubmits.length === 1
        && (signupButtons.length === 1 || formHeadingIsSignup || formHasConfirmPw);

      if (isSignupForm) {
        const emailInput = candidateUsers[0];
        let primaryPw = pw0;
        let confirmPw = null;
        if (passwordInputs.length === 2) {
          const idxConfirm = passwordInputs.findIndex((pw) => /confirm|re-?enter|retype|repeat|verify/.test(
            `${pw.name || ''} ${pw.id || ''} ${pw.placeholder || ''} ${pw.getAttribute('aria-label') || ''} ${resolveLabel(document, pw)}`.toLowerCase()
          ));
          if (idxConfirm === 0) {
            confirmPw = passwordInputs[0];
            primaryPw = passwordInputs[1];
          } else {
            primaryPw = passwordInputs[0];
            confirmPw = passwordInputs[1];
          }
          confirmPw.setAttribute('data-robin-signup-role', 'confirm-password');
        }
        emailInput.setAttribute('data-robin-signup-role', 'email');
        primaryPw.setAttribute('data-robin-signup-role', 'password');
        signupSubmits[0].setAttribute('data-robin-signup-role', 'submit');

        const extraNameInputs = Array.from(authForm.querySelectorAll('input[type="text"], input:not([type])'))
          .filter((el) => el !== emailInput && isElementVisible(el) && !hasTrapMarkers(el));
        let hasFullName = false;
        let hasFirstName = false;
        let hasLastName = false;
        for (const el of extraNameInputs) {
          const sig = `${el.name || ''} ${el.id || ''} ${el.placeholder || ''} ${resolveLabel(document, el)}`.toLowerCase();
          if (/first\s*name|given\s*name/.test(sig) && !hasFirstName) {
            el.setAttribute('data-robin-signup-role', 'first-name');
            hasFirstName = true;
          } else if (/last\s*name|family\s*name|surname/.test(sig) && !hasLastName) {
            el.setAttribute('data-robin-signup-role', 'last-name');
            hasLastName = true;
          } else if (/full\s*name|your\s*name|\bname\b/.test(sig) && !/company|user/.test(sig) && !hasFullName) {
            el.setAttribute('data-robin-signup-role', 'full-name');
            hasFullName = true;
          }
        }
        signupControls = {
          verified: true,
          ambiguous: false,
          hasConfirmPassword: Boolean(confirmPw),
          hasFullName,
          hasFirstName,
          hasLastName,
        };
        signupWallPresent = true;
      } else if (passwordInputs.length === 1) {
        loginWallPresent = true;
        if (candidateUsers.length === 1 && loginSubmits.length === 1) {
          candidateUsers[0].setAttribute('data-robin-login-role', 'username');
          pw0.setAttribute('data-robin-login-role', 'password');
          loginSubmits[0].setAttribute('data-robin-login-role', 'submit');
          loginControls = { verified: true, ambiguous: false };
        } else {
          loginControls = { verified: false, ambiguous: true };
        }
      } else {
        loginWallPresent = true;
        loginControls = { verified: false, ambiguous: true };
      }
    } else if (passwordInputs.length > 2) {
      loginWallPresent = true;
      loginControls = { verified: false, ambiguous: true };
    } else if (/sign in to continue|log in to apply|please log in before applying/i.test(bodyText)) {
      loginWallPresent = true;
      loginControls = { verified: false, ambiguous: true };
    }

    let authSwitchSignupSelector = null;
    let authSwitchLoginSelector = null;
    for (const el of Array.from(document.querySelectorAll('a, button, [role="button"]'))) {
      if (!isElementVisible(el) || hasTrapMarkers(el)) continue;
      if (el.getAttribute('data-robin-login-role') || el.getAttribute('data-robin-signup-role')) continue;
      const txt = clean(el.textContent);
      if (!authSwitchSignupSelector && /^(create\s*(an?\s*)?account|sign\s*up|register|don'?t\s*have\s*an\s*account\??\s*sign\s*up)$/i.test(txt)) {
        el.setAttribute('data-robin-auth-switch', 'signup');
        authSwitchSignupSelector = '[data-robin-auth-switch="signup"]';
      } else if (!authSwitchLoginSelector && /^(sign\s*in|log\s*in|already\s*have\s*an\s*account\??\s*(?:sign|log)\s*in)$/i.test(txt)) {
        el.setAttribute('data-robin-auth-switch', 'login');
        authSwitchLoginSelector = '[data-robin-auth-switch="login"]';
      }
    }

    const activeStepEl = document.querySelector('[data-step], [aria-current="step"], .step-indicator');
    const stepText = clean(activeStepEl?.textContent || '');

    return {
      url: location.href,
      formCount: document.querySelectorAll('form').length,
      crossOriginFrames,
      openShadowRootCount,
      closedShadowHosts: Array.from(closedShadowHosts),
      controls,
      applyRevealButton,
      nextButton,
      submitButton,
      loginControls,
      signupControls,
      emailVerification,
      authSwitchSignupSelector,
      authSwitchLoginSelector,
      validationErrors: allErrors,
      validationErrorDetails: errorDetails,
      stepHint: stepText,
      securitySignals: {
        captchaPresent,
        mfaPresent,
        loginWallPresent,
        signupWallPresent,
        emailVerificationPresent: emailVerification.present,
      },
    };
  });
}

export function isArtifactCompatibleWithAccept(acceptAttr, contentType = '', filePathOrName = '') {
  const raw = String(acceptAttr ?? '').trim();
  if (!raw || raw === '*/*') return true;
  const tokens = raw.split(',').map((t) => t.trim().toLowerCase()).filter(Boolean);
  if (tokens.length === 0) return true;
  const mime = String(contentType || '').trim().toLowerCase();
  const ext = path.extname(String(filePathOrName || '')).toLowerCase();
  const inferredExt = ext || (mime === 'application/pdf' ? '.pdf' : mime.includes('wordprocessingml') ? '.docx' : '');
  const inferredMime = mime || (ext === '.pdf' ? 'application/pdf' : ext === '.docx' ? 'application/vnd.openxmlformats-officedocument.wordprocessingml.document' : ext === '.txt' ? 'text/plain' : '');
  for (const token of tokens) {
    if (token === '*/*') return true;
    if (token.startsWith('.')) {
      if (inferredExt && inferredExt === token) return true;
    } else if (token.endsWith('/*')) {
      const prefix = token.slice(0, -1);
      if (inferredMime && inferredMime.startsWith(prefix)) return true;
    } else if (inferredMime && inferredMime === token) {
      return true;
    }
  }
  return false;
}

/**
 * Discovers portal-mounted options for dynamic `[role="combobox"]` widgets whose
 * listbox is only mounted in the DOM upon interaction, closing the popup afterward.
 */
export async function resolveControlLocator(page, selector, frameIndex = 0) {
  const main = page.locator(selector);
  if ((frameIndex ?? 0) === 0 || (await main.count().catch(() => 0)) > 0) return main;
  if (typeof page.frames === 'function') {
    for (const frame of page.frames()) {
      if (frame === page.mainFrame?.()) continue;
      const candidate = frame.locator(selector);
      if ((await candidate.count().catch(() => 0)) > 0) return candidate;
    }
  }
  return main;
}

export async function hydrateDynamicComboboxOptions(page, inspected) {
  if (!inspected || !Array.isArray(inspected.controls)) return inspected;
  const candidates = inspected.controls.filter(
    (c) => !c.typeahead
      && (c.role === 'combobox' || c.htmlType === 'combobox')
      && (!Array.isArray(c.rawOptions) || c.rawOptions.length === 0)
  ).slice(0, 15);
  for (const control of candidates) {
    const loc = await resolveControlLocator(page, `[data-robin-control-id="${Number(control.controlId)}"]`, control.frameIndex);
    if (await loc.count() === 0) continue;
    try {
      await loc.click({ timeout: 2000 });
      await page.waitForTimeout(80);
      const discovered = await loc.evaluate((trigger, ariaControls) => {
        const doc = trigger.ownerDocument || document;
        const win = doc.defaultView || window;
        const clean = (s) => String(s ?? '').replace(/[\u0000-\u001F\u007F]/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 300);
        let scope = ariaControls ? doc.getElementById(ariaControls) : null;
        if (!scope) {
          scope = trigger.parentElement?.querySelector('[role="listbox"]') || null;
        }
        const roots = scope
          ? [scope]
          : Array.from(doc.querySelectorAll('[role="listbox"]')).filter((el) => {
              const st = win.getComputedStyle(el);
              return st.display !== 'none' && st.visibility !== 'hidden';
            });
        const items = [];
        for (const r of roots) {
          for (const opt of Array.from(r.querySelectorAll('[role="option"], option, li'))) {
            const label = clean(opt.textContent);
            const value = clean(opt.getAttribute('data-value') || label);
            if (label) items.push({ value, label });
          }
        }
        return items;
      }, control.ariaControls || '');
      if (Array.isArray(discovered) && discovered.length > 0) {
        control.rawOptions = discovered;
        control.options = discovered.map((o) => o.label);
      }
    } catch {
      // keep empty options if widget does not open interactively
    } finally {
      await page.keyboard.press('Escape').catch(() => {});
      const stillOpen = await loc.getAttribute('aria-expanded').catch(() => null);
      if (stillOpen === 'true') {
        await loc.click({ timeout: 1000 }).catch(() => {});
      }
    }
  }
  return inspected;
}

function isProtectedDemographic(normalized) {
  for (const marker of [
    'gender', 'transgender', 'sexual orientation', 'disability', 'neurodivergent',
    'veteran', 'race', 'ethnic', 'hispanic', 'latino', 'pronoun', 'marital',
  ]) {
    if (normalized.includes(marker)) return true;
  }
  return false;
}

function isSensitiveLegal(normalized) {
  return /authorized to work|authorised to work|legally authorized|legally authorised|work authorization|work authorisation|right to work|sponsorship|visa/.test(normalized);
}

function splitNameDeterministic(displayName) {
  if (!displayName || typeof displayName !== 'string') return { deterministic: false };
  const tokens = displayName.trim().split(/\s+/).filter(Boolean);
  if (tokens.length !== 2) return { deterministic: false };
  return { deterministic: true, firstName: tokens[0], lastName: tokens[1] };
}

// Exact match only, ignoring case and runs of whitespace ("New  York" is "New York"), never a partial match.
const optionKey = (s) => String(s ?? '').replace(/\s+/g, ' ').trim().toLowerCase();

function resolveOptionValue(control, answerText) {
  const target = optionKey(answerText);
  if (!target) return null;
  for (const opt of control.rawOptions ?? []) {
    if (optionKey(opt.label) === target || optionKey(opt.value) === target) {
      return opt.value || opt.label;
    }
  }
  for (const rOpt of control.radioOptions ?? []) {
    if (optionKey(rOpt.label) === target || optionKey(rOpt.value) === target) {
      return rOpt.controlId;
    }
  }
  return null;
}

/**
 * Stage 3I Phase 8: Legal declarations, certifications, accuracy attestations,
 * terms/privacy acknowledgements, and background-check consent controls MUST
 * never be auto-checked or auto-answered under standing or assisted automation.
 * When required, they emit a {@code PROHIBITED_DECLARATION} required gap that
 * halts autonomous submission for explicit human review.
 */
export function isProhibitedDeclaration(normalizedLabel, control = {}) {
  const hay = normalizeQuestionLabel(
    `${normalizedLabel || ''} ${control?.ariaLabel || ''} ${control?.nameAttr || ''} ${control?.idAttr || ''}`
  );
  if (!hay) return false;
  return /\b(i\s+(hereby\s+)?(certify|declare|attest|affirm|acknowledge|agree|consent|confirm)|under\s+penalty|true\s+and\s+(accurate|complete)|accurate\s+and\s+complete|background\s+check|criminal\s+(record|history|background)|terms\s+(of\s+(use|service)|and\s+conditions)|privacy\s+(policy|notice)|candidate\s+declaration|e-?signature|digital\s+signature)\b/.test(hay);
}

/**
 * Pure deterministic planner over inspected DOM controls + verified candidate package.
 * Never fabricates data, never falls back on guessed EEO/sponsorship answers,
 * never trusts draft answers, and preserves explicit required gaps for candidate input.
 */
export function planUniversalControls(inspected, pkg = {}) {
  const facts = pkg.profileFacts ?? {};
  const confirmedAnswers = Array.isArray(pkg.confirmedAnswers) ? pkg.confirmedAnswers : [];
  const answerMap = new Map();
  for (const a of confirmedAnswers) {
    const key = normalizeQuestionLabel(a.questionText);
    if (key && typeof a.answerText === 'string' && a.answerText.trim()) {
      answerMap.set(key, a);
    }
  }

  const actions = [];
  const uploads = [];
  const filled = [];
  const requiredGaps = [];
  const skippedOptional = [];
  const unsupported = [];

  for (const control of inspected.controls ?? []) {
    const htmlType = (control.htmlType || 'text').toLowerCase();
    const label = sanitizeDomText(control.label);
    const normalizedLabel = normalizeQuestionLabel(label);
    const combined = normalizeQuestionLabel(
      `${label} ${control.ariaLabel || ''} ${control.placeholder || ''} ${control.nameAttr || ''} ${control.idAttr || ''}`
    );

    if (htmlType === 'password' || /password|one-time|verification code|\botp\b|captcha/.test(combined)) {
      throw new UniversalHardStopError('UNIVERSAL_AUTH_OR_SECURITY_CONTROL', { label });
    }

    if (isProtectedDemographic(normalizedLabel) || isProtectedDemographic(combined)) {
      unsupported.push({ key: normalizedLabel || control.controlId, label, reason: 'Protected/EEO field is never auto-filled' });
      continue;
    }

    if (isProhibitedDeclaration(normalizedLabel, control)) {
      if (control.required) {
        requiredGaps.push({
          questionKey: control.nameAttr || control.idAttr || `declaration_${control.controlId}`,
          questionText: label || control.nameAttr || control.idAttr || `Declaration ${control.controlId}`,
          htmlType,
          requiredState: 'REQUIRED',
          category: 'PROHIBITED_DECLARATION',
          prohibitedDeclaration: true,
          options: control.options ?? [],
          reason: 'Legal certification / declaration requires explicit candidate review and halts autonomous submission',
        });
      } else {
        unsupported.push({
          key: normalizedLabel || control.controlId,
          label,
          category: 'PROHIBITED_DECLARATION',
          reason: 'Optional legal declaration is never auto-checked',
        });
      }
      continue;
    }

    if (htmlType === 'file') {
      const isCover = /cover|letter/.test(combined);
      const isResume = !isCover && (/resume|cv|curriculum/.test(combined) || !combined);
      if (isCover) {
        if (pkg.coverLetter?.path) {
          if (!isArtifactCompatibleWithAccept(control.accept, pkg.coverLetter.contentType, pkg.coverLetter.filename || pkg.coverLetter.path)) {
            if (control.required) {
              requiredGaps.push({
                questionKey: control.nameAttr || control.idAttr || `file_${control.controlId}`,
                questionText: label || 'Cover letter upload',
                htmlType: 'file',
                requiredState: 'REQUIRED',
                options: [],
                reason: `Prepared cover letter artifact does not match accepted format (${control.accept})`,
              });
            }
            uploads.push({ controlId: control.controlId, artifactKind: 'coverLetter', accept: control.accept || '', filesAttached: control.filesAttached || 0, label, rejectedByAccept: true });
          } else {
            uploads.push({ controlId: control.controlId, artifactKind: 'coverLetter', accept: control.accept || '', filesAttached: control.filesAttached || 0, label, customTrigger: Boolean(control.customTrigger) });
          }
        } else if (control.required) {
          requiredGaps.push({
            questionKey: control.nameAttr || control.idAttr || `file_${control.controlId}`,
            questionText: label || 'Cover letter upload',
            htmlType: 'file',
            requiredState: 'REQUIRED',
            options: [],
            reason: 'Required cover letter artifact is missing',
          });
        }
        continue;
      }
      if (isResume) {
        if (pkg.cv?.path) {
          if (!isArtifactCompatibleWithAccept(control.accept, pkg.cv.contentType, pkg.cv.filename || pkg.cv.path)) {
            if (control.required) {
              requiredGaps.push({
                questionKey: control.nameAttr || control.idAttr || `file_${control.controlId}`,
                questionText: label || 'Resume / CV upload',
                htmlType: 'file',
                requiredState: 'REQUIRED',
                options: [],
                reason: `Prepared CV artifact does not match accepted format (${control.accept})`,
              });
            }
            uploads.push({ controlId: control.controlId, artifactKind: 'cv', accept: control.accept || '', filesAttached: control.filesAttached || 0, label, rejectedByAccept: true });
          } else {
            uploads.push({ controlId: control.controlId, artifactKind: 'cv', accept: control.accept || '', filesAttached: control.filesAttached || 0, label, customTrigger: Boolean(control.customTrigger) });
          }
        } else if (control.required) {
          requiredGaps.push({
            questionKey: control.nameAttr || control.idAttr || `file_${control.controlId}`,
            questionText: label || 'Resume / CV upload',
            htmlType: 'file',
            requiredState: 'REQUIRED',
            options: [],
            reason: 'Reviewed CV artifact is missing',
          });
        }
        continue;
      }
      if (control.required) {
        requiredGaps.push({
          questionKey: control.nameAttr || control.idAttr || `file_${control.controlId}`,
          questionText: label || 'Document upload',
          htmlType: 'file',
          requiredState: 'REQUIRED',
          options: [],
          reason: 'Unsupported required file upload requires candidate action',
        });
      }
      continue;
    }

    // Confirmed Q&A exact match takes highest priority (including authorized legal/work-auth questions)
    const confirmed = normalizedLabel ? answerMap.get(normalizedLabel) : null;
    if (confirmed) {
      if (htmlType === 'select' || htmlType === 'combobox') {
        const matchedOption = resolveOptionValue(control, confirmed.answerText);
        if (!matchedOption) {
          if (control.required) {
            requiredGaps.push({
              questionKey: control.nameAttr || control.idAttr || `q_${control.controlId}`,
              questionText: label,
              htmlType,
              requiredState: 'REQUIRED',
              options: control.options ?? [],
              reason: 'Confirmed answer does not match any form option',
            });
          }
          continue;
        }
        actions.push({ controlId: control.controlId, kind: 'select', value: matchedOption, label, source: confirmed.source || 'application_answers' });
        filled.push(label);
        continue;
      }
      if (htmlType === 'radio') {
        const matchedControlId = resolveOptionValue(control, confirmed.answerText);
        if (!matchedControlId) {
          if (control.required) {
            requiredGaps.push({
              questionKey: control.nameAttr || control.idAttr || `q_${control.controlId}`,
              questionText: label,
              htmlType: 'radio',
              requiredState: 'REQUIRED',
              options: control.options ?? [],
              reason: 'Confirmed answer does not match radio options',
            });
          }
          continue;
        }
        actions.push({ controlId: matchedControlId, kind: 'radio', value: confirmed.answerText, label, source: confirmed.source || 'application_answers' });
        filled.push(label);
        continue;
      }
      if (htmlType === 'checkbox') {
        const truthy = /^(yes|true|1|agree|confirm|checked)$/i.test(confirmed.answerText.trim());
        actions.push({ controlId: control.controlId, kind: 'checkbox', checked: truthy, label, source: confirmed.source || 'application_answers' });
        filled.push(label);
        continue;
      }
      actions.push({ controlId: control.controlId, kind: 'fill', value: confirmed.answerText, label, source: confirmed.source || 'application_answers' });
      filled.push(label);
      continue;
    }

    if (isSensitiveLegal(normalizedLabel)) {
      if (control.required) {
        requiredGaps.push({
          questionKey: control.nameAttr || control.idAttr || `legal_${control.controlId}`,
          questionText: label,
          htmlType,
          requiredState: 'REQUIRED',
          options: control.options ?? [],
          reason: 'Work authorization / sponsorship requires candidate confirmation',
        });
      }
      continue;
    }

    // Verified profile facts (only when not a custom question/unrecognized)
    let matchedFact = null;
    let source = null;
    if (/first\s*name|given\s*name|forename/.test(combined)) {
      const split = splitNameDeterministic(facts.fullName);
      if (facts.firstName) { matchedFact = facts.firstName; source = 'profileFacts.firstName'; }
      else if (split.deterministic) { matchedFact = split.firstName; source = 'profileFacts.fullName'; }
    } else if (/last\s*name|family\s*name|surname/.test(combined)) {
      const split = splitNameDeterministic(facts.fullName);
      if (facts.lastName) { matchedFact = facts.lastName; source = 'profileFacts.lastName'; }
      else if (split.deterministic) { matchedFact = split.lastName; source = 'profileFacts.fullName'; }
    } else if (!/company|employer|school|university|manager|referral/.test(combined)
        && (/full\s*name|your\s*name|\bname\b/.test(combined))) {
      matchedFact = facts.fullName || null;
      source = 'profileFacts.fullName';
    } else if (htmlType === 'email' || /\be-?mail\b/.test(combined)) {
      matchedFact = facts.email || null;
      source = 'profileFacts.email';
    } else if (htmlType === 'tel' || /phone|mobile|telephone/.test(combined)) {
      matchedFact = facts.phone || null;
      source = 'profileFacts.phone';
    } else if (/linkedin/.test(combined)) {
      matchedFact = facts.linkedin || null;
      source = 'profileFacts.linkedin';
    } else if (/github/.test(combined)) {
      matchedFact = facts.github || null;
      source = 'profileFacts.github';
    } else if (/portfolio|website|personal\s*site/.test(combined)) {
      matchedFact = facts.portfolio || null;
      source = 'profileFacts.portfolio';
    } else if (/\bcity\b|\blocation\b|current\s*location|where\s*are\s*you\s*based/.test(combined)) {
      matchedFact = facts.location || null;
      source = 'profileFacts.location';
    } else if (control.tagName === 'textarea' && /cover\s*letter/.test(combined)) {
      matchedFact = facts.coverLetterText || null;
      source = 'profileFacts.coverLetterText';
    }

    if (matchedFact && String(matchedFact).trim()) {
      if (htmlType === 'select' || htmlType === 'radio' || htmlType === 'combobox') {
        const resolved = resolveOptionValue(control, matchedFact);
        if (resolved) {
          actions.push({
            controlId: htmlType === 'radio' ? resolved : control.controlId,
            kind: htmlType === 'radio' ? 'radio' : 'select',
            value: htmlType === 'radio' ? matchedFact : resolved,
            label,
            source,
          });
          filled.push(label);
          continue;
        }
      } else if (htmlType !== 'checkbox') {
        actions.push({ controlId: control.controlId, kind: 'fill', value: String(matchedFact), label, source });
        filled.push(label);
        continue;
      }
    }

    if (control.required) {
      requiredGaps.push({
        questionKey: control.nameAttr || control.idAttr || `q_${normalizedLabel.replace(/[^a-z0-9]+/g, '_').slice(0, 48) || control.controlId}`,
        questionText: label || control.nameAttr || control.idAttr || `Required field ${control.controlId}`,
        htmlType,
        requiredState: 'REQUIRED',
        options: control.options ?? [],
        reason: 'Unknown required field without confirmed answer or verified fact',
      });
    } else {
      skippedOptional.push(label || control.controlId);
    }
  }

  return { actions, uploads, filled, requiredGaps, skippedOptional, unsupported };
}

const SELECTION_VERIFY_TIMEOUT_MS = 1500;

/**
 * Picks the option of a custom combobox exactly matching `targetText` (label or data-value), and only inside the
 * listbox this combobox opened: its live aria-controls/aria-owns target or its own sibling listbox, else the single
 * listbox rendered on the page. Keep-mounted dropdowns (Element UI, MUI keepMounted, ...) leave every question's
 * listbox in the DOM, hidden; searching all of them clicked the first match in document order, which could be
 * another question's hidden "Yes". Unrendered or disabled options are never clicked, and any ambiguity picks nothing.
 */
async function pickComboboxOption(loc, targetText, { click = true } = {}) {
  return loc.evaluate((el, { target, click }) => {
    const clean = (s) => String(s ?? '').replace(/[\u0000-\u001F\u007F]/g, ' ').replace(/\s+/g, ' ').trim();
    const rendered = (n) => n.getClientRects().length > 0
      && !['hidden', 'collapse'].includes(window.getComputedStyle(n).visibility)
      && !n.closest('[aria-hidden="true"], [hidden]');
    const root = el.getRootNode();
    const ariaId = el.getAttribute('aria-controls') || el.getAttribute('aria-owns');
    const own = (ariaId && (root.getElementById?.(ariaId) || document.getElementById(ariaId)))
      || el.parentElement?.querySelector('[role="listbox"]') || null;
    let container = own && rendered(own) ? own : null;
    if (!container) {
      const listboxes = new Set([
        ...Array.from(document.querySelectorAll('[role="listbox"]')),
        ...(root !== document && root.querySelectorAll ? Array.from(root.querySelectorAll('[role="listbox"]')) : []),
      ]);
      const open = Array.from(listboxes).filter(rendered);
      if (open.length !== 1) return { picked: false, reason: open.length ? 'AMBIGUOUS_LISTBOX' : 'NO_OPEN_LISTBOX', options: [] };
      container = open[0];
    }
    const roleOptions = Array.from(container.querySelectorAll('[role="option"]'));
    const all = roleOptions.length > 0 ? roleOptions : Array.from(container.querySelectorAll('option, li'));
    const options = all.filter((o) => rendered(o) && !o.disabled && o.getAttribute('aria-disabled') !== 'true');
    const labels = options.map((o) => clean(o.textContent)).filter(Boolean);
    const matches = options.filter((o) => clean(o.textContent).toLowerCase() === target
      || (clean(o.getAttribute('data-value')) && clean(o.getAttribute('data-value')).toLowerCase() === target));
    if (matches.length !== 1) {
      return { picked: false, reason: matches.length ? 'AMBIGUOUS_OPTION' : 'OPTION_NOT_FOUND', options: labels };
    }
    const chosen = matches[0];
    const picked = { label: clean(chosen.textContent).toLowerCase(), value: clean(chosen.getAttribute('data-value')).toLowerCase() };
    if (!click) return { picked: false, found: true, expected: picked, options: labels };
    chosen.click();
    return { picked: true, expected: picked, options: labels };
  }, { target: targetText, click }, { timeout: 2000 }).catch(() => ({ picked: false, reason: 'WIDGET_UNAVAILABLE', options: [] }));
}

/** Case-insensitive, whitespace-collapsed form of an answer, as option labels are compared. */
const normalizeOptionText = (s) => String(s ?? '').replace(/[\u0000-\u001F\u007F]/g, ' ').replace(/\s+/g, ' ').trim().toLowerCase();

const TYPEAHEAD_SUGGESTION_TIMEOUT_MS = 4000;
const TYPEAHEAD_POLL_MS = 150;

/**
 * True for a text input that drives a suggestion popup: `<input role="combobox">` (React Select, MUI Autocomplete,
 * Headless UI, Downshift, ...) or an input with aria-autocomplete="list"/"both" (older React Select).
 */
async function isTypeaheadInput(loc) {
  return loc.evaluate((el) => el.tagName === 'INPUT'
    && ['text', 'search'].includes((el.type || 'text').toLowerCase())
    && ((el.getAttribute('role') || '').toLowerCase() === 'combobox'
      || ['list', 'both'].includes((el.getAttribute('aria-autocomplete') || '').toLowerCase())), undefined, { timeout: 1000 })
    .catch(() => false);
}

/**
 * Waits until the typeahead's own rendered suggestions settle on a definite answer: a single exact match (or several)
 * that stays the same across two consecutive polls, since async results may still be replacing stale ones. Returns
 * the last read-only pick result: `found`, an ambiguity, or the reason nothing matched by the deadline.
 */
async function waitForTypeaheadMatch(loc, target) {
  const deadline = Date.now() + TYPEAHEAD_SUGGESTION_TIMEOUT_MS;
  let previous = null;
  for (;;) {
    const result = await pickComboboxOption(loc, target, { click: false });
    const definite = result.found || result.reason === 'AMBIGUOUS_OPTION';
    const signature = JSON.stringify([result.found, result.reason, result.options]);
    if (definite && previous === signature) return result;
    previous = definite ? signature : null;
    if (Date.now() >= deadline) return result;
    await new Promise((resolve) => setTimeout(resolve, TYPEAHEAD_POLL_MS));
  }
}

/**
 * Typeahead / searchable dropdown: types the verified answer, waits for the suggestions the widget actually renders,
 * clicks only a single exact (case- and whitespace-insensitive) match in the input's own listbox, then blurs the input
 * and verifies the choice in the live DOM. Blurring first matters: the typed text alone equals the answer, and
 * widgets that did not take the option (React Select, MUI clearOnBlur) drop it on blur. Anything else is a gap, and
 * typed text that was not committed is cleared rather than left behind as free text.
 */
async function applyTypeaheadSelection(page, loc, action) {
  const target = normalizeOptionText(action.value);
  const typed = String(action.value ?? '').replace(/\s+/g, ' ').trim();
  let result = { picked: false, reason: 'WIDGET_NOT_OPENED', options: [] };
  const opened = target !== '' && await loc.click({ timeout: 5000 }).then(() => true).catch(() => false);
  if (opened) {
    const editable = await loc.isEditable({ timeout: 1000 }).catch(() => false);
    const entered = !editable || await loc.fill('', { timeout: 5000 })
      .then(() => loc.pressSequentially(typed, { delay: 25, timeout: 5000 + typed.length * 50 }))
      .then(() => true).catch(() => false);
    if (entered) {
      result = await waitForTypeaheadMatch(loc, target);
      if (result.found) result = await pickComboboxOption(loc, target);
    } else {
      result = { picked: false, reason: 'TEXT_NOT_ENTERED', options: [] };
    }
  }
  await loc.blur({ timeout: 1000 }).catch(() => {});
  const reflected = result.picked && await waitForSelectionReflected(loc, result.expected);
  if (reflected) return null;
  await loc.focus({ timeout: 1000 }).catch(() => {});
  await page.keyboard.press('Escape').catch(() => {});
  if (await loc.isEditable({ timeout: 1000 }).catch(() => false)) {
    const leftover = await loc.inputValue({ timeout: 1000 }).catch(() => '');
    if (leftover && normalizeOptionText(leftover) === target) await loc.fill('', { timeout: 2000 }).catch(() => {});
  }
  await loc.blur({ timeout: 1000 }).catch(() => {});
  return selectionGap(loc, action, 'combobox', result.options ?? [], result.picked ? 'NOT_REFLECTED' : result.reason);
}

/**
 * True when the live DOM shows the chosen option: a native select's selected option; for a custom combobox its own
 * value, data-value or visible text, or, inside the widget's own wrapper (never past another control), a hidden
 * input value or a displayed leaf element (react-select's single value). Question labels and listbox contents never
 * count as a reflection.
 */
async function isSelectionReflected(loc, expected) {
  return loc.evaluate((el, exp) => {
    const norm = (s) => String(s ?? '').replace(/[\u0000-\u001F\u007F]/g, ' ').replace(/\s+/g, ' ').trim().toLowerCase();
    const hit = (s) => {
      const n = norm(s);
      return n !== '' && (n === exp.label || (exp.value !== '' && n === exp.value));
    };
    if (el.tagName === 'SELECT') return Array.from(el.selectedOptions).some((o) => hit(o.value) || hit(o.textContent));
    if ((el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') && hit(el.value)) return true;
    if (hit(el.getAttribute('data-value'))) return true;
    const NOT_A_VALUE = '[role="listbox"], [role="option"], option, select, datalist, script, style, template';
    if (el.tagName !== 'INPUT' && el.tagName !== 'TEXTAREA') {
      const clone = el.cloneNode(true);
      clone.querySelectorAll(`${NOT_A_VALUE}, input, textarea`).forEach((n) => n.remove());
      if (hit(clone.textContent)) return true;
    }
    const root = el.getRootNode();
    const labelEls = (el.getAttribute('aria-labelledby') || '').split(/\s+/).filter(Boolean)
      .map((id) => root.getElementById?.(id) || document.getElementById(id)).filter(Boolean);
    const rendered = (n) => n.getClientRects().length > 0 && window.getComputedStyle(n).visibility !== 'hidden';
    let wrapper = el.parentElement;
    for (let depth = 0; wrapper && depth < 4; depth += 1, wrapper = wrapper.parentElement) {
      if (wrapper.tagName === 'FORM' || wrapper.tagName === 'BODY') break;
      if (Array.from(wrapper.querySelectorAll('[data-robin-control-id]')).some((n) => n !== el && !el.contains(n))) break;
      if (Array.from(wrapper.querySelectorAll('input[type="hidden"]')).some((h) => hit(h.value))) return true;
      for (const n of Array.from(wrapper.querySelectorAll('*'))) {
        if (n === el || el.contains(n) || n.children.length > 0 || n.closest(NOT_A_VALUE) || !rendered(n)) continue;
        const label = n.closest('label');
        if ((label && !label.contains(el)) || labelEls.some((l) => l.contains(n))) continue;
        if (hit(n.textContent)) return true;
      }
    }
    return false;
  }, expected, { timeout: 1000 }).catch(() => false);
}

async function waitForSelectionReflected(loc, expected) {
  const deadline = Date.now() + SELECTION_VERIFY_TIMEOUT_MS;
  for (;;) {
    if (await isSelectionReflected(loc, expected)) return true;
    if (Date.now() >= deadline) return false;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
}

async function selectionGap(loc, action, htmlType, options, reason) {
  const ids = await loc.evaluate((el) => ({ name: el.getAttribute('name') || '', id: el.id || '' }), undefined, { timeout: 1000 })
    .catch(() => ({ name: '', id: '' }));
  const clean = (s) => sanitizeDomText(s);
  return {
    controlId: action.controlId,
    questionKey: clean(ids.name) || clean(ids.id) || `q_${action.controlId}`,
    questionText: action.label,
    htmlType,
    requiredState: 'REQUIRED',
    category: 'SELECTION_NOT_REFLECTED',
    options,
    reason: `The chosen option is not reflected in the live form (${reason}), so the field is not filled`,
  };
}

/**
 * Executes planned DOM actions & SHA-256 verified file uploads strictly via data-robin-control-id.
 *
 * A `fill` or `select` action on a typeahead input (`<input role="combobox">`, aria-autocomplete list/both) types the
 * answer and selects a single exact rendered suggestion (see applyTypeaheadSelection); it is never left as free text.
 *
 * Every `select` action is verified against the live DOM afterwards. One that is not reflected (the option was
 * missing, ambiguous, refused or reverted by the widget, or the control vanished) is returned in `selectionGaps` as
 * a REQUIRED gap; the caller must report it and must not count the field as filled.
 */
export async function applyUniversalControlActions(page, planned, pkg, { artifactDir } = {}) {
  const selectionGaps = [];
  for (const action of planned.actions ?? []) {
    const selector = `[data-robin-control-id="${Number(action.controlId)}"]`;
    const loc = await resolveControlLocator(page, selector, action.frameIndex ?? 1);
    if (await loc.count() === 0) {
      if (action.kind === 'select') {
        selectionGaps.push(await selectionGap(loc, action, 'combobox', [], 'CONTROL_NOT_FOUND'));
      }
      continue;
    }
    if ((action.kind === 'fill' || action.kind === 'select') && await isTypeaheadInput(loc)) {
      // A typeahead is never filled as free text: the answer must be one of the suggestions the widget renders.
      const gap = await applyTypeaheadSelection(page, loc, action);
      if (gap) selectionGaps.push(gap);
    } else if (action.kind === 'fill') {
      await loc.fill(String(action.value));
    } else if (action.kind === 'select') {
      const tag = await loc.evaluate((el) => el.tagName.toLowerCase()).catch(() => 'select');
      const target = String(action.value).trim();
      if (tag === 'select') {
        const selected = await loc.selectOption(target, { timeout: 5000 }).then(() => true).catch(() => false);
        const expected = { label: target.toLowerCase(), value: target.toLowerCase() };
        if (!selected || !(await waitForSelectionReflected(loc, expected))) {
          const options = await loc.evaluate((el) => Array.from(el.options)
            .filter((o) => !o.disabled && String(o.value ?? '') !== '')
            .map((o) => String(o.textContent ?? '').replace(/\s+/g, ' ').trim())
            .filter((l) => l && !/^(select|choose|please\s+select)\b/i.test(l))).catch(() => []);
          selectionGaps.push(await selectionGap(loc, action, 'select', options, selected ? 'NOT_REFLECTED' : 'OPTION_NOT_SELECTABLE'));
        }
      } else {
        const alreadyOpen = await loc.getAttribute('aria-expanded').catch(() => null) === 'true';
        const opened = alreadyOpen || await loc.click({ timeout: 5000 }).then(() => true).catch(() => false);
        if (opened) {
          await page.locator('[role="option"]:visible').first().waitFor({ state: 'visible', timeout: 1000 }).catch(() => {});
        }
        const result = opened
          ? await pickComboboxOption(loc, normalizeOptionText(target))
          : { picked: false, reason: 'WIDGET_NOT_OPENED', options: [] };
        const reflected = result.picked && await waitForSelectionReflected(loc, result.expected);
        if (!reflected) {
          await page.keyboard.press('Escape').catch(() => {});
          selectionGaps.push(await selectionGap(loc, action, 'combobox', result.options ?? [], result.picked ? 'NOT_REFLECTED' : result.reason));
        }
      }
    } else if (action.kind === 'radio') {
      const tag = await loc.evaluate((el) => el.tagName.toLowerCase()).catch(() => 'input');
      if (tag === 'input') {
        await loc.check({ force: false });
      } else {
        await loc.click();
      }
    } else if (action.kind === 'checkbox') {
      const tag = await loc.evaluate((el) => el.tagName.toLowerCase()).catch(() => 'input');
      if (tag === 'input') {
        if (action.checked) await loc.check();
        else await loc.uncheck();
      } else {
        const isChecked = await loc.evaluate(
          (el) => el.getAttribute('aria-checked') === 'true' || el.getAttribute('data-state') === 'checked'
        ).catch(() => false);
        if (isChecked !== Boolean(action.checked)) {
          await loc.click();
        }
      }
    }
  }

  const uploadStates = { cv: 'NO_FIELD', coverLetter: 'NO_FIELD' };
  for (const up of planned.uploads ?? []) {
    const artifact = up.artifactKind === 'coverLetter' ? pkg.coverLetter : pkg.cv;
    if (!artifact?.path) {
      uploadStates[up.artifactKind] = 'NO_ARTIFACT';
      continue;
    }
    if (up.rejectedByAccept || !isArtifactCompatibleWithAccept(up.accept, artifact.contentType, artifact.filename || artifact.path)) {
      uploadStates[up.artifactKind] = 'REJECTED';
      continue;
    }
    const resolved = path.resolve(artifact.path);
    if (artifactDir && !isPathWithinRoot(resolved, artifactDir)) {
      throw new UniversalHardStopError('ARTIFACT_PATH_OUTSIDE_SANDBOX_DIR', { kind: up.artifactKind });
    }
    if (!fs.existsSync(resolved)) {
      throw new UniversalHardStopError('UNIVERSAL_ARTIFACT_MISSING', { kind: up.artifactKind });
    }
    if (artifact.sha256) {
      const actualSha = crypto.createHash('sha256').update(fs.readFileSync(resolved)).digest('hex');
      if (actualSha !== artifact.sha256) {
        throw new UniversalHardStopError('PACKAGE_CHECKSUM_MISMATCH', { kind: up.artifactKind });
      }
    }
    const selector = `[data-robin-control-id="${Number(up.controlId)}"]`;
    const loc = await resolveControlLocator(page, selector, up.frameIndex ?? 1);
    if (await loc.count() > 0) {
      await loc.setInputFiles(resolved);
      const expectedName = path.basename(resolved);
      const domVerified = await loc.evaluate(
        (el, baseName) => Boolean(el.files && el.files.length > 0 && Array.from(el.files).some((f) => f.name === baseName)),
        expectedName
      ).catch(() => false);
      uploadStates[up.artifactKind] = domVerified ? 'ATTACHED' : 'REJECTED';
    }
  }
  return { ...uploadStates, selectionGaps };
}
