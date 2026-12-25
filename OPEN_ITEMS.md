# Open items

What is left after the review of 25 December 2026. Each item says why it matters and what to do next.
See [PLAN.md](PLAN.md) for decisions and data sources.

A tick means built and tested on the computer. The screens still need the check on a phone at the end of this file.

## Soon

- [ ] **Renew the bus timetable.** It ends on 31 December 2026 for all 794 bus lines. The app then says once
  that it has ended and goes on with the old times. Next: when IBB publishes a new one, build with
  `--refresh` and install again.
- [ ] **Test on a real phone** (phase 6). The screens for current routes and catchable buses have only been
  built and tested without a phone. Next: go through the list at the end of this file.

## For family and friends

- [ ] **Say what is missing.** Trams, funiculars, cable cars, minibuses and dolmuş are not in the app, but it
  never says so. Next: one sentence in "No route found" and in Settings.
- [ ] **Clearer "Leave now" button.** It looks like it starts something, but opens a date and a time picker.
  Next: try "+15 min" steps, and add "arrive by".

## Trust

- [ ] **Mark risky changes.** The planner accepts 60 seconds to change, and most bus times are estimates.
  Next: compare planned and real changes on a few trips, then mark short ones.
- [ ] **Warn on unusual days.** Religious holidays, storms that stop ferries, and roadworks all show normal
  times. Next: add the dates of religious holidays; look for a source of ferry cancellations.
- [x] **A warning that still means something.** It says when the timetable ended and how long ago, until it is
  closed with OK. "Approximate" is left for the five lines that always are, and names them.
- [x] **Departure times on the line screen** are renewed once a minute.

## Walking

- [x] **Follow real streets.** Walks were straight lines, even across the Bosphorus. Now they follow the
  streets of OpenStreetMap, on the map and in the minutes.
- [ ] **Missing crossings.** Some stops on both sides of a highway, such as Silivri Caddesi, lost the walk
  between them, because the map has no crossing there. Next: look at the busiest of them and add the
  crossing to OpenStreetMap where there is one.
- [ ] **Speed and hills.** Everyone walks 4.1 km/h, uphill too. Next: a setting for slower walking.

## Map

- [x] **Show which route is drawn.** Its card has a coloured edge and says "On the map". The route that was
  opened last stays marked and drawn.
- [x] **Tell two bus rides apart.** The second of two rides with the same colour has a much darker shade.

## Accessibility

- [x] **Active tab** has a bar above it, and screen readers say that it is selected.
- [x] **Screen readers** hear the live line at about 10, 5 and 2 minutes and when the bus is there. The map
  describes its buses in words.

## Bigger directions

- [x] **Stop first:** the first screen shows stops nearby with what comes next. The Lines tab also finds
  stops. IBB has no arrivals by stop, so at most 12 lines a minute are asked for; the rest show the timetable.
- [x] **Habit first:** saved and recent trips on the first screen, already calculated.
- [ ] **Companion:** a notification for leaving, changing and getting off, as the phone is mostly in a pocket.

## To check on the phone

1. Search with "Leave now" and wait two minutes: the times move on and the list does not jump.
2. Open a route and switch the phone between light and dark: the same route is still open.
3. Compare the live line with the bus that really arrives, also for a bus that waits at its first stop.
4. Look at the pin, the walking minutes and the text for a change between stops with the same name.
