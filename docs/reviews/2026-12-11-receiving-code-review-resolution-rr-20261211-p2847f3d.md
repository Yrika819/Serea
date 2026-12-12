# Receiving Code Review Resolution

- Report type: `receiving-code-review`
- Resolution ID: `rr-20261211-p2847f3d`
- Source report ID: `cr-20261211-p2847f3d`
- Report ID: `rr-20261211-p2847f3d`
- Review chain ID: `rc-20261211-p2847f3d`
- Source report: [`cr-20261211-p2847f3d`](https://github.com/Yrika819/Serea/blob/fefe03d988195e9e2d94208d62ceeec2a8a98727/docs/reviews/2026-12-11-code-review-report-cr-20261211-p2847f3d.md), generation 0
- Source report target: `0a48ab9fe899caf0509e74b98de3f870a0524d00`
- Resolution target: `fefe03d988195e9e2d94208d62ceeec2a8a98727` (Tree `85270ab4e821f388bee8b50cbc4384e2439d0c3c`)
- Automatic receiving authorization: `Yes`, per the source report's receiving handoff and the standing assigned-branch development authorization.
- PR: [#284](https://github.com/Yrika819/Serea/pull/284), remains OPEN/Draft.

## Dispositions

| Finding | Disposition | Implementation and regression evidence |
|---|---|---|
| `F1` — Multi-record encrypted reminder index cannot be decoded | **Accepted and resolved.** | Added a two-plan encrypted round-trip regression and plaintext-ID checks (`d6855e9`); corrected the serialized record delimiter (`f581342`). `TaskDeadlineReminderPersistenceTest#reminderIndexIsEncryptedAndRoundTripsWithoutTaskText` passes in both final-head Formal runs. The API 26 and API 35 JUnit artifacts each report 141 tests, 0 failures/errors/skips; each preserves 104 Required + 37 Additional tests. The test stores two plans before reading the index. |
| `F2` — Delivery-time notification denial can lose its visible warning after the task becomes overdue | **Accepted and resolved at the UI/state contract.** | The warning now derives from any incomplete task with a timed deadline, not only a future reminder plan, and notification eligibility refreshes on resume (`ef2fc0e`); the regression test (`f27c41b`) uses a synthetic overdue task and disabled notification channel, asserts `PERMISSION_BLOCKED`, then verifies the warning is visible in the Tasks UI. `TaskScreenTest#taskSearchFiltersAndOverdueReminderDenialRemainVisible` passes in both final-head Formal runs. This is not a device-backgrounded real-alarm lifecycle test; the retained blind spot below remains explicit. |

Issue fingerprints and canonical keys are unchanged from the frozen generation-0 report. No finding was challenged or reclassified.

## Additional CI regression found and repaired

The first post-fix API 35 Formal attempt on `fbf97cee4aabed25c798f8821991d2c85ec43fbd` failed `TaskScreenTest#lateSaveFromClosedEditorPreservesTheNewEditorsUnsavedDraft`: the operation-notice semantics node existed, but was not displayed after scrolling while Gboard was visible. The notice was placed after the editor fields in the same scroll container. This was a UI visibility/layout failure, not evidence of a lost draft or failed persistence. The same run’s Storage and Emulator and Emulator Required Gate failures were downstream of the missing Formal API 35 evidence; all three checks pass on the resolution target. The editor now renders the asynchronous operation notice above the separate scrollable form, and the test asserts visibility while preserving the newer unsaved draft (`fefe03d`). On the resolution target, the test passes on API 35 (11.286 s) and the entire API 26/API 35 Formal suites pass.

## Final-head verification

- Commit checks for `fefe03d988195e9e2d94208d62ceeec2a8a98727`: **51 success, 0 failure, 0 pending** ([checks](https://github.com/Yrika819/Serea/commit/fefe03d988195e9e2d94208d62ceeec2a8a98727/checks)).
- Android workflow run [#48873944099](https://github.com/Yrika819/Serea/actions/runs/48873944099): Build/Lint/Instrumentation Compile, Unit, Integration, Security, Dependency Audit, host probe, Formal API 26/API 35, Storage and Emulator, Emulator Required Gate, and all eight bounded synthetic Core runtime probes passed.
- Formal API 26 artifact: [JUnit/provenance](https://github.com/Yrika819/Serea/actions/runs/48873944099/artifacts/16571131824). Formal API 35 artifact: [JUnit/provenance](https://github.com/Yrika819/Serea/actions/runs/48873944099/artifacts/16572196567). Both identify `candidate_source_sha=fefe03d988195e9e2d94208d62ceeec2a8a98727`; both verify 104/104 Required + 37/37 Additional = 141/141, with 0 failures, errors, or skips.
- Synthetic runtime coverage includes API 35 / 4 KB memory, joined-chat, outbox/process-death, and fixed-cloud probes, plus API 35 / 16 KB loopback and native process-death probes. These are bounded CI synthetic results, not full 16 KB lifecycle, power-loss, or physical-device evidence.

## Remaining coverage limits and boundaries

- The reviewer’s A2 blind spot remains: no real Android background-alarm test that revokes notification permission after scheduling, fires the alarm, then returns to the foreground. The regression uses a synthetic overdue task and channel denial through the delivery/UI seam.
- Full S1-01B 16 KB lifecycle, native in-flight cancellation, and power-loss/WAL guarantees remain unproven; the retained reliability issue is not closed by the narrow 16 KB CI probes.
- No local AVD or physical device was used. No real Google/OAuth/Calendar/AI/provider activation, personal-data egress, production signing/distribution, Draft-to-Ready transition, or merge was performed.

## Resolution outcome

Both actionable generation-0 findings are resolved with focused regression evidence on the final source SHA. The explicit A2 runtime blind spot and broader Phase P residuals remain for owner review. This resolution does not claim Phase P completion or authorize any retained boundary. No generation-1 code-review report is claimed in this resolution.

