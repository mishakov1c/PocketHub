#!/usr/bin/env bash
# Exact UI proof on synthetic Android emulator; no user profiles.
set -euo pipefail
pkg=dev.mishakov.pockethub.release.dev
user_id=$(adb shell am get-current-user | tr -d '\r')
[[ "$user_id" == 0 ]] # isolated CI emulator owner
mkdir -p build/ui-screenshots/home-centered
restore() {
  adb shell settings --user "$user_id" put system font_scale 1.0
  adb shell wm size 720x1440
  adb shell wm density 360
  adb shell cmd uimode night yes
}
trap restore EXIT
run_case() {
  local name="$1" size="$2" scale="$3" theme="$4" variant="$5" expected_width="$6"
  local dir="home-centered-$name"
  local timer=false
  if [[ "$name" == "360-dark" || "$name" == "430-light" ]]; then timer=true; fi
  echo "Checking $name: user=$user_id width=$expected_width font_scale=$scale mode=$theme variant=$variant"
  adb shell wm density 360
  adb shell wm size "$size"
  adb shell settings --user "$user_id" put system font_scale "$scale"
  adb shell cmd uimode night "$theme"
  adb shell am force-stop --user "$user_id" "$pkg"
  adb shell am instrument -w -r --user "$user_id" -e captureScreenshots true -e screenshotDirectory "$dir" \
    -e homeGeometryOnly true -e homeGeometryWithTimer "$timer" -e homeVariant "$variant" -e homeFontScale "$scale" -e homeWidthDp "$expected_width" \
    -e class 'dev.mishakov.pockethub.ReminderOccurrenceUiTest#allHomeModuleTilesKeepEqualSlotsAndSettings' \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "build/$dir.txt"
  cat "build/$dir.txt"
  grep -F 'OK (1 test)' "build/$dir.txt"
  adb shell -T cat "/sdcard/Android/data/$pkg/files/$dir/home-grid-all-five.png" > "build/ui-screenshots/home-centered/$name.png"
  if [[ "$timer" == "true" ]]; then
    for state in active paused; do
      adb shell -T cat "/sdcard/Android/data/$pkg/files/$dir/home-grid-timer-$state.png" > "build/ui-screenshots/home-centered/$name-timer-$state.png"
    done
  fi
  python3 - "$name" "$timer" <<'PYTEST'
import sys
from pathlib import Path
names = [sys.argv[1]] + ([sys.argv[1]+"-timer-"+state for state in ("active", "paused")] if sys.argv[2]=="true" else [])
for name in names:
    data = Path("build/ui-screenshots/home-centered", name+".png").read_bytes()
    assert data.startswith(b"\x89PNG\r\n\x1a\n") and data.endswith(b"\0\0\0\0IEND\xaeB\x60\x82"), name
PYTEST
}
run_case 360-dark 810x1440 1.0 yes b 360
run_case 430-light 968x1440 1.0 no b 430
run_case 320-dark 720x1440 1.0 yes a 320
run_case 360-large 810x1440 1.3 yes auto 360
run_case 430-extra-large 968x1440 1.4 no a 430

# The actual mixed-overdue/upcoming planner is verified in both themes.
run_planner() {
  local name="$1" size="$2" theme="$3"
  local dir="home-planner-$name"
  adb shell wm density 360
  adb shell wm size "$size"
  adb shell settings --user "$user_id" put system font_scale 1.0
  adb shell cmd uimode night "$theme"
  adb shell am force-stop --user "$user_id" "$pkg"
  adb shell am instrument -w -r --user "$user_id" -e captureScreenshots true -e screenshotDirectory "$dir" \
    -e homeVariant b \
    -e class 'dev.mishakov.pockethub.ReminderOccurrenceUiTest#compactHomeVariantBRealEntryPointsStickyGroupsAndCounters' \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "build/$dir.txt"
  cat "build/$dir.txt"
  grep -F 'OK (1 test)' "build/$dir.txt"
  for state in ordinary overdue-collapsed both-collapsed week-pinned; do
    adb shell -T cat "/sdcard/Android/data/$pkg/files/$dir/compact-b-$state.png" > "build/ui-screenshots/home-centered/planner-$name-$state.png"
    python3 -c 'import sys; from pathlib import Path; d=Path(sys.argv[1]).read_bytes(); assert d.startswith(b"\x89PNG\r\n\x1a\n") and d.endswith(b"\0\0\0\0IEND\xaeB\x60\x82")' "build/ui-screenshots/home-centered/planner-$name-$state.png"
  done
}
run_planner 360-dark 810x1440 yes
run_planner 430-light 968x1440 no
