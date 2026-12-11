#!/usr/bin/env bash
set -euo pipefail

token="${1:?campaign token required}"
evidence="${2:?evidence directory required}"
[[ "$token" =~ ^[A-Za-z0-9-]{1,120}$ ]]
[[ "${GITHUB_ACTIONS:-}" == true && "${SEREA_DISPOSABLE_CI_EMULATOR:-}" == 1 ]]
expected_page_size="${SEREA_CLOUD_PROBE_EXPECTED_PAGE_SIZE:-4096}"
case "$expected_page_size" in
  4096|16384) ;;
  *) echo 'Unsupported expected Android page size; allowed values are 4096 and 16384.' >&2; exit 2 ;;
esac
source "$(dirname "$0")/assert_disposable_android_emulator.sh"
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 35 ]]
[[ "$(adb shell getconf PAGE_SIZE | tr -d '\r')" == "$expected_page_size" ]]
package='app.serea.android.isolated'
receiver="$package/app.serea.android.ProcessDeathHarnessReceiver"
action='app.serea.android.action.PROCESS_DEATH_HARNESS'
run_id="${GITHUB_RUN_ID:?}-${GITHUB_RUN_ATTEMPT:?}-${expected_page_size}"
[[ "$run_id" =~ ^[0-9]+-[0-9]+-(4096|16384)$ ]]

phase() {
  local phase="$1" request_id="native-${1}-${run_id}" logs
  adb shell am broadcast -f 0x20 -n "$receiver" -a "$action" \
    --es phase "$phase" --es token "$token" --es requestId "$request_id" 2>&1 | sed "s/$token/[REDACTED]/g" > "$evidence/native-${phase}-broadcast.txt" || true
  for _ in $(seq 1 45); do
    logs="$(adb logcat -d -s SereaProcessDeath:V 2>/dev/null)"
    if grep -F "FAIL:$token:$phase:$request_id:" <<< "$logs" >/dev/null; then
      printf '%s\n' "$logs" | sed "s/$token/[REDACTED]/g" > "$evidence/native-${phase}-log.txt"
      echo "FAIL $phase" >&2; return 1
    fi
    if grep -F "PASS:$token:$phase:$request_id" <<< "$logs" >/dev/null; then
      printf '%s\n' "$logs" | sed "s/$token/[REDACTED]/g" > "$evidence/native-${phase}-log.txt"
      return 0
    fi
    sleep 1
  done
  printf '%s\n' "$logs" | sed "s/$token/[REDACTED]/g" > "$evidence/native-${phase}-log.txt"
  echo "TIMEOUT $phase" >&2; return 1
}

phase campaign-consume
seed_request="native-native-memory-seed-${run_id}"
# The seed broadcast may relaunch a cached process; capture the PID at the native-save boundary,
# not from the earlier campaign-consume process, which the OS may reclaim under memory pressure.
adb shell am broadcast -f 0x20 -n "$receiver" -a "$action" \
  --es phase native-memory-seed --es token "$token" --es requestId "$seed_request" \
  2>&1 | sed "s/$token/[REDACTED]/g" > "$evidence/native-seed-broadcast.txt" || true
seed_pid=''
seed_log=''
for _ in $(seq 1 45); do
  seed_log="$(adb logcat -d -s SereaNativeDeath:V 2>/dev/null | grep -F "NATIVE_SAVED:$seed_request:" | tail -n 1)" || seed_log=''
  seed_pid="${seed_log##*:}"
  if [[ "$seed_pid" =~ ^[0-9]+$ ]]; then break; fi
  if adb logcat -d -s SereaProcessDeath:V 2>/dev/null | grep -F "FAIL:$token:native-memory-seed:$seed_request:" >/dev/null; then break; fi
  sleep 1
done
[[ "$seed_pid" =~ ^[0-9]+$ ]] || { echo 'Native-save boundary/PID not observed' >&2; exit 1; }
printf '%s\n' "$seed_log" | sed "s/$token/[REDACTED]/g" > "$evidence/native-memory-seed-native-log.txt"
phase native-memory-verify
verify_request="native-native-memory-verify-${run_id}"
recovery_log="$(adb logcat -d -s SereaNativeDeath:V 2>/dev/null | grep -F "NATIVE_RECOVERED:$verify_request:" | tail -n 1)" || recovery_log=''
recovery_pid="${recovery_log##*:}"
[[ "$recovery_pid" =~ ^[0-9]+$ && "$recovery_pid" != "$seed_pid" ]] || {
  echo 'Native memory verification did not report a different recovery process.' >&2
  exit 1
}
printf '%s\n' "$recovery_log" | sed "s/$token/[REDACTED]/g" > "$evidence/native-memory-verify-native-log.txt"
printf 'PASS native-save-before-ack process restart and retry\nseed_pid=%s\nrecovery_pid=%s\n' \
  "$seed_pid" "$recovery_pid" > "$evidence/native-process-death-status.txt"
