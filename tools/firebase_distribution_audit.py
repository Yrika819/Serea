#!/usr/bin/env python3
"""Read-only, fail-closed audit gate for the Firebase CLI distribution tree."""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from collections import deque
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

import android_firebase_distribution as distribution

EXPECTED_PACKAGE_NAME = "serea-rel-c-firebase-cli"
EXPECTED_REPOSITORY = "Yrika819/Serea"
EXPECTED_WORKFLOW_PATH = ".github/workflows/android-personal-beta.yml"
AUDIT_REPORT_VERSION = 2
MAX_AUDIT_OUTPUT_BYTES = 2 * 1024 * 1024
MAX_AUDIT_TIMEOUT_SECONDS = 300
MAX_RECEIPT_AGE_SECONDS = 3600
MAX_FUTURE_CLOCK_SKEW_SECONDS = 60
SEVERITIES = ("info", "low", "moderate", "high", "critical")
COUNT_FIELDS = (*SEVERITIES, "total")
NPM_DEFAULT_FAILURE_SEVERITIES = ("low", "moderate", "high", "critical")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
VERSION_RE = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?$")
NODE_22_RE = re.compile(r"^v22\.[0-9]+\.[0-9]+$")
NPM_VERSION_RE = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?$")


class AuditGateError(RuntimeError):
    """A malformed, stale, unavailable, or policy-rejected audit result."""


def _unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise AuditGateError("JSON contains a duplicate object field.")
        result[key] = value
    return result


def _parse_json(raw: bytes | str, label: str) -> Any:
    try:
        return json.loads(raw, object_pairs_hook=_unique_object)
    except (json.JSONDecodeError, UnicodeDecodeError, TypeError, AuditGateError) as error:
        raise AuditGateError(f"{label} is missing, malformed, or ambiguous.") from error


def _valid_advisory_reference(item: Any) -> bool:
    if isinstance(item, str):
        return bool(item)
    if not isinstance(item, dict):
        return False
    required = {"source", "name", "dependency", "title", "url", "severity", "range", "cwe", "cvss"}
    if not required.issubset(item):
        return False
    if type(item["source"]) is not int or item["source"] < 1:
        return False
    if any(not isinstance(item[key], str) or not item[key] for key in ("name", "dependency", "title", "range")):
        return False
    if not isinstance(item["url"], str) or not item["url"].startswith("https://"):
        return False
    if item["severity"] not in SEVERITIES:
        return False
    cwe = item["cwe"]
    cvss = item["cvss"]
    if not isinstance(cwe, list) or any(not isinstance(value, str) or not value for value in cwe):
        return False
    if not isinstance(cvss, dict) or not {"score", "vectorString"}.issubset(cvss):
        return False
    score = cvss["score"]
    vector = cvss["vectorString"]
    return (
        isinstance(score, (int, float))
        and not isinstance(score, bool)
        and 0 <= score <= 10
        and (vector is None or (isinstance(vector, str) and bool(vector)))
    )


def _valid_fix_available(value: Any) -> bool:
    if isinstance(value, bool):
        return True
    if not isinstance(value, dict):
        return False
    return (
        isinstance(value.get("name"), str)
        and bool(value["name"])
        and isinstance(value.get("version"), str)
        and bool(value["version"])
        and isinstance(value.get("isSemVerMajor"), bool)
    )


def _sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    try:
        with path.open("rb") as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(chunk)
    except OSError as error:
        raise AuditGateError("The exact Firebase CLI manifest or lockfile is unavailable.") from error
    return digest.hexdigest()


def _regular_target(path: Path) -> None:
    if path.is_symlink() or not path.is_file():
        raise AuditGateError("The Firebase CLI manifest and lockfile must be regular checked-out files.")


def _target_identity(package_dir: Path) -> tuple[Path, Path, str, str]:
    if package_dir.is_symlink() or not package_dir.is_dir():
        raise AuditGateError("The Firebase CLI package directory is missing or unsafe.")
    root = package_dir.resolve()
    package_path = root / "package.json"
    lock_path = root / "package-lock.json"
    _regular_target(package_path)
    _regular_target(lock_path)
    package = _parse_json(package_path.read_bytes(), "package.json")
    lock = _parse_json(lock_path.read_bytes(), "package-lock.json")
    if not isinstance(package, dict) or not isinstance(lock, dict):
        raise AuditGateError("The Firebase CLI manifest or lockfile has an invalid root schema.")
    if package.get("name") != EXPECTED_PACKAGE_NAME or package.get("private") is not True:
        raise AuditGateError("The audit target is not the private Firebase CLI package.")
    package_version = package.get("version")
    if not isinstance(package_version, str) or not VERSION_RE.fullmatch(package_version):
        raise AuditGateError("The Firebase CLI package version is missing or invalid.")
    if "overrides" in package or "overrides" in lock:
        raise AuditGateError("Dependency overrides are not approved for the Firebase CLI audit target.")
    if lock.get("name") != package.get("name") or lock.get("version") != package_version:
        raise AuditGateError("package.json and package-lock.json identify different audit targets.")
    if type(lock.get("lockfileVersion")) is not int or lock.get("lockfileVersion") != 3:
        raise AuditGateError("Only the reviewed npm lockfile version 3 schema is accepted.")
    packages = lock.get("packages")
    root_record = packages.get("") if isinstance(packages, dict) else None
    if not isinstance(root_record, dict):
        raise AuditGateError("The npm lockfile is missing its root package record.")
    if root_record.get("name") != package.get("name") or root_record.get("version") != package_version:
        raise AuditGateError("The lockfile root record does not match package.json.")
    for section in ("dependencies", "devDependencies", "optionalDependencies", "peerDependencies"):
        declared = package.get(section, {})
        locked = root_record.get(section, {})
        if not isinstance(declared, dict) or not isinstance(locked, dict) or declared != locked:
            raise AuditGateError("The npm manifest dependency sections do not match the lockfile.")
    direct = package.get("dependencies")
    if not isinstance(direct, dict) or not isinstance(direct.get("firebase-tools"), str):
        raise AuditGateError("The audit target does not pin Firebase CLI as a direct dependency.")
    if not VERSION_RE.fullmatch(direct["firebase-tools"]):
        raise AuditGateError("Firebase CLI must be pinned to an exact stable version.")
    cli_record = packages.get("node_modules/firebase-tools")
    if not isinstance(cli_record, dict) or cli_record.get("version") != direct["firebase-tools"]:
        raise AuditGateError("The lockfile does not resolve the exact declared Firebase CLI version.")
    return root, package_path, _sha256_file(package_path), _sha256_file(lock_path)


def _validate_context(context: dict[str, str]) -> dict[str, str]:
    required = (
        "repository", "ref", "workflow_ref", "source_sha", "checkout_sha", "run_id", "run_attempt"
    )
    if any(not isinstance(context.get(key), str) or not context[key] for key in required):
        raise AuditGateError("The audit source or workflow run provenance is incomplete.")
    try:
        distribution.validate_source(
            context["repository"],
            context["ref"],
            context["workflow_ref"],
            context["source_sha"],
            context["checkout_sha"],
        )
    except distribution.PipelineError as error:
        raise AuditGateError("The audit source is not the exact protected-main workflow checkout.") from error
    for field in ("run_id", "run_attempt"):
        if not context[field].isdigit() or int(context[field]) < 1:
            raise AuditGateError("The audit workflow run ID or attempt is missing or invalid.")
    return {
        "repository": context["repository"],
        "ref": context["ref"],
        "workflow_ref": context["workflow_ref"],
        "source_sha": context["source_sha"].lower(),
        "run_id": context["run_id"],
        "run_attempt": context["run_attempt"],
    }


def _expected_npm_audit_exit(counts: dict[str, int]) -> int:
    return int(any(counts[severity] for severity in NPM_DEFAULT_FAILURE_SEVERITIES))


def _validate_package_severity_graph(records: dict[str, Any]) -> None:
    rank = {severity: index for index, severity in enumerate(SEVERITIES)}
    derived: dict[str, str | None] = {}
    dependents: dict[str, list[str]] = {package_name: [] for package_name in records}
    for package_name, record in records.items():
        via = record["via"]
        advisory_severities = [item["severity"] for item in via if isinstance(item, dict)]
        derived[package_name] = max(advisory_severities, key=rank.__getitem__) if advisory_severities else None
        references = [item for item in via if isinstance(item, str)]
        if any(reference not in records for reference in references):
            raise AuditGateError("npm audit report contains an unresolved vulnerable-package reference.")
        for reference in references:
            dependents[reference].append(package_name)

    # Propagate from advisory-rooted records with a bounded worklist rather than recursive
    # traversal. Rooted cycles inherit their source severity; unrooted cycles remain unresolved.
    pending = deque(package_name for package_name, severity in derived.items() if severity is not None)
    while pending:
        dependency = pending.popleft()
        inherited = derived[dependency]
        if inherited is None:
            raise AuditGateError("npm audit severity propagation entered an unresolved package state.")
        for package_name in dependents[dependency]:
            current = derived[package_name]
            if current is None or rank[inherited] > rank[current]:
                derived[package_name] = inherited
                pending.append(package_name)

    for package_name, record in records.items():
        computed = derived[package_name]
        if computed is None or record["severity"] != computed:
            raise AuditGateError("npm audit package severity contradicts its advisory/reference graph.")


def validate_audit_output(raw: bytes | str, exit_code: int) -> dict[str, int]:
    if not isinstance(exit_code, int) or isinstance(exit_code, bool) or exit_code not in (0, 1):
        raise AuditGateError("npm audit exited abnormally; distribution is blocked.")
    if len(raw if isinstance(raw, bytes) else raw.encode("utf-8")) > MAX_AUDIT_OUTPUT_BYTES:
        raise AuditGateError("npm audit output exceeded the reviewed size limit.")
    report = _parse_json(raw, "npm audit report")
    if not isinstance(report, dict) or "error" in report:
        raise AuditGateError("npm audit did not return a valid vulnerability report.")
    if report.get("auditReportVersion") != AUDIT_REPORT_VERSION:
        raise AuditGateError("npm audit returned an unsupported report schema.")
    metadata = report.get("metadata")
    counts = metadata.get("vulnerabilities") if isinstance(metadata, dict) else None
    records = report.get("vulnerabilities")
    if not isinstance(counts, dict) or set(counts) != set(COUNT_FIELDS) or not isinstance(records, dict):
        raise AuditGateError("npm audit report is missing required schema fields.")
    normalized: dict[str, int] = {}
    for severity in COUNT_FIELDS:
        value = counts.get(severity)
        if not isinstance(value, int) or isinstance(value, bool) or value < 0:
            raise AuditGateError("npm audit report contains an invalid severity count.")
        normalized[severity] = value
    if normalized["total"] != sum(normalized[severity] for severity in SEVERITIES):
        raise AuditGateError("npm audit report severity totals are contradictory.")

    observed = {severity: 0 for severity in SEVERITIES}
    required_fields = {"name", "severity", "isDirect", "via", "effects", "range", "nodes", "fixAvailable"}
    for package_name, record in records.items():
        if not isinstance(package_name, str) or not package_name or not isinstance(record, dict):
            raise AuditGateError("npm audit report contains an invalid package record.")
        if not required_fields.issubset(record) or record.get("name") != package_name:
            raise AuditGateError("npm audit report contains an incomplete package record.")
        severity = record.get("severity")
        via = record.get("via")
        effects = record.get("effects")
        nodes = record.get("nodes")
        fix_available = record.get("fixAvailable")
        if (
            severity not in SEVERITIES
            or not isinstance(record.get("isDirect"), bool)
            or not isinstance(via, list)
            or not via
            or any(not _valid_advisory_reference(item) for item in via)
            or not isinstance(effects, list)
            or any(not isinstance(item, str) for item in effects)
            or not isinstance(record.get("range"), str)
            or not record["range"]
            or not isinstance(nodes, list)
            or not nodes
            or any(not isinstance(item, str) or not item for item in nodes)
            or not _valid_fix_available(fix_available)
        ):
            raise AuditGateError("npm audit report contains an invalid package record.")
        observed[severity] += 1
    if any(observed[severity] != normalized[severity] for severity in SEVERITIES):
        raise AuditGateError("npm audit package records do not match their severity counts.")
    if len(records) != normalized["total"]:
        raise AuditGateError("npm audit package-record total is contradictory.")
    _validate_package_severity_graph(records)
    expected_exit = _expected_npm_audit_exit(normalized)
    if exit_code != expected_exit:
        raise AuditGateError("npm audit exit code contradicts its validated report.")
    return normalized


def _timestamp(value: datetime | None = None) -> str:
    instant = value or datetime.now(timezone.utc)
    if instant.tzinfo is None or instant.utcoffset() is None:
        raise AuditGateError("Audit receipt time must include a timezone.")
    return instant.astimezone(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def _parse_timestamp(value: Any) -> datetime:
    if not isinstance(value, str) or not value.endswith("Z"):
        raise AuditGateError("Audit receipt timestamp is missing or invalid.")
    try:
        result = datetime.fromisoformat(value[:-1] + "+00:00")
    except ValueError as error:
        raise AuditGateError("Audit receipt timestamp is malformed.") from error
    if result.utcoffset() != timedelta(0):
        raise AuditGateError("Audit receipt timestamp must be UTC.")
    return result


def _canonical_json(value: dict[str, Any]) -> bytes:
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True).encode("ascii")


def _seal_receipt(payload: dict[str, Any]) -> dict[str, Any]:
    receipt = dict(payload)
    receipt["receipt_sha256"] = hashlib.sha256(_canonical_json(payload)).hexdigest()
    return receipt


def encode_receipt(receipt: dict[str, Any]) -> str:
    return base64.urlsafe_b64encode(_canonical_json(receipt)).decode("ascii")


def _decode_receipt(encoded: str) -> dict[str, Any]:
    if not isinstance(encoded, str) or not encoded or len(encoded) > 16_384:
        raise AuditGateError("Audit receipt is missing or exceeds its size limit.")
    try:
        raw = base64.b64decode(encoded.encode("ascii"), altchars=b"-_", validate=True)
        value = _parse_json(raw, "audit receipt")
    except (ValueError, UnicodeEncodeError) as error:
        raise AuditGateError("Audit receipt encoding is invalid.") from error
    if not isinstance(value, dict):
        raise AuditGateError("Audit receipt has an invalid root schema.")
    return value


def _validate_receipt_shape(receipt: dict[str, Any]) -> dict[str, Any]:
    digest = receipt.get("receipt_sha256")
    if not isinstance(digest, str) or not SHA256_RE.fullmatch(digest):
        raise AuditGateError("Audit receipt integrity hash is missing or invalid.")
    payload = {key: value for key, value in receipt.items() if key != "receipt_sha256"}
    if hashlib.sha256(_canonical_json(payload)).hexdigest() != digest:
        raise AuditGateError("Audit receipt integrity check failed.")
    required = {
        "schema_version", "repository", "ref", "workflow_ref", "source_sha", "run_id", "run_attempt",
        "package_name", "package_version", "package_json_sha256", "lock_sha256", "node_version",
        "npm_version", "audit_report_version", "audit_report_sha256", "audit_exit_code", "counts",
        "decision", "generated_at",
    }
    if set(payload) != required or payload.get("schema_version") != 1:
        raise AuditGateError("Audit receipt schema is missing, extended, or unsupported.")
    if not isinstance(payload.get("source_sha"), str) or not distribution.COMMIT_SHA_RE.fullmatch(payload["source_sha"]):
        raise AuditGateError("Audit receipt source SHA is malformed.")
    for field in ("package_json_sha256", "lock_sha256", "audit_report_sha256"):
        if not isinstance(payload.get(field), str) or not SHA256_RE.fullmatch(payload[field]):
            raise AuditGateError("Audit receipt contains an invalid digest.")
    if not NODE_22_RE.fullmatch(str(payload.get("node_version", ""))):
        raise AuditGateError("Audit receipt was not produced by the required Node.js 22 runtime.")
    if not NPM_VERSION_RE.fullmatch(str(payload.get("npm_version", ""))):
        raise AuditGateError("Audit receipt npm version is missing or invalid.")
    if payload.get("audit_report_version") != AUDIT_REPORT_VERSION:
        raise AuditGateError("Audit receipt uses an unsupported npm report schema.")
    counts = payload.get("counts")
    if not isinstance(counts, dict) or set(counts) != set(COUNT_FIELDS):
        raise AuditGateError("Audit receipt severity counts are incomplete.")
    for field in COUNT_FIELDS:
        value = counts.get(field)
        if not isinstance(value, int) or isinstance(value, bool) or value < 0:
            raise AuditGateError("Audit receipt contains invalid severity counts.")
    if counts["total"] != sum(counts[severity] for severity in SEVERITIES):
        raise AuditGateError("Audit receipt severity totals are contradictory.")
    exit_code = payload.get("audit_exit_code")
    if type(exit_code) is not int or exit_code != _expected_npm_audit_exit(counts):
        raise AuditGateError("Audit receipt exit code contradicts its vulnerable-package counts.")
    expected_decision = "REJECTED_HIGH_OR_CRITICAL" if counts["high"] or counts["critical"] else "PASS"
    if payload.get("decision") != expected_decision:
        raise AuditGateError("Audit receipt decision contradicts its severity counts.")
    if not isinstance(payload.get("run_id"), str) or not payload["run_id"].isdigit() or int(payload["run_id"]) < 1:
        raise AuditGateError("Audit receipt workflow run ID is invalid.")
    if not isinstance(payload.get("run_attempt"), str) or not payload["run_attempt"].isdigit() or int(payload["run_attempt"]) < 1:
        raise AuditGateError("Audit receipt workflow run attempt is invalid.")
    if payload.get("package_name") != EXPECTED_PACKAGE_NAME:
        raise AuditGateError("Audit receipt identifies the wrong package.")
    if not isinstance(payload.get("package_version"), str) or not VERSION_RE.fullmatch(payload["package_version"]):
        raise AuditGateError("Audit receipt package version is invalid.")
    _parse_timestamp(payload.get("generated_at"))
    return payload


def _safe_environment(scratch: Path) -> dict[str, str]:
    home = scratch / "home"
    cache = scratch / "npm-cache"
    home.mkdir(mode=0o700)
    cache.mkdir(mode=0o700)
    global_config = scratch / "global.npmrc"
    global_config.write_text("", encoding="utf-8")
    global_config.chmod(0o600)
    path = os.environ.get("PATH", "/usr/bin:/bin")
    return {
        "PATH": path,
        "HOME": str(home),
        "TMPDIR": str(scratch),
        "CI": "1",
        "npm_config_cache": str(cache),
        "npm_config_registry": "https://registry.npmjs.org/",
        "npm_config_userconfig": os.devnull,
        "npm_config_globalconfig": str(global_config),
        "npm_config_fund": "false",
        "npm_config_update_notifier": "false",
    }


def _run_tool(
    command: list[str], cwd: Path, environment: dict[str, str], timeout_seconds: int, label: str
) -> subprocess.CompletedProcess[bytes]:
    try:
        result = subprocess.run(
            command,
            cwd=str(cwd),
            env=environment,
            capture_output=True,
            text=False,
            timeout=timeout_seconds,
            check=False,
            shell=False,
        )
    except subprocess.TimeoutExpired as error:
        raise AuditGateError(f"{label} timed out; distribution is blocked.") from error
    except OSError as error:
        raise AuditGateError(f"{label} could not be started; distribution is blocked.") from error
    if len(result.stdout or b"") > MAX_AUDIT_OUTPUT_BYTES or len(result.stderr or b"") > MAX_AUDIT_OUTPUT_BYTES:
        raise AuditGateError(f"{label} output exceeded its size limit; distribution is blocked.")
    return result


def run_distribution_audit(
    package_dir: Path,
    context: dict[str, str],
    *,
    npm_executable: str = "npm",
    node_executable: str = "node",
    timeout_seconds: int = 120,
    now: datetime | None = None,
) -> dict[str, Any]:
    if not isinstance(timeout_seconds, int) or isinstance(timeout_seconds, bool) or not 1 <= timeout_seconds <= MAX_AUDIT_TIMEOUT_SECONDS:
        raise AuditGateError("Audit timeout is outside the allowed bounded range.")
    validated_context = _validate_context(context)
    root, package_path, package_hash_before, lock_hash_before = _target_identity(package_dir)
    package = _parse_json(package_path.read_bytes(), "package.json")
    issued_at = _timestamp(now)
    runner_temp = os.environ.get("RUNNER_TEMP")
    temp_parent = Path(runner_temp) if runner_temp else Path(tempfile.gettempdir())
    if not temp_parent.is_dir():
        raise AuditGateError("The isolated audit temporary directory is unavailable.")
    try:
        with tempfile.TemporaryDirectory(prefix="serea-firebase-audit-", dir=temp_parent) as scratch_name:
            scratch = Path(scratch_name)
            audit_root = scratch / "target"
            audit_root.mkdir(mode=0o700)
            audit_package = audit_root / "package.json"
            audit_lock = audit_root / "package-lock.json"
            shutil.copyfile(package_path, audit_package)
            shutil.copyfile(root / "package-lock.json", audit_lock)
            audit_package.chmod(0o600)
            audit_lock.chmod(0o600)
            if _sha256_file(audit_package) != package_hash_before or _sha256_file(audit_lock) != lock_hash_before:
                raise AuditGateError("The isolated audit target does not match the checked-out manifest and lockfile.")
            environment = _safe_environment(scratch)
            node_result = _run_tool([node_executable, "--version"], audit_root, environment, timeout_seconds, "Node version check")
            npm_result = _run_tool([npm_executable, "--version"], audit_root, environment, timeout_seconds, "npm version check")
            try:
                node_version = (node_result.stdout or b"").decode("utf-8").strip()
                npm_version = (npm_result.stdout or b"").decode("utf-8").strip()
            except UnicodeDecodeError as error:
                raise AuditGateError("Node or npm returned an invalid version string.") from error
            if node_result.returncode != 0 or not NODE_22_RE.fullmatch(node_version):
                raise AuditGateError("The distribution dependency audit requires the configured Node.js 22 runtime.")
            if npm_result.returncode != 0 or not NPM_VERSION_RE.fullmatch(npm_version):
                raise AuditGateError("The distribution dependency audit requires a valid npm runtime.")
            audit_result = _run_tool(
                [npm_executable, "audit", "--json", "--package-lock-only"],
                audit_root,
                environment,
                timeout_seconds,
                "npm audit",
            )
            if _sha256_file(audit_package) != package_hash_before or _sha256_file(audit_lock) != lock_hash_before:
                raise AuditGateError("The isolated manifest or lockfile changed during npm audit.")
    except AuditGateError:
        raise
    except OSError as error:
        raise AuditGateError("The isolated audit workspace could not be created.") from error

    counts = validate_audit_output(audit_result.stdout or b"", audit_result.returncode)
    package_hash_after = _sha256_file(package_path)
    lock_hash_after = _sha256_file(root / "package-lock.json")
    if package_hash_before != package_hash_after or lock_hash_before != lock_hash_after:
        raise AuditGateError("The audited manifest or lockfile changed during npm audit.")
    decision = "REJECTED_HIGH_OR_CRITICAL" if counts["high"] or counts["critical"] else "PASS"
    payload = {
        "schema_version": 1,
        **validated_context,
        "package_name": package["name"],
        "package_version": package["dependencies"]["firebase-tools"],
        "package_json_sha256": package_hash_before,
        "lock_sha256": lock_hash_before,
        "node_version": node_version,
        "npm_version": npm_version,
        "audit_report_version": AUDIT_REPORT_VERSION,
        "audit_report_sha256": hashlib.sha256(audit_result.stdout or b"").hexdigest(),
        "audit_exit_code": audit_result.returncode,
        "counts": counts,
        "decision": decision,
        "generated_at": issued_at,
    }
    return _seal_receipt(payload)


def verify_receipt(
    encoded_receipt: str,
    package_dir: Path,
    context: dict[str, str],
    *,
    now: datetime | None = None,
) -> dict[str, Any]:
    validated_context = _validate_context(context)
    root, package_path, package_hash, lock_hash = _target_identity(package_dir)
    del root
    package = _parse_json(package_path.read_bytes(), "package.json")
    receipt = _decode_receipt(encoded_receipt)
    payload = _validate_receipt_shape(receipt)
    for field, value in validated_context.items():
        if payload.get(field) != value:
            raise AuditGateError("Audit receipt provenance does not match this workflow run.")
    if payload.get("package_json_sha256") != package_hash or payload.get("lock_sha256") != lock_hash:
        raise AuditGateError("Audit receipt does not cover the checked-out manifest and exact lockfile.")
    if payload.get("package_version") != package["dependencies"]["firebase-tools"]:
        raise AuditGateError("Audit receipt does not cover the checked-out Firebase CLI version.")
    created_at = _parse_timestamp(payload["generated_at"])
    current = now or datetime.now(timezone.utc)
    if current.tzinfo is None or current.utcoffset() is None:
        raise AuditGateError("Receipt verification time must include a timezone.")
    age_seconds = (current.astimezone(timezone.utc) - created_at).total_seconds()
    if age_seconds < -MAX_FUTURE_CLOCK_SKEW_SECONDS or age_seconds > MAX_RECEIPT_AGE_SECONDS:
        raise AuditGateError("Audit receipt is stale or has an untrusted future timestamp.")
    if payload["decision"] != "PASS":
        raise AuditGateError("Audit receipt records a High/Critical security rejection.")
    return payload


def _write_outputs(receipt: dict[str, Any], output_path: str | None) -> None:
    if not output_path:
        raise AuditGateError("GitHub job outputs are unavailable; the audit result cannot authorize distribution.")
    values = {
        "receipt": encode_receipt(receipt),
        "decision": receipt["decision"],
        "source_sha": receipt["source_sha"],
        "lock_sha256": receipt["lock_sha256"],
        "run_id": receipt["run_id"],
        "run_attempt": receipt["run_attempt"],
    }
    try:
        with Path(output_path).open("a", encoding="utf-8") as stream:
            for name, value in values.items():
                if "\n" in value or "\r" in value:
                    raise AuditGateError("An audit workflow output contains a line break.")
                stream.write(f"{name}={value}\n")
    except OSError as error:
        raise AuditGateError("GitHub job outputs could not be recorded; distribution is blocked.") from error


def _summary(receipt: dict[str, Any]) -> str:
    counts = receipt["counts"]
    lines = [
        "## Firebase CLI dependency audit gate",
        "",
        f"- **Decision:** `{receipt['decision']}`",
        f"- **Source SHA:** `{receipt['source_sha']}`",
        f"- **Lock SHA-256:** `{receipt['lock_sha256']}`",
        f"- **Package:** `{receipt['package_name']}@{receipt['package_version']}`",
        f"- **Workflow run/attempt:** `{receipt['run_id']}/{receipt['run_attempt']}`",
        f"- **Audit timestamp (UTC):** `{receipt['generated_at']}`",
        f"- **Runtime:** Node `{receipt['node_version']}`, npm `{receipt['npm_version']}`",
        f"- **npm audit exit:** `{receipt['audit_exit_code']}` (validated against the report)",
        f"- **Report SHA-256:** `{receipt['audit_report_sha256']}`",
        "- **Vulnerable package counts by severity:** " + ", ".join(f"{severity}={counts[severity]}" for severity in COUNT_FIELDS),
        "",
        "Raw npm audit output and package advisory detail are not retained in the workflow summary.",
        "",
    ]
    return "\n".join(lines)


def _append_summary(text: str, summary_path: str | None) -> None:
    if not summary_path:
        raise AuditGateError("GitHub step summary is unavailable; the audit result cannot authorize distribution.")
    try:
        with Path(summary_path).open("a", encoding="utf-8") as stream:
            stream.write(text.rstrip() + "\n")
    except OSError as error:
        raise AuditGateError("GitHub step summary could not be recorded.") from error


def _context_from_environment() -> dict[str, str]:
    return {
        "repository": os.environ.get("GITHUB_REPOSITORY", ""),
        "ref": os.environ.get("GITHUB_REF", ""),
        "workflow_ref": os.environ.get("GITHUB_WORKFLOW_REF", ""),
        "source_sha": os.environ.get("GITHUB_SHA", ""),
        "checkout_sha": os.environ.get("CHECKOUT_SHA", ""),
        "run_id": os.environ.get("GITHUB_RUN_ID", ""),
        "run_attempt": os.environ.get("GITHUB_RUN_ATTEMPT", ""),
    }


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)
    audit = subparsers.add_parser("audit", help="Run and attest a lockfile-only npm audit.")
    audit.add_argument("--package-dir", type=Path, required=True)
    audit.add_argument("--npm-executable", default="npm")
    audit.add_argument("--node-executable", default="node")
    audit.add_argument("--timeout-seconds", type=int, default=120)
    verify = subparsers.add_parser("verify", help="Verify the same-run audit receipt before signing inputs.")
    verify.add_argument("--package-dir", type=Path, required=True)
    verify.add_argument("--receipt", required=True)
    return parser


def main(argv: list[str] | None = None) -> int:
    args = _parser().parse_args(argv)
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    try:
        if not summary_path:
            raise AuditGateError("GitHub step summary is unavailable; the audit result cannot authorize distribution.")
        if args.command == "audit":
            receipt = run_distribution_audit(
                args.package_dir,
                _context_from_environment(),
                npm_executable=args.npm_executable,
                node_executable=args.node_executable,
                timeout_seconds=args.timeout_seconds,
            )
            _write_outputs(receipt, os.environ.get("GITHUB_OUTPUT"))
            _append_summary(_summary(receipt), summary_path)
            # A valid High/Critical report is a recorded policy rejection, not an audit/CI failure.
            # The downstream release job requires decision=PASS, so this successful audit cannot authorize delivery.
            return 0
        receipt = verify_receipt(args.receipt, args.package_dir, _context_from_environment())
        _append_summary(
            "## Firebase CLI dependency audit receipt verification\n\n"
            f"- **Decision:** `{receipt['decision']}`\n"
            f"- **Source SHA:** `{receipt['source_sha']}`\n"
            f"- **Lock SHA-256:** `{receipt['lock_sha256']}`\n"
            f"- **Workflow run/attempt:** `{receipt['run_id']}/{receipt['run_attempt']}`\n"
            f"- **Receipt SHA-256:** `{receipt['receipt_sha256']}`\n",
            summary_path,
        )
        return 0
    except AuditGateError as error:
        label = "AUDIT_UNAVAILABLE_OR_INVALID" if args.command == "audit" else "RECEIPT_REJECTED"
        try:
            _append_summary(
                "## Firebase CLI dependency audit gate\n\n"
                f"- **Decision:** `{label}` (fail-closed)\n"
                f"- **Reason:** {error}\n\n"
                "No raw npm output, credentials, or package advisory payload is retained.\n",
                summary_path,
            )
        except AuditGateError:
            pass
        print(f"Personal Beta blocked: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
