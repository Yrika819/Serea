#!/usr/bin/env python3
"""Extract one runtime permission state from `dumpsys package <package>` output."""

from __future__ import annotations

import argparse
import re
import sys


class RuntimePermissionStateError(ValueError):
    """Raised when the requested user's runtime permission state is absent or ambiguous."""


def runtime_permission_state(dump: str, permission: str, user_id: int = 0) -> str:
    if not permission or user_id < 0:
        raise ValueError("permission must be non-empty and user id must be non-negative")

    user_header = re.compile(r"^\s*User\s+(\d+):")
    runtime_header = re.compile(r"^\s*runtime permissions:\s*$", re.IGNORECASE)
    permission_line = re.compile(
        rf"^\s*{re.escape(permission)}:\s*granted=(true|false)\b",
        re.IGNORECASE,
    )

    in_user = False
    in_runtime_permissions = False
    states: list[str] = []
    for line in dump.splitlines():
        user_match = user_header.match(line)
        if user_match:
            in_user = int(user_match.group(1)) == user_id
            in_runtime_permissions = False
            continue
        if not in_user:
            continue
        if runtime_header.match(line):
            in_runtime_permissions = True
            continue
        if not in_runtime_permissions:
            continue
        permission_match = permission_line.match(line)
        if permission_match:
            states.append(permission_match.group(1).lower())

    if len(states) != 1:
        raise RuntimePermissionStateError(
            f"runtime state for {permission} is missing or ambiguous for user {user_id} (matches={len(states)})"
        )
    return "granted" if states[0] == "true" else "denied"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("permission", help="Android runtime permission name")
    parser.add_argument("--user-id", type=int, default=0)
    args = parser.parse_args()
    try:
        print(runtime_permission_state(sys.stdin.read(), args.permission, args.user_id))
    except (RuntimePermissionStateError, ValueError) as error:
        print(str(error), file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
