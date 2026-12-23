import {importStreetFile, listStreetMaps, overlaps, removeStreetMap} from './street-map.mjs';
// WESH Safe offline map: a base map that ships inside WESH and needs no internet. It shows country
// outlines, lakes, the limits of departments and provinces, and towns with their names, from
// Natural Earth (public domain). It has no streets of its own: it tells roughly where a point is
// and how far and in which direction it lies from you. Streets appear only where the person
// imported a GeoJSON file of their own (street-map.mjs).

const KM_PER_DEGREE = 111.32;
export const MIN_SPAN_KM = 4;
export const MAX_SPAN_KM = 8000;
/** How close the map goes where the person imported streets. */
export const STREET_MIN_SPAN_KM = 0.4;
const STREET_SPAN_KM = 40, STREET_LABEL_SPAN_KM = 3;
const DIRECTIONS = ['norte', 'noreste', 'este', 'sureste', 'sur', 'suroeste', 'oeste', 'noroeste'];

/** Great-circle distance in kilometres (haversine). */
export function distanceKm(a, b) {
  const rad = Math.PI / 180;
  const dLat = (b.latitude - a.latitude) * rad;
  const dLon = (b.longitude - a.longitude) * rad;
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(a.latitude * rad) * Math.cos(b.latitude * rad) * Math.sin(dLon / 2) ** 2;
  return 2 * 6371.0088 * Math.asin(Math.min(1, Math.sqrt(h)));
}

/** Initial bearing from a to b, in degrees clockwise from north. */
export function bearing(a, b) {
  const rad = Math.PI / 180;
  const y = Math.sin((b.longitude - a.longitude) * rad) * Math.cos(b.latitude * rad);
  const x = Math.cos(a.latitude * rad) * Math.sin(b.latitude * rad) -
    Math.sin(a.latitude * rad) * Math.cos(b.latitude * rad) * Math.cos((b.longitude - a.longitude) * rad);
  return (Math.atan2(y, x) / rad + 360) % 360;
}

export function directionWord(degrees) {
  return DIRECTIONS[Math.round(((degrees % 360) + 360) % 360 / 45) % 8];
}

export function distanceText(km) {
  if (km < 1) return `${Math.max(10, Math.round(km * 100) * 10)} m`;
  if (km < 10) return `${km.toFixed(1).replace('.', ',')} km`;
  return `${Math.round(km).toLocaleString('es')} km`;
}

/** "A 3,2 km hacia el noreste", in plain words, from where you are to the point. */
export function routeLine(from, to) {
  const km = distanceKm(from, to);
  if (km < 0.03) return 'Estás en el punto.';
  return `A ${distanceText(km)} hacia el ${directionWord(bearing(from, to))} de ti, en línea recta.`;
}

/** Turns the shipped layers (deltas in hundredths of a degree) into absolute rings with their bounds. */
export function decodeMap(data) {
  const q = data.q || 100;
  const rings = list => (list || []).map(flat => {
    const points = new Float64Array(flat.length);
    let x = 0, y = 0, minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
    for (let i = 0; i < flat.length; i += 2) {
      x += flat[i]; y += flat[i + 1];
      points[i] = x / q; points[i + 1] = y / q;
      if (x < minX) minX = x; if (x > maxX) maxX = x;
      if (y < minY) minY = y; if (y > maxY) maxY = y;
    }
    return {points, box: [minX / q, minY / q, maxX / q, maxY / q]};
  });
  return {
    source: data.source || '',
    land: rings(data.land),
    lakes: rings(data.lakes),
    admin1: rings(data.admin1),
    places: (data.places || []).map(([name, lat, lon, rank]) => ({name, latitude: lat / q, longitude: lon / q, rank}))
  };
}

/** Which towns have room at a given width of view: big cities far out, small towns close in. */
export function rankLimit(spanKm) {
  if (spanKm > 3000) return 1;
  if (spanKm > 1200) return 3;
  if (spanKm > 500) return 5;
  if (spanKm > 150) return 7;
  if (spanKm > 50) return 9;
  return 10;
}

/** The span that shows both points with some room, for a first view. */
export function fitSpan(a, b) {
  if (!a || !b) return 60;
  return Math.min(MAX_SPAN_KM, Math.max(MIN_SPAN_KM, distanceKm(a, b) * 2.6));
}

let shipped = null;
export function loadMap(url = 'map/offline-map.json') {
  shipped ||= fetch(url).then(response => {
    if (!response.ok) throw new Error('El mapa sin conexión no está en esta versión de WESH.');
    return response.json();
  }).then(decodeMap).catch(error => { shipped = null; throw error; });
  return shipped;
}

/**
 * Draws [map] on [canvas]. [view] is the centre and the width of view in kilometres; [marks] are
 * the points to show: {latitude, longitude, kind: 'target' | 'me', label, accuracy}.
 */
export function drawMap(canvas, map, view, marks = [], streets = []) {
  const pen = canvas.getContext('2d');
  if (!pen) return;
  const ratio = window.devicePixelRatio || 1;
  const width = Math.max(1, Math.round(canvas.clientWidth * ratio));
  const height = Math.max(1, Math.round(canvas.clientHeight * ratio));
  if (canvas.width !== width) canvas.width = width;
  if (canvas.height !== height) canvas.height = height;
  const cos = Math.max(0.05, Math.cos(view.latitude * Math.PI / 180));
  const scale = width / view.span; // pixels per km
  const kx = KM_PER_DEGREE * cos * scale;
  const ky = KM_PER_DEGREE * scale;
  const x = lon => width / 2 + (lon - view.longitude) * kx;
  const y = lat => height / 2 - (lat - view.latitude) * ky;
  const halfLon = width / 2 / kx, halfLat = height / 2 / ky;
  const west = view.longitude - halfLon, east = view.longitude + halfLon;
  const south = view.latitude - halfLat, north = view.latitude + halfLat;
  const visible = box => box[2] >= west && box[0] <= east && box[3] >= south && box[1] <= north;
  const trace = ring => {
    const p = ring.points;
    pen.moveTo(x(p[0]), y(p[1]));
    for (let i = 2; i < p.length; i += 2) pen.lineTo(x(p[i]), y(p[i + 1]));
  };

  pen.fillStyle = '#0c1a22';
  pen.fillRect(0, 0, width, height);
  pen.beginPath();
  for (const ring of map.land) if (visible(ring.box)) { trace(ring); pen.closePath(); }
  pen.fillStyle = '#1c2c25';
  pen.fill('evenodd');
  pen.lineWidth = 1.2 * ratio;
  pen.strokeStyle = '#5d8a73';
  pen.stroke();
  pen.beginPath();
  for (const ring of map.lakes) if (visible(ring.box)) { trace(ring); pen.closePath(); }
  pen.fillStyle = '#0c1a22';
  pen.fill();
  if (view.span < 2500) {
    pen.beginPath();
    for (const ring of map.admin1) if (visible(ring.box)) trace(ring);
    pen.setLineDash([4 * ratio, 4 * ratio]);
    pen.lineWidth = 0.8 * ratio;
    pen.strokeStyle = '#3f6152';
    pen.stroke();
    pen.setLineDash([]);
  }

  // Streets the person imported, under the towns and points.
  const shownStreets = view.span <= STREET_SPAN_KM ? streets.filter(layer => visible(layer.box)) : [];
  if (shownStreets.length) {
    pen.beginPath();
    for (const layer of shownStreets) for (const line of layer.lines) if (visible(line.box)) trace(line);
    pen.lineWidth = (view.span < 8 ? 2 : 1) * ratio;
    pen.strokeStyle = '#8fa79a';
    pen.stroke();
  }

  // Towns, most important first; a label that would overlap another is left out.
  const streetTaken = [];
  const limit = rankLimit(view.span);
  const taken = [];
  const pins = marks.map(mark => [x(mark.longitude), y(mark.latitude)]);
  pen.font = `${12 * ratio}px "Hanken Grotesk", sans-serif`;
  pen.textBaseline = 'middle';
  for (const place of map.places) {
    if (place.rank > limit) break;
    if (place.longitude < west || place.longitude > east || place.latitude < south || place.latitude > north) continue;
    const px = x(place.longitude), py = y(place.latitude);
    const w = pen.measureText(place.name).width;
    // A name under one of the points moves to its right, so the point does not hide it.
    const pin = pins.find(([mx, my]) => Math.abs(mx - px) < 16 * ratio && Math.abs(my - py) < 16 * ratio);
    const tx = pin ? pin[0] + 14 * ratio : px + 6 * ratio;
    const box = [px - 4 * ratio, py - 8 * ratio, tx + w + 4 * ratio, py + 8 * ratio];
    if (taken.some(t => box[0] < t[2] && box[2] > t[0] && box[1] < t[3] && box[3] > t[1])) continue;
    taken.push(box);
    pen.fillStyle = '#a9c4b6';
    pen.beginPath();
    pen.arc(px, py, 2.5 * ratio, 0, Math.PI * 2);
    pen.fill();
    pen.lineWidth = 3 * ratio;
    pen.strokeStyle = '#0c1a22';
    pen.strokeText(place.name, tx, py);
    pen.fillStyle = '#dbe9e1';
    pen.fillText(place.name, tx, py);
  }

  if (shownStreets.length && view.span <= STREET_LABEL_SPAN_KM) {
    pen.font = `${11 * ratio}px "Hanken Grotesk", sans-serif`;
    for (const layer of shownStreets) for (const label of layer.labels) {
      if (label.longitude < west || label.longitude > east || label.latitude < south || label.latitude > north) continue;
      const px = x(label.longitude), py = y(label.latitude);
      const w = pen.measureText(label.name).width;
      const box = [px - w / 2 - 2, py - 7 * ratio, px + w / 2 + 2, py + 7 * ratio];
      if ([...taken, ...streetTaken].some(t => box[0] < t[2] && box[2] > t[0] && box[1] < t[3] && box[3] > t[1])) continue;
      streetTaken.push(box);
      pen.lineWidth = 3 * ratio;
      pen.strokeStyle = '#0c1a22';
      pen.strokeText(label.name, px - w / 2, py);
      pen.fillStyle = '#c9d8cf';
      pen.fillText(label.name, px - w / 2, py);
    }
  }

  const me = marks.find(mark => mark.kind === 'me');
  const target = marks.find(mark => mark.kind === 'target');
  if (me && target) {
    pen.beginPath();
    pen.moveTo(x(me.longitude), y(me.latitude));
    pen.lineTo(x(target.longitude), y(target.latitude));
    pen.setLineDash([6 * ratio, 5 * ratio]);
    pen.lineWidth = 2 * ratio;
    pen.strokeStyle = '#f2f5f3';
    pen.stroke();
    pen.setLineDash([]);
  }
  for (const mark of marks) {
    const px = x(mark.longitude), py = y(mark.latitude);
    if (Number.isFinite(mark.accuracy) && mark.accuracy > 0) {
      const radius = mark.accuracy / 1000 * scale;
      if (radius > 6 * ratio) {
        pen.beginPath();
        pen.arc(px, py, radius, 0, Math.PI * 2);
        pen.fillStyle = mark.kind === 'me' ? 'rgba(80,160,255,0.15)' : 'rgba(255,90,90,0.15)';
        pen.fill();
      }
    }
    pen.beginPath();
    pen.arc(px, py, (mark.kind === 'me' ? 7 : 9) * ratio, 0, Math.PI * 2);
    pen.fillStyle = mark.kind === 'me' ? '#4ea1ff' : '#ff5a5a';
    pen.fill();
    pen.lineWidth = 2.5 * ratio;
    pen.strokeStyle = '#ffffff';
    pen.stroke();
  }

  // Scale bar: a round distance about a fifth of the width.
  const target_km = view.span / 5;
  const step = [1, 2, 5].flatMap(n => [n / 100, n / 10, n, n * 10, n * 100, n * 1000]).sort((a, b) => a - b)
    .filter(n => n <= Math.max(0.01, target_km)).pop() || 0.01;
  const bar = step * scale;
  pen.fillStyle = '#f2f5f3';
  pen.fillRect(12 * ratio, height - 18 * ratio, bar, 3 * ratio);
  pen.font = `${11 * ratio}px "Hanken Grotesk", sans-serif`;
  pen.fillText(step < 1 ? `${Math.round(step * 1000)} m` : `${step.toLocaleString('es')} km`, 12 * ratio, height - 30 * ratio);
}

/**
 * Opens the full-screen offline map on [target] ({latitude, longitude, accuracy}). [locate] is an
 * optional async function that returns where this phone is; it is only called when the person asks.
 */
export function openOfflineMap({title, target, locate}) {
  document.querySelector('.map-viewer')?.remove();
  const viewer = document.createElement('div');
  viewer.className = 'map-viewer';
  viewer.setAttribute('role', 'dialog');
  viewer.setAttribute('aria-label', title || 'Mapa sin conexión');
  viewer.innerHTML = `<header class="map-head"><b class="map-title"></b><button class="btn q sm" type="button" data-map="close">Cerrar</button></header>
    <canvas class="map-canvas" aria-label="Mapa"></canvas>
    <p class="sm map-line" aria-live="polite"></p>
    <div class="map-tools">
      <button class="btn q sm" type="button" data-map="out" aria-label="Alejar">−</button>
      <button class="btn q sm" type="button" data-map="in" aria-label="Acercar">+</button>
      <button class="btn q sm" type="button" data-map="center">Centrar el punto</button>
      ${locate ? '<button class="btn q sm" type="button" data-map="me">Dónde estoy</button>' : ''}
      <button class="btn q sm" type="button" data-map="streets" aria-expanded="false">Calles</button>
    </div>
    <div class="map-streets stack" hidden></div>
    <p class="mut sm map-source"></p>`;
  viewer.querySelector('.map-title').textContent = title || 'Mapa sin conexión';
  document.body.append(viewer);
  const canvas = viewer.querySelector('canvas');
  const line = viewer.querySelector('.map-line');
  const view = {latitude: target.latitude, longitude: target.longitude, span: 60};
  let map = null, me = null, frame = 0, streets = [];
  const panel = viewer.querySelector('.map-streets');
  const source = viewer.querySelector('.map-source');
  const minSpan = () => {
    const half = view.span / 2 / KM_PER_DEGREE;
    return streets.some(layer => overlaps(layer.box, view.longitude - half * 2, view.latitude - half, view.longitude + half * 2, view.latitude + half))
      ? STREET_MIN_SPAN_KM : MIN_SPAN_KM;
  };
  const credits = () => {
    if (!map) return;
    const notes = [...new Set(streets.map(layer => layer.attribution))];
    const base = notes.length ? map.source.replace(/\s*Sin calles\.?/i, '') : map.source;
    source.textContent = [base, ...notes, 'Distancias en línea recta.'].join(' ');
  };
  const paintPanel = () => {
    panel.innerHTML = `<p class="sm">WESH no trae calles. Si las necesitas, cuando tengas internet exporta un GeoJSON de tu zona
      desde OpenStreetMap (por ejemplo con overpass turbo) e impórtalo aquí. Se queda solo en este teléfono.</p>
      ${streets.map(layer => `<div class="row"><span class="tx"><b></b><span class="sub">${layer.lines.length} líneas</span></span>
        <button class="btn q sm" type="button" data-map="street-go" data-id="${layer.id}">Ver</button>
        <button class="btn q sm d" type="button" data-map="street-remove" data-id="${layer.id}">Quitar</button></div>`).join('')}
      <label class="btn q sm">Importar GeoJSON<input type="file" accept=".geojson,.json,application/geo+json,application/json" hidden data-map-file></label>`;
    panel.querySelectorAll('.row b').forEach((node, i) => { node.textContent = streets[i].name; });
  };
  listStreetMaps().then(list => { streets = list; credits(); paint(); }).catch(() => {});
  panel.addEventListener('change', async event => {
    const input = event.target.closest('[data-map-file]');
    if (!input?.files?.[0]) return;
    line.textContent = 'Leyendo el mapa de calles…';
    try {
      const layer = await importStreetFile(input.files[0]);
      streets = await listStreetMaps();
      Object.assign(view, {latitude: (layer.box[1] + layer.box[3]) / 2, longitude: (layer.box[0] + layer.box[2]) / 2, span: 3});
      line.textContent = `Guardado: ${layer.name}, ${layer.lines.length} líneas.`;
    } catch (error) {
      line.textContent = error?.message || 'No se pudo importar el mapa.';
    }
    input.value = '';
    paintPanel(); credits(); paint();
  });

  const marks = () => [{...target, kind: 'target'}, ...(me ? [{...me, kind: 'me'}] : [])];
  const paint = () => {
    cancelAnimationFrame(frame);
    frame = requestAnimationFrame(() => { if (map) drawMap(canvas, map, view, marks(), streets); });
  };
  const close = () => { viewer.remove(); window.removeEventListener('resize', paint); };
  line.textContent = 'Cargando el mapa…';
  loadMap().then(value => {
    map = value;
    credits();
    line.textContent = 'Toca «Dónde estoy» para ver a qué distancia está.';
    if (!locate) line.textContent = '';
    paint();
  }).catch(error => { line.textContent = error.message; });

  // Drag to move, buttons to zoom: one finger is enough on a phone in a hurry.
  let drag = null;
  canvas.addEventListener('pointerdown', event => { drag = {x: event.clientX, y: event.clientY}; canvas.setPointerCapture(event.pointerId); });
  canvas.addEventListener('pointermove', event => {
    if (!drag) return;
    const perPixel = view.span / canvas.clientWidth;
    view.longitude -= (event.clientX - drag.x) * perPixel / (KM_PER_DEGREE * Math.max(0.05, Math.cos(view.latitude * Math.PI / 180)));
    view.latitude = Math.max(-85, Math.min(85, view.latitude + (event.clientY - drag.y) * perPixel / KM_PER_DEGREE));
    drag = {x: event.clientX, y: event.clientY};
    paint();
  });
  canvas.addEventListener('pointerup', () => { drag = null; });
  canvas.addEventListener('pointercancel', () => { drag = null; });
  window.addEventListener('resize', paint);
  viewer.addEventListener('click', async event => {
    const action = event.target.closest('[data-map]')?.dataset.map;
    if (action === 'close') return close();
    if (action === 'in') view.span = Math.max(minSpan(), view.span / 2);
    if (action === 'streets') {
      panel.hidden = !panel.hidden;
      event.target.setAttribute('aria-expanded', String(!panel.hidden));
      if (!panel.hidden) paintPanel();
    }
    if (action === 'street-go' || action === 'street-remove') {
      const layer = streets.find(item => item.id === event.target.dataset.id);
      if (layer && action === 'street-go') Object.assign(view, {latitude: (layer.box[1] + layer.box[3]) / 2, longitude: (layer.box[0] + layer.box[2]) / 2, span: 3});
      if (layer && action === 'street-remove' && confirm(`¿Quitar el mapa de calles «${layer.name}» de este teléfono?`)) {
        await removeStreetMap(layer.id);
        streets = await listStreetMaps();
        paintPanel(); credits();
      }
    }
    if (action === 'out') view.span = Math.min(MAX_SPAN_KM, view.span * 2);
    if (action === 'center') Object.assign(view, {latitude: target.latitude, longitude: target.longitude});
    if (action === 'me') {
      line.textContent = 'Buscando dónde estás…';
      try {
        me = await locate();
        line.textContent = routeLine(me, target);
        Object.assign(view, {latitude: (me.latitude + target.latitude) / 2, longitude: (me.longitude + target.longitude) / 2,
          span: fitSpan(me, target)});
      } catch (error) {
        line.textContent = error?.message || 'No se pudo saber dónde estás.';
      }
    }
    paint();
  });
  return {close, view, viewer};
}
