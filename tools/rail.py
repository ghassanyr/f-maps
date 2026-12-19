"""Marmaray and M11, both run by TCDD.

TCDD publishes the stations and ride times as open files, but its departure times need
authorization. Departures are therefore built from the announced intervals below, and both lines
are marked as approximate. Check these figures when TCDD announces a new timetable."""
import osm
from model import EVERY_DAY, METRO, RAIL, Line, add_timed_trips, metres
from web import fetch_json

FILES = "https://www.tcddtasimacilik.gov.tr/assets/"


def every(first, last, interval):
    to_minutes = lambda t: int(t[:2]) * 60 + int(t[3:])
    return list(range(to_minutes(first), to_minutes(last) + 1, interval))


# line, operator's file, title, mode, services: (from, to, departures)
LINES = [
    ("Marmaray", "MarmarayG%C3%BCzergah.txt", "B1", "Gebze - Halkalı", RAIL, [
        ("Gebze", "Halkalı", every("06:05", "22:50", 15) + [23 * 60 + 20]),
        ("Halkalı", "Gebze", every("05:58", "22:58", 15) + [23 * 60 + 28]),
        ("Pendik", "Ataköy", every("06:30", "22:30", 8)),
        ("Ataköy", "Pendik", every("06:30", "22:30", 8)),
    ]),
    ("M11", "GayrettepeG%C3%BCzergah.txt", "M11", "Gayrettepe - Halkalı", METRO, [
        ("Gayrettepe", "Halkalı", every("05:55", "23:55", 15)),
        ("Halkalı", "Gayrettepe", every("06:00", "23:45", 15)),
    ]),
]


def ride_minutes(stations, positions):
    """Minutes from the first station to each station. TCDD's files disagree on whether a row holds
    the ride to the next station or from the previous one; the first row tells which."""
    times = [float(s["sure"]) for s in stations]
    hops = times[1:] if times[0] == 0 else times[:-1]
    out = [0.0]
    for i, hop in enumerate(hops):
        straight = metres(positions[i], positions[i + 1])
        if hop <= 0 or straight / hop > 2500:  # faster than 150 km/h is a typing error
            hop = straight / 1000 + 0.5
        out.append(out[-1] + hop)
    return [round(t) for t in out]


def load(network, report):
    for name, file, ref, title, mode, services in LINES:
        stations = fetch_json(FILES + file)
        mapped = osm.stations(ref)
        names = [s["stationName"].strip().replace("Üni.", "Üniversitesi") for s in stations]
        positions = [osm.find(mapped, n) for n in names]
        index = [network.stop((name, n), name, n, name, *p, mode) for n, p in zip(names, positions)]
        at = ride_minutes(stations, positions)
        line = Line(name, title, mode, "TCDD Taşımacılık", True, 0)
        trips = []
        for start, end, departures in services:
            a, b = names.index(start), names.index(end)
            step = 1 if b > a else -1
            ids = list(range(a, b + step, step))
            offsets = [abs(at[i] - at[a]) for i in ids]
            trips += [([index[i] for i in ids], [t + o for o in offsets], EVERY_DAY, end) for t in departures]
        add_timed_trips(line, trips)
        network.lines.append(line)
        report(f"{name}: {len(names)} stations, {at[-1]} minutes end to end, {len(trips)} trips a day, approximate")
