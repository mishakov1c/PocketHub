#!/usr/bin/env bash
set -euo pipefail
serial="$(adb devices | awk '$1 ~ /^emulator-[0-9]+$/ && $2 == "device" {print $1}')"
[[ "$serial" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb -s "$serial" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
profile="${1:?Specify control or saver}"
[[ "$profile" == control || "$profile" == saver ]]
[[ "$(adb -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')" == 35 ]]
mkdir -p build
ca_dir="${RUNNER_TEMP:?}/pockethub-sync-lab-ca"
python3 -B tools/sync_lab/webdav_fixture.py --port 8443 --cert "$ca_dir/lab-server.pem" --key "$ca_dir/lab-server-key.pem" &
fixture_pid=$!
trap 'kill "$fixture_pid" 2>/dev/null || true' EXIT
tls_ready=false
for attempt in {1..30}; do
    if openssl s_client -connect 127.0.0.1:8443 -verify_return_error -verify_ip 127.0.0.1 -CAfile "$ca_dir/lab-ca.pem" </dev/null >/dev/null 2>&1; then
        tls_ready=true
        break
    fi
    kill -0 "$fixture_pid"
    sleep 1
done
[[ "$tls_ready" == true ]]

lab=dev.mishakov.pockethub.release.synclab
baseline=dev.mishakov.pockethub.release.dev
adb -s "$serial" install app/build/outputs/apk/syncLab/app-syncLab.apk
adb -s "$serial" install app/build/outputs/apk/debug/app-debug.apk
adb -s "$serial" install app/build/outputs/apk/androidTest/syncLab/app-syncLab-androidTest.apk
adb -s "$serial" shell pm list packages -U | tr -d '\r' | grep -E "^package:($lab|$baseline) uid:" > build/sync-lab-evidence.txt
test "$(wc -l < build/sync-lab-evidence.txt)" -eq 2
test "$(awk '{print $2}' build/sync-lab-evidence.txt | sort -u | wc -l)" -eq 2
adb -s "$serial" shell am instrument -w -e powerProfile "$profile" -e class dev.mishakov.pockethub.sync.SyncLabExactReminderNotificationTest "$lab.test/androidx.test.runner.AndroidJUnitRunner" | tee -a build/sync-lab-evidence.txt
grep -F 'OK (1 test)' build/sync-lab-evidence.txt
grep -F 'SYNC_LAB_EXACT_NOTIFICATION_PASS job=8411 receiver=true os_active=true notification_id=0 delay_ms=' build/sync-lab-evidence.txt
grep -F "SYNC_LAB_POWER profile=$profile phase=published" build/sync-lab-evidence.txt
grep -F 'SYNC_LAB_SINGLE_POST rows=1 active=1 posts=1' build/sync-lab-evidence.txt
sha256sum app/build/outputs/apk/syncLab/app-syncLab.apk | tee -a build/sync-lab-evidence.txt
