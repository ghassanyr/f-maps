"""The way that vehicles run between stops: rail and metrobüs from OpenStreetMap, other buses from IETT.

A shape belongs to two neighbouring stops and is stored once, however many trips use it. Where there
is no shape, the app draws a straight line."""
import json
import math
from collections import defaultdict
from itertools import accumulate

from bus import resources
from model import BUS, METRO, RAIL, metres
from places import ask
from web import fetch

METROBUS = "34 34A 34AS 34B 34BZ 34C 34G 34Z".split()
QUERY = ('(relation["route"~"^(subway|train|light_rail)$"]["ref"~"^(M[0-9]+[AB]?|B1)$"](area.a);'
         f'relation["route"="bus"]["ref"~"^({"|".join(METROBUS)})$"](area.a););out body geom;')
# Whose tracks a line uses, if not its own. The metrobüs lines all run on one busway, and not each is mapped.
SHARED = {"Marmaray": "B1", **dict.fromkeys(METROBUS, "metrobüs")}

STATION_LIMIT_M = 250  # a station's position may be its entrance, some way from the track
DETOUR_LIMIT = 2.5  # a longer way than this means that the map is wrong; the metrobüs loop at Avcılar comes close
SIMPLIFY_M = 5

STOP_LIMIT_M = 120  # between a bus stop and IETT's line; the usual distance is 6 m
SKIP_M = 150  # what it costs to leave out a stop, against the metres that the others are off the line
WRONG_SIDE_M = 15  # what it costs to put a stop on the left: buses keep right, and so do their stops
CELL_M = 120


def nearest(track, p):
    """The place on a track closest to p: (metres away, place), where place 3.5 is halfway from point 3 to 4."""
    best = (float("inf"), 0.0)
    for i, (a, b) in enumerate(zip(track, track[1:])):
        length = metres(a, b)
        # The sides of the triangle a, b, p tell how far along a-b the foot of p is.
        t = length and (metres(a, p) ** 2 - metres(b, p) ** 2 + length ** 2) / (2 * length ** 2)
        t = min(1.0, max(0.0, t))
        best = min(best, (metres(between(a, b, t), p), i + t))
    return best


def between(a, b, t):
    return a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t


def cut(track, start, end):
    """The part of a track from one place to a later one."""
    at = lambda place: between(track[int(place)], track[min(int(place) + 1, len(track) - 1)], place % 1)
    return [at(start)] + track[int(start) + 1:math.ceil(end)] + [at(end)]


def simplify(points, tolerance=SIMPLIFY_M):
    """Leave out points that are no further than the tolerance from the line without them."""
    if len(points) < 3:
        return points
    away, at = max((nearest([points[0], points[-1]], p)[0], i) for i, p in enumerate(points[1:-1], 1))
    if away <= tolerance:
        return [points[0], points[-1]]
    return simplify(points[:at + 1], tolerance)[:-1] + simplify(points[at:], tolerance)


def length(points):
    return sum(metres(a, b) for a, b in zip(points, points[1:]))


def join(ways):
    """Join pieces of track that follow each other. A gap in the map starts a new track."""
    tracks = []
    for way in ways:
        last = tracks[-1] if tracks else None
        if last and last[-1] not in (way[0], way[-1]) and last[0] in (way[0], way[-1]):
            last.reverse()  # the first piece was drawn the other way round
        if last and last[-1] == way[-1]:
            way = way[::-1]
        if last and last[-1] == way[0]:
            last += way[1:]
        else:
            tracks.append(list(way))
    return tracks


def tracks_of(relation):
    """The tracks of one mapped direction of a line, each in the direction of travel."""
    members = relation["members"]
    tracks = join([[(g["lat"], g["lon"]) for g in m["geometry"]]
                   for m in members if m["type"] == "way" and m["role"] == ""])
    stops = [(m["lat"], m["lon"]) for m in members if m["type"] == "node" and "stop" in m["role"]]
    for track in tracks:
        places = [place for away, place in (nearest(track, s) for s in stops) if away < 50]
        if sum(b > a for a, b in zip(places, places[1:])) < sum(b < a for a, b in zip(places, places[1:])):
            track.reverse()
    return tracks


def shape(tracks, a, b):
    """The way from a to b along the track that passes closest to both, or None."""
    # The track of the other direction, a few metres away, is used only where the right one is badly mapped.
    for options in tracks, [track[::-1] for track in tracks]:
        found = []
        for track in options:
            (from_a, start), (from_b, end) = nearest(track, a), nearest(track, b)
            if start < end and max(from_a, from_b) <= STATION_LIMIT_M:
                way = cut(track, start, end)
                if length(way) <= DETOUR_LIMIT * metres(a, b) + STATION_LIMIT_M:
                    found.append((from_a + from_b, way))
        if found:
            return simplify(min(found)[1])
    return None


def tracks(network, report):
    """Metro, Marmaray and metrobüs."""
    mapped = {}
    for relation in ask(QUERY):
        ref = relation["tags"]["ref"]
        mapped.setdefault(SHARED.get(ref, ref), []).extend(tracks_of(relation))
    shapes, wanted = {}, set()
    for line in network.lines:
        if line.mode not in (METRO, RAIL) and line.name not in METROBUS:
            continue
        ways = mapped.get(SHARED.get(line.name, line.name), ())
        missing = []
        for a, b in sorted(hops(line)):
            wanted.add((a, b))
            found = shape(ways, network.position(a), network.position(b))
            if found:
                shapes[a, b] = found
            else:
                missing.append(f"{network.stops[a].name} - {network.stops[b].name}")
        if missing:
            report(f"!! {line.name}: no track on the map: {', '.join(missing)}")
    if not shapes:
        raise ValueError("no tracks found")
    network.shapes.update(shapes)
    report(f"Tracks: {len(shapes)} of {len(wanted)} rides between stations, {sum(map(len, shapes.values()))} points")


def hops(line):
    return {hop for p in line.patterns for hop in zip(p.stops, p.stops[1:])}


def flat(p):
    """A point in metres east and north; exact enough for distances of a few hundred metres."""
    return p[1] * 111_195 * math.cos(math.radians(41.05)), p[0] * 111_195


def places_of(track, stops):
    """Where along a track each stop of a trip is, as for nearest(), or None if it is not on the track.

    The stops must follow each other along the track. That tells apart the two times that a bus passes
    the same spot, which the distance alone cannot. All points are flat."""
    near = defaultdict(list)  # the pieces of track around each cell of a grid
    for i, ((ax, ay), (bx, by)) in enumerate(zip(track, track[1:])):
        for x in range(cell(min(ax, bx) - STOP_LIMIT_M), cell(max(ax, bx) + STOP_LIMIT_M) + 1):
            for y in range(cell(min(ay, by) - STOP_LIMIT_M), cell(max(ay, by) + STOP_LIMIT_M) + 1):
                near[x, y].append(i)
    # The best ways to place the stops so far, as (cost, place of the last one, all of them).
    # One that ends further along is kept only if it costs less.
    best = [(0.0, -1.0, None)]
    for k, stop in enumerate(stops):
        options = [(cost + SKIP_M, last, chain) for cost, last, chain in best]
        for place, cost in passes(track, near.get((cell(stop[0]), cell(stop[1])), ()), stop):
            before = min((b for b in best if b[1] < place), default=None, key=lambda b: b[0])
            if before:
                options.append((before[0] + cost, place, (before[2], k, place)))
        best = []
        for option in sorted(options, key=lambda o: o[:2]):
            if not best or option[1] < best[-1][1]:
                best.append(option)
    out, chain = [None] * len(stops), best[0][2]
    while chain:
        chain, k, out[k] = chain
    return out


def cell(x):
    return int(x // CELL_M)


def passes(track, pieces, stop):
    """Each time that a track comes closest to a stop, as (place, cost)."""
    found = []
    for i in pieces:
        (ax, ay), (bx, by) = track[i], track[i + 1]
        dx, dy, px, py = bx - ax, by - ay, stop[0] - ax, stop[1] - ay
        t = min(1.0, max(0.0, (px * dx + py * dy) / ((dx * dx + dy * dy) or 1)))
        found.append((i, t, math.hypot(px - t * dx, py - t * dy), dx * py - dy * px > 0))
    for j, (i, t, away, left) in enumerate(found):
        closer_before = j and found[j - 1][0] == i - 1 and found[j - 1][2] < away
        closer_after = j + 1 < len(found) and found[j + 1][0] == i + 1 and found[j + 1][2] <= away
        if away <= STOP_LIMIT_M and not closer_before and not closer_after:
            yield i + t, away + (WRONG_SIDE_M if left and away > 3 else 0)


def roads(network, report):
    """All buses, from the lines that IETT draws for each of its route codes. Run this after tracks():
    IETT draws the metrobüs carelessly, so that only fills the gaps there."""
    url = resources("iett-hat-guzergahlari")["İETT Hat Güzergahları Verisi", "GeoJSON"]
    drawn = {f["properties"]["GUZERGAH_KODU"].strip(): [(lat, lon) for lon, lat, *_ in f["geometry"]["coordinates"]]
             for f in json.loads(fetch(url, timeout=300))["features"]}
    position = [flat(network.position(i)) for i in range(len(network.stops))]
    ways, wanted = defaultdict(list), set()
    for line in network.lines:
        if line.mode != BUS:
            continue
        wanted |= hops(line)
        for p in line.patterns:
            track = drawn.get(p.code)
            if not track:
                continue
            points = [flat(q) for q in track]
            along = [0.0, *accumulate(math.dist(a, b) for a, b in zip(points, points[1:]))]
            at = lambda place: between((along[int(place)],) * 2, (along[min(int(place) + 1, len(along) - 1)],) * 2, place % 1)[0]
            places = places_of(points, [position[s] for s in p.stops])
            for a, b, start, end in zip(p.stops, p.stops[1:], places, places[1:]):
                if start is None or end is None:
                    continue
                metres_long = at(end) - at(start)
                if line.name in METROBUS and metres_long > DETOUR_LIMIT * math.dist(position[a], position[b]) + STATION_LIMIT_M:
                    continue
                ways[a, b].append((metres_long, len(p.trips), p.code, start, end))
    if not ways:
        raise ValueError("no roads found")
    added = 0
    for hop, found in ways.items():
        if hop in network.shapes:
            continue
        # A few lines take another road between the same stops. The middle trip, by length, is on the usual one.
        found.sort()
        half = sum(way[1] for way in found) / 2
        usual = next(way for way, trips in zip(found, accumulate(way[1] for way in found)) if trips >= half)
        network.shapes[hop] = simplify(cut(drawn[usual[2]], *usual[3:]))
        added += 1
    missing = wanted - network.shapes.keys()
    report(f"Bus roads: {added} of {len(wanted)} rides between stops, {len(missing)} drawn straight")
