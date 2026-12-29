#!/usr/bin/env bash
# Runs on the emulator inside the Perf measurement workflow.
# Kept in a file because the emulator action runs each line of its `script` input
# as a separate shell, so variables would not survive from one line to the next.
set -euo pipefail

APP_ID="chromahub.rhythm.app.debug"
ACTIVITY="$APP_ID/chromahub.rhythm.app.activities.MainActivity"

echo "=== APKs produced ==="
find app/build/outputs -name '*.apk' -print || true

APK=$(find app/build/outputs -name '*perf*arm64-v8a.apk' -print | head -n 1)
if [ -z "$APK" ]; then APK=$(find app/build/outputs -name '*perf*.apk' -print | head -n 1); fi
if [ -z "$APK" ]; then echo "no APK built"; exit 1; fi
echo "APK: $APK"
echo "SIZE_BYTES: $(stat -c%s "$APK")"

adb install -r "$APK"
adb shell mkdir -p /sdcard/Music
adb push /tmp/music/. /sdcard/Music/ > /dev/null
adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Music > /dev/null || true
sleep 8

echo "=== COLD START ==="
# one warm-up run so the first numbers are not dominated by dexopt and page cache
adb shell am force-stop "$APP_ID" || true
adb shell am start -W -n "$ACTIVITY" > /dev/null 2>&1 || true
sleep 3
for i in 1 2 3 4 5; do
  adb shell am force-stop "$APP_ID" || true
  sleep 2
  adb shell am start -W -n "$ACTIVITY" 2>/dev/null | grep -E "TotalTime|WaitTime" || true
done

echo "=== MEMORY ==="
adb shell dumpsys meminfo "$APP_ID" | grep -E "TOTAL PSS|Java Heap|Native Heap|Graphics" || true

echo "=== JANK ==="
adb shell dumpsys gfxinfo "$APP_ID" reset > /dev/null || true
for i in 1 2 3 4 5 6 7 8; do
  adb shell input swipe 540 1600 540 400 250 || true
  sleep 1
done
adb shell dumpsys gfxinfo "$APP_ID" | grep -E "Total frames|Janky frames|50th percentile|90th percentile|95th percentile|99th percentile" || true

echo "=== LIBRARY SCAN ==="
adb shell pm clear "$APP_ID" || true
adb logcat -c || true
adb shell am start -W -n "$ACTIVITY" > /dev/null 2>&1 || true
sleep 30
adb logcat -d | grep -iE "Starting library refresh|refreshMusicData|library refresh|Scan complete|scan finished" | tail -20 || true

echo "=== DONE ==="
