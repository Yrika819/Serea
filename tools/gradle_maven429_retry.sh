#!/usr/bin/env bash
# Run a Gradle command with bounded retries only for Maven Central HTTP 429 responses.
# Usage: run_gradle_with_maven429_retry <max-attempts> <base-delay-seconds> <working-dir> <command> [args...]
run_gradle_with_maven429_retry() {
  if (( $# < 4 )); then
    echo 'usage: run_gradle_with_maven429_retry <max-attempts> <base-delay-seconds> <working-dir> <command> [args...]' >&2
    return 2
  fi
  local max_attempts="$1" base_delay="$2" working_dir="$3"
  shift 3
  if [[ ! "$max_attempts" =~ ^[1-9][0-9]*$ || ! "$base_delay" =~ ^[0-9]+$ ]]; then
    echo 'max attempts must be positive and base delay must be non-negative' >&2
    return 2
  fi

  local attempt=1 status log_file
  log_file=$(mktemp) || return
  while :; do
    if (cd "$working_dir" && "$@") >"$log_file" 2>&1; then
      cat "$log_file"
      rm -f "$log_file"
      return 0
    else
      status=$?
    fi
    cat "$log_file" >&2
    if (( attempt >= max_attempts )) || ! grep -Eqi 'Received status code 429|HTTP[[:space:]]+429|status code: 429' "$log_file"; then
      rm -f "$log_file"
      return "$status"
    fi
    echo "Gradle hit Maven HTTP 429; retrying attempt $((attempt + 1))/$max_attempts." >&2
    sleep "$((base_delay * attempt))"
    attempt=$((attempt + 1))
  done
}
