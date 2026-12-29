# Receiving Code Review Resolution

- Report type: `receiving-code-review`
- Resolution ID: `rr-20261213-p284prr1448cd64c446`
- Source report ID: `cr-20261213-p284prr1448cd64c446`
- Review chain ID: `rc-20261213-p284prr1448cd64c446`
- Source report: [`cr-20261213-p284prr1448cd64c446`](2026-12-13-code-review-report-cr-20261213-p284prr1448cd64c446.md), generation 0
- Source report target: `the frozen working tree described in the generation-0 Scope; that reviewed implementation was materialized in commit 78e1ca48f23f106415388032260b0e7c811f4aad after the report was frozen`
- Resolution target: `9dadf3363f6653cd9d7fb0e5bbfdb9f3a040c92e` (Tree `41bba8bef51b5828bde8b47675d80b173d7e7a2f`)
- Automatic receiving authorization: `Yes`, per the source report handoff and the standing assigned-branch development authorization.
- PR: [#284](https://github.com/Yrika819/Serea/pull/284), remains OPEN/Draft.
- Resolution recorded: `2026-12-13T11:24:19Z`

## Parent Review Dispositions

The frozen generation-0 review reported no code findings or questions. Its standalone test gaps remain deferred, unchanged, and outside this focused repair:

| Item | Disposition | Rationale |
|---|---|---|
| `T1` — Synthetic UI/Core performance characterization | **Deferred unchanged.** | The notification test isolation changes do not add repeatable workload metrics or alter the performance evidence. |
| `T2` — Cross-store Core receipt and Room outbox acknowledgement | **Deferred unchanged.** | No native/Core or Room/outbox behavior changed in this repair. |
| `T3` — SQLite WAL durability under physical power loss | **Deferred unchanged.** | No WAL or storage behavior changed; bounded CI process-death evidence is not physical power-loss evidence. |

No parent issue fingerprint was changed or reclassified.

## Additional CI regression discovered and resolved

The first post-review API 26 Formal run on the original review target failed `TaskScreenTest#taskSearchFiltersAndOverdueReminderDenialRemainVisible`: expected `PERMISSION_BLOCKED`, received `DELIVERED`. A focused follow-up showed that `TaskDeadlineReminderPermissionTest` and `TaskScreenTest` shared the production channel ID. Android retains channel settings across delete/recreate, so deleting the channel in teardown did not reset the existing channel importance. The test now gives the repeated-delivery probe a unique injected channel ID; the UI test continues to use the production channel ID and asserts that its disabled-channel fixture was applied. The production sink's default channel remains `TASK_DEADLINE_NOTIFICATION_CHANNEL`.

The API 26 Formal rerun also exposed that an immediate `activeNotifications` read could return no task-tagged card after successful delivery. The test now waits up to two seconds for the notification to become observable and reports notification-enabled state, channel importance, active tags, and IDs on failure. The final API 26 artifact passes the complete suite.

An API 35 Formal attempt of the earlier repair stopped at 127/142 tests with one failure in the notification-permission denial test, which changed the target package's runtime permission using `UiAutomation.revokeRuntimePermission`. The final test injects a denied permission result into the sink instead of revoking the permission in the instrumentation process. The real-delivery test still uses the system notification manager and grants the permission only when needed in the campaign's isolated synthetic package; it no longer revokes permission during teardown. The denial test identity was renamed to describe the injected denial, and `tools/android-instrumentation-additional-tests.txt` was synchronized.

These repairs were made on the assigned branch in commits `c2ad8ab`, `c822e35`, `06e24d1`, `5b60fad`, and `9dadf33`. The first cleanup-only attempt did not resolve the Android-owned channel-history issue; the final resolution is the unique channel ID plus a production-ID UI fixture, not delete/recreate alone.

## Final-head verification

- Final code target: `9dadf3363f6653cd9d7fb0e5bbfdb9f3a040c92e`; Tree `41bba8bef51b5828bde8b47675d80b173d7e7a2f`.
- PR checks after the same-SHA retry: **61 SUCCESS, 0 FAILURE, 0 pending**. Android workflow [#49096173560](https://github.com/Yrika819/Serea/actions/runs/49096173560) completed successfully on this SHA after rerunning its sole failed job.
- Android Build/Lint/Instrumentation Compile and Android Unit passed.
- Formal API 26 artifact: [JUnit/provenance](https://github.com/Yrika819/Serea/actions/runs/49096173560/artifacts/16670375188). Formal API 35 artifact: [JUnit/provenance](https://github.com/Yrika819/Serea/actions/runs/49096173560/artifacts/16670446534). Each reports Required `104/104` + Additional `38/38` = `142/142`, with `0 failures`, `0 errors`, and `0 skipped`. API 26 ProfileVerifier is `UNSUPPORTED` as expected for that platform; API 35 reports completed runtime evidence.
- Task reminder OS runtime checks passed on API 35/4 KB: scheduled delivery, disabled-channel delivery, and permission-revocation/foreground-warning recovery. Android Emulator Required Gate passed.
- The first `core-cancellation-lifecycle-16k` job attempt failed before test execution: emulator setup reported `adb: device offline` and `Broken pipe (32)` after the emulator boot step. This is classified `HOST_INFRA`, not a lifecycle assertion. Rerun job `151040885689` on the same SHA succeeded; the workflow and PR checks are green.
- The source diff from `78e1ca48f23f106415388032260b0e7c811f4aad` to this target is four files, 52 insertions and 28 deletions; binary diff SHA-256 is `4ebc7dc49c3b76917139a485c66f98ac5dbd4c1e111eeb5fb631834478b4394a`.
- No local AVD, physical device, personal data, live provider, OAuth, production signing/distribution, Draft-to-Ready transition, or merge was used or performed.

## Remaining coverage limits and boundaries

`T1`, `T2`, and `T3` remain deferred as recorded above. Passing Formal instrumentation and bounded OS-level synthetic notification campaigns do not close those performance, cross-store process-death, or physical power-loss gaps. PR #284 remains Draft; this resolution does not authorize Draft-to-Ready, merge, real provider use, or any other retained Owner boundary.

## Resolution outcome

The notification test/channel-state regression, permission-denial test process failure, and renamed test identity are resolved with API 26/API 35 same-SHA Formal evidence. The one 16 KB cancellation-lifecycle job startup failure was classified as host infrastructure and passed on same-SHA rerun. No generation-1 code-review report is claimed here; the bounded post-repair review is recorded separately.
