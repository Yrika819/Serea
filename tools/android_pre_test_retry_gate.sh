#!/usr/bin/env bash
# Runs after a failed 16 KB probe. Succeeds, allowing the one retry, only when
# system_server died before the test started. Any other failure exits non-zero
# here, which fails the job without a retry.
#
# If the probe script ran, its recorded decision is the only evidence used. If it
# never started (no baseline and no test marker), the Zygote lines saved from the
# emulator's logcat must show system_server's creation and termination.
set -euo pipefail

output="${1:?probe evidence output directory required}"
evidence="$output/runtime-evidence"
first_attempt="$output/runtime-evidence-first-attempt"
decision="$evidence/pre-test-retry-decision.txt"
zygote_log="$output/emulator-zygote-attempt-1.txt"
source "$(dirname "$0")/android_pre_test_retry.sh"

refuse() {
  echo "::error title=16 KB probe not retried::$1"
  exit 1
}

if [[ -f "$decision" ]]; then cat "$decision"; fi
if [[ -e "$first_attempt" ]]; then
  refuse 'A retry was already used.'
fi
if [[ -e "$evidence/test-started" ]]; then
  refuse 'The test had already started.'
fi
if [[ -e "$evidence/system-server-baseline.txt" ]]; then
  grep -Fxqs 'retry=true' "$decision" ||
    refuse 'The failure is not a system_server death before the test started.'
  mv "$evidence" "$first_attempt"
else
  pid="$(serea_zygote_recorded_system_server_death "$zygote_log")" ||
    refuse 'The probe script never started and the emulator log does not show system_server terminating.'
  mkdir -p "$evidence"
  mv "$evidence" "$first_attempt"
  printf 'retry=true\nreason=system_server_died_before_probe_script\nsystem_server_pid=%s\n' "$pid" \
    | tee "$first_attempt/pre-test-retry-decision.txt"
fi
echo '::warning title=16 KB probe retried::system_server died before the test started. Retrying once on a new emulator. First-attempt evidence: runtime-evidence-first-attempt.'
