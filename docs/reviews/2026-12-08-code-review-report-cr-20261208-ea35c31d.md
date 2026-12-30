# Code Review Report

## Report Contract

- Report type: `code-review`
- Report ID: `cr-20261208-ea35c31d`
- Review chain ID: `rc-20261208-2db0f169`
- Review generation: `0`
- Review trigger: `initial`
- Parent review report ID: `None`
- Parent review report path: `None`
- Parent resolution ID: `None`
- Parent resolution path: `None`
- Generated at: `2026-12-08T06:58:39Z`
- Report path: `docs/reviews/2026-12-08-code-review-report-cr-20261208-ea35c31d.md`
- Source skill: `code-review`
- Status: `Review complete`
- Git mutation during review: `None`
- Scope fingerprint: `sha256:b661d8852f6db2b970bc91c258bfaa296c4f661e85ee5dccd158b6478a9a7e8e`

## Scope

- Review date: `2026-12-08`
- Scope kind: `PR branch`
- Scope description: `Full PR #280 Phase M branch delta from #279 HEAD through d8873ade8bca9d4fa3a7e3642e44a66cf9f86091; reviewed Rust Memory API/extraction/protected storage, Android management/context/outbox/deletion, synthetic runtime and CI/evidence plumbing.`
- Scope mode: `full frozen scope`
- Baseline: `16d9b5f71efcfd24ee394a87c05754de11089fee` (PR #279 head)
- Target: `d8873ade8bca9d4fa3a7e3642e44a66cf9f86091` / Tree `da9c31a6dd65ac7216513184e3ca0a2f700aa2c2`
- Changed paths: `84` (excluding the prior delta-review artifact)
- Diff size: `20522 additions / 148 deletions`
- Completion: `Complete within reviewed scope`
- Requirements consulted: `Active Phase M goal; PRs #277–#280 status and checks; ADR-0043; ADR-0044; Owner Development Operating Model; LOCAL_DEVELOPMENT_STORAGE.md; 2026-12-05 Memory API protected-storage plan; 2026-12-07 formal process-death plan; Memory Runtime Contract.`
- Related review consulted: `cr-20261208-04f2e47a (latest Android durable-lease/process-death delta only); it does not replace this full #279→#280 branch review.`
- Prior resolution consulted: `None`
- Assumptions: `Gate C and provider activation remain disabled in product builds. Synthetic API35/4KB GitHub CI is authorized; this Mac must not start a local AVD. CI run 48000497048 is the target revision's first full Android run.`
- Excluded as unrelated: `The separate review-artifact file docs/reviews/2026-12-08-code-review-report-cr-20261208-04f2e47a.md is excluded from the code fingerprint. No other PR #280 source path is excluded.`

### Scope inventory

The 84 changed paths are covered by the areas below: Rust API/identity/extraction and their contract tests; encrypted capacity/admission/SQLite schema and migration tests; Android chat context and Memory management; Android Room schema, durable outbox, deletion journal and process-death harness; Android source-set/FFI integration; CI workflows, instrumentation inventories, artifact/provenance validators and runtime scripts; Memory Runtime plans/specification. Full path inventory is recoverable from `git diff --name-only 16d9b5f71efcfd24ee394a87c05754de11089fee..d8873ade8bca9d4fa3a7e3642e44a66cf9f86091`.

## Review Orchestration

- Assessment subagent: `Subagent unavailable - coordinator fallback`
- Orchestration decision: `Single reviewer`
- Decision confidence: `medium`
- Decision rationale: `No independent review/subagent tool is available in this session. The implementation is a cross-layer safety feature; splitting review without a second reviewer would lose traceability across Rust storage, Android Room, process scheduling and egress policy. The coordinator reviewed the critical state transitions and acceptance evidence as one flow.`
- Coordinator override: `None`
- Context or tool limits: `No independent reviewer ran. The review is a self-review; CI results are evidence, not human approval. The newly added exact process-death verification has not passed on this SHA.`

### Risk Dimensions

- `Owner authentication, source lineage and sensitive-data redaction across M1–M3.`
- `Durable capacity/extraction reservations, retention, stale-generation fences and recovery.`
- `Android local Memory context authorization, fail-closed Cloud egress and owner deletion/forget.`
- `Room/Native at-least-once outbox processing, process death, JobScheduler duplicate scheduling and cleanup.`
- `Build/source-set gates, exact instrumentation identity counts, protected CI egress and APK/provenance retention.`

### Reviewer Assignments

| Reviewer | Angle | Owned surfaces | Mandatory cross-checks | Status |
| --- | --- | --- | --- | --- |
| `R1` | `Coordinator cross-layer correctness, security and reliability` | `All PR #280 implementation paths from #279 base: Rust core/storage/bridge, Android chat/management/outbox/deletion, migrations, tests, plans and CI tooling.` | `Trace owner/source generation through API, SQLite commit, Android queue, authorization, native dispatch, deletion and recovery; compare privacy/egress gates and CI artifact identity.` | `Complete` |

### Synthesis Statement

`R1 traced the principal owner-data lifecycle from source eligibility and purpose-bound API through encrypted storage, Android context dispatch, Room outbox, deletion tombstones and scheduled recovery. Three major code risks were confirmed and two narrower contract gaps were found. The target-SHA CI provides substantial green evidence (including both Formal API suites, unit/integration/build-lint/compile, native memory process death and the cloud probe), but the duplicate-scheduling joined Chat test and the newly added formal outbox authorization-boundary test fail. APK/provenance artifacts exist for the run, but a fully green same-SHA Android result does not.`

## Review Snapshot

- Recommendation: `Changes requested`
- Completion: `Complete within reviewed scope`
- Why now: `The full Phase M branch is reviewable, but delete-all and recovery invariants need repair and the current target run has two failing formal jobs.`
- Must-review now:
  1. `F1` `Conversation delete-all snapshot/fence`
  2. `F2` `Duplicate JobScheduler run ownership`
  3. `F3` `Protected storage recovery deletes live leases`
  4. `T1` `Same-SHA formal E2E and artifact evidence`
- Findings count: `Blocker 0 | Major 3 | Minor 2 | Question 0`
- Standalone test gaps: `Blocker 0 | Major 1 | Minor 0`
- Coverage confidence: `medium`
- Biggest blind spot: `The formal-outbox auth-boundary assertion logs only IllegalStateException; the exact failed invariant is not observable in the current artifact.`

## Complete Findings Index

| ID | Severity | Surface | Review risk | Confidence | Origin | Verification | Issue key | Issue fingerprint | Expected basis |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `F1` | `Major` | `ConversationRepository.deleteAll / MemoryRuntimeDeletionCoordinator.beginAll` | `A conversation created after the ID snapshot is not tombstoned and remains after delete-all reports success.` | `high` | `R1` | `targeted code-path trace` | `behavior; entry=ConversationRepository.deleteAll; contract=an authorized delete-all snapshots and fences every conversation before returning; effect=a concurrent conversation is left with history and can recreate Memory` | `ifp-sha256:748735b8ebdb15b47d787657417cac4a150fdef74956afa48f8dab6f3331b787` | `kind:hard-invariant; strength:authoritative; evidence:Owner delete-all intent must not leave an unprocessed conversation/history source` |
| `F2` | `Major` | `SyntheticMemoryOutboxJobService duplicate scheduling` | `A stale JobParameters completion can call jobFinished after a newer run owns the same jobId, removing the replacement recovery job.` | `medium` | `R1` | `concurrency trace plus target CI runtime failure` | `behavior; entry=SyntheticMemoryOutboxJobService duplicate scheduling; contract=only the active JobParameters instance may finish a JobScheduler job; effect=a stale completion removes the replacement job and leaves deletion recovery pending` | `ifp-sha256:e70012e4fd2018e5ec6aa156a6fb02eca484f9fcae996feb62fa3b9c7710b9c0` | `kind:hard-invariant; strength:authoritative; evidence:EmbeddedCoreChatHistoryIntegrationTest requires persisted duplicate scheduling to complete the deletion intent` |
| `F3` | `Major` | `ProtectedMemoryBackend recovery / ProtectedMemoryStorage::recover` | `An ordinary Memory API operation can erase a live extraction/capacity lease, allowing a second extraction or causing a concurrent write to lose its reservation.` | `high` | `R1` | `storage/API call-path trace` | `behavior; entry=ProtectedMemoryBackend recovery; contract=a live extraction lease survives ordinary Memory API recovery; effect=concurrent extraction can bypass the owner serialization limit` | `ifp-sha256:47cdb2057596e5c8ad147b5a55efcd53438ce9bae54841856e005f765a104b1d` | `kind:hard-invariant; strength:authoritative; evidence:MemoryResourcePolicy caps concurrent owner extraction at one and storage exposes durable reserve/release leases` |
| `F4` | `Minor` | `MemorySearchRequest::new / MemoryApi.search` | `The generic API accepts a 65,535-item page request despite the 1,000-item Memory ceiling and list-page cap.` | `medium` | `R1` | `request/response contract trace` | `behavior; entry=MemorySearchRequest::new; contract=search page limits are capped by the 1000-item Memory maximum; effect=oversized request allows a backend to produce a page beyond policy` | `ifp-sha256:46f273180d4bf186e7454e6d57da4827635a49b27db7478c5c790fddcf593bdc` | `kind:public-contract; strength:authoritative; evidence:ADR-0043 caps active items at 1000 and MemoryListRequest applies the same 1000 page maximum` |
| `F5` | `Minor` | `MemoryRelation / ResolvedMemoryCandidate Debug` | `Derived Debug output prints opaque memory identifiers even though adjacent Memory types deliberately redact them.` | `medium` | `R1` | `sensitive-output audit` | `behavior; entry=MemoryRelation Debug; contract=opaque Memory IDs stay redacted from Debug output; effect=debug output exposes correlatable owner-memory identifiers` | `ifp-sha256:33a230c2244640aeb08d27698a498a6f0f68768f07749dd50e4c456a2431b18f` | `kind:approved-design; strength:authoritative; evidence:the approved privacy boundary requires content-free diagnostics and adjacent Memory types explicitly redact identifiers and lineage` |

## Blocker

None.

## Major

### F1 Major - Delete-all can miss a conversation created during authorization

Impact: `User data and its Memory can remain after a successful-looking delete-all.`
Review reason: `The method enumerates conversations before awaiting per-conversation authorization. A new chat can be committed during that suspension; the later transaction processes only the old ID list and does not verify that it still covers the database.`
Surface: `ConversationRepository.deleteAll and MemoryRuntimeDeletionCoordinator.beginAll.`
Issue key: `behavior; entry=ConversationRepository.deleteAll; contract=an authorized delete-all snapshots and fences every conversation before returning; effect=a concurrent conversation is left with history and can recreate Memory`
Issue fingerprint: `ifp-sha256:748735b8ebdb15b47d787657417cac4a150fdef74956afa48f8dab6f3331b787`
Expected basis: `kind:hard-invariant; strength:authoritative; evidence:Owner delete-all intent must not leave an unprocessed conversation/history source`
Confidence: `high`
Origin: `R1-C1`
Coordinator verification: `ConversationRepository.deleteAll obtains dao.conversations() before invoking the suspendable beginAll path; beginAll later authorizes and calls beginMemoryRuntimeConversationDeletions with only that supplied list. The DAO transaction does not compare the current database conversation set with the authorized set.`

Look here first:
- [`ConversationRepository.deleteAll`](../../android/app/src/main/java/app/serea/android/EncryptedStorage.kt#L1224)
- [`MemoryRuntimeDeletionCoordinator.beginAll`](../../android/app/src/main/java/app/serea/android/MemoryRuntimeDeletionCoordinator.kt#L47)
- [`beginMemoryRuntimeConversationDeletions`](../../android/app/src/main/java/app/serea/android/EncryptedStorage.kt#L445)

Failure mode:
- Expected: `The transaction either covers the complete authorized conversation set or aborts without partial deletion; it must not return success while an unjournaled conversation remains.`
- Current: `The snapshot may become stale while per-conversation authorization suspends. The DAO deletes/fences only listed IDs, so the new conversation remains.`

Evidence:
- `Static path trace confirms an insertion can occur during the suspendable authorization loop before the @Transaction method. No race test covers this interval.`

Assumptions and limits:
- `Assumes chat creation can proceed while Settings/delete-all is authorizing; the repository exposes no shared lock or in-flight-chat fence that prevents it.`

Reviewer action:
`request fix`

### F2 Major - Duplicate JobScheduler completion is not fenced to the active run

Impact: `Persisted deletion recovery can be lost after duplicate scheduling, leaving a Room deletion intent pending.`
Review reason: `JobService runs are keyed only by jobId. The old run can win mayFinish.compareAndSet, then a new onStartJob replaces the map entry before the old run calls jobFinished. The old callback still calls jobFinished(params, ...), which targets the same JobScheduler job id as the replacement.`
Surface: `SyntheticMemoryOutboxJobService.onStartJob/onStopJob and the duplicate-scheduling integration test.`
Issue key: `behavior; entry=SyntheticMemoryOutboxJobService duplicate scheduling; contract=only the active JobParameters instance may finish a JobScheduler job; effect=a stale completion removes the replacement job and leaves deletion recovery pending`
Issue fingerprint: `ifp-sha256:e70012e4fd2018e5ec6aa156a6fb02eca484f9fcae996feb62fa3b9c7710b9c0`
Expected basis: `kind:hard-invariant; strength:authoritative; evidence:EmbeddedCoreChatHistoryIntegrationTest requires persisted duplicate scheduling to complete the deletion intent`
Confidence: `medium`
Origin: `R1-C2`
Coordinator verification: `The branch's API35/4KB run failed EmbeddedCoreChatHistoryIntegrationTest#completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply with a 30s timeout and “Persisted JobScheduler pass left a Room deletion intent pending after duplicate scheduling.” The runtime JobService calls jobFinished even if activeRuns.remove(jobId, run) would fail; it does not atomically verify active-run ownership with jobFinished.`

Look here first:
- [`SyntheticMemoryOutboxJobService`](../../android/app/src/syntheticMemoryIntegrationDev/java/app/serea/android/SyntheticMemoryOutboxJobService.kt#L32)
- [`EmbeddedCoreChatHistoryIntegrationTest duplicate scheduling assertion`](../../android/app/src/embeddedCoreAndroidTest/java/app/serea/android/EmbeddedCoreChatHistoryIntegrationTest.kt#L648)

Failure mode:
- Expected: `A prior run stopped or replaced by a duplicate schedule must not finish or remove the current JobScheduler run.`
- Current: `The completion CAS is per-run only; it is not coupled to current map ownership, and jobFinished is invoked regardless of whether the map removal still owns the jobId.`

Evidence:
- `Target run 48000497048 failed the duplicate-scheduling assertion; logcat shows multiple completed outbox job runs and JobScheduler “Job didn't exist in JobStore” messages around the failed interval. The exact timing race is not directly logged yet.`

Assumptions and limits:
- `The code race is statically demonstrable. The downloaded log does not identify which JobParameters instance issued the completion that removed the pending schedule.`

Reviewer action:
`request fix and targeted duplicate-scheduling verification`

### F3 Major - Generic recovery deletes live extraction and capacity reservations

Impact: `Owner extraction concurrency and durable write reservations can be bypassed or lost during ordinary Memory reads.`
Review reason: `Recovery is called before normal Memory API operations, but the SQLite implementation unconditionally clears every capacity reservation and extraction lease. These rows have no expiry/boot identity for distinguishing stale work from a live operation.`
Surface: `ProtectedMemoryBackend.recover_pending_source_tombstones and SqliteProtectedMemoryStorage::recover.`
Issue key: `behavior; entry=ProtectedMemoryBackend recovery; contract=a live extraction lease survives ordinary Memory API recovery; effect=concurrent extraction can bypass the owner serialization limit`
Issue fingerprint: `ifp-sha256:47cdb2057596e5c8ad147b5a55efcd53438ce9bae54841856e005f765a104b1d`
Expected basis: `kind:hard-invariant; strength:authoritative; evidence:MemoryResourcePolicy caps concurrent owner extraction at one and storage exposes durable reserve/release leases`
Confidence: `high`
Origin: `R1-C3`
Coordinator verification: `The backend calls storage.recover from the shared pre-operation recovery path used by list/search/current-generation/register/delete/forget. SqliteProtectedMemoryStorage::recover executes unconditional DELETE statements for memory_capacity_reservations and memory_extraction_leases.`

Look here first:
- [`ProtectedMemoryBackend recovery`](../../crates/serea-core/src/protected_memory_backend.rs#L139)
- [`SQLite recover`](../../crates/serea-storage/src/protected_memory_sqlite.rs#L981)
- [`extraction lease reserve/release`](../../crates/serea-storage/src/protected_memory_sqlite.rs#L348)

Failure mode:
- Expected: `Only stale process-death reservations/leases are recovered; an in-flight lease remains held until explicit release or its bounded expiration.`
- Current: `Any concurrent API operation can clear all leases and reservations, allowing a second extraction to acquire the owner slot or causing an in-flight storage put to fail.`

Evidence:
- `Storage/API call-path trace; the current unit test covers reserve/release and recovery serially, but not a live lease concurrent with a normal API recovery.`

Assumptions and limits:
- `The production provider is currently disabled and extract_candidates does not yet invoke the storage lease in an Android product path. This finding concerns the exposed storage contract before activation.`

Reviewer action:
`request fix and a concurrent live-lease regression test`

## Minor

### F4 Minor - Search page limit is not capped to the Memory ceiling

Impact: `A non-conforming or alternate MemoryBackend can return a search page larger than the 1,000-item policy ceiling.`
Review reason: `The list API clamps page size to 1,000, but search accepts any positive u16 and validates only against that caller-supplied value.`
Surface: `MemorySearchRequest::new and MemoryApi.search.`
Issue key: `behavior; entry=MemorySearchRequest::new; contract=search page limits are capped by the 1000-item Memory maximum; effect=oversized request allows a backend to produce a page beyond policy`
Issue fingerprint: `ifp-sha256:46f273180d4bf186e7454e6d57da4827635a49b27db7478c5c790fddcf593bdc`
Expected basis: `kind:public-contract; strength:authoritative; evidence:ADR-0043 caps active items at 1000 and MemoryListRequest applies the same 1000 page maximum`
Confidence: `medium`
Origin: `R1-C4`
Coordinator verification: `MemorySearchRequest rejects zero but accepts u16::MAX; MemoryApi.search checks result length only against request.limit. The built-in SQLite backend currently returns at most 1,000, so exploitability is limited to alternate/back-end implementations.`

Look here first:
- [`MemorySearchRequest`](../../crates/serea-core/src/memory_contract.rs#L117)
- [`MemoryApi.search`](../../crates/serea-core/src/memory_contract.rs#L516)

Failure mode:
- Expected: `Search request/page limits are bounded consistently with the active-item ceiling.`
- Current: `A 65,535-item request is accepted and the generic API permits a backend to return that many items.`

Evidence:
- `Request constructor and result validation were traced; no test covers a limit above the Memory ceiling.`

Assumptions and limits:
- `Built-in protected storage caps active Memory at 1,000; this is a generic API defense-in-depth issue.`

Reviewer action:
`add a maximum and boundary test`

### F5 Minor - Derived Debug output exposes a Memory relation identifier

Impact: `Debug output can disclose a stable, owner-correlatable Memory identifier.`
Review reason: `Adjacent candidate and operation types deliberately redact identifiers; the derived Debug for MemoryRelation prints the String in DuplicateOf/UpdateOf.`
Surface: `MemoryRelation and ResolvedMemoryCandidate.`
Issue key: `behavior; entry=MemoryRelation Debug; contract=opaque Memory IDs stay redacted from Debug output; effect=debug output exposes correlatable owner-memory identifiers`
Issue fingerprint: `ifp-sha256:33a230c2244640aeb08d27698a498a6f0f68768f07749dd50e4c456a2431b18f`
Expected basis: `kind:approved-design; strength:authoritative; evidence:the approved privacy boundary requires content-free diagnostics and adjacent Memory types explicitly redact identifiers and lineage`
Confidence: `medium`
Origin: `R1-C5`
Coordinator verification: `MemoryRelation derives Debug with owned opaque ids; MemoryCandidate uses a custom Debug implementation that omits its id/body, and operation identity types similarly redact identifiers.`

Look here first:
- [`MemoryRelation`](../../crates/serea-core/src/memory_extraction.rs#L101)
- [`ResolvedMemoryCandidate`](../../crates/serea-core/src/memory_extraction.rs#L115)

Failure mode:
- Expected: `Debug output for Memory-derived values remains content- and identifier-free.`
- Current: `Formatting a model relation with {:?} prints the referenced Memory id.`

Evidence:
- `Derived Debug implementation compared with the custom redaction behavior of adjacent Memory contract types; no existing production log call was found.`

Assumptions and limits:
- `No direct logging site was identified; this is a lower-severity guard against future diagnostic output.`

Reviewer action:
`add a custom redacted Debug implementation and test`

## Questions

None.

## Test Gaps

| ID | Severity | Surface | Missing coverage | Risk | Origin | Evidence | Issue key | Issue fingerprint | Expected basis |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `T1` | `Major` | `PR #280 target revision` | `A fully passing same-SHA Android formal/E2E run and APK/provenance verification.` | `The current target SHA is not acceptable until the new outbox auth boundary and joined-chat persisted deletion recovery both pass on the CI emulator.` | `R1-C6` | `Run 48000497048 has success for Formal API26/35, fixed-cloud-probe, native-memory-process-death, formal-memory-runtime-outbox, memory-management-api and the required emulator gate; joined-chat-memory and formal-memory-process-death failed. Full CI, RustSec, SQLite and platform checks passed. No local AVD was started.` | `test-gap; entry=PR #280 target revision; contract=the final branch head must pass the formal API matrix, synthetic E2E and APK provenance checks; gap=target-SHA Android CI completed with two failing formal jobs` | `ifp-sha256:2acb177625f8e3120854404a40728a28abc6217f7aef93196486b2974c1bcc61` | `kind:owner-decision; strength:authoritative; evidence:active Phase M goal requires same-revision formal CI, synthetic E2E and APK/provenance evidence` |

## Review Coverage Ledger

| Area ID | Area / paths | Touched files or entry points | Owner | Depth | Status | Result | Evidence / next step |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `A1` | `Rust API, identity, extraction and relation resolution` | `crates/serea-core/src/memory_contract.rs; memory_extraction.rs; development-only Memory fixture; Memory API/identity/preflight tests` | `R1` | `contract trace` | `Reviewed - no issue found` | `Purpose-bound owner operations, source lineage, receipt/generation checks, bounded list, search response validation and Debug behavior reviewed.` | `Resolve F4/F5; run core unit/external contract tests.` |
| `A2` | `Protected storage, quotas, encryption envelopes, retention, SQLite recovery` | `crates/serea-core/src/protected_memory_backend.rs; crates/serea-storage/src/memory_protection.rs; protected_memory_sqlite.rs; storage tests/schema` | `R1` | `dependency trace` | `Reviewed - no issue found` | `Capacity reservation, expiry/owner generation, source tombstone and recovery paths traced. Recovery currently clears live extraction/capacity leases.` | `Resolve F3 with concurrency test and rerun core/storage suites.` |
| `A3` | `Android Memory management and Chat context/egress` | `MainActivity.kt; ChatContext.kt; ChatSessionComposition.kt; MemoryManagement.kt; MemoryManagementPanel.kt; ChatViewModel and their tests` | `R1` | `data-flow trace` | `Reviewed - no issue found` | `Memory context is provenance-verified and remains subject to egress/usage gates; production provider/auth remains disabled.` | `Retain synthetic-only boundary; verify existing egress/adversarial CI.` |
| `A4` | `Room history, outbox, source deletion and migrations` | `EncryptedStorage.kt; MemoryRuntimeDeletionCoordinator.kt; MemoryRuntimeOutbox*; schemas 11–15; database/instrumentation tests` | `R1` | `transaction trace` | `Reviewed - no issue found` | `Per-conversation source-generation fences and Room/Rust recovery are present, but delete-all enumerates before a suspendable authorization phase and does not revalidate the set.` | `Resolve F1 with race regression test.` |
| `A5` | `Synthetic Android runtime, JobScheduler, process-death harness` | `SyntheticMemoryOutboxJobService.kt; SyntheticMemoryOutboxScheduler.kt; SyntheticFormalMemoryProcessDeathHarness.kt; receiver; exact integration tests and runners` | `R1` | `runtime trace` | `Reviewed - no issue found` | `Duplicate scheduling is explicitly tested but target run timed out with pending deletion; formal auth-boundary verification throws a generic IllegalStateException.` | `Resolve F2 and add content-free assertion codes for the auth recovery failure; rerun exact GitHub CI.` |
| `A6` | `Native/Android feature gates and bridge` | `android/app/build.gradle.kts; source-set manifests; crates/serea-android-bridge/src/lib.rs; synthetic_memory_runtime.rs; Cargo features` | `R1` | `integration trace` | `Reviewed - no issue found` | `Synthetic test path is feature/source-set gated; no real provider, credential or production activation was introduced.` | `Keep branch Draft and retain current fail-closed gates.` |
| `A7` | `CI workflow, instrumentation identities, artifact/provenance validation and docs` | `.github/workflows/*; tools/run_android*; test inventories; result/aggregate/provenance verifiers; plans/spec` | `R1` | `configuration trace` | `Reviewed - no issue found` | `Formal counts match 104 required + 31 additional = 135; Cloud Probe root helper and other required pipelines pass at target SHA.` | `Target Android run is not green; preserve/downloaded failure evidence and revalidate successful APK/provenance after fixes.` |

## Subagent Candidate Adjudication

| Candidate ID | Proposed by | Decision | Final ID | Coordinator evidence | Reason |
| --- | --- | --- | --- | --- | --- |
| `R1-C1` | `R1` | `accepted` | `F1` | `Conversation ID set is read before suspendable authorization and is not revalidated inside the transaction.` | `A concurrent insert can remain outside the authorized deletion set.` |
| `R1-C2` | `R1` | `accepted` | `F2` | `Job completion CAS and activeRuns ownership check are not atomic; the target duplicate-scheduling test timed out.` | `A stale completion can cancel a replacement JobScheduler run.` |
| `R1-C3` | `R1` | `accepted` | `F3` | `Every pre-operation recovery invokes storage.recover; SQLite recovery deletes all lease rows.` | `This contradicts the exposed concurrent extraction limit.` |
| `R1-C4` | `R1` | `accepted` | `F4` | `Search limit accepts any nonzero u16 while list limits cap at 1000.` | `A generic backend can violate the shared result ceiling.` |
| `R1-C5` | `R1` | `accepted` | `F5` | `Derived Debug includes the Memory id string.` | `Adjacent contract types deliberately redact the same class of identifier.` |
| `R1-C6` | `R1` | `accepted` | `T1` | `Target run 48000497048 has two failed formal jobs despite green required, Rust, SQLite and most Android validation.` | `Same-SHA runtime and artifact acceptance is not complete.` |

## Evidence Appendix

### Diff Inventory

| Area | Classification | Semantic review area considered |
| --- | --- | --- |
| `crates/serea-core/**` | `surface` | `Owner capabilities, operation identity/receipts, candidate/extraction validation, backend API, synthetic API, lifecycle tests.` |
| `crates/serea-storage/**` | `surface` | `Encrypted-envelope contract, quotas/leases, capacity reservations, SQLite transactions, expiry, tombstones, recovery.` |
| `crates/serea-android-bridge/**` | `surface` | `Feature-gated JNI/UniFFI bridge and synthetic runtime operations.` |
| `android/app/src/main/**` and tests | `surface` | `Memory management, Chat context verification, egress-before-usage-before-dispatch, Room generation/outbox/deletion.` |
| `android/app/src/syntheticMemoryIntegrationDev/**`, `embeddedCoreAndroidTest/**`, schemas | `surface` | `Isolated runtime, persisted JobScheduler, process death and schema migration.` |
| `.github/workflows/**`, `tools/**`, `tests/**` | `config` | `Exact test identity, runner fences, Cloud egress probe, process death, artifact and provenance validation.` |
| `docs/superpowers/**` | `docs` | `Owner-approved contracts, implementation plans and process-death acceptance.` |

### Verification Commands and Same-SHA Evidence

- `~/.local/bin/android-common check`, Cargo offline metadata, worktree target/link check -> `PASS.`
- `:app:testIsolatedUnitTest :app:compileIsolatedAndroidTestKotlin` -> `PASS; 597 tests, 0 failures/errors/skips; instrumentation Kotlin compilation passed.`
- `lintDebug lintIsolated` -> `PASS; expected SEREA_LOCAL_BUILD_DIR logged.`
- Local instrumentation-result, formal aggregate, lifecycle-summary, native-process-death-wiring and root-restart helper tests -> `PASS.`
- `tests/android_emulator_workflow_tests.py AndroidEmulatorWorkflowTests.test_formal_api_jobs_are_independent_and_aggregate_fail_closed` -> `HOST ENVIRONMENT; Python yaml/PyYAML is unavailable locally.`
- Target-SHA PR checks: `Full CI 48000496925 SUCCESS; Fast CI 48000496847 SUCCESS; RustSec 48000497014 SUCCESS; SQLite portability 48000496986 SUCCESS; Native platform 48000496937 SUCCESS; Android run 48000497048 FAILURE.`
- Target-SHA Android run `48000497048`: `Formal API26/35 SUCCESS; fixed-cloud-probe SUCCESS; native-memory-process-death SUCCESS; memory-management-api SUCCESS; formal-memory-runtime-outbox SUCCESS; Android Emulator Required Gate SUCCESS; joined-chat-memory FAILURE; formal-memory-process-death FAILURE.`
- Failure evidence: `joined-chat-memory` reports `Persisted JobScheduler pass left a Room deletion intent pending after duplicate scheduling` after 30 seconds. `formal-memory-process-death` reports content-free `IllegalStateException` in phase `formal-outbox-auth-verify`; the auth boundary seed marker was recorded, but no invariant-level failure code exists yet.
- Artifacts `serea-c09c-cloud-core-api35-joined-chat-memory-48000497048` and `serea-c09c-cloud-core-api35-formal-memory-process-death-48000497048` were downloaded and preserved in local DevelopmentStorage (host path intentionally omitted); APKs/provenance are from a failed overall Android run, not a passing acceptance claim.
- `~/.local/bin/serea-avd-campaign list` was read-only. No AVD was started.

### Supporting Code Links

| ID | Role | Link | Why it matters |
| --- | --- | --- | --- |
| `F1` | `entry` | [`deleteAll`](../../android/app/src/main/java/app/serea/android/EncryptedStorage.kt) | `The entry point snapshots before authorizing and fencing.` |
| `F2` | `runtime` | [`joined-chat-memory test`](../../android/app/src/embeddedCoreAndroidTest/java/app/serea/android/EmbeddedCoreChatHistoryIntegrationTest.kt) | `The exact failure reproduces the duplicate persisted scheduling contract.` |
| `F3` | `storage` | [`protected SQLite adapter`](../../crates/serea-storage/src/protected_memory_sqlite.rs) | `The recovery implementation deletes live lease rows.` |
| `F4` | `API` | [`Memory API contract`](../../crates/serea-core/src/memory_contract.rs) | `The search request bound is missing.` |
| `F5` | `privacy` | [`Memory extraction relations`](../../crates/serea-core/src/memory_extraction.rs) | `Derived Debug reveals relation IDs.` |
| `T1` | `CI` | [`PR #280`](https://github.com/Yrika819/Serea/pull/280) | `The branch remains Draft; target-SHA exact runtime and artifact checks must pass.` |

### Dismissed Coordinator Candidates

| Candidate | Decision | Evidence |
| --- | --- | --- |
| `The migration-14-to-15 step is missing from the native integration fixture.` | `dismissed` | `SyntheticFormalMemoryRuntimeNativeIntegrationTest includes MIGRATION_14_15.` |
| `The Cloud Probe root retry masks a non-root shell.` | `dismissed` | `The existing helper verifies uid=0(root) and its test covers permanent/root-denied failure; target fixed-cloud-probe passed.` |
| `The target Android run had no artifact at all.` | `dismissed` | `Two failed jobs uploaded evidence and provenance artifacts; they are retained, but do not satisfy a passing acceptance gate.` |

### Blind Spots

| Area ID | Blind spot | Decision risk | What would resolve it |
| --- | --- | --- | --- |
| `A5` | `The formal auth-verify assertion only logs IllegalStateException, not the failed invariant.` | `The reason same-operation recovery did not satisfy its postcondition is unknown.` | `Add content-free invariant identifiers and state/result probes, then use the next existing GitHub CI run to identify the exact failed check.` |
| `A5` | `The joined-chat failure does not log JobService start/replace/finish ownership around duplicate scheduling.` | `The stale-finish race is statically possible, but the artifact does not identify the run/JobParameters that lost the job.` | `Fence job completion to active run ownership, add content-free lifecycle logging, and rerun the exact API35/4KB integration test.` |
| `A2` | `No actual model/provider is activated, so quota integration is not exercised by production dispatch.` | `Provider cost controls must remain a hard prerequisite before any future activation.` | `Preserve disabled-provider boundary; before activation, wire extraction reservation to the dispatch path and test concurrent calls.` |

## Prior Resolution Reconciliation

None - initial full-branch review. The earlier delta review is a separate narrower report, not a parent resolution.

## Receiving Handoff

- Handoff status: `Ready for receiving-code-review`
- Automatic receiving permitted: `Yes`
- Source report ID: `cr-20261208-ea35c31d`
- Scope fingerprint to recheck: `sha256:b661d8852f6db2b970bc91c258bfaa296c4f661e85ee5dccd158b6478a9a7e8e`
- Actionable finding IDs: `F1, F2, F3, F4, F5`
- Deferred finding IDs: `None`
- Actionable test-gap IDs: `T1`
- Deferred test-gap IDs: `None`
- Open question IDs: `None`
- Open coverage area IDs: `None`
- Highest-risk verification to repeat: `At the final target SHA, pass API26/35 formal suites, both affected API35/4KB E2E jobs, APK identity/signature/manifest attestation and artifact provenance.`
- Suggested implementation boundaries: `Fix one item at a time: add failing deletion-set race test; fix transactional coverage. Add a duplicate JobService ownership test/fencing and lifecycle diagnostics. Add a live extraction lease recovery test and stale-only recovery semantics. Add search-limit and Debug redaction tests. Add safe auth-recovery invariant codes, then run GitHub CI.`
- Re-review note: `Treat each F# as a claim to verify; resolve against exact current source and preserve privacy/egress fences.`
- Chain rule: `Generation 1 is terminal. Do not automatically invoke receiving-code-review; return remaining findings to the user or product owner.`

## Report Self-Check

- `yes` Assessment mode, rationale, scope fingerprint and parent status are explicit.
- `yes` Every changed review-relevant area has a coverage-ledger entry.
- `yes` Every F# has one index row and one matching finding card; no orphan finding IDs.
- `yes` Every finding and test gap has a canonical issue key, fingerprint and expected basis.
- `yes` Recommendation is `Changes requested` for unresolved Major findings and a Major test gap.
- `yes` All runtime blind spots have concrete follow-up verification.
- `yes` Candidate adjudication records accepted findings and dismissed candidates.
- `yes` No AVD was started; target failures are classified distinctly from successful checks.
- `yes` The report validator passes.
- `yes` No Git refs/index entries/commits/checkouts/resets were changed during this review.
