#!/usr/bin/env python3
"""Check only AlarmManager's current pending list, not its historical delivery log."""

from __future__ import annotations

import argparse
import sys


class PendingAlarmSectionError(ValueError):
    """Raised when dumpsys output does not expose the pending alarm section."""


def has_pending_alarm(dump: str, action: str) -> bool:
    if not action:
        raise ValueError("alarm action must be non-empty")
    lines = dump.splitlines()
    try:
        start = next(index for index, line in enumerate(lines) if line.strip() == "Pending alarms:")
    except StopIteration as error:
        raise PendingAlarmSectionError("dumpsys alarm output is missing the Pending alarms section") from error

    end = next(
        (index for index in range(start + 1, len(lines)) if lines[index].strip() == "Recent Wakeup History:"),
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
