#!/usr/bin/env python3
"""Fails if a product APK holds the task-proposal gate, its trial or the Core bridge."""

import sys
import zipfile

# Class names as they appear in a DEX string table. The review screen itself,
# directly in assistant/taskproposal, is an ordinary part of the app.
FORBIDDEN_CLASSES = (
    b"app/serea/android/assistant/taskproposal/chat/",
    b"app/serea/android/assistant/taskproposal/core/",
    b"app/serea/android/assistant/taskproposal/trial/",
    b"app/serea/android/core/EmbeddedCore",
    b"uniffi/serea_android_bridge/",
)
FORBIDDEN_LIBRARY = "libserea_android_bridge.so"


def findings(path):
    with zipfile.ZipFile(path) as apk:
        names = apk.namelist()
        dex = [name for name in names if name.startswith("classes") and name.endswith(".dex")]
        if not dex:
            raise SystemExit(f"No DEX in {path}; nothing was checked.")
        found = {name for name in names if name.endswith("/" + FORBIDDEN_LIBRARY)}
        for name in dex:
            content = apk.read(name)
            found.update(marker.decode() for marker in FORBIDDEN_CLASSES if marker in content)
        return sorted(found)


def main(paths):
    if not paths:
        raise SystemExit("Usage: verify_product_apks_exclude_task_proposal.py APK...")
    failed = False
    for path in paths:
        found = findings(path)
        failed = failed or bool(found)
        print(f"{'FAIL' if found else 'PASS'} {path}" + (f": {', '.join(found)}" if found else ""))
    raise SystemExit(1 if failed else 0)


if __name__ == "__main__":
    main(sys.argv[1:])
