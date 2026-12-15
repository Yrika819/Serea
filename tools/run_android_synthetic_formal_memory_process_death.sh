#!/usr/bin/env bash
set -euo pipefail

token="${1:?campaign token required}"
evidence="${2:?evidence directory required}"
[[ "$token" =~ ^[A-Za-z0-9-]{1,120}$ ]]
[[ "${GITHUB_ACTIONS:-}" == true && "${SEREA_DISPOSABLE_CI_EMULATOR:-}" == 1 ]]
source "$(dirname "$0")/assert_disposable_android_emulator.sh"
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 35 ]]
expected_page_size="${SEREA_CLOUD_PROBE_EXPECTED_PAGE_SIZE:-4096}"
case "$expected_page_size" in
  4096|16384) ;;
  *) echo 'Unsupported expected Android page size for formal Memory process-death test.' >&2; exit 2 ;;
esac
observed_page_size="$(adb shell getconf PAGE_SIZE | tr -d '\r')"
printf 'expected_page_size=%s\nobserved_page_size=%s\n' \
  "$expected_page_size" "$observed_page_size" > "$evidence/page-size-preflight.txt"
if [[ "$observed_page_size" != "$expected_page_size" ]]; then
  echo "Formal Memory process-death page-size mismatch: expected $expected_page_size, observed $observed_page_size." >&2
  exit 2
fi
package='app.serea.android.isolated'
receiver="$package/app.serea.android.ProcessDeathHarnessReceiver"
action='app.serea.android.action.PROCESS_DEATH_HARNESS'
run_id="${GITHUB_RUN_ID:?}-${GITHUB_RUN_ATTEMPT:?}"
[[ "$run_id" =~ ^[0-9]+-[0-9]+$ ]]

pid() { adb shell pidof "$package" 2>/dev/null | tr -d '\r' | xargs || true; }

phase() {
  local phase="$1" request_id="formal-${1}-${expected_page_size}-${run_id}" logs broadcast_status=0
  adb shell am broadcast -f 0x20 -n "$receiver" -a "$action" \
    --es phase "$phase" --es token "$token" --es requestId "$request_id" \
    --ei expectedPageSize "$expected_page_size" 2>&1 \
    | sed "s/$token/[REDACTED]/g" > "$evidence/formal-${phase}-broadcast.txt" || broadcast_status=$?
  if grep -Fq 'Failure calling service activity:' "$evidence/formal-${phase}-broadcast.txt"; then
    echo "BROADCAST_DELIVERY_UNCONFIRMED $phase: Android activity service failed during the harness broadcast; refusing to retry an ambiguous phase." >&2
    return 1
  fi
  if [[ "$broadcast_status" != 0 ]]; then
    echo "BROADCAST_DELIVERY_UNCONFIRMED $phase: adb broadcast command exited $broadcast_status; refusing to retry an ambiguous phase." >&2
    return 1
  fi
  for _ in $(seq 1 45); do
    logs="$(adb logcat -d -s SereaProcessDeath:V 2>/dev/null)"
    if grep -F "FAIL:$token:$phase:$request_id:" <<< "$logs" >/dev/null; then
      printf '%s\n' "$logs" | sed "s/$token/[REDACTED]/g" > "$evidence/formal-${phase}-receiver.log"
      echo "FAIL $phase" >&2; return 1
    fi
    if grep -F "PASS:$token:$phase:$request_id" <<< "$logs" >/dev/null; then
      printf '%s\n' "$logs" | sed "s/$token/[REDACTED]/g" > "$evidence/formal-${phase}-receiver.log"
      return 0
    fi
    sleep 1
  done
  printf '%s\n' "$logs" | sed "s/$token/[REDACTED]/g" > "$evidence/formal-${phase}-receiver.log"
  echo "TIMEOUT $phase" >&2; return 1
}

kill_phase() {
  local phase="$1" boundary="$2" before="$3" request_id="formal-${1}-${expected_page_size}-${run_id}" logs receiver_logs receiver_failure='' observed=0 after=''
  [[ "$before" =~ ^[0-9]+$ ]]
  adb shell am broadcast -f 0x20 -n "$receiver" -a "$action" \
    --es phase "$phase" --es token "$token" --es requestId "$request_id" \
    --ei expectedPageSize "$expected_page_size" 2>&1 \
    | sed "s/$token/[REDACTED]/g" > "$evidence/formal-${phase}-broadcast.txt" || true
  for _ in $(seq 1 45); do
    logs="$(adb logcat -d -s SereaFormalMemoryDeath:V 2>/dev/null)"
    if grep -F "BOUNDARY:$boundary:$request_id" <<< "$logs" >/dev/null; then observed=1; break; fi
    receiver_logs="$(adb logcat -d -s SereaProcessDeath:V 2>/dev/null)"
    receiver_failure="$(grep -F "FAIL:$token:$phase:$request_id:" <<< "$receiver_logs" | tail -n 1 || true)"
    [[ -z "$receiver_failure" ]] || break
    sleep 1
  done
  printf '%s\n' "$logs" | sed "s/$token/[REDACTED]/g" > "$evidence/formal-${phase}-boundary.log"
  if [[ "$observed" != 1 ]]; then
    if [[ -n "$receiver_failure" ]]; then
      printf '%s\n' "$receiver_failure" | sed "s/$token/[REDACTED]/g" > "$evidence/formal-${phase}-receiver.log"
      echo "Process-death receiver failure marker observed for $phase; details retained in formal-${phase}-receiver.log" >&2
    else
      echo "No matching process-death receiver failure marker was observed for $phase." >&2
    fi
    echo "Boundary $boundary was not observed" >&2
    return 1
  fi
  for _ in $(seq 1 30); do
    after="$(pid)"
    [[ "$after" != "$before" ]] && break
    sleep 1
  done
  [[ "$after" != "$before" ]] || { echo "Original target PID survived $phase" >&2; return 1; }
  printf 'boundary=%s\nrequest_id=%s\noriginal_pid=%s\nafter_kill_pid=%s\n' \
    "$boundary" "$request_id" "$before" "$after" > "$evidence/${phase}-process-status.txt"
}

phase campaign-consume
current_pid="$(pid)"
[[ "$current_pid" =~ ^[0-9]+$ ]]

kill_phase formal-outbox-seed OUTBOX_NATIVE_COMMITTED_BEFORE_ROOM_ACK "$current_pid"
phase formal-outbox-verify
recovered_pid="$(pid)"
[[ "$recovered_pid" =~ ^[0-9]+$ && "$recovered_pid" != "$current_pid" ]]
printf 'original_pid=%s\nrecovery_pid=%s\n' "$current_pid" "$recovered_pid" > "$evidence/formal-outbox-recovery-status.txt"

claim_seed_pid="$recovered_pid"
kill_phase formal-outbox-claim-seed OUTBOX_CLAIMED_BEFORE_OWNER_AUTH "$claim_seed_pid"
phase formal-outbox-claim-verify
recovered_pid="$(pid)"
[[ "$recovered_pid" =~ ^[0-9]+$ && "$recovered_pid" != "$claim_seed_pid" ]]
printf 'original_pid=%s\nrecovery_pid=%s\n' "$claim_seed_pid" "$recovered_pid" > "$evidence/formal-outbox-claim-recovery-status.txt"

auth_seed_pid="$recovered_pid"
kill_phase formal-outbox-auth-seed OUTBOX_OWNER_AUTHORIZED_BEFORE_NATIVE "$auth_seed_pid"
phase formal-outbox-auth-verify
recovered_pid="$(pid)"
[[ "$recovered_pid" =~ ^[0-9]+$ && "$recovered_pid" != "$auth_seed_pid" ]]
printf 'original_pid=%s\nrecovery_pid=%s\n' "$auth_seed_pid" "$recovered_pid" > "$evidence/formal-outbox-auth-recovery-status.txt"

kill_phase formal-room-delete-seed ROOM_DELETE_INTENT_COMMITTED_BEFORE_RUST "$recovered_pid"
phase formal-room-delete-verify
recovered_pid="$(pid)"
room_delete_seed_pid="$(awk -F= '/^original_pid=/{print $2; exit}' "$evidence/formal-room-delete-seed-process-status.txt")"
if [[ ! "$recovered_pid" =~ ^[0-9]+$ || ! "$room_delete_seed_pid" =~ ^[0-9]+$ || "$recovered_pid" == "$room_delete_seed_pid" ]]; then
  echo "Formal room-delete recovery did not produce a new process after the seed PID." >&2
  exit 1
fi
printf 'recovery_pid=%s\n' "$recovered_pid" > "$evidence/formal-room-delete-recovery-status.txt"

kill_phase formal-rust-delete-seed RUST_TOMBSTONE_COMMITTED_BEFORE_ROOM_ACK "$recovered_pid"
phase formal-rust-delete-verify
final_pid="$(pid)"
rust_delete_seed_pid="$(awk -F= '/^original_pid=/{print $2; exit}' "$evidence/formal-rust-delete-seed-process-status.txt")"
if [[ ! "$final_pid" =~ ^[0-9]+$ || ! "$rust_delete_seed_pid" =~ ^[0-9]+$ || "$final_pid" == "$rust_delete_seed_pid" ]]; then
  echo "Formal Rust-delete recovery did not produce a new process after the seed PID." >&2
  exit 1
fi
printf 'PASS formal Room/Rust outbox and deletion process-death recovery\nfinal_pid=%s\npage_size_bytes=%s\nboundaries=OUTBOX_NATIVE_COMMITTED_BEFORE_ROOM_ACK,OUTBOX_CLAIMED_BEFORE_OWNER_AUTH,OUTBOX_OWNER_AUTHORIZED_BEFORE_NATIVE,ROOM_DELETE_INTENT_COMMITTED_BEFORE_RUST,RUST_TOMBSTONE_COMMITTED_BEFORE_ROOM_ACK\n' \
  "$final_pid" "$expected_page_size" > "$evidence/formal-memory-process-death-status.txt"
