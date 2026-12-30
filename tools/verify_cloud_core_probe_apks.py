#!/usr/bin/env python3
"""Verify source-bound debug-signed APKs for the disposable Cloud/Core probe lane."""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
import tempfile
import zipfile
from pathlib import Path

TARGET_PACKAGE = "app.serea.android.isolated"
TEST_PACKAGE = TARGET_PACKAGE + ".test"
REQUIRED_METHODS = (
    ("Lapp/serea/android/core/EmbeddedCoreAdapterTest;", "syntheticLifecycle"),
    ("Lapp/serea/android/core/EmbeddedCoreNativeRaceTest;", "cancellationLifecycleRaces"),
    ("Lapp/serea/android/tasks/EmbeddedCoreTaskProposalIntegrationTest;",
     "approvedProposalIsAddedOnceAndRecordedThroughRealCore"),
    ("Lapp/serea/android/tasks/EmbeddedCoreTaskProposalIntegrationTest;",
     "aProposalFromTheChatIsAddedOnceAfterReviewThroughRealCore"),
    ("Lapp/serea/android/tasks/TaskDeadlineReminderOsIntegrationTest;",
     "inexactAlarmReachesTheOsReceiverAndPostsSyntheticNotification"),
    ("Lapp/serea/android/tasks/TaskDeadlineReminderOsIntegrationTest;",
     "inexactAlarmOnUserDisabledChannelDoesNotPostAndWarningReturnsOnResume"),
    ("Lapp/serea/android/tasks/TaskDeadlineReminderOsIntegrationTest;",
     "systemTimeAndTimezoneChangesRestorePendingAlarm"),
    ("Lapp/serea/android/tasks/TaskDeadlineReminderOsIntegrationTest;",
     "scheduleAlarmBeforeHostPermissionRevocation"),
    ("Lapp/serea/android/tasks/TaskDeadlineReminderOsIntegrationTest;",
     "seedSyntheticAlarmForHostReboot"),
    ("Lapp/serea/android/EmbeddedCoreCloudChatIntegrationTest;",

     "fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage"),
    ("Lapp/serea/android/EmbeddedCoreChatHistoryIntegrationTest;",
     "completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply"),
    ("Lapp/serea/android/SyntheticMemoryManagementNativeIntegrationTest;",
     "genericMemoryApiSearchDeleteAndForgetUseFreshOwnerCapabilitiesAndDurableGeneration"),
    ("Lapp/serea/android/SyntheticFormalMemoryRuntimeNativeIntegrationTest;",
     "formalMemoryApiConsumesRoomOutboxAndSupportsAuthorizedManagement"),
)
METHODS = tuple(
    descriptor.replace("/", ".").removesuffix(";").removeprefix("L") + "#" + name
    for descriptor, name in REQUIRED_METHODS
)
CERT_RE = re.compile(r"certificate SHA-256 digest:\s*([0-9a-f:]{64,95})", re.IGNORECASE)


def require_exact_method(dexdump: str, class_descriptor: str, method_name: str) -> None:
    sections = re.split(r"(?=Class descriptor\s*:)", dexdump)
    for section in sections:
        descriptor = re.search(r"Class descriptor\s*:\s*'([^']+)'", section)
        if descriptor and descriptor.group(1) == class_descriptor:
            if re.search(r"\bname\s*:\s*'" + re.escape(method_name) + r"'", section):
                return
    raise ValueError(f"DEX does not contain the exact method {class_descriptor}#{method_name}")


def require_methods_across_dexdumps(dexdumps: list[str], methods=REQUIRED_METHODS) -> None:
    missing = []
    for descriptor, method_name in methods:
        present = False
        for dexdump in dexdumps:
            try:
                require_exact_method(dexdump, descriptor, method_name)
                present = True
                break
            except ValueError:
                continue
        if not present:
            missing.append(f"{descriptor}#{method_name}")
    if missing:
        raise ValueError("DEX lacks exact method(s): " + ", ".join(missing))


def run_tool(argv: list[str]) -> str:
    result = subprocess.run(argv, capture_output=True, text=True, check=False)
    if result.returncode:
        raise ValueError(f"Verification tool failed: {Path(argv[0]).name}")
    return result.stdout + result.stderr


def package_name(aapt: Path, apk: Path) -> str:
    output = run_tool([str(aapt), "dump", "badging", str(apk)])
    match = re.search(r"^package: name='([^']+)'", output, re.MULTILINE)
    if not match:
        raise ValueError("APK package identity is missing")
    return match.group(1)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def signer(apksigner: Path, apk: Path) -> str:
    output = run_tool([str(apksigner), "verify", "--verbose", "--print-certs", str(apk)])
    matches = CERT_RE.findall(output)
    if len(matches) != 1:
        raise ValueError("APK must have exactly one verifiable signing certificate")
    fingerprint = matches[0].replace(":", "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", fingerprint):
        raise ValueError("APK signing certificate fingerprint is malformed")
    return fingerprint


def dex_names_from_archive(names: list[str]) -> list[str]:
    return sorted(name for name in names
                  if re.fullmatch(r"classes(?:[2-9]|[1-9][0-9]+)?\.dex", name))


def verify_method_in_apk(apk: Path, dexdump: Path) -> None:
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory(prefix="serea-dex-") as temporary:
        dex_names = dex_names_from_archive(archive.namelist())
        if not dex_names:
            raise ValueError("Instrumentation APK contains no DEX files")
        dexdumps = []
        for index, name in enumerate(dex_names):
            dex = Path(temporary) / f"classes-{index}.dex"
            dex.write_bytes(archive.read(name))
            dexdumps.append(run_tool([str(dexdump), "-f", str(dex)]))
        require_methods_across_dexdumps(dexdumps)


def verify_manifest(aapt: Path, apk: Path, expected_package: str) -> None:
    if package_name(aapt, apk) != expected_package:
        raise ValueError(f"APK package identity differs from {expected_package}")
    output = run_tool([str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"])
    if "android.permission.INTERNET" not in output:
        raise ValueError(f"{expected_package} must have INTERNET for loopback sockets")
    if "networkSecurityConfig" not in output:
        raise ValueError(f"{expected_package} is missing the loopback network security config")


def verify_embedded_core(apk: Path) -> None:
    with zipfile.ZipFile(apk) as archive:
        names = set(archive.namelist())
    for abi in ("arm64-v8a", "x86_64"):
        if f"lib/{abi}/libserea_android_bridge.so" not in names:
            raise ValueError(f"Embedded Core library missing for {abi}")


def build_provenance(*, target: Path, test: Path, aapt: Path, apksigner: Path,
                     dexdump: Path, source_sha: str, build_sha: str,
                     build_tree: str, run_id: str) -> dict:
    verify_manifest(aapt, target, TARGET_PACKAGE)
    verify_manifest(aapt, test, TEST_PACKAGE)
    verify_method_in_apk(test, dexdump)
    verify_embedded_core(target)
    target_cert = signer(apksigner, target)
    test_cert = signer(apksigner, test)
    if target_cert != test_cert:
        raise ValueError("Target and instrumentation APK certificates differ")
    return {
        "schema": 1,
        "purpose": "SYNTHETIC_CLOUD_CORE_AND_MEMORY_API_INTEGRATION",
        "source_commit": source_sha,
        "build_checkout_commit": build_sha,
        "build_tree": build_tree,
        "workflow_run_id": run_id,
        "methods": list(METHODS),
        "target": {
            "path": target.name,
            "package_id": package_name(aapt, target),
            "sha256": sha256(target),
            "certificate_sha256": target_cert,
            "embedded_core": True,
            "internet_permission": True,
            "network_security_config": "loopback-only cleartext; does not independently block HTTPS egress",
            "owner_candidate_external_policy": (
                "Ordinary Chat stays Demo-only; only the explicit fixed synthetic probe dispatch is enabled; "
                "other Cloud, Google and Gmail transports remain disabled/Fake and no user context is auto-sent."
            ),
        },
        "instrumentation": {
            "path": test.name,
            "package_id": package_name(aapt, test),
            "sha256": sha256(test),
            "certificate_sha256": test_cert,
            "exact_dex_method_verified": True,
        },
        "provider_communication": "NOT_RUN; the disposable emulator runtime applies IPv4 and IPv6 OUTPUT reject rules with loopback allowed",
        "owner_candidate_runtime_firewall": "NOT_INCLUDED; this runtime isolation evidence applies only to the ephemeral CI test emulator",
        "owner_live_probe": "NOT_RUN",
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target", required=True, type=Path)
    parser.add_argument("--test", required=True, type=Path)
    parser.add_argument("--aapt", required=True, type=Path)
    parser.add_argument("--apksigner", required=True, type=Path)
    parser.add_argument("--dexdump", required=True, type=Path)
    parser.add_argument("--source-sha", required=True)
    parser.add_argument("--build-sha", required=True)
    parser.add_argument("--build-tree", required=True)
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    try:
        record = build_provenance(
            target=args.target, test=args.test, aapt=args.aapt, apksigner=args.apksigner,
            dexdump=args.dexdump, source_sha=args.source_sha, build_sha=args.build_sha,
            build_tree=args.build_tree, run_id=args.run_id,
        )
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(record, sort_keys=True, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(record, sort_keys=True))
        return 0
    except (OSError, ValueError, zipfile.BadZipFile) as exc:
        parser.error(str(exc))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
