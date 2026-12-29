#!/usr/bin/env bash
# Records whether a failed probe may be retried once on a new emulator: only when
# system_server died before any test work started. Sourced by the probe script;
# tools/android_pre_test_retry_gate.sh acts on the recorded decision.

# A logcat line written by the Zygote tag, in threadtime or brief format.
SEREA_ZYGOTE_LINE='^([0-9]{2}-[0-9]{2} [0-9:.]+ +[0-9]+ +[0-9]+ [VDIWEF] Zygote *: |[VDIWEF]/Zygote *\( *[0-9]+\): )'

# Used only when the probe script never started, so no PID was recorded. Prints
# the PID when the log shows Zygote creating a system_server and that same PID
# terminating. Anything less fails.
serea_zygote_recorded_system_server_death() {
  local log="$1" line message
  local created=' '
  local born='^System server process ([0-9]+) has been created$'
  local died='^Exit zygote because system server \(pid ([0-9]+)\) has terminated$'
  [[ -f "$log" ]] || return 1
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%$'\r'}"
    [[ "$line" =~ $SEREA_ZYGOTE_LINE ]] || continue
    message="${line#"${BASH_REMATCH[0]}"}"
    if [[ "$message" =~ $born ]]; then
      created+="${BASH_REMATCH[1]} "
    elif [[ "$message" =~ $died && "$created" == *" ${BASH_REMATCH[1]} "* ]]; then
      echo "${BASH_REMATCH[1]}"
      return 0
    fi
  done < "$log"
  return 1
}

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
