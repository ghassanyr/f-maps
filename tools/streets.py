"""Builds the streets that people can walk along, from OpenStreetMap:  python tools/streets.py

It also corrects the walking times between stops in network.bin, which model.py can only guess from the
straight line. tools/build.py runs this too."""
import heapq
import math
import shutil
import struct
import sys
import urllib.request
import zlib
from array import array
from bisect import bisect_left
from collections import defaultdict
from datetime import date
from itertools import accumulate, islice
from pathlib import Path

from model import BUS, FERRY, INTERCHANGE_LIMIT_M, WALK_DETOUR, WALK_LIMIT_M, WALK_SPEED, metres
from web import CACHE

ASSETS = Path(__file__).parent.parent / "app/src/main/assets"
OUT, NETWORK = ASSETS / "streets.bin", ASSETS / "network.bin"
MAGIC, VERSION = b"FSTR", 1

UNIT = 1e-5  # degrees, about a metre
NEAR_M = 1500  # streets further than this from every stop are left out
SNAP_M = 200  # a stop further than this from every street keeps its straight lines
LINK_M = 1200  # a longer way between two stops is not worth a change
JOIN_M = 25  # a stop touches every street this close to it, not only the nearest one
ROUND_M = 150  # a longer way from the nearest street to another one beside the stop is a gap in the map
LONE_M = 5000  # smaller groups of streets that touch no other street are left out
CELL = 0.002  # degrees; for finding what is near a point

# A ready-made part of OpenStreetMap with all of Istanbul, about 175 MB, renewed every day.
EXTRACT = "https://download.openstreetmap.fr/extracts/europe/turkey/marmara-latest.osm.pbf"

NOT_FOR_WALKING = set("motorway motorway_link construction proposed abandoned raceway bus_guideway platform rest_area services".split())


def walkable(tags):
    """Whether people can walk along a way. Trunk roads count only where the map says so; driveways lead nowhere."""
    kind, foot = tags.get("highway"), tags.get("foot")
    if not kind or kind in NOT_FOR_WALKING or foot in ("no", "private"):
        return False
    if kind in ("trunk", "trunk_link"):
        return foot in ("yes", "designated", "permissive") or tags.get("sidewalk") in ("both", "left", "right", "yes", "separate")
    return tags.get("access") not in ("no", "private") and tags.get("service") not in ("parking_aisle", "driveway", "drive-through")


def raised(tags):
    return tags.get("bridge", "no") != "no" or tags.get("tunnel", "no") != "no"


def in_the_way(tags):
    """2 if nobody can step across a way: highways, railways and rivers. 1 for each side of a divided road, else 0."""
    if tags.get("tunnel", "no") != "no":
        return 0
    kind = tags.get("highway", "").removesuffix("_link")
    if kind in ("motorway", "trunk") and not walkable(tags) or tags.get("railway") in ("rail", "light_rail", "subway") \
            or tags.get("waterway") in ("river", "canal", "stream"):
        return 2
    return int(kind in ("trunk", "primary", "secondary", "tertiary") and tags.get("oneway") == "yes")


# ------------------------------------------------------------ the timetable file

def open_network(path):
    """The file up to its walking links, what comes after them, and its stops as (lat, lon, mode)."""
    data = path.read_bytes()
    at = 0

    def get(fmt):
        nonlocal at
        values = struct.unpack_from("<" + fmt, data, at)
        at += struct.calcsize("<" + fmt)
        return values

    magic, version, _, strings = get("4sIII")
    if magic != b"FMAP" or version != 2:
        raise ValueError("network.bin has another format")
    for _ in range(strings):
        at += 2 + struct.unpack_from("<H", data, at)[0]
    stops = []
    for _ in range(get("I")[0]):
        _, _, _, lat, lon, mode = get("IIIiiB")
        stops.append((lat / 1e6, lon / 1e6, mode))
    lines = get("I")[0]
    at += 18 * lines
    for _ in range(get("I")[0]):
        _, _, _, stop_count, trip_count = get("HIIHH")
        at += 4 * stop_count + 5 * trip_count
    before = data[:at]
    links = get("I")[0]
    at += 4 * (len(stops) + 1) + 4 * links
    return before, data[at:], stops


def save_links(path, before, after, count, links):
    """Links are (stop, other stop, seconds), in the order of their first stop."""
    first = [0] * (count + 1)
    for a, _, _ in links:
        first[a + 1] += 1
    for i in range(count):
        first[i + 1] += first[i]
    body = struct.pack("<I", len(links)) + struct.pack(f"<{count + 1}I", *first)
    body += struct.pack(f"<{len(links)}H", *(b for _, b, _ in links)) + struct.pack(f"<{len(links)}H", *(s for _, _, s in links))
    path.write_bytes(before + body + after)


# ------------------------------------------------------------ the map file

def download():
    """The extract, kept in the cache like every other download, but written piece by piece as it is large."""
    path = CACHE / "marmara.osm.pbf"
    if not path.exists():
        CACHE.mkdir(parents=True, exist_ok=True)
        part = path.with_suffix(".tmp")
        request = urllib.request.Request(EXTRACT, headers={"User-Agent": "istanbul-transit-builder/1.0"})
        with urllib.request.urlopen(request, timeout=60) as reply, open(part, "wb") as out:
            shutil.copyfileobj(reply, out, 1 << 20)
            size = int(reply.headers["Content-Length"])
        if part.stat().st_size != size:
            raise OSError("incomplete download")
        part.replace(path)
    return path


def fields(data):
    """The fields of a protocol buffer as (number, value): whole numbers, or bytes for everything longer."""
    at, end = 0, len(data)

    def varint():
        nonlocal at
        value = shift = 0
        while True:
            b = data[at]
            at += 1
            value |= (b & 127) << shift
            if b < 128:
                return value
            shift += 7

    while at < end:
        key = varint()
        kind = key & 7
        if kind == 0:
            yield key >> 3, varint()
        elif kind == 2:
            size = varint()
            at += size
            yield key >> 3, data[at - size:at]
        else:
            raise ValueError("unexpected kind of field")


def numbers(data):
    """A packed list of whole numbers."""
    out, value, shift = [], 0, 0
    for b in data:
        if b < 128:
            out.append(value | b << shift)
            value = shift = 0
        else:
            value |= (b & 127) << shift
            shift += 7
    return out


def running(data):
    """A packed list in which each number is the step from the one before it."""
    return accumulate((n >> 1) ^ -(n & 1) for n in numbers(data))


def blocks(path):
    """The blocks of an OpenStreetMap file, unpacked."""
    with open(path, "rb") as f:
        while size := f.read(4):
            head = dict(fields(f.read(int.from_bytes(size, "big"))))
            blob = dict(fields(f.read(head[3])))
            if head[1] == b"OSMData":
                yield blob[1] if 1 in blob else zlib.decompress(blob[3])


def read_map(path, near):
    """Streets as (lat, lon, ends, high): every point of a street that lies in one of the [near] cells, in UNIT,
    each stretch between two neighbours as a pair of points, and which points are on bridges or in tunnels.
    After them, each stretch that is in the way, as (lat, lon, lat, lon, how much)."""
    ids, lat, lon = array("q"), array("i"), array("i")
    number = None  # of each point of a street, in the order of ids
    out_lat, out_lon, ends, high, walls = array("i"), array("i"), array("i"), bytearray(), array("i")
    cell = round(CELL * 1e7)
    for block in blocks(path):
        parts = defaultdict(list)
        for key, value in fields(block):
            parts[key].append(value)
        if parts.get(17, [100]) != [100] or parts.get(19, [0]) != [0] or parts.get(20, [0]) != [0]:
            raise ValueError("positions in another unit")
        words = None
        for group in parts[2]:
            for key, value in fields(group):
                if key == 2:  # points
                    dense = dict(fields(value))
                    for i, y, x in zip(running(dense[1]), running(dense[8]), running(dense[9])):
                        if y // cell << 20 | x // cell in near:
                            ids.append(i)
                            lat.append(y)
                            lon.append(x)
                elif key == 3:  # ways, which come after all points
                    if number is None:
                        if any(b <= a for a, b in zip(ids, islice(ids, 1, None))):
                            raise ValueError("the points are not in order")
                        number = array("i", [-1]) * len(ids)
                    if words is None:
                        words = [w for _, w in fields(parts[1][0])]
                        wanted = {i for i, w in enumerate(words) if w in (b"highway", b"railway", b"waterway")}
                    way = dict(fields(value))
                    keys = numbers(way.get(2, b""))
                    if wanted.isdisjoint(keys):
                        continue
                    tags = {words[k].decode(): words[v].decode() for k, v in zip(keys, numbers(way[3]))}
                    street, wall = walkable(tags), in_the_way(tags)
                    if not street and not wall:
                        continue
                    last = before = -1
                    for n in running(way[8]):
                        at = bisect_left(ids, n)
                        if at == len(ids) or ids[at] != n:
                            last = before = -1  # far from every stop
                            continue
                        if wall:
                            if before >= 0:
                                walls.extend(round(v / (UNIT * 1e7)) for v in (lat[before], lon[before], lat[at], lon[at]))
                                walls.append(wall)
                            before = at
                        if not street:
                            continue
                        here = number[at]
                        if here < 0:
                            here = number[at] = len(out_lat)
                            out_lat.append(round(lat[at] / (UNIT * 1e7)))
                            out_lon.append(round(lon[at] / (UNIT * 1e7)))
                            high.append(0)
                        high[here] |= raised(tags)
                        if last >= 0 and last != here:
                            ends.append(last)
                            ends.append(here)
                        last = here
    return (out_lat, out_lon, ends, high), walls


# ------------------------------------------------------------ from ways to a network

class Streets:
    """Junctions at (lat, lon), and pieces of street between two of them, each with the points in between.
    All positions are whole numbers of UNIT."""

    def __init__(self):
        self.lat, self.lon = array("i"), array("i")
        self.pieces = []  # (from, to, (lat, lon, lat, lon, ...), whether it is on a bridge or in a tunnel)

    def line(self, piece):
        a, b, between, _ = piece
        return [(self.lat[a], self.lon[a]), *zip(between[::2], between[1::2]), (self.lat[b], self.lon[b])]

    def sort(self):
        """Puts neighbours together, for small steps in the file."""
        order = sorted(range(len(self.lat)), key=lambda i: (self.lat[i] // 200, self.lon[i], self.lat[i]))
        number = array("i", bytes(4 * len(order)))
        for n, i in enumerate(order):
            number[i] = n
        self.lat, self.lon = array("i", (self.lat[i] for i in order)), array("i", (self.lon[i] for i in order))
        for n, (a, b, between, high) in enumerate(self.pieces):
            self.pieces[n] = number[a], number[b], between, high
        self.pieces.sort(key=lambda p: (p[0], p[1]))


def gap(a, b):
    """Metres between two positions in UNIT."""
    return math.hypot((a[0] - b[0]) * 1.11195, (a[1] - b[1]) * 1.11195 * math.cos(math.radians((a[0] + b[0]) / 2 * UNIT)))


def length(line):
    return sum(gap(a, b) for a, b in zip(line, line[1:]))


def beside(p, a, b):
    """How far p is from the line a to b, in metres, and how far along the nearest point is, 0 to 1."""
    east = math.cos(math.radians(p[0] * UNIT))
    dy, dx = b[0] - a[0], (b[1] - a[1]) * east
    along = dy * dy + dx * dx
    t = max(0.0, min(1.0, ((p[0] - a[0]) * dy + (p[1] - a[1]) * east * dx) / along)) if along else 0.0
    return math.hypot(p[0] - a[0] - t * dy, (p[1] - a[1]) * east - t * dx) * 1.11195, t


def simplify(line, tolerance=2.0):
    """Leave out points that lie within two metres of the line without them."""
    keep, todo = {0, len(line) - 1}, [(0, len(line) - 1)]
    while todo:
        a, b = todo.pop()
        worst, at = max(((beside(line[i], line[a], line[b])[0], i) for i in range(a + 1, b)), default=(0, 0))
        if worst > tolerance:
            keep.add(at)
            todo += [(a, at), (at, b)]
    return [line[i] for i in sorted(keep)]


def surroundings(stops):
    """The cells within NEAR_M of a stop."""
    near = set()
    north, east = NEAR_M / 111_195, NEAR_M / 83_000
    for lat, lon, _ in stops:
        for y in range(int((lat - north) / CELL), int((lat + north) / CELL) + 1):
            for x in range(int((lon - east) / CELL), int((lon + east) / CELL) + 1):
                near.add(y << 20 | x)
    return near


def groups(count, ends):
    """For each point, one point that stands for everything connected to it."""
    root = array("i", range(count))

    def top(i):
        while root[i] != i:
            root[i] = root[root[i]]
            i = root[i]
        return i

    for a, b in zip(ends[::2], ends[1::2]):
        root[top(a)] = top(b)
    return array("i", (top(i) for i in range(count)))


def trace(lat, lon, ends, high):
    """Turn stretches between neighbours into pieces between junctions, without small groups on their own."""
    count = len(lat)
    group, size = groups(count, ends), defaultdict(float)
    spot = lambda i: (lat[i], lon[i])
    for a, b in zip(ends[::2], ends[1::2]):
        size[group[a]] += gap(spot(a), spot(b))
    around = [None] * count
    for a, b in zip(ends[::2], ends[1::2]):
        if size[group[a]] < LONE_M:
            continue
        for p, q in (a, b), (b, a):
            if around[p] is None:
                around[p] = (q,)
            elif q not in around[p]:
                around[p] += (q,)
    junction = {i for i in range(count) if around[i] and len(around[i]) != 2}
    ringed = bytearray(count)
    raw = []

    def follow(a, b):
        chain = [a, b]
        while chain[-1] not in junction:
            ringed[chain[-1]] = 1
            p, q = around[chain[-1]]
            chain.append(q if p == chain[-2] else p)
        return chain

    for a in sorted(junction):
        for b in around[a]:
            chain = follow(a, b)
            # Each piece is found from both of its ends.
            if (chain[0], chain[1]) <= (chain[-1], chain[-2]):
                raw.append(chain)
    for i in range(count):  # rings without any junction
        if around[i] and i not in junction and not ringed[i]:
            junction.add(i)
            raw.append(follow(i, around[i][0]))

    out = Streets()
    number = {i: n for n, i in enumerate(sorted(junction))}
    for i in number:
        out.lat.append(lat[i])
        out.lon.append(lon[i])
    for chain in raw:
        line = simplify([spot(i) for i in chain])[1:-1]
        up = any(high[a] and high[b] for a, b in zip(chain, chain[1:]))
        out.pieces.append((number[chain[0]], number[chain[-1]], array("i", (v for p in line for v in p)), up))
    out.sort()
    big = sorted((round(s / 1000) for s in size.values() if s >= LONE_M), reverse=True)
    small = [s for s in size.values() if s < LONE_M]
    return out, big, (len(small), round(sum(small) / 1000))


# ------------------------------------------------------------ walking times between stops

class Finder:
    """Shortest ways on foot between stops."""

    def __init__(self, streets):
        self.streets = streets
        self.size = array("f", (length(streets.line(p)) for p in streets.pieces))
        self.around = [[] for _ in streets.lat]
        self.cells = defaultdict(list)
        side = CELL / UNIT
        for i, piece in enumerate(streets.pieces):
            a, b, _, _ = piece
            self.around[a].append((b, self.size[i]))
            self.around[b].append((a, self.size[i]))
            line = streets.line(piece)
            touched = set()
            for p, q in zip(line, line[1:]):
                for y in range(int(min(p[0], q[0]) / side), int(max(p[0], q[0]) / side) + 1):
                    for x in range(int(min(p[1], q[1]) / side), int(max(p[1], q[1]) / side) + 1):
                        touched.add((y, x))
            for c in touched:
                self.cells[c].append(i)

    def doors(self, lat, lon):
        """(piece, metres along it, metres beside it) of every street within SNAP_M, nearest first."""
        p, side, out = (lat / UNIT, lon / UNIT), CELL / UNIT, []
        cy, cx = int(p[0] / side), int(p[1] / side)
        # Cells are narrower from west to east.
        for i in {i for y in (-1, 0, 1) for x in (-2, -1, 0, 1, 2) for i in self.cells.get((cy + y, cx + x), ())}:
            line, before, best = self.streets.line(self.streets.pieces[i]), 0.0, None
            for a, b in zip(line, line[1:]):
                off, t = beside(p, a, b)
                step = gap(a, b)
                if off <= SNAP_M and (best is None or off < best[2]):
                    best = i, before + t * step, off
                before += step
            if best:
                out.append(best)
        return sorted(out, key=lambda d: d[2])

    def snap(self, lat, lon):
        """The first of the doors, or None."""
        return next(iter(self.doors(lat, lon)), None)

    def ways(self, start, targets, limit=LINK_M):
        """Metres from one snapped place to others, {number: metres}, up to a limit."""
        piece, along, off = start
        a, b, _, _ = self.streets.pieces[piece]
        found, wanted = {}, defaultdict(list)
        for key, (other, there, beside_it) in targets.items():
            if other == piece:
                found[key] = off + abs(along - there) + beside_it
            c, d, _, _ = self.streets.pieces[other]
            wanted[c].append((key, there + beside_it))
            wanted[d].append((key, self.size[other] - there + beside_it))
        queue, done = [(off + along, a), (off + self.size[piece] - along, b)], set()
        heapq.heapify(queue)
        left = len(wanted)
        while queue and left:
            far, at = heapq.heappop(queue)
            if far > limit:
                break
            if at in done:
                continue
            done.add(at)
            if at in wanted:
                left -= 1
                for key, rest in wanted[at]:
                    if far + rest < found.get(key, math.inf):
                        found[key] = far + rest
            for to, step in self.around[at]:
                if to not in done:
                    heapq.heappush(queue, (far + step, to))
        return {k: m for k, m in found.items() if m <= limit}


def meet(p, q, a, b):
    """Whether the line from p to q crosses the one from a to b."""
    side = lambda u, v, w: (v[0] - u[0]) * (w[1] - u[1]) > (v[1] - u[1]) * (w[0] - u[0])
    return side(p, q, a) != side(p, q, b) and side(a, b, p) != side(a, b, q)


def join(stops, finder, walls):
    """Joins each bus stop to the streets beside it that are far from each other on the map, such as a path and
    the road next to it, and to its own side of a highway if the nearest street is on the other one. Returns
    how many stops that were, of both kinds. The finder is of no use after this."""
    streets, side = finder.streets, 100

    def boxes(p, q, more=0):
        return ((y, x) for y in range(int((min(p[0], q[0]) - more) // side), int((max(p[0], q[0]) + more) // side) + 1)
                for x in range(int((min(p[1], q[1]) - more) // side), int((max(p[1], q[1]) + more) // side) + 1))

    wall = defaultdict(list)
    for i in range(0, len(walls), 5):
        a, b = (walls[i], walls[i + 1]), (walls[i + 2], walls[i + 3])
        for c in boxes(a, b):
            wall[c].append((a, b, walls[i + 4]))

    def place(door):
        """Where a door is."""
        line, left = streets.line(streets.pieces[door[0]]), door[1]
        for i, (a, b) in enumerate(zip(line, line[1:])):
            step = gap(a, b)
            if left <= step or i == len(line) - 2:
                t = min(1.0, left / step) if step else 0.0
                return a[0] + t * (b[0] - a[0]), a[1] + t * (b[1] - a[1])
            left -= step

    def free(p, door):
        """Whether nothing is in the way to a door. A divided road may be the street itself, which simplify has
        moved a little. A side street can end in the middle of a highway, and that is too far."""
        if door[2] < 1:
            return True
        q = place(door)
        toward = lambda metres: tuple(a + max(0.0, 1 + metres / door[2]) * (b - a) for a, b in zip(p, q))
        ends = {1: toward(-4), 2: toward(1.5)}
        return not any(meet(p, ends[kind], a, b) for c in boxes(p, ends[2]) for a, b, kind in wall.get(c, ()))

    chosen, nearest, joined, turned = {}, {}, 0, 0
    for i, (lat, lon, mode) in enumerate(stops):
        doors = finder.doors(lat, lon)
        if not doors:
            continue
        nearest[i], p = doors[0], (lat / UNIT, lon / UNIT)
        first = next((d for d in doors if free(p, d)), None) if mode == BUS else None
        if first is None:  # between two highways, or a station with ways that the map may not show
            continue
        own = [first]
        for d in doors:
            if d[2] <= JOIN_M and d is not first and not streets.pieces[d[0]][3] and free(p, d) \
                    and not any(finder.ways(c, {0: d}, ROUND_M) for c in own):
                own.append(d)
        if len(own) > 1 or first is not doors[0]:
            chosen[i] = own
            joined += len(own) > 1
            turned += len(own) == 1

    # A connection leads to the stop that it was made for. Others that it comes close to get one of their own.
    beams, fresh = defaultdict(list), list(chosen)
    while fresh:
        for i in fresh:
            p = stops[i][0] / UNIT, stops[i][1] / UNIT
            for d in chosen[i]:
                q = place(d)
                for c in boxes(p, q):
                    beams[c].append((p, q))
        fresh = []
        for i, d in nearest.items():
            p = stops[i][0] / UNIT, stops[i][1] / UNIT
            if i not in chosen and any(beside(p, a, b)[0] < d[2] for c in boxes(p, p, d[2] * 1.5) for a, b in beams.get(c, ())):
                chosen[i] = [d]
                fresh.append(i)

    cuts = defaultdict(list)  # {piece: [(metres along it, junction)]}
    for i, own in chosen.items():
        stop = len(streets.lat)
        streets.lat.append(round(stops[i][0] / UNIT))
        streets.lon.append(round(stops[i][1] / UNIT))
        for d in own:
            y, x = place(d)
            cuts[d[0]].append((d[1], len(streets.lat)))
            streets.pieces.append((stop, len(streets.lat), array("i"), False))
            streets.lat.append(round(y))
            streets.lon.append(round(x))
    for i, marks in cuts.items():
        a, b, _, high = streets.pieces[i]
        line, marks = streets.line(streets.pieces[i]), sorted(marks)
        parts, part, first, done = [], [], a, 0.0
        for p, q in zip(line, line[1:]):
            step = gap(p, q)
            while marks and (marks[0][0] <= done + step or q is line[-1]):
                _, here = marks.pop(0)
                parts.append((first, here, array("i", part), high))
                first, part = here, []
            done += step
            if q is not line[-1]:
                part += q
        parts.append((first, b, array("i", part), high))
        streets.pieces[i] = parts[0]
        streets.pieces += parts[1:]
    streets.sort()
    return joined, turned


def links(stops, finder):
    """Walking links (stop, other stop, seconds) between stops that are close together."""
    cell = INTERCHANGE_LIMIT_M / 80_000
    grid = defaultdict(list)
    for i, s in enumerate(stops):
        grid[int(s[0] / cell), int(s[1] / cell)].append(i)
    snapped = [finder.snap(s[0], s[1]) for s in stops]
    out, lost = [], []
    for i, s in enumerate(stops):
        cy, cx = int(s[0] / cell), int(s[1] / cell)
        pairs, targets = {}, {}
        for j in (j for y in (-1, 0, 1) for x in (-1, 0, 1) for j in grid.get((cy + y, cx + x), ())):
            other, straight = stops[j], metres(s, stops[j])
            if i == j or straight > (WALK_LIMIT_M if BUS in (s[2], other[2]) else INTERCHANGE_LIMIT_M):
                continue
            # Stations are often joined below the ground, which the streets do not show.
            below = BUS not in (s[2], other[2]) and FERRY not in (s[2], other[2])
            if below or straight < 30 or not snapped[i] or not snapped[j]:
                pairs[j] = straight * WALK_DETOUR
            else:
                targets[j] = snapped[j]
        if targets:
            found = finder.ways(snapped[i], targets)
            pairs.update(found)
            lost += [(i, j) for j in targets if j not in found]
        out += [(i, j, round(m / WALK_SPEED)) for j, m in sorted(pairs.items())]
    return out, lost, sum(s is None for s in snapped)


# ------------------------------------------------------------ the file for the app

def write(streets, path):
    """Little-endian header, then numbers of 7 bits per byte: junctions, and pieces with the points between."""
    out = bytearray()

    def put(v):
        while v > 127:
            out.append(v & 127 | 128)
            v >>= 7
        out.append(v)

    def step(v):  # small numbers for small steps in either direction
        put(v * 2 if v >= 0 else -v * 2 - 1)

    y = x = 0
    for lat, lon in zip(streets.lat, streets.lon):
        step(lat - y)
        step(lon - x)
        y, x = lat, lon
    last = points = 0
    for a, b, between, _ in streets.pieces:
        put(a - last)
        step(b - a)
        put(len(between) // 2)
        points += len(between) // 2
        y, x, last = streets.lat[a], streets.lon[a], a
        for lat, lon in zip(between[::2], between[1::2]):
            step(lat - y)
            step(lon - x)
            y, x = lat, lon
    today = date.today()
    head = struct.pack("<4sIIIII", MAGIC, VERSION, today.year * 10000 + today.month * 100 + today.day,
                       len(streets.lat), len(streets.pieces), points)
    path.write_bytes(head + bytes(out))


def load(report):
    before, after, stops = open_network(NETWORK)
    path = download()
    ways, walls = read_map(path, surroundings(stops))
    streets, big, small = trace(*ways)
    del ways
    # Stop rather than replace good streets with broken ones.
    if len(streets.pieces) < 200_000 or big[0] < 5_000:
        raise ValueError(f"only {len(streets.pieces)} pieces of street, the largest group has {big[:1]} km")
    joined, turned = join(stops, Finder(streets), walls)
    write(streets, OUT)
    report(f"Streets: {len(streets.lat)} junctions, {len(streets.pieces)} pieces, "
           f"groups of {big[:8]} km, {small[0]} small ones with {small[1]} km left out, "
           f"{joined} stops joined to more than one street, {turned} to their own side of a highway, {OUT.stat().st_size / 1e6:.1f} MB")
    found, lost, off = links(stops, Finder(streets))
    save_links(NETWORK, before, after, len(stops), found)
    report(f"Walks between stops: {len(found)}, {len(lost)} without a short way on foot, {off} stops are not near a street")


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    load(print)
