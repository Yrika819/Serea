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
before="$(adb shell pidof "$package" | tr -d '\r' | xargs)"
[[ "$before" =~ ^[0-9]+$ ]]
seed_request="native-native-memory-seed-${run_id}"
# This broadcast intentionally terminates its own isolated target after native save and before Room ack.
adb shell am broadcast -f 0x20 -n "$receiver" -a "$action" \
  --es phase native-memory-seed --es token "$token" --es requestId "$seed_request" \
  2>&1 | sed "s/$token/[REDACTED]/g" > "$evidence/native-seed-broadcast.txt" || true
saved=0
for _ in $(seq 1 45); do
  if adb logcat -d -s SereaNativeDeath:V | grep -F "NATIVE_SAVED:$seed_request" >/dev/null; then saved=1; break; fi
  if adb logcat -d -s SereaProcessDeath:V | grep -F "FAIL:$token:native-memory-seed:$seed_request:" >/dev/null; then break; fi
  sleep 1
done
[[ "$saved" == 1 ]] || { echo 'Native-save boundary not observed' >&2; exit 1; }
for _ in $(seq 1 30); do
  after="$(adb shell pidof "$package" 2>/dev/null | tr -d '\r' | xargs || true)"
  [[ "$after" != "$before" ]] && break
  sleep 1
done
[[ "$after" != "$before" ]] || { echo 'Original target process survived the termination boundary' >&2; exit 1; }
phase native-memory-verify
after_verify="$(adb shell pidof "$package" | tr -d '\r' | xargs)"
[[ "$after_verify" =~ ^[0-9]+$ && "$after_verify" != "$before" ]]
printf 'PASS native-save-before-ack process restart and retry\noriginal_pid=%s\nrecovery_pid=%s\n' "$before" "$after_verify" > "$evidence/native-process-death-status.txt"
