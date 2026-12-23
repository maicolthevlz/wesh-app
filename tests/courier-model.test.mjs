import test from 'node:test';
import assert from 'node:assert/strict';
import {courierCode, courierLabel} from '../src/core/courier-model.mjs';

test('maps every native Courier state to plain Spanish', () => {
  assert.equal(courierLabel({courier: 'saved'}), 'Guardado');
  assert.equal(courierLabel({courier: 'searching'}), 'Buscando conexión');
  assert.equal(courierLabel({courier: 'in_transit'}), 'En tránsito');
  assert.equal(courierLabel({courier: 'expired'}), 'Expirado');
  assert.equal(courierLabel({courier: 'not_delivered'}), 'No entregado');
});

test('only a receipt shows Entregado', () => {
  assert.equal(courierLabel({delivered: true, courier: 'in_transit'}), 'Entregado');
  assert.equal(courierLabel({delivered: false, courier: 'delivered'}), 'Entregado');
  assert.equal(courierCode({delivered: true}), 'delivered');
});

test('unknown or missing states fall back to Guardado, never to delivered', () => {
  assert.equal(courierLabel({}), 'Guardado');
  assert.equal(courierLabel({courier: 'read'}), 'Guardado');
  assert.equal(courierLabel({courier: '__proto__'}), 'Guardado');
});
