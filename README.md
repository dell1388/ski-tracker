# Ski Tracker

Android app that logs ski days from the phone's own sensors. No account, no cloud, no Play Services.

## What it tracks
- **Runs** and **lifts**, split automatically by altitude (a turn needs a 25 m / 82 ft reversal); slow climbs (hiking/skinning) are tagged separately.
- **Vertical** (per run and total), **distance**, **top speed**, **average speed** (moving time only).
- **Time on runs vs lifts**, peak and base altitude.
- **Jumps**: airtime from the accelerometer (freefall ≥ 0.2 s followed by a landing impact ≥ 1.6 g), landing g.
- **Trail matching**: runs snap to named OpenStreetMap downhill pistes (with difficulty), lifts to aerialways. A run that crosses trails reads "Upper Ridge → Lower Gulch". Piste data is fetched once per day from the Overpass API when you open it, then cached.
- **Lift vs ski time**: ride time and queue time per lift, time skiing / on lifts / in line / other, and % of the day actually skiing.
- **Season view** (July–June seasons): totals, best runs (fastest, most vertical, longest, biggest air, biggest day), top 5 by speed, and every named trail compared across days (fastest, quickest descent, each run listed).
- **Sound cues** while recording, so you know what the app thinks without touching the phone (Tones / Voice / Off; preview on the home screen):
  | Cue | Sound |
  |---|---|
  | Lift on / off | step up C5→G5 / step down G5→C5 |
  | Ski start | 5 chromatic rising beeps, accelerating |
  | Ski end | slow descending C6 G5 C5 |
  | Walking | fast ba-ba-ba-bump, 700 Hz |
  | Lift line (stopped > 30 s) | two low, quiet 262 Hz beeps |
  | Break (walk → long stop → walk) | quiet low slide down |
  Driven by a separate fast live detector (`LiveClassifier`: climb rate, speed, boot-stride impacts); a few seconds of lag. Final stats still come from the after-the-fact analysis. Thresholds are first guesses, to be tuned with raw logs.
- **Online backup** (Settings): sign in with a rhysfuller.com account; each day uploads to benpewitt.com when recording ends, and Sync restores days after a reinstall or on a new phone. Server side: `accounts/` in the website repo.
- GPX export.
- **Raw sensor log** (off by default, home screen switch): full-rate accelerometer + gyroscope (50 Hz), every barometer reading and every GPS fix to `raw.bin.gz` per day, ~20–40 MB. Export from the day's screen; decode with `tools/raw_to_csv.py`. For tuning detectors offline; doesn't change the stats.

## How
| Sensor | Rate | Used for |
|---|---|---|
| GPS | 5 Hz requested (1 Hz on phones whose chip caps there) | position, doppler speed, absolute altitude anchor |
| Barometer | averaged to 1 Hz | altitude shape (much smoother than GPS); GPS corrects weather drift via a 20-min rolling-median offset |
| Accelerometer | 50 Hz | jump detection (streamed; only jumps are stored) |

No barometer → falls back to median-filtered GPS altitude.

Raw data is stored as CSV under `files/sessions/<startMs>/` (`gps.csv`, `baro.csv`, `jumps.csv`); summaries are recomputed on load, so analyzer improvements apply to old days.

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
Start at the base, phone in a pocket, screen off. Stop at the end of the day. Stats update every 10 s while recording; the notification shows runs/vert/top speed.
