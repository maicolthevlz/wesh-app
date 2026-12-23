import test from 'node:test';
import assert from 'node:assert/strict';
import {parseEverywhere, noteTitle, noteBytes, everywhereHeadline, ownDevicesLine} from '../src/core/everywhere-model.mjs';

const id = '0f8fad5b-d9cb-469f-a165-70867728950e';

test('reads the same messages the phone writes and ignores everything else', () => {
  assert.deepEqual(parseEverywhere(`[WESH Everywhere] Nota\n${id}\nCambio: 5\nCompras\n- café`), {kind: 'note', id, text: 'Compras\n- café'});
  assert.deepEqual(parseEverywhere(`[WESH Everywhere] Nota borrada\n${id}\nCambio: 6`), {kind: 'note-removed', id});
  assert.deepEqual(parseEverywhere('[WESH Everywhere] Portapapeles\nhola\nmundo'), {kind: 'clipboard', text: 'hola\nmundo'});
  assert.equal(parseEverywhere('Hola'), null);
  assert.equal(parseEverywhere(`[WESH Everywhere] Nota\nnope\nCambio: 5\nx`), null);
});

test('titles, sizes and lines are plain', () => {
  assert.equal(noteTitle('\n  Viaje \nresto'), 'Viaje');
  assert.equal(noteTitle(''), 'Nota');
  assert.equal(noteBytes('ñ'), 2);
  assert.equal(everywhereHeadline({kind: 'clipboard'}, false), 'Portapapeles de tu otro dispositivo');
  assert.equal(ownDevicesLine([{alias: 'Tablet', own: true}, {alias: 'Ana', own: false}]), 'Tus notas se mantienen al día con Tablet.');
  assert.equal(ownDevicesLine([]), 'Todavía no marcaste ningún dispositivo como tuyo.');
});
