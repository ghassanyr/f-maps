"""Builds the timetable file for the app:  python tools/build.py [--refresh]

Downloads are kept in tools/cache. Use --refresh to fetch everything again."""
import shutil
import sys
from collections import Counter
from datetime import date
from pathlib import Path

import bus
import ferry
import metro
import old_feed
import places
import rail
import sea
import shapes
import streets
import web
from model import BUS, MODE_NAMES, Network, metres, write

OUT = Path(__file__).parent.parent / "app/src/main/assets/network.bin"


def attempt(network, name, load, *args):
    """Run one source. If it fails, leave the network as it was and return False."""
    stops, lines = len(network.stops), len(network.lines)
    try:
        load(network, print, *args)
        return True
    except Exception as e:
        print(f"!! {name} failed: {type(e).__name__}: {e}")
        del network.stops[stops:], network.lines[lines:]
        network._by_key = {k: i for k, i in network._by_key.items() if i < stops}
        return False


def check(network):
    """Stop the build rather than ship a broken file."""
    problems = []
    if not 10_000 < len(network.stops) < 65_535:
        problems.append(f"{len(network.stops)} stops")
    for s in network.stops:
        if not bus.in_istanbul(s.lat, s.lon):
            problems.append(f"{s.name} is at {s.lat}, {s.lon}")
        if not s.name or "\ufffd" in s.name:
            problems.append(f"bad stop name {s.name!r}")
    for n in network.lines:
        if not n.patterns or "\ufffd" in n.title:
            problems.append(f"line {n.name} {n.title!r} is empty or has a bad name")
        for p in n.patterns:
            f = p.fractions
            if len(f) != len(p.stops) or f[0] != 0 or abs(f[-1] - 1) > 1e-9 or any(b < a for a, b in zip(f, f[1:])):
                problems.append(f"{n.name} {p.headsign}: stop times out of order")
            if any(not (0 <= t < 2880 and 0 < d < 600 and 0 < w < 128) for t, d, w in p.trips):
                problems.append(f"{n.name} {p.headsign}: impossible trip")
            if not p.headsign:
                problems.append(f"{n.name} {p.code} has no direction name")
            length = sum(metres(network.position(a), network.position(b)) for a, b in zip(p.stops, p.stops[1:]))
            speed = length / 1000 / (min(d for _, d, _ in p.trips) / 60)
            # The old feed has some careless ferry times; those lines are marked as approximate anyway.
            if n.mode != BUS and not n.approximate and not 5 < speed < 110:
                problems.append(f"{n.name} {p.headsign}: {speed:.0f} km/h")
    names = {n.name for n in network.lines}
    missing = ({f"M{i}" for i in "2 3 4 5 6 7 8 9 1A 1B".split()} | {"Marmaray", "500T", "34", "15F"}) - names
    if missing:
        problems.append(f"missing lines: {sorted(missing)}")
    for name in sorted({"M11", "M12"} - names):  # not in the old feed, so a failed source loses them
        print(f"!! {name} is missing from this build")
    return problems


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    if "--refresh" in sys.argv:
        shutil.rmtree(web.CACHE, ignore_errors=True)
    network = Network()
    if not attempt(network, "IETT buses", bus.load):
        sys.exit("There is no fallback for buses; nothing was written.")
    for name, load, agency in (("Metro", metro.load, old_feed.METRO_ISTANBUL),
                               ("Marmaray and M11", rail.load, old_feed.TCDD),
                               ("Şehir Hatları", ferry.sehir_hatlari, old_feed.SEHIR_HATLARI),
                               ("Turyol", ferry.turyol, old_feed.TURYOL),
                               ("Dentur", ferry.dentur, old_feed.DENTUR)):
        attempt(network, name, load) or attempt(network, name + " fallback", old_feed.load, agency)
    # İDO's other city lines have no running days in the old feed, so they are left out.
    attempt(network, "İDO", old_feed.load, old_feed.IDO, lambda r: "HAREM" in r["route_short_name"])
    attempt(network, "Tracks (metro, Marmaray and metrobüs are drawn straight without them)", shapes.tracks)
    attempt(network, "Bus roads (buses are drawn straight without them)", shapes.roads)

    problems = check(network)
    if problems:
        print(f"\n{len(problems)} problems, nothing was written:", *problems[:40], sep="\n  ")
        sys.exit(1)
    today = date.today()
    links = write(network, OUT, today.year * 10000 + today.month * 100 + today.day)
    modes = Counter(MODE_NAMES[n.mode] for n in network.lines)
    print(f"\nWrote {OUT.name}: {OUT.stat().st_size / 1e6:.1f} MB, {len(network.stops)} stops, {dict(modes)}, "
          f"{sum(len(n.patterns) for n in network.lines)} patterns, "
          f"{sum(len(p.trips) for n in network.lines for p in n.patterns)} trips, {links} walking links, "
          f"{web.requests_made} downloads")
    for name, load in ("Places", places.load), ("Sea", sea.load), ("Streets", streets.load):
        try:
            load(print)
        except Exception as e:
            print(f"!! {name} failed, the old file was kept: {type(e).__name__}: {e}")


if __name__ == "__main__":
    main()
