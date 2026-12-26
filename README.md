# f-maps

Public transport in Istanbul on Android: live IETT buses, and routes by bus, metro, Marmaray and
ferry, with changes. The phone does everything itself; there is no server.

See [PLAN.md](PLAN.md) for the decisions, data sources and known limits.

## Install

1. On the phone, turn on developer options and USB debugging, and connect it.
2. Run `adb install -r f-maps.apk`

Or copy that file to the phone and open it.

## Build

On Windows, this runs the tests and writes `f-maps.apk` to the project folder:

```
.\build-apk.cmd
```

Needs JDK 17 or newer and the Android SDK (platform 36). The script uses the JDK in
`%USERPROFILE%\android-build\jdk` if there is one, otherwise `JAVA_HOME`. Put the SDK folder in
`local.properties` as `sdk.dir=...`. On other systems, run
`./gradlew testDebugUnitTest assembleRelease`; the result is in `app/build/outputs/apk/release/`.

The result is signed with this computer's debug key. A build from another computer has another key,
so Android asks you to uninstall the old app first.

## Update the timetables

Needs Python 3, no packages, and an internet connection in Turkey.

```
.\build-apk.cmd --refresh
```

Then install again. To rebuild only the timetable, run `python tools/build.py`; without `--refresh`
it reuses earlier downloads from `tools/cache`. The same script also renews the list of places and the
shape of the sea, and the streets for walking; for those alone, run `python tools/places.py`,
`python tools/sea.py` or `python tools/streets.py`. The streets need no connection to İBB. They come
from one file of about 175 MB, and take a few minutes.

Do this when IBB publishes a new bus timetable (the current one ends on 31 December 2026), when the
ferries change season, and when a line opens or closes.

Read the script's output: a line starting with `!!` means that a source failed and older data was
used for it. Without the tracks, metro and Marmaray are drawn as straight lines and the metrobüs less
exactly; without the bus roads, buses are drawn straight. Run the script again without `--refresh` to
retry only what failed. If something looks broken, the script stops and
leaves the old file as it was.

Marmaray and M11 intervals are typed in by hand in `tools/rail.py`, because TCDD does not publish
departure times openly. Change them there when TCDD announces new ones.

## Layout

| Path | Holds |
|---|---|
| `tools/` | The timetable builder: one file per source, `model.py` for the file format |
| `app/src/main/assets/network.bin` | The built timetable, with the tracks and roads that the lines follow |
| `app/src/main/assets/places.bin` | Streets, hospitals, shops and other places for the search box |
| `app/src/main/assets/sea.bin` | The shape of the sea, which the offline map lacks |
| `app/src/main/assets/streets.bin` | The streets that people can walk along |
| `app/src/main/assets/quiet-*.xml` | How the offline map looks, light and dark |
| `app/src/main/java/app/fmaps/core/` | Timetable reader, route search, live bus reader, and the sums behind the motion (`Motion.kt`). No Android code |
| `app/src/main/java/app/fmaps/MainActivity.kt` | The screens: what is in the panel, in the box and on the map |
| `app/src/main/java/app/fmaps/Sheet.kt`, `TopBox.kt` | The panel, and the box at the top |
| `app/src/main/java/app/fmaps/MapView.kt`, `Tiles.kt`, `OfflineMap.kt` | The map, its tiles, and the offline map |
| `app/src/main/java/app/fmaps/Ui.kt`, `Play.kt` | Rows, buttons and signs; how long movements take |
| `app/src/test/` | Tests, including real journeys on the built timetable |

## Data

Bus, metro and live data, and the roads of bus lines: İBB Açık Veri and Metro İstanbul. Ferry times: Şehir Hatları, Turyol,
Dentur. Map, places and streets (extract by OpenStreetMap France): © OpenStreetMap contributors. Offline map: BBBike, drawn with Mapsforge (LGPL 3).
Online place search: Photon by komoot. Icons: Material Icons (Apache 2.0).
