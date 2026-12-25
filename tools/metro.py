"""Metro lines M1 to M9 and M12, from Metro Istanbul's public API."""
import re
from datetime import date, timedelta

import osm
from model import METRO, SATURDAY, SUNDAY, WEEKDAYS, Line, add_timed_trips, metres
from web import fetch_json, parallel

API = "https://api.ibb.gov.tr/MetroIstanbul/api/MetroMobile/V2/"
MISPLACED = {"M12"}  # lines with stations up to 1.1 km off in the API, so OpenStreetMap places them


def sample_days():
    """The next Wednesday, Saturday and Sunday: one day for each kind of timetable."""
    today = date.today()
    nxt = lambda weekday: today + timedelta((weekday - today.weekday() - 1) % 7 + 1)
    return [(nxt(2), WEEKDAYS), (nxt(5), SATURDAY), (nxt(6), SUNDAY)]


def departures(station, direction, day, hour):
    """Departures within one hour, as minutes after midnight."""
    reply = fetch_json(API + "GetTimeTable", {"BoardingStationId": station, "DirectionId": direction,
                                              "DateTime": f"{day}T{hour:02}:00:00"})
    found = {t for d in reply["Data"] or [] for t in d["TimeInfos"]["Times"]}
    return sorted(int(t[:2]) * 60 + int(t[3:5]) for t in found if int(t[:2]) == hour)


def words(name):
    return {osm.plain(w) for w in re.split(r"\W+", name) if len(w) > 2}


def order(stations, direction_name):
    """Stations in travel order, from a direction name such as "Kadıköy->Sabiha Gökçen"."""
    start, end = (words(x) for x in direction_name.split("->"))
    first, last = (words(stations[i]["Description"]) for i in (0, -1))
    forward = len(start & first) + len(end & last)
    backward = len(start & last) + len(end & first)
    if forward == backward:
        raise ValueError(f"cannot tell the direction of {direction_name}")
    return stations if forward > backward else stations[::-1]


def ride_time(here, there, distance):
    """Minutes between two neighbouring stations. The timetables give it only up to a multiple of
    the headway, so take the gap nearest to what the distance suggests."""
    guess = distance * 1.15 / 1000 / 40 * 60 + 0.5
    gaps = [b - a for a in here[:3] for b in there if b > a]
    best = min(gaps, key=lambda g: abs(g - guess), default=0)
    return best if best and abs(best - guess) <= 1.5 else max(1, round(guess))


def load(network, report):
    lines = fetch_json(API + "GetLines")["Data"]
    for x in lines:
        x["Name"] = re.sub(r"\W", "", x["Name"])  # M12 came with an invisible character inside
    lines = [x for x in lines if re.match(r"M\d", x["Name"])]
    stations = fetch_json(API + "GetStations")["Data"]
    days, noon = sample_days(), 13
    total = 0
    for info in lines:
        name = info["Name"]
        own = sorted((s for s in stations if s["LineId"] == info["Id"]), key=lambda s: int(s["Order"]))
        placed = lambda s: name not in MISPLACED and (s["DetailInfo"] or {}).get("Latitude")
        mapped = {} if all(map(placed, own)) else osm.stations(name)
        index = {}
        for s in own:
            detail, title = s["DetailInfo"], s["Description"].strip()
            if placed(s):
                position = float(detail["Latitude"]), float(detail["Longitude"])
            else:
                position = osm.find(mapped, title)
            index[s["Id"]] = network.stop(("metro", s["Id"]), name, title, name, *position, METRO)

        trips = []
        for direction in fetch_json(f"{API}GetDirectionById/{info['Id']}")["Data"]:
            at_noon = parallel(lambda s: departures(s["Id"], direction["DirectionId"], days[0][0], noon), own)
            served = [(s, t) for s, t in zip(own, at_noon) if t]
            if len(served) < 2:
                report(f"  {name} {direction['DirectionName']}: no service found")
                continue
            times = {s["Id"]: t for s, t in served}
            route = order([s for s, _ in served], direction["DirectionName"])
            stops, offsets = [index[s["Id"]] for s in route], [0]
            for i, (a, b) in enumerate(zip(route, route[1:])):
                distance = metres(network.position(stops[i]), network.position(stops[i + 1]))
                # The last station repeats the time of the one before it, so it says nothing.
                there = times[b["Id"]] if i < len(route) - 2 else []
                offsets.append(offsets[-1] + ride_time(times[a["Id"]], there, distance))
            jobs = [(day, mask, h) for day, mask in days for h in range(24)]
            starts = parallel(lambda j: departures(route[0]["Id"], direction["DirectionId"], j[0], j[2]), jobs)
            for (_, mask, _), found in zip(jobs, starts):
                trips += [(stops, [t + o for o in offsets], mask, route[-1]["Description"].strip()) for t in found]
        line = Line(name, f"{own[0]['Description'].strip()} - {own[-1]['Description'].strip()}", METRO,
                    "Metro İstanbul", False, 0)
        add_timed_trips(line, trips)
        network.lines.append(line)
        total += len(trips)
        report(f"  {name}: {len(own)} stations, {len(trips)} trips, "
               f"{max(p.trips[0][1] for p in line.patterns)} minutes end to end")
    report(f"Metro: {len(lines)} lines, {total} trips")
