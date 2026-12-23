import test from 'node:test';
import assert from 'node:assert/strict';
import {callLine, canDeleteForBoth, canReact, deletedLine, quoteLine, reactionChips, reportDetails, shouldSendTyping, timerLine} from '../src/core/content-model.mjs';

test('reactions group by emoji and mark this person', () => {
  assert.deepEqual(reactionChips({me: '👍', peer: '👍'}), [{emoji: '👍', count: 2, mine: true}]);
  assert.deepEqual(reactionChips({peer: '❤️'}), [{emoji: '❤️', count: 1, mine: false}]);
  assert.deepEqual(reactionChips(undefined), []);
});

test('a reply quotes what it answers, or says it is gone', () => {
  const messages = [
    {id: 'a', body: 'Nos vemos  a las\n5', outgoing: false},
    {id: 'b', body: '', outgoing: true, deleted: true},
    {id: 'c', body: 'Nota de voz 0:05.m4a', outgoing: true, media: {mime: 'audio/mp4'}},
    {id: 'd', body: 'x'.repeat(100), outgoing: false}
  ];
  assert.equal(quoteLine(messages, 'a'), 'Nos vemos a las 5');
  assert.equal(quoteLine(messages, 'b'), 'Tú: Mensaje borrado');
  assert.equal(quoteLine(messages, 'c'), 'Tú: Nota de voz');
  assert.equal(quoteLine(messages, 'd').length, 80);
  assert.equal(quoteLine(messages, 'z'), 'Respuesta a un mensaje que ya no está aquí');
  assert.equal(quoteLine(messages, undefined), '');
});

test('a delete for both is only called done when the other phone answered', () => {
  assert.match(deletedLine({deleted: true, outgoing: true}), /aún no responde/);
  assert.match(deletedLine({deleted: true, outgoing: true, deleteState: 'applied'}), /confirmó/);
  assert.match(deletedLine({deleted: true, outgoing: true, deleteState: 'refused'}), /no lo borró/);
  assert.equal(deletedLine({deleted: true, outgoing: false}), 'Tu contacto borró este mensaje.');
  assert.equal(deletedLine({outgoing: true}), '');
  assert.equal(canDeleteForBoth({outgoing: true}), true);
  assert.equal(canDeleteForBoth({outgoing: false}), false);
  assert.equal(canDeleteForBoth({outgoing: true, deleted: true}), false);
  assert.equal(canReact({deleted: true}), false);
});

test('temporary messages name the timer and typing is sent at most every 3 seconds', () => {
  assert.equal(timerLine(0), '');
  assert.equal(timerLine(86400), 'Mensajes temporales · 24 horas');
  assert.equal(timerLine(7776000), 'Mensajes temporales · 90 días');
  assert.equal(timerLine(60), '');
  assert.equal(shouldSendTyping(0, 1000, 'h'), true);
  assert.equal(shouldSendTyping(1000, 2500, 'ho'), false);
  assert.equal(shouldSendTyping(1000, 4000, 'hol'), true);
  assert.equal(shouldSendTyping(0, 1000, '   '), false);
});

test('a report from a chat carries only the fingerprint and what the person wrote', () => {
  const fingerprint = 'a'.repeat(64);
  const details = reportDetails(fingerprint, '  me amenazó  ');
  assert.match(details, new RegExp(fingerprint));
  assert.match(details, /me amenazó$/);
  assert.ok(details.length <= 2000);
  assert.throws(() => reportDetails(fingerprint, '   '), /qué pasó/);
  assert.throws(() => reportDetails('xyz', 'hola'), /no válido/);
  assert.throws(() => reportDetails(fingerprint, 'x'.repeat(1990)), /largo/);
});

test('the call bar never says connected before the other phone accepts', () => {
  assert.equal(callLine({phase: 'calling', alias: 'Ana'}), 'Llamando a Ana…');
  assert.equal(callLine({phase: 'ringing', alias: 'Ana'}), 'Ana te está llamando');
  assert.equal(callLine({phase: 'active', alias: 'Ana', activeForMs: 61000, muted: false}, 2000, 1000), 'En llamada con Ana · 1:02 · micrófono activo');
  assert.match(callLine({phase: 'active', alias: 'Ana', muted: true}), /micrófono silenciado/);
  assert.equal(callLine({phase: 'idle', reason: 'No respondió.'}), 'No respondió.');
  assert.equal(callLine({phase: 'idle'}), '');
});
