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


def has_pending_alarm(dump: str, action: str) -> bool:
    if not action:
        raise ValueError("alarm action must be non-empty")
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
    return any(action in line for line in lines[start + 1 : end])


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", help="PendingIntent action to search for")
    args = parser.parse_args()
    try:
        pending = has_pending_alarm(sys.stdin.read(), args.action)
    except PendingAlarmSectionError as error:
        print(str(error), file=sys.stderr)
        return 2
    return 0 if pending else 1


if __name__ == "__main__":
    raise SystemExit(main())
