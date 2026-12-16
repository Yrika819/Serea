#!/usr/bin/env python3
"""Check only AlarmManager's current pending list, not its historical delivery log."""

from __future__ import annotations

import argparse
import re
import sys


class PendingAlarmSectionError(ValueError):
    """Raised when dumpsys output does not expose the pending alarm section."""


def _is_pending_alarm_heading(line: str) -> bool:
    normalized = line.strip().lower()
    return (
        normalized.startswith(("pending alarms:", "pending alarm batches:"))
        or re.fullmatch(r"[\d,]+\s+pending alarms:\s*", normalized) is not None
    )


def _is_pending_alarm_section_end(line: str) -> bool:
    normalized = line.strip().lower()
    return (
        normalized.startswith(
            (
                "pending user blocked background alarms:",
                "pending alarms per uid:",
                "alarm stats:",
            )
        )
        or (normalized.startswith("recent ") and ("history" in normalized or "alarms" in normalized))
    )


def _pending_alarm_lines(dump: str) -> list[str]:
    lines = dump.splitlines()
    try:
        start = next(
            index for index, line in enumerate(lines) if _is_pending_alarm_heading(line)
        )
    except StopIteration as error:
        candidates = [
            line.strip()
            for line in lines
            if "pending" in line.lower() and "alarm" in line.lower()
        ][:10]
        detail = f"; candidates={candidates!r}" if candidates else ""
        raise PendingAlarmSectionError(
            f"dumpsys alarm output is missing the pending-alarm section{detail}"
        ) from error

    end = next(
        (
            index
            for index in range(start + 1, len(lines))
            if _is_pending_alarm_section_end(lines[index])
        ),
        len(lines),
    )
    return lines[start + 1 : end]


def _pending_alarm_records(pending_lines: list[str]) -> list[str]:
    # dumpsys may wrap a single Alarm across lines. Keep each Alarm as a record so
    # identity matches and duplicate detection cannot cross PendingIntent boundaries.
    records: list[str] = []
    current: list[str] = []
    for line in pending_lines:
        if "Alarm{" in line:
            if current:
                records.append("\n".join(current))
            current = [line]
        elif current:
            current.append(line)
    if current:
        records.append("\n".join(current))
    return records


def count_pending_alarms(dump: str, action: str, identity: str | None = None) -> int:
    if not action:
        raise ValueError("alarm action must be non-empty")
    if identity is not None and not identity:
        raise ValueError("alarm identity must be non-empty when supplied")
    pending_lines = _pending_alarm_lines(dump)
    if identity is None:
        return sum(action in record for record in _pending_alarm_records(pending_lines))
    return sum(
        action in record and identity in record
        for record in _pending_alarm_records(pending_lines)
    )


def has_pending_alarm(dump: str, action: str, identity: str | None = None) -> bool:
    if identity is None:
        if not action:
            raise ValueError("alarm action must be non-empty")
        return any(action in line for line in _pending_alarm_lines(dump))
    return count_pending_alarms(dump, action, identity) > 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", help="PendingIntent action to search for")
    parser.add_argument(
        "--identity",
        help="optional data/identity substring that must be in the same pending Alarm record",
    )
    parser.add_argument(
        "--expect-count",
        type=int,
        help="require exactly this many matching Alarm records (requires --identity for task probes)",
    )
    args = parser.parse_args()
    if args.expect_count is not None and args.expect_count < 0:
        parser.error("--expect-count must be non-negative")
    if args.expect_count is not None and not args.identity:
        parser.error("--expect-count requires --identity")
    try:
        dump = sys.stdin.read()
        if args.expect_count is not None:
            count = count_pending_alarms(dump, args.action, args.identity)
            print(f"pending_alarm_count={count} expected={args.expect_count}")
            pending = count == args.expect_count
        else:
            pending = has_pending_alarm(dump, args.action, args.identity)
    except PendingAlarmSectionError as error:
        print(str(error), file=sys.stderr)
        return 2
    return 0 if pending else 1


if __name__ == "__main__":
    raise SystemExit(main())
