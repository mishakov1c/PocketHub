#!/usr/bin/env bash
# Build the ephemeral instrumentation without accessing release credentials.
set -euo pipefail
output=$1
tools="$ANDROID_HOME/build-tools/36.0.0"
platform="$ANDROID_HOME/platforms/android-37.0/android.jar"
work=$(mktemp -d "$RUNNER_TEMP/ph-offline-instrument.XXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir "$work/classes"
cat > "$work/AndroidManifest.xml" <<'EOF'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="dev.mishakov.pockethub.offlinetest">
  <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/>
  <application android:hasCode="true" android:allowBackup="false" android:testOnly="true"/>
  <instrumentation android:name="dev.mishakov.pockethub.offlinetest.OfflineUpgrade" android:targetPackage="dev.mishakov.pockethub.release"/>
</manifest>
EOF
"$tools/aapt" package -f -M "$work/AndroidManifest.xml" -I "$platform" -F "$work/test.apk"
javac --release 8 -cp "$platform" -d "$work/classes" tools/OfflineUpgrade.java
"$tools/d8" --release --min-api 26 --lib "$platform" --output "$work" "$work/classes/dev/mishakov/pockethub/offlinetest/OfflineUpgrade.class"
(cd "$work" && "$tools/aapt" add test.apk classes.dex)
"$tools/zipalign" -f -P 16 4 "$work/test.apk" "$output"
