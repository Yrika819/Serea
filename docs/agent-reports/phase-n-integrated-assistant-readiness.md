# Phase N — Integrated Assistant Readiness: execution evidence

Status: **IN PROGRESS** (living acceptance ledger; do not treat inherited Phase M evidence as proof of new Phase N CI).

## Scope and retained boundaries

- Work is on `integration/phase-n-assistant-readiness-20261208`, based on Phase M branch `codex/phase-m-production-memory-foundation-20261203` at `309b445f6f883be417c771248a642b82f3e1a11a` (Tree to be recorded at final HEAD).
- Gate C only; public/normal composition, production Memory, real owner identity/key service, real data, provider/network activation, billing, Gate D, production signing, physical devices, Draft→Ready, and main merge remain excluded.
- No local AVD was started. Android testing uses GitHub CI. Shared storage preflight confirmed Data volume UUID `BB9D6AA3-65B8-4C98-A0CB-2A5803860680`, expected per-worktree Cargo/Gradle output links, 35 GiB free, and `android-common check: OK`. Isolated Kotlin/native compile logged the expected `SEREA_LOCAL_BUILD_DIR`.
- Sol/Astra and model/provider settings were not changed.

## N0 — live baseline, branches, PRs, checks, decisions

- Baseline HEAD was clean `309b445f6f883be417c771248a642b82f3e1a11a`; a new integration branch was created without modifying the Phase M branch.
- Live PRs #264–#280 are all OPEN and Draft. The Cloud chain #264–#269/#271–#275 is stacked by the recorded base refs, with #270 (formal inventory) parallel from #268; #276 is the separate S1-02 Cloud/Core branch from the S1-01B reliability base; #277 is the integration candidate from `main`; #278→#279→#280 are its successive synthetic Chat/Memory/Phase M descendants. The #264–#280 PR head commits were fetched under `refs/audit/phase-n/`; each SHA is an ancestor of Phase M HEAD. Thus all current PR-head changes are already included transitively, and there are no missing commits to cherry-pick or duplicate implementation to reapply. PR #280 remains the Phase M Draft and is not modified/closed. No Phase M-integrated PR commit is excluded; no source PR is closed or retargeted.
- On Phase M HEAD, Android CI run `48114784884` passed the formal process-death / runtime outbox / joined-chat related jobs; Full CI `48114784302`, Native Platform `48114784422`, RustSec `48114784302`, and SQLite portability retry `48126160894` reported success at the same SHA. The earlier SQLite arm64 attempt timed out/cancelled before work; the later same-SHA retry passed. These are baseline evidence, not Phase N final-head checks.
- Phase O/Cloud-Core integration reference checked: `docs/plans/2026-11-28-cloud-embedded-core-integration-execution-plan.md` records the explicit Gated Cloud/Core path, Egress→Usage→Dispatch, Fake-first normal composition and residual non-blocking 16KB/native-cancel/WAL work; its candidate plan records the #275/#276 dependency/merge ancestry and no real provider activation. O8 operational constraints are applied here: no local AVD, GitHub CI for runtime evidence, shared storage/lock checks, no bypass of signing/identity/CI gates, and no loss of prior test evidence. Authority: `docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md`, ADR-0043 Gate C and this task's retained boundaries.

## N1 — Gate C requirements versus inherited implementation

| Requirement | Existing implementation/evidence | Phase N state |
|---|---|---|
| Formal Memory capability, lineage, registration/search/list/delete/Forget and owner generations | `docs/superpowers/specs/2026-12-01-memory-runtime-contract.md`; `crates/serea-core/src/memory_contract.rs`; `protected_memory_backend.rs`; Phase M checks | Inherited; no production activation |
| Generic extraction and relation proposals | `crates/serea-core/src/memory_extraction.rs`; generic multilingual/non-fixed test coverage | Inherited; new protected-API lifecycle test adds varied inputs |
| Chat→Embedded Core→Room outbox→formal Memory→management integration | contract spec's named exact instrumentation; `SyntheticFormalMemoryRuntimeNativeIntegrationTest` and management instrumentation | Inherited; existing runtime source uses allowlisted synthetic fixtures and is not an LLM/provider integration |
| Durable restart/process-death, deletion journal, replay/idempotency | `SyntheticFormalMemoryProcessDeathHarness.kt`; `docs/superpowers/plans/2026-12-07-formal-memory-process-death-recovery.md`; Phase M exact CI | Inherited; verify final Phase N CI before acceptance |
| User-visible state and Owner management | `MemoryManagement.kt`, `MemoryManagementPanel.kt`, panel instrumentation | Phase N adds a visible retry affordance after a recoverable unavailable state |
| Same-HEAD official evidence | Baseline CI cited above | Pending Phase N Draft PR head and exact CI runs |

## N2 — dependency audit and integration

The dependency path is normal Chat composition (no Memory ports) versus explicit synthetic Gate C composition → completed-turn observer → Room outbox → authenticated formal Core API → protected storage → authorized list/search/context/delete/Forget. Deletion/revocation journals and generation fences run through the synthetic runtime JobService. Phase M already included the #264–#280 PR HEAD commits transitively; they were not re-applied, avoiding duplicate history and implementation.

Live PR/base/head audit (all listed PRs were OPEN+Draft at the N0 check; each exact head SHA is an ancestor of Phase M HEAD `309b445f6f883be417c771248a642b82f3e1a11a`):

| PR | Head / SHA | GitHub base | Inclusion/decision |
|---|---|---|---|
| #264 | `cloud/serea-v13-c01-provider-reliability-identity` / `24c8e6a1ccd4` | `serea-v13-s1-01b-core-reliability` | Included via ancestry |
| #265 | `cloud/serea-v13-c02-multi-provider-foundation` / `12efc37c16d1` | #264 | Included via ancestry |
| #266 | `cloud/serea-v13-c03-routing-usage` / `7f5e165d8834` | #265 | Included via ancestry |
| #267 | `cloud/serea-v13-c04-adaptive-context` / `8fef15004e80` | #266 | Included via ancestry |
| #268 | `cloud/serea-v13-c05-memory-foundation` / `61c718e23502` | #267 | Included via ancestry |
| #269 | `cloud/serea-v13-c06-memory-lifecycle` / `c0f3d46de455` | #268 | Included via ancestry |
| #270 | `cloud/serea-v13-android-formal-inventory` / `30b6e6e92d38` | #267 | Parallel inventory branch; included via ancestry |
| #271 | `cloud/serea-v13-c07-memory-retrieval` / `35afb9abb03e` | #269 | Included via ancestry |
| #272 | `cloud/serea-v13-c08-integration-readiness` / `c102ed64ce72` | #271 | Included via ancestry |
| #273 | `cloud/serea-v13-c08b-core-memory-integration` / `3eb1a9eb1561` | #272 | Included via ancestry |
| #274 | `cloud/serea-v13-c09a-real-ai-readiness` / `64e65673f9f9` | #273 | Included via ancestry; no real AI activation implied |
| #275 | `cloud/serea-v13-c09b-ollama-live-readiness` / `c42ef7156388` | #274 | Included via ancestry; synthetic readiness only |
| #276 | `serea-v13-s1-02-cloud-core` / `e1dfbd0f6684` | `serea-v13-s1-01b-core-reliability` | Separate S1-02 branch; included via ancestry |
| #277 | `integration/cloud-embedded-core-20261128` / `c1afd1ad3bcf` | `main` | Integration candidate containing prior branches; included via ancestry |
| #278 | `codex/chat-memory-synthetic-integration-20261129` / `1f0ad4256d12` | #277 | Included via ancestry |
| #279 | `codex/chat-memory-durable-outbox-20261130` / `16d9b5f71efc` | #278 | Included via ancestry |
| #280 | `codex/phase-m-production-memory-foundation-20261203` / `309b445f6f88` | #279 | Phase M integration base; included via ancestry |

No effective commit from these PR heads is excluded. Because each head is already reachable from the Phase M base, no cherry-pick, merge, close, retarget, force-push, or duplicate implementation was performed. PRs #264–#280 are preserved open and Draft. File-level differences between branches represent their existing staged progression; the ancestry proof means the current valid changes are present in the integration base without reapplying file overlaps.

Phase N changes currently in scope:
- `crates/serea-core/src/protected_memory_backend.rs`: one synthetic lifecycle test through generic extraction, formal protected API, persistence reopen, query-specific retrieval, idempotent replay, conflicting replay refusal, duplicate/conflict relation proposals, and generation-fenced item deletion while preserving other conversation memories.
- `android/app/src/main/java/app/serea/android/MemoryManagementPanel.kt`: explicit retry action for the existing generic Unavailable state.
- `android/app/src/androidTest/java/app/serea/android/MemoryManagementPanelTest.kt`: retry from a first synthetic read failure to a recovered management result.

## N3 — variable synthetic conversations

`protected_memory_backend::tests::synthetic_conversations_extract_register_retrieve_and_delete_independently` uses three distinct synthetic natural-language sources, extracts via the generic model adapter, validates duplicate/conflict/new relation suggestions against an existing item, registers the existing item and only the `New` proposal (proving duplicate/conflict suggestions do not auto-register), reopens persistent SQLite, verifies conversation-specific search results, proves identical replay is idempotent, rejects changed-body replay with `ReceiptMismatch`, deletes the newly registered record, and verifies the unrelated existing item remains searchable/listed at the advanced generation.

Fresh verification: `cargo test -p serea-core --features p7-memory-integration-dev --lib` — **24 passed, 0 failed**. This test does not activate a real model and the relationship model is synthetic. The Android formal-runtime instrumentation still uses allowlisted fixture data; do not claim arbitrary live-model conversation extraction.

## N4 — recovery, cancellation, authorization and stale-result dimensions

Inherited source-level and test evidence includes:
- Process termination at Room ACK / Room deletion intent / Rust tombstone commit boundaries: `android/app/src/syntheticMemoryIntegrationDev/java/app/serea/android/SyntheticFormalMemoryProcessDeathHarness.kt` and the process-death plan above.
- Durable outbox lease/retry/receipt fencing: `MemoryRuntimeOutboxProcessor.kt`, `MemoryRuntimeOutboxWorkerTest.kt`, `MemoryRuntimeOutboxTest.kt`, and `EmbeddedCoreChatHistoryIntegrationTest.kt`.
- Cancellation propagation and recovery: the joined-chat integration test's synthetic cancellation section and `MemoryManagement.kt` authorization/cancellation paths.
- Expired/revoked/stale Memory generation and context fences: `SyntheticFormalMemoryContextProvider.kt`, `SyntheticFormalMemoryRuntime.kt`, and Rust Memory contract/process-death tests.
- Late/stale Chat request handling and old callbacks: `ChatViewModelTest.kt` cancellation and stale-response cases; formal/outbox scheduler run identity fences in the two synthetic JobService/scheduler implementations.

The existing Phase M plan documents specific previously unresolved reliability cases (native in-flight cancellation, 16KB lifecycle, and WAL/power-loss behavior); those are not silently promoted to PASS by this Gate C acceptance. Final N-level check status remains pending CI and requirement-by-requirement review.

## N5 — operation/status/error/retry surface

The normal Settings management panel already distinguishes Disabled, Loading, Unavailable, and Ready; exposes search, per-item deletion and Owner Forget; and omits controls when disabled. Phase N adds a `再試行` button to the Unavailable state and an instrumentation regression that starts with one synthetic read failure, retries, and observes recovered data. Its exact identity was added to the Additional Tests manifest; the verified formal inventory is now Required 104 + Additional 33 = 137 exact test cases (33 explicitly non-required source tests remain separate). No Memory content is added to error text or diagnostics. Instrumentation compile is verified; runtime execution is pending GitHub CI (no local AVD).

## N6 — verification policy and evidence

- `cargo fmt --all -- --check` passed; `cargo test -p serea-core --features p7-memory-integration-dev --lib` passed 24/24; `cargo clippy -p serea-core --features p7-memory-integration-dev --all-targets -- -D warnings` passed.
- Isolated Kotlin/Embedded Core/Android instrumentation compilation passed with `:app:compileIsolatedAndroidTestKotlin -PsereaEmbeddedCore=true -PsereaEmbeddedCoreSyntheticMemoryIntegrationDev=true`; `:app:lintIsolated` passed; and `:app:testIsolatedUnitTest` passed **600/600** (52 JUnit XML files, 0 failures/errors/skips) with those flags. Each Android task logged the expected internal `SEREA_LOCAL_BUILD_DIR`. No AVD was started.
- The initial Gradle invocation inherited an unsupported host JDK 26 parser version (`IllegalArgumentException: 26.0.2.1`); switching only the command environment to the already-installed Temurin 17 resolved the compiler environment. No model setting was changed.
- `tools/verify_android_instrumentation.py` source/manifests consistency check: Required 104, Additional 33, Non-required 33, source 170; exact set equality PASS. Docs validator scans 284 Markdown files: PASS. First Draft PR run `48280089764` on SHA `be86b03ce71da2a3eeabca8f02cba4cb2e45bef0`: Android Build/Lint/Instrumentation Compile, Android Documentation, Integration, Security, Dependency Audit, host probe, joined-chat-memory API 35, memory-management-api API 35, Formal Memory Process Death API 35, native Memory process-death API 35, and the formal API 26/35 instrumentation jobs passed. Each formal API job reported JUnit 137 tests, failures/errors/skips 0, Required 104/104 and Additional 33/33; exact run log confirms API 26/35 process-death and stale-result protection. Android Unit failed in `Instrumentation JUnit verifier regression tests`, and the dependent Android Emulator Required Gate failed: the test expectation fixtures were still 136/32 after the manifest was correctly increased. Updated the verifier-regression fixture and associated workflow/aggregate expectations in `tests/android_instrumentation_results_tests.py`, `tests/android_emulator_workflow_tests.py`, and `tests/test_android_formal_aggregate.py` to 137/33. Local affected checks pass: instrumentation verifier 14/14, formal aggregate 8/8, campaign sentinel/count and lifecycle-summary checks 2/2. A broader local Android workflow suite is not portable on this Mac shell: 6 tests fail/2 error because the host has Bash 3 (`mapfile` unavailable) and PyYAML is absent; these are host-setup failures outside this change, and are not claimed as product regressions or passes. The stale-count failure was in regression-test expectations, not product/unit behavior; overall same-SHA CI run `48280089764` concluded **failure** due those two dependent checks. The corrected next head requires fresh CI.

## N7 — acceptance/self-review/risks

Pending final code review and same-HEAD CI. Known risk: the new multi-conversation lifecycle proof is at the Rust protected-API test boundary, while Android formal end-to-end uses source-pinned fixture text; the latter is intentionally not generalized to a live model/provider. No Phase N acceptance may imply Gate D readiness, real-key readiness, production cryptography, physical WAL erasure, 16KB lifecycle reliability, or release authorization.
