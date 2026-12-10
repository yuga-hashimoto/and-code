#!/usr/bin/env bash
# Runs on a booted emulator (see .github/workflows/emulator-check.yml): the instrumented tests,
# then the app launched by hand, with screenshots and a logcat saved under build/emulator.
set -uo pipefail

OUT=build/emulator
SHOTS="$OUT/screenshots"
PACKAGE=com.yugahashimoto.andcode
APK=app/build/outputs/apk/github/debug/app-github-debug.apk
mkdir -p "$SHOTS"

shot() {
  adb exec-out screencap -p > "$SHOTS/$1.png" || echo "screenshot $1 failed"
}

adb wait-for-device
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard || true
# A freshly booted emulator often shows "Pixel Launcher isn't responding" while it settles. That
# system dialog sits over the app and breaks every Compose test, so hide crash and ANR dialogs,
# give the system a moment, and close any dialog that is already up.
adb shell settings put global hide_error_dialogs 1 || true
sleep 20
adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1 || true
adb shell input keyevent KEYCODE_HOME

# The instrumented tests, all of them or the one class asked for. Run with `am instrument` on the
# APKs the workflow already built, not through Gradle's connected-test task: that task resolves its
# own device-provider dependencies at run time, and a rate-limited Maven Central failed the job.
TEST_APK=app/build/outputs/apk/androidTest/github/debug/app-github-debug-androidTest.apk
# -g grants the runtime permissions up front, so no permission prompt sits over the app.
adb install -r -g "$APK"
adb install -r -g "$TEST_APK"
instrument_args=(-w -r)
if [ -n "${TEST_CLASS:-}" ]; then
  instrument_args+=(-e class "$TEST_CLASS")
fi
adb shell am instrument "${instrument_args[@]}" "$PACKAGE.test/androidx.test.runner.AndroidJUnitRunner" \
  | tee "$OUT/instrumented-tests.txt"
# `am instrument` exits 0 even when tests fail; its own summary says how they went.
if grep -q '^OK (' "$OUT/instrumented-tests.txt"; then
  test_status=0
else
  echo "::error::Instrumented tests did not all pass; see instrumented-tests.txt in the artifact."
  grep -E '^(FAILURES!!!|Tests run:|INSTRUMENTATION_(RESULT|CODE|FAILED|STATUS: stack))' "$OUT/instrumented-tests.txt" | head -20
  # A crashed process leaves no stack in the instrumentation output; the crash buffer has it.
  echo "Crash log:"
  adb logcat -d -b crash | tail -80 || true
  test_status=1
fi

# The app as a person first sees it: a clean launch, and what is on screen.
adb shell am force-stop "$PACKAGE"
adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1 || true
adb logcat -c
adb shell monkey -p "$PACKAGE" -c android.intent.category.LAUNCHER 1
sleep 15
shot 01-launch
sleep 15
shot 02-after-30s
adb shell uiautomator dump /sdcard/window.xml >/dev/null 2>&1 && adb pull /sdcard/window.xml "$OUT/02-after-30s-window.xml" >/dev/null || true
# The words on screen, in the log, so a run can be read without downloading the artifact.
if [ -f "$OUT/02-after-30s-window.xml" ]; then
  echo "Text on screen 30 s after launch:"
  grep -oE '(text|content-desc)="[^"]+"' "$OUT/02-after-30s-window.xml" | head -40 || true
fi
adb logcat -d > "$OUT/logcat.txt" || true

if adb shell pidof "$PACKAGE" >/dev/null; then
  echo "App is running after launch."
else
  echo "::error::The app is not running 30 seconds after launch; see logcat.txt in the artifact."
  test_status=1
fi

exit "$test_status"
