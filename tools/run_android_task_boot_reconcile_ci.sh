#!/usr/bin/env bash
set -euo pipefail

serial="${1:?emulator serial required}"
target_package="${2:?target package required}"
test_package="${3:?instrumentation package required}"
runner="${4:?instrumentation runner required}"
seed_method="${5:?exact seed test method required}"
campaign_token="${6:?campaign token required}"
evidence="${7:?evidence directory required}"
expected_seed='app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#seedSyntheticAlarmForHostReboot'
action='app.serea.android.tasks.ACTION_TASK_DEADLINE'

[[ "${GITHUB_ACTIONS:-}" == true && "${SEREA_DISPOSABLE_CI_EMULATOR:-}" == 1 ]]
[[ "$serial" =~ ^emulator-[0-9]+$ ]]
[[ "$target_package" == 'app.serea.android.isolated' ]]
[[ "$test_package" == 'app.serea.android.isolated.test' ]]
[[ "$runner" == 'app.serea.android.SereaIsolatedAndroidJUnitRunner' ]]
[[ "$seed_method" == "$expected_seed" ]]
[[ "$campaign_token" =~ ^[A-Za-z0-9-]{1,120}$ ]]
mkdir -p "$evidence"

api="$(adb -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')"
page_size="$(adb -s "$serial" shell getconf PAGE_SIZE | tr -d '\r')"
[[ "$api" == 35 && "$page_size" == 4096 ]]
printf 'api=%s\npage_size_bytes=%s\nserial=%s\n' "$api" "$page_size" "$serial" > "$evidence/task-boot-preflight.txt"

set +e
adb -s "$serial" shell am instrument -w \
  -e sereaCampaignToken "$campaign_token" \
  -e listener app.serea.android.SereaInstrumentationLifecycleListener \
  -e class "$seed_method" "${test_package}/${runner}" \
  > "$evidence/task-boot-seed-instrumentation.txt" 2>&1
seed_status=$?
set -e
if ! python3 "$GITHUB_WORKSPACE/tools/verify_android_instrumentation_result.py" \
  "$seed_status" "$evidence/task-boot-seed-instrumentation.txt"; then
  echo "Exact task alarm seed did not report exactly one passing test: $seed_method" >&2
  exit 1
fi

seed_log="$(adb -s "$serial" logcat -d -s SereaTaskReboot:I 2>&1 | tr -d '\r')"
printf '%s\n' "$seed_log" > "$evidence/task-boot-seed-marker.txt"
mapfile -t task_ids < <(grep -Eo 'TASK_PREPARED_ID=[A-Za-z0-9_-]+' <<< "$seed_log" | sed 's/^TASK_PREPARED_ID=//')
[[ "${#task_ids[@]}" -eq 1 && "${task_ids[0]}" =~ ^[A-Za-z0-9_-]{1,64}$ ]]
task_id="${task_ids[0]}"
identity="serea://task-deadline/$task_id"

# Confirm the seed instrumentation left the isolated target package started, so
# the system can deliver its real BOOT_COMPLETED manifest broadcast. Avoid relying
# on package-manager shell subcommands that are unavailable on the CI API image.
package_state="$(adb -s "$serial" shell dumpsys package "$target_package" | tr -d '\r')"
printf '%s\n' "$package_state" > "$evidence/package-state-before-reboot.txt"
grep -q 'stopped=false' "$evidence/package-state-before-reboot.txt"

timeout 15s adb -s "$serial" shell dumpsys alarm > "$evidence/pre-reboot-pending-alarm.txt" 2>&1
if ! python3 "$GITHUB_WORKSPACE/tools/android_pending_alarm.py" "$action" --expect-count 1 \
  < "$evidence/pre-reboot-pending-alarm.txt" > "$evidence/pre-reboot-alarm-parse.txt" 2>&1; then
  cat "$evidence/pre-reboot-alarm-parse.txt" >&2
  echo 'The seed did not leave exactly one pending task-deadline action in AlarmManager.' >&2
  exit 1
fi
if ! timeout 15s adb -s "$serial" shell dumpsys activity intents "$target_package" \
  | python3 "$GITHUB_WORKSPACE/tools/android_pending_intent.py" "$target_package" "$action" \
      --identity "$identity" --expect-count 1 > "$evidence/pre-reboot-intent-parse.txt" 2>&1; then
  cat "$evidence/pre-reboot-intent-parse.txt" >&2
  echo 'The seed did not leave exactly one task-ID-bound broadcast PendingIntent.' >&2
  exit 1
fi
pre_uptime="$(adb -s "$serial" shell cat /proc/uptime | awk 'NR==1 {print $1}')"
[[ "$pre_uptime" =~ ^[0-9]+(\.[0-9]+)?$ ]]
activity_before="$(adb -s "$serial" shell dumpsys activity activities 2>&1 | tr -d '\r')"
printf '%s\n' "$activity_before" > "$evidence/activity-before-reboot.txt"
if grep -E 'mResumedActivity|topResumedActivity' <<< "$activity_before" | grep -Fq "$target_package"; then
  echo 'The isolated app had a foreground activity before the reboot probe.' >&2
  exit 1
fi

wait_for_adb_reconnected() {
  local phase="$1" deadline=$((SECONDS + 180)) stable=0 state sdk qemu page
  while (( SECONDS < deadline )); do
    timeout 8s adb -s "$serial" wait-for-device >/dev/null 2>&1 || true
    state="$(timeout 5s adb -s "$serial" get-state 2>/dev/null | tr -d '\r' || true)"
    sdk="$(timeout 5s adb -s "$serial" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
    qemu="$(timeout 5s adb -s "$serial" shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r' || true)"
    page="$(timeout 5s adb -s "$serial" shell getconf PAGE_SIZE 2>/dev/null | tr -d '\r' || true)"
    if [[ "$state" == device && "$sdk" == 35 && "$qemu" == 1 && "$page" == 4096 ]]; then
      stable=$((stable + 1))
      if (( stable >= 3 )); then
        printf 'phase=%s\nstate=%s\napi=%s\nqemu=%s\npage_size_bytes=%s\nstable_samples=%s\n' "$phase" "$state" "$sdk" "$qemu" "$page" "$stable" > "$evidence/adb-state-${phase}.txt"
        return 0
      fi
    else
      stable=0
    fi
    sleep 2
  done
  printf 'phase=%s\nstate=%s\napi=%s\nqemu=%s\npage_size_bytes=%s\n' "$phase" "${state:-unknown}" "${sdk:-unknown}" "${qemu:-unknown}" "${page:-unknown}" > "$evidence/adb-state-${phase}.txt"
  echo "ADB did not reconnect to the expected API 35/4KB emulator during $phase." >&2
  return 1
}

wait_for_stable_boot() {
  local phase="$1" deadline=$((SECONDS + 180)) stable=0 state sdk qemu completed user_state page
  local user_state_errors="$evidence/user-state-stderr-${phase}.txt"
  while (( SECONDS < deadline )); do
    timeout 8s adb -s "$serial" wait-for-device >/dev/null 2>&1 || true
    state="$(timeout 5s adb -s "$serial" get-state 2>/dev/null | tr -d '\r' || true)"
    sdk="$(timeout 5s adb -s "$serial" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
    qemu="$(timeout 5s adb -s "$serial" shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r' || true)"
    completed="$(timeout 5s adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
    page="$(timeout 5s adb -s "$serial" shell getconf PAGE_SIZE 2>/dev/null | tr -d '\r' || true)"
    user_state="$(timeout 5s adb -s "$serial" shell am get-started-user-state 0 2>"$user_state_errors" | tr -d '\r' || true)"
    # Only RUNNING_UNLOCKED passes. The other listed values are normal boot states
    # worth waiting through; anything else means the probe itself is wrong.
    case "$user_state" in
      RUNNING_UNLOCKED|RUNNING_UNLOCKING|RUNNING_LOCKED|BOOTING|'User is not started: 0'|'') ;;
      *)
        printf 'phase=%s\nuser_0_state=%s\n' "$phase" "$user_state" | tee "$evidence/boot-state-${phase}.txt" >&2
        echo "Unexpected output from 'am get-started-user-state 0' during $phase." >&2
        return 1
        ;;
    esac
    if [[ "$state" == device && "$sdk" == 35 && "$qemu" == 1 && "$completed" == 1 && "$page" == 4096 && "$user_state" == RUNNING_UNLOCKED ]]; then
      stable=$((stable + 1))
      if (( stable >= 3 )); then
        printf 'phase=%s\nstate=%s\napi=%s\nqemu=%s\nsys_boot_completed=%s\nuser_0_state=%s\npage_size_bytes=%s\nstable_samples=%s\n' \
          "$phase" "$state" "$sdk" "$qemu" "$completed" "$user_state" "$page" "$stable" \
          > "$evidence/boot-state-${phase}.txt"
        return 0
      fi
    else
      stable=0
    fi
    sleep 2
  done
  printf 'phase=%s\nstate=%s\napi=%s\nqemu=%s\nsys_boot_completed=%s\nuser_0_state=%s\npage_size_bytes=%s\n' \
    "$phase" "${state:-unknown}" "${sdk:-unknown}" "${qemu:-unknown}" \
    "${completed:-unknown}" "${user_state:-unknown}" "${page:-unknown}" \
    | tee "$evidence/boot-state-${phase}.txt" >&2
  cat "$user_state_errors" >&2 || true
  echo "The emulator did not reach three stable, unlocked API 35/4KB boot samples during $phase." >&2
  return 1
}

# PackageManager saves the stopped state some seconds after it changes, and `adb reboot`
# does not flush a pending save. A package that the next boot reads as stopped gets no
# BOOT_COMPLETED, so wait until the file on disk says it is not stopped.
wait_for_saved_unstopped_state() {
  local restrictions='/data/system/users/0/package-restrictions.xml'
  local record="$evidence/package-restrictions-before-reboot.txt"
  local errors="$evidence/package-restrictions-errors.txt"
  local started=$SECONDS deadline=$((SECONDS + 60)) state previous=''
  : > "$record"
  while (( SECONDS < deadline )); do
    state="$(timeout 10s adb -s "$serial" shell abx2xml "$restrictions" - 2>"$errors" \
      | python3 "$GITHUB_WORKSPACE/tools/android_package_stopped_state.py" "$target_package" 2>>"$errors")" \
      || state=unreadable
    if [[ "$state" != "$previous" ]]; then
      printf 'saved_stopped=%s after_seconds=%s\n' "$state" "$((SECONDS - started))" | tee -a "$record"
      previous="$state"
    fi
    [[ "$state" == false ]] && return 0
    sleep 1
  done
  cat "$errors" >&2 || true
  echo "PackageManager did not save stopped=false for $target_package before the reboot (last: $state)." >&2
  return 1
}
wait_for_saved_unstopped_state

set +e
timeout 15s adb -s "$serial" reboot > "$evidence/adb-reboot-command.txt" 2>&1
reboot_status=$?
set -e
if [[ "$reboot_status" -ne 0 && "$reboot_status" -ne 124 ]] && ! grep -Eiq 'device offline|device .*not found|connection.*closed|closed' "$evidence/adb-reboot-command.txt"; then
  echo 'adb reboot failed for a reason other than its expected transport disconnect.' >&2
  exit 1
fi
wait_for_adb_reconnected after-reboot
source "$GITHUB_WORKSPACE/tools/android_emulator_lifecycle.sh"
if ! serea_restart_adbd_and_require_root "$serial" "$evidence/adb-root-after-reboot.txt" 5; then
  cat "$evidence/adb-root-after-reboot.txt" >&2
  exit 1
fi
# A reboot resets the ephemeral guest firewall. Restore the exact loopback-only rules
# before any post-reboot test action; never permit provider/network egress.
for firewall in iptables ip6tables; do
  if ! adb -s "$serial" shell "$firewall" -C OUTPUT -j REJECT; then
    adb -s "$serial" shell "$firewall" -I OUTPUT 1 -j REJECT
  fi
  if ! adb -s "$serial" shell "$firewall" -C OUTPUT -o lo -j ACCEPT; then
    adb -s "$serial" shell "$firewall" -I OUTPUT 1 -o lo -j ACCEPT
  fi
  rules="$(adb -s "$serial" shell "$firewall" -S OUTPUT | tr -d '\r')"
  printf '%s\n' "$rules" > "$evidence/${firewall}-output-after-reboot.txt"
  first_rule="$(printf '%s\n' "$rules" | grep '^-A OUTPUT' | sed -n '1p')"
  second_rule="$(printf '%s\n' "$rules" | grep '^-A OUTPUT' | sed -n '2p')"
  [[ "$first_rule" == '-A OUTPUT -o lo -j ACCEPT' ]]
  case "$second_rule" in
    '-A OUTPUT -j REJECT'|\
    '-A OUTPUT -j REJECT --reject-with icmp-port-unreachable'|\
    '-A OUTPUT -j REJECT --reject-with icmp6-port-unreachable') ;;
    *) echo "Unexpected $firewall post-reboot OUTPUT rule order: $first_rule / $second_rule" >&2; exit 1 ;;
  esac
done
wait_for_stable_boot after-root-firewall

# Recorded for diagnosis only; the alarm proof below decides the result.
adb -s "$serial" shell dumpsys package "$target_package" 2>&1 | tr -d '\r' \
  > "$evidence/package-state-after-reboot.txt" || true
echo "package state after reboot: $(grep -Eo 'stopped=(true|false)' "$evidence/package-state-after-reboot.txt" | head -n 1 || true)"

post_uptime="$(adb -s "$serial" shell cat /proc/uptime | awk 'NR==1 {print $1}')"
[[ "$post_uptime" =~ ^[0-9]+(\.[0-9]+)?$ ]]
if ! awk -v before="$pre_uptime" -v after="$post_uptime" 'BEGIN { exit !(after < before) }'; then
  echo 'The post-reboot uptime did not reset below its pre-reboot value.' >&2
  exit 1
fi
printf 'pre_reboot_uptime_seconds=%s\npost_reboot_uptime_seconds=%s\nactual_reboot_verified=true\n' \
  "$pre_uptime" "$post_uptime" > "$evidence/uptime-reboot-proof.txt"

# Read alarm state and foreground activity before any post-boot app launch.
# The one-use campaign marker is consumed by the seed run; do not re-run instrumentation.
activity_after="$(adb -s "$serial" shell dumpsys activity activities 2>&1 | tr -d '\r')"
printf '%s\n' "$activity_after" > "$evidence/activity-after-reboot-before-alarm-proof.txt"
if grep -E 'mResumedActivity|topResumedActivity' <<< "$activity_after" | grep -Fq "$target_package"; then
  echo 'An isolated app activity was in the foreground before the alarm proof; refusing to count launch-based recovery.' >&2
  exit 1
fi

alarm_deadline=$((SECONDS + 120))
alarm_restored=0
intent_restored=0
while (( SECONDS < alarm_deadline )); do
  timeout 15s adb -s "$serial" shell dumpsys alarm > "$evidence/post-reboot-pending-alarm.txt" 2>&1
  if python3 "$GITHUB_WORKSPACE/tools/android_pending_alarm.py" "$action" --expect-count 1 \
    < "$evidence/post-reboot-pending-alarm.txt" > "$evidence/post-reboot-alarm-parse.txt" 2>&1; then
    alarm_restored=1
    if timeout 15s adb -s "$serial" shell dumpsys activity intents "$target_package" \
      | python3 "$GITHUB_WORKSPACE/tools/android_pending_intent.py" "$target_package" "$action" \
          --identity "$identity" --expect-count 1 > "$evidence/post-reboot-intent-parse.txt" 2>&1; then
      intent_restored=1
      break
    fi
  fi
  sleep 2
done
[[ "$alarm_restored" == 1 && "$intent_restored" == 1 ]] || {
  cat "$evidence/post-reboot-alarm-parse.txt" >&2
  if [[ -f "$evidence/post-reboot-intent-parse.txt" ]]; then
    cat "$evidence/post-reboot-intent-parse.txt" >&2
  else
    echo 'PendingIntent identity was not queried because the AlarmManager action count never matched.' >&2
  fi
  echo 'BOOT_COMPLETED did not restore exactly one task-ID-bound pending alarm before any app launch.' >&2
  exit 1
}

notification_dump="$(timeout 15s adb -s "$serial" shell dumpsys notification 2>&1 | tr -d '\r')"
[[ -n "$notification_dump" ]] || {
  echo 'NotificationManager returned no state for the post-reboot synthetic task check.' >&2
  exit 1
}
notification_lines="$(wc -l <<< "$notification_dump" | tr -d '[:space:]')"
notification_state_evidence="$evidence/notification-state-after-reboot-before-app-launch.txt"
if grep -Fq "tag=$task_id" <<< "$notification_dump"; then
  printf 'query=dumpsys_notification\ntask_id=%s\nactive_task_tag_match=true\n' "$task_id" > "$notification_state_evidence"
  echo 'A notification for the future synthetic task was unexpectedly active after reboot.' >&2
  exit 1
fi
printf 'query=dumpsys_notification\nquery_succeeded=true\noutput_lines=%s\ntask_id=%s\nactive_task_tag_matches=0\n' "$notification_lines" "$task_id" > "$notification_state_evidence"
printf 'result=PASS\nactual_adb_reboot=true\nboot_receiver_alarm_restored_before_app_launch=true\ntask_bound_pending_intent_restored_before_app_launch=true\nuser_0_unlocked=true\napp_activity_launched_before_alarm_proof=false\nnotification_active_for_task=false\npage_size_bytes=4096\ntask_id=%s\ncleanup=parent-harness-uninstall\n' \
  "$task_id" > "$evidence/task-boot-reconcile-result.txt"
