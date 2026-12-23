import test from 'node:test';
import assert from 'node:assert/strict';
import {guestSummary, splitLines} from '../src/core/guest-view.mjs';

test('the guest room summary counts real guests and the time left', () => {
  const now = Date.UTC(2026, 11, 15, 12);
  assert.equal(guestSummary({open: false}), 'Cerrada');
  assert.equal(guestSummary({open: true, guests: [{}], endsAt: now + 30 * 60000}, now), '1 invitado · cierra en 30 min');
  assert.equal(guestSummary({open: true, guests: [], endsAt: now + 4 * 3600000}, now), '0 invitados · cierra en 4 h');
});

test('poll options and form questions are trimmed and bounded', () => {
  assert.deepEqual(splitLines(' a \n\n b\nc', 2), ['a', 'b']);
  assert.deepEqual(splitLines('', 5), []);
});

import {formatSize, completeFiles} from '../src/core/pocket-view.mjs';

test('Pocket shows sizes plainly and offers only complete group files', () => {
  assert.equal(formatSize(512), '512 B');
  assert.equal(formatSize(2048), '2 KB');
  assert.equal(formatSize(5 * 1048576), '5.0 MB');
  assert.equal(formatSize(2 * 1073741824), '2.00 GB');
  assert.deepEqual(completeFiles([
    {id: 'a', body: 'mapa.pdf', time: 1, file: {state: 'complete', size: 10}},
    {id: 'b', body: 'parcial.zip', time: 3, file: {state: 'receiving', size: 10}},
    {id: 'c', body: 'texto', time: 2},
    {id: 'd', body: 'libro.epub', time: 4, file: {state: 'complete', size: 20}}
  ]), [{id: 'd', name: 'libro.epub', size: 20}, {id: 'a', name: 'mapa.pdf', size: 10}]);
});
