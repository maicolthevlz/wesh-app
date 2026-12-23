"""Builds src/map/offline-map.json, the base map WESH Safe draws with no internet.

Source: Natural Earth (https://www.naturalearthdata.com), public domain. Download these GeoJSON
files from https://github.com/nvkelso/natural-earth-vector/tree/master/geojson into one folder:

    ne_50m_admin_0_countries.geojson
    ne_10m_admin_1_states_provinces_lines.geojson
    ne_10m_populated_places_simple.geojson
    ne_50m_lakes.geojson

and run:  python scripts/offline-map.py <that folder>

Coordinates are kept in hundredths of a degree (about 1 km) and written as deltas, which is plenty
for a regional map and keeps the file small. There are no streets: this is not a street map.
"""
import json
import sys
from pathlib import Path

Q = 100  # units per degree
TOLERANCE = 1  # Douglas-Peucker tolerance, in units (0.01 degree)


def quantize(points):
    out = []
    for lon, lat, *_ in points:
        p = (round(lon * Q), round(lat * Q))
        if not out or out[-1] != p:
            out.append(p)
    return out


def simplify(points, tolerance=TOLERANCE):
    if len(points) < 3:
        return points
    keep = [False] * len(points)
    keep[0] = keep[-1] = True
    stack = [(0, len(points) - 1)]
    while stack:
        first, last = stack.pop()
        (x1, y1), (x2, y2) = points[first], points[last]
        dx, dy = x2 - x1, y2 - y1
        norm = (dx * dx + dy * dy) ** 0.5
        best, index = -1.0, -1
        for i in range(first + 1, last):
            x, y = points[i]
            if norm == 0:
                d = ((x - x1) ** 2 + (y - y1) ** 2) ** 0.5
            else:
                d = abs(dy * x - dx * y + x2 * y1 - y2 * x1) / norm
            if d > best:
                best, index = d, i
        if best > tolerance:
            keep[index] = True
            stack += [(first, index), (index, last)]
    return [p for p, k in zip(points, keep) if k]


def deltas(points):
    flat, px, py = [], 0, 0
    for x, y in points:
        flat += [x - px, y - py]
        px, py = x, y
    return flat


def rings(geometry):
    kind, coords = geometry['type'], geometry['coordinates']
    if kind == 'Polygon':
        return coords
    if kind == 'MultiPolygon':
        return [ring for polygon in coords for ring in polygon]
    if kind == 'LineString':
        return [coords]
    if kind == 'MultiLineString':
        return coords
    return []


def layer(path, minimum):
    out = []
    for feature in json.loads(Path(path).read_text(encoding='utf-8'))['features']:
        if not feature.get('geometry'):
            continue
        for ring in rings(feature['geometry']):
            points = simplify(quantize(ring))
            if len(points) >= minimum:
                out.append(deltas(points))
    return out


def places(path):
    out = []
    for feature in json.loads(Path(path).read_text(encoding='utf-8'))['features']:
        p = feature['properties']
        name = (p.get('name') or '').strip()
        if not name:
            continue
        lon, lat = feature['geometry']['coordinates'][:2]
        rank = p.get('scalerank')
        out.append([name, round(lat * Q), round(lon * Q), 10 if rank is None else int(rank)])
    out.sort(key=lambda place: place[3])
    return out


def main(folder):
    folder = Path(folder)
    data = {
        'v': 1,
        'q': Q,
        'source': 'Natural Earth (naturalearthdata.com), dominio público. Sin calles.',
        'land': layer(folder / 'ne_50m_admin_0_countries.geojson', 3),
        'lakes': layer(folder / 'ne_50m_lakes.geojson', 3),
        'admin1': layer(folder / 'ne_10m_admin_1_states_provinces_lines.geojson', 2),
        'places': places(folder / 'ne_10m_populated_places_simple.geojson'),
    }
    target = Path(__file__).resolve().parent.parent / 'src' / 'map' / 'offline-map.json'
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(json.dumps(data, ensure_ascii=False, separators=(',', ':')), encoding='utf-8')
    print(target, target.stat().st_size, {k: len(v) for k, v in data.items() if isinstance(v, list)})


if __name__ == '__main__':
    main(sys.argv[1])
