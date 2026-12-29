# Frostbyte

Ski tracking app for Android (formerly Ski Tracker).

Android app that logs ski days from the phone's own sensors. No account, no cloud, no Play Services.

## What it tracks
- **Runs** and **lifts**, split automatically by altitude (a turn needs a 25 m / 82 ft reversal); climbs that never reach lift speed (about 1 ft/s of height) are tagged "Hiking up". A lift line or a stopped lift doesn't count against that, and a short climb as slow as walking but without footsteps is a magic carpet, so a lift. Lifts go straight and take at least 45 s: a drive isn't one. A walk to or from the car is neither lift nor run. A run goes from the last stop before heading down to the first stop at the bottom; a ride includes the level stretch at both ends. Tuned with the raw log of a full ski day.
- **Vertical** (per run and total), **distance**, **top speed**, **average speed** (moving time only).
- **Time on runs vs lifts**, peak and base altitude.
- **Jumps**: airtime from the accelerometer (freefall followed by a landing impact ≥ 1.6 g), landing g. Only 0.3 s in the air or more counts (`SkiAnalyzer.Config.minAirS`): less is a hop over a bump. Hops from 0.2 s are stored too, so the limit can change for days already recorded.
- **Turns** (estimates): count, left/right, time per turn, radius, rhythm. From the gyroscope, whatever way the phone sits: "up" is the running average of the accelerometer carried through rotations, and a turn is a heading swing of 15° or more that reverses. Skating, lifts and spins are left out by speed, slope and jumps. A jacket pocket follows short turns less well than a trouser pocket. Broken readings are left out, readings handed over late are put back in order (`MotionFeed`), and a sensor that goes quiet is switched on again, with a note on the recording page if that doesn't help (`MotionWatch`).
- **G-force** (estimates): the length of the smoothed force vector. Average and strongest turn, g down each run, hardest bump. 1 g is standing still.
- **Wipeouts** (estimates): a jolt of 2.5 g or more over the smoothed force, while moving at 3 m/s or more, that also stands out from the day's own bumps; then the speed at least halves within 4 s and you stay put for 5 s (`WipeoutDetector`). Count on the day and run screens, a list with time, run, speed and jolt, and a red cross on the map. Worked out from the stored motion slices, so days since 0.15 have them too. Only on runs. Soft falls and ones you get straight up from are missed; a very rough stop can count. Every threshold is a guess until checked with real falls. A stat only: it never alerts anyone.
- **Fatigue trend**: speed, turn force and rhythm of the last third of the day's runs against the first third, evened out for steepness. A performance trend, not a health reading. "Fading" needs two of the three clearly down.
- **Map line**: every GPS fix on runs, with the curve between fixes filled in from the motion sensors to 5 points a second (`TrackFill`). Drawing only: stats and GPX use the real fixes. Falls back to a smooth curve where sensors and GPS disagree.
- **Trail matching**: runs snap to named OpenStreetMap downhill pistes (with difficulty), lifts to aerialways. A run that crosses trails reads "Upper Ridge → Lower Gulch". Piste data is fetched once per day from the Overpass API when you open it, then cached.
- **Preload a resort** (Record tab): search a resort or town on wifi and save it (`Resort`, `ResortStore`). Keeps every lift and trail there (OpenStreetMap: `overpass-api.de`, or its mirror `overpass.private.coffee` when that one is busy; names are looked up there and at Nominatim) and a terrain map with contour lines and steepness, made on the phone from the open Mapzen/AWS elevation tiles (zoom 10–15, close up only around lifts and trails). OpenTopoMap and OpenSnowMap tiles are not preloaded: OpenSnowMap forbids bulk downloads by apps. Without signal the saved resort gives the live lift line check its lifts, days their trail names, and maps their background. Stored in `no_backup/`; survives updates, not uninstalling. Weather still needs signal.
- **First lift**: the time the day's first lift ride began (not its line), on the day screen, also while recording. In the day's own time zone; follows edited segments.
- **Lift vs ski time**: ride time and queue time per lift, time skiing / on lifts / in line / other, and % of the day actually skiing.
- **Season view** (July–June seasons): totals, best runs (fastest, most vertical, longest, biggest air, biggest day), top 5 by speed, and every named trail compared across days (fastest, quickest descent, each run listed).
- **Trail and lift averages** (Season, and a small table on each day): average time and speed per named trail and lift (`Averages`). A run is cut up by the trails it went along, so each gets only its own part. Trail times leave out stops; lift times are the whole ride with stoppages, with the average line beside them. Every lift ride counts once: the ride as a whole picks the lift it fits best, so two lifts side by side don't share one, and a lift the map lacks is listed as that. Average speed is distance over moving time. The time is that of the stretch you do most (about the same height and place on the trail); other passes count for speed only. Under a quarter of your longest pass, or under 100 m, it only crossed the trail and doesn't count. The same name at two ski areas stays two trails.
- **Sound cues** while recording, so you know what the app thinks without touching the phone (Tones / Voice / Off; preview on the home screen):
  | Cue | Sound |
  |---|---|
  | Lift on / off | step up C5→G5 / step down G5→C5 |
  | Ski start | 5 chromatic rising beeps, accelerating |
  | Ski end | slow descending C6 G5 C5 |
  | Walking | fast ba-ba-ba-bump, 700 Hz |
  | Lift line (stopped > 30 s) | two low, quiet 262 Hz beeps |
  | Break (walk → long stop → walk) | quiet low slide down |
  Driven by a separate fast live detector (`LiveClassifier`: climb rate, speed, boot-stride impacts); a few seconds of lag. "Lift line" needs a stop of 30 s within 100 m of where a lift is boarded: lifts come from OpenStreetMap (`LiftArea`, about 30 km around, asked for by a position rounded to 10 km, saved for offline use) and from lifts ridden since recording started. A lift that stops on the way is still the same ride: "lift off" waits for gliding off, the ramp down or steps (or 3 minutes of nothing). Final stats still come from the after-the-fact analysis. Tuned with the raw log of one full ski day.
- **Online backup** (Settings): sign in with a rhysfuller.com account; each day uploads to benpewitt.com when recording ends, and Sync restores days after a reinstall or on a new phone. Server side: `accounts/` in the website repo.
- **Charts and analysis** per day: highlights, track map (runs numbered), speed over the day, runs compared (vertical / top / avg speed / steepest pitch / time), time at speed, vertical by hour. Tap a run for its profile, speed down the run, average and steepest pitch, vertical per minute. Season: vertical and top speed by day, and time down each run on the same trail.
- **Time at speed** (`Insights.speedSpread`): a smooth curve in quarter-mph steps, minutes at each mph (or km/h). The time between two GPS points is shared over the speeds passed through, then smoothed by about 1 mph; the area stays the time skied, from 2 mph to your top speed.
- **Graph zoom**: pinch the altitude, speed, profile or g-force graph; one finger moves it sideways once zoomed, up and down still scrolls the page. Double-tap zooms in or goes back, as does "Full view". Graphs of the same day (or run) zoom together. Detail comes from the full recording, and the height fits what's on screen.
- **Heat map** (Season): each trail coloured by how many different runs went down it, or by your average speed there; tap for runs, speeds, last day and trail name (`HeatGrid`). A run counts once per place however long it stays.
- **Demo data** (Settings or empty Days tab): 5 made-up days at "Demo Peak" with lifts, named trails, lift lines, lunch and jumps (`DemoData` in core). Marked demo, never uploaded.
- GPX export.
- **Send a day to a friend** (day screen): one `.frostbyte` file through Android's share sheet, no account or server (`SharedDay`). It holds the finished day with your segment edits: runs, lifts, turns, jumps, wipeouts, trail names and the track (every point of a run, one per 2 s elsewhere), about 0.1–1 MB. Only from the first lift or run to the last; anything more than 150 m from a run or lift is left out too, so a drive or a trip to town isn't in it. The dialog says so before it goes.
- **Friends' days** (Days > Friends): open the file from the message, through Share, or with "Open a file from a friend". It is checked first (size, counts, every value, checksum) and shown before it's kept. Stored in `files/friends/`, apart from your own days, so it never counts in lists, season, averages or heat map; not in Android's or the online backup. The same day sent again replaces the first.
- **Compare** (`CompareScreen`, `Compare`): a friend's day or another of your own over one of yours. Numbers side by side, both days' runs on one map, a slider that shows where each was, vertical so far, altitude, speed and time at speed on shared graphs, and any two runs against each other by distance from the top. Lined up by time of day when you skied at the same time, otherwise from the first lift; a switch changes it.
- **Edit segments** (day screen): a screen of its own to pick any stretch of the day, drag or nudge its start and end, change it to any state (skiing, lift, lift line, hiking up, walking, standing, break), split it or join it with the one next to it. The neighbour gives or takes the time, so there are no gaps. Saved in the day's `edits.txt` by clock time (`Edits`, `Editing`) and applied on load; the recording is never changed. Not while the day is recording.
- **Raw sensor log** (off by default, home screen switch): full-rate accelerometer + gyroscope (50 Hz), every barometer reading and every GPS fix to `raw.bin.gz` per day, ~20–40 MB. Export from the day's screen; decode with `tools/raw_to_csv.py`. For tuning detectors offline; doesn't change the stats by itself. "Rebuild turns from the raw log" on the day's screen makes the turn and force data again from it (`MotionRebuild`), into `motion-raw.csv` beside the recorded `motion.csv`, and can be undone. On Android 10 and up the same file is also written to `Download/Frostbyte/` while recording (`RawCopy`, `SafeCopy`): on its own thread, forced to storage every 30 s, and kept when the day or the app is deleted. It ends early if the phone has under 400 MB free. The switch works mid-recording too. Settings can delete the app's own raw logs, only on a tap and only those whose every byte is also in `Download/Frostbyte` (`RawStore`).

## How
| Sensor | Rate | Used for |
|---|---|---|
| GPS | 5 Hz requested (1 Hz on phones whose chip caps there) | position, doppler speed, absolute altitude anchor |
| Barometer | averaged to 1 Hz | altitude shape (much smoother than GPS); GPS corrects weather drift via a 20-min rolling-median offset |
| Accelerometer + gyroscope | 50 Hz | jumps, turns, g-force, map line (streamed; jumps and 5 Hz motion slices are stored) |

No barometer → falls back to median-filtered GPS altitude.

**Keeping a recording going** (`Recovery`, `Alerts`): if the app is killed while recording, Android's restart, an alarm, the phone starting up, an update or opening the app starts the next part of the day by itself. After more than 30 minutes, or if the app was closed on purpose, it asks instead. Without "Allow all the time" it can only say that it stopped. A notification with sound tells about Location being off, GPS missing while height changes, a full phone (lines wait in memory and are written once there's room, `LineFile`), and a Stop that may have been forgotten: driving away from the lifts, or 90 minutes without moving (`ForgotStop`). That one only asks; "End day at …" adds a trim that Edit segments can undo. Left on past 4 am, the recording goes on as a new day.

**Season memory** (`DayDigest`): lists and season pages use a small summary per day, kept in `no_backup/digests/` and made again when the day, its edits or the app change. The heat map and segments read run points one day at a time.

**Times** are shown in the zone the day was recorded in (`zone.txt`; days from before 0.22 follow the phone).

**Android's own backup** (`DayBackup`, `DayArchive`) allows 25 MB per app: days go in packed, newest first, turn data last, without raw logs and map tiles. Moving directly to a new phone takes everything.

Raw data is stored as CSV under `files/sessions/<startMs>/` (`gps.csv`, `baro.csv`, `jumps.csv`, `motion.csv`). Recording again on the same date adds a `part-<startMs>/` folder inside that day, analysed by itself and joined on load (`SessionSummary.join`), so the time between counts as nothing. The recording page shows the whole day so far, worked out every 30 s on its own thread; summaries are recomputed on load, so analyzer improvements apply to old days.

## Layout
- `core/` – pure Kotlin analytics (`SkiAnalyzer`, `AirtimeDetector`, `TrailMatcher`, `Overpass`, `Season`, CSV/GPX). Unit-tested against a simulated ski day (noise, weather drift, GPS speed glitch, injected jumps).
- `app/` – Compose UI + foreground recording service (screen-off OK, partial wake lock).

## Build
```
./gradlew :core:test          # no Android SDK needed
./gradlew :app:assembleDebug  # needs Android SDK (ANDROID_HOME or local.properties)
```
CI (`.github/workflows/build.yml`) runs the tests and uploads an installable APK artifact.

## Use
Start at the base, phone in a pocket, screen off. Stop at the end of the day. Stats update every 30 s while recording; the notification shows runs/vert/top speed.
