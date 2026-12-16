# P-F1 Task Boot Evidence Fix Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the synthetic API 35/4 KB reboot campaign verify exactly one restored task alarm and the same task-bound PendingIntent using Android-visible evidence, without relaunching instrumentation after its one-use campaign marker is consumed.

**Architecture:** Keep production reminder behavior unchanged. Count matching actions in `dumpsys alarm`, which does not expose the PendingIntent data URI, and verify the exact package/action/data URI in `dumpsys activity intents <isolated-package>`, whose Android 15 dump includes each PendingIntent's `requestIntent`. The existing seed instrumentation remains the only instrumentation invocation and continues its `FLAG_NO_CREATE` identity assertion.

**Tech Stack:** Python 3 standard library, Bash, existing Android instrumentation test APK, GitHub Actions disposable Android emulator.

**Spec:** Current Owner-approved Phase P-R instruction (P-R1 Tasks and P-A), plus repository CI/runtime safety guards in `tools/run_android_task_boot_reconcile_ci.sh`, `tools/android_pending_alarm.py`, and `SereaIsolatedAndroidJUnitRunner.kt`.

## Global Constraints

- Use only the disposable `app.serea.android.isolated` API 35/4 KB CI emulator and synthetic task data.
- Preserve the one-use campaign marker, exact seed-method filter, package isolation, cleanup, provenance, and loopback-only network policy.
- Never invoke instrumentation a second time after the reboot; never launch an Activity before the alarm and task identity proof.
- Keep exact `FLAG_NO_CREATE` verification in the seed instrumentation; do not create or reconcile alarms during host verification.
- Do not use `dumpsys notification --noredact`, personal data, real providers, or physical devices.
- Do not change production reminder scheduling semantics or weaken alarm-count assertions.

---

### Task 1: Characterize Android 15 dump behavior with failing tests

**Files:**
- Modify: `tests/test_android_pending_alarm.py`
- Modify: `tests/test_task_boot_recovery_workflow.py`
- Create: `tests/test_android_pending_intent.py`

**Interfaces:**
- `count_pending_alarms(dump, action, identity=None)` remains the alarm-record counter.
- New parser contract: `count_task_pending_intents(dump, package, action, identity) -> int` counts only active `broadcastIntent` records whose package, action, and data URI all match in one `requestIntent`.

- [x] Write action-only alarm-count tests using the observed Android 15 `Pending alarms` shape, where `tag` and `PendingIntentRecord` are shown but the data URI is absent.
- [x] Add a CLI test for `android_pending_alarm.py ACTION --expect-count 1` without `--identity`.
- [x] Add PendingIntent dump tests for exact match, cross-record non-match, wrong package, and cancelled record.
- [x] Update workflow safety tests to require action-only AlarmManager checks, package-filtered PendingIntent identity proof, one instrumentation invocation, and proof ordering before notification inspection.
- [x] Run the focused tests and confirm RED for the missing parser, the CLI identity requirement, and the old workflow.

### Task 2: Implement fail-closed dump parsers and host sequence

**Files:**
- Modify: `tools/android_pending_alarm.py`
- Create: `tools/android_pending_intent.py`
- Modify: `tools/run_android_task_boot_reconcile_ci.sh`
- Modify: `.github/workflows/android.yml`
- Modify: `tests/test_android_pending_alarm.py`
- Modify: `tests/test_task_boot_recovery_workflow.py`

**Interfaces:**
- `android_pending_alarm.py ACTION --expect-count N` accepts action-only counting; when `--identity` is supplied it still requires action and identity in the same Alarm record.
- `android_pending_intent.py PACKAGE ACTION --identity URI --expect-count N` reads `dumpsys activity intents` from stdin and counts only uncancelled `broadcastIntent` records with matching `packageName` and a single `requestIntent` containing the exact action and data URI.

- [x] Remove the CLI rule that forces an AlarmManager record to expose a PendingIntent URI; preserve same-record identity matching for callers that provide `--identity`.
- [x] Implement the package-scoped PendingIntent record parser and strict CLI with exact-count output and nonzero mismatch status.
- [x] Change pre-reboot checks to require exactly one matching action and capture exact PendingIntent identity evidence from `dumpsys activity intents`.
- [x] Change post-reboot polling to require exactly one matching action plus exactly one same-package/action/task-URI PendingIntent before notification checks.
- [x] Preserve the existing no-foreground-Activity check, single seed instrumentation invocation, and parent-harness uninstall cleanup.
- [x] Wire the new PendingIntent parser test into the existing Android host regression step without changing Formal inventories.
- [x] Run focused Python tests and `bash -n tools/run_android_task_boot_reconcile_ci.sh`; require GREEN.

### Task 3: Review and verify the fix on the branch

**Files:**
- Review: all files changed for Tasks 1–2.
- Evidence: current PR #284 and same-HEAD CI runs.

**Interfaces:**
- The campaign continues to use the existing exact seed test method and existing `task-notification-boot-reconcile` matrix row.
- No production source, new workflow, new PR, or relaxed runtime fence is introduced.

- [ ] Independently review parser boundaries, package/action/data matching, cancellation handling, and host command ordering.
- [ ] Run relevant host unit/workflow tests without local Android SDK/AVD or Gradle/Cargo builds.
- [ ] Commit and push the focused fix to the existing Draft PR branch only after local evidence is green.
- [ ] Run the targeted synthetic API 35/4 KB campaign once on the new HEAD, then allow same-HEAD required CI to settle; do not repeat already-passed tests without new evidence.
- [ ] Record exact HEAD/Tree, test results, host-infrastructure failures, and any outstanding Phase P-R acceptance gaps in the existing acceptance record or PR body.
