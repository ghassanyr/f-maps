"""Builds the list of places for the search box, from OpenStreetMap:  python tools/places.py

Streets, neighbourhoods, hospitals, shops and so on, each with its district. tools/build.py runs this too."""
import json
import re
import struct
import sys
import urllib.parse
from collections import Counter, defaultdict
from datetime import date
from pathlib import Path

from model import metres
from osm import plain
from web import fetch

OUT = Path(__file__).parent.parent / "app/src/main/assets/places.bin"
MAGIC, VERSION = b"FPLC", 1
SOUTH, WEST, NORTH, EAST = 40.7, 27.9, 41.7, 30.0  # positions are stored as steps within this box
AREA = 'area["ISO3166-2"="TR-34"]->.a;'
# Other names that people know a place by: "Bahariye Caddesi", "Blue Mosque".
OTHER_NAMES = ("alt_name", "loc_name", "official_name", "name:tr", "name:en")
KEYS = "amenity shop tourism historic leisure office healthcare building natural place aeroway".split()

# What a place is called in the app, most useful first: the order also ranks search results.
# The first rule that fits wins. A rule is (label, key, values), where None means any value.
RULES = [
    ("Airport", "aeroway", "aerodrome terminal"),
    ("Area", "place", "city town suburb quarter neighbourhood village hamlet island district borough locality square"),
    ("Sight", "tourism", "attraction museum gallery viewpoint zoo theme_park aquarium"),
    ("Hospital", "amenity", "hospital"),
    ("Hospital", "healthcare", "hospital"),
    ("University", "amenity", "university college"),
    ("Shopping centre", "shop", "mall department_store"),
    ("Sight", "historic", None),
    ("Stadium", "leisure", "stadium"),
    ("Park", "leisure", "park garden nature_reserve"),
    ("Street", "highway", None),
    ("Office", "amenity", "townhall courthouse police post_office embassy library community_centre fire_station"),
    ("Theatre or cinema", "amenity", "theatre cinema arts_centre"),
    ("Market", "amenity", "marketplace"),
    ("School", "amenity", "school kindergarten"),
    ("Place of worship", "amenity", "place_of_worship"),
    ("Hotel", "tourism", None),
    ("Health", "amenity", "clinic doctors dentist pharmacy veterinary"),
    ("Health", "healthcare", None),
    ("Food and drink", "amenity", "restaurant cafe fast_food bar pub food_court ice_cream"),
    ("Bank", "amenity", "bank atm bureau_de_change"),
    ("Sport", "leisure", None),
    ("Shop", "shop", None),
    ("Office", "office", None),
    ("Place", "amenity", None),
    ("Place", "aeroway", None),
    ("Area", "place", None),
    ("Nature", "natural", None),
    ("Building", "building", None),
]
LABELS = list(dict.fromkeys(label for label, _, _ in RULES))


def ask(query):
    """Run an Overpass query."""
    body = fetch("https://overpass-api.de/api/interpreter",
                 urllib.parse.urlencode({"data": "[out:json][timeout:240];" + AREA + query}).encode(),
                 {"Content-Type": "application/x-www-form-urlencoded",
                  "User-Agent": "istanbul-transit-builder/1.0"}, timeout=300, accept=complete)
    return json.loads(body)["elements"]


def complete(body):
    """Overpass reports a timeout inside a normal reply, which must not end up in the cache."""
    return b'"remark"' not in body[-2000:]


def label_of(tags):
    for label, key, values in RULES:
        if key in tags and (values is None or tags[key] in values.split()):
            return label
    return None


def districts():
    """name -> outline, as a list of line segments ((lat, lon), (lat, lon))."""
    out = {}
    for r in ask('rel["admin_level"="6"]["boundary"="administrative"](area.a);out geom;'):
        lines = [[(p["lat"], p["lon"]) for p in m["geometry"]] for m in r["members"] if m["type"] == "way"]
        out[r["tags"]["name"]] = [pair for line in lines for pair in zip(line, line[1:])]
    return out


class Finder:
    """Which district a point is in. Answers are kept per cell of about 100 m, which is close enough."""

    def __init__(self, outlines):
        self.outlines, self.known = outlines, {}
        self.boxes = {n: (min(a[0] for a, _ in s), max(a[0] for a, _ in s), min(a[1] for a, _ in s), max(a[1] for a, _ in s))
                      for n, s in outlines.items()}

    def __call__(self, lat, lon):
        key = round(lat, 3), round(lon, 3)
        if key not in self.known:
            self.known[key] = self.look(lat, lon)
        return self.known[key]

    def look(self, lat, lon):
        for name, (s, n, w, e) in self.boxes.items():
            if s <= lat <= n and w <= lon <= e:
                crossings = sum((a[0] > lat) != (b[0] > lat) and
                                lon < a[1] + (lat - a[0]) * (b[1] - a[1]) / (b[0] - a[0]) for a, b in self.outlines[name])
                if crossings % 2:
                    return name
        return ""


def collect():
    """Distinct places as (name, label, district, lat, lon)."""
    wanted = "".join(f'nwr["name"]["{k}"](area.a);' for k in KEYS)
    elements = ask(f'({wanted}way["name"]["highway"](area.a););out tags center;')
    find = Finder(districts())
    streets, others = defaultdict(list), defaultdict(list)
    for e in elements:
        tags, spot = e["tags"], e.get("center") or e
        label, lat, lon = label_of(tags), spot["lat"], spot["lon"]
        if not label or not (SOUTH < lat < NORTH and WEST < lon < EAST):
            continue
        names = [tags["name"]] + [n for k in OTHER_NAMES for n in tags.get(k, "").split(";")]
        names = {plain(n): re.sub(r"\s+", " ", n).strip() for n in reversed(names)}  # the main spelling wins
        for key, name in names.items():
            if 2 <= len(key) <= 80:
                # A street is mapped in many pieces; a shop chain has many branches.
                (streets if label == "Street" else others)[name, label, find(lat, lon)].append((lat, lon))
    out = []
    for key, spots in streets.items():
        middle = sum(p[0] for p in spots) / len(spots), sum(p[1] for p in spots) / len(spots)
        out.append((*key, *min(spots, key=lambda p: metres(p, middle))))
    for key, spots in others.items():
        kept = []
        for p in spots:
            if all(metres(p, q) > 200 for q in kept):
                kept.append(p)
        out += [(*key, *p) for p in kept]
    return sorted(out, key=lambda p: (plain(p[0]), p))


def write(places, path):
    """Little-endian file: header, labels, districts, names, then one array for each property."""
    areas = sorted({p[2] for p in places})
    if len(areas) > 255:
        raise ValueError(f"{len(areas)} districts")
    today = date.today()
    out = bytearray(MAGIC + struct.pack("<III", VERSION, today.year * 10000 + today.month * 100 + today.day, len(places)))
    for block in ("\n".join(LABELS), "\n".join(areas), "\n".join(p[0] for p in places)):
        out += struct.pack("<I", len(block.encode())) + block.encode()
    n = len(places)
    out += bytes(LABELS.index(p[1]) for p in places) + bytes(areas.index(p[2]) for p in places)
    out += struct.pack(f"<{n}H", *(round((p[3] - SOUTH) / (NORTH - SOUTH) * 65535) for p in places))
    out += struct.pack(f"<{n}H", *(round((p[4] - WEST) / (EAST - WEST) * 65535) for p in places))
    path.write_bytes(bytes(out))


def load(report):
    places = collect()
    nowhere = sum(not p[2] for p in places)
    # Stop rather than replace a good list with a broken one.
    known = {p[2] for p in places} - {""}
    if len(places) < 80_000 or nowhere > len(places) / 50 or len(known) < 39:
        raise ValueError(f"only {len(places)} places, {nowhere} without a district")
    write(places, OUT)
    report(f"Places: {len(places)} in {len(known)} districts, {nowhere} without one, "
           f"{OUT.stat().st_size / 1e6:.1f} MB, {dict(Counter(p[1] for p in places).most_common())}")


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    load(print)
