#!/usr/bin/env python3
"""Builds the VIP world map assets from Natural Earth 1:50m admin-0 countries (public domain).

Usage (from this directory):
  curl -LO https://raw.githubusercontent.com/nvkelso/natural-earth-vector/master/geojson/ne_50m_admin_0_countries.geojson
  python3 gen_world_map.py 3 12 ne_50m_admin_0_countries.geojson
  cp vip_world.txt vip_dots.txt ../../app/src/main/assets/vip/

vip_world.txt  land outlines, Miller projection, map units = 0.001 rad, one SVG path per line
vip_dots.txt   the dotted landmass: one line per grid row "y x0-x1 x2-x3 ..." (cell centres, grid step STEP)

Projection (must match VipGeo.project): x = (lon + 180) in radians * 1000,
y = (miller(LAT_TOP) - miller(lat)) * 1000, miller(lat) = 1.25 * ln(tan(pi/4 + 0.4 * lat)).
"""
import json, math, sys

LAT_TOP = 84.0
LAT_BOTTOM = -58.0
TOL = float(sys.argv[1]) if len(sys.argv) > 1 else 3.0
STEP = int(sys.argv[2]) if len(sys.argv) > 2 else 12
MIN_AREA = 60.0  # square map units; drops specks of islands


def miller(lat):
    return 1.25 * math.log(math.tan(math.pi / 4 + 0.4 * math.radians(lat)))


def project(lon, lat):
    lat = max(LAT_BOTTOM, min(LAT_TOP, lat))
    return (math.radians(lon + 180.0) * 1000.0, (miller(LAT_TOP) - miller(lat)) * 1000.0)


def dp(points, tol):
    if len(points) < 3:
        return points
    keep = [False] * len(points)
    keep[0] = keep[-1] = True
    stack = [(0, len(points) - 1)]
    while stack:
        a, b = stack.pop()
        ax, ay = points[a]; bx, by = points[b]
        dx, dy = bx - ax, by - ay
        n = math.hypot(dx, dy)
        best, idx = -1.0, -1
        for i in range(a + 1, b):
            px, py = points[i]
            d = abs(dy * px - dx * py + bx * ay - by * ax) / n if n > 0 else math.hypot(px - ax, py - ay)
            if d > best:
                best, idx = d, i
        if best > tol:
            keep[idx] = True
            stack.append((a, idx)); stack.append((idx, b))
    return [p for p, k in zip(points, keep) if k]


def area(ring):
    s = 0.0
    for i in range(len(ring)):
        x1, y1 = ring[i]; x2, y2 = ring[(i + 1) % len(ring)]
        s += x1 * y2 - x2 * y1
    return abs(s) / 2


data = json.load(open(sys.argv[3] if len(sys.argv) > 3 else 'ne_50m_admin_0_countries.geojson'))
paths = []
polys = []  # list of polygons, each a list of rings (projected, unsimplified-ish) for the dot raster
for f in data['features']:
    if f['properties'].get('NAME') == 'Antarctica':
        continue
    g = f['geometry']
    shapes = g['coordinates'] if g['type'] == 'MultiPolygon' else [g['coordinates']]
    for poly in shapes:
        rings = []
        for ring in poly:
            pts = [project(lon, lat) for lon, lat in ring]
            rings.append(pts)
        polys.append(rings)
        for k, pts in enumerate(rings):
            if area(pts) < MIN_AREA:
                continue
            s = dp(pts, TOL)
            r = []
            for x, y in s:
                p = (round(x), round(y))
                if not r or r[-1] != p:
                    r.append(p)
            if len(r) > 1 and r[0] == r[-1]:
                r.pop()
            if len(r) < 3:
                continue
            out = [f"M{r[0][0]} {r[0][1]}"]
            px, py = r[0]
            for x, y in r[1:]:
                out.append(f"l{x - px} {y - py}".replace(" -", "-"))
                px, py = x, y
            paths.append("".join(out) + "z")

open('vip_world.txt', 'w').write("\n".join(paths) + "\n")

# Dot raster: even-odd per polygon, union across polygons.
W = math.radians(360) * 1000
H = (miller(LAT_TOP) - miller(LAT_BOTTOM)) * 1000
rows = []
y = STEP / 2
while y < H:
    cells = set()
    for rings in polys:
        xs = []
        for ring in rings:
            n = len(ring)
            for i in range(n):
                x1, y1 = ring[i]; x2, y2 = ring[(i + 1) % n]
                if (y1 <= y < y2) or (y2 <= y < y1):
                    xs.append(x1 + (y - y1) * (x2 - x1) / (y2 - y1))
        xs.sort()
        for a, b in zip(xs[0::2], xs[1::2]):
            c0 = math.ceil((a - STEP / 2) / STEP)
            c1 = math.floor((b - STEP / 2) / STEP)
            for c in range(c0, c1 + 1):
                cells.add(c)
    if cells:
        cs = sorted(cells)
        runs = []
        start = prev = cs[0]
        for c in cs[1:]:
            if c != prev + 1:
                runs.append((start, prev)); start = c
            prev = c
        runs.append((start, prev))
        rows.append(f"{round(y)} " + " ".join(f"{int(a * STEP + STEP / 2)}-{int(b * STEP + STEP / 2)}" for a, b in runs))
    y += STEP
open('vip_dots.txt', 'w').write(f"# step {STEP}\n" + "\n".join(rows) + "\n")
print("W", W, "H", H, "paths", len(paths), "dots rows", len(rows))
