#!/usr/bin/env bash
set -euo pipefail

serial="${1:?emulator serial required}"
target_package="${2:?target package required}"
test_package="${3:?instrumentation package required}"
runner="${4:?instrumentation runner required}"
method="${5:?exact test method required}"
campaign_token="${6:?campaign token required}"
evidence="${7:?evidence directory required}"
expected_method='app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#scheduleAlarmBeforeHostPermissionRevocation'
permission='android.permission.POST_NOTIFICATIONS'
activity_component="$target_package/app.serea.android.tasks.TasksActivity"
main_activity_component="$target_package/app.serea.android.MainActivity"
probe_action='app.serea.android.tasks.ACTION_TASK_DEADLINE'
probe_tag='SereaTaskPermRevoke'
warning='期限時刻の通知が無効です。許可すると、この端末でローカル通知を受け取れます。省電力中は遅れる場合があります。'
task_title='Synthetic permission-revocation deadline'
permission_button='通知を許可'
receiver_marker='Local task deadline alarm received; notification delivery is currently unavailable.'

[[ "${GITHUB_ACTIONS:-}" == true && "${SEREA_DISPOSABLE_CI_EMULATOR:-}" == 1 ]]
[[ "$serial" =~ ^emulator-[0-9]+$ ]]
[[ "$target_package" == 'app.serea.android.isolated' ]]
[[ "$test_package" == 'app.serea.android.isolated.test' ]]
[[ "$runner" == 'app.serea.android.SereaIsolatedAndroidJUnitRunner' ]]
[[ "$method" == "$expected_method" ]]
[[ "$campaign_token" =~ ^[A-Za-z0-9-]{1,120}$ ]]
mkdir -p "$evidence"

alarm_is_pending() {
  local dump="$1" action="$2"
  printf '%s\n' "$dump" | python3 "$GITHUB_WORKSPACE/tools/android_pending_alarm.py" "$action"
}

check_permission() {
  local phase="$1" package_dump state
  if ! package_dump="$(adb -s "$serial" shell dumpsys package "$target_package" 2>&1 | tr -d '\r')"; then
    printf 'query_failed=dumpsys package failed during %s\n' "$phase" >> "$evidence/permission-state.txt"
    echo 'Android package permission-state query failed.' >&2
    return 1
  fi
  printf '%s\n' "$package_dump" > "$evidence/package-dump-$phase.txt"
  if ! state="$(printf '%s\n' "$package_dump" | python3 -B "$GITHUB_WORKSPACE/tools/android_package_permission_state.py" --user-id 0 "$permission" 2>&1)"; then
    printf 'query_failed=%s\n' "$state" >> "$evidence/permission-state.txt"
    echo 'Android runtime permission state was absent or ambiguous.' >&2
    return 1
  fi
  printf '%s\n' "$state"
}

receiver_delivery_count() {
  local log count
  log="$(adb -s "$serial" logcat -d -s SereaTaskReminder:I 2>&1 | tr -d '\r')"
  count="$(grep -Fc "$receiver_marker" <<< "$log" || true)"
  printf '%s\n' "${count:-0}"
}

adb -s "$serial" shell pm grant "$target_package" "$permission" \
  | tee "$evidence/permission-grant.txt"
permission_before="$(check_permission before-instrumentation)"
printf 'before_instrumentation=%s\n' "$permission_before" > "$evidence/permission-state.txt"
[[ "$permission_before" == granted ]]
receiver_count_before="$(receiver_delivery_count)"
printf 'receiver_blocked_count_before=%s\n' "$receiver_count_before" > "$evidence/receiver-baseline.txt"

set +e
adb -s "$serial" shell am instrument -w \
  -e sereaCampaignToken "$campaign_token" \
  -e listener app.serea.android.SereaInstrumentationLifecycleListener \
  -e class "$method" "${test_package}/${runner}" \
  > "$evidence/instrumentation.txt" 2>&1
instrumentation_status=$?
set -e
if ! python3 "$GITHUB_WORKSPACE/tools/verify_android_instrumentation_result.py" \
  "$instrumentation_status" "$evidence/instrumentation.txt"; then
  echo "Exact permission-revocation setup did not report one passing test: $method" >&2
  exit 1
fi

probe_log="$(adb -s "$serial" logcat -d -s "${probe_tag}:I" 2>&1 | tr -d '\r')"
printf '%s\n' "$probe_log" > "$evidence/task-probe-marker.txt"
probe_marker="$(printf '%s\n' "$probe_log" | grep -Eo 'TASK_PREPARED_ID=[A-Za-z0-9_-]+;DEADLINE_EPOCH_MS=[0-9]+' | tail -n 1 || true)"
[[ -n "$probe_marker" ]] || { echo 'Synthetic alarm marker is absent from the isolated test log.' >&2; exit 1; }
task_id="${probe_marker#TASK_PREPARED_ID=}"
task_id="${task_id%%;*}"
deadline_ms="${probe_marker##*DEADLINE_EPOCH_MS=}"
[[ "$task_id" =~ ^[A-Za-z0-9_-]{1,64}$ && "$deadline_ms" =~ ^[0-9]{13}$ ]]
deadline_seconds=$((deadline_ms / 1000))

alarm_before="$(adb -s "$serial" shell dumpsys alarm 2>&1 | tr -d '\r')"
printf '%s\n' "$alarm_before" > "$evidence/alarm-before-revoke.txt"
alarm_is_pending "$alarm_before" "$probe_action" || {
  echo 'The host could not find the one-shot synthetic alarm before permission revocation.' >&2
  exit 1
}

# Instrumentation completion terminates the target package. Start the exported launcher from
# the host so a real app process is alive immediately before the OS revokes its runtime grant.
adb -s "$serial" shell am start -W -n "$main_activity_component" > "$evidence/main-activity-before-revoke.txt" 2>&1
grep -q 'Status: ok' "$evidence/main-activity-before-revoke.txt"
pid_before=''
for _ in $(seq 1 20); do
  pid_before="$(adb -s "$serial" shell pidof "$target_package" 2>/dev/null | tr -d '\r' | awk '{print $1}' || true)"
  [[ "$pid_before" =~ ^[0-9]+$ ]] && break
  sleep 1
done
[[ "$pid_before" =~ ^[0-9]+$ ]] || {
  echo 'The host-launched isolated app process was not alive before permission revocation.' >&2
  exit 1
}
adb -s "$serial" shell input keyevent 3
printf 'pid_before_revoke=%s\n' "$pid_before" > "$evidence/process-death.txt"
alarm_after_launch="$(adb -s "$serial" shell dumpsys alarm 2>&1 | tr -d '\r')"
printf '%s\n' "$alarm_after_launch" > "$evidence/alarm-after-launch-before-revoke.txt"
alarm_is_pending "$alarm_after_launch" "$probe_action" || {
  echo 'Launching the app did not preserve the synthetic one-shot alarm before revocation.' >&2
  exit 1
}

device_now="$(adb -s "$serial" shell date +%s | tr -d '\r')"
[[ "$device_now" =~ ^[0-9]+$ ]]
if (( deadline_seconds <= device_now + 20 )); then
  echo 'Insufficient deadline margin to perform a bounded permission-revocation observation.' >&2
  exit 1
fi

adb -s "$serial" shell pm revoke "$target_package" "$permission" \
  | tee "$evidence/permission-revoke.txt"
permission_after="$(check_permission after-revoke)"
printf 'after_revoke=%s\n' "$permission_after" >> "$evidence/permission-state.txt"
[[ "$permission_after" == denied ]]

process_gone=0
for _ in $(seq 1 20); do
  current_pids="$(adb -s "$serial" shell pidof "$target_package" | tr -d '\r' || true)"
  if ! grep -Eq "(^|[[:space:]])${pid_before}([[:space:]]|$)" <<< "$current_pids"; then
    process_gone=1
    printf 'pid_after_revoke=%s\nold_pid_gone=true\n' "${current_pids:-none}" >> "$evidence/process-death.txt"
    break
  fi
  sleep 1
done
[[ "$process_gone" == 1 ]] || {
  printf 'pid_after_revoke=%s\nold_pid_gone=false\n' "$current_pids" >> "$evidence/process-death.txt"
  echo 'Android did not terminate the pre-revoke target process.' >&2
  exit 1
}

# Permission changes must not silently cancel the alarm; keep it pending until its due time.
pre_deadline_watchdog=$((SECONDS + 120))
deadline_reached=0
while (( SECONDS < pre_deadline_watchdog )); do
  current_alarm="$(adb -s "$serial" shell dumpsys alarm 2>&1 | tr -d '\r')"
  if ! alarm_is_pending "$current_alarm" "$probe_action"; then
    printf '%s\n' "$current_alarm" > "$evidence/alarm-before-deadline.txt"
    echo 'The synthetic alarm disappeared before its scheduled deadline.' >&2
    exit 1
  fi
  device_now="$(adb -s "$serial" shell date +%s | tr -d '\r')"
  [[ "$device_now" =~ ^[0-9]+$ ]]
  if (( device_now >= deadline_seconds )); then
    deadline_reached=1
    break
  fi
  sleep 2
done
[[ "$deadline_reached" == 1 ]] || {
  echo 'The emulator clock did not reach the scheduled deadline within the 120-second guard.' >&2
  exit 1
}

# setAndAllowWhileIdle is inexact. Observe one bounded 180-second window after due time.
# Receiver delivery, rather than an AlarmManager summary table, is the event proof because
# dumpsys Alarm Stats retains fired PendingIntent tags after the active alarm is gone.
receiver_deadline=$((SECONDS + 180))
receiver_count_after="$receiver_count_before"
receiver_log=''
while (( SECONDS < receiver_deadline )); do
  receiver_log="$(adb -s "$serial" logcat -d -s SereaTaskReminder:I 2>&1 | tr -d '\r')"
  receiver_count_after="$(grep -Fc "$receiver_marker" <<< "$receiver_log" || true)"
  receiver_count_after="${receiver_count_after:-0}"
  if (( receiver_count_after > receiver_count_before )); then
    break
  fi
  sleep 2
done
printf '%s\n' "$receiver_log" > "$evidence/receiver-delivery-log.txt"
alarm_after_dispatch="$(adb -s "$serial" shell dumpsys alarm 2>&1 | tr -d '\r')"
printf '%s\n' "$alarm_after_dispatch" > "$evidence/alarm-after-dispatch.txt"
[[ "$receiver_count_after" -eq $((receiver_count_before + 1)) ]] || {
  echo 'The OS receiver did not record exactly one permission-blocked delivery in the bounded window.' >&2
  exit 1
}
receiver_delivery_delta=$((receiver_count_after - receiver_count_before))
sleep 2

permission_after_alarm="$(check_permission after-alarm)"
[[ "$permission_after_alarm" == denied ]]
notification_dump="$(adb -s "$serial" shell dumpsys notification --noredact 2>&1 | tr -d '\r')"
printf '%s\n' "$notification_dump" > "$evidence/notification-state.txt"
if grep -Fq "$task_id" <<< "$notification_dump"; then
  echo 'The revoked-permission task ID appeared in the system notification dump.' >&2
  exit 1
fi
printf 'task_id=%s\npermission=%s\nalarm_dispatched=true\nreceiver_blocked_deliveries=%s\nactive_notification=false\n' \
  "$task_id" "$permission_after_alarm" "$receiver_delivery_delta" > "$evidence/os-delivery-result.txt"

# Relaunch the app screen only after the alarm receiver has run under denied permission.
# Direct component start avoids navigating through Chat/Core and exercises the real Tasks UI.
set +e
adb -s "$serial" shell am start -W -n "$activity_component" > "$evidence/tasks-activity-after-revoke.txt" 2>&1
activity_status=$?
set -e
if [[ "$activity_status" -ne 0 ]] || ! grep -q 'Status: ok' "$evidence/tasks-activity-after-revoke.txt"; then
  # Some system builds deny shell launches of non-exported activities. Fall back to
  # the exported launcher and click the real Tasks destination through accessibility.
  adb -s "$serial" shell am start -W -n "$main_activity_component" > "$evidence/main-activity-after-revoke.txt" 2>&1
  grep -q 'Status: ok' "$evidence/main-activity-after-revoke.txt"
  nav_deadline=$((SECONDS + 30))
  tapped=0
  while (( SECONDS < nav_deadline )); do
    adb -s "$serial" shell uiautomator dump /sdcard/serea-task-permission-revoke-ui.xml > "$evidence/uiautomator-dump.txt" 2>&1 || true
    adb -s "$serial" shell cat /sdcard/serea-task-permission-revoke-ui.xml > "$evidence/main-ui-hierarchy.xml" 2>/dev/null || true
    tap_coordinates="$(python3 - "$evidence/main-ui-hierarchy.xml" <<'PY'
import re
import sys
import xml.etree.ElementTree as ET

try:
    root = ET.parse(sys.argv[1]).getroot()
except (OSError, ET.ParseError):
    raise SystemExit(1)
for node in root.iter():
    if node.get("text") != "タスク" and node.get("content-desc") != "タスク":
        continue
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    if match:
        left, top, right, bottom = map(int, match.groups())
        print((left + right) // 2, (top + bottom) // 2)
        raise SystemExit(0)
raise SystemExit(1)
PY
    )" || true
    if [[ "$tap_coordinates" =~ ^[0-9]+[[:space:]][0-9]+$ ]]; then
      read -r tap_x tap_y <<< "$tap_coordinates"
      adb -s "$serial" shell input tap "$tap_x" "$tap_y"
      tapped=1
      break
    fi
    sleep 2
  done
  [[ "$tapped" == 1 ]] || { echo 'The exported app shell did not expose its Tasks navigation item.' >&2; exit 1; }
fi

remote_hierarchy='/sdcard/serea-task-permission-revoke-ui.xml'
ui_found=0
ui_deadline=$((SECONDS + 30))
while (( SECONDS < ui_deadline )); do
  adb -s "$serial" shell uiautomator dump "$remote_hierarchy" > "$evidence/uiautomator-dump.txt" 2>&1 || true
  if adb -s "$serial" shell cat "$remote_hierarchy" > "$evidence/ui-hierarchy.xml" 2>/dev/null \
    && grep -Fq "$warning" "$evidence/ui-hierarchy.xml" \
    && grep -Fq "$task_title" "$evidence/ui-hierarchy.xml" \
    && grep -Fq "$permission_button" "$evidence/ui-hierarchy.xml"; then
    ui_found=1
    break
  fi
  sleep 2
done
adb -s "$serial" shell rm -f "$remote_hierarchy"
[[ "$ui_found" == 1 ]] || {
  echo 'Relaunched Tasks UI did not expose the notification-permission warning.' >&2
  exit 1
}
permission_after_resume="$(check_permission after-resume)"
[[ "$permission_after_resume" == denied ]]
pid_after_resume="$(adb -s "$serial" shell pidof "$target_package" | tr -d '\r' | awk '{print $1}')"
[[ "$pid_after_resume" =~ ^[0-9]+$ ]] || {
  echo 'The isolated app process was not alive after relaunching Tasks.' >&2
  exit 1
}
printf 'after_resume=%s\npid_after_resume=%s\n' "$permission_after_resume" "$pid_after_resume" >> "$evidence/permission-state.txt"
printf 'warning_visible=true\nprocess_restarted=true\n' >> "$evidence/os-delivery-result.txt"
echo 'PASS: real runtime-permission revocation killed the isolated app; its inexact alarm dispatched without posting, and the warning returned after relaunch.'
