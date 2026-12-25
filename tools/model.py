"""The network that the sources fill in, and the binary file that the app reads."""
import math
import struct
from dataclasses import dataclass, field

from names import tidy

BUS, METRO, RAIL, FERRY = range(4)
MODE_NAMES = ["bus", "metro", "rail", "ferry"]

# Days are a bit mask, Monday = 1 ... Sunday = 64.
WEEKDAYS, SATURDAY, SUNDAY = 0b0011111, 0b0100000, 0b1000000
EVERY_DAY = WEEKDAYS | SATURDAY | SUNDAY
FRIDAY = 0b0010000

MAGIC, VERSION = b"FMAP", 2
WALK_LIMIT_M = 400
INTERCHANGE_LIMIT_M = 600  # between stations and piers; some real interchanges are this long
WALK_SPEED = 1.15  # metres per second
WALK_DETOUR = 1.3  # streets are longer than the straight line


def metres(a, b):
    """Distance between two (lat, lon) points; flat-earth is exact enough for one city."""
    dy = (a[0] - b[0]) * 111_195
    dx = (a[1] - b[1]) * 111_195 * math.cos(math.radians((a[0] + b[0]) / 2))
    return math.hypot(dx, dy)


@dataclass
class Stop:
    code: str
    name: str
    note: str  # direction shown on the stop, or the operator of a pier
    lat: float
    lon: float
    mode: int


@dataclass
class Pattern:
    """One ordered list of stops. `fractions` says how far into the ride each stop is (0 to 1)."""
    code: str
    headsign: str
    stops: list
    fractions: list
    trips: list = field(default_factory=list)  # (start minute, duration in minutes, days)


@dataclass
class Line:
    name: str
    title: str
    mode: int
    operator: str
    approximate: bool
    valid_until: int  # yyyymmdd, 0 if not known
    patterns: list = field(default_factory=list)


class Network:
    def __init__(self):
        self.stops, self.lines, self._by_key = [], [], {}
        self.shapes = {}  # (stop, next stop) -> the points of the way between them, where it is known

    def stop(self, key, *args):
        """Add a stop once per key and return its index."""
        if key not in self._by_key:
            self._by_key[key] = len(self.stops)
            self.stops.append(Stop(*args))
        return self._by_key[key]

    def position(self, index):
        s = self.stops[index]
        return s.lat, s.lon


def add_timed_trips(line, trips):
    """Add trips given as (stop indexes, minutes at each stop, days, headsign). Trips that share
    stops and timing share a pattern, so the exact times survive."""
    found = {}
    for stops, times, days, headsign in trips:
        length = times[-1] - times[0]
        if len(stops) < 2 or length <= 0 or any(b < a for a, b in zip(times, times[1:])):
            raise ValueError(f"{line.name}: bad trip {times}")
        offsets = tuple(t - times[0] for t in times)
        key = (tuple(stops), offsets, headsign)
        if key not in found:
            found[key] = Pattern("", headsign, list(stops), [o / length for o in offsets])
            line.patterns.append(found[key])
        found[key].trips.append((times[0], length, days))


def walks(network):
    """Walking links (a, b, seconds) between stops that are close together."""
    cell = INTERCHANGE_LIMIT_M / 80_000  # degrees; a little over the limit in both directions
    grid = {}
    for i, s in enumerate(network.stops):
        grid.setdefault((int(s.lat / cell), int(s.lon / cell)), []).append(i)
    out = []
    for i, s in enumerate(network.stops):
        cy, cx = int(s.lat / cell), int(s.lon / cell)
        for y in range(cy - 1, cy + 2):
            for x in range(cx - 1, cx + 2):
                for j in grid.get((y, x), ()):
                    d = metres((s.lat, s.lon), network.position(j))
                    limit = WALK_LIMIT_M if BUS in (s.mode, network.stops[j].mode) else INTERCHANGE_LIMIT_M
                    if i != j and d <= limit:
                        out.append((i, j, round(d * WALK_DETOUR / WALK_SPEED)))
    return out


def steps(origin, points):
    """Each point as a step from the one before it, in 1/100,000 degree (about a metre). The first
    step starts at the origin. Rounding does not add up along the way."""
    lat, lon = (round(x * 1e6) for x in origin)
    out, last = [], (0, 0)
    for p in points:
        here = round((p[0] * 1e6 - lat) / 10), round((p[1] * 1e6 - lon) / 10)
        out += [here[0] - last[0], here[1] - last[1]]
        last = here
    return out


def write(network, path, built):
    """Little-endian file: header, strings, stops, lines, patterns with trips, walking links, shapes."""
    strings, index = [], {}

    def text(s):
        if s not in index:
            index[s] = len(strings)
            strings.append(s.encode())
        return index[s]

    body = bytearray()
    put = lambda fmt, *v: body.extend(struct.pack("<" + fmt, *v))

    put("I", len(network.stops))
    for s in network.stops:
        put("IIIiiB", text(s.code), text(tidy(s.name)), text(tidy(s.note)), round(s.lat * 1e6), round(s.lon * 1e6), s.mode)
    put("I", len(network.lines))
    for n in network.lines:
        put("IIIBBI", text(n.name), text(tidy(n.title)), text(n.operator), n.mode, n.approximate, n.valid_until)
    patterns = [(i, p) for i, n in enumerate(network.lines) for p in n.patterns]
    put("I", len(patterns))
    for i, p in patterns:
        trips = sorted(p.trips)
        put("HIIHH", i, text(p.code), text(tidy(p.headsign)), len(p.stops), len(trips))
        put(f"{len(p.stops)}H", *p.stops)
        put(f"{len(p.stops)}H", *(round(f * 65535) for f in p.fractions))
        put(f"{len(trips)}H", *(t[0] for t in trips))
        put(f"{len(trips)}H", *(t[1] for t in trips))
        put(f"{len(trips)}B", *(t[2] for t in trips))
    links = walks(network)
    first = [0] * (len(network.stops) + 1)
    for a, _, _ in links:
        first[a + 1] += 1
    for i in range(len(network.stops)):
        first[i + 1] += first[i]
    put("I", len(links))
    put(f"{len(first)}I", *first)
    put(f"{len(links)}H", *(b for _, b, _ in links))
    put(f"{len(links)}H", *(s for _, _, s in links))
    put("I", len(network.shapes))
    for (a, b), points in sorted(network.shapes.items()):
        put("HHH", a, b, len(points))
        put(f"{2 * len(points)}h", *steps(network.position(a), points))

    head = bytearray(MAGIC + struct.pack("<III", VERSION, built, len(strings)))
    for s in strings:
        head += struct.pack("<H", len(s)) + s
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(bytes(head + body))
    return len(links)
