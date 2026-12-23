import test from 'node:test';
import assert from 'node:assert/strict';
import {SAFE_OK_TEXT, accuracyNote, cleanInfo, emergencyContacts, hasLocation, locationText, receiptLine, safeHeadline, sentSummary} from '../src/core/safe-model.mjs';

test('Safe headlines read from both sides and ignore unknown kinds', () => {
  assert.equal(safeHeadline({kind: 'sos'}, false), 'Envió un SOS');
  assert.equal(safeHeadline({kind: 'sos'}, true), 'Enviaste un SOS');
  assert.equal(safeHeadline({kind: 'check'}, false), 'Te pregunta si estás bien');
  assert.equal(safeHeadline({kind: 'point', title: 'Parque'}, false), 'Comparte un punto de encuentro: Parque');
  assert.equal(safeHeadline({kind: 'toString'}, false), '');
  assert.equal(safeHeadline(null, false), '');
  // Must match SafeModel.encode(OK) on the native side byte for byte.
  assert.equal(SAFE_OK_TEXT, '[WESH Safe] Estoy bien');
});

test('locations are shown only when valid, with honest accuracy', () => {
  assert.equal(locationText({latitude: 4.609712, longitude: -74.081749, accuracy: 25}), '4.60971, -74.08175 (±25 m)');
  assert.equal(locationText({latitude: 4.6, longitude: -74.08}), '4.60000, -74.08000');
  assert.equal(locationText({latitude: 95, longitude: 0}), '');
  assert.equal(hasLocation({latitude: NaN, longitude: 0}), false);
  assert.equal(accuracyNote({latitude: 1, longitude: 1, accuracy: 10}), 'Ubicación precisa.');
  assert.match(accuracyNote({latitude: 1, longitude: 1, accuracy: 1500}), /poco precisa/);
  assert.equal(accuracyNote({latitude: 1, longitude: 1}), '');
});

test('sending never claims delivery; receipts come from the chat', () => {
  assert.match(sentSummary([]), /no tienes contactos de emergencia/);
  assert.match(sentSummary([{alias: 'Ana'}]), /^Guardado para Ana\./);
  assert.match(sentSummary([{alias: 'Ana'}, {alias: 'Luis'}]), /^Guardado para 2 contactos\./);
  assert.doesNotMatch(sentSummary([{alias: 'Ana'}]), /Entregado/);
  assert.equal(receiptLine({delivered: true}), 'Entregado');
  assert.equal(receiptLine({delivered: false}), 'Guardado, todavía sin entregar');
  assert.equal(receiptLine(undefined), 'Sin confirmar');
  assert.deepEqual(emergencyContacts([{alias: 'A', emergency: true}, {alias: 'B', emergency: false}]).map(c => c.alias), ['A']);
  assert.equal(cleanInfo('  O+  \r\nPenicilina  '), 'O+\nPenicilina');
  assert.equal(cleanInfo('x'.repeat(2000)).length, 1500);
});

test('la ubicación en vivo dice hasta cuándo y cuándo terminó', async () => {
  const {liveLine, safeHeadline, LIVE_MINUTES} = await import('../src/core/safe-model.mjs');
  assert.deepEqual(LIVE_MINUTES, [15, 30, 60]);
  const now = Date.UTC(2026, 11, 22, 15, 0);
  const line = liveLine({active: true, until: now + 30 * 60000, names: 'Ana'}, now);
  assert.match(line, /^Compartes tu ubicación con Ana hasta las .+ \(30 min\)\. Esperando la primera lectura del GPS\.$/);
  assert.match(liveLine({active: true, until: now + 60000, names: 'Ana', lastSentAt: now}, now), /Última lectura enviada a las/);
  assert.equal(liveLine({active: false}), '');
  assert.equal(safeHeadline({kind: 'live', note: 'Comparto dónde estoy hasta las 18:30.'}, false), 'Comparte su ubicación en vivo');
  assert.equal(safeHeadline({kind: 'live', note: 'Dejé de compartir mi ubicación. Esta es la última, de las 18:29.'}, true), 'Dejaste de compartir tu ubicación');
});
