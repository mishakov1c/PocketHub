#!/usr/bin/env bash
# Dedicated, writable, debuggable Android 13 AVD only. Never run on a physical
# phone or reuse this emulator for any other data. Installs a disposable CA into
# the test OS trust store; no APK/production TLS trust settings are modified.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$(adb get-serialno)" == emulator-* ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 33 ]]
[[ "$(adb shell getprop ro.debuggable | tr -d '\r')" == 1 ]]
test -z "$(adb shell pm list packages dev.mishakov.pockethub.release)"
base=${RUNNER_TEMP:?}
work=$(mktemp -d "$base/pockethub-https.XXXXXX")
server=
installed=
cleanup() {
  if [[ -n "$server" ]]; then kill "$server" 2>/dev/null || true; fi
  if [[ -n "$installed" ]]; then adb shell rm -f "$installed" >/dev/null 2>&1 || true; fi
  rm -rf "$work"
}
trap cleanup EXIT
umask 077
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -sha256 \
  -subj '/CN=PocketHub disposable test root/' \
  -addext 'basicConstraints=critical,CA:TRUE' \
  -addext 'keyUsage=critical,keyCertSign,cRLSign' \
  -keyout "$work/ca.key" -out "$work/ca.pem" >/dev/null 2>&1
openssl req -new -newkey rsa:2048 -nodes -sha256 -subj '/CN=10.0.2.2/' \
  -keyout "$work/peer.key" -out "$work/peer.csr" >/dev/null 2>&1
cat > "$work/extensions" <<'EXT'
basicConstraints=critical,CA:FALSE
subjectAltName=IP:10.0.2.2
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
EXT
openssl x509 -req -in "$work/peer.csr" -CA "$work/ca.pem" -CAkey "$work/ca.key" -CAcreateserial \
  -days 1 -sha256 -extfile "$work/extensions" -out "$work/peer.crt" >/dev/null 2>&1
hash=$(openssl x509 -in "$work/ca.pem" -noout -subject_hash_old)
[[ "$hash" =~ ^[a-f0-9]{8}$ ]]
adb root
adb wait-for-device
test "$(adb shell id -u | tr -d '\r')" = 0
# API 33 uses system cacerts, before the Android 14 Conscrypt APEX store.
# Fail closed if this dedicated AVD cannot support a standard adb remount.
remount=$(adb remount 2>&1)
printf '%s\n' "$remount"
if grep -Fq 'Now reboot your device for settings to take effect' <<<"$remount"; then
  boot=$(adb shell cat /proc/sys/kernel/random/boot_id | tr -d '\r')
  adb reboot
  timeout 150 adb wait-for-device
  complete=false
  for i in {1..90}; do
    next=$(adb shell cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r' || true)
    status=$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
    if [[ -n "$next" && "$next" != "$boot" && "$status" == 1 ]]; then complete=true; break; fi
    sleep 1
  done
  [[ "$complete" == true ]]
  adb root
  timeout 45 adb wait-for-device
  test "$(adb shell id -u | tr -d '\r')" = 0
  adb remount
fi
target="/system/etc/security/cacerts/$hash.0"
adb shell test ! -e "$target"
installed="$target"
adb push "$work/ca.pem" "$target"
adb shell chmod 644 "$target"
adb shell restorecon "$target"
adb shell stat "$target" >/dev/null
export PHW_SYNTHETIC_DAV_RECEIPTS="$work/authenticated-receipts"
touch "$PHW_SYNTHETIC_DAV_RECEIPTS"
seed=()
if [[ -n "${PHW_TRACE_CARRIER_DIR:-}" ]]; then seed=(--seed "$PHW_TRACE_CARRIER_DIR"); fi
python3 tools/ci_mock_reminder_webdav.py "${seed[@]}" --cert "$work/peer.crt" --key "$work/peer.key" \
  --receipts "$PHW_SYNTHETIC_DAV_RECEIPTS" &
server=$!
for i in {1..40}; do
  if curl --silent --show-error --fail --max-time 1 --cacert "$work/ca.pem" \
      --connect-to 10.0.2.2:8843:127.0.0.1:8843 \
      --user ci-user:ci-disposable -X PROPFIND -H 'Depth: 1' \
      https://10.0.2.2:8843/fixture/ >/dev/null 2>&1; then break; fi
  sleep .25
done
curl --silent --show-error --fail --max-time 4 --cacert "$work/ca.pem" \
  --connect-to 10.0.2.2:8843:127.0.0.1:8843 \
  --user ci-user:ci-disposable -X PROPFIND -H 'Depth: 1' \
  https://10.0.2.2:8843/fixture/ >/dev/null
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
if [[ -n "${PHW_TRACE_CARRIER_DIR:-}" ]]; then
  adb install app/build/outputs/apk/debug/app-debug.apk
  adb install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
  adb shell appops set dev.mishakov.pockethub.release.dev SCHEDULE_EXACT_ALARM allow
  adb shell pm grant dev.mishakov.pockethub.release.dev android.permission.POST_NOTIFICATIONS
  mkdir -p build/safe-trace
  adb shell am instrument -w -e class dev.mishakov.pockethub.SafeCloudCarrierDeviceTest \
    dev.mishakov.pockethub.release.dev.test/androidx.test.runner.AndroidJUnitRunner | tee build/safe-trace/device.txt
  grep -F 'OK (1 test)' build/safe-trace/device.txt
  adb exec-out run-as dev.mishakov.pockethub.release.dev cat files/ci-safe-cloud-trace.txt > build/safe-trace/android.txt
  cp "$PHW_TRACE_CARRIER_DIR/pc-trace.txt" build/safe-trace/windows.txt
else
  python3 tools/ci_verify_signed_reminder_binding.py "$@"
fi
