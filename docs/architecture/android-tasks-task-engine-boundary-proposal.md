# Android Tasks and Rust TaskEngine Boundary — Proposal

**Status: PROPOSED — not an accepted Owner contract.** This document records a candidate boundary for review; it does not enable a bridge, authorize autonomous work, or expand P8 permissions. No production integration is implemented by this proposal.

## Current ownership

- Android `Task`/`EncryptedTaskRepository` own user-authored task data, including title, description, due date/time/zone, priority, open/completed state and revision, in the encrypted Tasks database. `TaskDeadlineReminderService` projects eligible task deadlines into the OS's existing inexact alarms; it does not create execution jobs.
- Rust `TaskEngine` owns durable Assistant execution tasks, ordered steps, leases, plans/revisions, receipts, cancellation and recovery, persisted through Rust storage. The Rust Scheduler owns durable wake/schedule decisions; it does not own task state or grant execution authority.
- Android `Task.id` is a UUID; the Rust protocol `TaskId` is a `tsk_`-prefixed ULID. Neither identifier is a cross-store primary key. `AssistantTask` is also distinct from Android user tasks and GoalLatch goals (ADR-0004).

## Proposed contract (requires Owner approval before implementation)

1. **Two canonical stores; no mirroring.** Android TaskRepository remains authoritative for user-task fields and their edits. TaskEngine/TaskStorage remains authoritative for execution-job state, step state, leases, receipts and recovery. An adapter may store only a narrow, non-authoritative relation/receipt; it must not mirror either store's full task record.
2. **A user task is not an execution job.** Creating, editing, completing, reopening, scheduling a reminder for, or deleting an Android task must never enqueue, resume, cancel, or execute a Rust task. A due date or a model-generated suggestion is not execution authority.
3. **Proposal and approval are separate.** A future proposal may refer to a specific Android task ID and revision, but creates no job and grants no capability. Creating an execution job requires an explicit user action against that exact proposal/revision, a fresh authorization decision, and the existing capability/policy gates. Approval must not be inferred from marking an Android task complete, from accepting unrelated UI text, or from a prior task's approval. This proposal grants no new approval mechanism.
4. **State correspondence is display-only and lossy.** Android open/completed state and Rust `RECEIVED`, `PLANNING`, `READY`, `EXECUTING`, `WAITING_APPROVAL`, `WAITING_USER`, `VERIFYING`, `BLOCKED`, `COMPLETED`, `FAILED`, `CANCELLED` have different meanings. No automatic state write-back is proposed. A future UI may display a linked job's state/result separately; only the user may change the Android task's completion state. In particular, Rust `COMPLETED` must not silently complete the Android task, and Android completion must not claim that an execution succeeded.
5. **IDs and idempotency are scoped.** Keep Android Task UUIDs and Rust TaskIds distinct. A future relation must bind the exact Android ID *and revision* to one Rust TaskId and one durable idempotency key. Repeated approval delivery for the same approved revision returns/reconciles the same job; it must not create duplicate jobs, steps, effects, provider charges or receipts. A changed task revision requires a new explicit approval. The key format, relation-store owner and retention remain undecided.
6. **Cancellation/expiry are explicit and honest.** Editing a due date, completing/deleting/forgetting the Android task, or allowing a reminder to fire does not cancel a Rust job. A future stop request must be a separate idempotent, audited command bound to the linked TaskId/revision. `CANCELLED` may be displayed only after TaskEngine confirms that no further step will be admitted; an in-flight provider/native call may continue until its supported cancellation boundary. Ambiguous external outcomes remain blocked/unknown and are never retried automatically.
7. **Results and errors retain provenance.** TaskEngine is authoritative for execution result, provider receipt, failure, ambiguity and retry eligibility. Android may display a sanitized read-only summary with the Rust TaskId/correlation and revision; it must not translate a failed/unknown result into Android task completion or a success message. No credentials, provider payloads or private data are copied into notification text.
8. **Recovery is per owner.** After process death/restart, Android restores its encrypted tasks and re-establishes only reminders; it does not infer a missing execution job from task text. TaskEngine/Scheduler recover their own durable jobs using leases, idempotency and existing reconciliation rules; the Android adapter never replays an effect just because a user task remains open.
9. **Authority and audit remain bounded.** Android Tasks has no capability authority. A future bridge may request only actions already allowed by the existing P8/Gate C policy for that exact request; this proposal cannot grant, widen, or persist authority. Creation, approval, stop request, result and reconciliation would need auditable, redacted evidence. Model-generated suggestions require explicit user review.
10. **Deletion/Forget/retention are not cascades.** Deleting/forgetting an Android task removes Android-owned data and reminders under the existing retention rules; it does not silently delete or rewrite the execution journal/receipt. Conversely, Rust job deletion does not erase the user's task. Any linked-record retention, erasure, or audit exception requires a separate Owner-approved contract.

## Acceptance boundary

This proposal is intentionally disabled. Before any adapter is implemented, Owner review must resolve the relation-store owner/schema, exact user approval UX, idempotency key and retry semantics, stop/expiry behavior for in-flight work, result/receipt disclosure, deletion/Forget retention, authorization and audit fields. Until then there must be no Android-to-Rust job enqueue path, no automatic status synchronization and no external effects. Synthetic state-transition tests may validate a future disabled adapter only after the contract is accepted; they cannot authorize production execution.

## Source contracts

- `android/app/src/main/java/app/serea/android/tasks/TaskModels.kt` and `TaskRepository.kt`
- `crates/serea-protocol/src/ids.rs` (Rust `tsk_` + ULID identifier contract)
- `docs/protocols/02-task-protocol.md` and `docs/decisions/ADR-0004-assistant-task-distinct-from-goal.md`
- `docs/decisions/ADR-0008-event-driven-durable-scheduler.md`
- `docs/plans/P2F-task-engine-review-and-closure.md`
