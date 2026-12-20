#!/usr/bin/env bash
# GitHub-hosted CI only. Never point it at a workstation or a personal device.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]]
export ANDROID_SERIAL=emulator-5554
adb="$ANDROID_HOME/platform-tools/adb"
"$ANDROID_HOME/emulator/emulator" -avd qa_api35 -port 5554 -no-window -no-audio -no-snapshot -gpu swiftshader_indirect -no-boot-anim >"$RUNNER_TEMP/emulator.log" 2>&1 &
emu=$!
trap 'kill "$emu" 2>/dev/null || true' EXIT
deadline=$((SECONDS + 480))
while [[ "$("$adb" -s "$ANDROID_SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" != 1 ]]; do
  (( SECONDS < deadline )) && kill -0 "$emu" || { echo "Disposable AVD failed to boot"; exit 1; }
  sleep 3
done
# An unexpected attached device is a hard stop, even though adb commands also pin the emulator serial.
devices=$("$adb" devices | awk 'NR > 1 && NF {print $1 ":" $2}')
[[ "$devices" == "$ANDROID_SERIAL:device" ]]
"$adb" -s "$ANDROID_SERIAL" shell input keyevent 82
if [[ "${1:-}" == --release-smoke ]]; then
  [[ $# -eq 2 && -f "$2" ]]
  app=dev.local.yandexmusiclite.amoled
  [[ -z "$("$adb" -s "$ANDROID_SERIAL" shell pm list packages "$app" | tr -d '\r')" ]]
  "$adb" -s "$ANDROID_SERIAL" install "$2"
  result=$("$adb" -s "$ANDROID_SERIAL" shell am start -W -n "$app/com.korenskoy.yandexmusic.MainActivity" | tr -d '\r')
  grep -qx 'Status: ok' <<<"$result"
  [[ -n "$("$adb" -s "$ANDROID_SERIAL" shell pidof "$app")" ]]
  sleep 5
  [[ -n "$("$adb" -s "$ANDROID_SERIAL" shell pidof "$app")" ]]
  echo 'Synthetic minified Release installed on a clean AVD and remained running after cold launch. No account or real-device validation.'
  exit 0
fi
pkg=com.korenskoy.yandexmusic
cases=(
  "$pkg.AndroidAutoBrowseInstrumentedTest#installedApkDeclaresAutoMediaAndPlatformBrowserListsFourSections"
  "$pkg.AndroidAutoBrowseInstrumentedTest#downloadedEpisodesPlaySeekPauseAndSwitchViaBrowser"
  "$pkg.PodcastLegacyOfflineDeviceTest#existingOfflineBytesAndGuidArePreservedWithoutAnImporter"
)
./gradlew --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest
shopt -s nullglob
apk=(app/build/outputs/apk/debug/*.apk)
test_apk=(app/build/outputs/apk/androidTest/debug/*.apk)
[[ ${#apk[@]} -eq 1 && ${#test_apk[@]} -eq 1 ]]
# Install once only on the newly created CI AVD; no reinstall or data clear between phases.
"$adb" -s "$ANDROID_SERIAL" install -t "${apk[0]}"
"$adb" -s "$ANDROID_SERIAL" install -t "${test_apk[0]}"
app=dev.local.yandexmusiclite.amoled
runner="$app.test/androidx.test.runner.AndroidJUnitRunner"
"$adb" -s "$ANDROID_SERIAL" shell pm list instrumentation | grep -F "$runner"
run_arg_cases() {
  local classes_arg="$1" report="$2"
  shift 2
  "$adb" -s "$ANDROID_SERIAL" shell am instrument -w -r -e class "$classes_arg" "$@" "$runner" > "$report"
  python3 qa/ci/require-instrument.py "$report" "$classes_arg"
}
classes=$(IFS=,; echo "${cases[*]}")
run_arg_cases "$classes" "$RUNNER_TEMP/smoke.status" -e autoFixture true
speed="$pkg.PodcastRelease194DeviceTest#speedSurvivesProcessRestart"
run_id=$(date +%s)
run_arg_cases "$speed" "$RUNNER_TEMP/speed-write.status" -e speedPhase write -e qaRun "$run_id"
"$adb" -s "$ANDROID_SERIAL" shell am force-stop "$app"
run_arg_cases "$speed" "$RUNNER_TEMP/speed-read.status" -e speedPhase read -e qaRun "$run_id"
