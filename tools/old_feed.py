"""IBB's older feed for metro, Marmaray and ferries. It expired on 31 December 2024, so it is only
used where no fresher source works, and everything from it is marked as approximate."""
from collections import defaultdict

from bus import minutes, resources, table
from names import tidy
from model import EVERY_DAY, FERRY, METRO, RAIL, Line, add_timed_trips
from web import fetch

WEEK = ("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
METRO_ISTANBUL, TCDD, SEHIR_HATLARI, IDO, TURYOL, DENTUR = "11", "4", "6", "20", "48", "33"


def read(files, name):
    body = fetch(files[name, "CSV"], timeout=300)
    try:
        return table(body, ",")
    except UnicodeDecodeError:
        return table(body, ",", "cp1254")


def load(network, report, agency, keep=lambda route: True):
    files = resources("public-transport-gtfs-data")
    names = ("routes", "trips", "stops", "stop_times", "frequencies", "calendar", "agency")
    routes, trips, stops, stop_times, frequencies, calendar, agencies = (read(files, n) for n in names)
    operator = next(a["agency_name"] for a in agencies if a["agency_id"] == agency)
    routes = {r["route_id"]: r for r in routes if r["agency_id"] == agency and keep(r)}
    trips = {t["trip_id"]: t for t in trips if t["route_id"] in routes}
    stops = {s["stop_id"]: s for s in stops}
    running = {c["service_id"]: sum(1 << i for i, d in enumerate(WEEK) if c[d] == "1") for c in calendar}
    visits, repeats = defaultdict(list), defaultdict(list)
    for v in stop_times:
        if v["trip_id"] in trips and v["stop_id"] in stops and v["departure_time"]:
            visits[v["trip_id"]].append((int(v["stop_sequence"]), minutes(v["departure_time"]), v["stop_id"]))
    for f in frequencies:
        if f["trip_id"] in trips:
            repeats[f["trip_id"]].append((minutes(f["start_time"]), minutes(f["end_time"]), int(f["headway_secs"]) // 60))

    found = defaultdict(list)
    for trip_id, seq in visits.items():
        trip, seq = trips[trip_id], sorted(seq)
        route = routes[trip["route_id"]]
        mode = {"1": METRO, "4": FERRY}.get(route["route_type"])
        if mode is None or len(seq) < 2 or seq[-1][1] <= seq[0][1]:
            continue  # tram, funicular and cable car are not wanted
        mode = RAIL if agency == TCDD else mode
        ids = []
        for _, _, s in seq:
            s = stops[s]
            ids.append(network.stop(("old", s["stop_id"]), s["stop_code"], s["stop_name"].strip(), operator,
                                    float(s["stop_lat"]), float(s["stop_lon"]), mode))
        offsets = [max(0, t - seq[0][1]) for _, t, _ in seq]
        starts = sorted({t for a, b, gap in repeats[trip_id] for t in range(a, b, max(1, gap))}) or [seq[0][1]]
        days = running.get(trip["service_id"]) or EVERY_DAY  # some services have no days filled in
        for t in starts:
            found[trip["route_id"], mode].append((ids, [t + o for o in offsets], days, trip["trip_headsign"].strip()))
    for (route_id, mode), own in found.items():
        route = routes[route_id]
        name = route["route_short_name"]
        line = Line(tidy(name) if " " in name else name, route["route_long_name"], mode, operator, True, 20241231)
        add_timed_trips(line, own)
        network.lines.append(line)
    if not found:
        raise ValueError(f"nothing for {operator} in the old feed")
    report(f"{operator} (old feed): {len(found)} lines, approximate")
