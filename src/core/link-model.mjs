// WESH Link (WESH NEXT Block F): how Link messages read in a chat, and small checks before asking.
// The native side (LinkMessage in nexus/LinkPolicy.kt) writes these messages; the formats match.

const OFFER = '[WESH Link] Disponible';
const WITHDRAW = '[WESH Link] Ya no disponible';
const REQUEST = '[WESH Link] Pedido';
const ANSWER = '[WESH Link] Respuesta';
const REFUSED = '[WESH Link] No se pudo';

/** Reads a chat body as a Link message, or null. Anything that does not match exactly is plain text. */
export function parseLink(body) {
  if (typeof body !== 'string' || !body.startsWith('[WESH Link] ')) return null;
  const lines = body.split('\n');
  switch (lines[0]) {
    case REQUEST: return lines.length === 2 && isHttpsUrl(lines[1]) ? {kind: 'request', url: lines[1]} : null;
    case WITHDRAW: return lines.length === 1 ? {kind: 'withdraw'} : null;
    case OFFER: {
      if (lines.length !== 3 || !lines[1].startsWith('Sitios: ')) return null;
      const sites = lines[1].slice(8).split(', ').filter(Boolean);
      const count = Number(lines[2].replace(/^Hasta /, '').replace(/ pedidos al día$/, ''));
      return sites.length && Number.isInteger(count) && count > 0 ? {kind: 'offer', sites, dailyRequests: count} : null;
    }
    case ANSWER: {
      const match = lines.length === 3 && /^Estado: (\d{3}) · (\d+) bytes de texto$/.exec(lines[2]);
      return match ? {kind: 'answer', url: lines[1], status: Number(match[1]), bytes: Number(match[2])} : null;
    }
    case REFUSED: return lines.length === 3 && lines[2].startsWith('Motivo: ') ? {kind: 'refused', url: lines[1], reason: lines[2].slice(8)} : null;
  }
  return null;
}

/** An address WESH Link can ask for: https, standard port, no user name, a DNS name. */
export function isHttpsUrl(text) {
  if (typeof text !== 'string' || text.length > 2048 || /\s/.test(text)) return false;
  let url;
  try { url = new URL(text); } catch { return false; }
  return url.protocol === 'https:' && !url.username && !url.password && (url.port === '' || url.port === '443') &&
    url.hostname.includes('.') && !/^[\d.]+$/.test(url.hostname) && !url.hostname.startsWith('[');
}

/** Adds https:// when the person typed only a site and path. */
export function normalizeUrl(text) {
  const clean = String(text || '').trim();
  return /^[a-z][a-z0-9+.-]*:/i.test(clean) ? clean : `https://${clean}`;
}

/** The contact's latest word about Link, from the messages on screen: an offer, or null. */
export function activeOffer(messages) {
  for (let index = (messages || []).length - 1; index >= 0; index--) {
    const message = messages[index];
    if (message.outgoing || message.deleted) continue;
    const link = parseLink(message.body);
    if (link?.kind === 'offer') return {...link, id: message.id};
    if (link?.kind === 'withdraw') return null;
  }
  return null;
}

export function formatBytes(bytes) {
  const value = Number(bytes) || 0;
  if (value >= 1024 * 1024) return `${(value / (1024 * 1024)).toFixed(value % (1024 * 1024) ? 1 : 0)} MB`;
  if (value >= 1024) return `${Math.round(value / 1024)} KB`;
  return `${value} bytes`;
}

/** The headline a chat shows for a Link message. */
export function linkHeadline(link, outgoing) {
  switch (link?.kind) {
    case 'offer': return outgoing ? 'Ofreciste WESH Link' : 'Te ofrece WESH Link';
    case 'withdraw': return outgoing ? 'Dejaste de ofrecer WESH Link' : 'Ya no ofrece WESH Link';
    case 'request': return outgoing ? 'Pediste una página por WESH Link' : 'Te pide una página por WESH Link';
    case 'answer': return outgoing ? 'Enviaste la página pedida' : 'Llegó la página que pediste';
    case 'refused': return outgoing ? 'WESH Link no pudo traer la página' : 'No se pudo traer la página';
  }
  return '';
}

/** The detail under the headline, in plain words. */
export function linkDetail(link) {
  switch (link?.kind) {
    case 'offer': return `Sitios: ${link.sites.join(', ')}. Hasta ${link.dailyRequests} pedidos al día.`;
    case 'request': return link.url;
    case 'answer': return link.bytes
      ? `${link.url}. Llega como archivo de texto de ${formatBytes(link.bytes)}, sin imágenes ni código.`
      : `${link.url}. El sitio no devolvió texto (estado ${link.status}).`;
    case 'refused': return `${link.url}. ${link.reason}.`;
  }
  return '';
}
