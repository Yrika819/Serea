from __future__ import annotations

import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SEED = (
    "app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest"
    "#seedSyntheticAlarmForHostReboot"
)


class TaskBootRecoveryWorkflowTests(unittest.TestCase):
    def test_exact_api35_4kb_boot_case_is_in_existing_disposable_ci_job(self) -> None:
        workflow = (ROOT / ".github/workflows/android.yml").read_text(encoding="utf-8")
        self.assertIn("test_android_pending_intent.py", workflow)
        self.assertIn("case_name: task-reminder-boot-reconcile", workflow)
        self.assertIn(f"test_method: {SEED}", workflow)
        self.assertIn("mode: task-notification-boot-reconcile", workflow)
        self.assertIn("expected_page_size: 4096", workflow)

    def test_seed_method_is_an_exact_dex_allowlist_member(self) -> None:
        verifier = (ROOT / "tools/verify_cloud_core_probe_apks.py").read_text(encoding="utf-8")
        runner = (ROOT / "tools/run_android_cloud_core_probe_ci.sh").read_text(encoding="utf-8")
        expected_runtime_methods = runner.split("expected = {", 1)[1].split("}", 1)[0]
        self.assertIn(SEED, runner)
        self.assertIn(SEED, expected_runtime_methods)
        self.assertIn(SEED.rsplit("#", 1)[1], verifier)

    def test_host_reboot_is_bounded_and_checks_alarm_before_any_app_relaunch(self) -> None:
        script = (ROOT / "tools/run_android_task_boot_reconcile_ci.sh").read_text(encoding="utf-8")
        self.assertIn('[[ "${GITHUB_ACTIONS:-}" == true && "${SEREA_DISPOSABLE_CI_EMULATOR:-}" == 1 ]]', script)
        self.assertIn('adb -s "$serial" reboot', script)
        self.assertIn('getprop sys.boot_completed', script)
        self.assertIn("serea_restart_adbd_and_require_root", script)
        self.assertIn('android_pending_alarm.py" "$action" --expect-count 1', script)
        self.assertNotIn('android_pending_alarm.py" "$action" --identity', script)
        self.assertEqual(2, script.count('android_pending_alarm.py" "$action" --expect-count 1'))
        self.assertEqual(2, script.count('android_pending_intent.py" "$target_package" "$action"'))
        self.assertEqual(4, script.count("--expect-count 1"))
        self.assertIn('--identity "$identity" --expect-count 1', script)
        self.assertEqual(2, script.count('dumpsys activity intents "$target_package"'))
        self.assertIn("pre-reboot-intent-parse.txt", script)
        self.assertIn("post-reboot-intent-parse.txt", script)
        self.assertNotIn("pending-intents.txt", script)
        self.assertNotIn("set-stopped-state", script)
        self.assertIn('dumpsys package "$target_package"', script)
        self.assertIn("grep -q 'stopped=false'", script)
        self.assertIn("serea://task-deadline/$task_id", script)
        isolated_runner = (
            ROOT
            / "android/app/src/androidTest/java/app/serea/android/SereaIsolatedAndroidJUnitRunner.kt"
        ).read_text(encoding="utf-8")
        self.assertIn("marker.renameTo(claimedMarker)", isolated_runner)
        self.assertIn('timeout 15s adb -s "$serial" shell dumpsys notification', script)
        self.assertNotIn("dumpsys notification --noredact", script)
        self.assertIn('grep -Fq "tag=$task_id"', script)
        self.assertIn("active_task_tag_matches=0", script)
        self.assertNotIn('"$notification_dump" > "$evidence/notification-state-after-reboot-before-app-launch.txt"', script)
        self.assertNotIn("am start", script)
        self.assertLess(script.index("getprop sys.boot_completed"), script.index('adb -s "$serial" reboot'))
        reboot = script.index('adb -s "$serial" reboot')
        reconnect = script.index("wait_for_adb_reconnected after-reboot", reboot)
        root_restore = script.index("serea_restart_adbd_and_require_root", reconnect)
        firewall_restore = script.index("# A reboot resets the ephemeral guest firewall", root_restore)
        boot_check = script.index("wait_for_stable_boot after-root-firewall", firewall_restore)
        alarm_proof = script.index("post-reboot-pending-alarm.txt", boot_check)
        first_intent_proof = script.index('dumpsys activity intents "$target_package"')
        second_intent_proof = script.index('dumpsys activity intents "$target_package"', first_intent_proof + 1)
        notification_proof = script.index('dumpsys notification', second_intent_proof)
        seed_instrumentation = script.index('adb -s "$serial" shell am instrument -w')
        self.assertLess(seed_instrumentation, first_intent_proof)
        self.assertLess(first_intent_proof, reboot)
        self.assertLess(seed_instrumentation, reboot)
        self.assertEqual(1, script.count('adb -s "$serial" shell am instrument -w'))
        self.assertLess(reboot, reconnect)
        self.assertLess(reconnect, root_restore)
        self.assertLess(root_restore, firewall_restore)
        self.assertLess(firewall_restore, boot_check)
        self.assertLess(boot_check, alarm_proof)
        self.assertLess(alarm_proof, second_intent_proof)
        self.assertLess(second_intent_proof, notification_proof)
        self.assertGreater(second_intent_proof, reboot)
        self.assertNotIn('adb -s "$serial" shell am instrument -w', script[alarm_proof:])

    def test_task_fixture_methods_use_only_the_isolated_synthetic_namespace(self) -> None:
        source = (
            ROOT
            / "android/app/src/embeddedCoreAndroidTest/java/app/serea/android/tasks/TaskDeadlineReminderOsIntegrationTest.kt"
        ).read_text(encoding="utf-8")
        self.assertIn("seedSyntheticAlarmForHostReboot", source)
        self.assertIn('"app.serea.android.isolated"', source)
        self.assertIn("TASK_PREPARED_ID", source)
        self.assertIn("PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE", source)


if __name__ == "__main__":
    unittest.main()
