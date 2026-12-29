#!/usr/bin/env python3
"""Count exact active PendingIntent records from `dumpsys activity intents` output."""

from __future__ import annotations

import argparse
import re
import sys


_RECORD_START = re.compile(r"^\s*#\d+:\s*PendingIntentRecord\{")
_PACKAGE_NAME = re.compile(r"\bpackageName=([A-Za-z0-9_.]+)\b")
_ACTION = re.compile(r"(?:^|\s)act=([^\s}]+)")
_DATA = re.compile(r"(?:^|\s)dat=([^\s}]+)")
_REQUEST_INTENT = re.compile(r"^\s*requestIntent=(.*)$")


def _pending_intent_records(dump: str) -> list[str]:
    records: list[str] = []
    current: list[str] = []
    for line in dump.splitlines():
        if _RECORD_START.match(line):
            if current:
                records.append("\n".join(current))
            current = [line]
        elif current:
            current.append(line)
    if current:
        records.append("\n".join(current))
    return records


def count_task_pending_intents(dump: str, package: str, action: str, identity: str) -> int:
    """Count uncancelled broadcast PendingIntents matching package, action, and data URI."""
    if not package:
        raise ValueError("package must be non-empty")
    if not action:
        raise ValueError("action must be non-empty")
    if not identity:
        raise ValueError("identity must be non-empty")

    count = 0
    for record in _pending_intent_records(dump):
        package_match = _PACKAGE_NAME.search(record)
        if package_match is None or package_match.group(1) != package:
            continue
        if not re.search(r"\btype=broadcastIntent\b", record):
            continue
        if re.search(r"\bcanceled=true\b", record):
            continue

        request_intents = [
            match.group(1)
            for line in record.splitlines()
            if (match := _REQUEST_INTENT.match(line)) is not None
        ]
        if len(request_intents) != 1:
            continue
        request_intent = request_intents[0]
        action_match = _ACTION.search(request_intent)
        data_match = _DATA.search(request_intent)
        if (
            action_match is not None
            and action_match.group(1) == action
            and data_match is not None
            and data_match.group(1) == identity
        ):
            count += 1
    return count


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", help="creator package to match")
    parser.add_argument("action", help="PendingIntent action to match")
    parser.add_argument("--identity", required=True, help="exact PendingIntent data URI")
    parser.add_argument("--expect-count", type=int, required=True, help="required exact record count")
    args = parser.parse_args()
    if args.expect_count < 0:
        parser.error("--expect-count must be non-negative")

    try:
        dump = sys.stdin.read()
        count = count_task_pending_intents(dump, args.package, args.action, args.identity)
    except ValueError as error:
        parser.error(str(error))
    print(f"pending_intent_count={count} expected={args.expect_count}")
    return 0 if count == args.expect_count else 1


if __name__ == "__main__":
    raise SystemExit(main())
