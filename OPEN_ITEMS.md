# Open items

What is left after the review of 25 December 2026 and the new design of 26 December 2026. Each item says why it matters and what to do next.
See [PLAN.md](PLAN.md) for decisions and data sources.

A tick means built and tested on the computer. The screens still need the check on a phone at the end of this file.

## Soon

- [ ] **Renew the bus timetable.** It ends on 31 December 2026 for all 794 bus lines. The app then says once
  that it has ended and goes on with the old times. Next: when IBB publishes a new one, build with
  `--refresh` and install again.
- [ ] **Test on a real phone** (phase 6). The new design, the trip alerts, and everything else that is new
  since 25 December 2026 have only been built and tested without a phone. Next: go through the list at the
  end of this file.

## For family and friends

- [ ] **Say what is missing.** Trams, funiculars, cable cars, minibuses and dolmuş are not in the app, but it
  never says so. Next: one sentence in "No route found" and in Settings.
- [x] **Arrive by.** The "Leave now" button opens one window: leave now, leave at or arrive by, then the day and the time.
- [ ] **Clearer "Leave now" button.** It looks like it starts something, but opens the window for the time. Next: see
  whether this confuses anyone.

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
- [ ] **Missing crossings.** About 380 pairs of stops on both sides of a highway, such as Silivri Caddesi, have
  no walk between them, because the map has no crossing there. Next: look at the busiest of them and add the
  crossing to OpenStreetMap where there is one.
- [ ] **Speed and hills.** Everyone walks 4.1 km/h, uphill too. Next: a setting for slower walking.

## Map

- [x] **Show which route is drawn.** Its card is tinted, and screen readers say that it is on the map. The route
  that was opened last stays marked and drawn.
- [x] **Tell two bus rides apart.** The second of two rides with the same colour has a much darker shade.

## Accessibility

- [x] **Panel:** screen readers can open and close it with its handle, and each screen says its name. There are no
  tabs any more.
- [x] **Screen readers** hear the live line at about 10, 5 and 2 minutes and when the bus is there. The map
  describes its buses in words.

## Bigger directions

- [x] **Stop first:** the first screen shows stops nearby with what comes next. The search box also finds
  stops and lines. IBB has no arrivals by stop, so at most 12 lines a minute are asked for; the rest show the timetable.
- [x] **Habit first:** saved and recent trips on the first screen, already calculated.
- [x] **Companion:** "Start trip alerts" on an open route follows the trip by GPS and says when to leave, to
  get off and to change. For a later trip, "Remind me" does so 10 minutes before leaving.
- [ ] **Reminders after a restart.** A reminder is lost when the phone restarts. Next: set it again when the
  phone has started, if this happens in practice.

## To check on the phone

The new design first, because everything else is done with it:

1. Tap from the first screen to routes, to a trip, and back twice. Nothing jumps, and the list is where you left it.
2. Drag the panel slowly, then swipe it fast, also from the middle of a list that has been scrolled.
3. Drag and flick the map. It stays under the finger, the panel makes room, and it stops soon. Double tap zooms in.
4. Open a route across the city. No empty map for long, and no stutter. If it stutters, say on which screen.
5. Type in the search with the keyboard open. The last result can be reached.
6. Swipe back slowly from the edge and let go halfway: the screen returns to its place.
7. Watch a busy line for two minutes: its buses glide and do not jump.
8. Turn on "Remove animations", and then a large font: everything can still be read and used.
9. Install without the old app and tap "Download": the first screen stays open and says how far the map is.
10. Drag the map over a busy district at street level: the signs of the stops do not make it stutter. Tap one.
11. Look up routes that you know: they start at the stop that you would choose, and little walking comes first.
12. Turn location off, open the app, and turn it on from the quick settings: "Near you" fills by itself.
    Do it indoors too. If it takes long, the first trip says what helps, and the app goes on looking.
13. Stand on a street that you know and turn around: the light on the blue dot shows where you look, with the phone
    flat and upright. Near metal it can be wrong; moving the phone in an eight helps.
14. Look up routes with changes: the arrows and "11H / 15H" are clear at a glance, and few changes come first.
15. Tap "Leave now", choose "Arrive by" and turn the wheels with a thumb: they are easy to set. Then make one real
    trip that way. You are there some minutes early, and "Remind me" tells you when to leave.
16. Open a route and tap a bus, then Marmaray: the timetable is that of your stop and direction. Back leads to the route.
    Pull the panel of the bus down: its live buses are on the map, and "Other way" changes them.
17. Open the app indoors after an hour: stops and trips are there at once with a grey dot, which turns blue. If the
    note speaks of satellites or Wi-Fi, tap it. Do this about ten times over some days, with Wi-Fi off and Android's
    "Wi-Fi scanning" off and then on. "Finding you" in Settings lists how long each search took.
    While it searches, a blue dot with a circle comes within about 3 seconds, and routes can be planned from there. The
    settings end with "f-maps 1.1" or later; otherwise the phone has an older version.
    Walk with the app open: the dot goes along, and the lists do not jump. Look at the battery after 15 minutes.
18. Look up a trip that a rare line serves: it stands below the others, and not in their place.

Then the rest:

19. Search with "Leave now" and wait two minutes: the times move on and the list does not jump.
20. Open a route and switch the phone between light and dark: the same route is still open.
21. Compare the live line with the bus that really arrives, also for a bus that waits at its first stop.
22. Look at the pin, the walking minutes and the text for a change between stops with the same name.
23. Open the app with location allowed, and once with it refused: the first screen makes sense both times. Compare
   a live minute under "Near you" with the bus that comes.
24. Save a trip, search for two others, close the app and open it again: all three are there with new times.
25. Look at a walk on the map: it follows streets, and nobody is sent through a closed gate or across a highway.
26. Open a route with two buses: they have different colours, and Back shows which route is on the map.
27. Make a whole trip with "Start trip alerts", the phone locked in a pocket, and part of it by metro. Every alert
   can be felt and comes in time. Tap the notification: the trip opens again.
28. Set a reminder for a later trip, lock the phone and wait for it.
29. Turn TalkBack on: the handle opens and closes the panel, each screen says its name, the live line
    does not talk all the time, and the map names its buses.
30. Look at the battery after an hour of trip alerts, and at how long the app takes to start.
