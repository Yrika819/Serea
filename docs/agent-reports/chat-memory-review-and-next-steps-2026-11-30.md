# Chat / Memory: preliminary review and next-development handoff

## Identity and scope

- Target PR #278 HEAD `0df3e6e6d8075ccce8b9b712cb2eb57a63feb90c`, tree `97b8e28987471cb7e6b273105438102232e3a64b`; baseline PR #277 HEAD `c1afd1ad3bcf73da38d95b22ff1ffba17d4c53d3`.
- This is a **preliminary, incomplete static review**, not a completed independent review. The present session did not have an available independent subagent tool. No new test or runtime was executed for this analysis.
- Scope requested by Owner: multi-conversation identity, result provenance, Forget, Core/adapter lifecycle, feature isolation, queue bounds/locking/retry/deletion. The target diff spans 24 files and approximately 1,796 added lines. The findings below are not an exhaustive review of that diff.

## Confirmed code-path defects requiring repair

1. **Request-to-Memory attribution is not established.** `crates/serea-core/src/dev_memory.rs`, `process_android_synthetic_fixture`, processes the whole queue, independently retrieves the first `Kyoto` result and labels it with the first successful extraction request. Neither the query nor the pairing checks the result's source/request identity. With several pending conversations or preexisting matching memories, the returned tuple can attribute a memory to an unrelated request; an existing result can even be returned with an empty request ID when nothing was processed. The accepted Android runtime exercises one fixture only.
2. **Forget operation ID collides between targets.** `forget_android_synthetic_fixture` always supplies `synthetic-android-integration-forget-v1`. In `crates/serea-storage/src/p7_integrated_recovery_tests.rs`, `forget` returns `AlreadyCompleted` only if a reconciled operation's root digest matches; reuse against a different memory returns `LedgerError::Invalid`. Thus a subsequent different memory cannot be forgotten using this wrapper. A correction must preserve stable idempotency for retries of the same target and avoid collisions across targets.

Both are confined to the explicitly development-only synthetic wrapper as currently wired; neither negates the observed one-fixture CI pass. Do not promote the wrapper as a production API.

## Coverage still required before review completion

- Trace Core close/reinitialize versus `development_memory_adapter`: the bridge copies the current path while holding `STATE`, then releases the lock before opening/using the adapter. Determine actual race outcomes and ownership guarantees, including concurrent replacement of the active Core. No race outcome is claimed without further proof.
- Trace `open`, `open_or_recover`, queue replacement and platform-specific filesystem semantics; evaluate pending/retry/Forget interleavings and deletion consistency. Validate bounds and retry error classification against the storage implementation.
- Verify all Gradle/Cargo/UniFFI feature-gate and default-build isolation paths, CI test selection/provenance, Android completion observer selection changes and exception handling, tests, and all other changed areas in the diff. Review full callers and storage provenance before settling a result-mapping repair.
- Freeze a full code-review report with coverage and independent verification where available, then fix accepted findings and run targeted regression tests. Preserve the existing untracked prior PR #277 report.

## Next-development decomposition (not implementation completion)

After the review and necessary fixes, prefer a separate production-oriented completion event contract and transactional Android outbox in the same Room transaction as committed Chat. Persist stable conversation and message IDs, processing state, attempts and retry metadata; a worker must claim idempotently and recover after process death without relying on the UI-selected conversation. Design explicit deletion/Forget fencing, bounded retention, migrations, encryption and process concurrency before wiring actual Memory.

Alternatives considered: an in-memory observer alone is simple but loses work across process death; a second, non-transactional write after Chat commit leaves a loss window. A transactional outbox avoids that gap, but requires explicit lifecycle, migration and privacy contracts. Keep it disabled or synthetic-only until real-data activation is separately authorized. Build a separate production Memory contract covering owner/classification, provenance, retrieval/context budget, retention/deletion and idempotency; do not reuse the P7 fixture interface as the production contract. Compose Chat/Core/Cloud through injectable ports with fake providers and synthetic data; test restart, multiple conversations, retry, deletion and retrieval/context before any live activation.

## Existing CI evidence

Owner confirmed eight workflows pass at the target HEAD. The independently queried [Android workflow run 46449278187](https://github.com/Yrika819/Serea/actions/runs/46449278187) has conclusion success, 16 jobs, and [joined-chat-memory](https://github.com/Yrika819/Serea/actions/runs/46449278187/job/141988652170) success. Room is in-memory and Core reopen precedes Rust Memory processing; do not interpret this as Android outbox recovery or post-save reopen evidence.
