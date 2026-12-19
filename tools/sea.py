"""Builds the shape of the sea for the offline map, which has only coastlines:  python tools/sea.py

The area is a little larger than the offline map. tools/build.py runs this too."""
import struct
import sys
from collections import defaultdict
from pathlib import Path

from places import ask

OUT = Path(__file__).parent.parent / "app/src/main/assets/sea.bin"
MAGIC, VERSION = b"FSEA", 1
SOUTH, WEST, NORTH, EAST = 40.88, 28.64, 41.28, 29.29
AT_SEA = {"Marmara": (40.95, 28.95), "Bosphorus": (41.0913, 29.0614), "Black Sea": (41.27, 29.20), "Golden Horn": (41.0245, 28.9650)}
ON_LAND = {"Taksim": (41.037, 28.985), "Kadıköy": (40.985, 29.035), "Airport": (41.26, 28.74), "Ümraniye": (41.03, 29.10)}


def chains(ways):
    """Join coastline pieces end to end. Water is always on their right."""
    start = defaultdict(list)
    for w in ways:
        start[w[0]].append(w)
    ends = {w[-1] for w in ways}
    out, used = [], set()
    for w in sorted(ways, key=lambda w: w[0] in ends):  # begin where no other piece leads in
        if id(w) in used:
            continue
        chain = list(w)
        used.add(id(w))
        while chain[-1] != chain[0]:
            following = [n for n in start[chain[-1]] if id(n) not in used]
            if not following:
                break
            used.add(id(following[0]))
            chain += following[0][1:]
        out.append(chain)
    return out


def inside(p):
    return SOUTH <= p[0] <= NORTH and WEST <= p[1] <= EAST


def crossing(a, b):
    """Where the line from a to b, with one end inside the box, meets its edge."""
    low, high = (a, b) if inside(a) else (b, a)
    for _ in range(40):
        mid = (low[0] + high[0]) / 2, (low[1] + high[1]) / 2
        low, high = (mid, high) if inside(mid) else (low, mid)
    return low


def along(p):
    """How far round the box an edge point is, clockwise from the north-west corner (0 to 4)."""
    sides = [(NORTH - p[0], 0 + (p[1] - WEST) / (EAST - WEST)), (EAST - p[1], 1 + (NORTH - p[0]) / (NORTH - SOUTH)),
             (p[0] - SOUTH, 2 + (EAST - p[1]) / (EAST - WEST)), (p[1] - WEST, 3 + (p[0] - SOUTH) / (NORTH - SOUTH))]
    return min(sides)[1] % 4


CORNERS = [(NORTH, WEST), (NORTH, EAST), (SOUTH, EAST), (SOUTH, WEST)]


def rings(ways):
    """Closed outlines. A point is at sea if it is inside an odd number of them."""
    closed, parts = [], []
    for chain in chains(ways):
        if chain[0] == chain[-1] and all(map(inside, chain)):
            closed.append(chain)
            continue
        if chain[0] == chain[-1]:  # an island across the edge: begin outside, so that no part is cut in two
            out = next(i for i, p in enumerate(chain) if not inside(p))
            chain = chain[out:] + chain[1:out + 1]
        part = [chain[0]] if inside(chain[0]) else None
        for a, b in zip(chain, chain[1:]):
            if inside(a) and inside(b):
                part.append(b)
            elif inside(b):
                part = [crossing(a, b), b]
            elif inside(a):
                parts.append(part + [crossing(a, b)])
                part = None
        if part and len(part) > 1:
            raise ValueError(f"a coastline stops inside the area, at {part[-1]}")
    # Where a coast leaves the box, follow the edge clockwise to the next coast that comes in.
    while parts:
        ring = parts.pop(0)
        first = along(ring[0])
        while True:
            here = along(ring[-1])
            options = [((along(p[0]) - here) % 4, i) for i, p in enumerate(parts)]
            step, i = min(options + [((first - here) % 4, -1)])
            ring += [CORNERS[(int(here) + k) % 4] for k in range(1, 5) if int(here) + k - here < step]
            if i < 0:
                break
            ring += parts.pop(i)
        closed.append(ring)
    return closed


def at_sea(found, p):
    hits = 0
    for ring in found:
        for a, b in zip(ring, ring[1:] + ring[:1]):
            hits += (a[0] > p[0]) != (b[0] > p[0]) and p[1] < a[1] + (p[0] - a[0]) * (b[1] - a[1]) / (b[0] - a[0])
    return hits % 2 == 1


def load(report):
    ways = [[(g["lat"], g["lon"]) for g in w["geometry"]]
            for w in ask(f'way["natural"="coastline"]({SOUTH - .02},{WEST - .02},{NORTH + .02},{EAST + .02});out geom;')]
    found = rings(ways)
    wrong = [n for n, p in AT_SEA.items() if not at_sea(found, p)] + [n for n, p in ON_LAND.items() if at_sea(found, p)]
    if wrong:
        raise ValueError(f"wrong side of the coast: {wrong}")
    out = bytearray(MAGIC + struct.pack("<II4d", VERSION, len(found), SOUTH, WEST, NORTH, EAST))
    for ring in found:
        out += struct.pack("<I", len(ring))
        for lat, lon in ring:
            out += struct.pack("<HH", round((lat - SOUTH) / (NORTH - SOUTH) * 65535), round((lon - WEST) / (EAST - WEST) * 65535))
    OUT.write_bytes(bytes(out))
    report(f"Sea: {len(found)} outlines, {sum(map(len, found))} points, {len(out) // 1000} kB")


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    load(print)
