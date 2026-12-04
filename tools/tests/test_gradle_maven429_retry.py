import os
import pathlib
import subprocess
import tempfile
import unittest


REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
HELPER = REPO_ROOT / "tools" / "gradle_maven429_retry.sh"
CLI_WRAPPER = REPO_ROOT / "tools" / "gradlew_maven429_retry.sh"


class GradleMaven429RetryTests(unittest.TestCase):
    def run_fake_gradle(self, script_body: str, expected_success: bool):
        with tempfile.TemporaryDirectory() as temporary:
            temp = pathlib.Path(temporary)
            workdir = temp / "work"
            workdir.mkdir()
            counter = temp / "attempts"
            fake_gradle = temp / "gradlew"
            fake_gradle.write_text(
                "#!/usr/bin/env bash\nset -eu\n"
                f"{script_body}\n",
                encoding="utf-8",
            )
            fake_gradle.chmod(0o755)
            command = [
                "bash",
                "-c",
                'source "$1"; run_gradle_with_maven429_retry 3 0 "$2" "$3"',
                "test",
                str(HELPER),
                str(workdir),
                str(fake_gradle),
            ]
            environment = os.environ.copy()
            environment["ATTEMPTS_FILE"] = str(counter)
            result = subprocess.run(command, text=True, capture_output=True, env=environment)
            attempts = int(counter.read_text(encoding="utf-8"))
            self.assertEqual(result.returncode == 0, expected_success, result.stderr)
            return attempts, result

    def test_retries_maven_429_then_succeeds(self):
        attempts, result = self.run_fake_gradle(
            'n=$(cat "$ATTEMPTS_FILE" 2>/dev/null || echo 0); n=$((n + 1)); '
            'echo "$n" > "$ATTEMPTS_FILE"; '
            'if (( n == 1 )); then echo "Received status code 429" >&2; exit 1; fi; '
            'echo "BUILD SUCCESSFUL"',
            True,
        )
        self.assertEqual(attempts, 2)
        self.assertIn("BUILD SUCCESSFUL", result.stdout)
        self.assertIn("retrying attempt 2/3", result.stderr)

    def test_does_not_retry_non_429_failure(self):
        attempts, result = self.run_fake_gradle(
            'n=$(cat "$ATTEMPTS_FILE" 2>/dev/null || echo 0); n=$((n + 1)); '
            'echo "$n" > "$ATTEMPTS_FILE"; echo "Kotlin compilation failed" >&2; exit 7',
            False,
        )
        self.assertEqual(attempts, 1)
        self.assertEqual(result.returncode, 7)
        self.assertNotIn("retrying attempt", result.stderr)

    def test_stops_after_bounded_429_attempts(self):
        attempts, result = self.run_fake_gradle(
            'n=$(cat "$ATTEMPTS_FILE" 2>/dev/null || echo 0); n=$((n + 1)); '
            'echo "$n" > "$ATTEMPTS_FILE"; echo "Received status code 429" >&2; exit 1',
            False,
        )
        self.assertEqual(attempts, 3)
        self.assertEqual(result.returncode, 1)
        self.assertIn("retrying attempt 3/3", result.stderr)

    def test_gradle_cli_wrapper_retries_in_android_working_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            workdir = pathlib.Path(temporary)
            counter = workdir / "attempts"
            fake_gradle = workdir / "gradlew"
            fake_gradle.write_text(
                "#!/usr/bin/env bash\nset -eu\n"
                'n=$(cat "$ATTEMPTS_FILE" 2>/dev/null || echo 0); n=$((n + 1)); '
                'echo "$n" > "$ATTEMPTS_FILE"; '
                'if (( n == 1 )); then echo "HTTP 429" >&2; exit 1; fi; '
                'printf "args=%s\\n" "$*"\n',
                encoding="utf-8",
            )
            fake_gradle.chmod(0o755)
            environment = os.environ.copy()
            environment["ATTEMPTS_FILE"] = str(counter)
            result = subprocess.run(
                ["bash", str(CLI_WRAPPER), "--no-daemon", ":app:assembleDebug"],
                cwd=workdir,
                text=True,
                capture_output=True,
                env=environment,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(counter.read_text(encoding="utf-8"), "2\n")
            self.assertIn("args=--no-daemon :app:assembleDebug", result.stdout)
            self.assertIn("retrying attempt 2/3", result.stderr)


if __name__ == "__main__":
    unittest.main()
