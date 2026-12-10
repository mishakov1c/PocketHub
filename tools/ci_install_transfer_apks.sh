#!/usr/bin/env bash
set -euo pipefail

# Only for the disposable emulator. The production signing key is not used here.
umask 077
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export TEST_KEY_PASSWORD
TEST_KEY_PASSWORD=$(openssl rand -hex 24)
keytool -genkeypair -storetype PKCS12 -keystore "$work/test.p12" \
  -alias migration-test -keyalg RSA -keysize 2048 -validity 2 \
  -dname 'CN=PocketHub migration CI' -storepass:env TEST_KEY_PASSWORD

signer="$ANDROID_HOME/build-tools/36.0.0/apksigner"
sign() {
  "$signer" sign --ks "$work/test.p12" --ks-key-alias migration-test \
    --ks-pass env:TEST_KEY_PASSWORD --out "$work/$1.apk" "$2"
  "$signer" verify "$work/$1.apk"
}
sign target app/build/outputs/apk/debug/app-debug.apk
sign test app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb install "$work/target.apk"
adb install -t "$work/test.apk"
