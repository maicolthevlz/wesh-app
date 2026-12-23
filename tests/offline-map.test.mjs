import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {bearing, decodeMap, directionWord, distanceKm, distanceText, fitSpan, rankLimit, routeLine} from '../src/core/offline-map.mjs';

const bogota = {latitude: 4.711, longitude: -74.0721};
const medellin = {latitude: 6.2442, longitude: -75.5812};

test('distances and directions are the straight-line ones', () => {
  const km = distanceKm(bogota, medellin);
  assert.ok(km > 235 && km < 245, `Bogotá–Medellín ${km}`);
  assert.equal(directionWord(bearing(bogota, medellin)), 'noroeste');
  assert.equal(directionWord(0), 'norte');
  assert.equal(directionWord(359), 'norte');
  assert.equal(directionWord(135), 'sureste');
  assert.equal(distanceText(0.234), '230 m');
  assert.equal(distanceText(3.25), '3,3 km');
  assert.equal(routeLine(bogota, bogota), 'Estás en el punto.');
  assert.match(routeLine(bogota, medellin), /^A \d+ km hacia el noroeste de ti, en línea recta\.$/);
});

test('views fit both points and show fewer towns from far away', () => {
  assert.ok(fitSpan(bogota, medellin) > 600);
  assert.equal(fitSpan(bogota, {latitude: 4.7111, longitude: -74.0721}), 4);
  assert.equal(fitSpan(null, bogota), 60);
  assert.ok(rankLimit(5000) < rankLimit(100));
});

test('the shipped map decodes, is public domain and knows real places', async () => {
  const map = decodeMap(JSON.parse(await readFile('src/map/offline-map.json', 'utf8')));
  assert.match(map.source, /Natural Earth/);
  assert.match(map.source, /dominio público/);
  assert.ok(map.land.length > 1000 && map.admin1.length > 1000 && map.places.length > 5000);
  const capital = map.places.find(place => place.name === 'Bogota' || place.name === 'Bogotá');
  assert.ok(capital, 'Bogotá is listed');
  assert.ok(distanceKm(capital, bogota) < 15);
  // Capitals rank first (Natural Earth scalerank 0), so they show from far away.
  assert.equal(capital.rank, 0);
  // Colombia's outline holds Bogotá: some land ring's bounds cover it.
  assert.ok(map.land.some(ring => ring.box[0] <= bogota.longitude && ring.box[2] >= bogota.longitude &&
    ring.box[1] <= bogota.latitude && ring.box[3] >= bogota.latitude));
});
