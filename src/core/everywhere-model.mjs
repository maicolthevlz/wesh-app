// WESH Everywhere between the person's own devices: reading the plain-text messages the phones
// exchange (nexus/EverywhereSync.kt writes them) and the words the screens show.

export const NOTE = '[WESH Everywhere] Nota';
export const NOTE_REMOVED = '[WESH Everywhere] Nota borrada';
export const CLIPBOARD = '[WESH Everywhere] Portapapeles';
export const MAX_NOTE_BYTES = 3800;
const ID = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

export function parseEverywhere(body) {
  const lines = String(body ?? '').split('\n');
  if (lines[0] === NOTE && lines.length >= 4 && ID.test(lines[1]) && lines[2].startsWith('Cambio: ')) {
    const text = lines.slice(3).join('\n');
    return text.trim() ? {kind: 'note', id: lines[1], text} : null;
  }
  if (lines[0] === NOTE_REMOVED && lines.length === 3 && ID.test(lines[1])) return {kind: 'note-removed', id: lines[1]};
  if (lines[0] === CLIPBOARD && lines.length >= 2) {
    const text = lines.slice(1).join('\n');
    return text ? {kind: 'clipboard', text} : null;
  }
  return null;
}

export function noteTitle(text) {
  const line = String(text ?? '').split('\n').map(part => part.trim()).find(Boolean);
  if (!line) return 'Nota';
  return line.length > 80 ? `${line.slice(0, 79)}…` : line;
}

export function noteBytes(text) {
  return new TextEncoder().encode(String(text ?? '')).length;
}

export function everywhereHeadline(info, outgoing) {
  if (info.kind === 'note') return outgoing ? `Nota enviada a tu otro dispositivo: ${noteTitle(info.text)}` : `Nota de tu otro dispositivo: ${noteTitle(info.text)}`;
  if (info.kind === 'note-removed') return outgoing ? 'Borraste una nota en este teléfono' : 'Borraste una nota en tu otro dispositivo';
  return outgoing ? 'Enviaste tu portapapeles' : 'Portapapeles de tu otro dispositivo';
}

export function ownDevicesLine(devices) {
  const own = (devices || []).filter(device => device.own && !device.blocked);
  if (!own.length) return 'Todavía no marcaste ningún dispositivo como tuyo.';
  return own.length === 1 ? `Tus notas se mantienen al día con ${own[0].alias}.` : `Tus notas se mantienen al día con ${own.length} dispositivos.`;
}
