#!/usr/bin/env bash
set -euo pipefail
serial="$(adb devices | awk '$1 ~ /^emulator-[0-9]+$/ && $2 == "device" {print $1}')"
[[ "$serial" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb -s "$serial" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
mkdir -p build
lab=dev.mishakov.pockethub.release.synclab
baseline=dev.mishakov.pockethub.release.dev
adb -s "$serial" install app/build/outputs/apk/syncLab/app-syncLab.apk
adb -s "$serial" install app/build/outputs/apk/debug/app-debug.apk
adb -s "$serial" install app/build/outputs/apk/androidTest/syncLab/app-syncLab-androidTest.apk
adb -s "$serial" shell pm list packages -U | tr -d '\r' | grep -E "^package:($lab|$baseline) uid:" > build/sync-lab-evidence.txt
test "$(wc -l < build/sync-lab-evidence.txt)" -eq 2
test "$(awk '{print $2}' build/sync-lab-evidence.txt | sort -u | wc -l)" -eq 2
adb -s "$serial" shell am instrument -w -e class dev.mishakov.pockethub.sync.SyncLabIsolationTest "$lab.test/androidx.test.runner.AndroidJUnitRunner" | tee -a build/sync-lab-evidence.txt
grep -F 'OK (1 test)' build/sync-lab-evidence.txt
sha256sum app/build/outputs/apk/syncLab/app-syncLab.apk | tee -a build/sync-lab-evidence.txt
