from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "tools" / "android_firebase_distribution.py"
WORKFLOW = ROOT / ".github/workflows/android-personal-beta.yml"
sys.path.insert(0, str(ROOT / "tools"))

import android_firebase_distribution as pipeline  # noqa: E402


CERTIFICATE = "a" * 64
SOURCE_SHA = "b" * 40
FIREBASE_APP_ID = "1:1234567890:android:abcdef012345"


class AndroidPersonalBetaDistributionTests(unittest.TestCase):
    def setUp(self):
        self.temp_dir = tempfile.TemporaryDirectory()
        self.root = Path(self.temp_dir.name)
        self.apk = self.root / "personal-beta-signed-test.apk"
        self.apk.write_bytes(b"owner-signed-test-apk")
        self.notes = self.root / "release-notes.txt"
        self.notes.write_text("Serea Personal Beta test release\n", encoding="utf-8")
        self.result_file = self.root / "distribution-result.txt"
        self.marker_file = self.root / "firebase-invocations.txt"
        self.child_env_file = self.root / "firebase-child-environment.json"
        self.credentials_file = self.root / "gha-creds-test.json"
        self.credentials_file.write_text('{"type":"external_account","synthetic":true}\n', encoding="utf-8")
        self.firebase_home = self.root / "firebase-home"
        self.firebase_home.mkdir(mode=0o700)
        self.runner_temp = self.root / "runner-temp"
        self.runner_temp.mkdir(mode=0o700)
        self.cli = self.root / "fake-firebase"

    def tearDown(self):
        self.temp_dir.cleanup()

    def write_fake_firebase(self, stdout: str, stderr: str, exit_code: int) -> None:
        script = "\n".join(
            [
                f"#!{sys.executable}",
                "import json, os, sys",
                f"with open({str(self.marker_file)!r}, 'a', encoding='utf-8') as stream:",
                "    stream.write('called\\n')",
                f"with open({str(self.child_env_file)!r}, 'w', encoding='utf-8') as stream:",
                "    json.dump(dict(os.environ), stream)",
                f"sys.stdout.write({stdout!r})",
                f"sys.stderr.write({stderr!r})",
                f"raise SystemExit({exit_code})",
                "",
            ]
        )
        self.cli.write_text(script, encoding="utf-8")
        self.cli.chmod(0o700)

    def run_deploy(
        self, expected_sha: str | None = None, distribution_enabled: str = "true"
    ) -> subprocess.CompletedProcess[str]:
        env = os.environ.copy()
        env.update(
            {
                "FIREBASE_CLI": str(self.cli),
                "FIREBASE_NODE_BIN": sys.executable,
                "FIREBASE_CLI_HOME": str(self.firebase_home),
                "RUNNER_TEMP": str(self.runner_temp),
                "GOOGLE_APPLICATION_CREDENTIALS": str(self.credentials_file),
                "ACTIONS_ID_TOKEN_REQUEST_URL": "https://token.actions.example.invalid/oidc",
                "ACTIONS_ID_TOKEN_REQUEST_TOKEN": "synthetic-oidc-request-token",
                "GOOGLE_GHA_CREDS_PATH": str(self.credentials_file),
                "GITHUB_TOKEN": "synthetic-github-token",
                "GH_TOKEN": "synthetic-gh-token",
                "SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_PATH": "/sensitive/signing-key.p12",
                "SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_PASSWORD": "synthetic-signing-password",
                "SEREA_FIREBASE_APP_ID": FIREBASE_APP_ID,
                "SEREA_FIREBASE_APPROVED_TESTER_GROUP": "serea-personal-beta",
                "SEREA_FIREBASE_DISTRIBUTION_ENABLED": distribution_enabled,
            }
        )
        return subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "distribute",
                "--apk",
                str(self.apk),
                "--expected-sha256",
                expected_sha or hashlib.sha256(self.apk.read_bytes()).hexdigest(),
                "--release-notes-file",
                str(self.notes),
                "--firebase-credentials-file",
                str(self.credentials_file),
                "--result-file",
                str(self.result_file),
            ],
            env=env,
            capture_output=True,
            text=True,
            check=False,
        )

    def test_firebase_subprocess_receives_only_minimal_wif_and_runtime_environment(self):
        self.write_fake_firebase("uploaded\n", "", 0)
        completed = self.run_deploy()
        self.assertEqual(completed.returncode, 0, completed.stderr)
        child_env = json.loads(self.child_env_file.read_text(encoding="utf-8"))
        self.assertEqual(child_env["HOME"], str(self.firebase_home))
        self.assertEqual(child_env["TMPDIR"], str(self.runner_temp))
        self.assertEqual(child_env["GOOGLE_APPLICATION_CREDENTIALS"], str(self.credentials_file))
        self.assertEqual(
            child_env["PATH"],
            os.pathsep.join((str(Path(sys.executable).parent), os.defpath)),
        )
        for forbidden in (
            "ACTIONS_ID_TOKEN_REQUEST_URL", "ACTIONS_ID_TOKEN_REQUEST_TOKEN", "GOOGLE_GHA_CREDS_PATH",
            "GITHUB_TOKEN", "GH_TOKEN", "SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_PATH",
            "SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_PASSWORD", "SEREA_FIREBASE_APP_ID", "GITHUB_ENV",
            "GITHUB_OUTPUT", "CLOUDSDK_AUTH_CREDENTIAL_FILE_OVERRIDE",
        ):
            self.assertNotIn(forbidden, child_env)

    def test_firebase_distribution_success_suppresses_cli_and_tester_output(self):
        self.write_fake_firebase("uploaded for beta-owner@example.test\n", "token=private\n", 0)
        completed = self.run_deploy()
        self.assertEqual(completed.returncode, 0, completed.stderr)
        self.assertEqual(self.result_file.read_text(encoding="utf-8").strip(), "SUCCESS")
        self.assertEqual(self.marker_file.read_text(encoding="utf-8").strip(), "called")
        self.assertNotIn("beta-owner@example.test", completed.stdout + completed.stderr)
        self.assertNotIn("private", completed.stdout + completed.stderr)

    def test_missing_wif_credential_file_blocks_cli_without_static_key_fallback(self):
        self.write_fake_firebase("should not run\\n", "", 0)
        self.credentials_file.unlink()
        completed = self.run_deploy()
        self.assertNotEqual(completed.returncode, 0)
        self.assertEqual(self.result_file.read_text(encoding="utf-8").strip(), "FAILED_PREFLIGHT")
        self.assertFalse(self.marker_file.exists())
        self.assertNotIn("GOOGLE_APPLICATION_CREDENTIALS_JSON", completed.stdout + completed.stderr)

    def test_firebase_distribution_failure_is_recorded_without_raw_cli_output(self):
        self.write_fake_firebase("", "private Firebase request body\n", 1)
        completed = self.run_deploy()
        self.assertNotEqual(completed.returncode, 0)
        self.assertEqual(self.result_file.read_text(encoding="utf-8").strip(), "FAILED")
        self.assertNotIn("private Firebase request body", completed.stdout + completed.stderr)

    def test_firebase_authorization_denial_is_classified_without_tester_details(self):
        self.write_fake_firebase("", "403 permission denied for beta-owner@example.test\n", 1)
        completed = self.run_deploy()
        self.assertNotEqual(completed.returncode, 0)
        self.assertEqual(self.result_file.read_text(encoding="utf-8").strip(), "FAILED_AUTHORIZATION")
        self.assertIn("authorization was denied", completed.stderr)
        self.assertNotIn("beta-owner@example.test", completed.stdout + completed.stderr)

    def test_checksum_mismatch_blocks_firebase_before_cli_invocation(self):
        self.write_fake_firebase("", "should never run\n", 0)
        completed = self.run_deploy("0" * 64)
        self.assertNotEqual(completed.returncode, 0)
        self.assertEqual(self.result_file.read_text(encoding="utf-8").strip(), "FAILED_CHECKSUM_MISMATCH")
        self.assertFalse(self.marker_file.exists())
        self.assertNotIn("should never run", completed.stdout + completed.stderr)

    def test_owner_disabled_distribution_blocks_firebase_before_cli_invocation(self):
        self.write_fake_firebase("should never run\n", "", 0)
        completed = self.run_deploy(distribution_enabled="false")
        self.assertNotEqual(completed.returncode, 0)
        self.assertEqual(self.result_file.read_text(encoding="utf-8").strip(), "FAILED_PREFLIGHT")
        self.assertFalse(self.marker_file.exists())

    def test_required_checks_must_pass_on_exact_source_sha(self):
        required = ["Linux fast checks", "Full validation"]
        checks = [
            {
                "id": 1,
                "name": "Linux fast checks",
                "head_sha": SOURCE_SHA,
                "status": "completed",
                "conclusion": "success",
                "started_at": "2026-10-22T00:00:00Z",
                "app": {"slug": "github-actions"},
            },
            {
                "id": 2,
                "name": "Full validation",
                "head_sha": SOURCE_SHA,
                "status": "completed",
                "conclusion": "failure",
                "started_at": "2026-10-22T00:01:00Z",
                "app": {"slug": "github-actions"},
            },
        ]
        self.assertEqual(
            pipeline.required_check_failures(required, checks, SOURCE_SHA),
            ["Full validation: latest result is not success"],
        )
        self.assertIn(
            "Full validation: missing on source SHA",
            pipeline.required_check_failures(required, checks[:1], "c" * 40),
        )

    def _apk_tools(self, application_id: str, certificate: str):
        aapt = self.root / "fake-aapt"
        apksigner = self.root / "fake-apksigner"
        aapt.write_text(
            "#!/bin/sh\nprintf \"package: name='" + application_id + "' versionCode='17' versionName='0.1.0-demo'\\n\"\n",
            encoding="utf-8",
        )
        apksigner.write_text(
            "#!/bin/sh\nprintf 'Signer #1 certificate SHA-256 digest: " + certificate + "\\n'\n",
            encoding="utf-8",
        )
        aapt.chmod(0o700)
        apksigner.chmod(0o700)
        return str(aapt), str(apksigner)

    def test_apk_verification_checks_beta_package_version_certificate_and_checksum(self):
        aapt, apksigner = self._apk_tools("app.serea.android.beta", CERTIFICATE)
        verified = pipeline.verify_apk(
            self.apk, "app.serea.android.beta", 17, CERTIFICATE, aapt, apksigner
        )
        self.assertEqual(verified["application_id"], "app.serea.android.beta")
        self.assertEqual(verified["version_code"], "17")
        self.assertEqual(verified["certificate_sha256"], CERTIFICATE.upper())
        self.assertEqual(verified["apk_sha256"], hashlib.sha256(self.apk.read_bytes()).hexdigest())

    def test_apk_identity_certificate_and_version_mismatches_are_rejected(self):
        aapt, apksigner = self._apk_tools("app.serea.android.demo", CERTIFICATE)
        with self.assertRaisesRegex(pipeline.PipelineError, "Application ID"):
            pipeline.verify_apk(self.apk, "app.serea.android.beta", 17, CERTIFICATE, aapt, apksigner)

        aapt, apksigner = self._apk_tools("app.serea.android.beta", "c" * 64)
        with self.assertRaisesRegex(pipeline.PipelineError, "certificate"):
            pipeline.verify_apk(self.apk, "app.serea.android.beta", 17, CERTIFICATE, aapt, apksigner)

        aapt, apksigner = self._apk_tools("app.serea.android.beta", CERTIFICATE)
        for invalid_version in (1, 0, 2_147_483_648):
            with self.assertRaisesRegex(pipeline.PipelineError, "versionCode"):
                pipeline.verify_apk(self.apk, "app.serea.android.beta", invalid_version, CERTIFICATE, aapt, apksigner)

    def test_source_sha_mismatch_blocks_a_non_exact_checkout(self):
        workflow_ref = "Yrika819/Serea/.github/workflows/android-personal-beta.yml@refs/heads/main"
        with self.assertRaisesRegex(pipeline.PipelineError, "(?i)checked-out source SHA"):
            pipeline.validate_source("Yrika819/Serea", "refs/heads/main", workflow_ref, SOURCE_SHA, "c" * 40)
        with self.assertRaisesRegex(pipeline.PipelineError, "protected main"):
            pipeline.validate_source(
                "Yrika819/Serea", "refs/heads/feature", workflow_ref, SOURCE_SHA, SOURCE_SHA
            )

    def test_missing_environment_reviewer_or_protected_branch_policy_is_rejected(self):
        approved_environment = {
            "name": "serea-personal-beta",
            "protection_rules": [{"type": "required_reviewers", "reviewers": [{"type": "User", "id": 1}]}],
            "deployment_branch_policy": {"protected_branches": True, "custom_branch_policies": False},
        }
        pipeline.validate_environment_protection(approved_environment, "serea-personal-beta")

        no_reviewers = {**approved_environment, "protection_rules": []}
        with self.assertRaisesRegex(pipeline.PipelineError, "no required reviewers"):
            pipeline.validate_environment_protection(no_reviewers, "serea-personal-beta")
        unrestricted = {
            **approved_environment,
            "deployment_branch_policy": {"protected_branches": False, "custom_branch_policies": True},
        }
        with self.assertRaisesRegex(pipeline.PipelineError, "protected branches"):
            pipeline.validate_environment_protection(unrestricted, "serea-personal-beta")

    def test_missing_or_unprotected_main_is_rejected(self):
        valid_protection = {
            "required_status_checks": {"strict": True, "contexts": ["Linux fast checks"]},
            "required_pull_request_reviews": {"required_approving_review_count": 1},
            "enforce_admins": {"enabled": True},
        }
        pipeline.validate_main_branch_protection(valid_protection, ["Linux fast checks"])
        for unprotected in (
            {},
            {**valid_protection, "required_status_checks": None},
            {**valid_protection, "required_status_checks": {"contexts": []}},
            {**valid_protection, "required_pull_request_reviews": None},
            {**valid_protection, "enforce_admins": {"enabled": False}},
        ):
            with self.assertRaises(pipeline.PipelineError):
                pipeline.validate_main_branch_protection(unprotected, ["Linux fast checks"])

    def test_version_code_increases_per_new_run_and_blocks_same_run_reruns(self):
        self.assertEqual(pipeline.version_code_for_run("1", "1", "100"), 101)
        self.assertEqual(pipeline.version_code_for_run("2", "1", "100"), 102)
        with self.assertRaisesRegex(pipeline.PipelineError, "reruns reuse"):
            pipeline.version_code_for_run("2", "2", "100")
        with self.assertRaisesRegex(pipeline.PipelineError, "outside Android limits"):
            pipeline.version_code_for_run("2", "1", "2147483646")
        with self.assertRaisesRegex(pipeline.PipelineError, "at least 1"):
            pipeline.version_code_for_run("1", "1", "0")

    def test_firebase_app_id_must_resolve_to_the_beta_package(self):
        apps = {"result": [{"appId": FIREBASE_APP_ID, "packageName": "app.serea.android.beta"}]}
        pipeline.verify_firebase_app(apps, FIREBASE_APP_ID, "app.serea.android.beta")
        apps["result"][0]["packageName"] = "app.serea.android.demo"
        with self.assertRaisesRegex(pipeline.PipelineError, "not bound"):
            pipeline.verify_firebase_app(apps, FIREBASE_APP_ID, "app.serea.android.beta")

    def test_missing_wif_fails_closed_even_if_a_long_lived_key_is_present(self):
        env = {
            "SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_BASE64": "temporary-mock-key-bytes",
            "SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_PASSWORD": "temporary-mock-store-password",
            "SEREA_ANDROID_PERSONAL_BETA_KEY_ALIAS": "personal-beta-test",
            "SEREA_ANDROID_PERSONAL_BETA_KEY_PASSWORD": "temporary-mock-key-password",
            "SEREA_ANDROID_PERSONAL_BETA_CERT_SHA256": CERTIFICATE,
            "SEREA_PERSONAL_BETA_VERSION_CODE_BASELINE": "100",
            "SEREA_REQUIRED_CHECKS_JSON": json.dumps(["Linux fast checks"]),
            "SEREA_FIREBASE_DISTRIBUTION_ENABLED": "true",
            "SEREA_FIREBASE_PROJECT_ID": "serea-personal-beta-test",
            "SEREA_FIREBASE_APP_ID": FIREBASE_APP_ID,
            "SEREA_FIREBASE_APPROVED_TESTER_GROUP": "serea-personal-beta",
            "GOOGLE_APPLICATION_CREDENTIALS_JSON": "must-not-be-used-or-fallback",
        }
        with patch.dict(os.environ, env, clear=True):
            with self.assertRaisesRegex(pipeline.PipelineError, "not configured"):
                pipeline.run_preflight(distribute_requested=True)

    def test_manual_workflow_is_main_only_protected_and_has_no_signed_apk_artifact(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("workflow_dispatch:", workflow)
        self.assertNotIn("pull_request:", workflow)
        self.assertNotIn("pull_request_target:", workflow)
        self.assertNotIn("actions/upload-artifact", workflow)
        self.assertIn("ref: ${{ github.sha }}", workflow)
        self.assertIn("github.ref == 'refs/heads/main'", workflow)
        self.assertIn("name: serea-personal-beta", workflow)
        self.assertIn("branches/main/protection", workflow)
        self.assertIn("verify-main-protection", workflow)
        self.assertNotIn("administration:", workflow)
        self.assertIn("Require protected Environment review and branch policy", workflow)
        self.assertIn("Require active protected-main rules", workflow)
        self.assertIn("actions/attest-build-provenance", workflow)
        self.assertIn("google-github-actions/auth", workflow)
        self.assertIn("workload_identity_provider:", workflow)
        self.assertNotIn("credentials_json:", workflow)
        self.assertNotIn("GOOGLE_APPLICATION_CREDENTIALS_JSON", workflow)
        self.assertNotIn("app.serea.android.demo", workflow)

        artifact_blocks = []
        for path in (ROOT / ".github/workflows").glob("*.yml"):
            text = path.read_text(encoding="utf-8")
            for start in (match.start() for match in re.finditer(r"uses:\s*actions/upload-artifact@", text)):
                next_step = text.find("\n      - name:", start + 1)
                artifact_blocks.append(text[start : next_step if next_step >= 0 else len(text)])
        self.assertFalse(any("app-beta.apk" in block or "outputs/apk/beta" in block for block in artifact_blocks))

        ci_workflow = (ROOT / ".github/workflows/android.yml").read_text(encoding="utf-8")
        self.assertIn("assembleDebug assembleRelease assembleIsolated", ci_workflow)
        self.assertIn(":app:compileBetaKotlin", ci_workflow)
        self.assertNotIn("assembleBeta", ci_workflow)
        self.assertNotIn("outputs/apk/beta", ci_workflow)

    def test_distribution_audit_is_conditional_read_only_and_precedes_signing(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        audit_job = workflow.split("  dependency_audit:", 1)[1].split(
            "  build-verify-attest-distribute:", 1
        )[0]
        release_job = workflow.split("  build-verify-attest-distribute:", 1)[1]

        self.assertIn("if: github.ref == 'refs/heads/main' && inputs.distribute == true", audit_job)
        self.assertIn("permissions:\n      contents: read", audit_job)
        self.assertNotIn("id-token:", audit_job)
        self.assertNotIn("secrets.", audit_job)
        self.assertNotIn("environment:", audit_job)
        self.assertIn("node-version: '22'", audit_job)
        self.assertIn("firebase_distribution_audit.py audit", audit_job)
        self.assertNotIn("npm ci", audit_job)
        self.assertNotIn("npm install", audit_job)
        self.assertIn("needs: dependency_audit", release_job)
        self.assertIn("always()", release_job)
        self.assertIn("inputs.distribute != true", release_job)
        self.assertIn("needs.dependency_audit.result == 'success'", release_job)
        self.assertIn("needs.dependency_audit.outputs.decision == 'PASS'", release_job)
        self.assertIn("needs.dependency_audit.outputs.run_attempt", release_job)
        self.assertIn("needs.dependency_audit.outputs.lock_sha256", release_job)

        receipt_step = workflow.index("Verify same-run dependency audit receipt before signing inputs or WIF")
        for later_gate in (
            "Require protected Environment review and branch policy",
            "Require protected signing and optional distribution settings",
            "Materialize Owner Beta keystore in runner temporary storage",
            "Authenticate to Google Cloud using Workload Identity Federation",
            "Install Firebase CLI without package lifecycle scripts",
        ):
            self.assertGreater(workflow.index(later_gate), receipt_step, later_gate)
        self.assertIn("if: inputs.distribute", workflow[receipt_step : workflow.index("Require protected Environment review")])
        self.assertIn("--receipt \"$AUDIT_RECEIPT\"", workflow[receipt_step : workflow.index("Require protected Environment review")])

    def test_firebase_install_copy_is_receipt_checked_before_and_after_npm_ci(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        install_step = workflow.split("Install Firebase CLI without package lifecycle scripts", 1)[1].split(
            "Materialize Owner Beta keystore in runner temporary storage", 1
        )[0]
        checks = [match.start() for match in re.finditer("firebase_distribution_audit.py verify", install_step)]
        copied = install_step.index('cp tools/firebase-distribution/package.json tools/firebase-distribution/package-lock.json "$cli_dir/"')
        install = install_step.index('"$npm_bin" ci --ignore-scripts --no-audit --no-fund')
        executable_check = install_step.index('test -x "$firebase_cli"')

        self.assertEqual(len(checks), 2)
        self.assertLess(copied, checks[0])
        self.assertLess(checks[0], install)
        self.assertLess(install, checks[1])
        self.assertLess(checks[1], executable_check)
        self.assertIn("AUDIT_RECEIPT:", install_step)
        self.assertEqual(install_step.count('--package-dir "$cli_dir"'), 2)
        self.assertEqual(install_step.count('--receipt "$AUDIT_RECEIPT"'), 2)
        self.assertEqual(install_step.count('CHECKOUT_SHA="$(git rev-parse HEAD)"'), 2)

    def test_signing_key_path_is_step_scoped_and_removed_after_apk_verification(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        materialize = workflow.split("Materialize Owner Beta keystore in runner temporary storage", 1)[1].split(
            "Build the Owner-signed Personal Beta variant", 1
        )[0]
        build = workflow.split("Build the Owner-signed Personal Beta variant", 1)[1].split(
            "Verify Beta APK identity", 1
        )[0]
        key_cleanup = workflow.split("Remove signing key material immediately after APK verification", 1)[1].split(
            "Publish build provenance attestation", 1
        )[0]

        self.assertNotIn("SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_PATH=%s", materialize)
        self.assertNotIn("SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_PATH", materialize)
        self.assertIn("umask 077", materialize)
        self.assertIn('mkdir -m 700 -- "$key_dir"', materialize)
        self.assertIn('base64 --decode 2>/dev/null > "$key_file"', materialize)
        self.assertLess(materialize.index("umask 077"), materialize.index('mkdir -m 700 -- "$key_dir"'))
        self.assertLess(materialize.index("umask 077"), materialize.index('base64 --decode'))
        self.assertIn("ACTIONS_ID_TOKEN_REQUEST_URL: ''", materialize)
        self.assertIn("ACTIONS_ID_TOKEN_REQUEST_TOKEN: ''", materialize)
        self.assertIn(
            "SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_PATH: ${{ runner.temp }}/serea-personal-beta-key/personal-beta.p12",
            build,
        )
        self.assertIn("ACTIONS_ID_TOKEN_REQUEST_URL: ''", build)
        self.assertIn("ACTIONS_ID_TOKEN_REQUEST_TOKEN: ''", build)
        self.assertIn('rm -f -- "$key_file"', key_cleanup)
        self.assertIn('rmdir "$key_dir"', key_cleanup)
        self.assertLess(
            workflow.index("Remove signing key material immediately after APK verification"),
            workflow.index("Publish build provenance attestation"),
        )

    def test_wif_credential_file_and_cli_environment_are_scoped_and_cleaned(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        auth = workflow.split("Authenticate to Google Cloud using Workload Identity Federation", 1)[1].split(
            "Confirm Firebase app ID is registered for the Beta package", 1
        )[0]
        app_list = workflow.split("Confirm Firebase app ID is registered for the Beta package", 1)[1].split(
            "Create generic Firebase release notes", 1
        )[0]
        distribute = workflow.split("Distribute the verified APK directly to the approved Firebase group", 1)[1].split(
            "Remove WIF credentials immediately after Firebase attempt", 1
        )[0]
        cli_install = workflow.split("Install Firebase CLI without package lifecycle scripts", 1)[1].split(
            "Materialize Owner Beta keystore in runner temporary storage", 1
        )[0]
        wif_cleanup = workflow.split("Remove WIF credentials immediately after Firebase attempt", 1)[1].split(
            "Record provenance and Firebase result", 1
        )[0]

        self.assertIn("export_environment_variables: true", auth)
        self.assertIn("cleanup_credentials: true", auth)
        self.assertIn("GOOGLE_APPLICATION_CREDENTIALS=\\n", workflow)
        self.assertIn("env -i", cli_install)
        self.assertIn("--ignore-scripts", cli_install)
        self.assertIn("npm_config_registry=https://registry.npmjs.org/", cli_install)
        self.assertIn("GOOGLE_APPLICATION_CREDENTIALS: ${{ steps.firebase-auth.outputs.credentials_file_path }}", app_list)
        self.assertIn("env -i", app_list)
        self.assertIn("ACTIONS_ID_TOKEN_REQUEST_URL: ''", app_list)
        self.assertIn("ACTIONS_ID_TOKEN_REQUEST_TOKEN: ''", app_list)
        self.assertIn("GOOGLE_APPLICATION_CREDENTIALS: ${{ steps.firebase-auth.outputs.credentials_file_path }}", distribute)
        self.assertIn("--firebase-credentials-file", distribute)
        self.assertIn("ACTIONS_ID_TOKEN_REQUEST_URL: ''", distribute)
        self.assertIn("ACTIONS_ID_TOKEN_REQUEST_TOKEN: ''", distribute)
        self.assertIn("WIF_CREDENTIALS_FILE: ${{ steps.firebase-auth.outputs.credentials_file_path }}", wif_cleanup)
        self.assertIn('rm -f -- "$credential_file"', wif_cleanup)
        self.assertIn("GOOGLE_GHA_CREDS_PATH=\\n", wif_cleanup)
        self.assertLess(
            workflow.index("Remove WIF credentials immediately after Firebase attempt"),
            workflow.index("Record provenance and Firebase result"),
        )
        self.assertNotIn('>> "$GITHUB_PATH"', workflow)
        self.assertNotIn('rm -f "$RUNNER_TEMP"/gha-creds-*.json', workflow)

    def test_id_token_request_environment_is_blank_outside_authentication_and_attestation(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        release_workflow = workflow.split("  build-verify-attest-distribute:", 1)[1]
        protected_steps = (
            "Check out exact workflow dispatch SHA",
            "Verify same-run dependency audit receipt before signing inputs or WIF",
            "Require protected signing and optional distribution settings",
            "Set up Node for the pinned Firebase CLI",
            "Install Firebase CLI without package lifecycle scripts",
            "Build the Owner-signed Personal Beta variant",
            "Verify Beta APK identity, checksum, and Owner certificate",
            "Confirm Firebase app ID is registered for the Beta package",
            "Distribute the verified APK directly to the approved Firebase group",
        )
        for name in protected_steps:
            block = release_workflow.split(f"- name: {name}", 1)[1].split("\n      - name:", 1)[0]
            with self.subTest(step=name):
                self.assertIn("ACTIONS_ID_TOKEN_REQUEST_URL: ''", block)
                self.assertIn("ACTIONS_ID_TOKEN_REQUEST_TOKEN: ''", block)
        for name in (
            "Publish build provenance attestation for the APK digest",
            "Authenticate to Google Cloud using Workload Identity Federation",
        ):
            block = release_workflow.split(f"- name: {name}", 1)[1].split("\n      - name:", 1)[0]
            with self.subTest(step=name):
                self.assertNotIn("ACTIONS_ID_TOKEN_REQUEST_URL: ''", block)
                self.assertNotIn("ACTIONS_ID_TOKEN_REQUEST_TOKEN: ''", block)
        self.assertIn("id-token: write", workflow)

    def test_owner_version_baseline_is_required_for_beta_builds(self):
        required = {
            "SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_BASE64": "temporary-mock-key-bytes",
            "SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_PASSWORD": "temporary-mock-store-password",
            "SEREA_ANDROID_PERSONAL_BETA_KEY_ALIAS": "personal-beta-test",
            "SEREA_ANDROID_PERSONAL_BETA_KEY_PASSWORD": "temporary-mock-key-password",
            "SEREA_ANDROID_PERSONAL_BETA_CERT_SHA256": CERTIFICATE,
            "SEREA_REQUIRED_CHECKS_JSON": json.dumps(["Linux fast checks"]),
        }
        with patch.dict(os.environ, required, clear=True):
            with self.assertRaisesRegex(pipeline.PipelineError, "configuration is missing"):
                pipeline.run_preflight(distribute_requested=False)

    def test_environment_review_gate_is_present_and_documented_for_owner_configuration(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        runbook = (ROOT / "docs/plans/2026-ANDROID-PERSONAL-BETA-SECURE-DISTRIBUTION.md").read_text(
            encoding="utf-8"
        )
        self.assertIn("environment:\n      name: serea-personal-beta", workflow)
        self.assertIn("required reviewers", runbook.lower())
        self.assertIn("protected branches", runbook.lower())
        self.assertIn("at least one pull request approval", runbook.lower())

    def test_contract_workflow_has_no_credentials_or_oidc_permission(self):
        workflow = (ROOT / ".github/workflows/android-personal-beta-contract-tests.yml").read_text(
            encoding="utf-8"
        )
        self.assertIn("pull_request:", workflow)
        self.assertNotIn("secrets.", workflow)
        self.assertNotIn("id-token:", workflow)

    def test_contract_workflow_smokes_the_locked_cli_on_release_node_without_credentials(self):
        workflow = (ROOT / ".github/workflows/android-personal-beta-contract-tests.yml").read_text(
            encoding="utf-8"
        )
        self.assertIn("node-version: '22'", workflow)
        self.assertIn("npm ci --ignore-scripts --no-audit --no-fund", workflow)
        self.assertIn("firebase appdistribution:distribute --help", workflow)
        self.assertNotIn("secrets.", workflow)
        self.assertNotIn("id-token:", workflow)

    def test_firebase_cli_and_transitive_dependencies_are_locked(self):
        package = json.loads((ROOT / "tools/firebase-distribution/package.json").read_text(encoding="utf-8"))
        lock = json.loads((ROOT / "tools/firebase-distribution/package-lock.json").read_text(encoding="utf-8"))
        self.assertEqual(package["dependencies"]["firebase-tools"], "15.40.0")
        firebase_tools = lock["packages"]["node_modules/firebase-tools"]
        self.assertEqual(firebase_tools["version"], "15.40.0")
        self.assertEqual(firebase_tools["dependencies"]["tar"], "^7.5.21")
        self.assertEqual(lock["packages"]["node_modules/tar"]["version"], "7.5.24")
        self.assertEqual(lock["packages"]["node_modules/cross-spawn"]["version"], "7.1.2")
        self.assertEqual(lock["packages"]["node_modules/ws"]["version"], "8.23.2")
        self.assertNotIn("node_modules/google-logging-utils", lock["packages"])


if __name__ == "__main__":
    unittest.main()
