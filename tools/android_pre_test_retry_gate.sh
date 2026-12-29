#!/usr/bin/env bash
# Runs after a failed 16 KB probe. Succeeds, allowing the one retry, only when the
# attempt recorded that system_server died before the test started. Any other
# failure exits non-zero here, which fails the job without a retry.
set -euo pipefail

output="${1:?probe evidence output directory required}"
evidence="$output/runtime-evidence"
first_attempt="$output/runtime-evidence-first-attempt"
decision="$evidence/pre-test-retry-decision.txt"

if [[ -f "$decision" ]]; then cat "$decision"; fi
if [[ -e "$evidence/test-started" ]] || ! grep -Fxqs 'retry=true' "$decision"; then
  echo '::error title=16 KB probe not retried::The failure is not a system_server death before the test started.'
  exit 1
fi
if [[ -e "$first_attempt" ]]; then
  echo '::error title=16 KB probe not retried::A retry was already used.'
  exit 1
fi
mv "$evidence" "$first_attempt"
echo '::warning title=16 KB probe retried::system_server died before the test started. Retrying once on a new emulator. First-attempt evidence: runtime-evidence-first-attempt.'
