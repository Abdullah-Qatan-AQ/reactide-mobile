#!/usr/bin/env bash
set +e

artifact_dir=android-qa-artifacts
mkdir -p "$artifact_dir"
adb devices -l > "$artifact_dir/adb-devices.txt" 2>&1

adb install -r android/app/build/outputs/apk/release/app-release.apk
result=$?
if [ "$result" -eq 0 ]; then
  adb shell monkey -p space.manus.reactide.t151989929889717 1
  result=$?
fi
if [ "$result" -eq 0 ]; then
  python3 scripts/android-emulator-qa.py
  result=$?
fi

adb logcat -d > "$artifact_dir/logcat.txt" 2>&1 || true
printf 'runner_exit_status=%s\n' "$result" > "$artifact_dir/status.txt"
exit "$result"
