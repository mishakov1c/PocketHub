#!/usr/bin/env bash
set -euo pipefail
d="$(mktemp -d "$RUNNER_TEMP/pw010-tls.XXXXXX")"
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=PW010 synthetic CI-only' -keyout "$d/key.pem" -out "$d/cert.pem" >/dev/null 2>&1
pin="$(openssl x509 -in "$d/cert.pem" -outform DER | sha256sum | cut -d' ' -f1)"
python3 tools/ci_pw010_fixture.py --cert "$d/cert.pem" --key "$d/key.pem" &
server=$!
trap 'kill "$server" 2>/dev/null || true; rm -rf "$d"' EXIT
sleep 1
kill -0 "$server"
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
mkdir -p build
adb shell am instrument -w -e pw010Pin "$pin" -e class dev.mishakov.pockethub.MediaPcTlsDeviceTest dev.mishakov.pockethub.release.dev.test/androidx.test.runner.AndroidJUnitRunner > build/pw010-tls-test.txt
cat build/pw010-tls-test.txt
grep -F 'OK (1 test)' build/pw010-tls-test.txt
