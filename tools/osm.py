"""Station positions from OpenStreetMap, for lines whose operator does not publish them."""
import difflib
import json
import re
import urllib.parse

from web import fetch

QUERY = ('[out:json][timeout:60];area["ISO3166-2"="TR-34"]->.a;'
         '(relation["route"~"subway|train|light_rail"]["ref"~"^(M11|M12|B1)$"](area.a););out body;node(r);out;')


def plain(text):
    """Lower case without Turkish letters, so that spellings can be compared."""
    text = text.replace("İ", "i").replace("I", "i").lower()
    return text.translate(str.maketrans("ığüşöçâî", "igusocai"))


def squash(text):
    return re.sub(r"[^a-z0-9]", "", plain(text))


def routes(ref):
    """Every mapped direction of a line, as a list of (name, lat, lon) in travel order."""
    data = json.loads(fetch("https://overpass-api.de/api/interpreter",
                            urllib.parse.urlencode({"data": QUERY}).encode(),
                            {"Content-Type": "application/x-www-form-urlencoded",
                             "User-Agent": "istanbul-transit-builder/1.0"}, timeout=90))
    nodes = {e["id"]: e for e in data["elements"] if e["type"] == "node"}
    out = []
    for r in data["elements"]:
        if r["type"] == "relation" and r["tags"].get("ref") == ref:
            stops = []
            for m in r["members"]:
                n = nodes.get(m["ref"]) if m["type"] == "node" and "stop" in m["role"] else None
                name = n and n.get("tags", {}).get("name")
                if name and (not stops or stops[-1][0] != name):
                    stops.append((name, n["lat"], n["lon"]))
            out.append(stops)
    return sorted(out, key=len, reverse=True)


def stations(ref):
    return {squash(name): (lat, lon) for route in routes(ref) for name, lat, lon in route}


def find(mapped, name):
    """Position of a station by name, allowing one name to contain the other."""
    key = squash(name)
    hits = [p for k, p in mapped.items() if k == key] or [p for k, p in mapped.items() if key in k or k in key]
    hits = hits or [mapped[k] for k in difflib.get_close_matches(key, mapped, 1, 0.85)]  # spelling slips
    if not hits:
        raise ValueError(f"{name} is not on the map; known: {sorted(mapped)}")
    return hits[0]
