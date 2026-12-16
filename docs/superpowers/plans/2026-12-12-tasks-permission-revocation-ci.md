# Android Tasks Permission-Revocation Lifecycle Probe Implementation Plan

> **For agentic workers:** Implement inline in the active PR #284 worktree. This plan is scoped to one synthetic CI test; do not create a new PR or use a persistent/local AVD.

**Goal:** Verify a scheduled synthetic task alarm survives an actual `POST_NOTIFICATIONS` runtime-permission revoke and target-process death, does not post a notification, and exposes the actionable warning after the app is relaunched.

**Architecture:** The test APK schedules one near-future alarm and returns before the host revokes permission. A host-only mode then launches/backgrounds the isolated app, revokes the permission with `pm`, confirms process death and permission denial, observes the one-shot alarm dispatch with no active synthetic notification, and relaunches `TasksActivity` to inspect its accessibility tree. The existing exact-method runner and fresh-namespace guard remain in force; the test is not added to the persistent-AVD allowlist.

**Tech Stack:** Kotlin Android instrumentation, `UiAutomator`/`uiautomator dump`, `adb`, existing isolated APK provenance and instrumentation-result verifiers, GitHub Actions API 35/4KB emulator.

**Spec:** Active objective P-R1 Tasks notification lifecycle requirements; existing review finding T1 in `docs/reviews/2026-12-12-code-review-report-cr-20261212-p284g1e2e02abd.md`.

## Global Constraints

- Use synthetic task data and a uniquely seeded CI package only.
- Do not run a local AVD, touch a physical device, or invoke real services/accounts.
- Keep the exact-method allowlist, APK provenance/signature checks, egress rejection, and package uninstall cleanup.
- Do not use `force-stop`, clear app data, or alter shared/persistent AVD state; `pm revoke` is scoped only to the disposable CI package.
- Do not claim exact-time alarm behavior; retain the existing bounded inexact-alarm observation window.

---

### Task 1: Add a schedule-and-return instrumentation phase

**Files:**
- Modify `android/app/src/embeddedCoreAndroidTest/java/app/serea/android/tasks/TaskDeadlineReminderOsIntegrationTest.kt`.

**Deliverable:** One exact `@Test` method creates a fresh encrypted synthetic task and channel, requires the host-granted POST_NOTIFICATIONS permission, schedules one `setAndAllowWhileIdle` alarm with enough host orchestration margin, verifies the pending action, emits only a synthetic task ID/deadline marker, backgrounds TasksActivity, and returns without deleting the task/channel. Add a debug-only, task-ID-free receiver log for the `PERMISSION_BLOCKED` result so host evidence proves the callback ran.

- [ ] Confirm the method is reachable only through an exact filter and leaves the existing success/channel-disabled tests independent.
- [ ] Preserve the synthetic task until host-side verification; cleanup occurs only by uninstalling the isolated target/test packages.

### Task 2: Add bounded host orchestration

**Files:**
- Modify `tools/run_android_cloud_core_probe_ci.sh` or add `tools/run_android_task_permission_revoke_ci.sh` and call it from the existing probe helper.

**Deliverable:** After the one-test instrumentation run succeeds, the host records the live PID, invokes `pm revoke` for only the test package, confirms permission denial and the old PID is gone, keeps the alarm pending until its deadline, waits up to 180 seconds for dispatch plus the debug-only receiver marker, confirms the synthetic notification tag is absent, launches `TasksActivity`, captures `uiautomator dump`, and requires the retained task, Japanese permission warning, and actionable permission button in the accessibility tree. The existing trap uninstalls both isolated packages and preserves evidence.

- [ ] Reject unexpected package/method/permission states before mutation.
- [ ] Fail closed on missing alarm, process-death mismatch, permission still granted, active notification, missing warning, or cleanup failure.

### Task 3: Wire and verify the exact CI case

**Files:**
- Modify `.github/workflows/android.yml` with a separate API 35/4KB case so it has a fresh app UID and does not hit the inexact-alarm idle quota from the other case.
- Modify `tools/tests/test_synthetic_native_process_death_wiring.py` for workflow/mode/method invariants.
- Keep `SereaIsolatedAndroidJUnitRunner.S1B_ALLOWED_TEST_METHODS` unchanged; this new case is ephemeral CI only.

**Verification:** Run the targeted Python wiring tests, `git diff --check`, then the same-HEAD Android and required Full CI. Inspect exact JUnit, process, permission, alarm, no-notification, UI, APK-provenance and cleanup evidence. Report unverified guarantees honestly.
