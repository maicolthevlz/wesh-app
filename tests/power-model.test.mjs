import test from 'node:test';
import assert from 'node:assert/strict';
import {POWER_CHOICES, batteryLine, powerLine, stationNote} from '../src/core/power-model.mjs';

test('the three preferences match the native codes', () => {
  assert.deepEqual(POWER_CHOICES.map(choice => choice.id), ['auto', 'saver', 'max']);
});

test('the status line says what happens and why, without inventing a mode', () => {
  assert.equal(powerLine({alwaysOn: true, running: true, mode: 'saver', reason: 'low_battery'}), 'Ahorrando batería, porque queda poca batería.');
  assert.equal(powerLine({alwaysOn: true, running: false, mode: 'max', reason: 'chosen'}), 'Máxima conectividad, como lo elegiste. Siempre conectado está en pausa.');
  assert.equal(powerLine({alwaysOn: false, mode: 'max'}), 'Siempre conectado está apagado. Esta preferencia se usará cuando lo actives.');
  assert.equal(powerLine({alwaysOn: true, running: true, mode: 'warp', reason: 'chosen'}), '');
  assert.equal(powerLine({alwaysOn: true, running: true, mode: 'zero', reason: 'critical'}),
    'WESH Zero, porque la batería está crítica: solo busca si hay mensajes por enviar.');
});

test('battery and station lines', () => {
  assert.equal(batteryLine({level: 54, charging: true}), 'Batería 54 % · cargando');
  assert.equal(batteryLine({level: -1, charging: false}), '');
  assert.equal(stationNote({station: true, charging: false}), 'Cuando lo conectes al cargador, funcionará como estación.');
  assert.equal(stationNote({station: false}), '');
});
