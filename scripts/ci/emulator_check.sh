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

# The instrumented tests, all of them or the one class asked for.
test_args=()
if [ -n "${TEST_CLASS:-}" ]; then
  test_args+=("-Pandroid.testInstrumentationRunnerArguments.class=$TEST_CLASS")
fi
./gradlew :app:connectedGithubDebugAndroidTest "${test_args[@]}"
test_status=$?

# The app as a person first sees it: install, launch, and capture what is on screen.
adb install -r "$APK"
adb logcat -c
adb shell monkey -p "$PACKAGE" -c android.intent.category.LAUNCHER 1
sleep 15
shot 01-launch
sleep 15
shot 02-after-30s
adb shell uiautomator dump /sdcard/window.xml >/dev/null 2>&1 && adb pull /sdcard/window.xml "$OUT/02-after-30s-window.xml" >/dev/null || true
adb logcat -d > "$OUT/logcat.txt" || true

if adb shell pidof "$PACKAGE" >/dev/null; then
  echo "App is running after launch."
else
  echo "::error::The app is not running 30 seconds after launch; see logcat.txt in the artifact."
  test_status=1
fi

exit "$test_status"
