import test from 'node:test';
import assert from 'node:assert/strict';
import {MAX_POINTS, looksLikeOsm, overlaps, parseStreets} from '../src/core/street-map.mjs';

const street = (name, coordinates, extra = {}) => ({type: 'Feature', properties: {name, ...extra}, geometry: {type: 'LineString', coordinates}});

test('lee calles con nombre y contornos de un GeoJSON', () => {
  const layer = parseStreets(JSON.stringify({type: 'FeatureCollection', features: [
    street('Calle 10', [[-75.57, 6.25], [-75.569, 6.251], [-75.568, 6.252]]),
    {type: 'Feature', properties: {}, geometry: {type: 'Polygon', coordinates: [[[-75.571, 6.249], [-75.570, 6.249], [-75.570, 6.250], [-75.571, 6.249]]]}},
    {type: 'Feature', properties: {name: 'Punto'}, geometry: {type: 'Point', coordinates: [-75.5, 6.2]}}
  ]}), 'centro.geojson');
  assert.equal(layer.name, 'centro');
  assert.equal(layer.lines.length, 2);
  assert.deepEqual(layer.labels, [{name: 'Calle 10', longitude: -75.569, latitude: 6.251}]);
  assert.deepEqual(layer.box, [-75.571, 6.249, -75.568, 6.252]);
  assert.match(layer.attribution, /archivo que importaste/);
  assert.ok(overlaps(layer.box, -75.6, 6.2, -75.5, 6.3));
  assert.ok(!overlaps(layer.box, -74.1, 4.6, -74.0, 4.7));
});

test('reconoce datos de OpenStreetMap y muestra su licencia', () => {
  const osm = {type: 'FeatureCollection', generator: 'overpass-turbo', features: [street('Carrera 7', [[-74.07, 4.6], [-74.07, 4.61]])]};
  assert.match(parseStreets(JSON.stringify(osm)).attribution, /OpenStreetMap.*ODbL/);
  assert.ok(looksLikeOsm({}, [{id: 'way/123', properties: {}}]));
  assert.ok(!looksLikeOsm({}, [{properties: {name: 'x'}}]));
});

test('rechaza archivos que no sirven, sin dañar nada', () => {
  assert.throws(() => parseStreets(''), /vacío/);
  assert.throws(() => parseStreets('{nope'), /GeoJSON válido/);
  assert.throws(() => parseStreets('{"type":"Topology"}'), /FeatureCollection/);
  assert.throws(() => parseStreets(JSON.stringify({type: 'FeatureCollection', features: [street('x', [[500, 6], [-75, 99]])]})), /no tiene calles/);
  const huge = Array.from({length: MAX_POINTS + 2}, (_, i) => [-75 + i * 1e-7, 6]);
  assert.throws(() => parseStreets(JSON.stringify({type: 'FeatureCollection', features: [street('larga', huge)]})), /demasiados puntos/);
});

test('el nombre de una calle de dos puntos va en su mitad', () => {
  const layer = parseStreets(JSON.stringify({type: 'FeatureCollection', features: [street('Calle 1', [[-75.58, 6.24], [-75.57, 6.24]])]}));
  assert.deepEqual(layer.labels, [{name: 'Calle 1', longitude: -75.575, latitude: 6.24}]);
});
