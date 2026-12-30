# Code Review Report

## Report Contract

- Report type: `code-review`
- Report ID: `cr-20261204-c09cfixg1`
- Review chain ID: `rc-20261129-c09c8741`
- Review generation: `1`
- Review trigger: `post-implementation`
- Parent review report ID: `cr-20261129-c09c6a2b`
- Parent review report path: `docs/reviews/2026-11-29-code-review-report-cr-20261129-c09c-6a2b-g0.md`
- Parent resolution ID: `rr-20261204-c09cfix`
- Parent resolution path: `docs/reviews/2026-12-04-receiving-code-review-resolution-rr-20261204-c09cfix.md`
- Generated at: `2026-12-04T09:56:19Z`
- Report path: `docs/reviews/2026-12-04-code-review-report-cr-20261204-c09cfixg1.md`
- Source skill: `code-review`
- Status: `Review complete within the declared scope`
- Git mutation during review: `None`
- Scope fingerprint: `sha256:85e30049b728a86099690f254167010e125ee70c91b1b63d6964d2f88be7e77f`

## Scope

- Review date: `2026-12-04`
- Scope kind: `commit range`
- Scope description: `PR #279 implementation delta from 391065e85f0e5f73becf0ea484f0a1400374baef to bf5af30aa97bffaba4aec1481beeb1cca089b4e1, plus the affected Settings probe, synthetic Chat/Memory, CI decision, and APK provenance execution chains. The predecessor generation-0 review covered PR #277; this stacked PR resolution retains its issue lineage.`
- Scope mode: `implementation delta plus affected execution chains`
- Baseline: `PR #279 prior HEAD 391065e85f0e5f73becf0ea484f0a1400374baef`
- Target: `PR #279 HEAD bf5af30aa97bffaba4aec1481beeb1cca089b4e1; Tree 1f225b686562cdf1244c45285e147da779614e2e`
- Changed paths: `4`
- Diff size: `106 insertions, 3 deletions`
- Completion: `Complete within reviewed scope`
- Requirements consulted: `Generation-0 report cr-20261129-c09c6a2b; its resolution rr-20261204-c09cfix; PR #279; docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md; current local Serea storage policy`
- Prior resolution consulted: `rr-20261204-c09cfix, docs/reviews/2026-12-04-receiving-code-review-resolution-rr-20261204-c09cfix.md`
- Assumptions: `All exercised provider and Memory data are synthetic; Cloud runtime tests use loopback-only ephemeral CI emulators; no live credential, user data, or provider activation is authorized or inferred.`
- Excluded as unrelated: `API 35/16KB reliability lifecycle and real-personal-Chat Memory; no local AVD or physical-device operation was part of this review.`

## Review Orchestration

- Assessment subagent: `Subagent unavailable - coordinator fallback`
- Orchestration decision: `Single reviewer`
- Decision confidence: `medium`
- Decision rationale: `The implementation delta is a narrow four-file change, and the affected paths are covered by deterministic unit tests plus same-SHA Android CI. Tool discovery found no general-purpose subagent or code-review agent, so the coordinator performed a bounded source/test/artifact review and does not claim independent-agent review.`
- Coordinator override: `None`
- Context or tool limits: `No independent reviewer tool was available. No real-provider execution or device install was performed, consistent with retained Owner boundaries.`

### Risk Dimensions

- `Time-sensitive Settings state: a stale label must not outlive model/price evidence while the route remains open; the dispatch gate must remain fail-closed.`
- `Usage accounting: the displayed aggregate must refresh after settled success or uncertain failure without weakening reserve/settle ordering.`
- `Synthetic Memory boundary: Android-facing fixture content must remain exact-allowlisted and separate from personal Chat text.`
- `CI provenance and safety: instrumented candidate artifacts must be bound to the PR source/tree and must not be mistaken for production-signed or egress-firewalled artifacts.`

### Reviewer Assignments

| Reviewer | Angle | Owned surfaces | Mandatory cross-checks | Status |
| --- | --- | --- | --- | --- |
| `R1` | Coordinator implementation review | `CloudProbeSettingsState.kt`, `MainActivity.kt`, `CloudProviderRegistryTest.kt`, Rust bridge doc and affected synthetic adapter/test path | `F2/F3 behavior tests; exact synthetic FFI boundary; CI result gate; API 26/35 and exact runtime artifacts; owner APK provenance and live-use boundary` | `Fallback` |

### Synthesis Statement

`The coordinator traced each changed entry point through its state update, test, and current integration call path. F2/F3 are verified closed; F4's current Android synthetic entry is fixture-bounded; T1's decision logic is behavior-tested. The inherited F1 authorization question remains open. Because no independent reviewer tool was available, this report is a coordinator review, not an independent approval.`

## Review Snapshot

- Recommendation: `Discuss`
- Completion: `Complete within reviewed scope`
- Why now: `The changed freshness and Usage flows are verified, but the existing Owner question about retaining a live-capable fixed-probe control remains unsettled; this review does not activate it.`
- Must-review now:
  1. `F1` `Owner decision for the live-capable fixed-probe route`
- Findings count: `Blocker 0 | Major 0 | Minor 0 | Question 1`
- Standalone test gaps: `Blocker 0 | Major 0 | Minor 0`
- Coverage confidence: `Medium`
- Biggest blind spot: `No live provider activation was performed; no independent subagent review was available.`

## Complete Findings Index

| ID | Severity | Surface | Review risk | Confidence | Origin | Verification | Issue key | Issue fingerprint | Expected basis |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `F1` | `Question` | Settings fixed-probe send action and Owner candidate | A manually saved credential and confirmed action can reach the provider, while live API-key/provider activation remains separately unauthorized. | `High` | `Coordinator (inherited)` | `Traced the UI/provider path and verified the built artifact was never installed or used; exact live authorization remains unavailable.` | `behavior; entry=Settings fixed-probe send action; contract=live provider dispatch unavailable until explicit Owner authorization; effect=confirmed user action can send provider request before standing authorization` | `ifp-sha256:3f178d89cc549cb9fb5578a73e8253e78c9b06e7f2167ef2d00f0c952d488ead` | `kind:owner-decision; strength:authoritative; evidence:docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md §6 and current Owner instruction` |

## Blocker

None.

## Major

None.

## Minor

None.

## Questions

### F1 Question - Live fixed-probe capability remains pending Owner decision

Approval impact: `The source retains a manual credential-save and explicit fixed-probe path that can contact Ollama; development authorization does not authorize real keys, live provider activation, or billing.`
Needed context: `A fresh explicit Owner decision on whether this live-capable developer control may remain available and under what use boundary. No decision is inferred from the candidate build or synthetic CI pass.`
Surface: `Settings fixed-probe flow, provider authorization/dispatch, and the owner candidate APK.`
Issue key: `behavior; entry=Settings fixed-probe send action; contract=live provider dispatch unavailable until explicit Owner authorization; effect=confirmed user action can send provider request before standing authorization`
Issue fingerprint: `ifp-sha256:3f178d89cc549cb9fb5578a73e8253e78c9b06e7f2167ef2d00f0c952d488ead`
Expected basis: `kind:owner-decision; strength:authoritative; evidence:docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md §6 and current Owner instruction`
Confidence: `High`
Origin: `Coordinator (inherited F1)`
Coordinator verification: `The synthetic fixed-probe CI method passed through Core to loopback only. The owner candidate provenance explicitly says owner_live_probe=NOT_RUN and provider_communication=NOT_RUN; it also says the APK has INTERNET permission, the network security config does not independently block HTTPS, and the owner candidate has no runtime firewall. No key was entered and no installation or external request occurred.`

Look here first:
- [Settings fixed-probe action](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L1424)
- [Provider fixed-probe policy](../../android/app/src/main/java/app/serea/android/CloudProviders.kt#L55)
- [Owner candidate provenance](https://github.com/Yrika819/Serea/actions/runs/47298650597)

Evidence:
- `The output artifact is a debug-signed development candidate with a verified source SHA/tree and exact test DEX method. The synthetic test used a disposable API 35/4KB emulator with IPv4/IPv6 egress rejection except loopback; that runtime firewall is not embedded in the candidate APK.`
- `No real API credentials, personal data, external provider request, billing, OAuth/Google, Gmail, production signing, distribution, or physical-device operation occurred.`

Settlement criterion:
- `Explicit Owner instruction authorizing the live-capable control under a bounded real-provider-use policy, or a code change that disables/removes live dispatch until such authorization. Any future live run still requires its own exact scope and authorization.`

Reviewer action:
`Ask Owner; do not activate or use the live path.`

## Test Gaps

None.

## Review Coverage Ledger

| Area ID | Area / path | Touched files or entry points | Owner | Depth | Status | Result | Evidence / next step |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `A1` | Settings model/price freshness | `CloudProbeSettingsState.kt`; `MainActivity.kt` Settings effect; catalog status display | `Coordinator` | `contract trace + deterministic test` | `Reviewed - no issue found` | `Freshness is re-evaluated while Settings remains visible and state changes at expiry.` | `catalogFreshnessRefreshesWhileSettingsStayOpenAcrossExpiry` passes at the exact UTC expiry boundary; click/dispatch gates still recompute.` |
| `A2` | Usage summary after fixed probe | `withUsageSnapshotRefresh`; `MainActivity.kt` fixed-probe call | `Coordinator` | `state-flow trace + unit test` | `Reviewed - no issue found` | `Current snapshot is published from a finally path after success and failure; aggregate daily/monthly and uncertain counts are asserted.` | `usageSnapshotRefreshesAfterProbeSuccessAndFailure` passes; Egress/Usage/Dispatch ordering is unchanged.` |
| `A3` | Android synthetic Chat/Memory boundary | `SyntheticMemoryOutboxWorker.kt`; `synthetic_memory_queue_completed_chat_text`; `queue_android_synthetic_text_fixture`; Core allowlist test | `Coordinator` | `feature/callsite trace + Rust integration test + CI runtime` | `Reviewed - no issue found` | `Android passes only fixture text; the development-only Rust FFI and Core adapter re-check the allowlist; arbitrary other content is rejected.` | `Feature-gated synthetic integration test passed; no personal Chat text or generic Core adapter call is connected through Android.` |
| `A4` | CI instrumentation result decision | `tests/test_cloud_core_ci_artifacts.py`; `tools/verify_android_instrumentation_result.py` | `Coordinator` | `decision-function tests + workflow trace` | `Reviewed - no issue found` | `The result gate accepts exactly one passing test and rejects zero/multiple, failure-marker, nonzero-exit, and duplicate-pass outputs.` | `Python unit tests passed 7/7; the same-source CI runtime and formal suites passed.` |
| `A5` | Cloud/Core APK identity, provenance, runtime isolation | Owner candidate artifact and verifier; CI Cloud/Core jobs | `Coordinator` | `artifact verified + runtime verified` | `Reviewed - no issue found` | `Candidate package/signer/method/source/tree were verified; Cloud and Chat Memory run only synthetic loopback tests; candidate remains non-production and uninstalled.` | `Run 47298650597 attempt 2 succeeded; exact Cloud probe 1/1, joined-Chat Memory 1/1, Formal API 26/35 114/114 each, Android Emulator Required Gate pass.` |
| `A6` | Live fixed-probe permission boundary | `MainActivity.kt`; `CloudProviders.kt`; owner candidate provenance | `Coordinator` | `authorization trace + artifact evidence` | `Finding F1` | `Candidate remains live-capable if a credential is supplied and user confirms; no real use was authorized or attempted.` | `Await explicit Owner instruction; no live provider call, key entry, installation, or external request.` |
| `A7` | Independent second review | `Review process/tool availability` | `Coordinator` | `tool discovery` | `Not covered` | `No general-purpose reviewer/subagent tool is exposed in this session; the report is coordinator-only.` | `Owner or an independent reviewer should review before any non-Draft promotion.` |

## Subagent Candidate Adjudication

| Candidate ID | Proposed by | Decision | Final ID | Coordinator evidence | Reason |
| --- | --- | --- | --- | --- | --- |
| `C1` | `Coordinator` | `accepted` | `F1` | `The fixed-probe action remains capable of provider dispatch; artifact policy confirms external HTTPS is not blocked in the APK.` | `The Owner boundary is authoritative and no live-use approval is present.` |
| `C2` | `Coordinator` | `dismissed` | `None` | `The Settings poller recomputes catalog status while visible and the expiry test proves the transition.` | `The stale display risk in F2 is closed without weakening the dispatch gate.` |
| `C3` | `Coordinator` | `dismissed` | `None` | `The probe call is wrapped by the snapshot-refresh helper and success/failure tests assert the aggregate counts.` | `The stale Usage display risk in F3 is closed.` |
| `C4` | `Coordinator` | `dismissed` | `None` | `Kotlin worker allowlist, Rust bridge/Core validation, and rejected-arbitrary-input test were traced.` | `F4 is resolved for the current synthetic Android path; no real Chat Memory call path was introduced.` |

## Evidence Appendix

### Diff Inventory

| File or area | Classification | Semantic review area considered |
| --- | --- | --- |
| `android/app/src/main/java/app/serea/android/CloudProbeSettingsState.kt` | `surface` | Catalog freshness polling and post-probe Usage snapshot refresh helper |
| `android/app/src/main/java/app/serea/android/MainActivity.kt` | `surface` | Settings lifecycle wiring and fixed-probe settlement/UI update |
| `android/app/src/test/java/app/serea/android/CloudProviderRegistryTest.kt` | `test-only` | Time-expiry and Usage aggregate regression coverage |
| `crates/serea-android-bridge/src/lib.rs` | `test-only/documentation` | Clarified allowlisted synthetic fixture FFI contract; no runtime behavior change |

### Verification Commands

- `cargo fmt --all -- --check` -> passed.
- Offline `serea-core` tests with feature `p7-memory-integration-dev` -> 19 passed, 0 failed.
- `python3 -m unittest tests.test_cloud_core_ci_artifacts -v` -> 7 passed.
- `JAVA_HOME=<Temurin 17> PATH=<Temurin 17>/bin:$PATH ~/.local/bin/android-common run ./android/gradlew -p android :app:testIsolatedUnitTest --no-daemon` -> passed; the two new tests were also rerun by exact filter after their final assertions.
- `git diff --check 391065e85f0e5f73becf0ea484f0a1400374baef..bf5af30aa97bffaba4aec1481beeb1cca089b4e1` -> passed.
- `gh run view 47298650597` -> attempt 2 completed successfully on source SHA `bf5af30aa97bffaba4aec1481beeb1cca089b4e1`; `gh pr checks 279` -> 46 checks passed.
- API 26 and API 35 Formal evidence -> 114/114 tests each, 0 failures/errors/skips, required/additional thresholds unchanged; emulator storage, isolation, reacceptance bundle, and required gate passed.
- Cloud/Core exact runtime evidence -> fixed probe 1/1 PASS and joined Chat Memory 1/1 PASS on API 35/4KB, both synthetic and loopback; native Memory process-death/retry evidence PASS.
- `tools/verify_cloud_core_probe_apks.py` via `android-common run` -> owner candidate SHA `e1e48cbbc40dc6e65bc068b516b9adda4b59a30245316012cdf9364a21f7823c`, test APK SHA `9f9138b06fc30b5cd4eb54833cbbbc8dabdc1db4071dfc5f3a0e5002624bda4c`, matching signer, source/tree, package IDs, and exact DEX method verified; `owner_live_probe=NOT_RUN`.
- `apksigner verify --print-certs` and `aapt dump badging` on the standard reacceptance APK -> SHA matched provenance; package `app.serea.android.demo`, version `0.1.0-demo`, Android Debug signer. No APK was installed.

### Supporting Code Links

| ID | Role | Link | Why it matters |
| --- | --- | --- | --- |
| `F1` | `entry` | [fixed-probe action](../../android/app/src/main/java/app/serea/android/MainActivity.kt#L1424) | `Shows the remaining live-capable action and local success/failure handling.` |
| `F1` | `risk` | [provider policy](../../android/app/src/main/java/app/serea/android/CloudProviders.kt#L55) | `Determines which external fixed-probe dispatch is available.` |
| `F1` | `artifact` | [verified CI run](https://github.com/Yrika819/Serea/actions/runs/47298650597) | `Binds the candidate and runtime result to source SHA bf5af30; provider communication remained NOT_RUN.` |

### Dismissed Coordinator Candidates

| Candidate | Decision | Evidence |
| --- | --- | --- |
| `Settings freshness can remain stale past expiry` | `Dismissed as F2; fixed and tested` | `Settings-visible poller plus deterministic exact-expiry test.` |
| `Usage aggregate remains stale after fixed probe` | `Dismissed as F3; fixed and tested` | `Finally-based snapshot refresh plus success/failure daily/monthly assertions.` |
| `Arbitrary Chat text reaches the synthetic Android fixture` | `Dismissed for the current Android path; resolved by allowlist boundary` | `Kotlin and Rust checks plus rejection test; generic real-Chat integration remains absent.` |

### Blind Spots

| Area ID | Blind spot | Decision risk | What would resolve it |
| --- | --- | --- | --- |
| `A6` | `No real provider credential or external request was exercised.` | `The review cannot infer live-use safety or Owner permission from loopback CI.` | `Fresh explicit Owner instruction and separately scoped, bounded live-provider plan; until then keep the live path unused.` |
| `A7` | `No independent reviewer agent was available in this harness.` | `This is not an independent second review or GitHub APPROVED review.` | `Owner/reviewer may perform an independent review before any non-Draft promotion.` |

## Prior Resolution Reconciliation

| Issue key | Issue fingerprint | Parent item/verdict | Relevant change or new evidence | Decision |
| --- | --- | --- | --- | --- |
| `behavior; entry=Settings fixed-probe send action; contract=live provider dispatch unavailable until explicit Owner authorization; effect=confirmed user action can send provider request before standing authorization` | `ifp-sha256:3f178d89cc549cb9fb5578a73e8253e78c9b06e7f2167ef2d00f0c952d488ead` | `F1 open Owner question` | `kind:evidence; ref:owner candidate provenance and current Owner decision; change: no credential, live request, or firewall was added; question remains unsettled` | `kept open as F1` |
| `behavior; entry=Cloud probe Settings freshness label; contract=show current model and price verification validity while screen remains open; effect=expired evidence stays labeled valid until recomposition` | `ifp-sha256:7f32e60e6b4574cd058e82003bb16233bb9af7137bedd370390077951c8b0b6c` | `F2 fixed` | `kind:code; ref:CloudProbeSettingsState.kt#L10 and MainActivity.kt#L1056; change: status now refreshes while Settings is visible and expiry behavior is deterministic-tested` | `kept closed` |
| `behavior; entry=Cloud probe Settings Usage summary; contract=refresh aggregate Usage after completing a probe; effect=daily and monthly counters omit the just-settled request until Settings refresh` | `ifp-sha256:eec4fdafa2e19380d6faa3ae86fe7f6a405eee78f9b878223297f2d378c7425f` | `F3 fixed` | `kind:code; ref:CloudProbeSettingsState.kt#L23 and MainActivity.kt#L1424; change: settlement now refreshes and publishes the current snapshot on success or failure` | `kept closed` |
| `behavior; entry=development Memory adapter completed Chat input; contract=synthetic-only fixture inputs cannot accept personal Chat text; effect=debug adapter can persist caller-provided non-synthetic text in fixture database` | `ifp-sha256:31adc37273811f4c8e78d4a489055d30316a17188166db7e9ccefff930834040` | `F4 resolved for current synthetic Android path` | `kind:code; ref:Rust bridge FFI line 266 and Core synthetic fixture adapter line 332; change: Android synthetic path uses a two-layer allowlist and arbitrary input is rejected by the Core test` | `kept closed for current path; future real Chat integration remains out of scope` |
| `test-gap; entry=CI Cloud/Core instrumentation-result decision; contract=regression test rejects failed or zero-test output and accepts exactly one passing selected method; gap=test checks marker strings but does not execute decision logic against representative status and output combinations` | `ifp-sha256:56c14f2e69c0acc52e95663c63c217dbca4206b713d50405264649fa78465cd5` | `T1 fixed` | `kind:test; ref:tests/test_cloud_core_ci_artifacts.py#L33; change: test now invokes accepts_exactly_one_pass with pass, zero/multiple, failure-marker, nonzero-exit, and duplicate-pass cases` | `kept closed` |

## Receiving Handoff

- Handoff status: `Terminal post-review - return to user/owner`
- Automatic receiving permitted: `No`
- Source report ID: `cr-20261204-c09cfixg1`
- Scope fingerprint to recheck: `sha256:85e30049b728a86099690f254167010e125ee70c91b1b63d6964d2f88be7e77f`
- Actionable finding IDs: `None`
- Deferred finding IDs: `None`
- Actionable test-gap IDs: `None`
- Deferred test-gap IDs: `None`
- Open question IDs: `F1`
- Open coverage area IDs: `A7`
- Highest-risk verification to repeat: `Do not use the owner candidate for a live provider request. Any live activation requires fresh explicit Owner authorization and a separate bounded verification plan.`
- Suggested implementation boundaries: `None unless the Owner chooses to remove/disable the live-capable route.`
- Re-review note: `Treat every finding as a claim to verify. Challenges require a counterclaim, argument, evidence, limits, and settlement criterion.`
- Chain rule: `Generation 1 is terminal. Do not automatically invoke receiving-code-review; return remaining findings to the user or product owner.`

## Report Self-Check

- `yes` Actual assessment mode and rationale are recorded; subagent tool discovery returned no available agent.
- `yes` Every changed review-relevant or unknown-impact area appears in the Review Coverage Ledger.
- `yes` Every final finding appears once in the index and once as a matching card.
- `yes` Every Finding F# area references an existing finding.
- `yes` No standalone test gaps remain in the reviewed scope.
- `yes` F1 has its inherited semantic issue key, fingerprint, and authoritative Owner basis; it remains an explicit Question.
- `yes` Generation, trigger, parent resolution, scope mode, and receiving handoff satisfy the bounded chain contract.
- `yes` Generation 1 reconciles all parent items and does not reopen a closed fingerprint.
- `yes` All non-Question findings and test gaps are closed; F1 and A7 are listed as open.
- `yes` No subagent candidates were available; coordinator candidate dispositions are recorded.
- `yes` No area is marked Not covered without a reason and next step.
- `yes` Recommendation `Discuss` follows the inherited Owner question.
- `yes` The canonical report validator passed with the frozen parent report and resolution.
- `yes` The reviewed source range is frozen at bf5; only separate Markdown report artifacts are added after review.
- `yes` The reviewed implementation scope was not mutated during the review.
