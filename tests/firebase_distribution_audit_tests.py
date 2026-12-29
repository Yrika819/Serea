from __future__ import annotations

import base64
import json
import os
import subprocess
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
import firebase_distribution_audit as audit  # noqa: E402

SOURCE_SHA = "a" * 40
WORKFLOW_REF = "Yrika819/Serea/.github/workflows/android-personal-beta.yml@refs/heads/main"
PACKAGE = {
    "name": "serea-rel-c-firebase-cli",
    "private": True,
    "version": "1.0.0",
    "license": "UNLICENSED",
    "dependencies": {"firebase-tools": "15.40.0"},
}
LOCK = {
    "name": "serea-rel-c-firebase-cli",
    "version": "1.0.0",
    "lockfileVersion": 3,
    "requires": True,
    "packages": {
        "": {
            "name": "serea-rel-c-firebase-cli",
            "version": "1.0.0",
            "license": "UNLICENSED",
            "dependencies": {"firebase-tools": "15.40.0"},
        },
        "node_modules/firebase-tools": {
            "version": "15.40.0",
            "dependencies": {"tar": "^7.5.21"},
        },
        "node_modules/tar": {"version": "7.5.24"},
    },
}


def audit_report(records: dict[str, dict], counts: dict[str, int]) -> bytes:
    return json.dumps(
        {
            "auditReportVersion": 2,
            "vulnerabilities": records,
            "metadata": {
                "vulnerabilities": {
                    "info": counts["info"],
                    "low": counts["low"],
                    "moderate": counts["moderate"],
                    "high": counts["high"],
                    "critical": counts["critical"],
                    "total": counts["total"],
                }
            },
        },
        separators=(",", ":"),
    ).encode()


def advisory(name: str, severity: str, *, source: int = 1) -> dict:
    return {
        "source": source,
        "name": name,
        "dependency": name,
        "title": f"Synthetic {name} advisory",
        "url": f"https://github.com/advisories/{source}",
        "severity": severity,
        "range": "<1.0.0",
        "cwe": [],
        "cvss": {"score": 0.0, "vectorString": None},
    }


def vulnerability(name: str, severity: str) -> dict:
    return {
        "name": name,
        "severity": severity,
        "isDirect": False,
        "via": [advisory(name, severity)],
        "effects": [],
        "range": "<1.0.0",
        "nodes": [f"node_modules/{name}"],
        "fixAvailable": False,
    }


CLEAN_REPORT = audit_report({}, {"info": 0, "low": 0, "moderate": 0, "high": 0, "critical": 0, "total": 0})
MODERATE_REPORT = audit_report(
    {"synthetic-moderate": vulnerability("synthetic-moderate", "moderate")},
    {"info": 0, "low": 0, "moderate": 1, "high": 0, "critical": 0, "total": 1},
)
HIGH_REPORT = audit_report(
    {"synthetic-high": vulnerability("synthetic-high", "high")},
    {"info": 0, "low": 0, "moderate": 0, "high": 1, "critical": 0, "total": 1},
)
INFO_REPORT = audit_report(
    {"synthetic-info": vulnerability("synthetic-info", "info")},
    {"info": 1, "low": 0, "moderate": 0, "high": 0, "critical": 0, "total": 1},
)


class FirebaseDistributionAuditTests(unittest.TestCase):
    def setUp(self):
        self.temp_dir = tempfile.TemporaryDirectory()
        self.root = Path(self.temp_dir.name)
        self.package_dir = self.root / "firebase-distribution"
        self.package_dir.mkdir()
        self.write_target(PACKAGE, LOCK)
        self.context = {
            "repository": "Yrika819/Serea",
            "ref": "refs/heads/main",
            "workflow_ref": WORKFLOW_REF,
            "source_sha": SOURCE_SHA,
            "checkout_sha": SOURCE_SHA,
            "run_id": "49334100623",
            "run_attempt": "1",
        }
        self.now = datetime(2026, 12, 15, 12, 0, tzinfo=timezone.utc)
        self.audit_observation = None

    def tearDown(self):
        self.temp_dir.cleanup()

    def write_target(self, package: dict, lock: dict) -> None:
        (self.package_dir / "package.json").write_text(json.dumps(package), encoding="utf-8")
        (self.package_dir / "package-lock.json").write_text(json.dumps(lock), encoding="utf-8")

    def mock_tools(self, report: bytes, audit_exit: int, *, node_version: str = "v22.23.5", mutate_lock=False):
        calls = []

        def run(command, **kwargs):
            calls.append((command, kwargs))
            if command == ["npm", "audit", "--json", "--package-lock-only"]:
                target = Path(kwargs["cwd"])
                self.audit_observation = {
                    "cwd": target,
                    "files": sorted(path.name for path in target.iterdir()),
                    "package_sha256": audit._sha256_file(target / "package.json"),
                    "lock_sha256": audit._sha256_file(target / "package-lock.json"),
                }
            if command == ["node", "--version"]:
                return subprocess.CompletedProcess(command, 0, f"{node_version}\n".encode(), b"")
            if command == ["npm", "--version"]:
                return subprocess.CompletedProcess(command, 0, b"10.9.9\n", b"")
            if command == ["npm", "audit", "--json", "--package-lock-only"]:
                if mutate_lock:
                    (Path(kwargs["cwd"]) / "package-lock.json").write_text("{}\n", encoding="utf-8")
                return subprocess.CompletedProcess(command, audit_exit, report, b"")
            self.fail(f"unexpected subprocess: {command!r}")

        return calls, run

    def test_audit_uses_clean_copy_without_project_npm_configuration(self):
        (self.package_dir / ".npmrc").write_text(
            "//registry.npmjs.org/:_authToken=${NPM_TOKEN}\n", encoding="utf-8"
        )
        _, fake_run = self.mock_tools(CLEAN_REPORT, 0)
        with patch.object(audit.subprocess, "run", side_effect=fake_run):
            audit.run_distribution_audit(self.package_dir, self.context, now=self.now)
        self.assertIsNotNone(self.audit_observation)
        self.assertNotEqual(self.audit_observation["cwd"], self.package_dir.resolve())
        self.assertEqual(self.audit_observation["files"], ["package-lock.json", "package.json"])
        self.assertEqual(
            self.audit_observation["package_sha256"],
            audit._sha256_file(self.package_dir / "package.json"),
        )
        self.assertEqual(
            self.audit_observation["lock_sha256"],
            audit._sha256_file(self.package_dir / "package-lock.json"),
        )

    def test_zero_vulnerability_report_passes_with_exit_zero(self):
        _, fake_run = self.mock_tools(CLEAN_REPORT, 0)
        with patch.object(audit.subprocess, "run", side_effect=fake_run):
            receipt = audit.run_distribution_audit(
                self.package_dir, self.context, now=self.now
            )
        self.assertEqual(receipt["decision"], "PASS")
        self.assertEqual(receipt["counts"]["total"], 0)
        self.assertEqual(receipt["audit_exit_code"], 0)

    def test_valid_moderate_findings_exit_one_are_recorded_but_do_not_block(self):
        _, fake_run = self.mock_tools(MODERATE_REPORT, 1)
        with patch.object(audit.subprocess, "run", side_effect=fake_run):
            receipt = audit.run_distribution_audit(
                self.package_dir, self.context, now=self.now
            )
        self.assertEqual(receipt["decision"], "PASS")
        self.assertEqual(receipt["counts"], {"info": 0, "low": 0, "moderate": 1, "high": 0, "critical": 0, "total": 1})
        self.assertEqual(receipt["audit_exit_code"], 1)

    def test_package_severity_cannot_hide_a_higher_advisory_severity(self):
        record = vulnerability("synthetic", "moderate")
        record["via"] = [advisory("synthetic", "high")]
        report = audit_report(
            {"synthetic": record},
            {"info": 0, "low": 0, "moderate": 1, "high": 0, "critical": 0, "total": 1},
        )
        with self.assertRaises(audit.AuditGateError):
            audit.validate_audit_output(report, 1)

    def test_unresolved_via_package_reference_fails_closed(self):
        record = vulnerability("synthetic", "moderate")
        record["via"] = ["nonexistent-package"]
        report = audit_report(
            {"synthetic": record},
            {"info": 0, "low": 0, "moderate": 1, "high": 0, "critical": 0, "total": 1},
        )
        with self.assertRaises(audit.AuditGateError):
            audit.validate_audit_output(report, 1)

    def test_indirect_package_cannot_hide_referenced_high_severity(self):
        leaf = vulnerability("leaf", "high")
        wrapper = vulnerability("wrapper", "moderate")
        wrapper["via"] = ["leaf"]
        records = {"wrapper": wrapper, "leaf": leaf}
        counts = {"info": 0, "low": 0, "moderate": 1, "high": 1, "critical": 0, "total": 2}
        with self.assertRaises(audit.AuditGateError):
            audit.validate_audit_output(audit_report(records, counts), 1)

    def test_direct_and_indirect_advisories_and_rooted_reference_cycles_are_consistent(self):
        leaf = vulnerability("leaf", "high")
        leaf["via"] = [advisory("leaf", "moderate", source=10), advisory("leaf", "high", source=11)]
        leaf["isDirect"] = True
        leaf["effects"] = ["wrapper"]
        wrapper = vulnerability("wrapper", "high")
        wrapper["via"] = ["leaf"]
        cycle_a = vulnerability("cycle-a", "low")
        cycle_a["via"] = [advisory("cycle-a", "low", source=20), "cycle-b"]
        cycle_b = vulnerability("cycle-b", "low")
        cycle_b["via"] = ["cycle-a"]
        records = {"leaf": leaf, "wrapper": wrapper, "cycle-a": cycle_a, "cycle-b": cycle_b}
        counts = {"info": 0, "low": 2, "moderate": 0, "high": 2, "critical": 0, "total": 4}
        self.assertEqual(audit.validate_audit_output(audit_report(records, counts), 1), counts)

    def test_unrooted_reference_cycle_is_rejected_without_recursive_traversal(self):
        first = vulnerability("cycle-a", "moderate")
        first["via"] = ["cycle-b"]
        second = vulnerability("cycle-b", "moderate")
        second["via"] = ["cycle-a"]
        counts = {"info": 0, "low": 0, "moderate": 2, "high": 0, "critical": 0, "total": 2}
        with self.assertRaises(audit.AuditGateError):
            audit.validate_audit_output(audit_report({"cycle-a": first, "cycle-b": second}, counts), 1)

    def test_high_finding_is_a_valid_report_but_a_security_rejection(self):
        _, fake_run = self.mock_tools(HIGH_REPORT, 1)
        with patch.object(audit.subprocess, "run", side_effect=fake_run):
            receipt = audit.run_distribution_audit(
                self.package_dir, self.context, now=self.now
            )
        self.assertEqual(receipt["decision"], "REJECTED_HIGH_OR_CRITICAL")
        self.assertEqual(receipt["counts"]["high"], 1)
        self.assertEqual(receipt["run_attempt"], "1")

    def test_info_only_report_matches_npm_default_low_audit_level(self):
        counts = {"info": 1, "low": 0, "moderate": 0, "high": 0, "critical": 0, "total": 1}
        self.assertEqual(audit.validate_audit_output(INFO_REPORT, 0), counts)
        with self.assertRaises(audit.AuditGateError):
            audit.validate_audit_output(INFO_REPORT, 1)
        _, fake_run = self.mock_tools(INFO_REPORT, 0)
        with patch.object(audit.subprocess, "run", side_effect=fake_run):
            receipt = audit.run_distribution_audit(self.package_dir, self.context, now=self.now)
        self.assertEqual(receipt["decision"], "PASS")
        verified = audit.verify_receipt(audit.encode_receipt(receipt), self.package_dir, self.context, now=self.now)
        self.assertEqual(verified["counts"], counts)

    def test_npm_exit_code_must_match_a_valid_audit_report(self):
        for report, exit_code in ((CLEAN_REPORT, 1), (MODERATE_REPORT, 0), (HIGH_REPORT, 2)):
            with self.subTest(exit_code=exit_code):
                with self.assertRaises(audit.AuditGateError):
                    audit.validate_audit_output(report, exit_code)

    def test_missing_malformed_duplicate_and_inconsistent_json_fail_closed(self):
        invalid_reports = (
            b"",
            b"not json",
            b'{"auditReportVersion":2,"auditReportVersion":2}',
            b'{"auditReportVersion":3,"metadata":{"vulnerabilities":{}},"vulnerabilities":{}}',
            b'{"auditReportVersion":2,"metadata":{"error":"registry down"},"vulnerabilities":{}}',
            audit_report(
                {"synthetic": vulnerability("synthetic", "moderate")},
                {"info": 0, "low": 0, "moderate": 0, "high": 0, "critical": 0, "total": 0},
            ),
            audit_report(
                {}, {"info": 0, "low": 0, "moderate": -1, "high": 0, "critical": 0, "total": -1}
            ),
        )
        for raw in invalid_reports:
            with self.subTest(report=raw[:50]):
                with self.assertRaises(audit.AuditGateError):
                    audit.validate_audit_output(raw, 0 if raw == CLEAN_REPORT else 1)

    def test_incomplete_vulnerability_record_fails_schema_validation(self):
        incomplete = audit_report(
            {"synthetic": {"name": "synthetic", "severity": "high"}},
            {"info": 0, "low": 0, "moderate": 0, "high": 1, "critical": 0, "total": 1},
        )
        with self.assertRaises(audit.AuditGateError):
            audit.validate_audit_output(incomplete, 1)

    def test_malformed_advisory_reference_or_fix_record_fails_closed(self):
        for field, value in (("via", [{}]), ("fixAvailable", {})):
            record = vulnerability("synthetic", "moderate")
            record[field] = value
            raw = audit_report(
                {"synthetic": record},
                {"info": 0, "low": 0, "moderate": 1, "high": 0, "critical": 0, "total": 1},
            )
            with self.subTest(field=field), self.assertRaises(audit.AuditGateError):
                audit.validate_audit_output(raw, 1)

    def test_wrong_source_or_checkout_sha_is_rejected_before_audit(self):
        calls, fake_run = self.mock_tools(CLEAN_REPORT, 0)
        context = {**self.context, "checkout_sha": "b" * 40}
        with patch.object(audit.subprocess, "run", side_effect=fake_run):
            with self.assertRaises(audit.AuditGateError):
                audit.run_distribution_audit(self.package_dir, context, now=self.now)
        self.assertEqual(calls, [])

    def test_root_override_and_manifest_lock_mismatch_are_rejected_before_npm(self):
        for package, lock in (
            ({**PACKAGE, "overrides": {"tar": "8.1.8"}}, LOCK),
            (PACKAGE, {**LOCK, "packages": {**LOCK["packages"], "": {**LOCK["packages"][""], "dependencies": {"firebase-tools": "15.39.0"}}}}),
        ):
            with self.subTest(package=package):
                self.write_target(package, lock)
                calls, fake_run = self.mock_tools(CLEAN_REPORT, 0)
                with patch.object(audit.subprocess, "run", side_effect=fake_run):
                    with self.assertRaises(audit.AuditGateError):
                        audit.run_distribution_audit(self.package_dir, self.context, now=self.now)
                self.assertEqual(calls, [])
        self.write_target(PACKAGE, LOCK)

    def test_audit_subprocess_receives_no_inherited_tokens_and_no_package_install(self):
        calls, fake_run = self.mock_tools(MODERATE_REPORT, 1)
        parent_env = {
            "PATH": "/trusted/bin",
            "HOME": "/untrusted/home",
            "NPM_TOKEN": "must-not-propagate",
            "NODE_AUTH_TOKEN": "must-not-propagate",
            "GITHUB_TOKEN": "must-not-propagate",
            "ACTIONS_ID_TOKEN_REQUEST_URL": "must-not-propagate",
            "FIREBASE_TOKEN": "must-not-propagate",
            "GOOGLE_APPLICATION_CREDENTIALS": "/private/key.json",
        }
        with patch.dict(os.environ, parent_env, clear=True), patch.object(audit.subprocess, "run", side_effect=fake_run):
            audit.run_distribution_audit(self.package_dir, self.context, now=self.now)
        audit_call = calls[-1]
        command, kwargs = audit_call
        self.assertEqual(command, ["npm", "audit", "--json", "--package-lock-only"])
        self.assertNotIn("ci", command)
        self.assertNotIn("install", command)
        for secret in (
            "NPM_TOKEN", "NODE_AUTH_TOKEN", "GITHUB_TOKEN", "ACTIONS_ID_TOKEN_REQUEST_URL",
            "FIREBASE_TOKEN", "GOOGLE_APPLICATION_CREDENTIALS",
        ):
            self.assertNotIn(secret, kwargs["env"])
        self.assertNotEqual(kwargs["env"].get("HOME"), "/untrusted/home")
        self.assertEqual(kwargs["env"]["npm_config_registry"], "https://registry.npmjs.org/")
        self.assertEqual(kwargs["env"]["npm_config_userconfig"], os.devnull)
        self.assertEqual(kwargs["cwd"], str(self.audit_observation["cwd"]))
        self.assertNotEqual(Path(kwargs["cwd"]), self.package_dir.resolve())
        self.assertEqual(self.audit_observation["files"], ["package-lock.json", "package.json"])
        self.assertFalse(kwargs["shell"])
        self.assertGreater(kwargs["timeout"], 0)

    def test_wrong_node_major_times_out_and_nonzero_audit_infrastructure_fail_closed(self):
        for node_version in ("v20.20.2", "v24.21.0"):
            _, fake_run = self.mock_tools(CLEAN_REPORT, 0, node_version=node_version)
            with patch.object(audit.subprocess, "run", side_effect=fake_run):
                with self.subTest(node=node_version), self.assertRaises(audit.AuditGateError):
                    audit.run_distribution_audit(self.package_dir, self.context, now=self.now)

        calls = []

        def timeout_run(command, **kwargs):
            calls.append(command)
            if command == ["node", "--version"]:
                return subprocess.CompletedProcess(command, 0, b"v22.23.5\n", b"")
            if command == ["npm", "--version"]:
                return subprocess.CompletedProcess(command, 0, b"10.9.9\n", b"")
            raise subprocess.TimeoutExpired(command, timeout=1, output=b"", stderr=b"private registry detail")

        with patch.object(audit.subprocess, "run", side_effect=timeout_run):
            with self.assertRaises(audit.AuditGateError) as raised:
                audit.run_distribution_audit(self.package_dir, self.context, now=self.now)
        self.assertNotIn("private registry detail", str(raised.exception))

    def test_lock_modified_during_audit_invalidates_receipt(self):
        _, fake_run = self.mock_tools(MODERATE_REPORT, 1, mutate_lock=True)
        with patch.object(audit.subprocess, "run", side_effect=fake_run):
            with self.assertRaises(audit.AuditGateError):
                audit.run_distribution_audit(self.package_dir, self.context, now=self.now)

    def test_cli_outputs_moderates_as_pass_and_high_as_expected_security_rejection(self):
        from contextlib import redirect_stderr
        from io import StringIO

        for report, exit_code, expected_status, expected_return in (
            (MODERATE_REPORT, 1, "PASS", 0),
            (HIGH_REPORT, 1, "REJECTED_HIGH_OR_CRITICAL", 0),
        ):
            with self.subTest(status=expected_status):
                self.write_target(PACKAGE, LOCK)
                output_path = self.root / f"{expected_status}.output"
                summary_path = self.root / f"{expected_status}.summary"
                env = {
                    "GITHUB_REPOSITORY": self.context["repository"],
                    "GITHUB_REF": self.context["ref"],
                    "GITHUB_WORKFLOW_REF": self.context["workflow_ref"],
                    "GITHUB_SHA": self.context["source_sha"],
                    "CHECKOUT_SHA": self.context["checkout_sha"],
                    "GITHUB_RUN_ID": self.context["run_id"],
                    "GITHUB_RUN_ATTEMPT": self.context["run_attempt"],
                    "GITHUB_OUTPUT": str(output_path),
                    "GITHUB_STEP_SUMMARY": str(summary_path),
                }
                _, fake_run = self.mock_tools(report, exit_code)
                stderr = StringIO()
                with patch.dict(os.environ, env), patch.object(audit.subprocess, "run", side_effect=fake_run), redirect_stderr(stderr):
                    result = audit.main(["audit", "--package-dir", str(self.package_dir)])
                self.assertEqual(result, expected_return)
                self.assertIn(f"decision={expected_status}", output_path.read_text(encoding="utf-8"))
                self.assertIn(f"`{expected_status}`", summary_path.read_text(encoding="utf-8"))
                self.assertNotIn("synthetic-high", summary_path.read_text(encoding="utf-8"))
                self.assertNotIn("synthetic-high", stderr.getvalue())

    def test_missing_github_summary_fails_before_running_audit_or_emitting_receipt(self):
        output_path = self.root / "missing-summary.output"
        env = {
            "GITHUB_REPOSITORY": self.context["repository"],
            "GITHUB_REF": self.context["ref"],
            "GITHUB_WORKFLOW_REF": self.context["workflow_ref"],
            "GITHUB_SHA": self.context["source_sha"],
            "CHECKOUT_SHA": self.context["checkout_sha"],
            "GITHUB_RUN_ID": self.context["run_id"],
            "GITHUB_RUN_ATTEMPT": self.context["run_attempt"],
            "GITHUB_OUTPUT": str(output_path),
        }
        with patch.dict(os.environ, env, clear=True), patch.object(audit.subprocess, "run") as run:
            result = audit.main(["audit", "--package-dir", str(self.package_dir)])
        self.assertEqual(result, 1)
        run.assert_not_called()
        self.assertFalse(output_path.exists())

    def test_cli_classifies_audit_timeout_as_infrastructure_failure_not_security_rejection(self):
        from contextlib import redirect_stderr
        from io import StringIO

        output_path = self.root / "infrastructure.output"
        summary_path = self.root / "infrastructure.summary"
        env = {
            "GITHUB_REPOSITORY": self.context["repository"],
            "GITHUB_REF": self.context["ref"],
            "GITHUB_WORKFLOW_REF": self.context["workflow_ref"],
            "GITHUB_SHA": self.context["source_sha"],
            "CHECKOUT_SHA": self.context["checkout_sha"],
            "GITHUB_RUN_ID": self.context["run_id"],
            "GITHUB_RUN_ATTEMPT": self.context["run_attempt"],
            "GITHUB_OUTPUT": str(output_path),
            "GITHUB_STEP_SUMMARY": str(summary_path),
        }
        calls = []

        def timeout_run(command, **kwargs):
            calls.append(command)
            if command == ["node", "--version"]:
                return subprocess.CompletedProcess(command, 0, b"v22.23.5\n", b"")
            if command == ["npm", "--version"]:
                return subprocess.CompletedProcess(command, 0, b"10.9.9\n", b"")
            raise subprocess.TimeoutExpired(command, timeout=1, stderr=b"private registry response")
        stderr = StringIO()
        with patch.dict(os.environ, env), patch.object(audit.subprocess, "run", side_effect=timeout_run), redirect_stderr(stderr):
            result = audit.main(["audit", "--package-dir", str(self.package_dir)])
        self.assertEqual(result, 1)
        self.assertTrue(any(command[:2] == ["npm", "audit"] for command in calls))
        self.assertFalse(output_path.exists())
        summary = summary_path.read_text(encoding="utf-8")
        self.assertIn("AUDIT_UNAVAILABLE_OR_INVALID", summary)
        self.assertNotIn("REJECTED_HIGH_OR_CRITICAL", summary)
        self.assertNotIn("private registry response", summary + stderr.getvalue())

    def test_receipt_is_bound_to_exact_source_lock_run_and_attempt(self):
        _, fake_run = self.mock_tools(MODERATE_REPORT, 1)
        with patch.object(audit.subprocess, "run", side_effect=fake_run):
            receipt = audit.run_distribution_audit(self.package_dir, self.context, now=self.now)
        encoded = audit.encode_receipt(receipt)
        verified = audit.verify_receipt(
            encoded, self.package_dir, self.context, now=self.now + timedelta(minutes=5)
        )
        self.assertEqual(verified["decision"], "PASS")
        for changed_context in (
            {**self.context, "source_sha": "b" * 40, "checkout_sha": "b" * 40},
            {**self.context, "run_id": "49334100624"},
            {**self.context, "run_attempt": "2"},
        ):
            with self.subTest(context=changed_context), self.assertRaises(audit.AuditGateError):
                audit.verify_receipt(encoded, self.package_dir, changed_context, now=self.now)
        (self.package_dir / "package-lock.json").write_text("{}\n", encoding="utf-8")
        with self.assertRaises(audit.AuditGateError):
            audit.verify_receipt(encoded, self.package_dir, self.context, now=self.now)

    def test_receipt_binds_install_copy_and_rejects_preinstall_and_postinstall_mutations(self):
        _, fake_run = self.mock_tools(MODERATE_REPORT, 1)
        with patch.object(audit.subprocess, "run", side_effect=fake_run):
            receipt = audit.run_distribution_audit(self.package_dir, self.context, now=self.now)
        encoded = audit.encode_receipt(receipt)
        copied = self.root / "copied-firebase-cli"
        copied.mkdir()
        for filename in ("package.json", "package-lock.json"):
            (copied / filename).write_bytes((self.package_dir / filename).read_bytes())

        manifest = copied / "package.json"
        manifest_bytes = manifest.read_bytes()
        manifest.write_bytes(manifest_bytes + b"\n")  # altered copy before npm ci
        with self.assertRaises(audit.AuditGateError):
            audit.verify_receipt(encoded, copied, self.context, now=self.now)
        manifest.write_bytes(manifest_bytes)
        audit.verify_receipt(encoded, copied, self.context, now=self.now)  # exact audited copy

        lock = copied / "package-lock.json"
        lock_bytes = lock.read_bytes()
        lock.write_bytes(lock_bytes + b"\n")  # simulate npm ci or install-time mutation
        with self.assertRaises(audit.AuditGateError):
            audit.verify_receipt(encoded, copied, self.context, now=self.now)

    def test_stale_future_tampered_and_security_rejection_receipts_cannot_authorize(self):
        _, fake_run = self.mock_tools(MODERATE_REPORT, 1)
        with patch.object(audit.subprocess, "run", side_effect=fake_run):
            receipt = audit.run_distribution_audit(self.package_dir, self.context, now=self.now)
        encoded = audit.encode_receipt(receipt)
        with self.assertRaises(audit.AuditGateError):
            audit.verify_receipt(encoded, self.package_dir, self.context, now=self.now + timedelta(seconds=audit.MAX_RECEIPT_AGE_SECONDS + 1))
        with self.assertRaises(audit.AuditGateError):
            audit.verify_receipt(encoded, self.package_dir, self.context, now=self.now - timedelta(seconds=61))
        tampered = json.loads(base64.urlsafe_b64decode(encoded.encode()).decode())
        tampered["counts"]["moderate"] = 0
        with self.assertRaises(audit.AuditGateError):
            audit.verify_receipt(audit.encode_receipt(tampered), self.package_dir, self.context, now=self.now)

        self.write_target(PACKAGE, LOCK)
        _, high_run = self.mock_tools(HIGH_REPORT, 1)
        with patch.object(audit.subprocess, "run", side_effect=high_run):
            blocked = audit.run_distribution_audit(self.package_dir, self.context, now=self.now)
        with self.assertRaises(audit.AuditGateError):
            audit.verify_receipt(audit.encode_receipt(blocked), self.package_dir, self.context, now=self.now)


if __name__ == "__main__":
    unittest.main()
