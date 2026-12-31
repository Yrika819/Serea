#!/usr/bin/env bash
set -euo pipefail

method="${SEREA_CLOUD_CORE_METHOD:?SEREA_CLOUD_CORE_METHOD must name one exact allowlisted test method}"
case "$method" in
  'app.serea.android.core.EmbeddedCoreAdapterTest#syntheticLifecycle'|\
  'app.serea.android.core.EmbeddedCoreNativeRaceTest#cancellationLifecycleRaces'|\
  'app.serea.android.tasks.EmbeddedCoreTaskProposalIntegrationTest#approvedProposalIsAddedOnceAndRecordedThroughRealCore'|\
  'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#inexactAlarmReachesTheOsReceiverAndPostsSyntheticNotification'|\
  'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#inexactAlarmOnUserDisabledChannelDoesNotPostAndWarningReturnsOnResume'|\
  'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#systemTimeAndTimezoneChangesRestorePendingAlarm'|\
  'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#scheduleAlarmBeforeHostPermissionRevocation'|\
  'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#seedSyntheticAlarmForHostReboot'|\
  'app.serea.android.EmbeddedCoreCloudChatIntegrationTest#fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage'|\
  'app.serea.android.EmbeddedCoreChatHistoryIntegrationTest#completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply'|\
  'app.serea.android.SyntheticMemoryManagementNativeIntegrationTest#genericMemoryApiSearchDeleteAndForgetUseFreshOwnerCapabilitiesAndDurableGeneration'|\
  'app.serea.android.SyntheticFormalMemoryRuntimeNativeIntegrationTest#formalMemoryApiConsumesRoomOutboxAndSupportsAuthorizedManagement') ;;
  *) echo 'Refusing a method outside the exact CI allowlist.' >&2; exit 2 ;;
esac
mode="${SEREA_CLOUD_PROBE_MODE:-instrumentation}"
case "$mode" in
  instrumentation) ;;
  native-memory-process-death)
    [[ "$method" == 'app.serea.android.EmbeddedCoreChatHistoryIntegrationTest#completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply' ]] || exit 2 ;;
  formal-memory-process-death)
    [[ "$method" == 'app.serea.android.SyntheticFormalMemoryRuntimeNativeIntegrationTest#formalMemoryApiConsumesRoomOutboxAndSupportsAuthorizedManagement' ]] || exit 2 ;;
  task-notification-permission-revoke)
    [[ "$method" == 'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#scheduleAlarmBeforeHostPermissionRevocation' ]] || exit 2 ;;
  task-notification-boot-reconcile)
    [[ "$method" == 'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#seedSyntheticAlarmForHostReboot' ]] || exit 2 ;;
  *) echo 'Refusing unknown Cloud/Core probe mode.' >&2; exit 2 ;;
esac
# One exact second method, only beside the task-proposal gate.
followup="${SEREA_CLOUD_CORE_FOLLOWUP_METHOD:-}"
if [[ -n "$followup" ]]; then
  if [[ "$mode" != instrumentation || \
        "$method" != 'app.serea.android.tasks.EmbeddedCoreTaskProposalIntegrationTest#approvedProposalIsAddedOnceAndRecordedThroughRealCore' || \
        "$followup" != 'app.serea.android.tasks.EmbeddedCoreTaskProposalIntegrationTest#aProposalFromTheChatIsAddedOnceAfterReviewThroughRealCore' ]]; then
    echo 'Refusing a follow-up method outside the exact CI allowlist.' >&2
    exit 2
  fi
fi
expected_page_size="${SEREA_CLOUD_PROBE_EXPECTED_PAGE_SIZE:-4096}"
case "$expected_page_size" in
  4096) profile='api35-4k' ;;
  16384) profile='api35-16k' ;;
  *) echo 'Unsupported expected Android page size; allowed values are 4096 and 16384.' >&2; exit 2 ;;
esac
# #region agent log
debug_run_id=''
if [[ "$mode" == instrumentation && "$expected_page_size" == 16384 && \
      "$method" == 'app.serea.android.SyntheticMemoryManagementNativeIntegrationTest#genericMemoryApiSearchDeleteAndForgetUseFreshOwnerCapabilitiesAndDurableGeneration' ]]; then
  : "${GITHUB_RUN_ID:?GITHUB_RUN_ID is required for the 16 KB memory diagnostic run}"
  : "${GITHUB_RUN_ATTEMPT:?GITHUB_RUN_ATTEMPT is required for the 16 KB memory diagnostic run}"
  debug_run_id="gha-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}-api35-16kb-memory-api"
fi
# #endregion
if [[ "$mode" == task-notification-permission-revoke && "$expected_page_size" != 4096 ]]; then
  echo 'The host permission-revocation probe is restricted to its API 35 / 4KB exact case.' >&2
  exit 2
fi
if [[ "$mode" == task-notification-boot-reconcile && "$expected_page_size" != 4096 ]]; then
  echo 'The host reboot reconciliation probe is restricted to its API 35 / 4KB exact case.' >&2
  exit 2
fi
target_package='app.serea.android.isolated'
test_package='app.serea.android.isolated.test'
runner='app.serea.android.SereaIsolatedAndroidJUnitRunner'
evidence="${SEREA_CLOUD_PROBE_EVIDENCE_DIR:?SEREA_CLOUD_PROBE_EVIDENCE_DIR is required}"
mkdir -p "$evidence"
: "${SEREA_DISPOSABLE_CI_EMULATOR:?only disposable GitHub CI emulators are permitted}"
if [[ "${SEREA_DISPOSABLE_CI_EMULATOR}" != 1 || "${GITHUB_ACTIONS:-}" != true ]]; then
  echo 'Refusing to run outside the disposable GitHub Actions emulator.' >&2
  exit 2
fi

device_output="$(adb devices | awk 'NR > 1 && $2 == "device" { print $1 }')"
devices=()
if [[ -n "$device_output" ]]; then
  while IFS= read -r device; do devices+=("$device"); done <<< "$device_output"
fi
if [[ "${#devices[@]}" -ne 1 || ! "${devices[0]}" =~ ^emulator-[0-9]+$ ]]; then
  echo 'Expected exactly one connected CI emulator.' >&2
  exit 2
fi
serial="${devices[0]}"
adb -s "$serial" wait-for-device
[[ "$(adb -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')" == 35 ]]
[[ "$(adb -s "$serial" shell getconf PAGE_SIZE | tr -d '\r')" == "$expected_page_size" ]]

if [[ "$expected_page_size" == 16384 ]]; then
  # Do not install/run the probe unless the guest has 768 MiB available before any package installation.
  minimum_16kb_available_kb=786432
  if ! memory_info="$(adb -s "$serial" shell cat /proc/meminfo 2>&1 | tr -d '\r')"; then
    printf 'status=NOT_EXECUTED_MEMORY_READ_FAILED\n%s\n' "$memory_info" > "$evidence/memory-preflight.txt"
    echo 'Unable to read guest memory before installing the diagnostic packages.' >&2
    exit 2
  fi
  available_kb="$(printf '%s\n' "$memory_info" | awk '$1 == "MemAvailable:" { print $2; exit }')"
  {
    printf 'page_size_bytes=%s\nminimum_16kb_available_kb=%s\n' "$expected_page_size" "$minimum_16kb_available_kb"
    printf '%s\n' "$memory_info"
  } > "$evidence/memory-preflight.txt"
  if [[ ! "$available_kb" =~ ^[0-9]+$ ]] || (( available_kb < minimum_16kb_available_kb )); then
    printf 'status=NOT_EXECUTED_INSUFFICIENT_MEMORY observed_available_kb=%s\n' "${available_kb:-unavailable}" >> "$evidence/memory-preflight.txt"
    echo "Insufficient 16KB emulator memory before installation: ${available_kb:-unavailable} KiB available; require ${minimum_16kb_available_kb} KiB." >&2
    exit 2
  fi
  printf 'status=PASS observed_available_kb=%s\n' "$available_kb" >> "$evidence/memory-preflight.txt"
fi

source "$GITHUB_WORKSPACE/tools/android_emulator_lifecycle.sh"
if ! serea_restart_adbd_and_require_root "$serial" "$evidence/adb-root.txt" 5; then
  cat "$evidence/adb-root.txt" >&2
  exit 1
fi
for firewall in iptables ip6tables; do
  adb -s "$serial" shell "$firewall" -I OUTPUT 1 -j REJECT
  adb -s "$serial" shell "$firewall" -I OUTPUT 1 -o lo -j ACCEPT
  rules="$(adb -s "$serial" shell "$firewall" -S OUTPUT | tr -d '\r')"
  printf '%s\n' "$rules" > "$evidence/${firewall}-output-before.txt"
  first_rule="$(printf '%s\n' "$rules" | grep '^-A OUTPUT' | sed -n '1p')"
  second_rule="$(printf '%s\n' "$rules" | grep '^-A OUTPUT' | sed -n '2p')"
  [[ "$first_rule" == '-A OUTPUT -o lo -j ACCEPT' ]]
  case "$second_rule" in
    '-A OUTPUT -j REJECT'|\
    '-A OUTPUT -j REJECT --reject-with icmp-port-unreachable'|\
    '-A OUTPUT -j REJECT --reject-with icmp6-port-unreachable') ;;
    *) echo "Unexpected $firewall OUTPUT reject rule: $second_rule" >&2; exit 1 ;;
  esac
done

inventory="$(adb -s "$serial" shell pm list packages | tr -d '\r')"
if printf '%s\n' "$inventory" | grep -Fx -e "package:${target_package}" -e "package:${test_package}"; then
  echo 'Campaign package identity already exists on the supposedly fresh emulator.' >&2
  exit 2
fi
cleanup_needed=0
finish() {
  local result=$?
  trap - EXIT
  set +e
  if [[ "$cleanup_needed" == 1 ]]; then
    for package in "$test_package" "$target_package"; do
      adb -s "$serial" uninstall "$package" >> "$evidence/package-cleanup.txt" 2>&1
      local uninstall_status=$?
      if [[ "$uninstall_status" -ne 0 ]]; then
        if adb -s "$serial" shell pm list packages | tr -d '\r' | grep -Fxq "package:${package}"; then
          result=1
        fi
      fi
      if adb -s "$serial" shell pm list packages | tr -d '\r' | grep -Fxq "package:${package}"; then
        echo "CLEANUP_REJECTED ${package}" >> "$evidence/package-cleanup.txt"
        result=1
      else
        echo "CLEANUP_PASS ${package}" >> "$evidence/package-cleanup.txt"
      fi
    done
  else
    echo 'CLEANUP_NOT_NEEDED_NO_INSTALL_ATTEMPT' > "$evidence/package-cleanup.txt"
  fi
  adb -s "$serial" shell iptables -vnL OUTPUT > "$evidence/iptables-output-after.txt" 2>&1
  adb -s "$serial" shell ip6tables -vnL OUTPUT > "$evidence/ip6tables-output-after.txt" 2>&1
  if [[ -n "${campaign_token:-}" ]]; then
    adb -s "$serial" logcat -d -v threadtime 2>&1 | sed "s/$campaign_token/[REDACTED]/g" > "$evidence/logcat.txt"
  else
    adb -s "$serial" logcat -d -v threadtime > "$evidence/logcat.txt" 2>&1
  fi
  printf 'exit_code=%s\nserial=%s\nprofile=%s\nexpected_page_size=%s\nmode=%s\nmethod=%s\nfollowup=%s\n' \
    "$result" "$serial" "$profile" "$expected_page_size" "$mode" "$method" "$followup" > "$evidence/runtime-summary.txt"
  # #region agent log
  if [[ -n "$debug_run_id" ]]; then
    printf 'SEREA_MEM_PROBE_EVENTS_BEGIN runId=%s\n' "$debug_run_id" >&2
    grep -F 'SereaMemProbe' "$evidence/logcat.txt" >&2 || true
    printf 'SEREA_MEM_PROBE_EVENTS_END runId=%s\n' "$debug_run_id" >&2
  fi
  # #endregion
  exit "$result"
}
trap finish EXIT

target_apk="$GITHUB_WORKSPACE/android/app/build/outputs/apk/isolated/app-isolated.apk"
test_apk="$GITHUB_WORKSPACE/android/app/build/outputs/apk/androidTest/isolated/app-isolated-androidTest.apk"
python3 - "$GITHUB_WORKSPACE/android/app/build/outputs/c09c-cloud-core/provenance.json" "$target_apk" "$test_apk" <<'PY'
import hashlib
import json
import pathlib
import sys

record = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
for artifact, path in ((record["target"], pathlib.Path(sys.argv[2])),
                       (record["instrumentation"], pathlib.Path(sys.argv[3]))):
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    if digest != artifact["sha256"]:
        raise SystemExit(f"APK changed after provenance verification: {path.name}")
expected = {
    "app.serea.android.core.EmbeddedCoreAdapterTest#syntheticLifecycle",
    "app.serea.android.core.EmbeddedCoreNativeRaceTest#cancellationLifecycleRaces",
    "app.serea.android.tasks.EmbeddedCoreTaskProposalIntegrationTest#approvedProposalIsAddedOnceAndRecordedThroughRealCore",
    "app.serea.android.tasks.EmbeddedCoreTaskProposalIntegrationTest#aProposalFromTheChatIsAddedOnceAfterReviewThroughRealCore",
    "app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#inexactAlarmReachesTheOsReceiverAndPostsSyntheticNotification",
    "app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#inexactAlarmOnUserDisabledChannelDoesNotPostAndWarningReturnsOnResume",
    "app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#systemTimeAndTimezoneChangesRestorePendingAlarm",
    "app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#scheduleAlarmBeforeHostPermissionRevocation",
    "app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#seedSyntheticAlarmForHostReboot",
    "app.serea.android.EmbeddedCoreCloudChatIntegrationTest#fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage",
    "app.serea.android.EmbeddedCoreChatHistoryIntegrationTest#completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply",
    "app.serea.android.SyntheticMemoryManagementNativeIntegrationTest#genericMemoryApiSearchDeleteAndForgetUseFreshOwnerCapabilitiesAndDurableGeneration",
    "app.serea.android.SyntheticFormalMemoryRuntimeNativeIntegrationTest#formalMemoryApiConsumesRoomOutboxAndSupportsAuthorizedManagement",
}
if set(record["methods"]) != expected:
    raise SystemExit("Provenance methods differ from the exact Cloud/Core/Memory integration allowlist")
PY
cleanup_needed=1
adb -s "$serial" install --no-streaming "$target_apk" | tee "$evidence/install-target.txt"
adb -s "$serial" install --no-streaming "$test_apk" | tee "$evidence/install-test.txt"
[[ "$(adb -s "$serial" shell pm path "$target_package" | tr -d '\r')" == package:* ]]
[[ "$(adb -s "$serial" shell pm path "$test_package" | tr -d '\r')" == package:* ]]
campaign_token="c09c-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}-$(printf '%s|%s|%s' "$method" "$mode" "$expected_page_size" | sha256sum | cut -c1-10)"
if [[ "$mode" == native-memory-process-death ]]; then
  EXPECTED_API_LEVEL=35 bash "$GITHUB_WORKSPACE/tools/prepare_isolated_instrumentation_target.sh" "$campaign_token" process-death 2>&1 \
    | sed "s/$campaign_token/[REDACTED]/g" > "$evidence/fresh-namespace-seed.txt"
  EXPECTED_API_LEVEL=35 bash "$GITHUB_WORKSPACE/tools/run_android_synthetic_native_process_death.sh" "$campaign_token" "$evidence"
elif [[ "$mode" == formal-memory-process-death ]]; then
  EXPECTED_API_LEVEL=35 bash "$GITHUB_WORKSPACE/tools/prepare_isolated_instrumentation_target.sh" "$campaign_token" process-death 2>&1 \
    | sed "s/$campaign_token/[REDACTED]/g" > "$evidence/fresh-namespace-seed.txt"
  EXPECTED_API_LEVEL=35 bash "$GITHUB_WORKSPACE/tools/run_android_synthetic_formal_memory_process_death.sh" "$campaign_token" "$evidence"
elif [[ "$mode" == task-notification-permission-revoke ]]; then
  EXPECTED_API_LEVEL=35 bash "$GITHUB_WORKSPACE/tools/prepare_isolated_instrumentation_target.sh" "$campaign_token" \
    > "$evidence/fresh-namespace-seed.txt" 2>&1
  EXPECTED_API_LEVEL=35 bash "$GITHUB_WORKSPACE/tools/run_android_task_permission_revoke_ci.sh" \
    "$serial" "$target_package" "$test_package" "$runner" "$method" "$campaign_token" "$evidence"
elif [[ "$mode" == task-notification-boot-reconcile ]]; then
  EXPECTED_API_LEVEL=35 bash "$GITHUB_WORKSPACE/tools/prepare_isolated_instrumentation_target.sh" "$campaign_token" \
    > "$evidence/fresh-namespace-seed.txt" 2>&1
  EXPECTED_API_LEVEL=35 bash "$GITHUB_WORKSPACE/tools/run_android_task_boot_reconcile_ci.sh" \
    "$serial" "$target_package" "$test_package" "$runner" "$method" "$campaign_token" "$evidence"
else
  EXPECTED_API_LEVEL=35 bash "$GITHUB_WORKSPACE/tools/prepare_isolated_instrumentation_target.sh" "$campaign_token" \
    > "$evidence/fresh-namespace-seed.txt" 2>&1
  # #region agent log
  instrumentation_args=(-e class "$method")
  if [[ -n "$debug_run_id" ]]; then
    instrumentation_args+=(-e sereaDebugRunId "$debug_run_id" -e sereaDebugExpectedPageSize "$expected_page_size")
  fi
  set +e
  adb -s "$serial" shell am instrument -w \
    -e sereaCampaignToken "$campaign_token" \
    -e listener app.serea.android.SereaInstrumentationLifecycleListener \
    "${instrumentation_args[@]}" "${test_package}/${runner}" > "$evidence/instrumentation.txt" 2>&1
  # #endregion
  instrumentation_status=$?
  set -e
  if ! python3 "$GITHUB_WORKSPACE/tools/verify_android_instrumentation_result.py" \
    "$instrumentation_status" "$evidence/instrumentation.txt"; then
    echo "Exact Cloud/Core instrumentation did not report exactly one passing test: $method" >&2
    exit 1
  fi
  if [[ -n "$followup" ]]; then
    # The second exact method gets its own cleared and newly seeded namespace.
    [[ "$(adb -s "$serial" shell pm clear "$target_package" | tr -d '\r')" == Success ]]
    followup_token="${campaign_token}-f"
    EXPECTED_API_LEVEL=35 bash "$GITHUB_WORKSPACE/tools/prepare_isolated_instrumentation_target.sh" "$followup_token" \
      > "$evidence/followup-namespace-seed.txt" 2>&1
    set +e
    adb -s "$serial" shell am instrument -w \
      -e sereaCampaignToken "$followup_token" \
      -e listener app.serea.android.SereaInstrumentationLifecycleListener \
      -e class "$followup" "${test_package}/${runner}" > "$evidence/followup-instrumentation.txt" 2>&1
    followup_status=$?
    set -e
    if ! python3 "$GITHUB_WORKSPACE/tools/verify_android_instrumentation_result.py" \
      "$followup_status" "$evidence/followup-instrumentation.txt"; then
      echo "Exact Cloud/Core instrumentation did not report exactly one passing test: $followup" >&2
      exit 1
    fi
  fi
fi
for firewall in iptables ip6tables; do
  adb -s "$serial" shell "$firewall" -C OUTPUT -o lo -j ACCEPT
  adb -s "$serial" shell "$firewall" -C OUTPUT -j REJECT
done
