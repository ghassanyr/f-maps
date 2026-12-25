"""The way that metro and Marmaray tracks run between stations, from OpenStreetMap.

A shape belongs to two neighbouring stops and is stored once, however many trips use it. Where there
is no shape, the app draws a straight line."""
import re

from model import METRO, RAIL, metres
from places import ask

QUERY = 'relation["route"~"^(subway|train|light_rail)$"]["ref"~"^(M[0-9]+[AB]?|B1)$"](area.a);out body geom;'
REFS = {"Marmaray": "B1"}  # where the map uses another name than the operator

STATION_LIMIT_M = 250  # a station's position may be its entrance, some way from the track
DETOUR_LIMIT = 1.6  # a longer way than this between two stations means that the map is wrong
SIMPLIFY_M = 5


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
    return [at(start)] + [p for i, p in enumerate(track) if start < i < end] + [at(end)]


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


def load(network, report):
    mapped = {}
    for relation in ask(QUERY):
        mapped.setdefault(relation["tags"]["ref"], []).extend(tracks_of(relation))
    shapes, hops = {}, 0
    for line in network.lines:
        if line.mode not in (METRO, RAIL):
            continue
        ref = re.sub(r"\s", "", REFS.get(line.name, line.name))
        missing = []
        for a, b in sorted({hop for p in line.patterns for hop in zip(p.stops, p.stops[1:])}):
            hops += 1
            found = shape(mapped.get(ref, ()), network.position(a), network.position(b))
            if found:
                shapes[a, b] = found
            else:
                missing.append(f"{network.stops[a].name} - {network.stops[b].name}")
        if missing:
            report(f"!! {line.name}: no track on the map, drawn straight: {', '.join(missing)}")
    if not shapes:
        raise ValueError("no tracks found")
    network.shapes = shapes
    report(f"Rail tracks: {len(shapes)} of {hops} rides between stations, {sum(map(len, shapes.values()))} points")
