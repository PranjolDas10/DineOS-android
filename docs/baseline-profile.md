# Baseline profile

`app/src/main/baseline-prof.txt` tells the system which classes and methods to compile ahead of
time, so the first screens do not start in the interpreter. `androidx.profileinstaller` installs it
on first launch (Play also ships it at install).

## Re-recording it

The profile has to name the app's classes as written, and R8 renames them, so it is recorded from
the `capture` build type (the `benchmark` build without R8). R8 maps the rules onto its own names
when it builds the real release.

1. `./gradlew assembleCapture` and `adb install -r app/build/outputs/apk/capture/app-capture.apk`
2. Start the app a few times, then walk the main flows: Today (scroll), Scan, Count (open a
   sheet), Orders, More, Customers, Schedule, Recipes, Alerts. Do not change data.
3. `adb shell cmd package dump-profiles dev.dineos.app`, then pull
   `/data/misc/profman/dev.dineos.app-primary.prof.txt` (the emulator image is not rootable, but
   this file is world-readable).
4. `python scripts/baseline-profile.py <that file> app/src/main/baseline-prof.txt dev/dineos` (the last argument keeps only the app's own code: AndroidX ships and merges its own profiles)

A Gradle macrobenchmark module (`androidx.baselineprofile`) would do 1-4 in one command. It was not
tried: this app is on AGP 9.5 and the plugin's support for it was not verified. Worth a try later.

## Measuring cold start

`./gradlew assembleBenchmark` (R8, no debugger, debug key, dev API over http), install it, then for
each run `am force-stop`, `am start -W` and read `TotalTime`; "Fully drawn" in logcat comes from
`reportFullyDrawn` (Today's list is on screen). `adb shell cmd package compile -f -m speed-profile`
after `INSTALL_PROFILE` is what the system does later on its own.
