#!/usr/bin/env bash
# Exact UI proof on synthetic Android emulator; no user profiles.
set -euo pipefail
pkg=dev.mishakov.pockethub.release.dev
mkdir -p build/ui-screenshots/home-centered
restore() {
  adb shell settings put system font_scale 1.0
  adb shell wm size 720x1440
  adb shell wm density 360
  adb shell cmd uimode night yes
}
trap restore EXIT
run_case() {
  local name="$1" size="$2" scale="$3" theme="$4" variant="$5"
  local dir="home-centered-$name"
  adb shell wm density 360
  adb shell wm size "$size"
  adb shell settings put system font_scale "$scale"
  adb shell cmd uimode night "$theme"
  adb shell am force-stop "$pkg"
  adb shell am instrument -w -r -e captureScreenshots true -e screenshotDirectory "$dir" \
    -e homeGeometryOnly true -e homeVariant "$variant" \
    -e class 'dev.mishakov.pockethub.ReminderOccurrenceUiTest#allHomeModuleTilesKeepEqualSlotsAndSettings' \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "build/$dir.txt"
  cat "build/$dir.txt"
  grep -F 'OK (1 test)' "build/$dir.txt"
  adb shell -T cat "/sdcard/Android/data/$pkg/files/$dir/home-grid-all-five.png" > "build/ui-screenshots/home-centered/$name.png"
  python3 - "$name" <<'PYTEST'
import sys
from pathlib import Path
data = Path("build/ui-screenshots/home-centered", sys.argv[1]+".png").read_bytes()
assert data.startswith(b"\x89PNG\r\n\x1a\n") and data.endswith(b"\0\0\0\0IEND\xaeB\x60\x82"), sys.argv[1]
PYTEST
}
run_case 360-dark 810x1440 1.0 yes b
run_case 430-light 968x1440 1.0 no b
run_case 320-dark 720x1440 1.0 yes a
run_case 360-large 810x1440 1.3 yes ""
run_case 430-extra-large 968x1440 1.4 no a
