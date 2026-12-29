#!/usr/bin/env bash
# Keeps only the Zygote lines of an emulator logcat file, so nothing else (such as
# a campaign token) reaches the uploaded evidence, then removes the raw file.
set -euo pipefail

raw="${1:?raw emulator logcat path required}"
saved="${2:?destination path required}"
source "$(dirname "$0")/android_pre_test_retry.sh"

if [[ ! -f "$raw" ]]; then
  echo 'No emulator logcat was captured.'
  exit 0
fi
mkdir -p "$(dirname "$saved")"
grep -aE "$SEREA_ZYGOTE_LINE" "$raw" > "$saved" || true
rm -f "$raw"
echo "Saved $(wc -l < "$saved") Zygote lines to $(basename "$saved")."
grep -aE 'System server process [0-9]+ has been created|Exit zygote because system server' "$saved" || true
