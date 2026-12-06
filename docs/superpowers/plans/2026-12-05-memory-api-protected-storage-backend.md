# Gate C Memory API protected-storage adapter Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Connect the generic, purpose-authorized `MemoryApi` to the protected-memory storage, key-provider, and cipher ports without activating normal Android Memory or Gate D.

**Architecture:** Add a `MemoryBackend` adapter that is generic over the existing `ProtectedMemoryStorage`, `MemoryKeyProvider`, and `MemoryCipher` contracts. Persist the candidate, source lineage, and operation receipt only inside an authenticated encrypted envelope; bind AAD to owner/item/generation/classification/retention/creation. Supply explicit clock time, fail closed on stale generations and malformed records, and use synthetic-only test key/cipher ports for tests.

**Tech Stack:** Rust, `serea-core`, `serea-storage::ProtectedMemoryStorage`, existing `MemoryApi`, synthetic SQLite storage tests.

**Spec:** `docs/superpowers/specs/2026-12-01-memory-runtime-contract.md`; `docs/decisions/ADR-0043-p7-gate-b-limited-v1-and-gate-c-authorization.md`.

## Global Constraints

- Gate C remains disabled; normal Android composition stays default-disabled.
- No real Owner authentication, personal data, production key/cipher, AI provider, model dispatch, or Gate D behavior is introduced.
- Use only synthetic data, explicit time, and injected ports; do not claim that synthetic keys/ciphers are production security.
- Preserve ADR-0043 v1 bounds and source eligibility; do not promote provisional limits or make physical-erasure claims.
- Storage and API errors remain content-free; Debug output must redact payload, owner, and receipt identity.

---

### Task 1: Implement the protected `MemoryBackend` adapter

**Files:**
- Create: `crates/serea-core/src/protected_memory_backend.rs`
- Modify: `crates/serea-core/src/lib.rs`
- Modify: `crates/serea-core/src/memory_contract.rs` only for crate-private canonical owner/source metadata reconstruction/accessors needed by encrypted record round-trip.
- Test: `crates/serea-core/src/protected_memory_backend.rs` unit tests using `SyntheticSqliteMemoryStorage` and test-only key/cipher implementations.

**Interfaces:**
- Consumes: `MemoryBackend`, `MemoryOwnerCapability`, `MemoryCandidate`, `MemoryOperationPreflight`, `MemoryOperationReceipt`, `ProtectedMemoryStorage`, `MemoryKeyProvider`, `MemoryCipher`, and `MemoryResourcePolicy::ADR_0043_V1`.
- Produces: `ProtectedMemoryBackend<S, K, C>` implementing `MemoryBackend`, constructed with storage, key provider, cipher, and explicit `MemoryClock`; `MemoryClock::now_ms()` is the only time source.
- Persist the complete candidate and receipt in an authenticated envelope using a versioned, bounded binary codec. Keep the caller-supplied storage opaque; do not write candidate text, provenance, owner ID, or receipt fields into SQLite metadata.
- Build associated data canonically from domain/version, owner binding, memory ID, durable Owner-storage generation, class, retention kind, creation and expiry; keep source conversation generation distinct in the encrypted receipt. Decode rejects malformed lengths, unsupported versions, bad UTF-8, foreign provenance, and inconsistent metadata.
- `MemoryApi.current_generation` requires a fresh list capability. The receipt captures this durable Owner generation before extraction; `register` validates it against storage and only acknowledges an exact prior receipt on idempotent replay. Same-operation/different-candidate or receipt reuse fails closed; uncertain commit errors are reconciled by authenticated reread.
- `search` and `list` must use generation-fenced active records, authenticate/decrypt each envelope before projecting candidates, return deterministic ID order, and enforce API limits/cursors. `delete` and `forget_owner` delegate to durable storage tombstones and generation changes.
- Map storage/cipher/key failures to content-free `MemoryApiError`; never include sensitive input in errors or Debug.

- [x] **Step 1: Add failing tests** for protected registration and exact receipt round-trip after reopening storage; reject unauthenticated/tampered records; verify plaintext is absent from SQLite metadata.
- [x] **Step 2: Run the focused Rust tests** and confirm they fail because the adapter/codec is absent.
- [x] **Step 3: Implement the adapter and bounded encrypted record codec**, keeping all production crypto/authentication behind the existing ports.
- [x] **Step 4: Add failing-then-passing tests** for owner/purpose separation, search and cursor pages, retry identity mismatch, per-item delete fencing, Owner Forget, stale reads/re-registration, expiry, and malformed-envelope failure.
- [x] **Step 5: Run focused tests, formatting, and clippy** for `serea-core` and `serea-storage` with default and `p7-gate-c` features; verify ordinary build configuration remains unchanged.
- [x] **Step 6: Update the memory runtime contract and report** to distinguish adapter contract evidence from any production host, production crypto, Android activation, or Gate D claims. `docs/superpowers/specs/2026-12-01-memory-runtime-contract.md` now records the protected-adapter path, opt-in Android lane, ordinary-composition test, exact same-HEAD CI evidence, and still-unimplemented production auth/key/cipher and cross-store source-deletion recovery boundaries.

### Task 2: Connect Android's Gate C synthetic lane to the formal API

**Files:**
- Modify: `crates/serea-android-bridge/src/lib.rs` and existing synthetic bridge DTO/registry files only if the FFI boundary can preserve the same owner capability, operation identity, and generation checks.
- Modify: `android/app/src/syntheticMemoryIntegrationDev/java/app/serea/android` for an opt-in repository/worker implementation.
- Test: exact synthetic bridge and Android source-set tests; register exact instrumentation identities in the existing CI manifests.

**Interfaces:**
- Consumes: the adapter from Task 1; existing explicit Gate C synthetic build flag; current Room completed-turn/outbox identity and tombstone fence.
- Produces: an opt-in synthetic repository for list/search/delete/Forget and bounded context retrieval that uses the formal API and protected-storage adapter, while ordinary app composition continues to provide `DisabledMemoryManagementRepository`.
- Owner authorization must be a distinct host port per exact operation; the synthetic implementation may authorize only the fixture Owner and must not be reusable as OS/human authentication.
- No direct P7 development-fixture shortcut may be relabeled as formal Memory or added to normal app dependencies.

- [x] **Step 1: Add tests proving normal composition remains disabled and opt-in synthetic operations use formal API/authentication and generation fences.** `ChatSessionCompositionTest` asserts the production `normalDemo` path has no Memory ports and that diagnostic composition is selected only with explicit opt-in. The exact synthetic integration method exercises Room/outbox, Core owner authentication, the formal protected API, management, and generation fences.
- [x] **Step 2: Run the exact host/bridge tests to confirm those integration assertions fail before implementation.** The new normal-composition test first failed compilation with `Unresolved reference 'normalDemo'`; after adding the builder and wiring it into `MainActivity`, both composition tests pass. The already-existing opt-in bridge integration remains covered by its exact runtime method.
- [x] **Step 3: Implement the smallest feature-source-set-only bridge/repository wiring and preserve fail-closed error behavior.** The isolated source set routes outbox work through `SyntheticMemoryRuntimeOwnerAuthenticator` and `SyntheticFormalMemoryRuntimeCorePort` into `ProtectedMemoryBackend` backed by synthetic SQLite and synthetic-only key/cipher ports; ordinary `MainActivity` composition now uses an explicit null-Memory builder.
- [x] **Step 4: Run bridge, Rust integration, Android unit, and isolated instrumentation compile tests; do not launch a local AVD.** Local Android Common preflight passed; the full `serea-storage` suite passed 515/515, `serea-core` (including `chat-memory-synthetic-integration-dev`) and `serea-android-bridge` tests passed, focused clippy and `cargo fmt --all -- --check` passed, the Chat-session composition tests passed 2/2, and `compileIsolatedAndroidTestKotlin` passed with `-PsereaEmbeddedCore=true -PsereaEmbeddedCoreSyntheticMemoryIntegrationDev=true`. On HEAD `2e004c351e72126fa60e543b38f347de396c6e0e` / Tree `3f8e3b4a01e450b046a6230cc24adf91ab72d134`, GitHub Android attempt 2 passed Formal API 26/35 and the exact formal-memory-runtime-outbox and memory-management-api API35/4KB campaigns; Full CI, Fast CI, Native platform, RustSec, SQLite portability, Personal Beta contracts, Git hooks, Android Unit/Integration/Security/Build, and emulator-required gate also passed. Attempt 1 had an ADB daemon disconnect during joined-chat-memory preflight before instrumentation; the failed-only rerun at attempt 2 passed. A preceding code-identical CI attempt also had transient Compose Soft Limits timeout and ADB probe failures, cleared by failed-job rerun. No local AVD was launched.
- [x] **Step 5: Update the contract/report with exact CI evidence and remaining authorization boundaries.** Contract records code-verification HEAD `2e004c351e72126fa60e543b38f347de396c6e0e` / Tree `3f8e3b4a01e450b046a6230cc24adf91ab72d134`, Android run `47659870640` attempt 2, Full CI `47659870477`, Fast CI `47659870763`, Native platform `47659870554`, RustSec `47659870723`, SQLite portability `47659870792`, Personal Beta contracts `47659870575`, and Git hooks `47659870634`; it retains production auth/key/cipher, normal-composition activation, Gate D, and Room/Rust crash-reconciliation boundaries.
