from __future__ import annotations

import os
import subprocess
import tempfile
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

    def _wait_for_stable_boot(
        self, user_state: str, stderr: str = ""
    ) -> tuple[subprocess.CompletedProcess[str], str]:
        """Run the script's real boot wait against a fake adb and a fast clock."""
        script = (ROOT / "tools/run_android_task_boot_reconcile_ci.sh").read_text(encoding="utf-8")
        start = script.index("wait_for_stable_boot() {")
        function = script[start : script.index("\n}\n", start) + 3]
        harness = r"""
set -euo pipefail
serial=emulator-5554
evidence="$1"
fake_user_state="$2"
fake_stderr="$3"
timeout() { shift; "$@"; }
sleep() { SECONDS=$((SECONDS + 50)); }
adb() {
  case "${*:3}" in
    wait-for-device) ;;
    get-state) echo device ;;
    'shell getprop ro.build.version.sdk') echo 35 ;;
    'shell getprop ro.kernel.qemu'|'shell getprop sys.boot_completed') echo 1 ;;
    'shell getconf PAGE_SIZE') echo 4096 ;;
    'shell am get-started-user-state 0')
      printf '%s\r\n' "$fake_user_state"
      printf '%s' "$fake_stderr" >&2
      ;;
    *) return 97 ;;
  esac
}
"""
        with tempfile.TemporaryDirectory() as evidence:
            result = subprocess.run(
                [
                    "bash",
                    "-c",
                    f"{harness}\n{function}\nwait_for_stable_boot after-root-firewall\n",
                    "boot-wait",
                    evidence,
                    user_state,
                    stderr,
                ],
                capture_output=True,
                text=True,
                timeout=60,
                check=False,
            )
            recorded = (Path(evidence) / "boot-state-after-root-firewall.txt").read_text(
                encoding="utf-8"
            )
        return result, recorded

    def test_only_an_exact_running_unlocked_state_passes_the_boot_wait(self) -> None:
        result, recorded = self._wait_for_stable_boot("RUNNING_UNLOCKED")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("user_0_state=RUNNING_UNLOCKED\n", recorded)
        self.assertIn("stable_samples=3\n", recorded)

    def test_not_yet_unlocked_states_time_out_and_are_logged(self) -> None:
        for state in (
            "RUNNING_LOCKED",
            "RUNNING_UNLOCKING",
            "BOOTING",
            "User is not started: 0",
            "",
        ):
            with self.subTest(state=state):
                result, recorded = self._wait_for_stable_boot(state)
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertNotIn("stable_samples", recorded)
                self.assertIn(f"user_0_state={state or 'unknown'}\n", result.stderr)
                self.assertIn("did not reach three stable", result.stderr)

    def test_unsupported_command_or_unexpected_output_fails_at_once_with_the_value(self) -> None:
        for state in (
            "Unknown command: get-started-user-state",
            "true",
            "running_unlocked",
            " RUNNING_UNLOCKED",
            "RUNNING_UNLOCKED extra",
            "RUNNING_UNLOCKED\nRUNNING_UNLOCKED",
        ):
            with self.subTest(state=state):
                result, recorded = self._wait_for_stable_boot(state)
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn(f"user_0_state={state}\n", result.stderr)
                self.assertIn("Unexpected output", result.stderr)
                self.assertNotIn("did not reach three stable", result.stderr)
                self.assertNotIn("stable_samples", recorded)

    def test_probe_errors_on_stderr_reach_the_ci_log_when_the_wait_fails(self) -> None:
        result, _ = self._wait_for_stable_boot("", "cmd: Can't find service: activity")
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("cmd: Can't find service: activity", result.stderr)

    def _wait_for_saved_state(
        self, *reads: str
    ) -> tuple[subprocess.CompletedProcess[str], list[str]]:
        """Run the script's real wait; each read returns the next file content, then repeats."""
        script = (ROOT / "tools/run_android_task_boot_reconcile_ci.sh").read_text(encoding="utf-8")
        start = script.index("wait_for_saved_unstopped_state() {")
        function = script[start : script.index("\n}\n", start) + 3]
        harness = r"""
set -euo pipefail
serial=emulator-5554
target_package=app.serea.android.isolated
evidence="$1"
timeout() { shift; "$@"; }
sleep() { SECONDS=$((SECONDS + 10)); }
adb() {
  [[ "${*:3}" == 'shell abx2xml /data/system/users/0/package-restrictions.xml -' ]] || return 97
  local count=0
  [[ -f "$evidence/reads" ]] && count="$(< "$evidence/reads")"
  echo "$((count + 1))" > "$evidence/reads"
  [[ -f "$evidence/read-$count" ]] || count="$((last_read))"
  cat "$evidence/read-$count"
}
"""
        with tempfile.TemporaryDirectory() as evidence:
            for index, content in enumerate(reads):
                (Path(evidence) / f"read-{index}").write_text(content, encoding="utf-8")
            result = subprocess.run(
                [
                    "bash",
                    "-c",
                    f"last_read={len(reads) - 1}\n{harness}\n{function}\nwait_for_saved_unstopped_state\n",
                    "saved-state",
                    evidence,
                ],
                capture_output=True,
                text=True,
                timeout=60,
                check=False,
                env={**os.environ, "GITHUB_WORKSPACE": str(ROOT)},
            )
            recorded = (
                (Path(evidence) / "package-restrictions-before-reboot.txt")
                .read_text(encoding="utf-8")
                .splitlines()
            )
        return result, recorded

    @staticmethod
    def _restrictions(attributes: str, package: str = "app.serea.android.isolated") -> str:
        return (
            "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>\n"
            f'<package-restrictions><pkg name="{package}"{attributes} /></package-restrictions>\n'
        )

    def test_reboot_waits_until_the_saved_state_is_not_stopped(self) -> None:
        result, recorded = self._wait_for_saved_state(
            self._restrictions(' stopped="true" nl="true"'),
            self._restrictions(' stopped="true" nl="true"'),
            self._restrictions(""),
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(
            ["saved_stopped=true after_seconds=0", "saved_stopped=false after_seconds=20"],
            [line for line in recorded],
        )
        self.assertIn("saved_stopped=true", result.stdout)

    def test_a_state_that_is_never_saved_as_unstopped_fails_before_the_reboot(self) -> None:
        for content, state in (
            (self._restrictions(' stopped="true"'), "true"),
            (self._restrictions("", package="app.serea.android.isolated.test"), "absent"),
            ("abx2xml: not found\n", "unreadable"),
            ("", "unreadable"),
        ):
            with self.subTest(content=content):
                result, recorded = self._wait_for_saved_state(content)
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn(f"saved_stopped={state} ", recorded[-1])
                self.assertIn("did not save stopped=false", result.stderr)

    def test_the_saved_state_wait_runs_between_the_seed_and_the_reboot(self) -> None:
        script = (ROOT / "tools/run_android_task_boot_reconcile_ci.sh").read_text(encoding="utf-8")
        call = script.index("\nwait_for_saved_unstopped_state\n")
        self.assertLess(script.index('adb -s "$serial" shell am instrument -w'), call)
        self.assertLess(call, script.index('adb -s "$serial" reboot'))
        self.assertNotIn("monkey", script)
        self.assertNotIn("am start", script)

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
