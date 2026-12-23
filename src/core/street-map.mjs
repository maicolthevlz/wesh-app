// Street maps the person brings: a GeoJSON file (for example exported from OpenStreetMap with
// overpass turbo while they still had internet) kept in this phone's WebView storage. WESH ships
// no street data of its own; these files are drawn on top of the Natural Earth base map.

export const MAX_FILE_BYTES = 15 * 1024 * 1024;
export const MAX_POINTS = 400_000;
export const MAX_MAPS = 5;
const DB_NAME = 'wesh-street-maps';
const STORE = 'maps';

const finite = value => typeof value === 'number' && Number.isFinite(value);
const validPoint = point => Array.isArray(point) && finite(point[0]) && finite(point[1]) &&
  Math.abs(point[0]) <= 180 && Math.abs(point[1]) <= 90;

/** True when the features carry OpenStreetMap tags, so its licence notice has to be shown. */
export function looksLikeOsm(collection, features) {
  const text = `${collection?.attribution || ''} ${collection?.copyright || ''} ${collection?.generator || ''}`.toLowerCase();
  if (text.includes('openstreetmap') || text.includes('overpass')) return true;
  return features.some(feature => {
    const props = feature?.properties || {};
    return 'osm_id' in props || '@id' in props || String(feature?.id || '').startsWith('way/') ||
      String(props.id || '').startsWith('way/');
  });
}

/**
 * Reads a GeoJSON text into the compact layer WESH draws: lines as flat [lon, lat, …] arrays with
 * their bounding box, and one label per named street. Throws an Error in plain Spanish when the
 * file cannot be used.
 */
export function parseStreets(text, fileName = 'Mapa') {
  if (typeof text !== 'string' || !text.trim()) throw new Error('El archivo está vacío.');
  if (text.length > MAX_FILE_BYTES) throw new Error('El archivo es demasiado grande: hasta 15 MB.');
  let data;
  try { data = JSON.parse(text); } catch { throw new Error('No es un archivo GeoJSON válido.'); }
  const features = data?.type === 'FeatureCollection' && Array.isArray(data.features) ? data.features
    : data?.type === 'Feature' ? [data] : null;
  if (!features) throw new Error('El GeoJSON debe ser una colección de elementos (FeatureCollection).');
  const lines = [], labels = [];
  let points = 0;
  const add = (coordinates, name) => {
    const clean = (coordinates || []).filter(validPoint);
    if (clean.length < 2) return;
    points += clean.length;
    if (points > MAX_POINTS) throw new Error('El mapa tiene demasiados puntos: elige una zona más pequeña.');
    const flat = new Array(clean.length * 2);
    const box = [Infinity, Infinity, -Infinity, -Infinity];
    clean.forEach(([lon, lat], i) => {
      flat[i * 2] = Math.round(lon * 1e6) / 1e6;
      flat[i * 2 + 1] = Math.round(lat * 1e6) / 1e6;
      box[0] = Math.min(box[0], lon); box[1] = Math.min(box[1], lat);
      box[2] = Math.max(box[2], lon); box[3] = Math.max(box[3], lat);
    });
    lines.push({points: flat, box});
    if (name) {
      // The label goes halfway along the street; with an even count, between the two middle points.
      const half = clean.length / 2;
      const [a, b] = clean.length % 2 ? [clean[Math.floor(half)], clean[Math.floor(half)]] : [clean[half - 1], clean[half]];
      labels.push({name, longitude: Math.round((a[0] + b[0]) / 2 * 1e6) / 1e6, latitude: Math.round((a[1] + b[1]) / 2 * 1e6) / 1e6});
    }
  };
  for (const feature of features) {
    const geometry = feature?.geometry;
    const rawName = feature?.properties?.name;
    const name = typeof rawName === 'string' ? rawName.trim().slice(0, 60) : '';
    switch (geometry?.type) {
      case 'LineString': add(geometry.coordinates, name); break;
      case 'MultiLineString': (geometry.coordinates || []).forEach((part, i) => add(part, i === 0 ? name : '')); break;
      case 'Polygon': (geometry.coordinates || []).forEach(ring => add(ring, '')); break;
      case 'MultiPolygon': (geometry.coordinates || []).forEach(polygon => (polygon || []).forEach(ring => add(ring, ''))); break;
    }
  }
  if (!lines.length) throw new Error('El archivo no tiene calles ni contornos que se puedan dibujar.');
  const box = lines.reduce((all, line) => [Math.min(all[0], line.box[0]), Math.min(all[1], line.box[1]),
    Math.max(all[2], line.box[2]), Math.max(all[3], line.box[3])], [Infinity, Infinity, -Infinity, -Infinity]);
  const osm = looksLikeOsm(data, features);
  return {
    id: `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`,
    name: String(fileName).replace(/\.(geo)?json$/i, '').slice(0, 60) || 'Mapa',
    attribution: osm ? 'Calles © colaboradores de OpenStreetMap, licencia ODbL.' : 'Calles de un archivo que importaste.',
    box, lines, labels, points, imported: Date.now()
  };
}

/** Whether a layer covers part of what is on screen. */
export const overlaps = (box, west, south, east, north) => box[2] >= west && box[0] <= east && box[3] >= south && box[1] <= north;

function openDb() {
  return new Promise((resolve, reject) => {
    if (typeof indexedDB === 'undefined') return reject(new Error('Este navegador no puede guardar mapas.'));
    const request = indexedDB.open(DB_NAME, 1);
    request.onupgradeneeded = () => request.result.createObjectStore(STORE, {keyPath: 'id'});
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error || new Error('No se pudo abrir el almacén de mapas.'));
  });
}

function run(mode, work) {
  return openDb().then(db => new Promise((resolve, reject) => {
    const tx = db.transaction(STORE, mode);
    const result = work(tx.objectStore(STORE));
    tx.oncomplete = () => { db.close(); resolve(result?.result); };
    tx.onerror = () => { db.close(); reject(tx.error || new Error('No se pudo guardar el mapa.')); };
  }));
}

let cache = null;

export async function listStreetMaps() {
  if (!cache) cache = (await run('readonly', store => store.getAll())) || [];
  return cache;
}

export async function saveStreetMap(layer) {
  const maps = await listStreetMaps();
  if (maps.length >= MAX_MAPS) throw new Error(`Puedes guardar hasta ${MAX_MAPS} mapas de calles. Quita uno primero.`);
  await run('readwrite', store => store.put(layer));
  cache = [...maps, layer];
  return layer;
}

export async function removeStreetMap(id) {
  await run('readwrite', store => store.delete(id));
  cache = (cache || []).filter(map => map.id !== id);
}

/** Reads a file the person picked and keeps it. */
export async function importStreetFile(file) {
  if (!file) throw new Error('No elegiste ningún archivo.');
  if (file.size > MAX_FILE_BYTES) throw new Error('El archivo es demasiado grande: hasta 15 MB.');
  return saveStreetMap(parseStreets(await file.text(), file.name));
}
