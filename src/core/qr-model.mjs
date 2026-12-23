// WESH Optical: what a QR code may carry, and how a long payload travels as an animated code.
// Pure logic, no camera and no drawing, so it runs the same in the app and in tests.
//
// Static codes are the two formats the phone already understands: a contact (`WESH:1:<fingerprint>`)
// and a zone invitation (`WESH:Z1:<admin fingerprint>:<zone id>`). Neither holds a secret.
// A scanned contact is only a hint: the six-digit comparison still decides who is added.
//
// Animated codes carry one payload in up to `maxFragments` frames:
//   WQ1:<id>:<part>-<total>:<expires, unix seconds>:<SHA-256 prefix>:<base64url slice>
// The hash protects against a corrupted or mixed reconstruction, not against a forger: whatever
// arrives is parsed again and must be one of the formats above. Nothing received is ever run.

export const QR_LIMITS = Object.freeze({
  maxFragments: 16,
  maxPayloadBytes: 2048,
  chunk: 200,
  ttlMs: 5 * 60_000,
  maxTtlMs: 10 * 60_000,
  skewMs: 60_000,
  maxTransfers: 4
});

const contactPattern = /^WESH:1:([0-9a-f]{64})$/;
const zonePattern = /^WESH:Z1:([0-9a-f]{64}):([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$/;
const framePattern = /^WQ1:([0-9a-f]{8}):(\d{1,2})-(\d{1,2}):(\d{1,12}):([0-9a-f]{32}):([A-Za-z0-9_-]{1,400})$/;

/** What a scanned text is. Anything that is not exactly a WESH format is `unknown` and is ignored. */
export function parseScan(value) {
  const text = typeof value === 'string' ? value.trim() : '';
  let match = contactPattern.exec(text);
  if (match) return {kind: 'contact', fingerprint: match[1], text};
  match = zonePattern.exec(text);
  if (match) return {kind: 'zone', admin: match[1], zone: match[2], text};
  if (text.startsWith('WQ1:')) return {kind: 'fragment', text};
  return {kind: 'unknown'};
}

/** How the person met during pairing compares with the contact code scanned before. */
export function matchExpected(expected, actual) {
  if (!expected) return 'none';
  if (typeof actual !== 'string' || !actual) return 'unknown';
  return expected === actual ? 'match' : 'mismatch';
}

const toBase64url = bytes => btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const fromBase64url = text => Uint8Array.from(atob(text.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
const hex = bytes => Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');

async function digest(bytes) {
  return hex(new Uint8Array(await globalThis.crypto.subtle.digest('SHA-256', bytes))).slice(0, 32);
}

/** Splits a payload into animated-code frames that expire after `ttlMs`. */
export async function fragment(payload, {now = Date.now(), ttlMs = QR_LIMITS.ttlMs, chunk = QR_LIMITS.chunk} = {}) {
  const bytes = new TextEncoder().encode(String(payload));
  if (!bytes.length) throw new Error('No hay nada que compartir.');
  if (bytes.length > QR_LIMITS.maxPayloadBytes) throw new Error('Es demasiado grande para un código QR.');
  const body = toBase64url(bytes);
  const size = Math.max(4, Math.min(400, Math.floor(chunk / 4) * 4));
  const total = Math.ceil(body.length / size);
  if (total > QR_LIMITS.maxFragments) throw new Error('Es demasiado grande para un código QR.');
  const id = hex(globalThis.crypto.getRandomValues(new Uint8Array(4)));
  const expires = Math.floor((now + Math.min(ttlMs, QR_LIMITS.maxTtlMs)) / 1000);
  const hash = await digest(bytes);
  return Array.from({length: total}, (_, index) =>
    `WQ1:${id}:${index + 1}-${total}:${expires}:${hash}:${body.slice(index * size, (index + 1) * size)}`);
}

/**
 * Rebuilds animated codes frame by frame. Frames may come in any order and repeat; frames of
 * another transfer are kept apart. A finished transfer cannot be delivered twice until it expires.
 */
export function createAssembler({now = () => Date.now()} = {}) {
  const transfers = new Map();
  const finished = new Map();
  const error = reason => ({status: 'error', reason});

  return {
    async add(text) {
      const match = framePattern.exec(typeof text === 'string' ? text.trim() : '');
      if (!match) return error('format');
      const [, id, partText, totalText, expiresText, hash, slice] = match;
      const part = Number(partText), total = Number(totalText), expires = Number(expiresText) * 1000;
      if (part < 1 || total < 1 || part > total || total > QR_LIMITS.maxFragments) return error('format');
      const time = now();
      for (const [key, until] of finished) if (until < time) finished.delete(key);
      if (finished.has(id)) return error('replay');
      if (expires < time || expires > time + QR_LIMITS.maxTtlMs + QR_LIMITS.skewMs) {
        transfers.delete(id);
        return error('expired');
      }
      let transfer = transfers.get(id);
      if (transfer && (transfer.total !== total || transfer.hash !== hash || transfer.expires !== expires)) return error('format');
      if (!transfer) {
        if (transfers.size >= QR_LIMITS.maxTransfers) transfers.delete(transfers.keys().next().value);
        transfer = {total, hash, expires, parts: new Map()};
        transfers.set(id, transfer);
      }
      transfer.parts.set(part, slice);
      if (transfer.parts.size < total) return {status: 'progress', have: transfer.parts.size, total};
      transfers.delete(id);
      let bytes;
      try {
        bytes = fromBase64url(Array.from({length: total}, (_, index) => transfer.parts.get(index + 1)).join(''));
      } catch { return error('integrity'); }
      if (bytes.length > QR_LIMITS.maxPayloadBytes || await digest(bytes) !== hash) return error('integrity');
      let payload;
      try { payload = new TextDecoder('utf-8', {fatal: true}).decode(bytes); } catch { return error('integrity'); }
      finished.set(id, expires);
      return {status: 'done', payload, id};
    }
  };
}

/** SVG markup for a QR matrix, with the four-module white quiet zone that scanners need. */
export function qrSvgMarkup(size, isDark) {
  const quiet = 4, full = size + quiet * 2;
  let path = '';
  for (let row = 0; row < size; row++) for (let col = 0; col < size; col++)
    if (isDark(row, col)) path += `M${col + quiet} ${row + quiet}h1v1h-1z`;
  return `<svg class="qr-svg" viewBox="0 0 ${full} ${full}" role="img" aria-hidden="true" shape-rendering="crispEdges">`
    + `<rect width="${full}" height="${full}" fill="#fff"/><path d="${path}" fill="#000"/></svg>`;
}

/** Plain-language result of a scan, for the person holding the camera. */
export function scanMessage(result) {
  if (result?.status === 'progress') return `Leyendo código animado: ${result.have} de ${result.total}.`;
  return {
    format: 'Ese código no es de WESH.',
    expired: 'Ese código ya caducó. Pide que lo muestren de nuevo.',
    replay: 'Ese código ya se leyó.',
    integrity: 'El código llegó incompleto o alterado. Vuelve a intentarlo.'
  }[result?.reason] || 'Ese código no es de WESH.';
}
