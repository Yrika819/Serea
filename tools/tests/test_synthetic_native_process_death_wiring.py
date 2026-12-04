import os
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


class SyntheticNativeProcessDeathWiringTest(unittest.TestCase):
    def test_debug_phases_are_isolated_and_authorized(self):
        source = (ROOT / "android/app/src/debug/java/app/serea/android/ProcessDeathHarnessReceiver.kt").read_text()
        self.assertIn('"native-memory-seed", "native-memory-verify" -> ISOLATED_PACKAGE', source)
        allowed = source.split('private val DESTRUCTIVE_PHASES = setOf(', 1)[1].split(')', 1)[0]
        self.assertIn('"native-memory-seed"', allowed)
        self.assertIn('"native-memory-verify"', allowed)
        self.assertIn('verifyProcessDeathAuthorization(context, token)', source)
        self.assertIn('consumeProcessDeathAuthorization(context, token)', source)

    def test_ci_mode_is_guarded_and_preserves_result_evidence(self):
        workflow = (ROOT / '.github/workflows/android.yml').read_text()
        script = (ROOT / 'tools/run_android_cloud_core_probe_ci.sh').read_text()
        self.assertIn('case_name: native-memory-process-death', workflow)
        self.assertIn('SEREA_CLOUD_PROBE_MODE: ${{ matrix.mode }}', workflow)
        self.assertIn('SEREA_DISPOSABLE_CI_EMULATOR', script)
        self.assertIn('native-memory-process-death', script)
        native_script = (ROOT / 'tools/run_android_synthetic_native_process_death.sh').read_text()
        self.assertIn('run_android_synthetic_native_process_death.sh', script)
        self.assertIn('native-process-death-status.txt', native_script)
        self.assertIn('verify_cloud_core_probe_apks.py', workflow)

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

    def test_host_requires_native_boundary_and_a_different_process(self):
        version = subprocess.run(['/bin/bash', '-c', '(( BASH_VERSINFO[0] >= 4 ))'], capture_output=True)
        production_script = ROOT / 'tools/run_android_synthetic_native_process_death.sh'
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            script = production_script
            if version.returncode != 0:
                # Bash 3 cannot execute the real guard's mapfile. Exercise only the
                # host state machine with an explicit test double; Linux CI still
                # executes the real guard with Bash 5, and guard refusal is tested above.
                script = root / production_script.name
                script.write_text(production_script.read_text())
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
  if [ -f "$MOCK_STATE" ] && [ "$MOCK_CASE" != "same-pid" ]; then echo 456; else echo 123; fi; exit 0
fi
if [ "$1" = "shell" ] && [ "$2" = "am" ]; then
  case "$*" in *'phase native-memory-seed'*) : > "$MOCK_STATE";; esac
  echo "$*" >> "$MOCK_BROADCASTS"; exit 0
fi
if [ "$1" = "logcat" ]; then
  case "$*" in
    *SereaNativeDeath*) [ -f "$MOCK_STATE" ] && [ "$MOCK_CASE" != "missing-boundary" ] && echo 'NATIVE_SAVED:native-native-memory-seed-123-1';;
    *SereaProcessDeath*) echo 'PASS:fixture-token:campaign-consume:native-campaign-consume-123-1'; echo 'PASS:fixture-token:native-memory-verify:native-native-memory-verify-123-1';;
  esac
  exit 0
fi
exit 2
''')
            adb.chmod(0o755)
            sleep = root / 'sleep'
            sleep.write_text('#!/bin/sh\\nexit 0\\n')
            sleep.chmod(0o755)
            for scenario in ('success', 'missing-boundary', 'same-pid'):
                evidence = root / scenario
                evidence.mkdir()
                state = root / f'{scenario}.state'
                broadcasts = root / f'{scenario}.broadcasts'
                environment = dict(os.environ, CI='true', GITHUB_ACTIONS='true', GITHUB_RUN_ID='123', GITHUB_RUN_ATTEMPT='1',
                                   SEREA_DISPOSABLE_CI_EMULATOR='1', EXPECTED_API_LEVEL='35', ANDROID_SERIAL='',
                                   MOCK_STATE=str(state), MOCK_BROADCASTS=str(broadcasts), MOCK_CASE=scenario,
                                   PATH=f'{root}:/usr/bin:/bin:/usr/sbin:/sbin')
                result = subprocess.run(['/bin/bash', str(script), 'fixture-token', str(evidence)], env=environment, capture_output=True, text=True, timeout=20)
                if scenario == 'success':
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertIn('original_pid=123', (evidence / 'native-process-death-status.txt').read_text())
                    self.assertIn('recovery_pid=456', (evidence / 'native-process-death-status.txt').read_text())
                    for path in evidence.iterdir():
                        self.assertNotIn('fixture-token', path.read_text())
                else:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertFalse((evidence / 'native-process-death-status.txt').exists())
                    self.assertNotIn('phase native-memory-verify', broadcasts.read_text())

    def test_unknown_or_mismatched_probe_mode_is_rejected(self):
        script = ROOT / 'tools/run_android_cloud_core_probe_ci.sh'
        base = dict(os.environ, SEREA_CLOUD_CORE_METHOD='app.serea.android.EmbeddedCoreCloudChatIntegrationTest#fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage', PATH='/nonexistent')
        for mode in ('unknown', 'native-memory-process-death'):
            result = subprocess.run(['/bin/bash', str(script)], env=dict(base, SEREA_CLOUD_PROBE_MODE=mode), capture_output=True, text=True)
            self.assertEqual(result.returncode, 2)


if __name__ == '__main__':
    unittest.main()
