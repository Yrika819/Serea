# Code Review Report

## Report Contract

- Report type: `code-review`
- Report ID: `cr-20261129-c09c6a2b`
- Review chain ID: `rc-20261129-c09c8741`
- Review generation: `0`
- Review trigger: `initial`
- Parent review report ID: `None`
- Parent review report path: `None`
- Parent resolution ID: `None`
- Parent resolution path: `None`
- Generated at: `2026-11-29T13:02:21Z`
- Report path: `docs/reviews/2026-11-29-code-review-report-cr-20261129-c09c-6a2b-g0.md`
- Source skill: `code-review`
- Status: `Review complete within the declared scope`
- Git mutation during review: `None`
- Scope fingerprint: `sha256:68fb4697f0a9f520cfdf8b27c1e5a8e036d6abaac9b4e029f5dc197fec4ecb52`

## Scope

- Review date: `2026-11-29`
- Scope kind: `pull request`
- Scope description: `PR #277 at its exact target HEAD, focusing on C-09C Cloud fixed-probe/normal Chat boundaries, Embedded Core integration and lifecycle, Rust development-memory/storage path relevant to future Chat-memory integration, and the exact-method CI/APK provenance/runtime chain.`
- Scope mode: `full frozen scope`
- Baseline: `main 9e4da862e2c9b93731ad04def7ed83888fc6f689`
- Target: `integration/cloud-embedded-core-20261128 c1afd1ad3bcf73da38d95b22ff1ffba17d4c53d3`
- Target tree: `92203241ca085f6ec78ce2a879ee4eeddcbaa51b`
- Changed paths: `100 total in the cumulative PR diff; focused review areas are enumerated below`
- Diff size: `14,685 insertions, 286 deletions`
- Completion: `Complete within reviewed scope; unrelated S1-01B campaign-management internals, non-Cloud local-model features, and personal-beta implementation details were excluded.`
- Requirements consulted: `PR #277; docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md; docs/plans/2026-11-28-c09c-fixed-synthetic-probe.md; docs/plans/2026-11-28-cloud-embedded-core-integration-candidate.md; current Owner instruction in session`
- Prior resolution consulted: `None`
- Assumptions: `No real credential was available or read. GitHub CI evidence is treated as evidence only for the exact artifact/run, not for a live provider interaction.`
- Excluded as unrelated: `S1B local campaign guard internals, unrelated S1-01B reliability backlog, local llama.cpp implementation beyond variant boundary, and general Personal Beta behavior not on the Cloud/Core/memory path.`

## Review Orchestration

- Assessment subagent: `Coordinator assessment - broad PR has three independent product/runtime risk domains; CI/APK integration was checked by coordinator`
- Orchestration decision: `Parallel specialists`
- Decision confidence: `High`
- Decision rationale: `The PR spans independent Cloud/UI/data-egress, Embedded Core/JNI lifecycle, and Rust storage/memory domains. Three read-only specialists owned those disjoint surfaces; the coordinator reviewed the Owner authorization boundary and CI/APK provenance/runtime chain, then independently rechecked all candidates retained below.`
- Coordinator override: `None`
- Context or tool limits: `No live provider request, credential access, device install, or billing was performed. Specialist reviews were static. The exact Cloud/Core runtime was verified from the already-successful disposable CI job and its artifact.`

### Risk Dimensions

- `External dispatch and credential/billing boundary: the current Owner decision does not authorize live provider use, while a future explicit one-shot probe is separately intended.`
- `Chat/Memory data lineage: the development adapter is intended for synthetic fixtures and must not be connected to actual user Chat without a separate data-boundary design.`
- `Native Core lifecycle and build isolation: Android/JNI ownership, opt-in variants, synthetic loopback, and cleanup must remain isolated.`
- `CI artifact integrity and exact test selection: provenance, exact DEX method, loopback-only test transport and IPv4/IPv6 egress rejection are part of the runtime evidence.`

### Reviewer Assignments

| Reviewer | Angle | Owned surfaces | Mandatory cross-checks | Status |
| --- | --- | --- | --- | --- |
| `R1` | Cloud/chat correctness, data flow, UI and Usage | `CloudProvider(s), MainActivity, ChatContext, routing, Usage, corresponding Android tests` | `Owner live-provider boundary, empty fixed-probe context, receipt/aggregate freshness` | `Complete` |
| `R2` | Embedded Core/JNI lifecycle and isolation | `embeddedCore sources/tests, bridge crate, build variants and Core/Cloud boundary` | `Cleanup, cancellation caveat, exact synthetic-only integration` | `Complete` |
| `R3` | Rust memory/storage contract | `serea-core dev-memory adapter, serea-storage P7 fixture/migration/retrieval changes` | `No normal Chat caller, synthetic-only inputs, no Cloud egress` | `Complete` |
| `R4` | CI/APK/evidence and coordinator synthesis | `Android workflow, cloud runtime shell, APK verifier, provenance, downloaded artifact and exact test evidence` | `Run/source/tree binding, firewall, cleanup, Owner APK versus test pair` | `Complete` |

### Synthesis Statement

`The coordinator re-opened the code and Owner-plan basis for each retained candidate. The fixed-probe authorization and synthetic-memory API questions are deliberately left as Questions because the current Owner-approved development candidate and the explicitly unapproved live-operation boundary need product-owner settlement before any runtime/live use. CI evidence supports the test artifact only. The review did not inspect the excluded S1B campaign implementation or every unrelated PR surface.`

## Review Snapshot

- Recommendation: `Discuss`
- Completion: `Complete within reviewed scope`
- Why now: `A concrete synthetic runtime PASS and candidate APK exist, but the APK includes a manually operated live probe/key path and the Rust dev-memory DTO accepts caller-supplied text; both need explicit boundary decisions before the next product integration.`
- Must-review now:
  1. `F1` `Should the current fixed-probe APK retain a live dispatch control while provider use is unapproved?`
  2. `F4` `Must future normal-Chat memory integration use a type/boundary that prevents real Chat text entering this synthetic fixture adapter?`
  3. `T1` `The new shell-gate test checks source strings, not result-decision behavior.`
- Findings count: `Blocker 0 | Major 0 | Minor 2 | Question 2`
- Standalone test gaps: `Blocker 0 | Major 0 | Minor 1`
- Coverage confidence: `Medium-high for the declared behavior paths; static review plus same-HEAD CI/runtime evidence`
- Biggest blind spot: `No real credential/provider use is permitted; no behavior involving provider-side charges or account state was exercised.`

## Complete Findings Index

| ID | Severity | Surface | Review risk | Confidence | Origin | Verification | Issue key | Issue fingerprint | Expected basis |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `F1` | `Question` | Settings fixed-probe action/provider | A candidate with a saved key can send to Ollama after two user actions, while live API-key registration/provider communication/billing remain unapproved. | `High` | `R2-C1 + Coordinator` | `Owner decision and approved plan traced through UI, policy, provider endpoint; no credential or network use` | `behavior; entry=Settings fixed-probe send action; contract=live provider dispatch unavailable until explicit Owner authorization; effect=confirmed user action can send provider request before standing authorization` | `ifp-sha256:3f178d89cc549cb9fb5578a73e8253e78c9b06e7f2167ef2d00f0c952d488ead` | `kind:owner-decision; strength:authoritative; evidence:docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md §6 and current Owner instruction` |
| `F2` | `Minor` | Settings model/price freshness label | A freshness label can remain “valid” after expiry while Settings remains open, although click/send gates recompute freshness and fail closed. | `Medium-high` | `R1-C1` | `State/clock trace from composition to action and final confirmation` | `behavior; entry=Cloud probe Settings freshness label; contract=show current model and price verification validity while screen remains open; effect=expired evidence stays labeled valid until recomposition` | `ifp-sha256:7f32e60e6b4574cd058e82003bb16233bb9af7137bedd370390077951c8b0b6c` | `kind:approved-design; strength:authoritative; evidence:docs/plans/2026-11-28-c09c-fixed-synthetic-probe.md §3, §21` |
| `F3` | `Minor` | Settings aggregate Usage summary | After a successful probe, the per-probe receipt is current but Settings' daily/monthly aggregate snapshot is not refreshed until re-entry or another refresh. | `High` | `R1-C2` | `State-flow trace of snapshot load/save and probe completion` | `behavior; entry=Cloud probe Settings Usage summary; contract=refresh aggregate Usage after completing a probe; effect=daily and monthly counters omit the just-settled request until Settings refresh` | `ifp-sha256:eec4fdafa2e19380d6faa3ae86fe7f6a405eee78f9b878223297f2d378c7425f` | `kind:owner-decision; strength:authoritative; evidence:Owner request for accurate Usage confirmation and docs/plans/2026-11-28-c09c-fixed-synthetic-probe.md §3` |
| `F4` | `Question` | Debug Rust development-memory adapter | A caller can label arbitrary supplied conversation text as a synthetic fixture and persist it to the development fixture; no normal Chat caller is currently present. | `Medium` | `R3-C1` | `Adapter input/feature/callsite trace; coordinator verified no Android call site in reviewed target` | `behavior; entry=development Memory adapter completed Chat input; contract=synthetic-only fixture inputs cannot accept personal Chat text; effect=debug adapter can persist caller-provided non-synthetic text in fixture database` | `ifp-sha256:31adc37273811f4c8e78d4a489055d30316a17188166db7e9ccefff930834040` | `kind:approved-design; strength:authoritative; evidence:docs/plans/2026-11-28-cloud-embedded-core-integration-candidate.md §15` |

## Blocker

None.

## Major

None.

## Minor

### F2 Minor - Stale freshness label while Settings remains open

Impact: `User-visible status may overstate freshness; it does not bypass the dispatch checks.`
Review reason: `The status label should match the current verification window, but the send controls independently check a fresh status.`
Surface: `Cloud probe Settings freshness display.`
Issue key: `behavior; entry=Cloud probe Settings freshness label; contract=show current model and price verification validity while screen remains open; effect=expired evidence stays labeled valid until recomposition`
Issue fingerprint: `ifp-sha256:7f32e60e6b4574cd058e82003bb16233bb9af7137bedd370390077951c8b0b6c`
Expected basis: `kind:approved-design; strength:authoritative; evidence:docs/plans/2026-11-28-c09c-fixed-synthetic-probe.md §3, §21`
Confidence: `Medium-high`
Origin: `R1-C1`
Coordinator verification: `MainActivity computes cloudProbeCatalogStatus from System.currentTimeMillis during composition. No expiry timer is present in the traced UI. The action and final confirmation recompute status, so expired evidence still blocks send.`

Look here first:
- [MainActivity freshness status](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L949)
- [Displayed status and action recheck](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L1270)

Failure mode:
- Expected: `The displayed status changes to stale when its evidence expires.`
- Current: `The value can stay visually “有効” until another recomposition, though send-time checks use a new timestamp.`

Evidence:
- `MainActivity.kt:949 computes the status from wall-clock time; there is no periodic invalidation in the Settings flow. MainActivity.kt:1282 and 1330 recalculate it before opening/confirming send.`

Assumptions and limits:
- `No clock-controlled UI test or runtime test for remaining open past the catalog TTL was run.`

Reviewer action:
`Approve with caveat; refresh/recompute the label on expiry or document the transient display semantics.`

### F3 Minor - Aggregate Usage snapshot is stale after probe completion

Impact: `The Settings daily/monthly counters can temporarily under-report the just-settled request; the individual probe receipt displays its returned Usage row.`
Review reason: `Usage status should update after the only explicit probe send.`
Surface: `Settings aggregate Usage summary.`
Issue key: `behavior; entry=Cloud probe Settings Usage summary; contract=refresh aggregate Usage after completing a probe; effect=daily and monthly counters omit the just-settled request until Settings refresh`
Issue fingerprint: `ifp-sha256:eec4fdafa2e19380d6faa3ae86fe7f6a405eee78f9b878223297f2d378c7425f`
Expected basis: `kind:owner-decision; strength:authoritative; evidence:Owner request for accurate Usage confirmation and docs/plans/2026-11-28-c09c-fixed-synthetic-probe.md §3`
Confidence: `High`
Origin: `R1-C2`
Coordinator verification: `usageSnapshot is loaded on Settings entry or limit save. Probe success updates receipt and message but does not reload usageSnapshot.`

Look here first:
- [Usage snapshot load and settings entry](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L961)
- [Probe completion updates receipt only](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L1337)

Failure mode:
- Expected: `After success, the aggregate daily/monthly counts reflect the settled row.`
- Current: `Only the per-probe receipt reads the result row; aggregate usageSnapshot retains its prior value until refreshed.`

Evidence:
- `Settings entry at MainActivity.kt:961-974 loads usage.snapshot(). Success at MainActivity.kt:1342-1344 sets cloudProbeReceipt and settingsMessage only.`

Assumptions and limits:
- `The individual receipt's usage row was confirmed by the exact synthetic runtime test; this finding concerns the separate aggregate UI snapshot.`

Reviewer action:
`Add a snapshot refresh after probe completion, or make the aggregate status explicitly stale.`

## Questions

### F1 Question - Live fixed-probe capability while live provider use is unapproved

Approval impact: `The candidate APK includes a functioning route to the real Ollama endpoint; current Owner instructions prohibit API-key registration, provider communication and billing until a fresh decision.`
Needed context: `Should this candidate retain the manually triggered live fixed-probe control for a later Owner decision, or should the external-scope policy and key-save UI remain disabled until explicit authorization is added?`
Surface: `Settings credential save, fixed-probe final confirmation and the external provider policy.`
Issue key: `behavior; entry=Settings fixed-probe send action; contract=live provider dispatch unavailable until explicit Owner authorization; effect=confirmed user action can send provider request before standing authorization`
Issue fingerprint: `ifp-sha256:3f178d89cc549cb9fb5578a73e8253e78c9b06e7f2167ef2d00f0c952d488ead`
Expected basis: `kind:owner-decision; strength:authoritative; evidence:docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md §6 and current Owner instruction`
Confidence: `High`
Origin: `R2-C1 + Coordinator`
Coordinator verification: `FIXED_SYNTHETIC_PROBE_ENABLED is true; the UI permits saving a key and, after hardware-backed credential/free-use/model/price checks, opening a second final send action. The provider endpoint is https://ollama.com/api/chat. No provider operation was performed.`

Look here first:
- [Fixed-probe live-dispatch policy](../../android/app/src/main/java/app/serea/android/CloudProviders.kt#L55)
- [Credential and final-send UI](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L1244)

Evidence:
- `CloudLiveDispatchPolicy allows the exact probe for EXTERNAL scope at CloudProviders.kt:114-120. MainActivity has an API-key save control at 1244-1259, a fixed probe confirmation control at 1280-1295, and a final one-shot network-send button at 1326-1363. The UI acknowledges local caps do not guarantee zero provider billing. No real credential was present/read, no APK was installed, and no request was sent.`

Settlement criterion:
- `Owner explicitly confirms whether the feature stays as a dormant-for-operations candidate until manual approval, or directs a code-level fail-closed gate to remain active until the real-provider use is separately approved. In either case, no live use occurs before that decision.`

Reviewer action:
`Ask Owner; do not register a key or press send.`

### F4 Question - Enforce synthetic-only values before future normal-Chat memory integration

Approval impact: `A future caller could pass actual conversation text through a debug development adapter into a local SQLite fixture, despite the adapter's synthetic-only documentation.`
Needed context: `Before connecting memory to real Chat, decide whether synthetic-only must be enforced by a stronger input type/fixture boundary or whether the debug-only opt-in and caller discipline suffice.`
Surface: `DevMemoryAdapter::on_chat_result and P7DevCompletedConversation.`
Issue key: `behavior; entry=development Memory adapter completed Chat input; contract=synthetic-only fixture inputs cannot accept personal Chat text; effect=debug adapter can persist caller-provided non-synthetic text in fixture database`
Issue fingerprint: `ifp-sha256:31adc37273811f4c8e78d4a489055d30316a17188166db7e9ccefff930834040`
Expected basis: `kind:approved-design; strength:authoritative; evidence:docs/plans/2026-11-28-cloud-embedded-core-integration-candidate.md §15`
Confidence: `Medium`
Origin: `R3-C1`
Coordinator verification: `The development feature is opt-in/debug-only, fixes synthetic owner/classification mapping, and uses the Mock extractor, but the public DTO exposes arbitrary caller-provided text. No in-repository Android normal-Chat callsite uses this adapter at target HEAD.`

Look here first:
- <a href="../../crates/serea-core/src/dev&#95;memory.rs#L82">Development adapter accepts caller conversation</a>
- [Fixture DTO contains caller text](../../crates/serea-storage/src/p7_integrated_recovery_tests.rs#L48)

Evidence:
- `P7DevCompletedConversation and P7DevTurn have public text and ID fields. DevMemoryAdapter::on_chat_result passes any successful generic result plus this conversation to extract_completed; the storage fixture persists accepted text. The feature is explicitly described as dev-only, and the reviewed target has no normal Chat callsite.`

Settlement criterion:
- `Before any actual Chat-memory connection, Owner/product design confirms an enforced synthetic-only boundary or separately authorizes and designs real-data persistence, retention, deletion, and retrieval semantics. This review did not enable memory or persist actual Chat data.`

Reviewer action:
`Ask Owner before implementation connects this adapter to user Chat.`

## Test Gaps

| ID | Severity | Surface | Missing coverage | Risk | Origin | Evidence | Issue key | Issue fingerprint | Expected basis |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `T1` | `Minor` | Cloud/Core instrumentation result gate | The regression test checks marker strings in the shell file but does not execute the status/output decision logic against representative passing, zero-test, failed, and instrumentation-abort outputs. | A future shell condition could retain expected strings while changing the behavior. | `Coordinator` | `tests/test_cloud_core_ci_artifacts.py:33-41`; successful same-HEAD runtime provides integrated evidence, but not decision-table regression coverage. | `test-gap; entry=CI Cloud/Core instrumentation-result decision; contract=regression test rejects failed or zero-test output and accepts exactly one passing selected method; gap=test checks marker strings but does not execute decision logic against representative status and output combinations` | `ifp-sha256:56c14f2e69c0acc52e95663c63c217dbca4206b713d50405264649fa78465cd5` | `kind:owner-decision; strength:authoritative; evidence:C-09C exact-method runtime acceptance and current Owner acceptance of exact runtime PASS` |

## Review Coverage Ledger

| Area ID | Area / path | Touched files or entry points | Owner | Depth | Status | Result | Evidence / next step |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `A1` | Fixed probe Settings/send authorization | `MainActivity.kt`, `CloudProviders.kt`, `CloudProvider.kt` | `R1/R2/R4` | `contract trace` | `Finding F1` | `Manual final confirmation reaches the live external provider endpoint when a key exists; Owner decision needed about dormant code capability.` | `No live use or credential access; see F1.` |
| `A2` | Freshness status display | `MainActivity.kt`, `CloudProvider.kt` | `R1` | `dependency trace` | `Finding F2` | `Label can become stale without recomposition; actual action and final-send checks refresh status.` | `Consider expiry-triggered refresh.` |
| `A3` | Aggregate Usage presentation | `MainActivity.kt`, `UsageAccounting.kt` | `R1` | `state trace` | `Finding F3` | `Per-probe receipt is current; aggregate snapshot is not refreshed after success.` | `Refresh the snapshot or label it stale.` |
| `A4` | Egress/Usage/Dispatch order and Cloud request contents | `CloudProviders.kt`, `CloudProvider.kt`, `SecurityPorts.kt`, `UsageAccounting.kt`, corresponding tests | `R1/R4` | `contract trace + runtime verified` | `Reviewed - no issue found` | `Exact gates and existing tests traced; latest synthetic loopback runtime and settled Usage evidence passed.` |
| `A5` | Embedded Core owner/lifecycle/build isolation | `EmbeddedCoreAdapter.kt`, `EmbeddedCoreModelChatPort.kt`, `EmbeddedCoreDiagnosticChatSession.kt`, Rust bridge, Gradle variants | `R2` | `dependency trace` | `Reviewed - no issue found` | `No concrete defect in the covered C-09C path. Known native internal cancellation/process/WAL reliability issues remain outside this integration finding unless a concrete dependency is proven.` |
| `A6` | Future development-memory input boundary | development-memory module, P7 development DTO/fixture | `R3` | `contract trace` | `Finding F4` | `The API is dev-only but caller-supplied text is not intrinsically synthetic.` | `Resolve before attaching to real Chat.` |
| `A7` | Storage fixture migration/retrieval/Forget behavior | `experimental_memory.rs`, `migrate.rs`, `store.rs`, P7 tests | `R3` | `dependency trace` | `Reviewed - no issue found` | `Separate fixture migration, owner/class query filters, expiry/tombstones, provenance and failure handling traced.` |
| `A8` | CI exact DEX/provenance/firewall/cleanup artifact chain | `android.yml`, `run_android_cloud_core_probe_ci.sh`, `verify_cloud_core_probe_apks.py`, artifact `15308026835` | `R4` | `runtime verified` | `Reviewed - no issue found` | `Source/build/tree provenance, exact DEX method, two-package cleanup, loopback allow and IPv4/IPv6 catch-all reject evidence verified. Owner APK is distinct from instrumentation pair and has no runtime firewall.` |
| `A9` | Harness output regression test | `tests/test_cloud_core_ci_artifacts.py` | `R4` | `diff-only + CI result` | `Reviewed - no issue found` | `Static test catches marker-string regression; broader behavioral fixture coverage is tracked as T1.` | `Add a decision-function fixture as follow-up.` |

## Subagent Candidate Adjudication

| Candidate ID | Proposed by | Decision | Final ID | Coordinator evidence | Reason |
| --- | --- | --- | --- | --- | --- |
| `R1-C1` | `R1` | `Accepted` | `F2` | `MainActivity.kt:949, 1270-1293` | `The displayed clock-derived status lacks expiry-triggered recomposition; send-time guards independently recheck.` |
| `R1-C2` | `R1` | `Accepted` | `F3` | `MainActivity.kt:961-974, 1337-1344` | `Probe completion updates receipt/message but not aggregate usageSnapshot.` |
| `R1-D1` | `R1` | `Dismissed` | `None` | `CloudProviders.kt:63-120; CloudProvider.kt:176-191; MainActivity.kt:1274-1363` | `Ordinary Cloud Chat remains denied; fixed text/context is gated, and live operation requires explicit visible user actions. Whether retaining that capability before Owner live-use approval is intentional is F1 Question, not an assumed defect.` |
| `R2-C1` | `R2` | `Accepted as Question` | `F1` | `Owner decision §6; CloudProviders.kt:55-120; MainActivity.kt:1244-1363` | `The code enables a manually triggered live path while real use is unapproved; product intent about whether the candidate must be technically disabled requires Owner settlement.` |
| `R2-D1` | `R2` | `Dismissed` | `None` | `EmbeddedCoreAdapter.kt and EmbeddedCoreModelChatPort.kt plus their tests` | `No separate ownership defect was verified in the bounded C-09C path; broader native cancellation remains tracked reliability work.` |
| `R3-C1` | `R3` | `Accepted as Question` | `F4` | `development-memory module lines 45-110; P7DevCompletedConversation public text fields; no normal Chat callsite found` | `Synthetic-only is documented but not encoded in caller-supplied values; no current product caller makes this an observed data leak.` |
| `R3-D1` | `R3` | `Dismissed` | `None` | `migrate.rs/store.rs and retrieval SQL/tests` | `Fixture migration remains separate; owner/class filtering, tombstones, failed-chat handling and no Cloud egress were covered.` |

## Evidence Appendix

### Diff Inventory

| File or area | Classification | Semantic review area considered |
| --- | --- | --- |
| `android/app/src/main/java/app/serea/android/{MainActivity,CloudProvider,CloudProviders,ChatContext,AdaptiveModelRouter,UsageAccounting,ChatSessionComposition,SecurityPorts}.kt` | `surface` | `Chat UI, provider gate, credential use, context, Usage, response` |
| `android/app/src/embeddedCore/**`, `android/app/src/embeddedCoreAndroidTest/**`, `android/app/src/embeddedCoreUnitTest/**`, `crates/serea-android-bridge/**` | `surface` | `Core lifecycle, native ownership, variant isolation, tests` |
| development-memory module, `crates/serea-storage/src/{experimental_memory,migrate,store}.rs` and related P7 tests | `surface` | `Synthetic memory, persistence, migration, retrieval, data boundary` |
| `.github/workflows/android.yml`, `tools/run_android_cloud_core_probe_ci.sh`, `tools/verify_cloud_core_probe_apks.py`, `tests/test_cloud_core_ci_artifacts.py` | `config/test-only` | `Exact method, source provenance, signature/package checks, firewall and cleanup` |

### Verification Commands

- `python3 -m unittest tests.test_cloud_core_ci_artifacts -v` -> `6 tests, OK (run before review at exact source HEAD)`
- `bash -n tools/run_android_cloud_core_probe_ci.sh` -> `PASS (run before review at exact source HEAD)`
- `git diff --check` -> `PASS for the final harness fix before its commit; full PR binary diff hash recorded in scope fingerprint`
- `gh run view 46254105167` -> `API 26 Formal PASS; API 35 Formal PASS; Cloud/Core loopback PASS; Identity Isolation failed first attempt on Maven Central HTTP 429 and was requested for same-run job-only rerun (attempt 2 was still in progress at report time)`
- `gh run view 46254105070` -> `Native platform validation all matrix jobs PASS`
- `gh run view 46254105120` -> `Full CI PASS`
- `gh run view 46254105119` -> `Fast CI PASS`
- `gh run view 46254105063` -> `SQLite portability PASS`
- `gh run view 46254105155` -> `Rust Dependency Security PASS`
- `gh run view 46254105169` -> `Android Functional Focused (Non-Required) PASS`
- `gh run view 46254105249` -> `Real IME diagnostic failed its scope guard; non-required`
- `shasum -a 256 /tmp/serea-c09c-cloud-core-api35-46254105167/owner-candidate/serea-cloud-core-fixed-probe.apk` -> `c2c6985f29d20af851b770060f9bbc297c6e599306a17d29ad0cc0f6336ddfe`
- `apksigner verify --print-certs <candidate APK>` -> `Signer verified; Android Debug cert SHA-256 21fc8ef88b2c340c9140183853a8c3182b8acfd6243053e4cfa2b6033c9da5df`
- `gh api .../actions/runs/46254105167/artifacts` and downloaded provenance -> `source HEAD, build checkout/tree, package IDs, embedded Core, DEX method and APK digests match the reported candidate/runtime pair`

### Supporting Code Links

| ID | Role | Link | Why it matters |
| --- | --- | --- | --- |
| `F1` | `entry` | [probe credentials and controls](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L1244) | `Shows key save, free-use check and send flow.` |
| `F1` | `risk` | [external probe policy](../../android/app/src/main/java/app/serea/android/CloudProviders.kt#L55) | `Fixed synthetic probe is allowed for external scope.` |
| `F2` | `entry` | [clock-derived freshness state](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L949) | `Status is calculated during composition.` |
| `F2` | `risk` | [freshness display](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L1270) | `Visible validity text can lag expiry.` |
| `F3` | `entry` | [Usage snapshot loading](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L961) | `Aggregate snapshot loads on route entry.` |
| `F3` | `risk` | [probe completion](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L1337) | `Success updates the receipt but not aggregate snapshot.` |
| `F4` | `entry` | <a href="../../crates/serea-core/src/dev&#95;memory.rs#L91">development adapter</a> | `The adapter accepts supplied fixture content.` |
| `F4` | `risk` | [public fixture text](../../crates/serea-storage/src/p7_integrated_recovery_tests.rs#L48) | `Caller controls text persisted by the mock extraction path.` |
| `T1` | `test` | [string-level regression check](../../tests/test_cloud_core_ci_artifacts.py#L33) | `Does not execute the shell decision table.` |

### Dismissed Coordinator Candidates

| Candidate | Decision | Evidence |
| --- | --- | --- |
| `The preceding failed Cloud/Core CI run proves runtime failure.` | `Dismissed` | `The later same-HEAD dedicated job completed exactly 1 test successfully; the first run's missing output marker was a harness false rejection, not a runtime test failure.` |
| `The Owner candidate has CI's outbound firewall.` | `Dismissed` | `Provenance explicitly says firewall is not included in Owner APK; firewall evidence is for ephemeral CI emulator only.` |
| `The API 26/35 Formal jobs remain unverified.` | `Dismissed` | `Same-HEAD Android run 46254105167 reports both Formal jobs success.` |
| `Maven 429 indicates Identity Isolation product/test failure.` | `Dismissed pending rerun` | `First-attempt log shows Maven Central returned HTTP 429 resolving Groovy 3.0.22 for lintVitalAnalyzeBeta; subsequent missing evidence is downstream from that build abort. Same-job rerun is in progress.` |

### Blind Spots

| Area ID | Blind spot | Decision risk | What would resolve it |
| --- | --- | --- | --- |
| `A1` | `No live provider/account operation` | `Cannot establish account free eligibility, billing outcome, credential acceptance, or live response.` | `Separate explicit Owner authorization; none was used in this review.` |
| `A5` | `No real device / installed Owner APK` | `Runtime UI state and hardware-backed KeyStore experience on a real device remain unverified.` | `Owner-authorized development environment operation; physical devices remain out of bounds.` |
| `A6` | `No downstream/out-of-tree callers of Rust dev-memory API` | `The public dev API may have consumers not represented in repository search.` | `Inspect consumers before future real Chat integration.` |
| `A8` | `Owner APK has Internet permission and no packaged egress firewall` | `Code-level fixed-probe restrictions do not equal OS-level network isolation.` | `Treat Owner APK as a reviewable candidate; do not use until Owner approves live provider operation and understands this boundary.` |
| `A9` | `No mocked shell decision-table test` | `Script behavior regression protection is less direct than representative output/status testing.` | `Add a pure evaluator or mocked adb/instrumentation output tests.` |

## Prior Resolution Reconciliation

None - initial review generation.

## Receiving Handoff

- Handoff status: `Ready for receiving-code-review`
- Automatic receiving permitted: `No`
- Source report ID: `cr-20261129-c09c6a2b`
- Scope fingerprint to recheck: `sha256:68fb4697f0a9f520cfdf8b27c1e5a8e036d6abaac9b4e029f5dc197fec4ecb52`
- Actionable finding IDs: `None pending Owner settlement`
- Deferred finding IDs: `F2, F3`
- Actionable test-gap IDs: `None`
- Deferred test-gap IDs: `T1`
- Open question IDs: `F1, F4`
- Open coverage area IDs: `None`
- Highest-risk verification to repeat: `Do not run live provider tests. Recheck same-HEAD Identity Isolation rerun and verify no API key or provider request was introduced.`
- Suggested implementation boundaries: `If authorized, refresh Settings catalog status at expiry and refresh aggregate Usage after probe completion. Do not connect the Rust synthetic dev-memory adapter to normal Chat without an Owner-approved data-boundary design.`
- Re-review note: `Treat every finding as a claim to verify. Challenges require a counterclaim, argument, evidence, limits, and settlement criterion.`
- Chain rule: `Generation 1 is terminal. Do not automatically invoke receiving-code-review; return remaining findings to the user or product owner.`

## Report Self-Check

- `yes` Actual assessment mode and rationale are recorded: coordinator assessment plus three read-only specialists.
- `yes` Every changed review-relevant in-scope area appears in the Review Coverage Ledger.
- `yes` Every final finding appears in the index and matching card.
- `yes` Every `Finding F#` area references an existing finding.
- `yes` Every standalone test gap has a stable ID and severity.
- `yes` Every finding and test gap has a unique semantic issue fingerprint and authoritative basis or is an explicit Question.
- `yes` Generation, trigger, parent resolution, scope mode, and receiving handoff satisfy the bounded chain contract.
- `yes` Generation 0 has no parent resolution reconciliation.
- `yes` Findings/test gap are deferred or open in the handoff exactly once; Questions are listed in the open-question field.
- `yes` Every meaningful specialist candidate is adjudicated.
- `yes` Every Not-covered area has a reason and next step; scope exclusions and blind spots are explicit.
- `yes` Recommendation follows the skill mapping: open Questions imply Discuss.
- `pending` The code-review report validator must pass before this report is treated as complete.
- `yes` Git state was not mutated by review; the report is a new review artifact only.
