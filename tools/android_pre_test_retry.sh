#!/usr/bin/env bash
# Records whether a failed probe may be retried once on a new emulator: only when
# system_server died before any test work started. Sourced by the probe script;
# tools/android_pre_test_retry_gate.sh acts on the recorded decision.

# Prints the system_server PID, or "none" when the device answers and no such
# process exists. Fails when the device does not answer.
serea_system_server_pid() {
  local serial="$1" output
  output="$(timeout 10s adb -s "$serial" shell 'pidof system_server; echo serea-probe-done' 2>/dev/null | tr -d '\r')" || return 1
  [[ "$output" == *serea-probe-done ]] || return 1
  output="${output%serea-probe-done}"
  output="${output%$'\n'}"
  if [[ -z "$output" ]]; then
    echo none
  elif [[ "$output" =~ ^[0-9]+$ ]]; then
    echo "$output"
  else
    return 1
  fi
}

serea_record_system_server_baseline() {
  local serial="$1" evidence="$2" pid
  rm -f "$evidence/test-started" "$evidence/pre-test-retry-decision.txt"
  pid="$(serea_system_server_pid "$serial")" || pid=unknown
  printf '%s\n' "$pid" > "$evidence/system-server-baseline.txt"
}

# Once this marker exists, no failure of this attempt is ever retried.
serea_mark_test_started() {
  : > "$1/test-started"
}

# Anything that cannot be established (no baseline PID, silent device) means no retry.
serea_decide_pre_test_retry() {
  local serial="$1" evidence="$2" exit_code="$3"
  local before=unknown after=not_checked retry=false reason
  [[ "$exit_code" != 0 ]] || return 0
  if [[ -f "$evidence/system-server-baseline.txt" ]]; then
    before="$(< "$evidence/system-server-baseline.txt")"
  fi
  if [[ -e "$evidence/test-started" ]]; then
    reason=test_already_started
  elif [[ ! "$before" =~ ^[0-9]+$ ]]; then
    reason=no_baseline_pid
  elif ! after="$(serea_system_server_pid "$serial")"; then
    after=unknown
    reason=device_not_answering
  elif [[ "$after" == "$before" ]]; then
    reason=system_server_unchanged
  else
    retry=true
    reason=system_server_died
  fi
  printf 'retry=%s\nreason=%s\nsystem_server_pid_before=%s\nsystem_server_pid_at_failure=%s\nprobe_exit_code=%s\n' \
    "$retry" "$reason" "$before" "$after" "$exit_code" \
    | tee "$evidence/pre-test-retry-decision.txt" >&2
  return 0
}

# For failures before the probe script installs its full cleanup handler.
serea_record_early_failure() {
  local serial="$1" evidence="$2" exit_code="$3"
  [[ "$exit_code" != 0 ]] || return 0
  serea_decide_pre_test_retry "$serial" "$evidence" "$exit_code"
  timeout 30s adb -s "$serial" logcat -d -v threadtime > "$evidence/logcat.txt" 2>&1 || true
}
