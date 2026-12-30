# Room–Rust generation fence: execution plan

## Scope

Implement the next synthetic-only Gate C slice described by `docs/superpowers/specs/2026-12-01-memory-runtime-contract.md`: bind one completed-turn operation to a Room source generation, a Rust operation identity and lineage identity, and a durable deletion tombstone. Ordinary Android composition, the canonical P7 migration catalog, production Memory, real Owner authentication, model dispatch and external egress remain disabled. Use the existing accepted ADR-0043 bounds only; do not turn proposed quotas, backup, or physical-erasure claims into guarantees.

## Invariants

- Room commits the completed-turn source reference, generation and contract version atomically with the completed assistant turn and outbox row.
- The operation identity is domain-separated and content-free; it binds the synthetic owner reference, conversation, user message, assistant message, source generation and extraction contract version. Its lineage digest binds the validated synthetic source metadata, not source text.
- A worker may call Rust only for the exact active Room claim and generation. Rust independently rejects an operation at or below a persisted conversation tombstone generation and persists the same operation identity idempotently with its receipt.
- Room acknowledgment rechecks claim token/attempt, source generation, deletion journal and conversation state. A stale/ambiguous result never reopens a tombstoned conversation.
- A deletion is fail-closed across restart: Room PENDING precedes Rust PENDING/tombstone, Rust Forget is idempotent, Rust completion precedes Room completion. Retrieval and context construction revalidate the tombstone; a returned object is not permission to dispatch.
- The synthetic integration variant remains opt-in and allowlisted. No fixture adapter becomes the production extractor or production Memory provider.

## Ordered implementation tasks

1. **Room source generation (red → green).** Add a versioned identifier-only generation row to `SereaHistoryDatabase` and a `sourceGeneration`/`contractVersion` snapshot to `CompletedTurnOutboxRow`. In the existing Room transaction that marks a turn complete, advance the per-conversation generation and persist the outbox snapshot. Add Room tests for monotonic generations, two conversations remaining independent, transaction rollback, capacity deferral preserving the same generation, and deletion/recreation rejection.
2. **Operation identity through JNI (red → green).** Extend only the synthetic Android bridge call with the generation and contract version. In Rust, construct `MemoryOperationIdentity` and `MemoryLineageIdentity` from the validated persisted turn metadata and fixed synthetic owner; persist the resulting operation reference with the extraction receipt and use it for idempotent retry. Add tests for identical retry identity and distinct identity on source generation, contract version, message IDs, owner and lineage changes; reject zero/overflow versions and malformed references. Refresh UniFFI bindings through the existing pinned generator.
3. **Generation-fenced tombstone (red → green).** Extend the synthetic Room and Rust deletion journals with source/tombstone generation and deletion operation identity. Rust extraction checks the durable tombstone in the same transaction as the final receipt/memory write; Rust retrieval rejects pending or completed deletion for that generation. Reconcile retries by operation identity. Add file-backed Rust and Room fault tests for failure between every journal transition and a new generation attempting to reuse an old conversation identity.
4. **Cross-store worker interleavings (red → green).** Exercise deletion before claim, after claim/before JNI, after native save/before Room ack, Rust commit followed by Room process death, and duplicate scheduler delivery. Assert no stale acknowledgment, no memory resurrection, no duplicate extraction, and deterministic recovery from the durable operation identity. Keep test inputs synthetic and exact-method Android runtime filters intact.
5. **Verification and evidence.** Run the focused Rust P7 contract/fence tests, Android isolated Unit, `compileIsolatedAndroidTestKotlin`, and lint with Temurin 17. Run the exact existing API-35 joined Chat/Memory method on a disposable synthetic emulator and retain provenance/evidence. Run the broader relevant matrix only once for the final SHA; preserve historical evidence and classify pre-instrumentation infrastructure failures separately. Review the final diff before updating the Draft PR.

## Failure classification

- Before Android instrumentation is confirmed started: record NOT_EXECUTED/HOST_INFRA and ensure no campaign identity was consumed before any retry.
- After instrumentation begins or start is unknown: preserve the artifact, mark the campaign attempt as consumed/OUTCOME_UNKNOWN, and use a new campaign identity for any retry.
- A native write with an unacknowledged Room lease is recovered only by the same persisted operation identity; changing source generation creates a new operation and cannot bypass the tombstone.
