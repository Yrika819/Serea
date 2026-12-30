#!/usr/bin/env bash
set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
source "$repo_root/tools/gradle_maven429_retry.sh"
run_gradle_with_maven429_retry 3 10 "$PWD" ./gradlew "$@"
