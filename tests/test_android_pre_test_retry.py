from __future__ import annotations

import hashlib
import json
import os
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

from tools.verify_cloud_core_probe_apks import METHODS


ROOT = Path(__file__).resolve().parents[1]
LIBRARY = ROOT / "tools/android_pre_test_retry.sh"
GATE = ROOT / "tools/android_pre_test_retry_gate.sh"
SAVE = ROOT / "tools/android_save_zygote_log.sh"
PROBE = ROOT / "tools/run_android_cloud_core_probe_ci.sh"
LOOPBACK = (
    "app.serea.android.EmbeddedCoreCloudChatIntegrationTest"
    "#fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage"
)

# The device's system_server PID is read from $FAKE_STATE/pid ("" = not running,
# "offline" = the device does not answer). $FAKE_FAIL names the step that fails,
# and $FAKE_PID_AFTER is the PID once that step has failed.
FAKE_ADB = r"""#!/usr/bin/env bash
state="$FAKE_STATE"
if [[ "$1" == -s ]]; then shift 2; fi
fail() {
  if [[ -n "${FAKE_PID_AFTER-}" ]]; then
    if [[ "$FAKE_PID_AFTER" == gone ]]; then : > "$state/pid"; else echo "$FAKE_PID_AFTER" > "$state/pid"; fi
  fi
  echo 'cmd: Failure calling service package: Broken pipe (32)'
  exit 224
}
case "$*" in
  devices) printf 'List of devices attached\nemulator-5554\tdevice\n' ;;
  wait-for-device|root) ;;
  'shell pidof system_server; echo serea-probe-done')
    [[ "$(cat "$state/pid")" != offline ]] || exit 1
    cat "$state/pid"; echo serea-probe-done ;;
  'shell id') echo 'uid=0(root) gid=0(root)' ;;
  'shell getprop ro.build.version.sdk') echo 35 ;;
  'shell getconf PAGE_SIZE') echo 16384 ;;
  'shell cat /proc/meminfo') echo 'MemAvailable: 4000000 kB' ;;
  'shell iptables -S OUTPUT'|'shell ip6tables -S OUTPUT')
    printf -- '-A OUTPUT -o lo -j ACCEPT\n-A OUTPUT -j REJECT\n' ;;
  'shell pm list packages') [[ "$FAKE_FAIL" != inventory ]] || fail ;;
  install\ *) [[ "$FAKE_FAIL" != install ]] || fail; echo Success ;;
  'shell pm path '*) echo 'package:/data/app/base.apk' ;;
  *'run-as '*) fail ;;
  *) ;;
esac
"""


class ProbeScriptRetryDecisionTests(unittest.TestCase):
    """Runs the real probe script and reads the decision it records."""

    def _run_probe(self, fail: str, pid_after: str) -> tuple[subprocess.CompletedProcess[str], dict[str, str], Path]:
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        temp = Path(temporary.name)
        (temp / "bin").mkdir()
        (temp / "state").mkdir()
        (temp / "state/pid").write_text("1000\n", encoding="utf-8")
        adb = temp / "bin/adb"
        adb.write_text(FAKE_ADB, encoding="utf-8")
        adb.chmod(0o755)
        workspace = temp / "workspace"
        workspace.mkdir()
        (workspace / "tools").symlink_to(ROOT / "tools")
        artifacts = {
            "target": workspace / "android/app/build/outputs/apk/isolated/app-isolated.apk",
            "instrumentation": workspace
            / "android/app/build/outputs/apk/androidTest/isolated/app-isolated-androidTest.apk",
        }
        record: dict[str, object] = {"methods": sorted(METHODS)}
        for name, apk in artifacts.items():
            apk.parent.mkdir(parents=True)
            apk.write_bytes(name.encode())
            record[name] = {"sha256": hashlib.sha256(name.encode()).hexdigest()}
        output = workspace / "android/app/build/outputs/c09c-cloud-core"
        output.mkdir(parents=True)
        (output / "provenance.json").write_text(json.dumps(record), encoding="utf-8")
        evidence = output / "runtime-evidence"
        environment = dict(
            os.environ,
            PATH=f"{temp / 'bin'}:{os.environ['PATH']}",
            FAKE_STATE=str(temp / "state"),
            FAKE_FAIL=fail,
            FAKE_PID_AFTER=pid_after,
            GITHUB_WORKSPACE=str(workspace),
            GITHUB_ACTIONS="true",
            GITHUB_RUN_ID="1",
            GITHUB_RUN_ATTEMPT="1",
            SEREA_DISPOSABLE_CI_EMULATOR="1",
            SEREA_CLOUD_CORE_METHOD=LOOPBACK,
            SEREA_CLOUD_PROBE_MODE="instrumentation",
            SEREA_CLOUD_PROBE_EXPECTED_PAGE_SIZE="16384",
            SEREA_CLOUD_PROBE_EVIDENCE_DIR=str(evidence),
        )
        result = subprocess.run(
            ["bash", str(PROBE)], env=environment, capture_output=True, text=True, timeout=120, check=False
        )
        decision_file = evidence / "pre-test-retry-decision.txt"
        self.assertTrue(decision_file.is_file(), result.stdout + result.stderr)
        decision = dict(
            line.split("=", 1) for line in decision_file.read_text(encoding="utf-8").splitlines()
        )
        return result, decision, evidence

    def test_system_server_death_before_the_test_allows_a_retry(self) -> None:
        for step, pid_after in (
            ("install", "2000"),
            ("install", "gone"),
            ("inventory", "2000"),
        ):
            with self.subTest(step=step, pid_after=pid_after):
                result, decision, evidence = self._run_probe(step, pid_after)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual("true", decision["retry"], result.stderr)
                self.assertEqual("system_server_died", decision["reason"])
                self.assertEqual("1000", decision["system_server_pid_before"])
                self.assertFalse((evidence / "test-started").exists())
                self.assertTrue((evidence / "logcat.txt").is_file())

    def test_pre_test_failure_without_system_server_death_is_not_retried(self) -> None:
        for step in ("install", "inventory"):
            with self.subTest(step=step):
                result, decision, _ = self._run_probe(step, "")
                self.assertNotEqual(0, result.returncode)
                self.assertEqual("false", decision["retry"])
                self.assertEqual("system_server_unchanged", decision["reason"])

    def test_silent_device_is_not_retried(self) -> None:
        _, decision, _ = self._run_probe("install", "offline")
        self.assertEqual("false", decision["retry"])
        self.assertEqual("device_not_answering", decision["reason"])

    def test_failure_after_the_test_started_is_never_retried(self) -> None:
        # run-as is the first device write of the test seed, after every install.
        result, decision, evidence = self._run_probe("after-start", "2000")
        self.assertNotEqual(0, result.returncode)
        self.assertTrue((evidence / "test-started").is_file())
        self.assertEqual("false", decision["retry"])
        self.assertEqual("test_already_started", decision["reason"])

    def test_unknown_baseline_is_not_retried(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            (Path(temporary) / "system-server-baseline.txt").write_text("unknown\n", encoding="utf-8")
            result = subprocess.run(
                ["bash", "-c", 'set -euo pipefail; source "$1"; serea_decide_pre_test_retry x "$2" 224',
                 "decide", str(LIBRARY), temporary],
                capture_output=True,
                text=True,
                check=False,
            )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("retry=false\nreason=no_baseline_pid\n", result.stderr)


def zygote(message: str, tag: str = "Zygote  ", level: str = "I") -> str:
    """One threadtime logcat line."""
    return f"12-29 10:14:01.123   412   412 {level} {tag}: {message}\n"


def born(pid: int) -> str:
    return zygote(f"System server process {pid} has been created")


def died(pid: int) -> str:
    return zygote(f"Exit zygote because system server (pid {pid}) has terminated", level="E")


class RetryGateTests(unittest.TestCase):
    def _gate(
        self,
        decision: str | None = None,
        script_started: bool = False,
        test_started: bool = False,
        used: bool = False,
        log: str | None = None,
    ):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        output = Path(temporary.name)
        evidence = output / "runtime-evidence"
        if script_started or test_started or decision is not None:
            evidence.mkdir()
        if script_started:
            (evidence / "system-server-baseline.txt").write_text("1000\n", encoding="utf-8")
        if decision is not None:
            (evidence / "pre-test-retry-decision.txt").write_text(decision, encoding="utf-8")
        if test_started:
            (evidence / "test-started").write_text("", encoding="utf-8")
        if used:
            (output / "runtime-evidence-first-attempt").mkdir()
        if log is not None:
            (output / "emulator-zygote-attempt-1.txt").write_text(log, encoding="utf-8")
        result = subprocess.run(
            ["bash", str(GATE), str(output)], capture_output=True, text=True, check=False
        )
        return result, output

    def _assert_retried(self, result, output: Path, log: str | None) -> str:
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("::warning title=16 KB probe retried::", result.stdout)
        self.assertFalse((output / "runtime-evidence").exists())
        if log is not None:
            kept_log = output / "emulator-zygote-attempt-1.txt"
            self.assertEqual(log, kept_log.read_text(encoding="utf-8"))
        return (output / "runtime-evidence-first-attempt/pre-test-retry-decision.txt").read_text(
            encoding="utf-8"
        )

    def test_script_decision_keeps_first_attempt_evidence_and_says_so_in_the_log(self) -> None:
        result, output = self._gate("retry=true\nreason=system_server_died\n", script_started=True)
        self.assertIn("reason=system_server_died", result.stdout)
        self._assert_retried(result, output, None)

    def test_matching_zygote_lines_allow_a_retry_when_the_script_never_started(self) -> None:
        brief = (
            "I/Zygote  (  412): System server process 512 has been created\r\n"
            "E/Zygote  (  412): Exit zygote because system server (pid 512) has terminated\r\n"
        )
        for name, log in {
            "threadtime": born(512) + died(512),
            "other zygote lines around": zygote("begin preload") + born(512) + born(900) + died(900),
            "brief format": brief,
        }.items():
            with self.subTest(name):
                result, output = self._gate(log=log)
                kept = output / "emulator-zygote-attempt-1.txt"
                decision = self._assert_retried(result, output, None)
                self.assertIn("reason=system_server_died_before_probe_script\n", decision)
                self.assertTrue(kept.is_file())

    def test_anything_less_than_a_matching_pair_is_refused_without_the_script(self) -> None:
        for name, log in {
            "no log": None,
            "empty log": "",
            "broken pipe only": "cmd: Failure calling service input: Broken pipe (32)\n",
            "boot failure after creation": born(512),
            "boot failure before creation": zygote("begin preload"),
            "termination only": died(512),
            "pid mismatch": born(512) + died(513),
            "pid prefix": born(5120) + died(512),
            "terminated before created": died(512) + born(512),
            "other tag": zygote("System server process 512 has been created", "Other")
            + zygote("Exit zygote because system server (pid 512) has terminated", "Other"),
            "tag only in the message": zygote(
                "Zygote: System server process 512 has been created", "Other"
            )
            + died(512),
            "extra text": born(512).rstrip("\n") + " again\n" + died(512),
        }.items():
            with self.subTest(name):
                result, output = self._gate(log=log)
                self.assertEqual(1, result.returncode, result.stdout + result.stderr)
                self.assertIn("not retried", result.stdout)
                self.assertFalse((output / "runtime-evidence-first-attempt").exists())

    def test_zygote_lines_never_override_a_script_that_started(self) -> None:
        log = born(512) + died(512)
        for name, arguments in {
            "no decision": {"script_started": True},
            "not retryable": {
                "script_started": True,
                "decision": "retry=false\nreason=system_server_unchanged\n",
            },
            "near match": {"script_started": True, "decision": "retry=true-ish\n"},
            "test started": {"test_started": True, "script_started": True, "decision": "retry=true\n"},
            "test marker alone": {"test_started": True},
        }.items():
            with self.subTest(name):
                result, output = self._gate(log=log, **arguments)
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertTrue((output / "runtime-evidence").is_dir())
                self.assertIn("not retried", result.stdout)

    def test_only_one_retry_is_ever_used(self) -> None:
        for name, arguments in {
            "script": {"script_started": True, "decision": "retry=true\n"},
            "logcat": {"log": born(512) + died(512)},
        }.items():
            with self.subTest(name):
                result, _ = self._gate(used=True, **arguments)
                self.assertEqual(1, result.returncode, result.stdout)


class SaveZygoteLogTests(unittest.TestCase):
    def _save(self, raw_text: str | None):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        raw = Path(temporary.name) / "raw.txt"
        saved = Path(temporary.name) / "out/emulator-zygote-attempt-1.txt"
        if raw_text is not None:
            raw.write_text(raw_text, encoding="utf-8")
        result = subprocess.run(
            ["bash", str(SAVE), str(raw), str(saved)], capture_output=True, text=True, check=False
        )
        self.assertEqual(0, result.returncode, result.stderr)
        return result, raw, saved

    def test_only_zygote_lines_are_kept_and_the_raw_file_is_removed(self) -> None:
        secret = zygote("sereaCampaignToken c09c-1-1-abcdef mentions Zygote: here", "TestRunner")
        result, raw, saved = self._save(born(512) + secret + "plain c09c-1-1-abcdef\n" + died(512))
        self.assertEqual(born(512) + died(512), saved.read_text(encoding="utf-8"))
        self.assertFalse(raw.exists())
        self.assertNotIn("c09c-1-1-abcdef", result.stdout)
        self.assertIn("System server process 512 has been created", result.stdout)

    def test_missing_capture_saves_nothing(self) -> None:
        result, _, saved = self._save(None)
        self.assertFalse(saved.exists())
        self.assertIn("No emulator logcat was captured.", result.stdout)


class RetryWorkflowTests(unittest.TestCase):
    def test_exactly_one_gated_retry_on_a_new_emulator_for_16kb_only(self) -> None:
        import yaml

        workflow = yaml.safe_load((ROOT / ".github/workflows/android.yml").read_text(encoding="utf-8"))
        steps = workflow["jobs"]["android-cloud-core-loopback"]["steps"]
        by_id = {step["id"]: step for step in steps if "id" in step}
        first = by_id["cloud-core-runtime"]
        gate = by_id["pre-test-retry"]
        retry = by_id["cloud-core-runtime-retry"]

        self.assertEqual("${{ matrix.expected_page_size == 16384 }}", first["continue-on-error"])
        self.assertEqual("steps.cloud-core-runtime.outcome == 'failure'", gate["if"])
        self.assertEqual("steps.pre-test-retry.outcome == 'success'", retry["if"])
        self.assertEqual(
            [first], [step for step in steps if "continue-on-error" in step],
            "only the first attempt may continue after a failure",
        )
        keep_first, keep_second = steps[steps.index(first) + 1], steps[steps.index(retry) + 1]
        self.assertEqual(steps.index(first) + 2, steps.index(gate))
        self.assertEqual(steps.index(gate) + 1, steps.index(retry))
        self.assertIn("android_pre_test_retry_gate.sh", gate["run"])
        for key in ("uses", "env", "timeout-minutes"):
            self.assertEqual(first[key], retry[key], key)
        first_with, retry_with = dict(first["with"]), dict(retry["with"])
        first_options = first_with.pop("emulator-options")
        self.assertEqual(
            first_options.replace("attempt-1.txt", "attempt-2.txt"), retry_with.pop("emulator-options")
        )
        self.assertEqual(first_with, retry_with)
        self.assertIs(True, retry["with"]["force-avd-creation"])
        self.assertIn(
            "matrix.expected_page_size == 16384 && format('-logcat Zygote:v,*:s -logcat-output "
            "{0}/serea-emulator-logcat-attempt-1.txt', runner.temp)",
            first_options,
        )
        self.assertEqual("always() && matrix.expected_page_size == 16384", keep_first["if"])
        self.assertEqual("always() && steps.pre-test-retry.outcome == 'success'", keep_second["if"])
        for attempt, keep in ((1, keep_first), (2, keep_second)):
            self.assertIn("tools/android_save_zygote_log.sh", keep["run"])
            self.assertIn(f"$RUNNER_TEMP/serea-emulator-logcat-attempt-{attempt}.txt", keep["run"])
            self.assertIn(f"c09c-cloud-core/emulator-zygote-attempt-{attempt}.txt", keep["run"])
        upload = steps[steps.index(keep_second) + 1]
        self.assertEqual("always()", upload["if"])
        self.assertEqual("android/app/build/outputs/c09c-cloud-core/", upload["with"]["path"])

    def test_marker_is_written_before_any_test_dispatch(self) -> None:
        script = textwrap.dedent(PROBE.read_text(encoding="utf-8"))
        marker = script.index('serea_mark_test_started "$evidence"')
        for test_work in ("prepare_isolated_instrumentation_target.sh", "am instrument"):
            self.assertGreater(script.index(test_work), marker, test_work)


if __name__ == "__main__":
    unittest.main()
