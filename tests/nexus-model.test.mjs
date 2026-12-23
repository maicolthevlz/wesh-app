import test from 'node:test';
import assert from 'node:assert/strict';
import {pairingPrompt, peopleRows, personRow, radarSummary, signalText, transportLines} from '../src/core/nexus-model.mjs';

test('rows describe people, never radios or fingerprints', () => {
  const row = personRow({key: 'p:0011223344556677', name: '', contact: false, open: true, signal: 'cerca', connectable: true});
  assert.equal(row.name, 'Teléfono cercano');
  assert.equal(row.subtitle, 'Nuevo · Muy cerca');
  assert.equal(row.canConnect, true);
  assert.equal(row.action, 'Agregar');
  assert.doesNotMatch(JSON.stringify(row), /bluetooth|gatt|wi-?fi direct|ipv4|[0-9a-f]{64}/i);
});

test('someone who is not accepting contacts cannot be tapped', () => {
  const row = personRow({key: 'p:aa', contact: false, open: false, signal: 'media'});
  assert.equal(row.canConnect, false);
  assert.equal(row.subtitle, 'Nuevo · no acepta contactos ahora');
});

test('contacts come first and open a chat', () => {
  const rows = peopleRows([
    {key: 'p:1', name: 'Teléfono cercano', open: true},
    {key: 'c:' + 'a'.repeat(64), name: 'Luna', contact: true, signal: 'red'},
    {name: 'sin clave'}
  ]);
  assert.deepEqual(rows.map(row => row.name), ['Luna', 'Teléfono cercano']);
  assert.equal(rows[0].action, 'Abrir chat');
  assert.equal(rows[0].subtitle, 'Contacto · En tu misma red Wi-Fi');
});

test('summary speaks in people and explains missing Bluetooth', () => {
  assert.equal(radarSummary({active: true, count: 0}), 'Buscando personas cerca…');
  assert.equal(radarSummary({active: true, count: 1}), '1 persona cerca');
  assert.equal(radarSummary({active: true, count: 3}), '3 personas cerca');
  assert.equal(radarSummary({active: true, count: 0, bluetooth: 'denied'}), 'Buscando en tu red Wi-Fi · Bluetooth sin permiso');
  assert.equal(radarSummary({active: false, count: 0}), 'Abre el radar para buscar personas cerca');
  assert.equal(signalText('desconocida'), 'Cerca');
});

test('pairing prompt only shows a well formed six digit code', () => {
  assert.equal(pairingPrompt({status: 'authenticated', code: '123 456'}), null);
  assert.equal(pairingPrompt({status: 'pairing', code: '<b>1</b>'}), null);
  assert.equal(pairingPrompt({status: 'pairing', code: '123456'}), null);
  const prompt = pairingPrompt({status: 'pairing', code: '482 913', peerAlias: 'Luna'});
  assert.equal(prompt.code, '482 913');
  assert.equal(prompt.question, '¿Ves estos mismos números en el teléfono de Luna?');
  assert.match(pairingPrompt({status: 'pairing', code: '000 001'}).question, /la otra persona/);
});

test('diagnostics name transports and say plainly what is not implemented', () => {
  assert.deepEqual(transportLines([
    {transport: 'LAN', availability: 'AVAILABLE'},
    {transport: 'WIFI_AWARE', availability: 'NOT_IMPLEMENTED'}
  ]), ['Red local (Wi-Fi o Ethernet): disponible', 'Wi-Fi Aware: todavía no implementado']);
});

test('a scanned contact code says whether the phone met is that person, without skipping the digits', () => {
  const fp = 'c'.repeat(64);
  const session = {status: 'pairing', code: '123 456', peerAlias: 'Sol', peerFingerprint: fp};
  assert.equal(pairingPrompt(session).scan, null);
  assert.equal(pairingPrompt(session, fp).scan.ok, true);
  assert.equal(pairingPrompt(session, 'd'.repeat(64)).scan.ok, false);
  assert.equal(pairingPrompt({...session, peerFingerprint: undefined}, fp).scan, null);
  assert.equal(pairingPrompt(session, fp).code, '123 456');
});
