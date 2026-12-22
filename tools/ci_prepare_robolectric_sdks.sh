#!/usr/bin/env bash
# Robolectric downloads these SDK jars itself rather than through Gradle.
# Fetch serially with retries before testing; 429/5xx otherwise fail entire test classes.
set -euo pipefail
repo="$HOME/.m2/repository/org/robolectric/android-all-instrumented"
for version in 8.1.0-robolectric-4611349-i7 13-robolectric-9030017-i7 15-robolectric-13954326-i7; do
  dir="$repo/$version"
  mkdir -p "$dir"
  file="android-all-instrumented-$version.jar"
  if [[ -s "$dir/$file" && -s "$dir/$file.sha512" ]] &&
    (cd "$dir"; printf '%s  %s\n' "$(cat "$file.sha512")" "$file" | sha512sum --check); then
    continue
  fi
  # Both hosts are Maven Central endpoints; verify the jar against Central's SHA-512.
  for host in https://repo.maven.apache.org/maven2 https://repo1.maven.org/maven2; do
    url="$host/org/robolectric/android-all-instrumented/$version/$file"
    if curl --fail --location --retry 4 --retry-all-errors --retry-max-time 180 --connect-timeout 20 --max-time 180 "$url.sha512" -o "$dir/$file.sha512.tmp" &&
       curl --fail --location --retry 4 --retry-all-errors --retry-max-time 180 --connect-timeout 20 --max-time 180 "$url" -o "$dir/$file.tmp" &&
       (cd "$dir"; printf '%s  %s\n' "$(cat "$file.sha512.tmp")" "$file.tmp" | sha512sum --check); then
      mv "$dir/$file.tmp" "$dir/$file"
      mv "$dir/$file.sha512.tmp" "$dir/$file.sha512"
      break
    fi
  done
  (cd "$dir"; printf '%s  %s\n' "$(cat "$file.sha512")" "$file" | sha512sum --check)
done
