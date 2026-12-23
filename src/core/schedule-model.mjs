// Mensajes programados: el teléfono los guarda y los envía cuando llega la hora
// y hay conexión con esa persona. Android acepta entre 1 minuto y 30 días.
export const SCHEDULE_MIN_MS = 60_000;
export const SCHEDULE_MAX_MS = 30 * 24 * 3600_000;

const pad = n => String(n).padStart(2, '0');

/** Valor para un <input type="datetime-local"> en la hora del teléfono. */
export function localInput(ms) {
  const d = new Date(ms);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

/** Hora elegida en milisegundos, o 0 si está fuera del rango permitido. */
export function scheduleTime(value, now = Date.now()) {
  const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})$/.exec(String(value || ''));
  if (!match) return 0;
  const [, y, mo, d, h, mi] = match.map(Number);
  const at = new Date(y, mo - 1, d, h, mi).getTime();
  if (!Number.isFinite(at) || at < now + SCHEDULE_MIN_MS || at > now + SCHEDULE_MAX_MS) return 0;
  return at;
}
