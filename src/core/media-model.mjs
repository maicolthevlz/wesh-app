// WESH Media 1 as people read it: what the file is, how big, and how far the transfer got.
// "Recibido" only after the whole file matched its hash on this phone.

export function formatSize(bytes) {
  const value = Number(bytes) || 0;
  if (value < 1024) return `${value} B`;
  if (value < 1024 * 1024) return `${Math.round(value / 1024)} KB`;
  return `${(value / (1024 * 1024)).toFixed(1).replace('.', ',')} MB`;
}

export function mediaKind(mime = '') {
  if (mime.startsWith('image/')) return 'Foto';
  if (mime.startsWith('video/')) return 'Video';
  if (mime.startsWith('audio/')) return 'Audio';
  if (mime === 'application/pdf') return 'PDF';
  return 'Archivo';
}

/** A voice note the receiving WESH plays once and then deletes. The flag travels as the file type. */
export const ONCE_MIME = 'audio/vnd.wesh.once+mp4';
/** A photo the receiving WESH shows once, full screen, and then deletes. */
export const ONCE_IMAGE_MIME = 'image/vnd.wesh.once+jpeg';

export function isOnce(message) {
  const mime = message?.media?.mime;
  return mime === ONCE_MIME || mime === ONCE_IMAGE_MIME;
}

export function isOnceImage(message) {
  return message?.media?.mime === ONCE_IMAGE_MIME;
}

/** Voice notes are recorded in WESH as AAC in MPEG-4 and named "Nota de voz m:ss.m4a". */
export function isVoiceNote(message) {
  const mime = message?.media?.mime;
  return (mime === 'audio/mp4' || mime === ONCE_MIME) && /^Nota de voz \d+:\d{2}\.m4a$/.test(message?.body || '');
}

/** Elapsed recording time as m:ss, capped at the recording limit. */
export function formatDuration(ms, limit = Infinity) {
  const value = Math.max(0, Math.min(Number(ms) || 0, limit));
  const seconds = Math.floor(value / 1000);
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
}

export function formatSpeed(bytesPerSecond) {
  if (!(bytesPerSecond > 0)) return '';
  return `${formatSize(Math.round(bytesPerSecond))}/s`;
}

export function mediaLine(message, speed = 0) {
  const media = message?.media;
  if (!media) return '';
  const size = formatSize(media.size);
  const kind = isOnceImage(message) ? 'Foto' : isVoiceNote(message) || isOnce(message) ? 'Nota de voz' : mediaKind(media.mime);
  if (isOnce(message) && media.played) return `${kind} · ${isOnceImage(message) ? 'vista' : 'escuchada'}`;
  const once = isOnceImage(message) ? ' · una vista' : isOnce(message) ? ' · una escucha' : '';
  if (media.state === 'receiving') {
    const rate = formatSpeed(speed);
    return `${kind} · recibiendo ${formatSize(media.received)} de ${size}${rate ? ` · ${rate}` : ''}`;
  }
  if (sending(message)) {
    if (media.sent >= media.size) return `${kind}${once} · ${size} · comprobando en el otro teléfono`;
    const rate = formatSpeed(speed);
    return `${kind}${once} · enviando ${formatSize(media.sent)} de ${size}${rate ? ` · ${rate}` : ''}`;
  }
  if (media.state === 'paused') return `${kind} · en pausa · ${formatSize(media.received)} de ${size}`;
  if (media.state === 'refused') return `${kind} · ${size} · no se pudo transferir`;
  if (media.state === 'cancelled') return `${kind} · ${size} · cancelado`;
  return `${kind}${once} · ${size}`;
}

/** This phone is handing the file over right now: the other phone already asked for part of it. */
function sending(message) {
  const media = message?.media;
  return Boolean(message?.outgoing) && media?.state === 'sending' && !message.delivered && media.sent > 0;
}

/** Bytes that moved so far: received here, or taken by the other phone. */
function moved(message) {
  return sending(message) ? message.media.sent : message?.media?.state === 'receiving' ? message.media.received : null;
}

/** The whole file is on this phone: received and verified, or one this phone sent. */
function available(message) {
  const state = message?.media?.state;
  if (message?.media?.played) return false;
  return state === 'complete' || (Boolean(message?.outgoing) && (state === 'sending' || state === 'refused'));
}

/** Opening with another app. Once-only notes never leave WESH; photos and audio show in the chat. */
export function canOpen(message) {
  return available(message) && !isOnce(message);
}

/** Photos and videos show as a picture in the message. */
export function canPreview(message) {
  return available(message) && /^(image|video)\//.test(message.media.mime || '');
}

export function isVideo(message) {
  return /^video\//.test(message?.media?.mime || '');
}

export function canPlay(message) {
  return available(message) && /^audio\//.test(message.media.mime || '');
}

/** Transfers this phone can still stop: its own unsent files and downloads in progress. */
export function canCancel(message) {
  const state = message?.media?.state;
  return message?.outgoing ? state === 'sending' && !message.delivered : state === 'receiving' || state === 'paused';
}

export function canPause(message) {
  const state = message?.media?.state;
  return !message?.outgoing && (state === 'receiving' || state === 'paused');
}

/**
 * Measured download speed: bytes that actually arrived between two looks at the same transfer,
 * divided by the time between them. No estimate is shown until there are two samples.
 */
export function createSpeedMeter(now = () => Date.now()) {
  const samples = new Map();
  return function measure(message) {
    const bytes = moved(message);
    if (bytes === null) { samples.delete(message?.id); return 0; }
    const time = now();
    const previous = samples.get(message.id);
    samples.set(message.id, {bytes, time, speed: previous?.speed || 0});
    if (!previous || time <= previous.time || bytes < previous.bytes) return previous?.speed || 0;
    if (time - previous.time < 500) { samples.set(message.id, previous); return previous.speed || 0; }
    const speed = (bytes - previous.bytes) * 1000 / (time - previous.time);
    samples.get(message.id).speed = speed;
    return speed;
  };
}
