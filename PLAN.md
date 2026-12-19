# f-maps plan

A personal Android app for public transport in Istanbul: find a bus, see where it is now, and get a
route between two points with the right vehicles, stops and transfers (aktarma).

## Decisions

| Topic | Decision |
|---|---|
| Platform | Android 12 or newer (min SDK 31) |
| Stack | Native Kotlin with Android's own views. No UI framework, as few libraries as possible |
| Where it runs | A script on the PC builds the timetable file, which ships inside the app. The phone calculates routes itself and calls IBB directly. No server |
| Transport | IETT buses, metro, Marmaray, ferries. No tram, funicular, cable car, minibus or dolmuş |
| Map | Online OpenStreetMap tiles, cached on the phone |
| Language | English interface; stop and line names stay in Turkish |
| Old timetables | Use the freshest source that works. If it fails, use the older data and mark times as approximate |

## Data sources (checked 19 December 2026)

| Data | Source | State |
|---|---|---|
| Live buses | IBB `SeferGerceklesme.asmx`, `GetHatOtoKonum_json` | Works without a key. Line 500T returned 35 buses, the newest position seconds old |
| Bus timetable | IBB open data, `iett-gtfs-verisi` | Published March 2026, valid to 31 December 2026 |
| Metro timetable | Metro Istanbul API, `GetTimeTable` | Works without a key |
| Şehir Hatları ferries | Pages on sehirhatlari.istanbul | Winter timetable, valid to 27 June 2027 |
| Turyol, Dentur ferries | Operator websites | Times are on the pages |
| İDO ferries | None found yet | Only the old feed |
| Marmaray, M11 | TCDD's public station and travel time files | Stations and travel times only. The timetable API needs authorization, so it is not used; departures are approximate |
| Fallback for metro, Marmaray and ferries | IBB open data, `public-transport-gtfs-data` | Expired 31 December 2024 |

Known problems in the data:

- The bus `stop_times.csv` is cut off at 1,048,575 rows and covers 18,934 of 135,625 trips. The ZIP is complete, so only the ZIP is used.
- Bus stop coordinates are damaged (`410.191.700.005.564` means 41.0191700005564) and bus line names have broken Turkish letters. Both need repair.
- Buses have times only at a few stops per trip. Times in between are estimated from distance.
- The older feed lacks M11 and M12.

## Phases

Status on 19 December 2026: phases 1 to 5 are done. In phase 6 the test on a real phone is still open; so far the app ran only on an Android 16 emulator. Measured: the app file is 1.3 MB, and a route search takes 33 to 273 ms on the PC (not measured on a phone).

### 1. Timetable builder (PC)

- Python script, standard library only: download, repair, merge, and write one compact file.
- Try each fresh source first; on failure use the older data and set the "approximate" mark.
- Add walking links between nearby stops for transfers.
- **Done when:** the checks pass: no unknown stops, all coordinates in the Istanbul area, times in order, and every wanted line present or listed as missing.

### 2. Route calculation

- Plain Kotlin, no Android code, so it can be tested on the PC.
- Finds the earliest arrival for each number of transfers, including walking, by day of the week and past midnight.
- **Done when:** tests pass on small made-up networks, and real trips (for example Kadıköy to Taksim, and one across the Bosphorus by ferry) give sensible results.

### 3. App: bus search and live location

- Search a line, show its stops and its live buses on the map, refresh while the screen is open.
- Show the age of each position, and a clear message when IBB does not answer.
- **Done when:** the app builds and shows live buses for a real line.

### 4. App: route planner

- Choose start and destination by stop name, by tapping the map, or with the phone's location.
- Show several options. Each step says what to take, where to get on, where to get off, and where to change.
- Mark approximate times.
- **Done when:** a route with a transfer can be planned and read from start to finish.

### 5. Live route tracking

- Show live buses for the bus steps of the chosen route, and how far the next one is from the boarding stop.
- Metro, Marmaray and ferries have no public live positions, so those steps show timetable times only.
- **Done when:** a route with a bus step shows that line's buses in the right direction.

### 6. Finish

- Test on a real phone, measure app size and route calculation time, write a short README on building, installing and updating timetables.

## Risks

- The bus timetable ends on 31 December 2026. After that the app keeps using it, marked as approximate, until IBB publishes a new one and the builder is run again.
- Operator websites can change and break the builder. The older data then takes over for that operator.
- IBB can change or limit its live service. Timetables and routes still work without it.
- OpenStreetMap's tile servers are for light use: the app identifies itself, caches tiles and shows the required credit.

## Not included

Car navigation, fares, accounts, Play Store release, iOS.
