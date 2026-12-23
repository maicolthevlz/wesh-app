import test from 'node:test';
import assert from 'node:assert/strict';
import {
  ZONE_TABS, roleLabel, canModerate, expiryLabel, zoneSubtitle, pollRows, nextVote, parseOptions,
  answerLabel, rsvpLine, parseLocalTime, listProgress, inviteHint, eventWhen
} from '../src/core/zone-model.mjs';

test('roles read plainly and only admins and moderators moderate', () => {
  assert.equal(roleLabel('admin'), 'Creó la zona');
  assert.equal(roleLabel('moderator'), 'Modera');
  assert.equal(roleLabel('member'), 'Participa');
  assert.ok(canModerate('admin') && canModerate('moderator') && !canModerate('member'));
  assert.deepEqual(ZONE_TABS.map(([key]) => key), ['inicio', 'notas', 'listas', 'encuestas', 'eventos', 'personas']);
});

test('a temporary zone says when it ends and a list row reflects the real log', () => {
  const now = Date.UTC(2026, 11, 15, 12);
  assert.equal(expiryLabel(0, now), '');
  assert.equal(expiryLabel(now - 1, now), 'Terminó');
  assert.equal(expiryLabel(now + 30 * 60_000, now), 'Termina en menos de una hora');
  assert.equal(expiryLabel(now + 5 * 3_600_000, now), 'Termina en 5 h');
  assert.equal(expiryLabel(now + 72 * 3_600_000, now), 'Termina en 3 días');
  assert.equal(zoneSubtitle({members: 1, role: 'admin', active: true, expiresAt: 0, requests: 0}, now),
    'Solo tú por ahora · Creó la zona');
  assert.equal(zoneSubtitle({members: 4, role: 'member', active: false, expiresAt: now - 1, requests: 2}, now),
    '4 personas · Participa · Ya no participas · Terminó · 2 piden entrar');
});

test('poll rows count real votes and a tap toggles the right choice', () => {
  const poll = {multiple: false, myVote: [1], options: [{text: 'A', votes: 1, voters: ['Ana']}, {text: 'B', votes: 3, voters: ['Tú', 'Luis', 'Eva']}]};
  const rows = pollRows(poll);
  assert.deepEqual(rows.map(row => [row.share, row.mine]), [[25, false], [75, true]]);
  assert.deepEqual(pollRows({options: [{text: 'A', votes: 0}], myVote: []})[0].share, 0);
  assert.deepEqual(nextVote(poll, 0), [0]);
  assert.deepEqual(nextVote(poll, 1), []);
  const many = {multiple: true, myVote: [2, 0]};
  assert.deepEqual(nextVote(many, 1), [0, 1, 2]);
  assert.deepEqual(nextVote(many, 2), [0]);
});

test('poll options are trimmed, deduplicated and bounded', () => {
  assert.deepEqual(parseOptions(' Sí \n\nno\nSÍ\nTal vez '), ['Sí', 'no', 'Tal vez']);
  assert.throws(() => parseOptions('solo una'), /al menos dos/);
  assert.throws(() => parseOptions(Array.from({length: 13}, (_, i) => `op ${i}`).join('\n')), /hasta 12/);
});

test('events, lists and invitations describe what is really there', () => {
  assert.equal(answerLabel(1), 'Voy');
  assert.equal(answerLabel(9), 'Sin responder');
  assert.equal(rsvpLine({going: 2, maybe: 0, notGoing: 1}), '2 van · 1 no van');
  assert.equal(rsvpLine({going: 0, maybe: 0, notGoing: 0}), 'Nadie respondió todavía');
  assert.equal(listProgress({items: [{done: true}, {done: false}]}), '1 de 2 hechas');
  assert.equal(listProgress({items: []}), 'Sin elementos todavía');
  assert.match(inviteHint({role: 'admin'}), /contacto verificado/);
  assert.match(inviteHint({role: 'member'}), /quien creó la zona/);
  assert.throws(() => parseLocalTime('', 'cuándo empieza'), /Elige cuándo empieza/);
  assert.equal(parseLocalTime('2026-12-20T18:00'), new Date('2026-12-20T18:00').getTime());
  const start = new Date('2026-12-20T18:00').getTime();
  assert.match(eventWhen({start, end: start + 7_200_000}), / a /);
});
