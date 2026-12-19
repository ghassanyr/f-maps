"""Ferries: Şehir Hatları, Turyol and Dentur, read from the operators' own web pages."""
import html
import json
import re
import urllib.parse

from model import EVERY_DAY, FERRY, FRIDAY, SATURDAY, SUNDAY, WEEKDAYS, Line, add_timed_trips, metres
from osm import plain, squash
from web import fetch, parallel

# Piers do not move, and the operators do not publish positions. From OpenStreetMap and IBB's feed.
PIERS = {
    "Anadolu Hisarı": (41.0832, 29.0665), "Anadolukavağı": (41.1733, 29.0879),
    "Arnavutköy": (41.0667, 29.0434), "Aşiyan": (41.0809, 29.0545), "Ayvansaray": (41.0408, 28.9448),
    "Balat": (41.0348, 28.9493), "Bebek": (41.0763, 29.0445), "Beykoz": (41.1343, 29.0903),
    "Beylerbeyi": (41.0450, 29.0445), "Beşiktaş": (41.0399, 29.0056), "Beşiktaş (Dentur)": (41.0413, 29.0078),
    "Bostancı": (40.9514, 29.0940), "Burgazada": (40.8811, 29.0706), "Büyükada": (40.8757, 29.1279),
    "Büyükada (Turyol)": (40.8748, 29.1312), "Büyükdere": (41.1606, 29.0455), "Eminönü": (41.0175, 28.9751),
    "Eminönü (Turyol)": (41.0188, 28.9704), "Emirgan": (41.1030, 29.0561), "Eyüpsultan": (41.0473, 28.9378),
    "Fener": (41.0309, 28.9526), "Harem": (41.0109, 29.0100), "Hasköy": (41.0405, 28.9490),
    "Heybeliada": (40.8770, 29.1020), "Kabataş": (41.0337, 28.9936), "Kabataş (Dentur)": (41.0354, 28.9942),
    "Kadıköy (Eski)": (40.9916, 29.0216), "Kadıköy (Metro, Turyol)": (40.9913, 29.0204),
    "Kadıköy (Yeni)": (40.9929, 29.0227), "Kadıköy (Yeni, Turyol)": (40.9937, 29.0238),
    "Kandilli": (41.0745, 29.0582), "Kanlıca": (41.1003, 29.0652), "Karaköy": (41.0217, 28.9765),
    "Karaköy (Turyol)": (41.0217, 28.9732), "Kasımpaşa": (41.0303, 28.9661), "Kuzguncuk": (41.0369, 29.0297),
    "Küçüksu": (41.0791, 29.0651), "Kınalıada": (40.9105, 29.0555), "Maltepe": (40.9182, 29.1284),
    "Moda": (40.9789, 29.0252), "Ortaköy": (41.0471, 29.0256), "Paşabahçe": (41.1168, 29.0931),
    "Pendik": (40.8746, 29.2364), "Rumelikavağı": (41.1816, 29.0751), "Sarıyer": (41.1662, 29.0575),
    "Sedef Adası": (40.8517, 29.1443), "Sirkeci": (41.0167, 28.9768), "Sütlüce": (41.0466, 28.9406),
    "Tuzla": (40.8148, 29.3018), "Çengelköy": (41.0510, 29.0514), "Çubuklu": (41.1074, 29.0804),
    "Çubuklu (car ferry)": (41.1085, 29.0825), "Üsküdar": (41.0277, 29.0149), "Üsküdar (Dentur)": (41.0281, 29.0158),
    "Üsküdar (Turyol)": (41.0288, 29.0164), "İstinye": (41.1134, 29.0573), "İstinye (car ferry)": (41.1132, 29.0613),
}
_PIER_NAMES = {squash(n): n for n in PIERS}
_SPELLINGS = {"ahisari": "Anadolu Hisarı", "eminonuk": "Eminönü", "eminonuv": "Eminönü"}


def pier(network, name):
    return network.stop(("pier", name), name, name, "Ferry pier", *PIERS[name], FERRY)


def crossing(a, b):
    """Estimated minutes between two piers, where the operator gives departures only."""
    return max(4, round(3 + metres(PIERS[a], PIERS[b]) / 1000 / 18 * 60))


def text(fragment):
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def clock(cell):
    m = re.search(r"(\d?\d)[:.](\d\d)", cell)
    return int(m[1]) * 60 + int(m[2]) if m else None


def day_names(note):
    note = plain(note)
    return ((WEEKDAYS if re.search(r"hafta\s*ici", note) else 0)
            | (SATURDAY if re.search(r"cumartesi|c\.tesi", note) else 0)
            | (SUNDAY if "pazar" in note else 0))


def days_by_mark(heading):
    """{"": days, "*": days, ...} from a heading such as "Her gün * Pazar günleri yapılmaz"."""
    parts = re.split(r"(\*+)", heading)
    base_text = plain(parts[0])
    if "baglayan" in base_text:  # the nights joining Friday to Saturday and Saturday to Sunday
        base = FRIDAY | SATURDAY
    elif re.search(r"her\s*gun", base_text):
        base = EVERY_DAY
    elif "sadece hafta ici" in base_text:  # followed by the days it does not run
        base = WEEKDAYS
    else:
        base = day_names(base_text)
    if not base:
        raise ValueError(f"no days in heading: {heading}")
    out = {"": base}
    for mark, note in zip(parts[1::2], parts[2::2]):
        named, note = day_names(note), plain(note)
        if named and "yapilmaz" in note:
            out[mark] = base & ~named
        elif named and "yapilir" in note:
            out[mark] = named
        else:
            out[mark] = base
    return out


# ---------------------------------------------------------------- Şehir Hatları

SITE = "https://sehirhatlari.istanbul"
SECTIONS = ["", "/istanbul-ici-hatlar-26", "/bogaz-hatlari-52", "/adalar-hatlari-176"]


def pier_name(written, page, body):
    key = squash(written)
    if key.startswith("kadikoy"):
        old = "eski" in plain(body) or "adalar" in page
        return "Kadıköy (Eski)" if old else "Kadıköy (Yeni)"
    name = _SPELLINGS.get(key) or _PIER_NAMES.get(key)
    if not name:
        raise ValueError(f"unknown pier {written} on {page}")
    return name + " (car ferry)" if "istinye-cubuklu" in page else name


def timetable_trip(piers, cells, night):
    """One row as ([pier], [minute]), or None. Rows hold a few traps:
    - a pier in brackets was visited before the pier to its left, so order by time, not column;
    - where the last column is also a departure, it shows when the boat left there earlier, or
      the same minute as the first pier. The arrival is then not given and has to be estimated."""
    seen = [(clock(c), p) for c, p in zip(cells, piers) if clock(c) is not None]
    if len(seen) < 2:
        return None
    first = seen[0][0]
    seen = [(t + 1440 if t < first - 720 else t, p) for t, p in seen]
    *before, (last, end) = seen
    before.sort(key=lambda x: x[0])
    if last <= before[-1][0]:
        last = before[-1][0] + crossing(before[-1][1], end)
    out = before + [(last, end)]
    shift = 1440 if night and out[0][0] < 720 else 0
    return [p for _, p in out], [t + shift for t, _ in out]


def page_tables(body):
    for t in re.findall(r"<table.*?</table>", body, re.S):
        rows = [[text(c) for c in re.findall(r"<t[dh][^>]*>(.*?)</t[dh]>", r, re.S)]
                for r in re.findall(r"<tr.*?</tr>", t, re.S)]
        rows = [r for r in rows if any(r)]
        times = [r for r in rows[2:] if any(clock(c) is not None for c in r)]
        if len(rows) > 2 and times:
            yield rows[0][0], rows[1], times


def sehir_hatlari(network, report):
    index = parallel(lambda s: fetch(SITE + "/tr/seferler/ic-hatlar" + s).decode(), SECTIONS)
    pages = sorted({h for p in index for h in re.findall(r'href="(/tr/seferler/ic-hatlar/[^/"]+/[^"]+)"', p)})
    total = 0
    for page, body in zip(pages, parallel(lambda p: fetch(SITE + p).decode(), pages)):
        tables = [(days_by_mark(h), h, [pier_name(c, page, body) for c in columns], rows)
                  for h, columns, rows in page_tables(body)]
        everywhere = list(dict.fromkeys(p for _, _, piers, _ in tables for p in piers))
        trips = set()
        for days, heading, piers, rows in tables:
            # Some pages show a table twice, with and without a pier that was added later.
            if any(h == heading and set(q) > set(piers) and (q[0], q[-1], len(r)) == (piers[0], piers[-1], len(rows))
                   for _, h, q, r in tables):
                continue
            night = "baglayan" in plain(heading)
            for cells in rows:
                mark = max(re.findall(r"\*+", " ".join(cells)), key=len, default="")
                running = days.get(mark, days[""])
                if len(piers) == 1:  # departures only, between the two piers of the page
                    other, = [p for p in everywhere if p != piers[0]]
                    start = clock(cells[0])
                    found = [piers[0], other], [start, start + crossing(piers[0], other)]
                else:
                    found = timetable_trip(piers, cells, night)
                if found and running:
                    trips.add((tuple(found[0]), tuple(found[1]), running))
        if not trips:
            raise ValueError(f"no timetable on {page}")
        ends = max((t[0] for t in trips), key=len)
        line = Line("ŞH", f"{ends[0]} - {ends[-1]}", FERRY, "Şehir Hatları", False, 0)
        add_timed_trips(line, [([pier(network, p) for p in stops], times, days, stops[-1])
                               for stops, times, days in sorted(trips)])
        network.lines.append(line)
        total += len(trips)
    if total < 500:
        raise ValueError(f"only {total} trips found")
    report(f"Şehir Hatları: {len(pages)} lines, {total} trips")


# ---------------------------------------------------------------- Turyol

TURYOL = "https://www.turyol.com"
TURYOL_PIERS = {"101": "Eminönü (Turyol)", "102": "Karaköy (Turyol)", "103": "Üsküdar (Turyol)",
                "104": "Kadıköy (Metro, Turyol)", "105": "Kadıköy (Yeni, Turyol)", "116": "Büyükada (Turyol)",
                "117": "Kınalıada", "118": "Heybeliada", "403": "Burgazada"}


def turyol(network, report):
    form = fetch(TURYOL + "/Home/Tarifeler").decode()
    origins = [o for o in dict.fromkeys(re.findall(r'<option value="([13]_\d+_\d+_\d+)"', form))
               if o.split("_")[3] in TURYOL_PIERS]

    def targets(origin):
        _, kind, _, at = origin.split("_")
        reply = json.loads(fetch(TURYOL + "/Tarife/GetVarislar2",
                                 json.dumps({"hatTuruId": kind, "kalkisId": at, "langId": "1"}).encode(),
                                 {"Content-Type": "application/json; charset=utf-8"}))
        return [(origin, r["Key"]) for r in reply if r["Key"] in TURYOL_PIERS]

    def table(pair):
        origin, to = pair
        form = {"MainHatTuruId": origin.split("_")[0], "TarifeKalkisId": origin, "TarifeVarisId": to}
        page = fetch(TURYOL + "/Home/Tarifeler", urllib.parse.urlencode(form).encode(),
                     {"Content-Type": "application/x-www-form-urlencoded"}).decode()
        grid = re.search(r'<table id="datatable.*?</table>', page, re.S)
        rows = re.findall(r"<tr.*?</tr>", grid[0], re.S) if grid else []
        return [re.findall(r"<td[^>]*>(.*?)</td>", r, re.S) for r in rows]

    pairs = [p for found in parallel(targets, origins) for p in found]
    lines, total = {}, 0
    for (origin, to), rows in zip(pairs, parallel(table, pairs)):
        a, b = TURYOL_PIERS[origin.split("_")[3]], TURYOL_PIERS[to]
        trips = []
        for row in rows:
            for cell, days in zip(row, (WEEKDAYS, SATURDAY, SUNDAY)):
                start = clock(cell)
                if start is not None:
                    trips.append(([pier(network, a), pier(network, b)], [start, start + crossing(a, b)], days, b))
        if not trips:
            continue
        key = tuple(sorted((a, b)))
        if key not in lines:
            lines[key] = Line("Turyol", " - ".join(n.split(" (")[0] for n in key), FERRY, "Turyol", False, 0)
            network.lines.append(lines[key])
        add_timed_trips(lines[key], trips)
        total += len(trips)
    if total < 200:
        raise ValueError(f"only {total} trips found")
    report(f"Turyol: {len(lines)} lines, {total} trips")


# ---------------------------------------------------------------- Dentur

DENTUR = "https://www.denturavrasya.com/tr-TR/hatlarimiz/"
SPAN = r"(\d\d:\d\d)\s*[-–]\s*(\d\d:\d\d)"


def dentur_page(name):
    body = html.unescape(fetch(DENTUR + name).decode())
    return text(re.sub(r"<style.*?</style>", "", body, flags=re.S))


def interval_trips(network, a, b, spans, gap):
    """Trips at a fixed interval; spans are (first, last, days)."""
    out = []
    for first, last, days in spans:
        start, end = clock(first), clock(last)
        end += 1440 if end < start else 0
        for t in range(start, end + 1, gap):
            out.append(([pier(network, a), pier(network, b)], [t, t + crossing(a, b)], days, b))
    return out


def dentur(network, report):
    total = 0

    def add(title, approximate, trips):
        nonlocal total
        line = Line("Dentur", title, FERRY, "Dentur Avrasya", approximate, 0)
        add_timed_trips(line, trips)
        network.lines.append(line)
        total += len(trips)

    u, b, k = "Üsküdar (Dentur)", "Beşiktaş (Dentur)", "Kabataş (Dentur)"
    # Announced as "continuous" between the first and last boat; taken as one every 10 minutes.
    spans = re.findall(SPAN + r" arası sürekli", dentur_page("uskudar-besiktas"))
    if len(spans) != 4:
        raise ValueError(f"Üsküdar - Beşiktaş: {spans}")
    week, sunday = WEEKDAYS | SATURDAY, SUNDAY
    add("Üsküdar - Beşiktaş", True,
        interval_trips(network, u, b, [(*spans[0], week), (*spans[1], sunday)], 10)
        + interval_trips(network, b, u, [(*spans[2], week), (*spans[3], sunday)], 10))

    # Announced as an interval for each kind of day.
    spans = re.findall(r"(?:Hafta İçi|Cumartesi|Pazar & Tatiller): " + SPAN, dentur_page("uskudar-kabatas"))
    if len(spans) != 6:
        raise ValueError(f"Üsküdar - Kabataş: {spans}")
    trips = []
    for start, end, own in ((u, k, spans[:3]), (k, u, spans[3:])):
        for span, days, gap in zip(own, (WEEKDAYS, SATURDAY, SUNDAY), (10, 15, 20)):
            trips += interval_trips(network, start, end, [(*span, days)], gap)
    add("Üsküdar - Kabataş", True, trips)

    page = dentur_page("besiktaskadikoy")
    week_text, sunday_text = re.search(r"Hafta İçi ve Cumartesi (.*?)Pazar ve Resmi Tatiller (.*?)(?:ℹ|☎|Çağrı|title=|$)",
                                       page, re.S).groups()
    trips = []
    for block, days in ((week_text, WEEKDAYS | SATURDAY), (sunday_text, SUNDAY)):
        block = re.sub(r"\(" + SPAN + r"\)", "", block)  # headings repeat the first and last boat
        for t in dict.fromkeys(re.findall(r"\b\d\d:\d\d\b", block)):
            for x, y in ((b, "Kadıköy (Eski)"), ("Kadıköy (Eski)", b)):  # "from both sides"
                trips.append(([pier(network, x), pier(network, y)], [clock(t), clock(t) + crossing(x, y)], days, y))
    if len(trips) < 60:
        raise ValueError("Beşiktaş - Kadıköy: too few times")
    add("Beşiktaş - Kadıköy", False, trips)
    report(f"Dentur: 3 lines, {total} trips")
