#!/usr/bin/env python3
"""Print the stopped state that PackageManager has saved for one package.

Reads package-restrictions.xml (converted to text) on stdin and prints
``true``, ``false`` or ``absent``. The next boot sees this file, not the
in-memory state that dumpsys reports.
"""

from __future__ import annotations

import argparse
import sys
import xml.etree.ElementTree as ElementTree


def saved_stopped_state(document: str, package: str) -> str:
    root = ElementTree.fromstring(document.strip())
    if root.tag != "package-restrictions":
        raise ValueError(f"unexpected root element {root.tag!r}")
    entries = [entry for entry in root.findall("pkg") if entry.get("name") == package]
    if not entries:
        return "absent"
    if len(entries) != 1:
        raise ValueError(f"{len(entries)} entries for {package}")
    stopped = entries[0].get("stopped", "false")
    if stopped not in ("true", "false"):
        raise ValueError(f"unexpected stopped value {stopped!r}")
    return stopped


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("package")
    arguments = parser.parse_args()
    try:
        print(saved_stopped_state(sys.stdin.read(), arguments.package))
    except (ElementTree.ParseError, ValueError) as error:
        print(f"package restrictions could not be read: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
