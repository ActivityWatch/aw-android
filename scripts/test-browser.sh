#!/usr/bin/env bash
# Run only on a disposable Android 16 Google APIs emulator with stock Chrome.
set -euo pipefail

# Gradle's connected test task may run on *all* connected devices even when
# adb is scoped via ANDROID_SERIAL. Never configure a second or physical device.
if [[ $(adb devices | awk 'NR > 1 && NF {print $1}') != "$(adb get-serialno)" ]]; then
    echo 'Connect exactly one disposable emulator.' >&2
    exit 1
fi
browser=com.android.chrome
if [[ $(adb shell getprop ro.kernel.qemu) != 1 ]]; then
    echo 'Browser setup requires a disposable emulator.' >&2
    exit 1
fi
if ! adb shell pm list packages -e "$browser" | grep -Fxq "package:$browser"; then
    echo "Missing required browser $browser. Use an API 36 google_apis image." >&2
    exit 1
fi
echo "Android API $(adb shell getprop ro.build.version.sdk), $browser"
adb shell dumpsys package "$browser" | grep 'versionName='

# Skip first-run consent and notification prompts on the fresh CI image.
# The one-time Custom Tab minimize tip can interrupt a visit before Chrome
# reports its title (#495). Keep the fixture on the ordinary browsing path.
adb shell am force-stop "$browser"
adb shell pm grant "$browser" android.permission.POST_NOTIFICATIONS
adb shell 'echo "chrome --disable-fre --no-first-run --disable-default-browser-promo --disable-search-engine-choice-screen --disable-features=IPH_CCTMinimized" > /data/local/tmp/chrome-command-line'
trap 'adb shell am clear-debug-app; adb shell rm -f /data/local/tmp/chrome-command-line' EXIT
adb shell am set-debug-app --persistent "$browser"

reports=mobile/build/outputs/androidTest-results/connected/debug/flavors/standard
rm -f "$reports"/TEST-*.xml
./gradlew connectedStandardDebugAndroidTest --stacktrace \
    -Pandroid.testInstrumentationRunnerArguments.class=net.activitywatch.android.watcher.WebWatcherTest \
    -Pandroid.testInstrumentationRunnerArguments.requiredBrowser="$browser"

# A green Gradle task can mean an assumption skipped a test or the filter
# selected nothing. Require both named methods in this run's JUnit report.
python3 - "$reports" <<'PY'
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

reports = Path(sys.argv[1])
required = {"registerWebActivities", "skipsFocusedAddressBars"}
for report in reports.glob("TEST-*.xml"):
    for test in ET.parse(report).iter("testcase"):
        if test.get("classname") != "net.activitywatch.android.watcher.WebWatcherTest":
            continue
        name = test.get("name")
        if any(test.find(tag) is not None for tag in ("skipped", "failure", "error")):
            raise SystemExit(f"WebWatcherTest.{name} did not pass")
        print(f"WebWatcherTest.{name} passed in {test.get('time')} s")
        required.discard(name)
if required:
    raise SystemExit(f"Missing WebWatcherTest coverage for {sorted(required)}")
PY
