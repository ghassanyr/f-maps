# Open items

What is left after the review of 25 December 2026. Each item says why it matters and what to do next.
See [PLAN.md](PLAN.md) for decisions and data sources.

A tick means built and tested on the computer. The screens still need the check on a phone at the end of this file.

## Soon

- [ ] **Renew the bus timetable.** It ends on 31 December 2026, and then all 794 bus lines are marked as
  approximate. Next: when IBB publishes a new one, build with `--refresh` and install again.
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
- [ ] **A warning that still means something.** Once every bus line is approximate, nobody reads the notice.
  Next: say how old the timetable is, and show it once instead of on every route.
- [ ] **Departure times on the line screen** are those from the moment it was opened. Next: renew them once a
  minute, like the live buses.

## Walking

- [x] **Follow real streets.** Walks were straight lines, even across the Bosphorus. Now they follow the
  streets of OpenStreetMap, on the map and in the minutes.
- [ ] **Missing crossings.** Some stops on both sides of a highway, such as Silivri Caddesi, lost the walk
  between them, because the map has no crossing there. Next: look at the busiest of them and add the
  crossing to OpenStreetMap where there is one.
- [ ] **Speed and hills.** Everyone walks 4.1 km/h, uphill too. Next: a setting for slower walking.

## Map

- [ ] **Show which route is drawn.** The map always shows the first card, without saying so. Next: mark that
  card, or draw the one that is touched.
- [ ] **Tell two bus rides apart.** All buses have the same red. Next: a second shade after a change.

## Accessibility

- [ ] **Active tab** is shown only by its colour. Next: a bar or bold text, and the state for screen readers.
- [ ] **Screen readers** cannot reach buses on the map and do not hear live updates. Next: announce changes of
  the live line, but not every 15 seconds.

## Bigger directions

- [ ] **Stop first:** open with nearby stops and their live arrivals. Today there is no answer to "what is
  coming to this stop?"
- [ ] **Habit first:** saved and recent trips, already calculated.
- [ ] **Companion:** a notification for leaving, changing and getting off, as the phone is mostly in a pocket.

## To check on the phone

1. Search with "Leave now" and wait two minutes: the times move on and the list does not jump.
2. Open a route and switch the phone between light and dark: the same route is still open.
3. Compare the live line with the bus that really arrives, also for a bus that waits at its first stop.
4. Look at the pin, the walking minutes and the text for a change between stops with the same name.
