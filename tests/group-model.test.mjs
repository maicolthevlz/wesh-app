import test from 'node:test';
import assert from 'node:assert/strict';
import {validateGroup, memberLine, groupReceipt, unreachableNote} from '../src/core/group-model.mjs';

test('validateGroup trims and checks limits', () => {
  assert.deepEqual(validateGroup('  Familia ', ['a', 'a', 'b']), {name: 'Familia', members: ['a', 'b'], channel: false});
  assert.equal(validateGroup('Noticias', Array.from({length: 200}, (_, i) => String(i)), true).members.length, 200);
  assert.throws(() => validateGroup('Noticias', Array.from({length: 257}, (_, i) => String(i)), true), /256/);
  assert.throws(() => validateGroup('  ', ['a']), /nombre/);
  assert.throws(() => validateGroup('x'.repeat(41), ['a']), /40/);
  assert.throws(() => validateGroup('Familia', []), /al menos/);
  assert.throws(() => validateGroup('Familia', Array.from({length: 32}, (_, i) => String(i))), /32/);
});

test('memberLine names people and marks self', () => {
  const group = {members: [{self: true}, {alias: 'Ana', contact: true}, {contact: false}]};
  assert.equal(memberLine(group), '3 personas: Tú, Ana, Persona que no está en tus contactos');
});

test('groupReceipt counts confirmed deliveries only', () => {
  assert.equal(groupReceipt({outgoing: false}), '');
  assert.equal(groupReceipt({outgoing: true, recipients: 0, delivered: 0}), 'Nadie más del grupo está en tus contactos');
  assert.equal(groupReceipt({outgoing: true, recipients: 3, delivered: 0}), 'Guardado · se envía cuando se conecten');
  assert.equal(groupReceipt({outgoing: true, recipients: 3, delivered: 2}), 'Entregado a 2 de 3');
  assert.equal(groupReceipt({outgoing: true, recipients: 3, delivered: 3}), 'Entregado a todos (3)');
  assert.equal(groupReceipt({outgoing: true, recipients: 1, delivered: 1}), 'Entregado');
});

test('unreachableNote explains who will not get messages', () => {
  assert.equal(unreachableNote({members: [{self: true}, {contact: true}]}), '');
  assert.match(unreachableNote({members: [{self: true}, {contact: false}]}), /^1 persona/);
  assert.match(unreachableNote({members: [{contact: false}, {contact: false}]}), /^2 personas/);
});

test('channel lines hide subscribers and name the owner', () => {
  const owned = {channel: true, admin: true, members: [{self: true}, {alias: 'Ana'}, {alias: 'Luis'}]};
  assert.match(memberLine(owned), /2 suscriptores/);
  assert.equal(memberLine({channel: true, admin: false, adminAlias: 'Ana', members: []}), 'Canal de Ana. Solo quien lo creó publica.');
  assert.equal(unreachableNote({channel: true, members: [{contact: false}]}), '');
});

test('group files read as their progress and only say saved when complete', async () => {
  const {groupFileLine, groupFileActions, serveCopiesLine} = await import('../src/core/group-model.mjs');
  assert.equal(groupFileLine({state: 'complete', size: 2 * 1024 * 1024, chunks: 171, received: 171}), 'Archivo · 2,0 MB · guardado en este teléfono');
  assert.equal(groupFileLine({state: 'complete', size: 500, chunks: 1, received: 1}, true), 'Archivo · 500 B');
  assert.equal(groupFileLine({state: 'receiving', size: 2048, chunks: 4, received: 1}), 'Descargando de miembros del grupo · 25 % de 2 KB');
  assert.equal(groupFileLine({state: 'paused', size: 2048, chunks: 4, received: 3}), 'En pausa · 75 % de 2 KB');
  assert.equal(groupFileLine({state: 'paused', size: 2048, chunks: 4, received: 0}), 'Archivo · 2 KB · no está guardado en este teléfono');
  assert.deepEqual(groupFileActions({state: 'complete'}), ['open', 'release']);
  assert.deepEqual(groupFileActions({state: 'receiving'}), ['pause', 'release']);
  assert.deepEqual(groupFileActions({state: 'paused', received: 2}), ['resume', 'release']);
  assert.deepEqual(groupFileActions({state: 'paused', received: 0}), ['download']);
  assert.match(serveCopiesLine({serveCopies: true}), /Compartes tus copias/);
  assert.match(serveCopiesLine({serveCopies: false}), /No compartes/);
  assert.match(serveCopiesLine({channel: true, admin: false}), /solo llegan desde quien lo creó/);
});
