"""IETT buses, from IBB's open data feed."""
import csv
import io
import json
import re
import zipfile
from collections import defaultdict

from model import BUS, SATURDAY, SUNDAY, WEEKDAYS, Line, Pattern, metres
from web import fetch, fetch_json

CATALOGUE = "https://data.ibb.gov.tr/api/3/action/package_show?id="
STOP_SERVICE = "https://api.ibb.gov.tr/iett/UlasimAnaVeri/HatDurakGuzergah.asmx"
DAYS = {"0": WEEKDAYS, "6": SATURDAY, "7": SUNDAY}

# Line names and route codes were UTF-8, read as Windows-1254 and saved again. This undoes it byte by byte.
_BYTES = {}
for _b in range(256):
    try:
        _BYTES[bytes([_b]).decode("cp1254")] = _b
    except UnicodeDecodeError:
        _BYTES[chr(_b)] = _b


def repair(text):
    try:
        return bytes(_BYTES[c] for c in text).decode()
    except (KeyError, UnicodeDecodeError):
        return text


def resources(package):
    """Newest download address for each (name, format) in an open data package."""
    out = {}
    for r in sorted(fetch_json(CATALOGUE + package)["result"]["resources"], key=lambda r: r["last_modified"] or ""):
        out[r["name"], r["format"]] = r["url"]
    return out


def table(body, delimiter, encoding="utf-8-sig"):
    return list(csv.DictReader(io.StringIO(body.decode(encoding)), delimiter=delimiter))


def in_istanbul(lat, lon):
    return 40.7 < lat < 41.7 and 27.9 < lon < 30.0


def coordinate(text):
    """410.191.700.005.564 -> 41.0191700005564, or None if the value is beyond repair."""
    digits = text.replace(".", "")
    return float(digits[:2] + "." + digits[2:]) if re.fullmatch(r"\d{6,}", digits) else None


def official_stops():
    """IETT's own stop list: code -> (lat, lon)."""
    envelope = ('<?xml version="1.0" encoding="utf-8"?><soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/">'
                '<soap:Body><GetDurak_json xmlns="http://tempuri.org/"><DurakKodu></DurakKodu></GetDurak_json></soap:Body></soap:Envelope>')
    body = fetch(STOP_SERVICE, envelope.encode(), {"Content-Type": "text/xml; charset=utf-8",
                                                   "SOAPAction": '"http://tempuri.org/GetDurak_json"'}, timeout=120).decode()
    out = {}
    for s in json.loads(re.search(r"_jsonResult>(.*?)</GetDurak", body, re.S)[1]):
        m = re.match(r"POINT \(([\d.]+) ([\d.]+)\)", s["KOORDINAT"] or "")
        if m:
            out[str(s["SDURAKKODU"])] = (float(m[2]), float(m[1]))
    return out


def minutes(text):
    h, m, s = text.split(":")
    return int(h) * 60 + int(m) + (int(s) >= 30)


def load(network, report):
    files = resources("iett-gtfs-verisi")
    get = lambda name: table(fetch(files[name, "CSV"], timeout=300), ";")
    valid_until = min(int(c["end_date"]) for c in get("calendar"))
    routes = {r["route_id"]: r for r in get("routes")}
    trips = {t["trip_id"]: t for t in get("trips")}

    official, stops, unusable = official_stops(), {}, 0
    for s in get("stops"):
        position = official.get(s["stop_code"])
        if not position:
            position = coordinate(s["stop_lat"]), coordinate(s["stop_lon"])
        if None in position or not in_istanbul(*position):
            unusable += 1
            continue
        towards = re.sub(r"^direction:\s*", "", s["stop_desc"] or "")
        stops[s["stop_id"]] = (s["stop_code"], s["stop_name"].strip(), towards, *position, BUS)

    # Only the ZIP holds every trip; the CSV beside it was cut off at Excel's row limit.
    sequence, times = defaultdict(list), defaultdict(list)
    archive = zipfile.ZipFile(io.BytesIO(fetch(files["stop_times", "ZIP"], timeout=600)))
    with archive.open(archive.namelist()[0]) as f:
        rows = csv.reader(io.TextIOWrapper(f, "utf-8-sig"))
        col = {name: i for i, name in enumerate(next(rows))}
        trip, stop, order, when = (col[c] for c in ("trip_id", "stop_id", "stop_sequence", "departure_time"))
        for r in rows:
            sequence[r[trip]].append((int(r[order]), r[stop]))
            if r[when]:
                times[r[trip]].append((int(r[order]), r[when]))

    lines, patterns, skipped = {}, {}, 0
    for trip_id, seq in sequence.items():
        t = trips[trip_id]
        timed = sorted(times[trip_id])
        seq.sort()
        # Every trip so far has times at exactly its first and last stop. Skip any that does not.
        if len(timed) != 2 or timed[0][0] != seq[0][0] or timed[1][0] != seq[-1][0]:
            skipped += 1
            continue
        start, end = minutes(timed[0][1]), minutes(timed[1][1])
        ids = tuple(s for _, s in seq if s in stops)
        if end <= start or len(ids) < 2 or t["service_id"] not in DAYS:
            skipped += 1
            continue
        key = t["route_id"], ids
        if key not in patterns:
            r = routes[t["route_id"]]
            name, title = repair(r["route_short_name"]).strip(), repair(r["route_long_name"]).strip()
            if name not in lines:
                lines[name] = Line(name, title, BUS, "İETT", False, valid_until)
                network.lines.append(lines[name])
            index = [network.stop(("bus", s), *stops[s]) for s in ids]
            headsign = t["trip_headsign"].strip() or network.stops[index[-1]].name  # some are empty
            patterns[key] = Pattern(repair(r["route_code"]), headsign, index, spread(network, index))
            lines[name].patterns.append(patterns[key])
        patterns[key].trips.append((start, end - start, DAYS[t["service_id"]]))
    report(f"IETT buses: {len(lines)} lines, {len(sequence) - skipped} trips, {skipped} trips skipped, "
           f"{unusable} stops without a usable position, valid until {valid_until}")


def spread(network, index):
    """Share the ride time over the stops: by distance, plus a fixed cost of 150 m for each halt."""
    total, out = 0.0, [0.0]
    for a, b in zip(index, index[1:]):
        total += metres(network.position(a), network.position(b)) + 150
        out.append(total)
    return [x / total for x in out]
