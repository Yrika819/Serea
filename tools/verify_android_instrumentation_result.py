#!/usr/bin/env python3
"""Fail closed unless an exact instrumentation invocation reports one passing test."""
from __future__ import annotations

import re
import sys
from pathlib import Path


def accepts_exactly_one_pass(exit_code: int, output: str) -> bool:
    if exit_code != 0:
        return False
    if "FAILURES!!!" in output or "INSTRUMENTATION_FAILED" in output:
        return False
    if re.search(r"(?m)^\s*OK \(0 tests\)\s*$", output):
        return False
    return len(re.findall(r"(?m)^\s*OK \(1 test\)\s*$", output)) == 1


def main(argv: list[str]) -> int:
    if len(argv) != 3:
        print("usage: verify_android_instrumentation_result.py EXIT_CODE OUTPUT_FILE", file=sys.stderr)
        return 2
    try:
        exit_code = int(argv[1], 10)
        output = Path(argv[2]).read_text(encoding="utf-8", errors="replace")
    except (ValueError, OSError) as error:
        print(f"cannot validate instrumentation result: {error}", file=sys.stderr)
        return 2
    if not accepts_exactly_one_pass(exit_code, output):
        print("instrumentation must exit successfully and report exactly one passing test", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
