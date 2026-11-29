/**
 * Stage 3F (Workstream D): one upload/artifact policy shared by the artifact
 * download path (worker.js) and the UNIVERSAL execution path (browser_worker.js).
 *
 * - A single 10 MiB ceiling, matching the existing Workday/Zoho/Ashby caps.
 * - The declared file type must match the file's actual leading bytes, so a
 *   renamed or corrupted file is rejected before it is ever attached.
 * - File names used on disk are reduced to a safe basename.
 */
import fs from 'node:fs';
import path from 'node:path';

export const MAX_UNIVERSAL_UPLOAD_BYTES = 10 * 1024 * 1024;

const PDF_MAGIC = Buffer.from('%PDF-', 'ascii');
const ZIP_MAGIC = Buffer.from([0x50, 0x4b, 0x03, 0x04]); // .docx is a ZIP container
const OLE_MAGIC = Buffer.from([0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1]); // legacy .doc
const RTF_MAGIC = Buffer.from('{\\rtf', 'ascii');

export function hasBinaryDocumentSignature(bytes) {
  const buf = Buffer.isBuffer(bytes) ? bytes : Buffer.from(bytes ?? []);
  if (buf.length === 0) return false;
  if (buf.includes(0)) return true;
  if (buf.length >= PDF_MAGIC.length && buf.subarray(0, PDF_MAGIC.length).equals(PDF_MAGIC)) return true;
  if (buf.length >= ZIP_MAGIC.length && buf.subarray(0, ZIP_MAGIC.length).equals(ZIP_MAGIC)) return true;
  if (buf.length >= OLE_MAGIC.length && buf.subarray(0, OLE_MAGIC.length).equals(OLE_MAGIC)) return true;
  if (buf.length >= RTF_MAGIC.length && buf.subarray(0, RTF_MAGIC.length).equals(RTF_MAGIC)) return true;
  return false;
}

export function isPathWithinRoot(filePath, rootDir) {
  const resolved = path.resolve(String(filePath ?? ''));
  const root = path.resolve(String(rootDir ?? ''));
  const rel = path.relative(root, resolved);
  return rel === '' || (!rel.startsWith('..' + path.sep) && rel !== '..' && !path.isAbsolute(rel));
}

export class ArtifactPolicyError extends Error {
  constructor(reason) {
    super(reason);
    this.name = 'ArtifactPolicyError';
    this.reason = reason;
  }
}

/** Declared format from content type or file extension: 'pdf' | 'docx' | 'doc' | 'text' | null. */
export function declaredFormat({ contentType, fileName } = {}) {
  const type = String(contentType ?? '').toLowerCase().split(';')[0].trim();
  if (type === 'application/pdf') return 'pdf';
  if (type === 'application/vnd.openxmlformats-officedocument.wordprocessingml.document') return 'docx';
  if (type === 'application/msword') return 'doc';
  if (type === 'text/plain' || type === 'text/markdown') return 'text';
  const ext = path.extname(String(fileName ?? '')).toLowerCase();
  if (ext === '.pdf') return 'pdf';
  if (ext === '.docx') return 'docx';
  if (ext === '.doc') return 'doc';
  if (ext === '.txt' || ext === '.md') return 'text';
  return null;
}

/** True when the bytes really are the declared format. */
export function signatureMatches(bytes, format) {
  const buf = Buffer.isBuffer(bytes) ? bytes : Buffer.from(bytes ?? []);
  switch (format) {
    case 'pdf': return buf.length >= PDF_MAGIC.length && buf.subarray(0, PDF_MAGIC.length).equals(PDF_MAGIC);
    case 'docx': return buf.length >= ZIP_MAGIC.length && buf.subarray(0, ZIP_MAGIC.length).equals(ZIP_MAGIC);
    case 'doc': return buf.length >= OLE_MAGIC.length && buf.subarray(0, OLE_MAGIC.length).equals(OLE_MAGIC);
    case 'text': {
      if (buf.includes(0)) return false;
      try {
        new TextDecoder('utf-8', { fatal: true }).decode(buf);
        return true;
      } catch {
        return false;
      }
    }
    default: return false;
  }
}

/**
 * Throws ArtifactPolicyError unless the artifact is within the size cap and its
 * bytes match its declared type. An undeclared/unknown type is rejected.
 */
export function assertArtifactAcceptable(bytes, { contentType, fileName, maxBytes = MAX_UNIVERSAL_UPLOAD_BYTES } = {}) {
  const length = Buffer.isBuffer(bytes) ? bytes.length : Buffer.byteLength(bytes ?? '');
  if (length === 0) throw new ArtifactPolicyError('ARTIFACT_EMPTY');
  if (length > maxBytes) throw new ArtifactPolicyError('ARTIFACT_TOO_LARGE');
  const format = declaredFormat({ contentType, fileName });
  if (!format) throw new ArtifactPolicyError('ARTIFACT_TYPE_UNSUPPORTED');
  if (!signatureMatches(bytes, format)) throw new ArtifactPolicyError('ARTIFACT_SIGNATURE_MISMATCH');
  return format;
}

/** A filesystem-safe basename: no directories, no traversal, no control or reserved characters. */
export function safeArtifactFileName(raw, fallback = 'document') {
  const base = path.basename(String(raw ?? '').replace(/\\/g, '/'));
  const cleaned = base.replace(/[\u0000-\u001f\u007f<>:"/\\|?*]/g, '_').replace(/^\.+/, '').slice(0, 120);
  return cleaned && cleaned !== '.' && cleaned !== '..' ? cleaned : fallback;
}

// Body types that are form data or text, never an opaque binary blob; protected documents and
// binary signatures are still caught regardless of Content-Type.
const TEXTUAL_BODY_TYPE_RE = /^(text\/|application\/(json|[a-z0-9.+-]*\+json|x-www-form-urlencoded|graphql|xml|[a-z0-9.+-]*\+xml)(;|\s|$))/;
const BODYLESS_UPLOAD_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);

function headerValue(headers, name) {
  if (!headers || typeof headers !== 'object') return '';
  const target = name.toLowerCase();
  if (Array.isArray(headers)) {
    const match = headers.find((h) => String(h?.name ?? '').toLowerCase() === target);
    return String(match?.value ?? '');
  }
  for (const [k, v] of Object.entries(headers)) {
    if (String(k).toLowerCase() === target) return String(v ?? '');
  }
  return '';
}

export function collectProtectedDocumentsFromPackage(pkg, artifactDir = null) {
  if (!pkg || typeof pkg !== 'object') return [];
  const candidates = [pkg.cv, pkg.coverLetter, pkg.coverLetterPdf].filter((a) => a?.path);
  const docs = [];
  for (const artifact of candidates) {
    try {
      const resolved = path.resolve(artifact.path);
      if (artifactDir && !isPathWithinRoot(resolved, artifactDir)) continue;
      if (!fs.existsSync(resolved)) continue;
      const bytes = fs.readFileSync(resolved);
      if (bytes.length > 0 && bytes.length <= MAX_UNIVERSAL_UPLOAD_BYTES) {
        docs.push(bytes);
      }
    } catch {
      // Missing or unreadable optional fixture
    }
  }
  return docs;
}

export function normalizeDocumentMatchers(protectedDocuments = []) {
  const list = Array.isArray(protectedDocuments) ? protectedDocuments : [...(protectedDocuments ?? [])];
  const matchers = [];
  for (const item of list) {
    if (item && Buffer.isBuffer(item.raw) && typeof item.text === 'string') {
      matchers.push(item);
      continue;
    }
    const raw = Buffer.isBuffer(item)
      ? item
      : (typeof item === 'string' ? Buffer.from(item, 'utf8')
        : (item && Buffer.isBuffer(item.bytes) ? item.bytes : null));
    if (!raw || raw.length === 0) continue;
    const text = !raw.includes(0) ? raw.toString('utf8').replace(/\r\n/g, '\n').trim() : '';
    const jsonEscaped = text.length >= 16 ? JSON.stringify(text).slice(1, -1) : '';
    const b64 = raw.length >= 16 ? raw.toString('base64') : '';
    matchers.push({ raw, text, jsonEscaped, b64 });
  }
  return matchers;
}

export function matchesProtectedDocument(body, matchers = []) {
  if (!body || !matchers || matchers.length === 0) return false;
  let bodyText = null;
  let normalizedText = null;
  for (const m of matchers) {
    if (body.equals(m.raw)) return true;
    if (m.raw.length >= 16 && body.includes(m.raw)) return true;
    if (m.b64 || m.text.length >= 16) {
      if (bodyText === null) {
        bodyText = body.toString('utf8');
        normalizedText = bodyText.replace(/\r\n/g, '\n');
      }
      if (m.text.length >= 16 && normalizedText.includes(m.text)) return true;
      if (m.jsonEscaped && bodyText.includes(m.jsonEscaped)) return true;
      if (m.b64 && bodyText.includes(m.b64)) return true;
    }
  }
  return false;
}

export function carriesFilePartsFromHeadersAndBody(headers, body, { hasOpaqueBody = false } = {}) {
  const contentType = headerValue(headers, 'content-type').toLowerCase().trim();
  if (!contentType.startsWith('multipart/form-data')) return false;
  return hasOpaqueBody || !body || body.length === 0 || /filename\*?=/i.test(body.toString('latin1'));
}

export function carriesRawDocumentFromHeadersAndBody({
  method = 'GET',
  headers = {},
  body = null,
  hasOpaqueBody = false,
  hasPostData = false,
  protectedDocuments = [],
} = {}) {
  if (BODYLESS_UPLOAD_METHODS.has(String(method ?? 'GET').toUpperCase())) return false;
  const contentType = headerValue(headers, 'content-type').toLowerCase().trim();
  if (contentType.startsWith('multipart/form-data')) return false;
  if (hasOpaqueBody || (hasPostData && (!body || body.length === 0))) {
    return !TEXTUAL_BODY_TYPE_RE.test(contentType);
  }
  if (!body || body.length === 0) return false;
  if (hasBinaryDocumentSignature(body)) return true;
  if (matchesProtectedDocument(body, normalizeDocumentMatchers(protectedDocuments))) return true;
  return !TEXTUAL_BODY_TYPE_RE.test(contentType);
}

/**
 * Shared Stage 3I Phase 9.4 document-upload classifier used by both UNIVERSAL
 * navigation guard and dedicated-ATS upload protection. Catches multipart file
 * parts, opaque/unreadable file bodies, binary signatures (ignoring spoofed MIME),
 * and protected document payloads (including in multipart text fields or URL-encoded forms).
 */
export function classifyDocumentUploadRequest({
  method = 'GET',
  headers = {},
  body = null,
  hasOpaqueBody = false,
  hasPostData = false,
  protectedDocuments = [],
} = {}) {
  if (BODYLESS_UPLOAD_METHODS.has(String(method ?? 'GET').toUpperCase())) {
    return { isUpload: false, fileParts: false, rawDocument: false };
  }
  const matchers = normalizeDocumentMatchers(protectedDocuments);
  const fileParts = carriesFilePartsFromHeadersAndBody(headers, body, { hasOpaqueBody });
  if (fileParts) return { isUpload: true, fileParts: true, rawDocument: false };

  const contentType = headerValue(headers, 'content-type').toLowerCase().trim();
  if (contentType.startsWith('multipart/form-data')) {
    if (body && matchers.length > 0 && matchesProtectedDocument(body, matchers)) {
      return { isUpload: true, fileParts: false, rawDocument: true };
    }
    return { isUpload: false, fileParts: false, rawDocument: false };
  }

  if (hasOpaqueBody || (hasPostData && (!body || body.length === 0))) {
    return { isUpload: true, fileParts: false, rawDocument: true };
  }

  if (carriesRawDocumentFromHeadersAndBody({ method, headers, body, hasOpaqueBody, hasPostData, protectedDocuments: matchers })) {
    return { isUpload: true, fileParts: false, rawDocument: true };
  }

  if (contentType.startsWith('application/x-www-form-urlencoded') && body && body.length > 0 && matchers.length > 0) {
    try {
      const params = new URLSearchParams(body.toString('utf8'));
      for (const [, val] of params.entries()) {
        if (matchesProtectedDocument(Buffer.from(val, 'utf8'), matchers)) {
          return { isUpload: true, fileParts: false, rawDocument: true };
        }
      }
    } catch {
      // Ignore malformed form-urlencoded values beyond raw body check above
    }
  }
  return { isUpload: false, fileParts: false, rawDocument: false };
}
