# Code Review Report

## Contents

1. [Report Contract](#report-contract)
2. [Scope](#scope)
3. [Review Orchestration](#review-orchestration)
4. [Review Snapshot](#review-snapshot)
5. [Complete Findings Index](#complete-findings-index)
6. [Blocker](#blocker)
7. [Major](#major)
8. [Minor](#minor)
9. [Questions](#questions)
10. [Test Gaps](#test-gaps)
11. [Review Coverage Ledger](#review-coverage-ledger)
12. [Subagent Candidate Adjudication](#subagent-candidate-adjudication)
13. [Evidence Appendix](#evidence-appendix)
14. [Prior Resolution Reconciliation](#prior-resolution-reconciliation)
15. [Receiving Handoff](#receiving-handoff)
16. [Report Self-Check](#report-self-check)

## Report Contract

- Report type: `code-review`
- Report ID: `cr-20261212-p284g1e2e02abd`
- Review chain ID: `rc-20261211-p2847f3d`
- Review generation: `1`
- Review trigger: `post-implementation`
- Parent review report ID: `cr-20261211-p2847f3d`
- Parent review report path: `docs/reviews/2026-12-11-code-review-report-cr-20261211-p2847f3d.md`
- Parent resolution ID: `rr-20261211-p2847f3d`
- Parent resolution path: `docs/reviews/2026-12-11-receiving-code-review-resolution-rr-20261211-p2847f3d.md`
- Generated at: `2026-12-12T06:21:32Z`
- Report path: `docs/reviews/2026-12-12-code-review-report-cr-20261212-p284g1e2e02abd.md`
- Source skill: `code-review`
- Status: `Review complete`
- Git mutation during review: `None`
- Scope fingerprint: `sha256:153405e8b16933d529a95ce6e5a82853a4d280ca7583352f04721f0759ec3a26`

## Scope

- Review date: `2026-12-12`
- Scope kind: `commit range`
- Scope description: Generation-1 acceptance review of the implementation delta after the Generation-0 target, including the resolved F1/F2 execution chains and later Android/Core/CI/CLI changes through PR #284 source HEAD `e73813bb13e2383d9b77dced19f06ab3044b40f7`.
- Scope mode: `implementation delta plus affected execution chains`
- Baseline: Generation-0 target `0a48ab9fe899caf0509e74b98de3f870a0524d00`
- Target: `integration/phase-p-foundation-quality-commit-20261211` at `e73813bb13e2383d9b77dced19f06ab3044b40f7`
- Changed paths: `26`
- Diff size: `1231 insertions, 366 deletions`
- Completion: `Complete within reviewed scope`
- Requirements consulted: PR #284 description and current check status; the user’s Phase-P acceptance requirements; `docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md`; `docs/decisions/ADR-0043-p7-gate-b-limited-v1-and-gate-c-authorization.md`; `docs/architecture/02-trust-boundaries.md`; `docs/protocols/02-task-protocol.md`; Generation-0 report and the received resolution.
- Prior resolution consulted: `rr-20261211-p2847f3d` at `docs/reviews/2026-12-11-receiving-code-review-resolution-rr-20261211-p2847f3d.md`, sourced from PR comment 7635890865.
- Assumptions: The reviewed Android campaigns use synthetic namespaces and fixtures; no real Firebase/Google/AI credentials, personal data, billing, signed release, or physical device was used. The only npm registry access was public package metadata/audit/package retrieval.
- Excluded as unrelated: Physical-device/production distribution, real OAuth or provider access, main-branch changes, and the broader unreleased S1-01B program beyond the explicit follow-up gaps below.

## Review Orchestration

- Assessment subagent: `Subagent unavailable - coordinator fallback`
- Orchestration decision: `Single reviewer`
- Decision confidence: `high`
- Decision rationale: The diff spans Android alarm persistence/UI, synthetic Native/Core probes, CI isolation, and one locked CLI dependency tree. These are separable risk dimensions, but this environment exposes no subagent/reviewer primitive; the coordinator inspected each surface and cross-checked exact-SHA CI evidence.
- Coordinator override: `None`
- Context or tool limits: No external independent reviewer was available. No local Android SDK/AVD build was run; Android execution evidence is the disposable GitHub Actions campaign. A tar-8 compatibility experiment was isolated and is not evidence of upstream Firebase support.

### Risk Dimensions

- Encrypted task-reminder index round-trip, OS scheduling/delivery, permission denial, and actionable UI warning.
- Android Activity/window/IME behavior and instrumentation isolation.
- Embedded Core lifecycle, adapter ordering/cancellation, process-death recovery, SQLite/outbox behavior, 4 KB/16 KB page sizes, and memory pressure.
- Loopback-only Cloud/Core dispatch, APK/test identity, campaign preflight, and CI provenance.
- Firebase CLI Node/runtime/lockfile compatibility and npm audit exposure before any later credentialed distribution.
- S1-01B remaining runtime dependencies and distinguishing demonstrated behavior from narrower synthetic probes.

### Reviewer Assignments

| Reviewer | Angle | Owned surfaces | Mandatory cross-checks | Status |
| --- | --- | --- | --- | --- |
| `R1` | Correctness, persistence, Android runtime, security/privacy, integration, tests, and CI operations | All 26 changed paths and affected caller/callee chains | Parent dispositions, exact method filters, package/signature/provenance gates, runtime results, full npm audit, and retained owner boundaries | `Complete` |

### Synthesis Statement

The coordinator completed a separate read-only Generation-1 pass, independently rechecked every accepted candidate against code and exact-SHA evidence, and kept both parent findings closed. No third-party or separate-agent review occurred; the report does not claim GitHub `APPROVED` or an independent human reviewer. Remaining uncertainties are explicit: scoped use of the audited Firebase CLI dependency tree, a real background alarm-denial combination, native-internal cancellation, and true power-loss/WAL durability.

## Review Snapshot

- Recommendation: `Discuss`
- Completion: `Complete within reviewed scope`
- Why now: The final implementation and Android gates pass on one exact source SHA, but the locked Firebase CLI tree still reports one high-severity npm finding whose acceptable credentialed-use scope is not established.
- Must-review now: F1 and T1.
  1. `F1` Remaining `tar` high-severity audit finding in the upstream-supported Firebase CLI tree.
  2. `T1` Actual background alarm delivery with permission denial is not covered as one OS integration path.
  3. `T2/T3` Full native-internal cancellation and power-loss/WAL guarantees remain outside the bounded passing probes.
- Findings count: `Blocker 0 | Major 0 | Minor 0 | Question 1`
- Standalone test gaps: `Blocker 0 | Major 0 | Minor 3`
- Coverage confidence: `medium`
- Biggest blind spot: Exact vulnerable-API reachability in all Firebase CLI command-loading paths and the remaining S1-01B durability/cancellation guarantees.

## Complete Findings Index

| ID | Severity | Surface | Review risk | Confidence | Origin | Verification | Issue key | Issue fingerprint | Expected basis |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `F1` | `Question` | Firebase App Distribution CLI dependency bootstrap | A high npm advisory remains in the pinned supported tree; whether that residual is acceptable before any credentialed distribution is not established. | `medium` | `Coordinator` | Full npm audit, upstream range/version query, isolated CLI source trace, and Node 22 contract CI | `behavior; entry=Firebase App Distribution dependency bootstrap; contract=the Owner explicitly dispositions any remaining high-severity transitive advisory before enabling credentialed distribution; effect=credentialed release use remains undecided` | `ifp-sha256:0113e2cff6988d53606eadd422ab79a849841bcc569466a4367af16156639fe5` | `kind:owner-decision; strength:authoritative; evidence:user P7/P8 direction to keep Firebase’s declared tar major, audit the entire CLI tree, and report unresolved risks; credentialed-use risk acceptance is not stated` |

## Blocker

None.

## Major

None.

## Minor

None.

## Questions

### F1 Question - Firebase CLI transitive high advisory remains

Approval impact: The repository cannot claim the full pinned Firebase CLI dependency tree is free of high-severity npm advisories, and the Owner has not decided whether the scoped App Distribution invocation may later use credentials while this remains open.

Needed context: Whether the known high `tar` advisory is acceptable for the narrowly used `firebase appdistribution:distribute` command after the remaining CLI call path is reviewed, or whether credentialed distribution must wait for an upstream Firebase Tools dependency-range update and retest.

Surface: `tools/firebase-distribution/package.json`, its lockfile, and the separate manual Firebase distribution workflow.

Issue key: `behavior; entry=Firebase App Distribution dependency bootstrap; contract=the Owner explicitly dispositions any remaining high-severity transitive advisory before enabling credentialed distribution; effect=credentialed release use remains undecided`

Issue fingerprint: `ifp-sha256:0113e2cff6988d53606eadd422ab79a849841bcc569466a4367af16156639fe5`

Expected basis: `kind:owner-decision; strength:authoritative; evidence:user P7/P8 direction to keep Firebase’s declared tar major, audit the entire CLI tree, and report unresolved risks; credentialed-use risk acceptance is not stated`

Confidence: `medium`

Origin: `Coordinator`

Coordinator verification: npm reports 1 high and 14 moderate findings with locked `tar@7.5.24`; Firebase Tools 15.39.0 declares `tar: ^7.5.21`, and 7.5.24 is the latest registry version in that major. A dry-run audit fix made no lock changes. The direct App Distribution source path streams the local binary and contains no direct `tar` call, so exploitability through that exact command is not established; other CLI command paths were not exhaustively proven unreachable.

Look here first:
- [`tools/firebase-distribution/package-lock.json`](https://github.com/Yrika819/Serea/blob/e73813bb13e2383d9b77dced19f06ab3044b40f7/tools/firebase-distribution/package-lock.json#L3283)

Evidence:
- `firebase-tools` is pinned to 15.39.0; the lock records its declared `tar` range as `^7.5.21` and pins `node_modules/tar` to 7.5.24.
- Full `npm audit --package-lock-only --json` on that lock: `0 critical, 1 high, 14 moderate, 0 low` (15 affected package records). The high package is `tar`, with 22 advisories; the moderate package records are `@google-cloud/pubsub`, `@opentelemetry/core`, `archiver`, `archiver-utils`, `exegesis`, `firebase-tools`, `gaxios`, `gcp-metadata`, `glob`, `google-gax`, `minimatch`, `rimraf`, `uuid`, and `zip-stream`.
- Registry metadata reports `firebase-tools@15.39.0` as latest and `tar@7.5.24` as latest in major 7. The advisories mark `tar <=8.0.1` affected. The npm dry-run offered no lock changes; proposed Firebase Tools 14.23.0 fixes are major downgrades and were not applied.
- A temporary `tar@8.0.2` override removed the high audit count in an isolated experiment, but violates Firebase Tools’ declared `^7.5.21` range and was deliberately not committed. A narrow archive-path experiment is not proof of full CLI compatibility.
- The exact-source Node 22 contract workflow passed locked `npm ci --ignore-scripts`, CLI version/help checks, Firebase App Distribution flag checks, and mocked distribution contracts. No Firebase credentials, OIDC, API calls, or real distribution were used.
- Static inspection of the packed 15.39.0 App Distribution implementation found the release binary is streamed for upload; the command path inspected did not call `tar`. This reduces but does not eliminate the broader CLI-tree concern.

Settlement criterion:
- Keep the explicit upstream-supported `tar@7` range. Close only after either (a) Firebase Tools ships a compatible fixed dependency and the locked Node 22 contract/audit passes, or (b) the Owner records a bounded risk decision supported by a complete enough command-path review. Do not add a major-version override from this review.

Reviewer action: `ask owner`

## Test Gaps

| ID | Severity | Surface | Missing coverage | Risk | Origin | Evidence | Issue key | Issue fingerprint | Expected basis |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `T1` | `Minor` | Android task deadline alarm | No single Android runtime case backgrounds/restarts the app, rejects notification permission after scheduling, allows the OS delivery attempt, then verifies the retained actionable warning on foreground return. The new OS test covers granted notification delivery; UI tests cover a disabled channel/permission state separately. | The combined receiver-to-UI denial/recovery path could regress despite each narrower layer passing. No product failure was reproduced. | `Coordinator` | `TaskDeadlineReminderOsIntegrationTest#inexactAlarmReachesTheOsReceiverAndPostsSyntheticNotification` passes with permission granted; `TaskScreenTest` covers the denied-channel warning; parent resolution records the remaining background-denial blind spot. | `test-gap; entry=Android deadline reminder background delivery; contract=denied OS notification delivery is still represented by an actionable warning after foreground return; gap=no Android runtime test backgrounds the app, rejects notification permission, and verifies the persisted warning after the OS delivery attempt` | `ifp-sha256:e8ec958699d1989b3f9012314fc7bc2dc041d13ec0e315cea855f4f826fc7445` | `kind:requirement; strength:authoritative; evidence:PR #284 task-reminder acceptance requires OS scheduling/delivery and a visible permission-denial warning; parent resolution explicitly retained the combined background-denial blind spot` |
| `T2` | `Minor` | Embedded Core cancellation | No test proves cancellation inside an in-flight native operation; the race test explicitly gates outside UniFFI and tests adapter future/close ordering. | Native work could continue after caller cancellation even though adapter ordering and stale completion handling pass. No Core integration blocker was demonstrated by the bounded C09 tests. | `Coordinator` | `EmbeddedCoreNativeRaceTest.kt` states the tests do not claim overlap inside native code; exact cancellation-lifecycle CI passed on API 35/16 KB. | `test-gap; entry=Embedded Core native cancellation; contract=cancelling an in-flight Core operation prevents or reconciles native work and stale completion; gap=no test proves cancellation inside the actual native operation rather than adapter-level future and gate ordering` | `ifp-sha256:10e8cea00ea557575f1d0b3c09e0964c344ed3838245e31edc9f20d23ec1fea7` | `kind:owner-decision; strength:authoritative; evidence:Owner 2026-11-28 operating model retains real native in-flight cancellation as an S1-01B follow-up; current synthetic race contract explicitly excludes internal native overlap` |
| `T3` | `Minor` | SQLite WAL/outbox durability | No fault-injection test simulates abrupt device power loss at WAL commit/fsync boundaries; current evidence covers synthetic app/native process death and transactional rollback paths, not power removal. | A durability defect specific to power-loss timing could escape process-death and normal transaction tests. No loss or corruption was observed in the current suite. | `Coordinator` | API 35/4 KB and 16 KB process-death/outbox runtime jobs pass; `SyntheticFormalMemoryRuntimeNativeIntegrationTest` exercises Room/outbox state without a power-loss injector; Owner status still distinguishes WAL/power-loss guarantees from bounded C09 completion. | `test-gap; entry=SQLite WAL durability under power loss; contract=commit and outbox state remain transactionally recoverable after abrupt device power loss at WAL commit boundaries; gap=current process-kill and synthetic rollback probes do not simulate power loss or verify each WAL durability boundary` | `ifp-sha256:1b5162f2b085efb9a8371481c30ee2908f31143b2c228f713d73e04596adfa1e` | `kind:owner-decision; strength:authoritative; evidence:Owner 2026-11-28 operating model keeps S1-01B process-death/WAL assurance partial; PR #284 requests truthful separation of process-kill coverage from deeper durability proof` |

## Review Coverage Ledger

| Area ID | Area / path | Touched files or entry points | Owner | Depth | Status | Result | Evidence / next step |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `A1` | Encrypted task-reminder index persistence | `AndroidTaskDeadlineReminders.kt`; `TaskDeadlineReminderPersistenceTest.kt` | `R1` | `contract trace + runtime verified` | `Reviewed - no issue found` | Two pending plans round-trip through the encrypted index; plaintext task IDs remain excluded. Parent F1 remains closed. | API 26/35 formal suites and exact-source Android checks pass; parent resolution and regression test reviewed. |
| `A2` | Notification permission/channel state and task warning | `TaskScreen.kt`; `TaskScreenTest.kt` | `R1` | `caller/callee + runtime verified` | `Reviewed - no issue found` | A disabled notification path retains an actionable warning for incomplete timed tasks; parent F2 remains closed. | API 26/35 formal suites pass; separate OS granted-delivery gap is T1, not a reopening of F2. |
| `A3` | Android AlarmManager delivery | `TaskDeadlineReminderOsIntegrationTest.kt`; exact CI method filter in `android.yml` | `R1` | `contract trace + runtime verified` | `Reviewed - no issue found` | Exact inexact-alarm method posts a synthetic notification through the OS receiver. T1 records only the untested combined background/denial case. | API 35/4 KB exact job `task-reminder-os-delivery` passes 1/1. |
| `A4` | Chat/task UI, IME, and isolated runner | `ChatScreenTest.kt`; `TaskScreenTest.kt`; `SereaIsolatedAndroidJUnitRunner.kt`; `test_s1b_runner_early_checks.py` | `R1` | `diff + contract + runtime verified` | `Reviewed - no issue found` | The app/test namespace and exact-method fences remain strict; UI state/IME scenarios pass. The in-file historical 105-test comment is unchanged baseline text; the actual current Formal JUnit suites are 141 and no count behavior was altered in this delta. | API 26 and API 35 each report 141 tests, 0 failures, 0 errors, 0 skipped; focused UI stages also pass. |
| `A5` | Embedded Core lifecycle, latency, and adapter races | `EmbeddedCoreAdapterTest.kt`; `EmbeddedCoreNativeRaceTest.kt`; lifecycle matrix in `android.yml` | `R1` | `native boundary + runtime verified` | `Reviewed - no issue found` | Core initialize/status/close/reopen succeeds on 4 KB and 16 KB; repeat latency samples are captured. T2 records the explicit limit on native-internal cancellation. | Exact API 35 lifecycle/cancellation jobs pass; 16 KB emulator memory preflight passed at 6 GiB. |
| `A6` | Synthetic Native memory/process-death and SQLite/outbox runtime | `SyntheticNativeProcessDeathHarness.kt`; `SyntheticMemoryManagementNativeIntegrationTest.kt`; `SyntheticFormalMemoryRuntimeNativeIntegrationTest.kt`; runner scripts | `R1` | `state/data-flow + runtime verified` | `Reviewed - no issue found` | Isolated synthetic process-death, management, and outbox probes pass; no real data is used. T3 identifies the remaining power-loss/WAL-specific coverage gap. | Exact API 35 4 KB/16 KB process-death, memory-management, and outbox jobs pass; no power-loss injector is present. |
| `A7` | Cloud/Core loopback and APK verification | `run_android_cloud_core_probe_ci.sh`; `verify_cloud_core_probe_apks.py`; `test_cloud_core_ci_artifacts.py`; method allowlist | `R1` | `security boundary + runtime verified` | `Reviewed - no issue found` | Exact one-method tests run from provenance-verified APKs with IPv4/IPv6 non-loopback egress rejected; test package is isolated. | Exact-source 4 KB and 16 KB loopback/fixed-cloud probes pass. |
| `A8` | CI runtime/memory/campaign configuration | `.github/workflows/android.yml`; `run_android_synthetic_native_process_death.sh`; `test_synthetic_native_process_death_wiring.py` | `R1` | `workflow + host/runtime verified` | `Reviewed - no issue found` | 16 KB lifecycle uses the explicit 6144 MiB emulator setting; memory preflight is fail-closed before APK installation; method and campaign guards remain in force. | Exact-source Android run and early-check unit tests pass; prior 4 GiB system-server loss is retained as historical HOST_INFRA evidence. |
| `A9` | Firebase CLI/runtime/dependency lock | `.github/workflows/android-personal-beta-contract-tests.yml`; `package.json`; `package-lock.json`; `android_firebase_distribution_tests.py` | `R1` | `dependency + contract trace` | `Finding F1` | Node 22, Firebase Tools 15.39.0, and latest in-range tar 7.5.24 are pinned/tested, but npm still reports one high and fourteen moderate package findings. | Exact Node 22 contract passes; owner disposition or upstream fixed range is needed before any credentialed-use claim. |
| `A10` | Task Engine boundary proposal | `docs/architecture/android-tasks-task-engine-boundary-proposal.md` | `R1` | `design/contract trace` | `Reviewed - no issue found` | Proposal separates durable AssistantTask protocol from OS reminder scheduling; no schema/API migration or product-code claim was introduced. | Current protocol states and owner architecture reviewed; documentation validator passes. |
| `A11` | Generation-0 review artifact carried in the delta | `docs/reviews/2026-12-11-code-review-report-cr-20261211-p2847f3d.md` | `R1` | `diff-only` | `Not review-relevant` | Existing report is a parent-chain input, not product behavior. | Reconciled separately below; no edits to the parent report. |

## Subagent Candidate Adjudication

No subagent primitive was available; `R1` is the coordinating reviewer. Candidate IDs below are coordinator review hypotheses, not independent-agent findings.

| Candidate ID | Proposed by | Decision | Final ID | Coordinator evidence | Reason |
| --- | --- | --- | --- | --- | --- |
| `R1-C1` | `R1` | `accepted` | `F1` | Current lock audit is 1 high/14 moderate; Firebase Tools declares `tar ^7.5.21`; only the direct App Distribution stream path was statically checked. | The full CLI tree is not clean, but exploit reachability for the narrowly invoked command is not established; this is an Owner risk question, not a proven vulnerability in the PR code. |
| `R1-C2` | `R1` | `accepted` | `T1` | Granted-permission real alarm test and separate denied-channel UI test pass; neither combines background/denial/foreground recovery. | This is a distinct integration coverage gap; the parent F2 behavior finding stays resolved. |
| `R1-C3` | `R1` | `accepted` | `T2` | `EmbeddedCoreNativeRaceTest.kt` explicitly says its gates are outside UniFFI. | The test proves adapter ordering, not internal interruption of native work. |
| `R1-C4` | `R1` | `accepted` | `T3` | Current process-death/outbox runtime tests pass, but no abrupt power-loss/WAL-boundary injector exists. | Process termination is not equivalent to device power loss; keep this S1-01B assurance partial. |
| `R1-C5` | `R1` | `dismissed` | `None` | Old 4 GiB artifact shows system_server/Zygote death; exact 6 GiB/16 KB lifecycle rerun passes with 5,001,192 KiB available before install. | Evidence supports a host-memory failure classification for the old run; no current test failure remains. |
| `R1-C6` | `R1` | `dismissed` | `None` | Current API 26/35 Formal JUnit artifacts show 141 tests each with zero failures/errors/skips. | The runner's 105-test wording is unchanged historical baseline text, not a changed count or behavior in this Generation-1 delta; current artifact counts are recorded rather than rewriting unrelated history. |
| `R1-C7` | `R1` | `dismissed` | `None` | Focused IME/window tests plus both Formal suites pass; real Compose input and state assertions remain. | The Android 15 window-ownership adjustment did not bypass the downstream composer/message assertions. |
| `R1-C8` | `R1` | `dismissed` | `None` | Exact probe verifier checks method names and APK provenance; runner preflight tests pass. | No class-wide or unverified test filter was introduced. |

## Evidence Appendix

### Diff Inventory

| File or area | Classification | Semantic review area considered |
| --- | --- | --- |
| `.github/workflows/android-personal-beta-contract-tests.yml` | `config` | Node 22 no-credential Firebase contract |
| `.github/workflows/android.yml` | `config` | Formal API 26/35, exact synthetic methods, 4 KB/16 KB image and 6 GiB lifecycle runner |
| `android/app/src/androidTest/java/app/serea/android/ChatScreenTest.kt` | `test-only` | Chat navigation, IME, window focus, history assertions |
| `android/app/src/androidTest/java/app/serea/android/SereaIsolatedAndroidJUnitRunner.kt` | `test-only` | Early platform, campaign, package, and exact-method fences |
| `android/app/src/androidTest/java/app/serea/android/tasks/TaskDeadlineReminderPersistenceTest.kt` | `test-only` | Encrypted multi-plan round-trip and privacy |
| `android/app/src/androidTest/java/app/serea/android/tasks/TaskScreenTest.kt` | `test-only` | Denied-channel warning and editor/scroll behavior |
| `android/app/src/embeddedCoreAndroidTest/java/app/serea/android/core/EmbeddedCoreAdapterTest.kt` | `test-only` | Native Core lifecycle and reproducible latency samples |
| `android/app/src/embeddedCoreAndroidTest/java/app/serea/android/core/EmbeddedCoreNativeRaceTest.kt` | `test-only` | Adapter ordering and explicitly bounded cancellation semantics |
| `android/app/src/embeddedCoreAndroidTest/java/app/serea/android/tasks/TaskDeadlineReminderOsIntegrationTest.kt` | `test-only` | Real AlarmManager receiver/notification path |
| `android/app/src/main/java/app/serea/android/tasks/AndroidTaskDeadlineReminders.kt` | `surface` | Encrypted reminder index and OS plan reconciliation |
| `android/app/src/main/java/app/serea/android/tasks/TaskDeadlineReminderPlanner.kt` | `surface` | Timed/all-day deadline planning |
| `android/app/src/main/java/app/serea/android/tasks/TaskScreen.kt` | `surface` | Permission state, actionable warning, refresh path |
| `android/app/src/syntheticMemoryIntegrationDev/java/app/serea/android/SyntheticNativeProcessDeathHarness.kt` | `test-only` | Actual isolated app-process death and synthetic recovery |
| `android/app/src/syntheticMemoryIntegrationDevAndroidTest/java/app/serea/android/SyntheticMemoryManagementNativeIntegrationTest.kt` | `test-only` | Synthetic Native memory management on isolated DB |
| `docs/architecture/android-tasks-task-engine-boundary-proposal.md` | `docs-only` | Durable task-engine vs OS reminder boundary |
| `docs/reviews/2026-12-11-code-review-report-cr-20261211-p2847f3d.md` | `docs-only` | Parent review record; reconciled above |
| `tests/android_firebase_distribution_tests.py` | `test-only` | Node/runtime/dependency/contract lock assertions |
| `tests/test_cloud_core_ci_artifacts.py` | `test-only` | Exact test and APK artifact verifier behavior |
| `tools/firebase-distribution/package.json` | `dependency` | Firebase CLI release pin |
| `tools/firebase-distribution/package-lock.json` | `dependency` | Full locked dependency tree and tar patch |
| `tools/run_android_cloud_core_probe_ci.sh` | `config` | Preflight, provenance, page size, isolated install, exact method, egress rules |
| `tools/run_android_synthetic_native_process_death.sh` | `config` | Synthetic process-death phases and evidence preservation |
| `tools/tests/test_s1b_runner_early_checks.py` | `test-only` | Runner pre-Application and exact-filter guards |
| `tools/tests/test_synthetic_native_process_death_wiring.py` | `test-only` | CI matrix/memory/probe wiring assertions |
| `tools/verify_cloud_core_probe_apks.py` | `config` | Package/signature/manifest/Dex method and provenance verification |
| `tools/android-instrumentation-additional-tests.txt` | `config` | Exact allowed synthetic method list |

### Verification Commands

- `gh pr checks 284 --json name,state` -> `58 SUCCESS, 0 FAILURE, 0 PENDING` on source HEAD `e73813bb13e2383d9b77dced19f06ab3044b40f7`.
- `gh run view 48935661262` -> Android workflow completed `success`; all 29 Android jobs passed, including Formal API 26/35, Storage and Emulator, Required Emulator Gate, task reminder OS delivery, exact 4 KB/16 KB Core/Memory/loopback/process-death jobs.
- `gh run view 48935661261` -> Full CI `success`; Linux fast checks, Linux stable full validation, MSRV, macOS x86_64/arm64, and P7 synthetic validation passed.
- `gh run view 48935661252` -> Node 22 Firebase contract `success`; `npm ci --ignore-scripts` and CLI help/flag contracts passed without credentials.
- `gh run view 48935661257`, `48935661260`, `48935661304`, `48935661325`, `48935661341` -> Native platform, RustSec, cross-architecture SQLite, Fast CI, and Git-hook checks all `success` on the same source SHA.
- API 26 and API 35 formal JUnit XML -> each `tests=141, failures=0, errors=0, skipped=0`; separate focused-stage suites also passed.
- `embedded-core-lifecycle-16k` evidence -> page size `16384`, exact `syntheticLifecycle`, emulator `MemTotal=6072632 KiB`, `MemAvailable=5001192 KiB`, minimum `786432 KiB`, preflight `PASS`, runtime exit code 0.
- API 35 Core lifecycle metric logs (CI run 48935661262): 4 KB first open `2181 ms`; reopen samples `240, 504, 175 ms`, median `240 ms`, range `329 ms`. 16 KB first open `1740 ms`; reopen samples `973, 506, 574 ms`, median `574 ms`, range `467 ms`. These are synthetic emulator Core-adapter measurements (one first-open sample and three reopens per page size), not app cold-start targets or performance guarantees.
- `python3 -B -m unittest tests.android_firebase_distribution_tests` -> pass; `python3 -B -m unittest tools.tests.test_synthetic_native_process_death_wiring tests.android_firebase_distribution_tests` -> pass with one platform-only skip.
- `python3 -B tools/validate_docs.py docs` -> 295 Markdown files scanned; identifiers, JSON, placeholders, and cross-references valid.
- `git diff --check` -> pass before report artifact creation.
- `npm audit --package-lock-only --json` -> `0 critical, 1 high, 14 moderate, 0 low`; exact package list and bounds are recorded in F1 evidence.
- `npm audit fix --dry-run` -> no lock changes; no forced major override was committed.
- `npm view firebase-tools@latest` / `npm view tar@7 version` -> Firebase Tools 15.39.0 and tar 7.5.24 are current registry versions at review time.
- Public npm tarball `firebase-tools@15.39.0` was inspected at SHA-512 `1bCRGT/oAt/NI3ltPJaTFe0PjEx/ZvE54Icac9f2IO4n8rD6bfwaIeHfgpC3xOTIcrJignNaBogjo9WQE0czzA==`; the inspected App Distribution path streams the binary and has no direct tar call.
- `gh pr view 284` -> PR remains `OPEN`, `Draft`, base `integration/phase-n-assistant-readiness-20261208`; current base SHA `9f800e1a6d3f9a01bb641cb8ebeb3708a8631960`. Main was `9e4da862e2c9b93731ad04def7ed83888fc6f689`. PRs #281, #282, and #283 remain open; none was merged or modified by this review.
- No local Android SDK/AVD or physical device was used; all device/emulator execution was on isolated GitHub runners. No production credentials or provider network was used.

### Supporting Code Links

| ID | Role | Link | Why it matters |
| --- | --- | --- | --- |
| `F1` | `entry` | [`firebase-tools` and declared tar range](https://github.com/Yrika819/Serea/blob/e73813bb13e2383d9b77dced19f06ab3044b40f7/tools/firebase-distribution/package-lock.json#L3283) | Shows exact upstream release and `tar ^7.5.21` declaration. |
| `F1` | `risk` | [locked tar 7.5.24](https://github.com/Yrika819/Serea/blob/e73813bb13e2383d9b77dced19f06ab3044b40f7/tools/firebase-distribution/package-lock.json#L6688) | Confirms latest in-range major is pinned while audit still reports high findings. |
| `T1` | `test` | [OS alarm integration test](https://github.com/Yrika819/Serea/blob/e73813bb13e2383d9b77dced19f06ab3044b40f7/android/app/src/embeddedCoreAndroidTest/java/app/serea/android/tasks/TaskDeadlineReminderOsIntegrationTest.kt#L24) | Demonstrates granted-permission OS alarm path; denial/background combination remains untested. |
| `T2` | `test` | [adapter race contract](https://github.com/Yrika819/Serea/blob/e73813bb13e2383d9b77dced19f06ab3044b40f7/android/app/src/embeddedCoreAndroidTest/java/app/serea/android/core/EmbeddedCoreNativeRaceTest.kt#L20) | Explicitly limits the test to gates outside UniFFI. |
| `T3` | `test` | [formal Native/Room outbox runtime test](https://github.com/Yrika819/Serea/blob/e73813bb13e2383d9b77dced19f06ab3044b40f7/android/app/src/syntheticMemoryIntegrationDevAndroidTest/java/app/serea/android/SyntheticFormalMemoryRuntimeNativeIntegrationTest.kt#L20) | Shows current persisted runtime/outbox integration without power-loss fault injection. |

### Dismissed Coordinator Candidates

| Candidate | Decision | Evidence |
| --- | --- | --- |
| Old 4 GiB lifecycle failure is a product regression | `dismissed` | Previous logs show system_server/Zygote termination and low-memory symptoms; the exact 16 KB lifecycle test now passes with the explicitly configured 6 GiB emulator and pre-install memory preflight. The original evidence remains preserved. |
| API 35 Chat UI focus fix bypasses input assertions | `dismissed` | Formal API 26/35 tests pass; the test still performs real composer input and validates ViewModel/message state. |
| Exact runtime probes broaden instrumentation unsafely | `dismissed` | APK provenance and exact DEX method verification pass; each campaign uses a unique synthetic namespace and loopback-only firewall. |
| `tar@8.0.2` should be forced to eliminate the high audit | `dismissed` | It violates `firebase-tools`’ declared `^7.5.21` range; the limited temporary experiment did not establish broad CLI compatibility. |
| Historical runner comment says 105 tests | `dismissed` | The wording is unchanged baseline text and does not control selection; current exact Formal artifacts report 141 tests each. It is not a finding in this delta. |

### Blind Spots

| Area ID | Blind spot | Decision risk | What would resolve it |
| --- | --- | --- | --- |
| `A9` | Reachability of all audited tar APIs through commands implicitly loaded by the credentialed Firebase CLI | Could change whether future credentialed App Distribution use is acceptable while a high advisory remains. | Upstream fixed dependency range or a bounded full call-path review plus explicit Owner risk decision. |
| `A3` | Combined background alarm, permission denial, and foreground warning recovery | A denial/state regression at the OS/UI boundary might not be caught by the separate test seams. | Add an isolated exact-method Android campaign if this remains a required completion gate. |
| `A5` | Cancellation inside native code | Adapter cancellation tests do not prove interruption/reconciliation of native work. | Native cancellation contract and a synthetic in-flight operation test. |
| `A6` | Power loss at SQLite WAL durability boundaries | App/native process-kill evidence is not equivalent to device power loss. | Safe, synthetic WAL fault-injection test with retained recovery evidence. |

## Prior Resolution Reconciliation

| Issue key | Issue fingerprint | Parent item/verdict | Relevant change or new evidence | Decision |
| --- | --- | --- | --- | --- |
| `behavior; entry=task reminder index persistence; contract=multiple pending task reminders survive encrypted index round-trip; effect=boot-time reconciliation fails and pending alarms are not restored` | `ifp-sha256:4e6f3edc375af97a4e5de86ff4b54e33709b6d6c0d2091c0682f42a435680de9` | `F1 Accepted and resolved` | `kind:evidence; ref:API 26/35 JUnit artifacts and TaskDeadlineReminderPersistenceTest; change:two-plan encrypted round-trip remains passing at final source HEAD` | `kept closed` |
| `behavior; entry=task deadline notification delivery; contract=notification denial remains visible to the task owner; effect=blocked alert is dropped without an actionable warning` | `ifp-sha256:61de7e11b1add7a0f210a01909a64c30e48ba328db95f89cb50721c96283ac93` | `F2 Accepted and resolved` | `kind:evidence; ref:TaskScreenTest and current TaskScreen state derivation; change:denied-channel warning remains independent of OS delivery; new OS granted-delivery probe does not alter this behavior` | `kept closed` |

## Receiving Handoff

- Handoff status: `Terminal post-review - return to user/owner`
- Automatic receiving permitted: `No`
- Source report ID: `cr-20261212-p284g1e2e02abd`
- Scope fingerprint to recheck: `sha256:153405e8b16933d529a95ce6e5a82853a4d280ca7583352f04721f0759ec3a26`
- Actionable finding IDs: `None`
- Deferred finding IDs: `None`
- Actionable test-gap IDs: `None`
- Deferred test-gap IDs: `T1, T2, T3`
- Open question IDs: `F1`
- Open coverage area IDs: `None`
- Highest-risk verification to repeat: `Re-audit the exact Firebase CLI lock after any upstream update; rerun Node 22 contract and full npm audit; for Android, retain the exact 16 KB memory preflight and outbox/process-death campaign evidence.`
- Suggested implementation boundaries: `Do not change Firebase’s tar major without upstream support; do not enable real distribution/provider credentials; any further Android denial/WAL/cancellation work must remain synthetic, isolated, and exact-method filtered.`
- Re-review note: `Treat every finding as a claim to verify. Challenges require a counterclaim, argument, evidence, limits, and settlement criterion.`
- Chain rule: `Generation 1 is terminal. Do not automatically invoke receiving-code-review; return remaining findings to the user or product owner.`

## Report Self-Check

- `yes` Actual assessment mode and rationale are recorded: one coordinator reviewer; no subagent or external reviewer was available.
- `yes` Every changed review-relevant or unknown-impact area appears once in `Review Coverage Ledger`.
- `yes` Every final finding appears once in the index and once as a matching card.
- `yes` Every `Finding F#` area references an existing finding.
- `yes` Every standalone test gap has a stable ID and severity.
- `yes` Every `F#` and `T#` has a unique semantic issue fingerprint and an authoritative expected basis, or the item is an explicit `Question` for unconfirmed intent.
- `yes` Generation, trigger, parent resolution, scope mode, and receiving handoff satisfy the bounded chain contract.
- `yes` Generation `1` reconciles relevant parent terminal dispositions and records a reason for every reopened issue fingerprint; none was reopened.
- `yes` Every non-Question finding and standalone test gap appears exactly once in actionable or deferred handoff IDs; every Question and Not-covered area appears in its matching open list.
- `yes` Every meaningful review candidate has an adjudication; no subagent findings are claimed.
- `yes` Every `Not covered` area has a reason and next step; none remains in the ledger.
- `yes` Recommendation follows the skill mapping: `Discuss` because approval-affecting Question F1 remains open.
- `yes` The validator is run with `--parent-report` and `--parent-resolution` before this report is frozen.
- `yes` Git index, branch, and source files were not mutated during review; only this report and its local resolution mirror are report artifacts.
