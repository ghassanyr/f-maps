# f-maps plan

A personal Android app for public transport in Istanbul, also for family and friends: find a bus, see
where it is now, and get a route between two points with the right vehicles, stops and transfers (aktarma).

What is still to do is in [OPEN_ITEMS.md](OPEN_ITEMS.md).

## Decisions

| Topic | Decision |
|---|---|
| Platform | Android 12 or newer (min SDK 31) |
| Stack | Native Kotlin with Android's own views. No UI framework, as few libraries as possible (one: Mapsforge, for the offline map) |
| Where it runs | A script on the PC builds the timetable file, which ships inside the app. The phone calculates routes itself and calls IBB directly. No server |
| Transport | IETT buses, metro, Marmaray, ferries. No tram, funicular, cable car, minibus or dolmuş |
| Map | Online OpenStreetMap tiles, cached on the phone. Optional offline map of central Istanbul (26 MB download from BBBike), offered on the first start and in Settings. Light or dark, by default like the phone. The offline map has a quiet style of its own for each, in which routes and stops stand out; the online map keeps its look and is recoloured when dark |
| Screen | The map fills it. A search box lies on top, and a panel with three heights below. The app opens with three quarters map. No tabs: one box finds places, stops and lines, and Settings is a gear in it |
| Motion | Everything that changes can be followed: contents slide, the map flies, the panel is a spring that keeps the speed of the finger. The map moves by itself only as an answer to a tap, never because of news. All of it is off when Android's "Remove animations" is on |
| Place search | A list of about 146,000 places ships in the app. A button searches online with Photon; text is sent only when it is tapped |
| Walking | Along the streets of OpenStreetMap, which ship in the app. No way on foot means no walk. Hills and stairs do not count |
| Order of routes | People want to walk little. A minute on foot counts as two, from the eleventh on as three, and each change as 15 more. Walking all the way for more than 20 minutes always comes last |
| Arrive by | Plans to be there 5 minutes before, because most bus times are estimates. If only a later arrival is still in time, it shows that. If none is, it says so and shows the soonest routes |
| Following a trip | By GPS, only after a tap on "Start trip alerts" and only until arrival. On a ride the place counts, not the clock; without a position, as in the metro, the timetable does |
| Language | English interface; stop and line names stay in Turkish |
| Old timetables | Use the freshest source that works. If it fails, use the older data and mark times as approximate. When a timetable has ended, say so once and not on every route |
| Privacy | Saved and recent trips stay on the phone, and "my location" is saved in them without its position. One last place is kept, on the phone only, so that the next start has something to show; each new one overwrites it. The times of the last ten searches for the phone are kept too, without any place. IBB is asked about lines, never about a place |

## Data sources (checked 19 December 2026)

| Data | Source | State |
|---|---|---|
| Live buses | IBB `SeferGerceklesme.asmx`, `GetHatOtoKonum_json` | Works without a key. Line 500T returned 35 buses, the newest position seconds old. Limited: on 25 December 2026 it refused with "Rate limit exceeded" after 100 requests in about five minutes, so the app asks about each line once a minute, and about 12 lines a minute at most. It answers only by line: no service for all arrivals at a stop was found |
| Bus timetable | IBB open data, `iett-gtfs-verisi` | Published March 2026, valid to 31 December 2026 |
| Metro timetable | Metro Istanbul API, `GetTimeTable` | Works without a key |
| Şehir Hatları ferries | Pages on sehirhatlari.istanbul | Winter timetable, valid to 27 June 2027 |
| Turyol, Dentur ferries | Operator websites | Times are on the pages |
| İDO ferries | None found yet | Only the old feed |
| Marmaray, M11 | TCDD's public station and travel time files | Stations and travel times only. The timetable API needs authorization, so it is not used; departures are approximate |
| Metro, Marmaray and metrobüs tracks | OpenStreetMap route relations | All mapped in both directions; one short metrobüs ride at Avcılar is not, and comes from IETT's lines. Ferries are drawn straight |
| Bus roads | IBB open data, `iett-hat-guzergahlari` | Published March 2026. One line on the map for each route code of the timetable. Covers 99.7% of the rides between stops; the rest are drawn straight. On 25 December 2026, moving buses on eleven busy lines were a median of 4 m from it. Its metrobüs lines have mistakes, so those come from OpenStreetMap |
| Streets for walking | OpenStreetMap, as one file for the Marmara region from OpenStreetMap France | 322,606 junctions and 464,541 pieces of street within reach of a stop, without motorways and private roads. 15 of 14,326 stops are not near a street and keep straight lines |
| Fallback for metro, Marmaray and ferries | IBB open data, `public-transport-gtfs-data` | Expired 31 December 2024 |

Known problems in the data:

- The bus `stop_times.csv` is cut off at 1,048,575 rows and covers 18,934 of 135,625 trips. The ZIP is complete, so only the ZIP is used.
- Bus stop coordinates are damaged (`410.191.700.005.564` means 41.0191700005564) and bus line names have broken Turkish letters. Both need repair.
- Buses have times only at a few stops per trip. Times in between are estimated from distance.
- The older feed lacks M11 and M12.
- Metro Istanbul places some M12 stations up to 1.1 km off, so OpenStreetMap's positions are used for that line.

## Phases

Status on 19 December 2026: phases 1 to 5 are done. In phase 6 the test on a real phone is still open; so far the app ran only on an Android 16 emulator. Version 2 (same day) added place search, the offline map, a settings page, timetables for each line, line icons and readable stop names. Measured: the app file is 3.0 MB, and a route search takes 33 to 273 ms on the PC (not measured on a phone).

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

### 7. Version 2

- Place search, offline map, settings page, timetable screen, icons, readable names.
- **Done when:** a route can be planned from a street or building, the map works in airplane mode after the download, and every line shows its week of departures.

### 8. Routes that stay true

- Routes for "Leave now" renew themselves once a minute, with a fresh location. An open route stays as it is and says when to leave. A trip survives when Android closes the app.
- Every ride names the next departure to the same stop, by any line, in case it is missed.
- The live line shows the first bus that can still be reached, in minutes and stops. The minutes come from the timetable and do not know about traffic. Positions older than 3 minutes no longer count as "here now", and those older than 10 minutes are not shown.
- Walking is shown in minutes. Up to 4 km, walking all the way is offered if it arrives at most 10 minutes after the fastest ride.
- **Done when:** the checks on a real phone in [OPEN_ITEMS.md](OPEN_ITEMS.md) pass. Built and tested without a phone on 25 December 2026.

### 9. Real streets, a useful first screen, and a companion

- Walks follow streets. Before, they were straight lines, and 3,097 pairs of stops up to 1.5 km apart had over 300 m of water between them. Now 1,134 of 102,188 links between stops are gone, in both directions: 12 pairs of stops across water, about 380 across a highway without a crossing on the map, and about 170 where the way round is longer than 1.2 km.
- A stop touches every street within 25 m, not only the nearest one, unless a highway, a railway, a river or one side of a divided road lies between them. Otherwise a path beside the road could make a walk of 50 m into 1.4 km. 1,008 stops needed this, and 129 more had their nearest street on the wrong side of a highway.
- A stop counts as near up to 1.5 km of street. Walking all the way is offered up to about 2 km, and up to 5.2 km of street if it is at most 10 minutes slower.
- The first screen shows saved and recent trips, already calculated, and up to five stops nearby with what comes next. The two nearest stations or piers always have a place there.
- Trip alerts say when to leave, to get off and to change. "Get off at the next stop" comes after the stop before it. A later trip can have one reminder, 10 minutes before leaving.
- New permissions: notifications, a service that uses the location while a trip is followed, keeping the phone awake for that time, and exact alarms for the reminder.
- Measured on the PC: planning all over the city takes a median of 56 ms instead of 48, and a trip of 2.5 km 17 ms instead of 8. The streets take 27 MB of memory and load in 63 ms. The app file grew from 3.5 to 5.7 MB. In 60 real trips played through on time, 10 minutes late and without GPS, all 465 rides had their alert to get off in the right place.
- **Done when:** the checks on a real phone in [OPEN_ITEMS.md](OPEN_ITEMS.md) pass. Built and tested without a phone on 25 December 2026.

### 10. A map with a panel, and motion

- The fixed split between map and list is gone, and so are the three tabs. Before, every tap emptied the panel and built a new one, the map jumped, and Back forgot the place in the list. Now screens stay in memory, and Back leads to the same place and height.
- Old contents leave in 0.09 s and new ones arrive in 0.24 s. Map flights take 0.4 to 0.9 s and zoom out on the way. After a flick the map stops soon: the way to go is `HOLD` in `core/Motion.kt`, halved after a try with a prototype.
- Each route is a bar whose parts are as long as they take. Tapping a step of a trip flies to it and dims the others.
- Live buses glide to their new place along the line. They are told apart by the number of the vehicle, which IBB always sent and the app now reads.
- From Android 14 on, the open screen follows the finger during the gesture for "back".
- **Done when:** the checks on a real phone in [OPEN_ITEMS.md](OPEN_ITEMS.md) pass. The feel was approved with a prototype in the browser. The app itself was built and tested without a phone on 26 December 2026, where its real screens were touched and photographed by a test tool.

### 11. Less walking, and stops on the map

- A route used to board at the first stop where the bus could be caught, even if the same bus stopped closer a minute later. Now getting on, getting off and changing each use the stop of the same vehicles that costs the least time and walking.
- Routes are ordered by arrival, walking and changes, not by arrival alone. One more search looks only at stops close by, because the fastest route can hide one with less walking.
- Measured on 191 random trips: walking on the first ride offered went from 19.9 to 15.6 minutes, arrival is about a minute later on average, and a search takes 43 ms instead of 36 on the PC.
- All stops with service are on the map from street level on, on every screen. A tap opens one.
- The first screen notices at once when location is turned on or off, or allowed in Android's settings. Before, it said "turned off" until some later refresh.
- The phone is looked for with all of Android's sources at once (fused, GPS, network), and without a break while the app is open and nothing is known. Before, the app asked one source for 30 seconds and then began again later, which a cold start of GPS does not survive. An exact position is used at once, a rough one after five seconds, and a better one replaces it.
- The offline map loads on the first screen. Before, "Download" led to Settings, which was confusing on the first start.
- **Done when:** the checks on a real phone in [OPEN_ITEMS.md](OPEN_ITEMS.md) pass. Built and tested without a phone on 26 December 2026.

### 12. Fewer changes, and what the first days showed

- Fewer changes come first: each one counts as 15 minutes and no longer as five. Long walks count more, so that they do not take the place of a change. Measured on 1,354 random trips: the route with the fewest changes is first in 69% of them instead of 51%, walking stays at 11.7 minutes, and arrival is 2.5 minutes later on average.
- On a route card only rides are blocks, with an arrow from each part to the next. This replaces the bar whose parts were all blocks. Lines of which any one can be taken stand together, such as "11H / 15H": those that can be caught there and are in time for what follows.
- The map shows which way the phone points, as a light from the blue dot. It works flat in the hand and held upright.
- A tap on "To ..." above an open route searches for another destination.
- The clock for leaving later has 12 hours with AM and PM. All other times stay as they were, with 24 hours.
- Bus stops say "To Üsküdar" and not only "Üsküdar". Stops whose sign only says "Son Durak" (last stop) stay as they are.
- **Done when:** the checks on a real phone in [OPEN_ITEMS.md](OPEN_ITEMS.md) pass. Built and tested without a phone on 26 December 2026.

### 13. Arrive by, and timetables from a route

- One can say when to be somewhere, and the app says when to leave. The search goes backwards from there: for each number of vehicles it finds the latest departure that is in time. The order of the routes has the same weights as before, counted from the departure.
- Measured on 303 random trips against the search forwards: every route was in time, and none was missed. In four, one of the two searches found a slightly better trip, because a bus overtakes another one of its line. Both take about 55 ms on the PC.
- Leave now, leave at and arrive by share one window, with the days as buttons and the time as wheels. "Other day" opens the calendar.
- With "arrive by", the routes renew themselves each minute as with "leave now", and those that have left drop out.
- In an open route, a tap on a line opens its timetable: in the direction of the ride, from the stop where one gets on, and for the day of the trip.
- **Done when:** the checks on a real phone in [OPEN_ITEMS.md](OPEN_ITEMS.md) pass. Built and tested without a phone on 26 December 2026.

### 14. A place at once, and lines that run rarely

- The place of the phone used to take 15 to 20 seconds indoors, with an empty screen until then. Now the search starts beside the loading of the timetable, and the last known place is shown at once, up to two days old. Its dot is grey, and a note on the map says how old it is.
- A rough place from Wi-Fi or phone masts is used at once if it is right to 500 m. If it fits the last known place, that one counts as confirmed. Routes from a place that was not certain correct themselves, and an open route says when it no longer begins where the phone is.
- If "Location Accuracy" is off in Android's settings, only satellites can find the phone. The note says so at once, and a tap on it opens the settings.
- The settings say how long the last search took, because this can only be measured on a real phone.
- Lines that run rarely were hidden: everything that left more than half the travel time before the best route was dropped, and a search for the best does not see them. Now up to two such routes stand below the others: up to 90 minutes away from the best, with no more changes and little walking.
- Measured on 397 random trips: the first route is the same in all of them, none is lost, there are 3.5 cards instead of 3.0, and a search takes 61 ms instead of 33 on the PC. The first screen leaves this out.
- **Done when:** the checks on a real phone in [OPEN_ITEMS.md](OPEN_ITEMS.md) pass. Built and tested without a phone on 26 December 2026.

### 15. The same speed each time

- Finding the phone took long only sometimes. Four causes were in the app: a search with a rough place gave up after 45 seconds, which turned GPS off while it was still finding satellites; coming back to the app went on with the old search and its old positions; after an exact place nothing was heard for two minutes; and a rough place from now was preferred to an exact one from half a minute ago. All four are gone.
- While the app is on the screen, the place is renewed every 5 seconds, and the dot moves along. Lists and routes follow after 50 m, at most every 20 seconds. Without an exact place for a minute, as after the metro, all sources look again. When the app is hidden, it does not listen at all, except while it follows a trip.
- With Wi-Fi off, and Android's search for Wi-Fi networks off too, only masts and satellites are left indoors, even with "Location Accuracy" on. The app now says so, and one tap opens Android's own question about it. Wi-Fi itself stays off.
- The settings list the last ten searches: when, how long, what found the phone, and whether Wi-Fi could help. They hold no place.
- Google's own location library is not used. Nothing showed that it is faster, and it would be one more dependency. The list decides whether to try it.
- **Done when:** the checks on a real phone in [OPEN_ITEMS.md](OPEN_ITEMS.md) pass. Built and tested without a phone on 29 December 2026.

### 16. Live buses in the timetable of a line

- A tap on a bus in an open route leads to its timetable. The map there showed the line without its buses. Now they are on it as in the open route and on the screen of the line: only those in the direction of the timetable, and seen in the last ten minutes. A line above the times says how many there are and how new that is.
- **Done when:** the checks on a real phone in [OPEN_ITEMS.md](OPEN_ITEMS.md) pass. Built and tested without a phone and without IBB on 29 December 2026.

### 17. Useful within seconds, also without an exact place

- Indoors, one search took over 40 seconds, and until then there was only the place from 45 minutes ago. The reasons: Android's "Wi-Fi scanning" was off, which leaves only masts and satellites, and the phone still had an older version of the app. No app can force an exact place there, so it has to be useful before that.
- Phone masts often say "within 1 km". If the last exact place lies in that circle, the dot now stays there, blue, with a circle that shows how far off it can be. Before, the app threw the masts' answer away. Stops and routes start from there at once, and correct themselves when the exact place comes. It takes 2 seconds and no longer 5.
- A rough position makes the last place certain only for 10 minutes. Before, it did so after hours, too.
- If Android may not look for Wi-Fi networks, the first screen says so before it matters, with a button to allow it.
- "Finding you" in the settings records every slow search, also after location was switched off and on, and says how long a search has been going on. The settings end with the version.
- Decided against, for now: looking in the background. Android gives a hidden app a place only about every 30 minutes, for the permission "Allow all the time".
- **Done when:** the checks on a real phone in [OPEN_ITEMS.md](OPEN_ITEMS.md) pass. Built and tested without a phone on 29 December 2026.

## Risks

- The bus timetable ends on 31 December 2026. After that the app keeps using it and says so, until IBB publishes a new one and the builder is run again.
- Some phone makers stop apps in the background, and with them the trip alerts. The notification that stays is the best protection.
- Operator websites can change and break the builder. The older data then takes over for that operator.
- IBB can change or limit its live service. Timetables and routes still work without it.
- The offline map covers 40.90 to 41.27 north and 28.66 to 29.27 east. About a quarter of the stops, such as Silivri, Şile and Gebze, lie outside it and use the online map.
- Photon and BBBike are free services without a guarantee. The app works without both.
- OpenStreetMap's tile servers are for light use: the app identifies itself and caches tiles. Its credit is in Settings under "Sources", not on the map. Before the app is given to others, it must be on the map again, because OpenStreetMap asks for that.

## Not included

Car navigation, fares, accounts, Play Store release, iOS.
