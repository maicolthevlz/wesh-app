import test from 'node:test';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {
  parseScan, fragment, createAssembler, matchExpected, QR_LIMITS, qrSvgMarkup, scanMessage
} from '../src/core/qr-model.mjs';
import qrcode from '../node_modules/qrcode-generator/dist/qrcode.mjs';

const jsQR = createRequire(import.meta.url)('jsqr');
const fp = 'a'.repeat(64);
const zoneId = '12345678-90ab-cdef-1234-567890abcdef';

test('reads contact and zone codes, and nothing else', () => {
  assert.deepEqual(parseScan(`  WESH:1:${fp}\n`), {kind: 'contact', fingerprint: fp, text: `WESH:1:${fp}`});
  assert.deepEqual(parseScan(`WESH:Z1:${fp}:${zoneId}`),
    {kind: 'zone', admin: fp, zone: zoneId, text: `WESH:Z1:${fp}:${zoneId}`});
  assert.equal(parseScan(`WESH:1:${fp.toUpperCase()}`).kind, 'unknown');
  assert.equal(parseScan(`WESH:1:${fp}x`).kind, 'unknown');
  assert.equal(parseScan('https://example.com/phish').kind, 'unknown');
  assert.equal(parseScan('').kind, 'unknown');
  assert.equal(parseScan(null).kind, 'unknown');
  assert.equal(parseScan('WQ1:00:1-1:0:0:').kind, 'fragment');
});

test('a scanned contact never replaces the six digits, it only says whether the person matches', () => {
  assert.equal(matchExpected(null, fp), 'none');
  assert.equal(matchExpected(fp, fp), 'match');
  assert.equal(matchExpected(fp, 'b'.repeat(64)), 'mismatch');
  assert.equal(matchExpected(fp, undefined), 'unknown');
});

test('a long payload goes out in fragments and comes back whole, in any order', async () => {
  const payload = `WESH:Z1:${fp}:${zoneId}`.repeat(8);
  const now = 1_000_000;
  const frames = await fragment(payload, {now, chunk: 120});
  assert.ok(frames.length > 1 && frames.length <= QR_LIMITS.maxFragments);
  assert.ok(frames.every(frame => frame.startsWith('WQ1:')));
  const assembler = createAssembler({now: () => now + 1000});
  const shuffled = [...frames].reverse();
  let result;
  for (const frame of [...shuffled, shuffled[0]]) result = await assembler.add(frame);
  // A repeated frame after the end is a replay, not a second delivery.
  assert.equal(result.status, 'error');
  assert.equal(result.reason, 'replay');
  const again = createAssembler({now: () => now + 1000});
  for (const frame of shuffled) result = await again.add(frame);
  assert.deepEqual(result, {status: 'done', payload, id: result.id});
});

test('fragments report progress, and reject tampering, expiry and oversize', async () => {
  const now = 2_000_000;
  const frames = await fragment('x'.repeat(300), {now, chunk: 100});
  const assembler = createAssembler({now: () => now});
  assert.deepEqual(await assembler.add(frames[0]), {status: 'progress', have: 1, total: frames.length});
  assert.equal((await assembler.add(frames[0])).status, 'progress');

  const tampered = frames.map((frame, index) => index ? frame
    : frame.slice(0, -2) + (frame.endsWith('AA') ? 'BB' : 'AA'));
  const checker = createAssembler({now: () => now});
  let result;
  for (const frame of tampered) result = await checker.add(frame);
  assert.deepEqual([result.status, result.reason], ['error', 'integrity']);

  const late = createAssembler({now: () => now + QR_LIMITS.maxTtlMs + 1});
  assert.equal((await late.add(frames[0])).reason, 'expired');

  const farFuture = frames[0].replace(/^WQ1:([^:]+):([^:]+):(\d+)/, (_, id, part) =>
    `WQ1:${id}:${part}:${Math.floor((now + 10 * QR_LIMITS.maxTtlMs) / 1000)}`);
  assert.equal((await createAssembler({now: () => now}).add(farFuture)).reason, 'expired');

  await assert.rejects(fragment('x'.repeat(QR_LIMITS.maxPayloadBytes + 1), {now}), /grande/);
  assert.equal((await createAssembler({now: () => now}).add('WQ1:zz:1-99:1:ab:cd')).reason, 'format');
});

test('a mixed frame from another transfer does not corrupt the one in progress', async () => {
  const now = 3_000_000;
  const a = await fragment('a'.repeat(250), {now, chunk: 100});
  const b = await fragment('b'.repeat(250), {now, chunk: 100});
  const assembler = createAssembler({now: () => now});
  await assembler.add(a[0]);
  assert.equal((await assembler.add(b[1])).status, 'progress');
  let result;
  for (const frame of a.slice(1)) result = await assembler.add(frame);
  assert.equal(result.payload, 'a'.repeat(250));
});

test('a code drawn by qrcode-generator is read back by jsQR', () => {
  const text = `WESH:1:${fp}`;
  const code = qrcode(0, 'M');
  code.addData(text);
  code.make();
  const modules = code.getModuleCount();
  const scale = 4, quiet = 4, size = (modules + quiet * 2) * scale;
  const pixels = new Uint8ClampedArray(size * size * 4).fill(255);
  for (let row = 0; row < modules; row++) for (let col = 0; col < modules; col++) {
    if (!code.isDark(row, col)) continue;
    for (let y = 0; y < scale; y++) for (let x = 0; x < scale; x++) {
      const at = (((row + quiet) * scale + y) * size + (col + quiet) * scale + x) * 4;
      pixels[at] = pixels[at + 1] = pixels[at + 2] = 0;
    }
  }
  assert.equal(jsQR(pixels, size, size)?.data, text);
  assert.equal(parseScan(jsQR(pixels, size, size).data).kind, 'contact');
});

test('the SVG the app draws decodes back to the same text', () => {
  const text = `WESH:Z1:${fp}:${zoneId}`;
  const code = qrcode(0, 'M');
  code.addData(text);
  code.make();
  const svg = qrSvgMarkup(code.getModuleCount(), (row, col) => code.isDark(row, col));
  const full = Number(/viewBox="0 0 (\d+)/.exec(svg)[1]);
  const scale = 4, size = full * scale;
  const pixels = new Uint8ClampedArray(size * size * 4).fill(255);
  for (const [, x, y] of svg.matchAll(/M(\d+) (\d+)h1v1h-1z/g)) {
    for (let dy = 0; dy < scale; dy++) for (let dx = 0; dx < scale; dx++) {
      const at = ((Number(y) * scale + dy) * size + Number(x) * scale + dx) * 4;
      pixels[at] = pixels[at + 1] = pixels[at + 2] = 0;
    }
  }
  assert.equal(jsQR(pixels, size, size)?.data, text);
  assert.ok(svg.includes('fill="#fff"'));
});

test('scan messages are plain words', () => {
  assert.equal(scanMessage({status: 'progress', have: 2, total: 5}), 'Leyendo código animado: 2 de 5.');
  assert.match(scanMessage({status: 'error', reason: 'expired'}), /caducó/);
  assert.match(scanMessage({status: 'error', reason: 'other'}), /no es de WESH/);
});
