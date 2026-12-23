// WESH Content 1 as people read it: replies, reactions, edits and deletions in a chat.
// A delete "for both" is only called done when the other phone answered that it did it.
import {isVoiceNote, mediaKind} from './media-model.mjs';

export const QUICK_REACTIONS = ['👍', '❤️', '😂', '😮', '😢', '🙏'];

/** Reaction chips under a message: one per emoji, with whether one of them is this person's. */
export function reactionChips(reactions = {}) {
  const chips = new Map();
  for (const [author, emoji] of Object.entries(reactions || {})) {
    if (!emoji) continue;
    const chip = chips.get(emoji) || {emoji, count: 0, mine: false};
    chip.count += 1;
    if (author === 'me') chip.mine = true;
    chips.set(emoji, chip);
  }
  return [...chips.values()];
}

/** The quoted line shown above a reply. */
export function quoteLine(messages, replyTo) {
  if (!replyTo) return '';
  const quoted = (messages || []).find(message => message.id === replyTo);
  if (!quoted) return 'Respuesta a un mensaje que ya no está aquí';
  const who = quoted.outgoing ? 'Tú: ' : '';
  if (quoted.deleted) return `${who}Mensaje borrado`;
  if (quoted.media) return `${who}${isVoiceNote(quoted) ? 'Nota de voz' : mediaKind(quoted.media.mime)}`;
  const text = String(quoted.body || '').replace(/\s+/g, ' ').trim();
  return who + (text.length > 80 ? `${text.slice(0, 79)}…` : text);
}

/** What a deleted message shows instead of its text. */
export function deletedLine(message) {
  if (!message?.deleted) return '';
  if (!message.outgoing) return 'Tu contacto borró este mensaje.';
  switch (message.deleteState) {
    case 'applied': return 'Borraste este mensaje. El otro teléfono confirmó que también lo borró.';
    case 'refused': return 'Borraste este mensaje aquí. El otro teléfono no lo borró.';
    default: return 'Borraste este mensaje aquí. Se pidió borrarlo en el otro teléfono y aún no responde.';
  }
}

export function canReact(message) {
  return Boolean(message) && !message.deleted;
}

export function canReply(message) {
  return Boolean(message) && !message.deleted;
}

export function canDeleteForBoth(message) {
  return Boolean(message?.outgoing) && !message.deleted;
}

/** Temporary message timers offered in a chat, in seconds. */
export const TIMER_OPTIONS = [
  {seconds: 0, label: 'Apagados'},
  {seconds: 86400, label: '24 horas'},
  {seconds: 604800, label: '7 días'},
  {seconds: 7776000, label: '90 días'}
];

/** The line under a chat's name when its messages are temporary, or '' when they are not. */
export function timerLine(seconds) {
  const option = TIMER_OPTIONS.find(entry => entry.seconds === Number(seconds));
  return option && option.seconds ? `Mensajes temporales · ${option.label}` : '';
}

export const TYPING_EVERY_MS = 3000;
export const TYPING_TTL_MS = 6000;

/** Whether to tell the other phone again that this person is typing. */
export function shouldSendTyping(lastSent, now, text) {
  if (!String(text || '').trim()) return false;
  return !lastSent || now - lastSent >= TYPING_EVERY_MS;
}

/** Reasons offered when reporting a contact from a chat. */
export const REPORT_CATEGORIES = [
  {value: 'abuse', label: 'Abuso o acoso'},
  {value: 'security', label: 'Estafa o seguridad'},
  {value: 'other', label: 'Otro motivo'}
];

/**
 * The text of a report about a contact: only the contact's public fingerprint and what the person
 * wrote. No message, name or file from the chat goes in it. Throws when it would not fit.
 */
export function reportDetails(fingerprint, text) {
  if (!/^[a-f0-9]{64}$/.test(fingerprint || '')) throw new Error('Contacto no válido.');
  const written = String(text || '').trim();
  if (!written) throw new Error('Cuenta qué pasó para poder enviar el reporte.');
  const details = `Contacto reportado desde Chats (huella pública): ${fingerprint}\n\n${written}`;
  if (details.length > 2000) throw new Error('El reporte es demasiado largo. Acórtalo un poco.');
  return details;
}

/** What the call bar says. Never says "connected" before the other phone accepted. */
export function callLine(call, now = Date.now(), shownAt = now) {
  const who = call?.alias || 'tu contacto';
  switch (call?.phase) {
    case 'calling': return `Llamando a ${who}…`;
    case 'ringing': return `${who} te está llamando`;
    case 'active': {
      const seconds = Math.max(0, Math.floor(((call.activeForMs || 0) + (now - shownAt)) / 1000));
      const clock = `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
      return `En llamada con ${who} · ${clock} · micrófono ${call.muted ? 'silenciado' : 'activo'}`;
    }
    default: return call?.reason || '';
  }
}
