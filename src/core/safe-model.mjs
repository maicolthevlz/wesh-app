// WESH Safe (WESH NEXT Block F): wording and small rules for help requests. Safe messages are
// ordinary encrypted chat messages, so every state shown here comes from a real chat receipt.

/** Exactly what the native side writes for "Estoy bien" (SafeModel.encode of an OK message). */
export const SAFE_OK_TEXT = '[WESH Safe] Estoy bien';

export const SAFE_LABELS = {
  sos: 'SOS',
  help: 'Necesita ayuda',
  check: '¿Estás bien?',
  ok: 'Está bien',
  point: 'Punto de encuentro',
  live: 'Ubicación en vivo'
};

/** How long live location can run, in minutes. */
export const LIVE_MINUTES = [15, 30, 60];

/** The line a chat shows for a Safe message, from the sender's or the receiver's side. */
export function safeHeadline(safe, outgoing) {
  if (!safe || !Object.hasOwn(SAFE_LABELS, safe.kind)) return '';
  switch (safe.kind) {
    case 'sos': return outgoing ? 'Enviaste un SOS' : 'Envió un SOS';
    case 'help': return outgoing ? 'Pediste ayuda' : 'Necesita ayuda';
    case 'check': return outgoing ? 'Preguntaste si está bien' : 'Te pregunta si estás bien';
    case 'ok': return outgoing ? 'Avisaste que estás bien' : 'Avisa que está bien';
    case 'point': return `${outgoing ? 'Compartiste' : 'Comparte'} un punto de encuentro: ${safe.title || ''}`.trim();
    case 'live': return String(safe.note || '').startsWith('Dejé de compartir')
      ? (outgoing ? 'Dejaste de compartir tu ubicación' : 'Dejó de compartir su ubicación')
      : (outgoing ? 'Compartes tu ubicación en vivo' : 'Comparte su ubicación en vivo');
  }
  return '';
}

export function hasLocation(place) {
  return Number.isFinite(place?.latitude) && Number.isFinite(place?.longitude) &&
    Math.abs(place.latitude) <= 90 && Math.abs(place.longitude) <= 180;
}

/** Coordinates as WESH writes them in a message, five decimals (about a metre). */
export function locationText(place) {
  if (!hasLocation(place)) return '';
  const base = `${place.latitude.toFixed(5)}, ${place.longitude.toFixed(5)}`;
  return Number.isInteger(place.accuracy) ? `${base} (±${place.accuracy} m)` : base;
}

/** The line the Safe screen shows while live location runs. */
export function liveLine(live, now = Date.now()) {
  if (!live?.active || !Number.isFinite(live.until)) return '';
  const left = Math.max(0, Math.ceil((live.until - now) / 60000));
  const until = new Date(live.until).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit'});
  const sent = Number.isFinite(live.lastSentAt)
    ? `Última lectura enviada a las ${new Date(live.lastSentAt).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit'})}.`
    : 'Esperando la primera lectura del GPS.';
  return `Compartes tu ubicación con ${live.names || 'tus contactos'} hasta las ${until} (${left} min). ${sent}`;
}

/** How exact a reading is, in plain words. */
export function accuracyNote(place) {
  if (!hasLocation(place) || !Number.isInteger(place.accuracy)) return '';
  if (place.accuracy <= 30) return 'Ubicación precisa.';
  if (place.accuracy <= 200) return 'Ubicación aproximada, a unas cuadras.';
  return 'Ubicación poco precisa: puede estar lejos de donde estás.';
}

/** What to tell the person right after sending, without promising that anyone saw it. */
export function sentSummary(sent) {
  const count = sent?.length || 0;
  if (!count) return 'No se envió a nadie: no tienes contactos de emergencia.';
  const who = count === 1 ? sent[0].alias : `${count} contactos`;
  return `Guardado para ${who}. Se entrega cuando haya conexión; abajo ves cuándo llega de verdad.`;
}

/** One line per recipient, from the chat's real receipt. */
export function receiptLine(item) {
  if (item?.delivered === true) return 'Entregado';
  if (item?.delivered === false) return 'Guardado, todavía sin entregar';
  return 'Sin confirmar';
}

/** The emergency contacts that are marked, in the order shown. */
export function emergencyContacts(contacts) {
  return (contacts || []).filter(contact => contact.emergency);
}

/** Splits a typed list of facts into the single block WESH stores, trimmed and bounded. */
export function cleanInfo(text) {
  return String(text || '').replace(/\r\n?/g, '\n').split('\n').map(line => line.trimEnd()).join('\n').trim().slice(0, 1500);
}
