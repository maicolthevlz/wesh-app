// WESH Groups 1: pure helpers for the group screens (no DOM, no bridge).
export const MAX_GROUP_NAME = 40;
export const MAX_GROUP_MEMBERS = 32;
export const MAX_CHANNEL_SUBSCRIBERS = 256;

/** Returns {name, members} ready for the bridge, or throws an Error with a message for the person. */
export function validateGroup(name, members, channel = false) {
  const clean = String(name ?? '').trim();
  if (!clean) throw new Error(channel ? 'Ponle un nombre al canal.' : 'Ponle un nombre al grupo.');
  if ([...clean].length > MAX_GROUP_NAME) throw new Error(`El nombre puede tener hasta ${MAX_GROUP_NAME} caracteres.`);
  const unique = [...new Set(members ?? [])];
  if (!unique.length) throw new Error('Elige al menos un contacto.');
  if (channel && unique.length > MAX_CHANNEL_SUBSCRIBERS) throw new Error(`Un canal admite hasta ${MAX_CHANNEL_SUBSCRIBERS} suscriptores.`);
  if (!channel && unique.length > MAX_GROUP_MEMBERS - 1) throw new Error(`Un grupo admite hasta ${MAX_GROUP_MEMBERS} personas contándote a ti.`);
  return {name: clean, members: unique, channel: Boolean(channel)};
}

export function memberName(member) {
  if (member.self) return 'Tú';
  return member.alias || 'Persona que no está en tus contactos';
}

export function memberLine(group) {
  const members = group?.members ?? [];
  if (group?.channel) {
    if (!group.admin) return `Canal de ${group.adminAlias || 'una persona que no está en tus contactos'}. Solo quien lo creó publica.`;
    const count = members.filter(member => !member.self).length;
    return count === 1 ? 'Tu canal · 1 suscriptor. Los suscriptores no se ven entre sí.' : `Tu canal · ${count} suscriptores. Los suscriptores no se ven entre sí.`;
  }
  const names = members.map(memberName);
  return `${members.length} personas: ${names.join(', ')}`;
}

/** Delivery line under an outgoing group message. Counts only people who confirmed receiving it. */
export function groupReceipt(message) {
  if (!message?.outgoing) return '';
  const total = Number(message.recipients) || 0;
  const done = Math.min(Number(message.delivered) || 0, total);
  if (!total) return 'Nadie más del grupo está en tus contactos';
  if (done === total) return total === 1 ? 'Entregado' : `Entregado a todos (${total})`;
  if (!done) return 'Guardado · se envía cuando se conecten';
  return `Entregado a ${done} de ${total}`;
}

/** People this phone cannot send to directly because they are not its contacts. */
export function unreachableNote(group) {
  if (group?.channel) return '';
  const missing = (group?.members ?? []).filter(member => !member.self && !member.contact).length;
  if (!missing) return '';
  return missing === 1
    ? '1 persona del grupo no está en tus contactos y no recibirá tus mensajes.'
    : `${missing} personas del grupo no están en tus contactos y no recibirán tus mensajes.`;
}

// WESH Air 1: files posted in a group. "Guardado" only after every chunk matched the file's Merkle root.
const sizeOf = bytes => {
  const value = Number(bytes) || 0;
  if (value < 1024) return `${value} B`;
  if (value < 1024 * 1024) return `${Math.round(value / 1024)} KB`;
  return `${(value / (1024 * 1024)).toFixed(1).replace('.', ',')} MB`;
};

/** How far a group file got on this phone, in words. */
export function groupFileLine(file, outgoing = false) {
  if (!file) return '';
  const size = sizeOf(file.size);
  const chunks = Math.max(1, Number(file.chunks) || 1);
  const received = Math.min(Math.max(0, Number(file.received) || 0), chunks);
  const percent = Math.floor((received / chunks) * 100);
  if (file.state === 'complete') return outgoing ? `Archivo · ${size}` : `Archivo · ${size} · guardado en este teléfono`;
  if (file.state === 'receiving') return `Descargando de miembros del grupo · ${percent} % de ${size}`;
  if (!received) return `Archivo · ${size} · no está guardado en este teléfono`;
  return `En pausa · ${percent} % de ${size}`;
}

/** The buttons a group file offers: open, pause, resume or download again, and free the space. */
export function groupFileActions(file) {
  if (!file) return [];
  if (file.state === 'complete') return ['open', 'release'];
  if (file.state === 'receiving') return ['pause', 'release'];
  return Number(file.received) > 0 ? ['resume', 'release'] : ['download'];
}

/** What sharing copies means, for the switch in the group screen. */
export function serveCopiesLine(group) {
  if (group?.channel) {
    return group.admin
      ? 'Los suscriptores descargan los archivos del canal desde tu teléfono.'
      : 'En un canal los archivos solo llegan desde quien lo creó.';
  }
  return group?.serveCopies === false
    ? 'No compartes tus copias. Los archivos que publicas tú se siguen enviando desde tu teléfono.'
    : 'Compartes tus copias de los archivos del grupo con otros miembros, también si quien lo publicó no está cerca.';
}
