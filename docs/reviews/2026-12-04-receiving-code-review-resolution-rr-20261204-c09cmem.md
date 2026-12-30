# Receiving Code Review Resolution — C09C Joined Chat-to-Rust Memory Lifecycle

## Resolution Contract

- Report type: `receiving-code-review`
- Resolution ID: `rr-20261204-c09cmem`
- Review chain ID: `rc-20261130-c09cmem`
- Generated at: `2026-12-04T04:52:36Z`
- Status: `Parent T1 implemented; terminal generation-1 review pending`

## Source Review

- Source report ID: `cr-20261130-c09cmem`
- Source report path: `docs/reviews/2026-11-30-code-review-report-cr-20261130-c09cmem.md`
- Source report scope fingerprint: `Unavailable - the generation-0 report records that the working-tree additions had no normalized diff hash.`
- Source review target: `40544c5f81ba8d4373b98e74615688a6adfb5529` plus the untracked additions described by the report.
- Resolution target: `2ac9933b564344a1f1dd576222743cfb7a8eabff` (Tree `8d15a067e860aead06b9f988459b25b85f3753d4`), PR #279.
- Current PR base: `1f0ad4256d12cb9f49a7f363a1ac510be786219a` (PR #278 head).
- Resolution scope: parent report T1 and its A3/A4 blind spots only; current acceptance gaps are retained for the terminal generation-1 review.

The complete frozen parent report was read. Its sole actionable item was T1, a Major test gap: no joined test connected persisted Android Chat completion to Rust Memory extraction, search, restart recovery, and Forget. The report explicitly required a feature-gated synthetic bridge/outbox and a joined disposable-emulator test. Its A3/A4 coverage areas were not runtime-covered at that snapshot.

## Disposition Ledger

| Item ID | Issue fingerprint | Execution chain(s) | Source status | Re-review verdict |
| --- | --- | --- | --- | --- |
| `T1` | `ifp-sha256:0695d763f25940f3a6468159f021c3bf77e7d4c6ac7b2270146b4fa81bd92527` | Completed Chat -> Room generation/outbox -> Rust extraction receipt -> search/context -> Forget/retry | `Major` | `Fixed in current implementation; pending generation-1 review` |

## Challenges to Source Review

None. T1 matched the accepted synthetic integration boundary and is resolved by the current joined runtime and its same-SHA verification. The earlier report remains unchanged.

## Resolution Evidence

### T1 — Join Android Chat completion to persistent Rust Memory

`android/app/src/embeddedCoreAndroidTest/java/app/serea/android/EmbeddedCoreChatHistoryIntegrationTest.kt#completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply` now drives the ordinary ChatViewModel through a loopback-only model response, commits the completed turn to file-backed Room, captures source generation and extraction contract version, schedules the durable synthetic outbox, and processes the exact event through the Android-to-UniFFI Rust bridge. The same test closes/reopens Room and the Embedded Core handle, verifies persisted Rust Memory retrieval and provenance, constructs a bounded context for a follow-up Chat, checks the local-demo Egress/Usage path, and exercises item Forget, conversation deletion, retry, and stale-ack boundaries. Test-only PUBLIC attestation is explicit and confined to synthetic fixtures; it does not alter ordinary Chat classification policy.

`SyntheticNativeProcessDeathHarness` and `tools/run_android_synthetic_native_process_death.sh` additionally force-terminate the isolated Android target after Rust save and before Room acknowledgement, then relaunch it and verify the durable event retries with the same operation identity rather than duplicating or resurrecting Memory.

On exact source SHA `2ac9933b564344a1f1dd576222743cfb7a8eabff`, PR #279's check-run API reports 46/46 successful checks. The API 26 and API 35 Formal jobs, API 35 Embedded Core runtime, Rust macOS ARM64 MSRV retry, and native-process-death job passed. The API 26 first attempt was `NOT_RUN` due Maven Central HTTP 429 before instrumentation; the same-SHA retry passed. The Rust ARM64 first attempt's generic `LedgerError::Io` did not recur on its same-SHA retry. These earlier failures remain in workflow history and are not erased by this resolution.

No real AI/provider activation, personal data, OAuth, production signing/distribution, or physical-device operation was used. Runtime data was synthetic and model traffic used loopback fixtures.

## Remaining Implementation Gap Observed

The current scheduled outbox pass does not scan/recover a pending Room conversation-deletion journal after process replacement. `SyntheticMemoryDeletionCoordinator.recoverOne()` is only called by the integration test; `SyntheticMemoryOutboxJobService` counts outbox/deferred rows and invokes only `SyntheticMemoryOutboxWorker`. The worker correctly fails closed while deletion remains pending, so privacy is preserved but a pending tombstone can remain unreconciled. This is outside parent T1 and is carried forward for generation-1 implementation/review; it is not represented as resolved here.

## Invariants Preserved

- Rust identity and receipt handling remain synthetic-only and feature-gated.
- Android-to-Rust Memory work uses durable Room events; no ordinary un-attested Chat body is sent to P7.
- Memory dispatch remains locally authorized and Egress-gated; public/real AI activation remains disabled.
- No APK was installed on a physical device and no production signer or distribution path was used.
- The source generation-0 report and historical evidence were not modified.

## Next Review Gate

Perform one terminal generation-1 review for the implementation delta and affected execution chains, linked to this resolution and `cr-20261130-c09cmem`. The implementation scope is PR #279 base `1f0ad4256d12cb9f49a7f363a1ac510be786219a` through target HEAD `2ac9933b564344a1f1dd576222743cfb7a8eabff`, narrowed to the Room generation/outbox, Rust identity/tombstone, Chat context/Egress, recovery scheduling, migration, and synthetic process-death paths. The pending deletion-recovery gap must be fixed and reverified before freezing that terminal review. An independent reviewer is not available in the current tool set; record the coordinator-only fallback and do not claim independent review or GitHub approval.
