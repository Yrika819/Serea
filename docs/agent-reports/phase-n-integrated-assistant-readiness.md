# Phase N — Integrated Assistant Readiness: execution evidence

Status: **READY_FOR_OWNER_REVIEW** (N0–N7 evidence synchronized to exact verified source/evidence HEAD `b59dc74a8e0ae1b05a45576cbc4263c280988566`, Tree `a539fedbb8ccfafb32c4fe96036336886232c54c`; PR #281 remains OPEN+Draft.)

## Scope and retained boundaries

- Exact evidence validation head: `integration/phase-n-assistant-readiness-20261208`, `b59dc74a8e0ae1b05a45576cbc4263c280988566` (Tree `a539fedbb8ccfafb32c4fe96036336886232c54c`), based on Phase M branch `codex/phase-m-production-memory-foundation-20261203` at `309b445f6f883be417c771248a642b82f3e1a11a`. The implementation/source validation head remains `f033f59ad65c062e98e6b94dab480abe9357346f` (Tree `4e2eab21da4a113d07c197201f27159b698d4f63`); all later commits are documentation-only. At exact b59dc74, workspace HEAD/tree/clean status, remote ref and PR #281 OPEN+Draft+mergeable state were directly checked. Successful exact-SHA PR runs and the one PR Native failure plus same-SHA successful dispatch are itemized below.
- Gate C only; public/normal composition, production Memory, real owner identity/key service, real data, provider/network activation, billing, Gate D, production signing, physical devices, Draft→Ready, and main merge remain excluded.
- No local AVD was started. Android runtime testing used GitHub CI only. Shared storage checks confirmed Data volume UUID `BB9D6AA3-65B8-4C98-A0CB-2A5803860680`, 35 GiB free, `.cargo/config.toml` and offline Cargo metadata both target `/Volumes/Tahoe - Data/Users/yuta/DevelopmentStorage/RustBuild/serea-v13-s1-01b-core-r-b72097e7e5f54a4a`, `android/app/build` symlink target `/Volumes/Tahoe - Data/Users/yuta/DevelopmentStorage/AndroidBuild/serea-v13-s1-01b-core-r-b72097e7e5f54a4a`, and `android-common check: OK`. The existing root `target/` directory was not modified; Cargo metadata showed builds use the approved internal directory. Isolated Gradle runs logged the correct `SEREA_LOCAL_BUILD_DIR`.
- Sol/Astra and model/provider settings were not changed.

## N0 — live baseline, branches, PRs, checks, decisions

- Baseline HEAD was clean `309b445f6f883be417c771248a642b82f3e1a11a`; a new integration branch was created without modifying the Phase M branch.
- PRs #262–#280 were OPEN and Draft at N0; PR #281 is the Phase N Draft, OPEN, based on the Phase M branch, mergeable, and has not been marked Ready. All #264–#280 current PR head commits are ancestors of Phase M HEAD, so no in-range change was reapplied or omitted. Related PR #263 is not an ancestor and is deliberately excluded as the superseded C-01 alternative described in N2. The owner’s source PRs remain open/unmodified.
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
| Same-HEAD official evidence | PR #281 exact evidence HEAD `b59dc74`; source implementation was validated at `f033f59` | All named workflows have successful exact-head results except the PR-triggered Native run, whose host-capacity failure is disclosed and separately covered by a successful full same-SHA dispatch in N6 |

## N2 — dependency audit and integration

The dependency path is normal Chat composition (no Memory ports) versus explicit synthetic Gate C composition → completed-turn observer → Room outbox → authenticated formal Core API → protected storage → authorized list/search/context/delete/Forget. Deletion/revocation journals and generation fences run through the synthetic runtime JobService. Phase M already included the #264–#280 PR HEAD commits transitively; they were not re-applied, avoiding duplicate history and implementation.

Live PR/base/head audit (PRs #262–#280 were OPEN+Draft at the N0 check. Exact head SHA ancestry to Phase M HEAD `309b445f6f883be417c771248a642b82f3e1a11a` is shown explicitly; #263 is the one related alternative not included):

| PR | Head / SHA | GitHub base | Inclusion/decision |
|---|---|---|---|
| #262 | `serea-v13-s1-01b-core-reliability` / `3042d268fe59` | `s1-01a-embedded-core-preserve-20261123223142` | Base S1-01B work; included via ancestry |
| #263 | `cloud/serea-v13-c01-provider-reliability` / `996abe21d19e` | #262 | Not included; superseded/incompatible C-01 alternative (disposition below) |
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

No effective commit from in-range PR #264–#280 is excluded. Related PR #263 is deliberately excluded: it is an alternative branch from #262, not an ancestor of Phase M. Its `CloudProvider.kt` refactor removes the later Cloud provider registry/routing, bounded output-token policy, dispatch-purpose/Egress gate, and the usage-controlled `CloudCandidatePort` in favor of an adapter-only fixed probe. That conflicts with the subsequent C-02/C-04/C-08/C-08B integration already present at Phase M. Its strict response/usage cases are covered in the current adapter/test family (including the extreme usage-exponent and HTTP 402 mapping tests) and were exercised by Phase M Android unit/formal CI. The branch report itself says ADR-0044 is PROPOSED, not ratified. Cherry-picking the entire C-01 branch would regress later integration contracts; no isolated change was shown to be missing and safe to transplant, so no portion is applied. PR #263 remains open and Draft; no source PR is closed, retargeted, force-pushed, or rewritten. File-level differences between branches represent their existing staged progression; the ancestry proof means the current valid changes are present in the integration base without reapplying file overlaps.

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

The existing Phase M plan documents specific previously unresolved reliability cases (native in-flight cancellation, 16KB lifecycle, and WAL/power-loss behavior); those are not silently promoted to PASS by this Gate C acceptance. These unrelated reliability items remain backlog, not Phase N blockers. Phase N CI evidence is itemized under N6.

## N5 — operation/status/error/retry surface

The normal Settings management panel distinguishes Disabled, Loading, Unavailable, and Ready; exposes search, per-item deletion and Owner Forget; and omits controls when disabled. Phase N adds a `再試行` button to Unavailable and an instrumentation regression that starts with one synthetic read failure, retries, and observes recovered data. Its exact identity is in the Additional Tests manifest. On the final checked validation head, API 26 and API 35 each verified and executed Required 104/104 + Additional 33/33 (137 JUnit cases; zero failures, errors or skips), including this new exact method. No Memory content is added to error text or diagnostics. No local AVD was used.

## N6 — verification policy and evidence

- `cargo fmt --all -- --check` passed; `cargo test -p serea-core --features p7-memory-integration-dev --lib` passed 24/24; `cargo clippy -p serea-core --features p7-memory-integration-dev --all-targets -- -D warnings` passed.
- Isolated Kotlin/Embedded Core/Android instrumentation compilation passed with `:app:compileIsolatedAndroidTestKotlin -PsereaEmbeddedCore=true -PsereaEmbeddedCoreSyntheticMemoryIntegrationDev=true`; `:app:lintIsolated` passed; and `:app:testIsolatedUnitTest` passed **600/600** (52 JUnit XML files, 0 failures/errors/skips) with those flags. Each Android task logged the expected internal `SEREA_LOCAL_BUILD_DIR`. No AVD was started.
- The initial Gradle invocation inherited an unsupported host JDK 26 parser version (`IllegalArgumentException: 26.0.2.1`); switching only the command environment to the already-installed Temurin 17 resolved the compiler environment. No model setting was changed.
- `tools/verify_android_instrumentation.py` source/manifests consistency: Required 104, Additional 33, Non-required 33, source 170; exact set equality PASS. `python3 tools/validate_docs.py docs` scanned 286 Markdown files and passed.
- Local verification: Rust fmt PASS; Core test suite 24/24; Core Clippy `-D warnings` PASS. Android isolated instrumentation compile and lint PASS; Android unit suite 600/600 (52 XML files, no failures/errors/skips). Python affected regressions: verifier 14/14, formal aggregate 8/8, focused campaign/lifecycle checks 2/2. Broad local `android_emulator_workflow_tests.py` was HOST_INFRA on this Mac (6 failures/2 errors from Bash 3 lacking `mapfile` and absent PyYAML); GitHub Android Unit on the current head subsequently passed all of those checks.
- **Exact evidence HEAD `b59dc74a8e0ae1b05a45576cbc4263c280988566`, Tree `a539fedbb8ccfafb32c4fe96036336886232c54c`, PR #281:** direct workspace/remote/PR checks confirmed HEAD, Tree, clean status, remote ref equality, PR OPEN+Draft+mergeable. Successful exact-SHA PR runs: Android `48392216230`, Fast CI `48392215858`, Full CI `48392216099`, Cross-architecture SQLite `48392215946`, RustSec `48392215935`, Git hooks `48392216067`, and Android Personal Beta Contract Tests `48392216065`. Android API26 job `148626098187` and API35 job `148626098214` each logged **137 tests, 0 failures/errors/skips**, Required **104/104**, Additional **33/33**; runtime, build/lint, unit/integration/security, identity/provenance and contract lanes passed on the first attempt at this HEAD.
- **Native platform, exact same SHA:** PR-triggered run `48392215827` has a failed conclusion because hosted macOS ARM64 runners were not acquired; annotations report capacity/not-acquired, not test failures. Other PR-run matrix lanes passed. Full same-SHA workflow_dispatch `48400271079` concluded success across the matrix, including Stable macOS ARM64 `148647763608`, Rust 1.89.0 macOS ARM64 `148647763694`, and all Linux/Windows/macOS x86_64/ARM64 jobs. The PR-triggered failure remains visible and is not represented as green.
- **All other exact-SHA runs passed:** Android `48392216230`, Fast CI `48392215858`, Full CI `48392216099`, Cross-architecture SQLite `48392215946`, RustSec `48392215935`, Git hooks `48392216067`, Android Personal Beta Contract Tests `48392216065`. SQLite, Git hooks, Android and all other listed workflows report green at b59dc74. `gh pr checks --required` reports no configured required contexts on this Draft; `gh pr checks` still shows the Native PR-run failure, reconciled by the successful complete same-SHA dispatch matrix.
- Earlier evidence heads `8181720471f2aa08acc371e72f6a670d2c37bb18`, `86a46a96f1cd47ca1697d2992695606f8433098f`, `249fb2397ed54ccebbdc1ae5b0fe4973aa2fbc29`, and `f033f59ad65c062e98e6b94dab480abe9357346f` remain historical snapshots; current evidence is exact b59dc74.
- **Source implementation/evidence HEAD `f033f59ad65c062e98e6b94dab480abe9357346f`, Tree `4e2eab21da4a113d07c197201f27159b698d4f63`, PR #281:** GitHub Android run `48303207990`, **first attempt success**. API 26 job `148305670740` and API 35 job `148305670675` each logged JUnit **137 tests, 0 failures/errors/skips**, Required **104/104**, Additional **33/33**, source identity set 104+33+33=170. Process-death and named Chat/Memory/outbox/runtime API jobs passed; Android Unit, Integration, Security, Build/Lint/Instrumentation Compile, Host Probe, emulator storage/provenance and final reacceptance bundle passed. Run log search by exact job IDs and output strings confirms the totals.
- **Other exact-head f033f59 checks all successful:** Fast CI `48303207724`; Full CI `48303207768`; Native platform `48303207701` (stable/MSRV Linux, Windows, macOS x86_64/ARM64); SQLite portability `48303207738`; RustSec `48303207688`; Git hooks `48303207662`; Personal Beta Contract Tests `48303207745`. This records source implementation validation, supplemented by the final documentation HEAD matrix above.
- Earlier source-identical validation head `b3814f5` had an API 26 Ubuntu APT mirror-sync preflight mismatch, one unrelated `GoogleCalendarDemoLoopbackUiTest` non-looper/Choreographer failure after the formal 137 cases passed, and a cancelled macOS ARM64 job. These records were preserved; each failed/cancelled job was retried once without bypass and passed on that same SHA. The final f033f59 full workflow matrix passed on its first attempt.

## N7 — acceptance/self-review/risks

Review records: generation 2 at `docs/reviews/2026-12-09-code-review-report-cr-20261209-f033f59.md` covers implementation/source through f033f59; generation 0 audits at 8181720, 86a46a9 and 249fb23 are historical. Current ledger state b59dc74 was checked against live exact-SHA workflows and PR metadata. Reviews are coordinator-executed because no independent reviewer/subagent tool was available; no GitHub APPROVED or external independent review is claimed. Earlier snapshots remain preserved. Residual risk: the multi-conversation variable-input lifecycle test runs at the Rust protected-API boundary, while Android full runtime uses allowlisted synthetic fixtures; it does not establish live-model extraction. Phase M’s separate native in-flight cancellation, 16KB lifecycle and physical WAL-erasure reliability concerns remain unclaimed and do not block this Gate C Phase N goal. No acceptance implies Gate D, real-key/provider activation, production cryptography, physical WAL erasure, or release authorization.
