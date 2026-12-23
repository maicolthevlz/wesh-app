import test from 'node:test';
import assert from 'node:assert/strict';
import {SCHEDULE_MAX_MS, localInput, scheduleTime} from '../src/core/schedule-model.mjs';

test('una hora elegida vuelve tal cual desde el campo de fecha', () => {
  const now = new Date(2026, 11, 22, 10, 0).getTime();
  const later = new Date(2026, 11, 22, 18, 30).getTime();
  assert.equal(localInput(later), '2026-12-22T18:30');
  assert.equal(scheduleTime(localInput(later), now), later);
});

test('rechaza horas pasadas, demasiado cercanas, lejanas o mal escritas', () => {
  const now = new Date(2026, 11, 22, 10, 0, 30).getTime();
  assert.equal(scheduleTime('2026-12-22T09:00', now), 0);
  assert.equal(scheduleTime('2026-12-22T10:01', now), 0);
  assert.equal(scheduleTime(localInput(now + SCHEDULE_MAX_MS + 120_000), now), 0);
  assert.equal(scheduleTime('mañana', now), 0);
  assert.equal(scheduleTime('', now), 0);
});
