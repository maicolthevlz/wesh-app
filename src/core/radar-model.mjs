// Radar 2.0 (WESH NEXT Block G): where each person sits on the radar, from real data only.
// Rings follow the signal band Android measured (or "same Wi-Fi"), never a distance. Angles come
// from a hash of the person's radar key, so a person keeps their place between refreshes and no
// position is invented to look like a map.
import {personRow, signalText} from './nexus-model.mjs';

export const RINGS = {cerca: 0.36, media: 0.62, red: 0.62, lejos: 0.88};
export const MAX_NODES = 24;

export function hashAngle(key) {
  let hash = 0x811c9dc5;
  for (const char of String(key)) {
    hash ^= char.codePointAt(0);
    hash = Math.imul(hash, 0x01000193) >>> 0;
  }
  return (hash / 0x100000000) * 2 * Math.PI;
}

/** Spreads people on the same ring so no two overlap, keeping their order around the circle. */
function spread(nodes, minGap) {
  if (nodes.length < 2) return nodes;
  const sorted = [...nodes].sort((a, b) => a.angle - b.angle);
  const gap = Math.min(minGap, (2 * Math.PI) / sorted.length);
  for (let pass = 0; pass < 3; pass++) {
    for (let i = 1; i < sorted.length; i++) {
      if (sorted[i].angle - sorted[i - 1].angle < gap) sorted[i].angle = sorted[i - 1].angle + gap;
    }
    const wrap = sorted[0].angle + 2 * Math.PI - sorted[sorted.length - 1].angle;
    if (wrap < gap) sorted[0].angle += gap - wrap;
  }
  return sorted;
}

export function radarNodes(people, {connecting = '', seen = new Set()} = {}) {
  const rows = (Array.isArray(people) ? people : []).slice(0, MAX_NODES).map(person => {
    const row = personRow(person);
    const signal = RINGS[person?.signal] ? person.signal : 'media';
    return {
      ...row,
      signal,
      lan: signal === 'red',
      kind: row.contact ? 'contact' : row.canConnect ? 'new' : 'closed',
      busy: connecting !== '' && connecting === row.key,
      fresh: !seen.has(row.key),
      ring: RINGS[signal],
      angle: hashAngle(row.key)
    };
  }).filter(node => node.key);
  const byRing = new Map();
  rows.forEach(node => byRing.set(node.ring, [...(byRing.get(node.ring) || []), node]));
  return [...byRing.entries()].flatMap(([ring, nodes]) => spread(nodes, 0.5 / ring)).map(node => ({
    ...node,
    x: +(node.ring * Math.cos(node.angle)).toFixed(4),
    y: +(node.ring * Math.sin(node.angle)).toFixed(4)
  }));
}

/** The sheet shown when a person on the radar is selected. */
export function nodeDetail(node) {
  if (!node) return null;
  const lines = [node.lan ? 'En tu misma red Wi-Fi' : `Señal: ${signalText(node.signal).toLowerCase()}`];
  if (node.kind === 'contact') lines.unshift('Contacto verificado');
  else if (node.kind === 'new') lines.unshift('Todavía no es tu contacto. Al agregarlo, los dos comparan un código de 6 dígitos.');
  else lines.unshift('Este teléfono no acepta contactos nuevos ahora.');
  return {
    title: node.name,
    lines,
    action: node.canConnect ? {key: node.key, label: node.busy ? 'Conectando…' : node.action} : null
  };
}

export const RADAR_NOTE = 'Los anillos muestran la fuerza de la señal, no la distancia ni la dirección.';
