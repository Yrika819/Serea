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


class RetryGateTests(unittest.TestCase):
    def _gate(self, decision: str | None, test_started: bool = False, used: bool = False):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        output = Path(temporary.name)
        evidence = output / "runtime-evidence"
        evidence.mkdir()
        if decision is not None:
            (evidence / "pre-test-retry-decision.txt").write_text(decision, encoding="utf-8")
        if test_started:
            (evidence / "test-started").write_text("", encoding="utf-8")
        if used:
            (output / "runtime-evidence-first-attempt").mkdir()
        result = subprocess.run(
            ["bash", str(GATE), str(output)], capture_output=True, text=True, check=False
        )
        return result, output

    def test_qualifying_failure_keeps_first_attempt_evidence_and_says_so_in_the_log(self) -> None:
        result, output = self._gate("retry=true\nreason=system_server_died\n")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("::warning title=16 KB probe retried::", result.stdout)
        self.assertIn("reason=system_server_died", result.stdout)
        kept = output / "runtime-evidence-first-attempt/pre-test-retry-decision.txt"
        self.assertTrue(kept.is_file())
        self.assertFalse((output / "runtime-evidence").exists())

    def test_every_other_failure_fails_the_job_and_leaves_evidence_in_place(self) -> None:
        for name, arguments in {
            "no decision": {"decision": None},
            "not retryable": {"decision": "retry=false\nreason=system_server_unchanged\n"},
            "near match": {"decision": "retry=true-ish\n"},
            "test started": {"decision": "retry=true\n", "test_started": True},
            "retry already used": {"decision": "retry=true\n", "used": True},
        }.items():
            with self.subTest(name):
                result, output = self._gate(**arguments)
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertTrue((output / "runtime-evidence").is_dir())
                self.assertIn("not retried", result.stdout)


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
        self.assertEqual(steps.index(first) + 1, steps.index(gate))
        self.assertEqual(steps.index(gate) + 1, steps.index(retry))
        self.assertIn("android_pre_test_retry_gate.sh", gate["run"])
        for key in ("uses", "env", "with", "timeout-minutes"):
            self.assertEqual(first[key], retry[key], key)
        self.assertIs(True, retry["with"]["force-avd-creation"])
        upload = steps[steps.index(retry) + 1]
        self.assertEqual("always()", upload["if"])
        self.assertEqual("android/app/build/outputs/c09c-cloud-core/", upload["with"]["path"])

    def test_marker_is_written_before_any_test_dispatch(self) -> None:
        script = textwrap.dedent(PROBE.read_text(encoding="utf-8"))
        marker = script.index('serea_mark_test_started "$evidence"')
        for test_work in ("prepare_isolated_instrumentation_target.sh", "am instrument"):
            self.assertGreater(script.index(test_work), marker, test_work)


if __name__ == "__main__":
    unittest.main()
