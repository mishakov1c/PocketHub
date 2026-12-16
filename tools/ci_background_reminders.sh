#!/usr/bin/env bash
# Dedicated Actions AVD only. Do not run on a phone or an existing debug profile.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$(adb get-serialno)" == emulator-* ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
pkg=dev.mishakov.pockethub.release.dev
report=build/ui-diagnostics/background-reminders.txt
mkdir -p build/ui-diagnostics
test -z "$(adb shell pm list packages "$pkg")"
target=0
runner=0
power=0
restore() {
  # Only remove the two packages installed by this run. Re-enable AVD defaults
  # even on a failed assertion or if the shell was interrupted.
  if (( power )); then
    adb shell cmd deviceidle unforce
    adb shell dumpsys battery reset
    adb shell input keyevent KEYCODE_WAKEUP
    adb shell wm dismiss-keyguard
  fi
  if (( runner )); then adb uninstall "$pkg.test"; fi
  if (( target )); then adb uninstall "$pkg"; fi
}
trap 'set +e; restore' EXIT
# The two independent Gradle invocations can use different temporary debug
# certificates. Reuse the legacy test's isolated signer and verify both APKs;
# never change instrumentation security or use the release signing key.
target=1
runner=1
bash tools/ci_install_transfer_apks.sh

probe() {
  echo "Background reminder stage: $1" | tee -a "$report"
  timeout 90s adb shell am instrument -w -e reminderProbe "$1" \
    -e class dev.mishakov.pockethub.ReminderBackgroundDeviceTest \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "build/reminder-$1.txt"
  cat "build/reminder-$1.txt" >> "$report"
  grep -F 'OK (1 test)' "build/reminder-$1.txt"
}
wait_for_log() {
  local trace
  for (( attempt=0; attempt<${2:-60}; attempt++ )); do
    trace=$(timeout 5s adb shell run-as "$pkg" cat files/reminder-diagnostics.log 2>/dev/null || true)
    if grep -Fq "$1" <<< "$trace"; then
      grep -F "$1" <<< "$trace" | tail -1 | tee -a "$report"
      return
    fi
    sleep 1
  done
  echo "Missing synthetic diagnostic: $1" >&2
  adb shell dumpsys package "$pkg" | grep -E 'stopped=|notLaunched=' >&2 || true
  adb shell cmd jobscheduler get-job-state "$pkg" 8410 >&2 || true
  grep -E 'SYNC_JOB|RECEIVER|ALARM_SET' <<< "$trace" | tail -20 >&2
  return 1
}

probe prepare
# Instrumentation alone is not a user's initial launch. Establish the normal
# precondition once, return Home, and let Android 15 persist the unstopped
# package state (PackageManagerService batches restriction writes for 10 s).
# No Activity is started after reboot; the idle probe checks the new log.
adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER \
  -n "$pkg/dev.mishakov.pockethub.MainActivity"
wait_for_log 'ACTIVITY_RESUME'
adb shell input keyevent KEYCODE_HOME
wait_for_log 'ACTIVITY_STOP'
sleep 15
adb shell dumpsys package "$pkg" | grep -E 'User 0: .*stopped=false notLaunched=false'
adb shell cmd jobscheduler get-job-state "$pkg" 8410
# This job is created by the production Activity only on Home. No scheduler
# command accelerates or executes it. Bound time covers its five-minute delay.
wait_for_log 'SYNC_JOB_HOME auto=true periodic=true' 15
wait_for_log 'SYNC_JOB_CALLBACK id=8412 accepted=true' 360
wait_for_log 'SYNC_JOB_CONFIG_UNAVAILABLE id=8412'
wait_for_log 'SYNC_JOB_FINISHED id=8412 retry=true'
adb shell run-as "$pkg" cat files/reminder-diagnostics.log | awk '
  /ACTIVITY_STOP/ { home=1 }
  /ACTIVITY_RESUME/ { home=0 }
  /SYNC_JOB_CALLBACK id=8412 accepted=true/ { if (home) proved=1 }
  END { exit !proved }
'
echo 'PASS: Android invoked registered follow-up after Home, without opening the app or forcing a job; synthetic credentials unavailable' | tee -a "$report"
# Android 15 may also deliver BOOT_COMPLETED when the newly installed app
# first leaves stopped state. Never count a pre-reboot line or alarm as proof.
adb shell run-as "$pkg" mv files/reminder-diagnostics.log files/before-reboot.log
before=$(adb shell settings get global boot_count | tr -d '\r')
adb reboot
timeout 180s adb wait-for-device
timeout 180s bash -c 'until adb shell getprop sys.boot_completed | grep -q 1; do sleep 1; done'
after=$(adb shell settings get global boot_count | tr -d '\r')
[[ "$before" =~ ^[0-9]+$ && "$after" =~ ^[0-9]+$ && "$after" -gt "$before" ]]
echo "AVD reboot: $before -> $after" | tee -a "$report"
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
wait_for_log 'RECEIVER_FINISHED action=android.intent.action.BOOT_COMPLETED'
# Verify the real registered callback with a deliberately unavailable key.
# Forcing execution is not evidence of autonomous network delivery.
adb shell cmd jobscheduler get-job-state "$pkg" 8410
adb shell cmd jobscheduler run -f "$pkg" 8410
wait_for_log 'SYNC_JOB_CONFIG_UNAVAILABLE id=8410'
wait_for_log 'SYNC_JOB_FINISHED id=8410 retry=true'
power=1
adb shell dumpsys battery unplug
adb shell input keyevent KEYCODE_SLEEP
adb shell cmd deviceidle force-idle deep
adb shell cmd deviceidle get deep | grep -w IDLE
probe idle
restore
trap - EXIT
echo 'PASS: synthetic boot, JobService, screen off + forced idle, create / edit / delete, local alarms' | tee -a "$report"
