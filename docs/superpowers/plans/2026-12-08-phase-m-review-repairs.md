# Phase M Review Repairs Implementation Plan

> **For agentic workers:** Execute task-by-task with a test-first cycle. Keep each repair scoped and verify it before moving on.

**Goal:** Repair the confirmed delete-all, JobScheduler ownership, protected-storage recovery and Memory API/debug-contract issues, then verify the Phase M synthetic Android gates on the final branch head.

**Architecture:** Keep Gate C and all real provider/auth/network paths disabled. Fix each invariant at its owning boundary: Room transaction membership, JobService active-run ownership, one-time protected-storage startup recovery, Memory API bounds, and redacted Debug formatting. Diagnose the existing formal auth-verification test failure with bounded content-free diagnostics; use GitHub synthetic CI rather than a local AVD.

**Tech Stack:** Kotlin, Android Room/JobScheduler/instrumentation, Rust, SQLite, Gradle, Cargo, GitHub Actions.

**Spec:** `docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md`, ADR-0043, ADR-0044, and `docs/reviews/2026-12-08-code-review-report-cr-20261208-ea35c31d.md`.

## Global Constraints

- Preserve `Egress-before-Usage-before-Dispatch`, fail-closed authorization, synthetic-only data, and Gate C disabled.
- Do not activate real providers, use real credentials/personal data, perform production signing/distribution, operate physical devices, or change the PR from Draft.
- Do not start a local AVD; rely on authorized synthetic GitHub CI. Do not reset, replace, or bulk-delete storage, databases, APKs, AVDs, or evidence.
- Preserve existing worktree changes and host-only settings. Keep all logs content-free and redact owner, conversation, message, operation and memory identifiers.
- For every behavior change: write one regression test first, observe the expected failure, implement the smallest fix, and rerun that test before proceeding.

---

### Task 1: Fence delete-all to the complete active conversation set

**Files:**
- Modify: `android/app/src/main/java/app/serea/android/EncryptedStorage.kt`
- Test: `android/app/src/androidTest/java/app/serea/android/MemoryRuntimeOutboxTest.kt`

**Interface:** Add a DAO query returning active conversation IDs and make the transactional batch-deletion method compare the active ID set with the caller-authorized set before it journals or deletes anything. A mismatch returns `null`; existing repository behavior then fails closed instead of reporting delete-all success.

- [x] Add an Android Room test that creates one conversation, inserts another during the authorizer suspension, invokes repository delete-all, and proves it fails without journaling/deleting either conversation.
- [x] Run the new method on the API26 and API35 GitHub formal runners; `deleteAllRejectsConversationInsertedDuringAuthorization` passed on both, proving the stale set is rejected without partial deletion.
- [x] Add the active-ID query and equality guard at the beginning of the existing `@Transaction` batch method, before any row mutation.
- [x] Confirm exact method results on both API runners. The enclosing formal gates were marked failed because the new method had not yet been added to the additional-test identity manifest; count/inventory repair is in progress.

### Task 2: Couple JobScheduler completion to active run ownership

**Files:**
- Modify: `android/app/src/syntheticMemoryIntegrationDev/java/app/serea/android/SyntheticMemoryOutboxJobService.kt`
- Test: `android/app/src/embeddedCoreAndroidTest/java/app/serea/android/EmbeddedCoreChatHistoryIntegrationTest.kt`

**Interface:** Serialize ownership checks and completion against `activeRuns[jobId]`. A run replaced by a duplicate start must not call `jobFinished` for the current job or erase the replacement entry. Preserve cancellation/reschedule behavior for the active run.

- [x] Add a focused duplicate-start/old-finish registry test that proves a stale run cannot finish the replacement job. The existing joined-chat test had already failed at target SHA before the repair.
- [x] Add content-free lifecycle diagnostics for job ID, local run generation, active-owner comparison and finish decision; no conversation IDs, operation IDs, request payloads or credentials are logged.
- [x] Apply an ownership fence around completion and `jobFinished`; stale runs cannot finish the JobScheduler job.
- [x] Run the exact joined-chat-memory API35/4KB method in synthetic CI; it passed on run `48017939712`, and both registry unit tests passed locally.

### Task 3: Preserve live extraction reservations during ordinary Memory operations

**Files:**
- Modify: `crates/serea-core/src/protected_memory_backend.rs`
- Test: `crates/serea-core/src/protected_memory_backend.rs` unit tests and protected SQLite tests if required.

**Interface:** Run storage-wide crash recovery at most once per backend lifetime, before the first operation. Keep source-tombstone and expiry reconciliation per operation. A subsequent normal list/search/current-generation operation must not erase a lease reserved after startup recovery. Recovery errors remain fail-closed and retryable.

- [x] Add a backend regression test that reserves a live SQLite extraction lease after initial recovery, invokes another normal API operation, and proves a competing extraction remains refused.
- [x] Observe the test fail before the fix: ordinary `current_generation` recovery cleared the live lease and the competing reservation unexpectedly succeeded.
- [x] Add a synchronized recovery-complete state and route API operations through one backend-startup recovery gate; remove `storage.recover()` from per-operation tombstone reconciliation.
- [x] Run the focused regression, full `serea-core` suite, `serea-storage` integration/doc tests and `cargo fmt --all -- --check`.

### Task 4: Enforce the shared 1,000-item search bound

**Files:**
- Modify: `crates/serea-core/src/memory_contract.rs`
- Test: existing Memory request/result contract tests in `crates/serea-core/src/memory_contract.rs`.

**Interface:** Expose/use one shared Memory page maximum consistently. Reject search request limits above 1,000; the generic API already rejects backend result pages larger than the validated request limit.

- [x] Add tests that reject 0, 1,001 and `u16::MAX`, and accept 1 and 1,000.
- [x] Observe the over-limit constructor test fail before code changes.
- [x] Implement shared maximum validation in list/search request construction and the protected backend page fetches.
- [x] Run the focused Memory contract test and the full `serea-core` suite.

### Task 5: Redact Memory IDs in relation Debug output

**Files:**
- Modify: `crates/serea-core/src/memory_extraction.rs`
- Test: existing extraction/relation tests in that file.

**Interface:** Implement custom `Debug` for `MemoryRelation`; keep the variant names but render any `DuplicateOf`, `UpdateOf`, or `ConflictsWith` ID as `[redacted]`. Derived `ResolvedMemoryCandidate` Debug must inherit the redaction.

- [x] Add tests for each ID-bearing relation variant and the resolved-candidate wrapper; assert no sentinel ID appears in formatted output.
- [x] Observe the direct relation test fail before implementation.
- [x] Implement custom formatter without changing equality, serialization, relation resolution or stored IDs.
- [x] Run focused extraction tests, full core tests and `cargo fmt --all -- --check`.

### Task 6: Diagnose formal process-death context selection and run final gates

**Files:**
- `android/app/src/syntheticMemoryIntegrationDev/java/app/serea/android/SyntheticFormalMemoryContextProvider.kt`
- `android/app/src/syntheticMemoryIntegrationDev/java/app/serea/android/SyntheticFormalMemoryProcessDeathHarness.kt`
- Evidence: local debug plan/ledger and immutable GitHub run artifacts.

**Interface:** Keep context checks fail-closed; prefer an eligible same-source context for the current conversation while preserving cross-conversation fallback. The recovery harness must verify the exact recovered operation, and logs must remain bounded and content/ID-free. The final PR head must have passing target-SHA formal API, joined-chat, formal process-death, APK identity/signature/manifest attestation and provenance verification.

- [x] Create and validate bounded diagnostic coverage plans for auth/claim verification and joined-chat; preserve original failed artifacts.
- [x] Use synthetic API35/4KB runs `48017939712` and `48032946188`. Run `48032946188` proved the recovery/ACK/count path passes; Memory search returns two candidates and accepts one, but first-result selection returns another source conversation, causing the harness identity assertion to fail.
- [x] Add bounded context search/generation/rejection/selection diagnostics and phase-qualified recovery invariants; strengthen the harness to check both current source conversation and exact recovered operation ID. Prefer same-source eligible contexts while retaining cross-source fallback.
- [x] Run targeted local Python instrumentation/aggregate tests, isolated Kotlin main/androidTest compilation, and `lintIsolated` with confirmed Serea output paths; local AVD execution remains excluded. The broader workflow-test batch is environment-limited by missing PyYAML and Bash 3 incompatibilities. Run `48017939712` also exposed a missing 136th identity in the 135/31 manifests; the exact additional identity and all expected-count consumers are now updated.
- [x] Synthetic run `48044105098` on SHA `7c8c8702838ba9a00ac67320e478a007cedabf9f` completed successfully: API26/35 Formal, formal-memory-process-death, joined-chat, runtime-outbox, memory-management, native process death and other Android jobs passed. Logcat reports two eligible claim candidates, selects the target source, and verifies both source conversation and recovered operation; auth recovery also passes.
- [x] Repair the unrelated Rust Clippy `useless_vec` test warning exposed by the same PR checks; Rust 1.89 and stable Clippy plus the targeted core unit test pass locally after replacing the one-element test Vec with an array.
- [x] Diagnose the intermittent duplicate JobScheduler failure in run `48059115193`: the stale/current run ownership was lost during duplicate scheduling, leaving the Room deletion intent pending. Added per-schedule opaque ownership token, conditional `onStopJob` removal, bounded stop events, and a registry regression assertion; the isolated unit test (2 tests), Kotlin compile, and lint pass locally.
- [x] Verify required same-HEAD gates on `a34903d1e312c2f37c0ba226981b68d6136303fc`: Android run `48069510377` passed API26/API35 Formal, joined-chat-memory, formal-memory-process-death, Android unit/build/lint/security and runtime/identity/provenance gates; Full CI `48069510279`, Fast CI `48069510674`, RustSec `48069510401`, Native platform `48069510481`, Git hooks `48069510297`, contract tests `48069510329`, and Cross-architecture SQLite `48069510406` all passed. The SQLite Intel-open job's first attempt was cancelled before any steps; the selected-job rerun passed, and the cancellation remains in history.
- [x] Preserve run `48059115193` as a prior joined-chat failure; do not replace its evidence with the passing run. The passing joined-chat artifact for `48069510377` has no `SYNTHETIC_OUTBOX_STOP` event, so it does not directly capture a stale stop callback.
