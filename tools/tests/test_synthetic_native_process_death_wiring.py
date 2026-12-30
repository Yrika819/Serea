import os
import platform
import subprocess
import tempfile
import unittest
from pathlib import Path

from tools.android_pending_alarm import has_pending_alarm, PendingAlarmSectionError

ROOT = Path(__file__).resolve().parents[2]


class AndroidPendingAlarmParserTest(unittest.TestCase):
    ACTION = "app.serea.android.tasks.ACTION_TASK_DEADLINE"

    def test_only_pending_section_counts_not_recent_alarm_history(self):
        dump = (
            "Current Alarm Manager state:\n"
            "  Pending alarms:\n"
            "    none\n"
            "  Recent Wakeup History:\n"
            f"    {self.ACTION}\n"
            "  Alarm Stats:\n"
            f"    {self.ACTION}\n"
        )
        self.assertFalse(has_pending_alarm(dump, self.ACTION))

    def test_pending_section_detects_action_and_stops_at_next_heading(self):
        dump = (
            "  Pending alarms:\n"
            f"    Alarm{{{self.ACTION}}}\n"
            "  Recent Wakeup History:\n"
            "    old alarm\n"
        )
        self.assertTrue(has_pending_alarm(dump, self.ACTION))

    def test_delivered_alarm_in_later_summary_sections_is_not_pending(self):
        dump = (
            "  47 pending alarms:\n"
            "    Alarm{an unrelated pending alarm}\n"
            "  Pending user blocked background alarms:\n"
            f"    Alarm{{{self.ACTION}}}\n"
            "  Pending alarms per uid: [1000:15]\n"
            "  Alarm Stats:\n"
            f"    *walarm*:{self.ACTION}\n"
        )
        self.assertFalse(has_pending_alarm(dump, self.ACTION))

    def test_counted_pending_alarm_section_is_detected_without_counting_history(self):
        pending = (
            "  51 pending alarms: \n"
            f"    Alarm{{{self.ACTION}}}\n"
            "  Recent Wakeup History:\n"
            "    old alarm\n"
        )
        self.assertTrue(has_pending_alarm(pending, self.ACTION))
        history_only = (
            "  0 pending alarms: \n"
            "  Recent Wakeup History:\n"
            f"    {self.ACTION}\n"
        )
        self.assertFalse(has_pending_alarm(history_only, self.ACTION))

    def test_pending_alarm_batches_are_supported_without_matching_per_uid_totals(self):
        pending = (
            "  Pending alarm batches: 1\n"
            f"    Alarm{{{self.ACTION}}}\n"
            "  Recent Wakeup History:\n"
            "    old alarm\n"
        )
        self.assertTrue(has_pending_alarm(pending, self.ACTION))
        with self.assertRaises(PendingAlarmSectionError):
            has_pending_alarm(
                "  Pending alarms per uid: [1000:1]\n" + self.ACTION,
                self.ACTION,
            )

    def test_missing_pending_section_fails_closed(self):
        with self.assertRaises(PendingAlarmSectionError):
            has_pending_alarm("Recent Wakeup History:\n" + self.ACTION, self.ACTION)


class SyntheticNativeProcessDeathWiringTest(unittest.TestCase):
    def test_process_death_harness_restores_long_encrypted_chat_histories(self):
        receiver = (ROOT / 'android/app/src/debug/java/app/serea/android/ProcessDeathHarnessReceiver.kt').read_text()
        harness = (ROOT / 'tools/run_android_process_death_harness.sh').read_text()
        self.assertIn('LONG_HISTORY_MESSAGES = 200', receiver)
        self.assertIn('verifySyntheticLongHistories(context, repository, token)', receiver)
        self.assertIn('verifySyntheticLongHistoryViewModel(repository, token, stage)', receiver)
        self.assertIn('viewModel.viewModelScope.cancel()', receiver)
        self.assertNotIn('store.put(', receiver)
        self.assertIn('adb shell am force-stop "$package"', harness)
        self.assertIn('adb shell am start -W -n "$activity"', harness)
        self.assertIn('phase prepare "$run_token" 120', harness)
        self.assertIn('phase verify "$run_token" 120', harness)
        self.assertIn('stage("wait for pending history recovery")', receiver)
        self.assertIn('withTimeout(30_000L)', receiver)
        self.assertIn('delay(100L)', receiver)

    def test_debug_phases_are_isolated_and_authorized(self):
        source = (ROOT / "android/app/src/debug/java/app/serea/android/ProcessDeathHarnessReceiver.kt").read_text()
        self.assertIn('"native-memory-seed", "native-memory-verify" -> ISOLATED_PACKAGE', source)
        self.assertIn('in FORMAL_MEMORY_PROCESS_DEATH_PHASES -> ISOLATED_PACKAGE', source)
        self.assertIn('private val FORMAL_MEMORY_PROCESS_DEATH_PHASES = setOf(', source)
        self.assertIn('"formal-outbox-seed"', source)
        self.assertIn('"formal-outbox-claim-seed"', source)
        self.assertIn('"formal-outbox-auth-seed"', source)
        self.assertIn('"formal-room-delete-seed"', source)
        self.assertIn('"formal-rust-delete-verify"', source)
        self.assertIn(') + FORMAL_MEMORY_PROCESS_DEATH_PHASES', source)
        allowed = source.split('private val DESTRUCTIVE_PHASES = setOf(', 1)[1].split(')', 1)[0]
        self.assertIn('"native-memory-seed"', allowed)
        self.assertIn('"native-memory-verify"', allowed)
        self.assertIn('verifyProcessDeathAuthorization(context, token)', source)
        self.assertIn('consumeProcessDeathAuthorization(context, token)', source)
        self.assertIn('validateFormalMemoryProcessDeathDevice(intent.getIntExtra(EXPECTED_PAGE_SIZE_EXTRA, -1))', source)
        self.assertIn('Build.VERSION.SDK_INT == 35', source)
        self.assertIn('expectedPageSize == 4096 || expectedPageSize == 16384', source)
        self.assertIn('Os.sysconf(OsConstants._SC_PAGESIZE) == expectedPageSize.toLong()', source)
        self.assertIn('(error as? InvocationTargetException)?.targetException ?: error', source)

    def test_ci_mode_is_guarded_and_preserves_result_evidence(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        script = (ROOT / 'tools/run_android_cloud_core_probe_ci.sh').read_text()
        self.assertIn('case_name: native-memory-process-death', workflow)
        self.assertIn('case_name: formal-memory-process-death', workflow)
        self.assertIn('case_name: formal-memory-process-death-16k', workflow)
        self.assertIn('SEREA_CLOUD_PROBE_MODE: ${{ matrix.mode }}', workflow)
        self.assertIn('SEREA_DISPOSABLE_CI_EMULATOR', script)
        self.assertIn('android_emulator_lifecycle.sh', script)
        self.assertIn('serea_restart_adbd_and_require_root', script)
        self.assertIn('native-memory-process-death', script)
        self.assertIn('formal-memory-process-death', script)
        formal_script = (ROOT / 'tools/run_android_synthetic_formal_memory_process_death.sh').read_text()
        formal_harness = (ROOT / 'android/app/src/syntheticMemoryIntegrationDev/java/app/serea/android/SyntheticFormalMemoryProcessDeathHarness.kt').read_text()
        self.assertIn('run_android_synthetic_formal_memory_process_death.sh', script)
        self.assertIn('OUTBOX_NATIVE_COMMITTED_BEFORE_ROOM_ACK', formal_script)
        self.assertIn('OUTBOX_CLAIMED_BEFORE_OWNER_AUTH', formal_script)
        self.assertIn('OUTBOX_OWNER_AUTHORIZED_BEFORE_NATIVE', formal_script)
        self.assertIn('ROOM_DELETE_INTENT_COMMITTED_BEFORE_RUST', formal_script)
        self.assertIn('RUST_TOMBSTONE_COMMITTED_BEFORE_ROOM_ACK', formal_script)
        self.assertIn('terminateCurrentProcess()', formal_harness)
        self.assertIn('seedOutboxCrashBoundary', formal_harness)
        self.assertIn('recoverOutboxCrashBoundary', formal_harness)
        self.assertIn('VERIFIED:POST_RESTART_CHAT_MEMORY_CONTEXT_DISPATCHED_LOCALLY', formal_harness)
        self.assertIn('memoryDispatchAuthorization?.crossedBoundary()', formal_harness)
        self.assertIn('EgressTarget.LOCAL_DEMO', formal_harness)
        native_script = (ROOT / 'tools/run_android_synthetic_native_process_death.sh').read_text()
        self.assertIn('run_android_synthetic_native_process_death.sh', script)
        self.assertIn('native-process-death-status.txt', native_script)
        self.assertIn('verify_cloud_core_probe_apks.py', workflow)

    def test_cloud_core_ci_rejects_unsupported_page_size_before_adb(self):
        script = ROOT / 'tools/run_android_cloud_core_probe_ci.sh'
        environment = dict(
            os.environ,
            SEREA_CLOUD_CORE_METHOD='app.serea.android.EmbeddedCoreCloudChatIntegrationTest#fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage',
            SEREA_CLOUD_PROBE_EXPECTED_PAGE_SIZE='8192',
            SEREA_CLOUD_PROBE_MODE='instrumentation',
            PATH='/nonexistent',
        )
        result = subprocess.run(['/bin/bash', str(script)], env=environment, capture_output=True, text=True)
        self.assertEqual(result.returncode, 2)
        self.assertIn('Unsupported expected Android page size', result.stderr)

    def test_16kb_memory_preflight_fails_before_package_install(self):
        script = ROOT / 'tools/run_android_cloud_core_probe_ci.sh'
        method = 'app.serea.android.EmbeddedCoreCloudChatIntegrationTest#fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage'
        with tempfile.TemporaryDirectory() as temporary:
            temp = Path(temporary)
            fake_bin = temp / 'bin'
            fake_bin.mkdir()
            adb_log = temp / 'adb.log'
            fake_adb = fake_bin / 'adb'
            fake_adb.write_text('''#!/usr/bin/env bash
set -euo pipefail
printf '%s\\n' "$*" >> "$ADB_CALL_LOG"
if [[ "$1" == devices ]]; then
  printf 'List of devices attached\\nemulator-5554\\tdevice\\n'
  exit 0
fi
[[ "$1" == -s && "$2" == emulator-5554 ]]
shift 2
case "$*" in
  wait-for-device) ;;
  'shell getprop ro.build.version.sdk') printf '35\\n' ;;
  'shell getconf PAGE_SIZE') printf '16384\\n' ;;
  'shell cat /proc/meminfo') printf 'MemTotal: 2097152 kB\\nMemAvailable: 262144 kB\\n' ;;
  *) echo "Unexpected adb command: $*" >&2; exit 90 ;;
esac
''')
            fake_adb.chmod(0o755)
            evidence = temp / 'evidence'
            environment = dict(
                os.environ,
                PATH=f'{fake_bin}:/usr/bin:/bin',
                ADB_CALL_LOG=str(adb_log),
                GITHUB_ACTIONS='true',
                GITHUB_WORKSPACE=str(ROOT),
                SEREA_DISPOSABLE_CI_EMULATOR='1',
                SEREA_CLOUD_CORE_METHOD=method,
                SEREA_CLOUD_PROBE_EXPECTED_PAGE_SIZE='16384',
                SEREA_CLOUD_PROBE_MODE='instrumentation',
                SEREA_CLOUD_PROBE_EVIDENCE_DIR=str(evidence),
            )
            result = subprocess.run(['/bin/bash', str(script)], env=environment, capture_output=True, text=True)
            self.assertEqual(result.returncode, 2, result.stderr)
            self.assertIn('Insufficient 16KB emulator memory', result.stderr)
            preflight = (evidence / 'memory-preflight.txt').read_text()
            self.assertIn('status=NOT_EXECUTED_INSUFFICIENT_MEMORY', preflight)
            self.assertIn('observed_available_kb=262144', preflight)
            self.assertNotIn('install', adb_log.read_text())
            self.assertNotIn('pm list packages', adb_log.read_text())

    def test_core_lifecycle_performance_probe_has_api35_4k_and_16k_runs(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        method = 'app.serea.android.core.EmbeddedCoreAdapterTest#syntheticLifecycle'
        for case_name, page_size_label in (
            ('embedded-core-lifecycle-4k', '4KB'),
            ('embedded-core-lifecycle-16k', '16KB'),
        ):
            self.assertIn(f'case_name: {case_name}', workflow)
            row = workflow.split(f'case_name: {case_name}', 1)[1].split('case_name:', 1)[0]
            self.assertIn(f'test_method: {method}', row)
            self.assertIn('mode: instrumentation', row)
            if page_size_label == '16KB':
                self.assertIn('expected_page_size: 16384', row)
                self.assertIn('system_image_target: google_apis_ps16k', row)
                if case_name == 'embedded-core-lifecycle-16k':
                    self.assertIn('emulator_memory_mb: 6144', row)
            else:
                self.assertNotIn('expected_page_size: 16384', row)
                self.assertNotIn('system_image_target: google_apis_ps16k', row)

    def test_task_reminder_os_probe_is_a_separate_api35_inexact_instrumentation_case(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        job = workflow.split('android-cloud-core-loopback:', 1)[1].split('\n  android-', 1)[0]
        self.assertIn('max-parallel: 4', job)
        method = 'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#inexactAlarmReachesTheOsReceiverAndPostsSyntheticNotification'
        self.assertIn('case_name: task-reminder-os-delivery', workflow)
        row = workflow.split('case_name: task-reminder-os-delivery', 1)[1].split('case_name:', 1)[0]
        self.assertIn(method, row)
        self.assertIn('mode: instrumentation', row)
        self.assertNotIn('page_size_label: 16KB', row)
        self.assertNotIn('expected_page_size: 16384', row)
        self.assertIn(method, (ROOT / 'tools/run_android_cloud_core_probe_ci.sh').read_text())

    def test_system_time_and_timezone_reconcile_probe_is_a_disposable_api35_case(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        method = (
            'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#'
            'systemTimeAndTimezoneChangesRestorePendingAlarm'
        )
        case_name = 'task-reminder-system-time-timezone-reconcile'
        self.assertIn(f'case_name: {case_name}', workflow)
        row = workflow.split(f'case_name: {case_name}', 1)[1].split('case_name:', 1)[0]
        self.assertIn(f'test_method: {method}', row)
        self.assertIn('mode: instrumentation', row)
        self.assertIn('page_size_label: 4KB', row)
        self.assertIn('expected_page_size: 4096', row)
        self.assertNotIn('page_size_label: 16KB', row)
        self.assertNotIn('expected_page_size: 16384', row)
        probe = (ROOT / 'tools/run_android_cloud_core_probe_ci.sh').read_text()
        self.assertIn(method, probe)
        apk_verifier = (ROOT / 'tools/verify_cloud_core_probe_apks.py').read_text()
        self.assertIn('systemTimeAndTimezoneChangesRestorePendingAlarm', apk_verifier)
        test_source = (
            ROOT / 'android/app/src/embeddedCoreAndroidTest/java/app/serea/android/tasks/'
            'TaskDeadlineReminderOsIntegrationTest.kt'
        ).read_text()
        self.assertIn('timeZoneChangeBroadcastCount.get() > timezoneEventsBeforeChange', test_source)
        self.assertIn('timeChangeBroadcastCount.get() > timeEventsBeforeChange', test_source)
        self.assertIn('cmd time_zone_detector suggest_manual_time_zone --zone_id', test_source)
        self.assertNotIn('cmd alarm set-time-zone', test_source)
        runner = (ROOT / 'android/app/src/androidTest/java/app/serea/android/SereaIsolatedAndroidJUnitRunner.kt').read_text()
        self.assertNotIn(method, runner)

    def test_channel_disabled_reminder_probe_uses_a_separate_alarm_quota_case(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        job = workflow.split('android-cloud-core-loopback:', 1)[1].split('\n  android-', 1)[0]
        self.assertIn('max-parallel: 4', job)
        method = 'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#inexactAlarmOnUserDisabledChannelDoesNotPostAndWarningReturnsOnResume'
        self.assertIn('case_name: task-reminder-channel-disabled-os-delivery', workflow)
        row = workflow.split('case_name: task-reminder-channel-disabled-os-delivery', 1)[1].split('case_name:', 1)[0]
        self.assertIn(method, row)
        self.assertIn('mode: instrumentation', row)
        self.assertNotIn('page_size_label: 16KB', row)
        self.assertNotIn('expected_page_size: 16384', row)
        self.assertIn(method, (ROOT / 'tools/run_android_cloud_core_probe_ci.sh').read_text())
        self.assertIn('inexactAlarmOnUserDisabledChannelDoesNotPostAndWarningReturnsOnResume',
                      (ROOT / 'tools/verify_cloud_core_probe_apks.py').read_text())

    def test_permission_revoke_probe_is_a_bounded_host_orchestrated_exact_case(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        method = 'app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#scheduleAlarmBeforeHostPermissionRevocation'
        self.assertIn('case_name: task-reminder-permission-revocation-os-delivery', workflow)
        self.assertIn('test_android_package_permission_state.py', workflow)
        row = workflow.split('case_name: task-reminder-permission-revocation-os-delivery', 1)[1].split('case_name:', 1)[0]
        self.assertIn(method, row)
        self.assertIn('mode: task-notification-permission-revoke', row)
        self.assertNotIn('expected_page_size: 16384', row)

        probe = (ROOT / 'tools/run_android_cloud_core_probe_ci.sh').read_text()
        host = (ROOT / 'tools/run_android_task_permission_revoke_ci.sh').read_text()
        apk_verifier = (ROOT / 'tools/verify_cloud_core_probe_apks.py').read_text()
        runner = (ROOT / 'android/app/src/androidTest/java/app/serea/android/SereaIsolatedAndroidJUnitRunner.kt').read_text()
        self.assertIn(method, probe)
        self.assertIn('run_android_task_permission_revoke_ci.sh', probe)
        self.assertIn('scheduleAlarmBeforeHostPermissionRevocation', apk_verifier)
        receiver = (ROOT / 'android/app/src/main/java/app/serea/android/tasks/AndroidTaskDeadlineReminders.kt').read_text()
        self.assertIn('BuildConfig.DEBUG && deliveryResult == TaskDeadlineDeliveryResult.PERMISSION_BLOCKED', receiver)
        self.assertIn('Local task deadline alarm received; notification delivery is currently unavailable.', receiver)
        self.assertIn('receiver-delivery-log.txt', host)
        self.assertIn('android_package_permission_state.py', host)
        self.assertIn('check_permission before-instrumentation', host)
        self.assertIn('check_permission after-revoke', host)
        self.assertIn('check_permission after-alarm', host)
        self.assertIn('check_permission after-resume', host)
        self.assertIn('receiver_count_after > receiver_count_before', host)
        self.assertIn('alarm_is_pending "$current_alarm" "$probe_action"', host)
        self.assertNotIn('grep -Fq "$probe_action" <<< "$current_alarm"', host)
        self.assertNotIn(method, runner)
        for operation in ('pm grant', 'pm revoke', 'dumpsys package', 'pidof', 'dumpsys alarm', 'uiautomator dump'):
            self.assertIn(operation, host)
        self.assertIn('期限時刻の通知が無効です。', host)
        self.assertIn('Synthetic permission-revocation deadline', host)
        self.assertIn('通知を許可', host)
        self.assertNotIn('force-stop', host)
        self.assertNotIn('appops set', host)

    def test_source_bound_core_apks_verify_16kb_elf_and_zip_alignment(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        verifier = (ROOT / 'tools/verify_android_16kb_apk_alignment.py').read_text()
        self.assertIn('verify_android_16kb_apk_alignment.py', workflow)
        self.assertIn('--require-native "$target"', workflow)
        self.assertIn('native-16kb-alignment.txt', workflow)
        self.assertIn('Test Android 16 KB ELF and APK alignment verifier', workflow)
        self.assertIn('PT_LOAD', verifier)
        self.assertIn('p_align', verifier)
        self.assertIn('[str(zipalign), "-c", "-P", "16", "-v", "4"', verifier)

    def test_isolated_native_apk_is_checked_for_16kb_elf_and_zip_alignment(self):
        workflow = (ROOT / '.github/workflows/g10-b1-native.yml').read_text()
        self.assertIn('verify_android_16kb_apk_alignment.py', workflow)
        self.assertIn('--require-native "$apk"', workflow)
        self.assertIn('--zipalign "$ANDROID_HOME/build-tools/35.0.0/zipalign"', workflow)
        self.assertIn('--source-sha "$SEREA_PR_HEAD_SHA"', workflow)
        self.assertIn('--run-id "$GITHUB_RUN_ID"', workflow)
        self.assertIn("'build-tools;35.0.0'", workflow)
        self.assertIn('native-apk-16kb-alignment.txt', workflow)

    def test_16kb_native_memory_process_death_uses_observed_safe_guest_memory(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        row = workflow.split('case_name: native-memory-process-death-16k', 1)[1].split('case_name:', 1)[0]
        self.assertIn('emulator_memory_mb: 6144', row)
        self.assertIn('low-memory killer to kill the process-death receiver', row)

    def test_real_native_model_lifecycle_runs_in_4k_and_16k_environments(self):
        workflow = (ROOT / '.github/workflows/g10-b1-native.yml').read_text()
        self.assertIn('target: google_apis_ps16k', workflow)
        self.assertIn("SEREA_NATIVE_EXPECTED_PAGE_SIZE: '${{ matrix.runtime_page_size }}'", workflow)
        self.assertIn('label: 4kb', workflow)
        self.assertIn('runtime_page_size: 4096', workflow)
        self.assertIn('label: 16kb', workflow)
        self.assertIn('runtime_page_size: 16384', workflow)
        self.assertIn('google_apis_ps16k', workflow)
        self.assertIn("matrix.runtime_page_size == 16384 && '-memory 6144'", workflow)
        self.assertIn('run_native_gguf_integration.sh', workflow)

    def test_real_native_cancellation_records_the_emulator_page_size(self):
        script = (ROOT / 'tools/run_native_gguf_integration.sh').read_text()
        self.assertIn('adb shell getconf PAGE_SIZE', script)
        self.assertIn('SEREA_NATIVE_EXPECTED_PAGE_SIZE:-4096', script)
        self.assertIn('expected_page_size" != "4096" && "$expected_page_size" != "16384"', script)
        self.assertIn('runtime_page_size" != "$expected_page_size"', script)
        self.assertIn('api_level abi runtime_page_size runner_profile', script)
        self.assertIn('runtime_page_size=%s', script)

    def test_ci_has_verified_core_loopback_and_native_death_probes_on_api35_16kb(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        script = (ROOT / 'tools/run_android_cloud_core_probe_ci.sh').read_text()
        native_script = (ROOT / 'tools/run_android_synthetic_native_process_death.sh').read_text()
        native_harness = (ROOT / 'android/app/src/syntheticMemoryIntegrationDev/java/app/serea/android/SyntheticNativeProcessDeathHarness.kt').read_text()
        verifier = (ROOT / 'tools/verify_cloud_core_probe_apks.py').read_text()
        loopback_method = 'app.serea.android.EmbeddedCoreCloudChatIntegrationTest#fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage'
        lifecycle_method = 'app.serea.android.core.EmbeddedCoreAdapterTest#syntheticLifecycle'
        cancellation_method = 'app.serea.android.core.EmbeddedCoreNativeRaceTest#cancellationLifecycleRaces'
        chat_memory_method = 'app.serea.android.EmbeddedCoreChatHistoryIntegrationTest#completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply'
        management_method = 'app.serea.android.SyntheticMemoryManagementNativeIntegrationTest#genericMemoryApiSearchDeleteAndForgetUseFreshOwnerCapabilitiesAndDurableGeneration'
        outbox_method = 'app.serea.android.SyntheticFormalMemoryRuntimeNativeIntegrationTest#formalMemoryApiConsumesRoomOutboxAndSupportsAuthorizedManagement'
        death_method = chat_memory_method
        for case_name, method, memory_mb in (
            ('core-loopback-16k', loopback_method, 6144),
            ('embedded-core-lifecycle-16k', lifecycle_method, 6144),
            ('core-cancellation-lifecycle-16k', cancellation_method, 6144),
            ('joined-chat-memory-16k', chat_memory_method, 6144),
            ('memory-management-api-16k', management_method, 4096),
            ('formal-memory-runtime-outbox-16k', outbox_method, 4096),
            ('formal-memory-process-death-16k', outbox_method, 6144),
            ('native-memory-process-death-16k', death_method, 6144),
        ):
            self.assertIn(f'case_name: {case_name}', workflow)
            row = workflow.split(f'case_name: {case_name}', 1)[1].split('case_name:', 1)[0]
            self.assertIn(method, row)
            self.assertIn('page_size_label: 16KB', row)
            self.assertIn('expected_page_size: 16384', row)
            self.assertIn('system_image_target: google_apis_ps16k', row)
            self.assertIn(f'emulator_memory_mb: {memory_mb}', row)
        cancellation_4k = workflow.split('case_name: core-cancellation-lifecycle-4k', 1)[1].split('case_name:', 1)[0]
        self.assertIn(cancellation_method, cancellation_4k)
        self.assertIn('page_size_label: 4KB', cancellation_4k)
        self.assertIn('expected_page_size: 4096', cancellation_4k)
        self.assertIn('emulator_memory_mb: 6144', cancellation_4k)
        self.assertIn("format('-memory {0}', matrix.emulator_memory_mb)", workflow)
        self.assertIn('minimum_16kb_available_kb=786432', script)
        self.assertIn('MemAvailable:', script)
        self.assertIn('memory-preflight.txt', script)
        self.assertIn(loopback_method, script)
        self.assertIn(death_method, script)
        self.assertIn('EmbeddedCoreCloudChatIntegrationTest;', verifier)
        self.assertIn('fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage', verifier)
        self.assertIn('EmbeddedCoreChatHistoryIntegrationTest;', verifier)
        self.assertIn('completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply', verifier)
        self.assertIn('SEREA_CLOUD_PROBE_EXPECTED_PAGE_SIZE', workflow)
        self.assertIn('expected_page_size', script)
        self.assertIn('SEREA_CLOUD_PROBE_EXPECTED_PAGE_SIZE', native_script)
        self.assertIn('expected_page_size', native_script)
        self.assertIn('seed_pid="${seed_log##*:}"', native_script)
        self.assertIn('recovery_pid="${recovery_log##*:}"', native_script)
        self.assertNotIn('before="$(adb shell pidof', native_script)
        self.assertIn('NATIVE_SAVED:$requestId:${Process.myPid()}', native_harness)
        self.assertIn('NATIVE_RECOVERED:$requestId:${Process.myPid()}', native_harness)
        self.assertIn('"$method" "$mode" "$expected_page_size"', script)
        self.assertIn('run_id="${GITHUB_RUN_ID:?}-${GITHUB_RUN_ATTEMPT:?}-${expected_page_size}"', native_script)

    def test_native_process_death_rejects_unsupported_page_size_before_adb(self):
        script = ROOT / 'tools/run_android_synthetic_native_process_death.sh'
        environment = dict(
            os.environ,
            GITHUB_ACTIONS='true',
            SEREA_DISPOSABLE_CI_EMULATOR='1',
            SEREA_CLOUD_PROBE_EXPECTED_PAGE_SIZE='8192',
            PATH='/nonexistent',
        )
        result = subprocess.run(
            ['/bin/bash', str(script), 's1b1234567890', str(ROOT / 'tmp-evidence')],
            env=environment,
            capture_output=True,
            text=True,
        )
        self.assertEqual(result.returncode, 2)
        self.assertIn('Unsupported expected Android page size', result.stderr)

    def test_process_death_refuses_non_ci_and_invalid_tokens_before_adb(self):
        script = ROOT / 'tools/run_android_synthetic_native_process_death.sh'
        with tempfile.TemporaryDirectory() as evidence:
            environment = dict(os.environ, GITHUB_ACTIONS='false', SEREA_DISPOSABLE_CI_EMULATOR='1', PATH='/nonexistent')
            result = subprocess.run(['/bin/bash', str(script), 'safe-token', evidence], env=environment, capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(list(Path(evidence).iterdir()), [])
            environment['GITHUB_ACTIONS'] = 'true'
            result = subprocess.run(['/bin/bash', str(script), 'invalid/token', evidence], env=environment, capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(list(Path(evidence).iterdir()), [])

    def test_formal_process_death_refuses_non_ci_and_invalid_tokens_before_adb(self):
        script = ROOT / 'tools/run_android_synthetic_formal_memory_process_death.sh'
        with tempfile.TemporaryDirectory() as evidence:
            environment = dict(os.environ, GITHUB_ACTIONS='false', SEREA_DISPOSABLE_CI_EMULATOR='1', PATH='/nonexistent')
            result = subprocess.run(['/bin/bash', str(script), 'safe-token', evidence], env=environment, capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(list(Path(evidence).iterdir()), [])
            environment['GITHUB_ACTIONS'] = 'true'
            result = subprocess.run(['/bin/bash', str(script), 'invalid/token', evidence], env=environment, capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(list(Path(evidence).iterdir()), [])

    def test_formal_process_death_checks_expected_page_size_and_accepts_16kb(self):
        script = ROOT / 'tools/run_android_synthetic_formal_memory_process_death.sh'
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            fake_bin = root / 'bin'
            fake_bin.mkdir()
            pid_file = root / 'pid'
            pid_file.write_text('100')
            adb_log = root / 'adb.log'
            fake_adb = fake_bin / 'adb'
            fake_adb.write_text('''#!/usr/bin/env bash
set -euo pipefail
printf '%s\\n' "$*" >> "$MOCK_ADB_LOG"
if [[ "$1" == devices ]]; then printf 'List of devices attached\\nemulator-5554\\tdevice\\n'; exit 0; fi
if [[ "$1" == -s ]]; then shift 2; fi
case "$*" in
  'shell getprop ro.build.version.sdk') echo 35 ;;
  'shell getprop ro.kernel.qemu') echo 1 ;;
  'shell getconf PAGE_SIZE') echo "$MOCK_PAGE_SIZE" ;;
  'shell pidof app.serea.android.isolated')
    if [[ "${MOCK_EMPTY_FINAL_PID:-0}" == 1 && "$(sed -n '1p' "$MOCK_LAST_EVENT")" == formal-rust-delete-verify ]]; then exit 0; fi
    cat "$MOCK_PID_FILE" ;;
  'shell am broadcast'*)
    shift 2
    phase=''; token=''; request_id=''
    while (($#)); do
      case "$1" in
        --es|--ei)
          key="$2"; value="$3"
          case "$key" in phase) phase="$value" ;; token) token="$value" ;; requestId) request_id="$value" ;; esac
          shift 3
          ;;
        *) shift ;;
      esac
    done
    if [[ "$phase" == "${MOCK_BROADCAST_FAILURE_PHASE:-}" && -n "${MOCK_BROADCAST_FAILURE_PHASE:-}" ]]; then
      echo 'cmd: Failure calling service activity: Broken pipe (32)' >&2
      exit 1
    fi
    printf '%s\\n%s\\n%s\\n' "$phase" "$token" "$request_id" > "$MOCK_LAST_EVENT"
    if [[ "$phase" == formal-room-delete-seed ]]; then
      cat "$MOCK_PID_FILE" > "$MOCK_ROOM_SEED_PID_FILE"
    fi
    if [[ "$phase" == formal-room-delete-verify && "${MOCK_REUSE_ROOM_SEED_PID:-0}" == 1 ]]; then
      cat "$MOCK_ROOM_SEED_PID_FILE" > "$MOCK_PID_FILE"
    fi
    case "$phase" in
      formal-outbox-seed|formal-outbox-claim-seed|formal-outbox-auth-seed|formal-room-delete-seed|formal-rust-delete-seed)
        echo "$(( $(cat "$MOCK_PID_FILE") + 1 ))" > "$MOCK_PID_FILE" ;;
    esac
    ;;
  'logcat -d -s SereaProcessDeath:V')
    phase="$(sed -n '1p' "$MOCK_LAST_EVENT")"
    token="$(sed -n '2p' "$MOCK_LAST_EVENT")"
    request_id="$(sed -n '3p' "$MOCK_LAST_EVENT")"
    if [[ "${MOCK_FAIL_PHASE:-}" == "$phase" ]]; then
      printf 'FAIL:%s:%s:%s:IllegalStateException:%s\\n' "$token" "$phase" "$request_id" "$phase"
    else
      printf 'PASS:%s:%s:%s\\n' "$token" "$phase" "$request_id"
    fi
    ;;
  'logcat -d -s SereaFormalMemoryDeath:V')
    phase="$(sed -n '1p' "$MOCK_LAST_EVENT")"
    request_id="$(sed -n '3p' "$MOCK_LAST_EVENT")"
    if [[ "${MOCK_FAIL_PHASE:-}" == "$phase" ]]; then exit 0; fi
    case "$phase" in
      formal-outbox-seed) boundary=OUTBOX_NATIVE_COMMITTED_BEFORE_ROOM_ACK ;;
      formal-outbox-claim-seed) boundary=OUTBOX_CLAIMED_BEFORE_OWNER_AUTH ;;
      formal-outbox-auth-seed) boundary=OUTBOX_OWNER_AUTHORIZED_BEFORE_NATIVE ;;
      formal-room-delete-seed) boundary=ROOM_DELETE_INTENT_COMMITTED_BEFORE_RUST ;;
      formal-rust-delete-seed) boundary=RUST_TOMBSTONE_COMMITTED_BEFORE_ROOM_ACK ;;
      *) exit 0 ;;
    esac
    printf 'BOUNDARY:%s:%s\\n' "$boundary" "$request_id"
    ;;
  *) echo "unexpected fake adb command: $*" >&2; exit 90 ;;
esac
''')
            fake_adb.chmod(0o755)
            (fake_bin / 'sleep').write_text('#!/bin/sh\nexit 0\n')
            (fake_bin / 'sleep').chmod(0o755)
            def run(
                page_size: int,
                label: str,
                reuse_room_seed_pid: bool = False,
                empty_final_pid: bool = False,
                fail_phase: str = '',
                broadcast_failure_phase: str = '',
            ) -> subprocess.CompletedProcess[str]:
                evidence = root / label
                evidence.mkdir()
                environment = dict(
                    os.environ,
                    PATH=f'{fake_bin}:/usr/bin:/bin',
                    CI='true',
                    GITHUB_ACTIONS='true',
                    GITHUB_RUN_ID='123',
                    GITHUB_RUN_ATTEMPT='1',
                    SEREA_DISPOSABLE_CI_EMULATOR='1',
                    SEREA_EXPECTED_ANDROID_API='35',
                    SEREA_CLOUD_PROBE_EXPECTED_PAGE_SIZE='16384',
                    EXPECTED_API_LEVEL='35',
                    ANDROID_SERIAL='',
                    MOCK_PAGE_SIZE=str(page_size),
                    MOCK_PID_FILE=str(pid_file),
                    MOCK_ADB_LOG=str(adb_log),
                    MOCK_LAST_EVENT=str(root / f'{label}.event'),
                    MOCK_ROOM_SEED_PID_FILE=str(root / f'{label}.room-seed-pid'),
                    MOCK_REUSE_ROOM_SEED_PID='1' if reuse_room_seed_pid else '0',
                    MOCK_EMPTY_FINAL_PID='1' if empty_final_pid else '0',
                    MOCK_FAIL_PHASE=fail_phase,
                    MOCK_BROADCAST_FAILURE_PHASE=broadcast_failure_phase,
                )
                (root / f'{label}.event').write_text('campaign-consume\\ntoken\\nrequest\\n')
                return subprocess.run(
                    ['/bin/bash', str(script), f'unique-16k-campaign-{label}', str(evidence)],
                    env=environment, capture_output=True, text=True, timeout=20,
                )

            mismatch = run(4096, 'mismatched-page-size')
            self.assertNotEqual(mismatch.returncode, 0, 'the host must reject a page-size mismatch before any process-death phase')
            mismatch_record = root / 'mismatched-page-size' / 'page-size-preflight.txt'
            self.assertTrue(mismatch_record.is_file(), 'a rejected page-size profile must retain preflight evidence')
            self.assertIn('expected_page_size=16384', mismatch_record.read_text())
            self.assertIn('observed_page_size=4096', mismatch_record.read_text())
            self.assertNotIn('am broadcast', adb_log.read_text())

            adb_log.write_text('')
            result = run(16384, '16kb-success')
            self.assertEqual(result.returncode, 0, f'{result.stdout}\n{result.stderr}\n{adb_log.read_text()}')
            status = (root / '16kb-success' / 'formal-memory-process-death-status.txt').read_text()
            self.assertIn('page_size_bytes=16384', status)
            for seed_phase in ('formal-room-delete-seed', 'formal-rust-delete-seed'):
                seed_status = root / '16kb-success' / f'{seed_phase}-process-status.txt'
                self.assertTrue(seed_status.is_file(), f'{seed_phase} must retain the PID that recovery must reject')
                self.assertRegex(seed_status.read_text(), r'^boundary=.*\nrequest_id=.*\noriginal_pid=[0-9]+\n')
            for boundary in (
                'OUTBOX_NATIVE_COMMITTED_BEFORE_ROOM_ACK',
                'OUTBOX_CLAIMED_BEFORE_OWNER_AUTH',
                'OUTBOX_OWNER_AUTHORIZED_BEFORE_NATIVE',
                'ROOM_DELETE_INTENT_COMMITTED_BEFORE_RUST',
                'RUST_TOMBSTONE_COMMITTED_BEFORE_ROOM_ACK',
            ):
                self.assertIn(boundary, status)
            broadcasts = adb_log.read_text().splitlines()
            self.assertEqual(sum('shell am broadcast' in line for line in broadcasts), 11)
            self.assertTrue(all('--ei expectedPageSize 16384' in line for line in broadcasts if 'shell am broadcast' in line))

            reused_pid = run(16384, 'reused-room-delete-pid', reuse_room_seed_pid=True)
            self.assertNotEqual(reused_pid.returncode, 0, 'recovery must reject reuse of the original room-delete PID')
            self.assertIn('room-delete recovery did not produce a new process', reused_pid.stderr)

            missing_final_pid = run(16384, 'missing-final-pid', empty_final_pid=True)
            self.assertNotEqual(missing_final_pid.returncode, 0, 'a missing Rust-delete verify PID must not be accepted as recovery')
            self.assertIn('Rust-delete recovery did not produce a new process', missing_final_pid.stderr)

            receiver_failure = run(16384, 'receiver-failure', fail_phase='formal-outbox-auth-seed')
            self.assertNotEqual(receiver_failure.returncode, 0)
            receiver_log = root / 'receiver-failure' / 'formal-formal-outbox-auth-seed-receiver.log'
            self.assertTrue(receiver_log.is_file(), 'receiver failures must survive in the evidence bundle')
            self.assertIn('IllegalStateException', receiver_log.read_text())
            self.assertNotIn('unique-16k-campaign-receiver-failure', receiver_log.read_text())
            self.assertIn('receiver failure marker', receiver_failure.stderr.lower())

            previous_event_count = len(adb_log.read_text().splitlines())
            delivery_unconfirmed = run(
                16384,
                'broadcast-delivery-unconfirmed',
                broadcast_failure_phase='formal-outbox-verify',
            )
            self.assertNotEqual(delivery_unconfirmed.returncode, 0)
            self.assertIn('BROADCAST_DELIVERY_UNCONFIRMED formal-outbox-verify', delivery_unconfirmed.stderr)
            failed_broadcast = root / 'broadcast-delivery-unconfirmed' / 'formal-formal-outbox-verify-broadcast.txt'
            self.assertIn('Failure calling service activity: Broken pipe', failed_broadcast.read_text())
            events = adb_log.read_text().splitlines()[previous_event_count:]
            verify_broadcasts = [line for line in events if 'phase formal-outbox-verify' in line]
            self.assertEqual(len(verify_broadcasts), 1, 'an ambiguous verify phase must not be retried')
            self.assertFalse((root / 'broadcast-delivery-unconfirmed' / 'formal-outbox-recovery-status.txt').exists())

    def test_formal_process_death_16kb_matrix_uses_exact_runtime_contract(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        self.assertIn('case_name: formal-memory-process-death-16k', workflow)
        row = workflow.split('case_name: formal-memory-process-death-16k', 1)[1].split('case_name:', 1)[0]
        self.assertIn('app.serea.android.SyntheticFormalMemoryRuntimeNativeIntegrationTest#formalMemoryApiConsumesRoomOutboxAndSupportsAuthorizedManagement', row)
        self.assertIn('mode: formal-memory-process-death', row)
        self.assertIn('page_size_label: 16KB', row)
        self.assertIn('expected_page_size: 16384', row)
        self.assertIn('system_image_target: google_apis_ps16k', row)
        self.assertIn('emulator_memory_mb: 6144', row)
        harness = (ROOT / 'android/app/src/syntheticMemoryIntegrationDev/java/app/serea/android/SyntheticFormalMemoryProcessDeathHarness.kt').read_text()
        self.assertIn('OUTBOX_SEED_STAGE:purpose=$purpose:stage=before-process-due', harness)
        self.assertIn('OUTBOX_PROCESS_DUE_RETURNED:purpose=$purpose', harness)

    def test_host_requires_native_boundary_and_a_different_process(self):
        version = subprocess.run(['/bin/bash', '-c', '(( BASH_VERSINFO[0] >= 4 ))'], capture_output=True)
        production_script = ROOT / 'tools/run_android_synthetic_native_process_death.sh'
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            script = production_script
            if version.returncode != 0:
                if platform.system() == 'Darwin':
                    self.skipTest('macOS Bash 3 mock process-death loop is unreliable; Linux CI exercises the real Bash 5 guard')
                script = root / production_script.name
                script.write_text(production_script.read_text().replace('sleep 1', ':'))
                (root / 'assert_disposable_android_emulator.sh').write_text(
                    '[[ "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true && "${SEREA_DISPOSABLE_CI_EMULATOR:-}" == 1 ]] || return 1\n'
                    'export ANDROID_SERIAL=emulator-5554\n'
                )
            adb = root / 'adb'
            adb.write_text('''#!/bin/sh
if [ "$1" = "-s" ]; then shift 2; fi
if [ "$1" = "devices" ]; then printf 'List of devices attached\\nemulator-5554\\tdevice\\n'; exit 0; fi
if [ "$1" = "shell" ] && [ "$2" = "getprop" ]; then
  case "$3" in ro.build.version.sdk) echo 35;; ro.kernel.qemu) echo 1;; esac; exit 0
fi
if [ "$1" = "shell" ] && [ "$2" = "getconf" ]; then echo 4096; exit 0; fi
if [ "$1" = "shell" ] && [ "$2" = "pidof" ]; then
  [ -f "$MOCK_STATE" ] || exit 1
  if [ "$MOCK_CASE" = "same-pid" ]; then echo 123; else echo 456; fi
  exit 0
fi
if [ "$1" = "shell" ] && [ "$2" = "am" ]; then
  case "$*" in *'phase native-memory-seed'*) : > "$MOCK_STATE";; *'phase native-memory-verify'*) : > "$MOCK_VERIFY";; esac
  echo "$*" >> "$MOCK_BROADCASTS"; exit 0
fi
if [ "$1" = "logcat" ]; then
  case "$*" in
    *SereaNativeDeath*)
      if [ -f "$MOCK_STATE" ] && [ "$MOCK_CASE" != "missing-boundary" ]; then
        echo 'NATIVE_SAVED:native-native-memory-seed-123-1-4096:123'
        if [ -f "$MOCK_VERIFY" ]; then
          if [ "$MOCK_CASE" = "same-pid" ]; then echo 'NATIVE_RECOVERED:native-native-memory-verify-123-1-4096:123'; else echo 'NATIVE_RECOVERED:native-native-memory-verify-123-1-4096:456'; fi
        fi
      fi;;
    *SereaProcessDeath*) echo 'PASS:fixture-token:campaign-consume:native-campaign-consume-123-1-4096'; echo 'PASS:fixture-token:native-memory-verify:native-native-memory-verify-123-1-4096';;
  esac
  exit 0
fi
exit 2
''')
            adb.chmod(0o755)
            sleep = root / 'sleep'
            sleep.write_text('#!/bin/sh\nexit 0\n')
            sleep.chmod(0o755)
            for scenario in ('success', 'missing-boundary', 'same-pid'):
                evidence = root / scenario
                evidence.mkdir()
                state = root / f'{scenario}.state'
                verify_state = root / f'{scenario}.verify'
                broadcasts = root / f'{scenario}.broadcasts'
                environment = dict(os.environ, CI='true', GITHUB_ACTIONS='true', GITHUB_RUN_ID='123', GITHUB_RUN_ATTEMPT='1',
                                   SEREA_DISPOSABLE_CI_EMULATOR='1', EXPECTED_API_LEVEL='35', ANDROID_SERIAL='',
                                   MOCK_STATE=str(state), MOCK_VERIFY=str(verify_state), MOCK_BROADCASTS=str(broadcasts), MOCK_CASE=scenario,
                                   PATH=f'{root}:/usr/bin:/bin:/usr/sbin:/sbin')
                result = subprocess.run(['/bin/bash', str(script), 'fixture-token', str(evidence)], env=environment, capture_output=True, text=True, timeout=20)
                if scenario == 'success':
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertIn('seed_pid=123', (evidence / 'native-process-death-status.txt').read_text())
                    self.assertIn('recovery_pid=456', (evidence / 'native-process-death-status.txt').read_text())
                    for path in evidence.iterdir():
                        self.assertNotIn('fixture-token', path.read_text())
                else:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertFalse((evidence / 'native-process-death-status.txt').exists())
                    if scenario == 'missing-boundary':
                        self.assertNotIn('phase native-memory-verify', broadcasts.read_text())
                    else:
                        self.assertIn('phase native-memory-verify', broadcasts.read_text())

    def test_unknown_or_mismatched_probe_mode_is_rejected(self):
        script = ROOT / 'tools/run_android_cloud_core_probe_ci.sh'
        base = dict(os.environ, SEREA_CLOUD_CORE_METHOD='app.serea.android.EmbeddedCoreCloudChatIntegrationTest#fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage', PATH='/nonexistent')
        for mode in ('unknown', 'native-memory-process-death', 'formal-memory-process-death'):
            result = subprocess.run(['/bin/bash', str(script)], env=dict(base, SEREA_CLOUD_PROBE_MODE=mode), capture_output=True, text=True)
            self.assertEqual(result.returncode, 2)


if __name__ == '__main__':
    unittest.main()
