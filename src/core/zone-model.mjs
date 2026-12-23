// WESH Zones 2.0 (WESH NEXT Block E): wording and small rules for the Zones screen, kept apart from
// the DOM so they can be tested. Every figure shown here comes from the zone's real shared log.

export const ZONE_TABS = [
  ['inicio', 'Inicio'],
  ['notas', 'Notas'],
  ['listas', 'Listas'],
  ['encuestas', 'Encuestas'],
  ['eventos', 'Eventos'],
  ['personas', 'Personas']
];

export function roleLabel(role) {
  if (role === 'admin') return 'Creó la zona';
  if (role === 'moderator') return 'Modera';
  return 'Participa';
}

export const canModerate = role => role === 'admin' || role === 'moderator';

export function expiryLabel(expiresAt, now = Date.now()) {
  if (!expiresAt) return '';
  if (expiresAt <= now) return 'Terminó';
  if (expiresAt - now < 3_600_000) return 'Termina en menos de una hora';
  const hours = Math.round((expiresAt - now) / 3_600_000);
  if (hours < 48) return `Termina en ${hours} h`;
  return `Termina en ${Math.round(hours / 24)} días`;
}

export function zoneSubtitle(zone, now = Date.now()) {
  const parts = [zone.members === 1 ? 'Solo tú por ahora' : `${zone.members} personas`, roleLabel(zone.role)];
  if (!zone.active) parts.push('Ya no participas');
  const expiry = expiryLabel(zone.expiresAt, now);
  if (expiry) parts.push(expiry);
  if (zone.requests) parts.push(zone.requests === 1 ? '1 pide entrar' : `${zone.requests} piden entrar`);
  return parts.join(' · ');
}

/** "sáb 14 dic, 18:00 a 20:00" in the phone's own time zone. */
export function eventWhen(event, locale = 'es') {
  const start = new Date(event.start);
  const end = new Date(event.end);
  const day = start.toLocaleDateString(locale, {weekday: 'short', day: 'numeric', month: 'short'});
  const time = date => date.toLocaleTimeString(locale, {hour: '2-digit', minute: '2-digit'});
  const sameDay = start.toDateString() === end.toDateString();
  if (event.end <= event.start) return `${day}, ${time(start)}`;
  return sameDay ? `${day}, ${time(start)} a ${time(end)}`
    : `${day}, ${time(start)} a ${end.toLocaleDateString(locale, {weekday: 'short', day: 'numeric', month: 'short'})}, ${time(end)}`;
}

export function pollRows(poll) {
  const total = poll.options.reduce((sum, option) => sum + option.votes, 0);
  return poll.options.map((option, index) => ({
    index,
    text: option.text,
    votes: option.votes,
    voters: option.voters || [],
    share: total ? Math.round(option.votes * 100 / total) : 0,
    mine: (poll.myVote || []).includes(index)
  }));
}

/** The choice a tap makes: one option, or the toggled set when the poll allows several. */
export function nextVote(poll, index) {
  const mine = new Set(poll.myVote || []);
  if (!poll.multiple) return mine.has(index) && mine.size === 1 ? [] : [index];
  if (mine.has(index)) mine.delete(index); else mine.add(index);
  return [...mine].sort((a, b) => a - b);
}

/** Options typed one per line: trimmed, without repeats, between 2 and 12. */
export function parseOptions(text) {
  const seen = new Set();
  const options = [];
  for (const line of String(text || '').split('\n')) {
    const option = line.trim().slice(0, 80);
    if (!option || seen.has(option.toLowerCase())) continue;
    seen.add(option.toLowerCase());
    options.push(option);
  }
  if (options.length < 2) throw new Error('Escribe al menos dos opciones, una por línea.');
  if (options.length > 12) throw new Error('Una encuesta admite hasta 12 opciones.');
  return options;
}

export function answerLabel(answer) {
  return ['Sin responder', 'Voy', 'Quizás', 'No voy'][answer] || 'Sin responder';
}

export function rsvpLine(event) {
  const parts = [];
  if (event.going) parts.push(`${event.going} van`);
  if (event.maybe) parts.push(`${event.maybe} quizás`);
  if (event.notGoing) parts.push(`${event.notGoing} no van`);
  return parts.length ? parts.join(' · ') : 'Nadie respondió todavía';
}

/** A datetime-local value ("2026-12-20T18:00") as milliseconds, or an error the person can act on. */
export function parseLocalTime(value, label = 'la fecha') {
  const time = value ? new Date(value).getTime() : NaN;
  if (!Number.isFinite(time) || time <= 0) throw new Error(`Elige ${label}.`);
  return time;
}

export function listProgress(list) {
  const done = list.items.filter(item => item.done).length;
  return list.items.length ? `${done} de ${list.items.length} hechas` : 'Sin elementos todavía';
}

/** The invitation code a member can pass on; only its creator can let people in. */
export function inviteHint(zone) {
  return zone.role === 'admin'
    ? 'Quien quiera entrar debe ser tu contacto verificado. Pega este código en su WESH y te llegará la solicitud.'
    : 'Las solicitudes llegan a quien creó la zona, y solo pueden pedir entrar sus contactos verificados.';
}
