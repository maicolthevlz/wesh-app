import test from 'node:test';
import assert from 'node:assert/strict';
import {hashAngle, radarNodes, nodeDetail, RINGS, MAX_NODES} from '../src/core/radar-model.mjs';

const person = (key, extra = {}) => ({key, name: `P${key}`, signal: 'cerca', open: true, ...extra});

test('a person keeps the same place between refreshes', () => {
  assert.equal(hashAngle('abc'), hashAngle('abc'));
  const first = radarNodes([person('a'), person('b')]);
  const again = radarNodes([person('b'), person('a')]);
  assert.deepEqual(first.find(n => n.key === 'a'), again.find(n => n.key === 'a'));
});

test('rings follow the measured signal band, never an invented distance', () => {
  const nodes = radarNodes([person('a', {signal: 'cerca'}), person('b', {signal: 'lejos'}), person('c', {signal: 'red'}), person('d', {signal: '??'})]);
  const ring = key => Math.hypot(nodes.find(n => n.key === key).x, nodes.find(n => n.key === key).y);
  assert.ok(Math.abs(ring('a') - RINGS.cerca) < 1e-3);
  assert.ok(Math.abs(ring('b') - RINGS.lejos) < 1e-3);
  assert.ok(nodes.find(n => n.key === 'c').lan);
  assert.equal(nodes.find(n => n.key === 'd').signal, 'media');
});

test('people on one ring never overlap and the count is capped', () => {
  const many = Array.from({length: 40}, (_, i) => person(`k${i}`));
  const nodes = radarNodes(many);
  assert.equal(nodes.length, MAX_NODES);
  for (const a of nodes) for (const b of nodes) {
    if (a !== b) assert.ok(Math.hypot(a.x - b.x, a.y - b.y) > 0.05);
  }
});

test('kinds, fresh pulses and the detail sheet', () => {
  const seen = new Set(['a']);
  const [contact, fresh, closed] = ['a', 'b', 'c'].map(key => radarNodes([
    person('a', {contact: true}), person('b'), person('c', {open: false})], {seen, connecting: 'b'}).find(n => n.key === key));
  assert.equal(contact.kind, 'contact'); assert.equal(contact.fresh, false);
  assert.equal(fresh.kind, 'new'); assert.equal(fresh.fresh, true); assert.equal(fresh.busy, true);
  assert.equal(closed.kind, 'closed');
  assert.equal(nodeDetail(contact).action.label, 'Abrir chat');
  assert.equal(nodeDetail(fresh).action.label, 'Conectando…');
  assert.equal(nodeDetail(closed).action, null);
});
