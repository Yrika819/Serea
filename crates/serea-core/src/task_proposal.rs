//! Task-book proposals: propose, ask a person, permit once, record the result.
//!
//! These are the Core side of the line conversation → proposal → approval →
//! task book (`docs/plans/2026-12-30-task-proposal-approval-stages.md`). Three
//! operations exist, adding, completing and changing one task of the Android
//! task book, and each always needs a human decision. Core permits it once and
//! records what the device reports; it never performs it. Approval, the permit
//! and the report name the operation again, and another one is refused.
//!
//! The attempt starts when the permit is issued. Until the device reports
//! success, or confirms that nothing was written, the result is unknown and no
//! second permit is ever issued.
//!
//! A proposal that was never permitted can be withdrawn by the host, which is
//! not a decision of the person. A restarted host asks [`TaskProposals::unfinished`]
//! what is left and keeps no list of its own.
//!
//! Core never receives the task's title, description, due date or any other
//! content. The host keeps them and hands over only a proposal id, the
//! operation and a content digest. The host must mix a fresh random value per
//! proposal into that digest, so that a short title cannot be guessed from it.
//! Core treats the digest as opaque.

use std::collections::{BTreeMap, HashMap};
use std::sync::Arc;

use serde_json::{Map, Value, json};
use serea_capability::{
    CapabilityAvailabilitySnapshotV1, CapabilityManifestV1, CapabilityRegistry,
    CapabilitySchemaCatalogV1, ClassifiedArgumentsV1, HostEligibility, ManifestEntryV1,
    PreparedActionV1, ProviderRegistry,
};
use serea_event_bus::ApprovalLifecycleKindV1;
use serea_policy::{
    ApprovalActionSetV1, ApprovalActionV1, ApprovalAuthenticationError,
    ApprovalAuthenticationStrengthV1, ApprovalAuthenticationVerifier, ApprovalPrincipalV1,
    ApprovalRequestDraftV1, ApprovalRequestV1, ApprovalResponseCandidateV1,
    ApprovalResponseDecisionV1, AuthenticatedApprovalResponseV1, PolicyDecision, PolicyRule,
    RuleDecision, RuleMatch, SafeApprovalSummaryV1,
};
use serea_protocol::provider::CapabilityProvider;
use serea_protocol::{
    ActionError, ActionErrorKind, ActionRequest, ActionResult, ActorId, ActorKind, ApprovalId,
    AttemptBudget, Authorization, BlockedReason, CapabilityDescriptor, CapabilityDescriptorDraft,
    CapabilityId, CostClass, DataClass, DescriptorDescription, DescriptorTitle, DeviceId, Digest,
    EffectSummary, EpochMillis, ErrorCode, ErrorMessage, FailureReason, GrantId, HostAction,
    IdempotencyKey, IdempotencySupport, JsonSchemaRef, LeaseOwner, ProposalId, ProviderContext,
    ProviderHealth, ProviderId, ProviderReference, ReasonCode, ReceiptId, ReplaySafety,
    RequestedBy, RiskClass, RootRequirement, SemVer, SessionId, SideEffectClass, SideEffectReceipt,
    StepId, StepKind, TaskId, TaskKind, TaskOrigin, TaskOriginKind, TaskState, TaskTitle,
    Timestamp, digest_of,
};
use serea_scheduler::{ScheduleError, Scheduler};
use serea_storage::{
    ApprovalRequestState, ApprovalRequestStatus, ApprovalResponseStorageOutcome, BlobRef,
    GrantConsumptionOutcome, PolicyActorClass, Store, StoreError,
};
use serea_task_engine::{
    CapabilityPlanStep, EngineError, ExecutionAuthority, MixedCapabilityPlanStep, NewTask,
    StepFailure, StepOutcome, StepRecord, TaskEngine, TaskRecord, TransitionContext,
};
use sha2::{Digest as _, Sha256};

use crate::{Core, FixedClock};

/// The capability of a proposal to add a task.
pub const TASK_PROPOSAL_CAPABILITY: &str = "device.tasks.create";
/// The capability of a proposal to complete a task.
pub const TASK_COMPLETE_CAPABILITY: &str = "device.task_completion.write";
/// The capability of a proposal to change a task.
pub const TASK_UPDATE_CAPABILITY: &str = "device.tasks.write";
/// How long a proposal waits for a decision. The bound is inclusive: a proposal
/// is expired at the instant `expires_at`. This is the policy crate's maximum
/// approval lifetime of thirty minutes.
pub const TASK_PROPOSAL_LIFETIME_MS: i64 = 30 * 60 * 1000;
/// The time an approval always leaves for execution. Approval closes this long
/// before the expiry.
pub const TASK_PROPOSAL_EXECUTION_WINDOW_MS: i64 = 10 * 60 * 1000;
/// The most entries one [`TaskProposals::unfinished`] call returns.
pub const TASK_PROPOSAL_LIST_LIMIT: u16 = 64;

const PROVIDER: &str = "device";
const INPUT_SCHEMA: &str = "https://serea.local/schemas/task-book-add-input.json";
const COMPLETE_INPUT_SCHEMA: &str = "https://serea.local/schemas/task-book-complete-input.json";
const UPDATE_INPUT_SCHEMA: &str = "https://serea.local/schemas/task-book-update-input.json";
const OUTPUT_SCHEMA: &str = "https://serea.local/schemas/task-book-add-output.json";
const INPUT_SCHEMA_DOCUMENT: &str = r#"{"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":false,"required":["content_digest","operation","proposal_id"],"properties":{"content_digest":{"type":"string","maxLength":71},"operation":{"type":"string","maxLength":8,"enum":["ADD_TASK"]},"proposal_id":{"type":"string","maxLength":31}}}"#;
const COMPLETE_INPUT_SCHEMA_DOCUMENT: &str = r#"{"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":false,"required":["content_digest","operation","proposal_id"],"properties":{"content_digest":{"type":"string","maxLength":71},"operation":{"type":"string","maxLength":13,"enum":["COMPLETE_TASK"]},"proposal_id":{"type":"string","maxLength":31}}}"#;
const UPDATE_INPUT_SCHEMA_DOCUMENT: &str = r#"{"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":false,"required":["content_digest","operation","proposal_id"],"properties":{"content_digest":{"type":"string","maxLength":71},"operation":{"type":"string","maxLength":11,"enum":["UPDATE_TASK"]},"proposal_id":{"type":"string","maxLength":31}}}"#;
const OUTPUT_SCHEMA_DOCUMENT: &str = r#"{"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":false,"properties":{"recorded":{"type":"boolean"}}}"#;
const PERMIT_OWNER: &str = "task-proposal-permit";
// Recorded as who cancelled the Task: the host, never the person.
const WITHDRAWN_BY: &str = "SYSTEM";
const APPLIED_RESULT: &[u8] = br#"{"recorded":true}"#;
const NOT_APPLIED_CODE: &str = "TASK_BOOK_WRITE_NOT_APPLIED";
const NOT_APPLIED_MESSAGE: &str = "The device confirmed that nothing was written";
const CONSUMER: &str = "task-proposal";
const CONSUMER_LEASE_MS: i64 = 120_000;
/// Bounds one settle pass to 64 event pages; a longer backlog is finished by a
/// later call.
const MAX_SETTLE_PAGES: u16 = 64;

/// The operation a proposal asks for. Each has its own capability, and each
/// needs a person's approval and gets one permit.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TaskProposalOperation {
    /// Add one task to the Android task book.
    AddTask,
    /// Mark one open task of the task book as done.
    CompleteTask,
    /// Change the title or the due date of one open task.
    UpdateTask,
}

/// Fixed text only: these reach durable rows and audit records.
struct OperationText {
    wire_name: &'static str,
    capability: &'static str,
    input_schema: &'static str,
    input_schema_document: &'static str,
    /// The title of the proposal's Task and of its approval summary.
    title: &'static str,
    description: &'static str,
    applied: &'static str,
}

const ADD_TEXT: OperationText = OperationText {
    wire_name: "ADD_TASK",
    capability: TASK_PROPOSAL_CAPABILITY,
    input_schema: INPUT_SCHEMA,
    input_schema_document: INPUT_SCHEMA_DOCUMENT,
    title: "Add one task to the task book",
    description: "Add one task, kept by the device, after a person approves it",
    applied: "Added one task to the task book",
};
const COMPLETE_TEXT: OperationText = OperationText {
    wire_name: "COMPLETE_TASK",
    capability: TASK_COMPLETE_CAPABILITY,
    input_schema: COMPLETE_INPUT_SCHEMA,
    input_schema_document: COMPLETE_INPUT_SCHEMA_DOCUMENT,
    title: "Complete one task in the task book",
    description: "Complete one task, kept by the device, after a person approves it",
    applied: "Completed one task in the task book",
};
const UPDATE_TEXT: OperationText = OperationText {
    wire_name: "UPDATE_TASK",
    capability: TASK_UPDATE_CAPABILITY,
    input_schema: UPDATE_INPUT_SCHEMA,
    input_schema_document: UPDATE_INPUT_SCHEMA_DOCUMENT,
    title: "Change one task in the task book",
    description: "Change one task, kept by the device, after a person approves it",
    applied: "Changed one task in the task book",
};

impl TaskProposalOperation {
    const ALL: [Self; 3] = [Self::AddTask, Self::CompleteTask, Self::UpdateTask];

    const fn text(self) -> &'static OperationText {
        match self {
            Self::AddTask => &ADD_TEXT,
            Self::CompleteTask => &COMPLETE_TEXT,
            Self::UpdateTask => &UPDATE_TEXT,
        }
    }
}

/// Everything Core learns about a proposed task.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TaskProposal {
    /// Host-minted identity of this proposal.
    pub proposal_id: ProposalId,
    /// Requested operation.
    pub operation: TaskProposalOperation,
    /// Salted digest of the content the host keeps.
    pub content_digest: Digest,
}

/// Where a proposal stands.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TaskProposalState {
    /// Waiting for a decision.
    Pending,
    /// A person approved it. Execution still needs [`TaskProposals::permit`].
    Approved,
    /// A person denied it.
    Denied,
    /// It reached its expiry without a decision.
    Expired,
    /// The host ended it before any permit. It can be neither approved nor
    /// permitted, and nothing says that a person denied it.
    Withdrawn,
}

/// Durable facts about one proposal.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TaskProposalStatus {
    /// Recorded decision.
    pub state: TaskProposalState,
    /// Inclusive expiry instant.
    pub expires_at: EpochMillis,
    /// Approval is refused from this instant on, so that an approval always
    /// leaves [`TASK_PROPOSAL_EXECUTION_WINDOW_MS`] to execute.
    pub approve_before: EpochMillis,
    /// Whether the underlying Task has followed the decision. A decision is
    /// durable even while this is `false`; repeating the call catches up.
    pub task_settled: bool,
    /// `None` until a permit is issued.
    pub result: Option<TaskProposalResult>,
}

/// What is known about a permitted operation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TaskProposalResult {
    /// The device wrote the task.
    Succeeded,
    /// The device confirmed that it wrote nothing. Never report this on a
    /// guess: anything unconfirmed is [`Self::Unknown`].
    Failed,
    /// Permitted and not confirmed either way.
    Unknown,
}

/// A proposal that still needs something from the host.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UnfinishedTaskProposal {
    /// Identity of the proposal.
    pub proposal_id: ProposalId,
    /// [`TaskProposalState::Pending`] or [`TaskProposalState::Approved`].
    pub state: TaskProposalState,
    /// Operation stored with the proposal. Absent with the digest.
    pub operation: Option<TaskProposalOperation>,
    /// Digest stored with the proposal. `None` only when the proposal was
    /// interrupted before its content reached the Task.
    pub content_digest: Option<Digest>,
    /// Inclusive expiry instant.
    pub expires_at: EpochMillis,
    /// `None` before a permit, [`TaskProposalResult::Unknown`] after one.
    pub result: Option<TaskProposalResult>,
}

/// The one-time permission to carry out the proposed operation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TaskProposalPermit {
    /// The proposal this permits.
    pub proposal_id: ProposalId,
    /// The permitted operation.
    pub operation: TaskProposalOperation,
    /// Digest of the only content this permits.
    pub content_digest: Digest,
    /// Key the device records with its write, so that it can answer later
    /// whether the write happened.
    pub idempotency_key: IdempotencyKey,
    /// The device must not start writing at or after this instant.
    pub expires_at: EpochMillis,
}

/// The person's authenticated surface answering a proposal.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TaskProposalResponder {
    /// Device the answer came from.
    pub device_id: DeviceId,
    /// Session the answer came from.
    pub session_id: SessionId,
}

/// Host port that confirms the responder is a current, paired session. Core has
/// no way to check this itself and never assumes it.
pub trait TaskProposalAuthenticator {
    /// Returns `true` only for a verified responder.
    fn verify(&self, responder: &TaskProposalResponder) -> bool;
}

/// Why a proposal call was refused. No variant carries caller input.
#[derive(Debug)]
pub enum TaskProposalError {
    /// [`TaskProposals::enable`] has not run on this store.
    NotEnabled,
    /// Another capability registry generation is active and is left untouched.
    RegistryInUse,
    /// No proposal with this id exists.
    NotFound,
    /// The id already names a proposal with a different content digest.
    Conflict,
    /// The content digest does not match the proposal.
    DigestMismatch,
    /// The proposal already has the opposite decision.
    AlreadyDecided,
    /// Too little time is left to execute after an approval.
    TooLateToApprove,
    /// No person approved the proposal yet.
    NotApproved,
    /// The task has not followed the recorded decision yet; try again.
    NotSettled,
    /// The one permit was already issued. It is never issued again.
    AlreadyPermitted,
    /// No permit was issued, so there is no result to record.
    NotPermitted,
    /// The opposite result is already recorded.
    ResultConflict,
    /// The proposal expired.
    Expired,
    /// The proposal was withdrawn by the host.
    Withdrawn,
    /// The responder was not verified.
    NotAuthenticated,
    /// Policy or lifecycle rules refused the call.
    Refused,
    /// Durable storage failed or refused.
    Storage(StoreError),
    /// Task Engine refused.
    TaskEngine(EngineError),
}

impl std::fmt::Display for TaskProposalError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::NotEnabled => "task proposals are not enabled",
            Self::RegistryInUse => "another capability registry is active",
            Self::NotFound => "task proposal not found",
            Self::Conflict => "task proposal id is already in use",
            Self::DigestMismatch => "task proposal content digest does not match",
            Self::AlreadyDecided => "task proposal already has a different decision",
            Self::TooLateToApprove => "task proposal can no longer be approved",
            Self::NotApproved => "task proposal is not approved",
            Self::NotSettled => "task proposal decision is not applied to its task yet",
            Self::AlreadyPermitted => "task proposal permit was already issued",
            Self::NotPermitted => "task proposal has no permit",
            Self::ResultConflict => "task proposal already has a different result",
            Self::Expired => "task proposal expired",
            Self::Withdrawn => "task proposal was withdrawn",
            Self::NotAuthenticated => "task proposal responder was not verified",
            Self::Refused => "task proposal was refused",
            Self::Storage(_) => "task proposal storage failed",
            Self::TaskEngine(_) => "task proposal task operation failed",
        })
    }
}

impl std::error::Error for TaskProposalError {}

impl From<StoreError> for TaskProposalError {
    fn from(error: StoreError) -> Self {
        Self::Storage(error)
    }
}

impl From<EngineError> for TaskProposalError {
    fn from(error: EngineError) -> Self {
        Self::TaskEngine(error)
    }
}

/// The task-proposal port of an open [`Core`].
pub struct TaskProposals<'a> {
    core: &'a mut Core,
}

impl Core {
    /// Borrows the narrow task-proposal port.
    pub fn task_proposals(&mut self) -> TaskProposals<'_> {
        TaskProposals { core: self }
    }
}

impl TaskProposals<'_> {
    /// Installs the capabilities and, only when the store has no policy at
    /// all, a policy that requires approval. Safe to repeat. The registry this
    /// window installed while it could only add a task is updated to this one.
    /// Any other capability registry, and any policy, is never replaced.
    pub fn enable(&mut self, now: EpochMillis) -> Result<(), TaskProposalError> {
        let contract = Contract::build()?;
        let store = &self.core.store;
        let events = &self.core.events;
        if let Some(current) = CapabilityRegistry::current_generation(store)?
            && current.manifest_digest() != contract.manifest.digest()
        {
            let previous = Contract::add_only()?;
            if current.manifest_digest() != previous.manifest.digest()
                || current.schema_catalog_digest() != previous.manifest.catalog_digest()
            {
                return Err(TaskProposalError::RegistryInUse);
            }
            // Reusing it checks every stored member and default against it.
            serea_capability::install(store, events, &previous.manifest, &previous.registry, now)
                .map_err(|_| TaskProposalError::Refused)?;
        }
        serea_capability::install(store, events, &contract.manifest, &contract.registry, now)
            .map_err(|_| TaskProposalError::Refused)?;
        // Approval does not depend on this rule: every descriptor itself
        // requires DEVICE_USER authorization, which no Allow rule can lower.
        if serea_policy::load_active_revision(store)
            .map_err(|_| TaskProposalError::Refused)?
            .is_none()
        {
            let rule = PolicyRule::new(
                "require_task_book_approval",
                100,
                true,
                RuleMatch {
                    capability_id: Some(
                        contract
                            .of(TaskProposalOperation::AddTask)?
                            .capability_id
                            .clone(),
                    ),
                    ..Default::default()
                },
                RuleDecision::RequireApproval,
            )
            .map_err(|_| TaskProposalError::Refused)?;
            let prepared = serea_policy::prepare_revision(
                store,
                vec![rule],
                now,
                PolicyActorClass::Host,
                actor("serea-core")?,
                ReasonCode::new("TASK_PROPOSAL_ENABLE").map_err(|_| TaskProposalError::Refused)?,
            )
            .map_err(|_| TaskProposalError::Refused)?;
            serea_policy::activate_revision(store, events, &prepared, now, version()?)
                .map_err(|_| TaskProposalError::Refused)?;
        }
        Ok(())
    }

    /// Records a proposal and leaves it waiting for a decision. Repeating the
    /// same proposal returns its status; the same id with another digest is a
    /// [`TaskProposalError::Conflict`]. A call interrupted before the approval
    /// request was raised is completed by repeating it.
    pub fn propose(
        &mut self,
        proposal: &TaskProposal,
        now: EpochMillis,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        let ids = Ids::derive(&proposal.proposal_id)?;
        let (contract, snapshot) = self.snapshot()?;
        let prepared = prepare(&contract, &snapshot, &ids, proposal)?;
        if let Some(request) = self.core.store.approval_request_state(&ids.approval)? {
            self.require_same_content(&ids, &prepared, TaskProposalError::Conflict)?;
            return self.describe(&request);
        }
        let actor_id = actor("serea-core")?;
        let actor_version = version()?;
        let context = TransitionContext {
            actor_kind: ActorKind::Host,
            actor_id: &actor_id,
            actor_version: &actor_version,
            causation_id: None,
        };

        let mut record = match self.core.tasks.load(ids.task.clone()) {
            Ok(record) => record,
            Err(EngineError::TaskNotFound) => self
                .core
                .tasks
                .create_task(new_task(&ids, proposal.operation, now)?, &context)?,
            Err(error) => return Err(error.into()),
        };
        if record.task.state == TaskState::Cancelled {
            return Err(TaskProposalError::Withdrawn);
        }
        // An interrupted call of another operation left this Task.
        if record.task.title.as_str() != proposal.operation.text().title {
            return Err(TaskProposalError::Conflict);
        }
        if record.task.state == TaskState::Received {
            record = self.core.tasks.start_planning(
                ids.task.clone(),
                TaskState::Received,
                record.plan_revision,
                now,
                &context,
            )?;
        }
        if record.task.state == TaskState::Planning {
            self.core.tasks.create_mixed_capability_plan(
                &snapshot,
                ids.task.clone(),
                vec![
                    MixedCapabilityPlanStep::ApprovalGate {
                        step_id: ids.gate.clone(),
                        sequence: 1,
                        actions: vec![ids.action.clone()],
                    },
                    MixedCapabilityPlanStep::Capability(CapabilityPlanStep {
                        step_id: ids.action.clone(),
                        sequence: 2,
                        capability_id: contract.of(proposal.operation)?.capability_id.clone(),
                        arguments: arguments(proposal),
                        requested_by: RequestedBy::Model,
                    }),
                ],
                now,
                &context,
            )?;
        }
        self.require_same_content(&ids, &prepared, TaskProposalError::Conflict)?;
        self.require_current_registry(&ids, prepared.generation_id())?;

        let evaluation = self.core.tasks.evaluate_prepared_action(&prepared)?;
        if !matches!(evaluation.decision, PolicyDecision::RequireApproval(_)) {
            return Err(TaskProposalError::Refused);
        }
        let expires_at = after(now, TASK_PROPOSAL_LIFETIME_MS)?;
        let request = approval_request(
            &contract,
            &ids,
            proposal.operation,
            &RequestFacts {
                plan_revision: evaluation.evidence.input_facts().plan_revision,
                generation_id: prepared.generation_id(),
                arguments_digest: prepared.arguments_digest().clone(),
                raised_at: now,
                expires_at,
                policy_revision: evaluation.evidence.policy_revision_id(),
            },
        )?;
        self.core
            .tasks
            .request_approval(request, &[evaluation.evidence], now, &context)?;
        self.require_status(&ids)
    }

    /// Reads a proposal. `None` means no approval request was ever raised for
    /// this id. Reading never changes anything, so an overdue proposal stays
    /// `Pending` until [`Self::expire`] or a decision call records the expiry.
    pub fn status(
        &self,
        proposal_id: &ProposalId,
    ) -> Result<Option<TaskProposalStatus>, TaskProposalError> {
        let ids = Ids::derive(proposal_id)?;
        self.core
            .store
            .approval_request_state(&ids.approval)?
            .map(|request| self.describe(&request))
            .transpose()
    }

    /// Records a person's approval of exactly the operation and content they
    /// were shown. Repeating an approval creates no second grant.
    pub fn approve(
        &mut self,
        proposal: &TaskProposal,
        responder: &TaskProposalResponder,
        authenticator: &dyn TaskProposalAuthenticator,
        now: EpochMillis,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        let ids = Ids::derive(&proposal.proposal_id)?;
        let authenticated = authenticate(
            &ids,
            ApprovalResponseDecisionV1::Grant,
            responder,
            authenticator,
            now,
        )?;
        let request = self.require_request(&ids)?;
        let (contract, snapshot) = self.snapshot()?;
        let prepared = prepare(&contract, &snapshot, &ids, proposal)?;
        self.require_same_content(&ids, &prepared, TaskProposalError::DigestMismatch)?;
        self.require_current_registry(&ids, prepared.generation_id())?;
        self.decide(
            &ids,
            &request,
            ApprovalResponseDecisionV1::Grant,
            authenticated,
            now,
        )
    }

    /// Records a person's denial.
    pub fn deny(
        &mut self,
        proposal_id: &ProposalId,
        responder: &TaskProposalResponder,
        authenticator: &dyn TaskProposalAuthenticator,
        now: EpochMillis,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        let ids = Ids::derive(proposal_id)?;
        let authenticated = authenticate(
            &ids,
            ApprovalResponseDecisionV1::Deny,
            responder,
            authenticator,
            now,
        )?;
        let request = self.require_request(&ids)?;
        self.decide(
            &ids,
            &request,
            ApprovalResponseDecisionV1::Deny,
            authenticated,
            now,
        )
    }

    /// Records the expiry of an overdue, undecided proposal. Any other
    /// proposal is returned as it is.
    pub fn expire(
        &mut self,
        proposal_id: &ProposalId,
        now: EpochMillis,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        let ids = Ids::derive(proposal_id)?;
        let request = self.require_request(&ids)?;
        if self.is_withdrawn(&request)? {
            return self.describe(&request);
        }
        if request.status == ApprovalRequestStatus::Pending && now >= request.expires_at {
            let event = self.core.events.draft_approval_lifecycle(
                ApprovalLifecycleKindV1::Expired,
                &ids.approval,
                &ids.task,
                &ids.action,
                ActorKind::Host,
                actor("serea-core")?,
                version()?,
                now,
            )?;
            self.core
                .store
                .expire_approval_request(&ids.approval, now, event)?;
        }
        self.settle(&ids, now);
        self.require_status(&ids)
    }

    /// Ends a proposal that was never permitted, for the host's own reasons: a
    /// closed review, a restart, or a permit that could not be had. It cancels
    /// the Task through Task Engine, leaves the recorded decision untouched and
    /// is safe to repeat. A proposal that was denied or that expired stays as
    /// recorded. After a permit it is refused, because a write may have begun.
    pub fn withdraw(
        &mut self,
        proposal_id: &ProposalId,
        responder: &TaskProposalResponder,
        authenticator: &dyn TaskProposalAuthenticator,
        now: EpochMillis,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        require_responder(responder, authenticator)?;
        let ids = Ids::derive(proposal_id)?;
        let record = match self.core.tasks.load(ids.task.clone()) {
            Ok(record) => record,
            Err(EngineError::TaskNotFound) => return Err(TaskProposalError::NotFound),
            Err(error) => return Err(error.into()),
        };
        if !is_proposal_task(
            record.task.title.as_str(),
            record.steps.iter().map(|item| &item.step.step_id),
            &ids,
        ) {
            return Err(TaskProposalError::NotFound);
        }
        let request = self.core.store.approval_request_state(&ids.approval)?;
        if let Some(request) = &request
            && matches!(
                request.status,
                ApprovalRequestStatus::Denied | ApprovalRequestStatus::Expired
            )
        {
            self.settle(&ids, now);
            return self.describe(request);
        }
        if record
            .steps
            .iter()
            .any(|item| item.step.step_id == ids.action && item.step.status.as_str() != "PLANNED")
        {
            return Err(TaskProposalError::AlreadyPermitted);
        }
        match record.task.state {
            TaskState::Cancelled => {}
            TaskState::Completed | TaskState::Failed => return Err(TaskProposalError::Refused),
            _ => {
                let actor_id = actor("serea-core")?;
                let actor_version = version()?;
                let by =
                    TaskOriginKind::new(WITHDRAWN_BY).map_err(|_| TaskProposalError::Refused)?;
                self.core.tasks.cancel(
                    ids.task.clone(),
                    by,
                    now,
                    &host_context(&actor_id, &actor_version),
                )?;
            }
        }
        match request {
            Some(request) => self.describe(&request),
            // Interrupted before the person was ever asked.
            None => {
                let expires_at = self.unraised_expiry(&ids)?;
                Ok(TaskProposalStatus {
                    state: TaskProposalState::Withdrawn,
                    expires_at,
                    approve_before: after(expires_at, -TASK_PROPOSAL_EXECUTION_WINDOW_MS)?,
                    task_settled: true,
                    result: None,
                })
            }
        }
    }

    /// Lists, in proposal-id order, what a host still has to settle: waiting for
    /// a decision, approved without a permit, and permitted with an unknown
    /// result. Pass the last id of a page as `after` to read the next one. At
    /// most [`TASK_PROPOSAL_LIST_LIMIT`] entries are returned. Nothing changes.
    pub fn unfinished(
        &self,
        after: Option<&ProposalId>,
        limit: u16,
    ) -> Result<Vec<UnfinishedTaskProposal>, TaskProposalError> {
        let limit = usize::from(limit.clamp(1, TASK_PROPOSAL_LIST_LIMIT));
        let after = after.map(Ids::derive).transpose()?.map(|ids| ids.task);
        let tasks = self
            .core
            .store
            .transact(|tx| tx.recovery_pass(|pass| pass.recovery_tasks()))?;
        let mut found = Vec::new();
        for task_id in tasks {
            if after
                .as_ref()
                .is_some_and(|after| task_id.as_str() <= after.as_str())
            {
                continue;
            }
            if let Some(entry) = self.unfinished_entry(&task_id)? {
                found.push(entry);
                if found.len() == limit {
                    break;
                }
            }
        }
        Ok(found)
    }

    fn unfinished_entry(
        &self,
        task_id: &TaskId,
    ) -> Result<Option<UnfinishedTaskProposal>, TaskProposalError> {
        let record = self.core.store.load_task(task_id)?;
        if matches!(
            record.task.state,
            TaskState::Completed | TaskState::Failed | TaskState::Cancelled
        ) {
            return Ok(None);
        }
        let proposal_id = task_id
            .as_str()
            .strip_prefix("tsk_")
            .and_then(|body| ProposalId::new(format!("{}{body}", ProposalId::PREFIX)).ok())
            .ok_or(TaskProposalError::Refused)?;
        let ids = Ids::derive(&proposal_id)?;
        if !is_proposal_task(
            record.task.title.as_str(),
            record.steps.iter().map(|item| &item.step.step_id),
            &ids,
        ) {
            return Ok(None);
        }
        let action = record
            .steps
            .iter()
            .find(|item| item.step.step_id == ids.action);
        let request = self.core.store.approval_request_state(&ids.approval)?;
        let (state, expires_at, result) = match request {
            None => (
                TaskProposalState::Pending,
                self.unraised_expiry(&ids)?,
                None,
            ),
            Some(request) => match request.status {
                ApprovalRequestStatus::Pending => {
                    (TaskProposalState::Pending, request.expires_at, None)
                }
                ApprovalRequestStatus::Approved => {
                    let result = match action.map(|item| item.step.status.as_str()) {
                        Some("EXECUTING") => Some(TaskProposalResult::Unknown),
                        Some("SUCCEEDED" | "FAILED") => return Ok(None),
                        _ => None,
                    };
                    (TaskProposalState::Approved, request.expires_at, result)
                }
                ApprovalRequestStatus::Denied | ApprovalRequestStatus::Expired => return Ok(None),
            },
        };
        let content = action
            .map(|item| self.stored_content(&item.step.input_digest))
            .transpose()?;
        let (operation, content_digest) = content.unzip();
        Ok(Some(UnfinishedTaskProposal {
            proposal_id,
            state,
            operation,
            content_digest,
            expires_at,
            result,
        }))
    }

    /// Reads the operation and digest back from the arguments Core stored with
    /// the step.
    fn stored_content(
        &self,
        input_digest: &Digest,
    ) -> Result<(TaskProposalOperation, Digest), TaskProposalError> {
        let blob = BlobRef::new(input_digest.clone(), DataClass::Personal);
        let bytes = self.core.store.transact(|tx| tx.get_blob(&blob))?;
        let value: Value =
            serde_json::from_slice(&bytes).map_err(|_| TaskProposalError::Refused)?;
        let field = |name: &str| value.get(name).and_then(Value::as_str);
        let operation = field("operation")
            .and_then(|name| {
                TaskProposalOperation::ALL
                    .into_iter()
                    .find(|operation| operation.text().wire_name == name)
            })
            .ok_or(TaskProposalError::Refused)?;
        let digest = field("content_digest")
            .and_then(|digest| Digest::new(digest.to_owned()).ok())
            .ok_or(TaskProposalError::Refused)?;
        Ok((operation, digest))
    }

    fn stored_operation(&self, ids: &Ids) -> Result<TaskProposalOperation, TaskProposalError> {
        Ok(self.stored_content(&self.stored_arguments_digest(ids)?)?.0)
    }

    /// A proposal made under an earlier registry is only settled: it is neither
    /// approved nor permitted under this one.
    fn require_current_registry(
        &self,
        ids: &Ids,
        generation_id: i64,
    ) -> Result<(), TaskProposalError> {
        if self.core.store.get_task_registry_generation(&ids.task)? == Some(generation_id) {
            Ok(())
        } else {
            Err(TaskProposalError::Refused)
        }
    }

    /// The expiry a proposal would have had, for one whose request was never raised.
    fn unraised_expiry(&self, ids: &Ids) -> Result<EpochMillis, TaskProposalError> {
        let created = self.core.store.load_task(&ids.task)?.task.created_at;
        after(created.to_epoch_millis(), TASK_PROPOSAL_LIFETIME_MS)
    }

    fn is_withdrawn(&self, request: &ApprovalRequestState) -> Result<bool, TaskProposalError> {
        Ok(matches!(
            request.status,
            ApprovalRequestStatus::Pending | ApprovalRequestStatus::Approved
        ) && self.core.store.load_task(&request.task_id)?.task.state == TaskState::Cancelled)
    }

    /// Issues the one permit for an approved proposal. Spending the approval
    /// and starting the attempt are one transaction, after the responder, the
    /// content, the expiry, the policy, the capability registration and the
    /// task are checked again. A policy activated since the proposal was made
    /// refuses the permit, and a denial by current policy always wins.
    pub fn permit(
        &mut self,
        proposal: &TaskProposal,
        responder: &TaskProposalResponder,
        authenticator: &dyn TaskProposalAuthenticator,
        now: EpochMillis,
    ) -> Result<TaskProposalPermit, TaskProposalError> {
        let TaskProposal {
            proposal_id,
            operation,
            content_digest,
        } = proposal;
        let operation = *operation;
        require_responder(responder, authenticator)?;
        let ids = Ids::derive(proposal_id)?;
        let request = self.require_request(&ids)?;
        self.require_reported_content(&ids, operation, content_digest)?;
        if self.is_withdrawn(&request)? {
            return Err(TaskProposalError::Withdrawn);
        }
        match request.status {
            ApprovalRequestStatus::Approved => {}
            ApprovalRequestStatus::Pending => return Err(TaskProposalError::NotApproved),
            ApprovalRequestStatus::Denied => return Err(TaskProposalError::AlreadyDecided),
            ApprovalRequestStatus::Expired => return Err(TaskProposalError::Expired),
        }
        self.settle(&ids, now);
        let (task_state, action) = self.action_step(&ids)?;
        if action.step.status.as_str() != "PLANNED" {
            return Err(TaskProposalError::AlreadyPermitted);
        }
        if now >= request.expires_at {
            return Err(TaskProposalError::Expired);
        }
        match task_state {
            TaskState::Ready => {}
            TaskState::WaitingApproval => return Err(TaskProposalError::NotSettled),
            _ => return Err(TaskProposalError::Refused),
        }
        let idempotency_key = action
            .step
            .idempotency_key
            .clone()
            .ok_or(TaskProposalError::Refused)?;

        let (contract, snapshot) = self.snapshot()?;
        let prepared = prepare(&contract, &snapshot, &ids, proposal)?;
        self.require_current_registry(&ids, prepared.generation_id())?;
        let evaluation = self.core.tasks.evaluate_prepared_action(&prepared)?;
        // The grant satisfies a requirement for approval and nothing else.
        if !matches!(evaluation.decision, PolicyDecision::RequireApproval(_))
            || evaluation.evidence.policy_revision_id() != self.proposal_policy_revision(&ids)?
        {
            return Err(TaskProposalError::Refused);
        }
        let authority = ExecutionAuthority {
            grant_id: &ids.grant,
            policy_revision_id: evaluation.evidence.policy_revision_id(),
            policy_rules_digest: evaluation.evidence.policy_rules_digest(),
            capability_id: &contract.of(operation)?.capability_id,
            generation_id: prepared.generation_id(),
        };
        let actor_id = actor("serea-core")?;
        let actor_version = version()?;
        let context = host_context(&actor_id, &actor_version);
        let owner = permit_owner()?;
        match self.core.tasks.start_granted_step(
            &authority,
            ids.task.clone(),
            ids.action.clone(),
            owner,
            now,
            request.expires_at,
            &context,
        )? {
            GrantConsumptionOutcome::Consumed { .. } => Ok(TaskProposalPermit {
                proposal_id: proposal_id.clone(),
                operation,
                content_digest: content_digest.clone(),
                idempotency_key,
                expires_at: request.expires_at,
            }),
            GrantConsumptionOutcome::AlreadyConsumed | GrantConsumptionOutcome::Exhausted => {
                Err(TaskProposalError::AlreadyPermitted)
            }
            GrantConsumptionOutcome::Expired => Err(TaskProposalError::Expired),
            GrantConsumptionOutcome::Revoked => Err(TaskProposalError::Refused),
        }
    }

    /// Records what the device reports for a permitted proposal. It works after
    /// a restart and after the expiry, because the write may already have
    /// happened. Repeating a report changes nothing; a success and a failure
    /// never replace each other; an unknown report never replaces either.
    pub fn record_result(
        &mut self,
        proposal: &TaskProposal,
        result: TaskProposalResult,
        responder: &TaskProposalResponder,
        authenticator: &dyn TaskProposalAuthenticator,
        now: EpochMillis,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        let TaskProposal {
            proposal_id,
            operation,
            content_digest,
        } = proposal;
        let operation = *operation;
        require_responder(responder, authenticator)?;
        let ids = Ids::derive(proposal_id)?;
        let request = self.require_request(&ids)?;
        self.require_reported_content(&ids, operation, content_digest)?;
        if request.status != ApprovalRequestStatus::Approved {
            return Err(TaskProposalError::NotPermitted);
        }
        let (task_state, action) = self.action_step(&ids)?;
        match action.step.status.as_str() {
            "EXECUTING" => {}
            "SUCCEEDED" | "FAILED" => return self.same_result(&ids, result),
            _ => return Err(TaskProposalError::NotPermitted),
        }
        let actor_id = actor("serea-core")?;
        let actor_version = version()?;
        let context = host_context(&actor_id, &actor_version);
        let owner = permit_owner()?;
        let written = match result {
            TaskProposalResult::Unknown => {
                // Recovery may have recorded this already.
                if task_state == TaskState::Executing {
                    self.core
                        .tasks
                        .block(
                            ids.task.clone(),
                            TaskState::Executing,
                            BlockedReason::new("NEEDS_RECONCILIATION")
                                .map_err(|_| TaskProposalError::Refused)?,
                            now,
                            &context,
                        )
                        .map(|_| ())
                } else {
                    Ok(())
                }
            }
            TaskProposalResult::Succeeded => {
                let receipt = receipt(&ids, operation, &action, now)?;
                self.core
                    .tasks
                    .record_reconciled_outcome(
                        &ids.task,
                        &ids.action,
                        &owner,
                        StepOutcome::Succeeded {
                            result_json: APPLIED_RESULT,
                            receipt: Some(&receipt),
                        },
                        now,
                        &context,
                    )
                    .map(|_| ())
            }
            TaskProposalResult::Failed => {
                let refused = |_| TaskProposalError::Refused;
                let code = ErrorCode::new(NOT_APPLIED_CODE).map_err(refused)?;
                let message = ErrorMessage::new(NOT_APPLIED_MESSAGE).map_err(refused)?;
                let host_action = HostAction::new("NONE").map_err(refused)?;
                let reason = FailureReason::new(NOT_APPLIED_CODE).map_err(refused)?;
                self.core
                    .tasks
                    .record_reconciled_outcome(
                        &ids.task,
                        &ids.action,
                        &owner,
                        StepOutcome::Failed(StepFailure {
                            kind: ActionErrorKind::ProviderError,
                            code: &code,
                            message: &message,
                            retryable: false,
                            host_action: &host_action,
                            details_json: None,
                            failure_reason: &reason,
                        }),
                        now,
                        &context,
                    )
                    .map(|_| ())
            }
        };
        match written {
            Ok(()) => self.require_status(&ids),
            // Another report may have been recorded in between.
            Err(error) => match self.action_step(&ids)?.1.step.status.as_str() {
                "SUCCEEDED" | "FAILED" => self.same_result(&ids, result),
                _ => Err(error.into()),
            },
        }
    }

    fn same_result(
        &self,
        ids: &Ids,
        reported: TaskProposalResult,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        let status = self.require_status(ids)?;
        if reported == TaskProposalResult::Unknown || status.result == Some(reported) {
            Ok(status)
        } else {
            Err(TaskProposalError::ResultConflict)
        }
    }

    fn decide(
        &mut self,
        ids: &Ids,
        request: &ApprovalRequestState,
        decision: ApprovalResponseDecisionV1,
        authenticated: AuthenticatedApprovalResponseV1,
        now: EpochMillis,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        let grant = decision == ApprovalResponseDecisionV1::Grant;
        if self.is_withdrawn(request)? {
            return Err(TaskProposalError::Withdrawn);
        }
        match request.status {
            ApprovalRequestStatus::Pending => {}
            ApprovalRequestStatus::Approved if grant => return self.settled(ids, now),
            ApprovalRequestStatus::Denied if !grant => return self.settled(ids, now),
            ApprovalRequestStatus::Approved | ApprovalRequestStatus::Denied => {
                return Err(TaskProposalError::AlreadyDecided);
            }
            ApprovalRequestStatus::Expired => return Err(TaskProposalError::Expired),
        }
        if now >= request.expires_at {
            self.expire(&ids.proposal, now)?;
            return Err(TaskProposalError::Expired);
        }
        if grant && now >= approve_before(request)? {
            return Err(TaskProposalError::TooLateToApprove);
        }

        let contract = Contract::build()?;
        let operation = self.stored_operation(ids)?;
        let generation_id = self
            .core
            .store
            .get_task_registry_generation(&ids.task)?
            .ok_or(TaskProposalError::Refused)?;
        let rebuilt = approval_request(
            &contract,
            ids,
            operation,
            &RequestFacts {
                plan_revision: request.plan_revision,
                generation_id,
                arguments_digest: self.stored_arguments_digest(ids)?,
                raised_at: request.raised_at,
                expires_at: request.expires_at,
                policy_revision: self.proposal_policy_revision(ids)?,
            },
        )?;
        let facts = authenticated
            .validate_for(&rebuilt, now)
            .map_err(|_| TaskProposalError::Refused)?;
        let actor_id = actor("user-approval-port")?;
        let event = self.core.events.draft_approval_lifecycle(
            if grant {
                ApprovalLifecycleKindV1::Granted
            } else {
                ApprovalLifecycleKindV1::Denied
            },
            &ids.approval,
            &ids.task,
            &ids.action,
            ActorKind::User,
            actor_id.clone(),
            version()?,
            now,
        )?;
        let draft = facts.storage_draft(grant.then(|| ids.grant.clone()), actor_id);
        match self.core.store.respond_to_approval(draft, event) {
            Ok(ApprovalResponseStorageOutcome::Expired) => Err(TaskProposalError::Expired),
            Ok(_) => self.settled(ids, now),
            Err(StoreError::ApprovalResponseConflict) => Err(TaskProposalError::AlreadyDecided),
            Err(error) => Err(error.into()),
        }
    }

    fn settled(
        &mut self,
        ids: &Ids,
        now: EpochMillis,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        self.settle(ids, now);
        self.require_status(ids)
    }

    /// Lets the Scheduler apply the durable decision to the waiting Task. The
    /// wake is durable, so a failure here (for example another consumer holds
    /// the lease) loses nothing and shows up as `task_settled == false`.
    fn settle(&self, ids: &Ids, now: EpochMillis) {
        if self.is_waiting(ids).unwrap_or(false) {
            let _ = self.apply_wakes(ids, now);
        }
    }

    fn apply_wakes(&self, ids: &Ids, now: EpochMillis) -> Result<(), ScheduleError> {
        let store = Store::open(&self.core.path, &FixedClock(now))?;
        let task_store = Store::open(&self.core.path, &FixedClock(now))?;
        let mut scheduler = Scheduler::new(
            store,
            TaskEngine::new(task_store, self.core.events.clone()),
            self.core.events.clone(),
        );
        let lease_until = after(now, CONSUMER_LEASE_MS).map_err(|_| ScheduleError::Invalid)?;
        let consumer = scheduler.claim_event_consumer(CONSUMER, now, lease_until)?;
        let mut pass = || -> Result<(), ScheduleError> {
            for _ in 0..MAX_SETTLE_PAGES {
                scheduler.replay_host_events(&consumer, now, 64)?;
                scheduler.process_approval_lifecycle_wakes(now, 64)?;
                if !self.is_waiting(ids)? {
                    break;
                }
            }
            Ok(())
        };
        let outcome = pass();
        scheduler.release_event_consumer(&consumer)?;
        outcome
    }

    fn is_waiting(&self, ids: &Ids) -> Result<bool, StoreError> {
        Ok(self.core.store.load_task(&ids.task)?.task.state == TaskState::WaitingApproval)
    }

    fn describe(
        &self,
        request: &ApprovalRequestState,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        let task = self.core.store.load_task(&request.task_id)?;
        let result = if request.status == ApprovalRequestStatus::Approved {
            task.steps
                .iter()
                .filter(|item| item.step.kind == StepKind::Capability)
                .find_map(|item| match item.step.status.as_str() {
                    "EXECUTING" => Some(TaskProposalResult::Unknown),
                    "SUCCEEDED" => Some(TaskProposalResult::Succeeded),
                    "FAILED" => Some(TaskProposalResult::Failed),
                    _ => None,
                })
        } else {
            None
        };
        let cancelled = task.task.state == TaskState::Cancelled;
        Ok(TaskProposalStatus {
            state: match request.status {
                ApprovalRequestStatus::Pending | ApprovalRequestStatus::Approved if cancelled => {
                    TaskProposalState::Withdrawn
                }
                ApprovalRequestStatus::Pending => TaskProposalState::Pending,
                ApprovalRequestStatus::Approved => TaskProposalState::Approved,
                ApprovalRequestStatus::Denied => TaskProposalState::Denied,
                ApprovalRequestStatus::Expired => TaskProposalState::Expired,
            },
            expires_at: request.expires_at,
            approve_before: approve_before(request)?,
            task_settled: request.status == ApprovalRequestStatus::Pending
                || task.task.state != TaskState::WaitingApproval,
            result,
        })
    }

    fn require_request(&self, ids: &Ids) -> Result<ApprovalRequestState, TaskProposalError> {
        self.core
            .store
            .approval_request_state(&ids.approval)?
            .ok_or(TaskProposalError::NotFound)
    }

    fn require_status(&self, ids: &Ids) -> Result<TaskProposalStatus, TaskProposalError> {
        let request = self.require_request(ids)?;
        self.describe(&request)
    }

    fn action_step(&self, ids: &Ids) -> Result<(TaskState, StepRecord), TaskProposalError> {
        let record: TaskRecord = self.core.tasks.load(ids.task.clone())?;
        let state = record.task.state;
        record
            .steps
            .into_iter()
            .find(|item| item.step.step_id == ids.action)
            .map(|item| (state, item))
            .ok_or(TaskProposalError::Refused)
    }

    fn stored_arguments_digest(&self, ids: &Ids) -> Result<Digest, TaskProposalError> {
        Ok(self.action_step(ids)?.1.step.input_digest.clone())
    }

    /// The policy revision that was active when the person was asked. It is
    /// part of the approved scope, so it cannot be changed afterwards.
    fn proposal_policy_revision(&self, ids: &Ids) -> Result<i64, TaskProposalError> {
        self.core
            .store
            .approval_action_scope_json(&ids.approval, &ids.action)?
            .and_then(|scope| serde_json::from_str::<Value>(&scope).ok())
            .and_then(|scope| scope.get("policy_revision").and_then(Value::as_i64))
            .ok_or(TaskProposalError::Refused)
    }

    /// Compares the operation and digest the host names with the stored ones.
    /// It does not depend on the capability registry, so a result can be
    /// recorded after a change.
    fn require_reported_content(
        &self,
        ids: &Ids,
        operation: TaskProposalOperation,
        content_digest: &Digest,
    ) -> Result<(), TaskProposalError> {
        let claimed = TaskProposal {
            proposal_id: ids.proposal.clone(),
            operation,
            content_digest: content_digest.clone(),
        };
        let digest = serde_json::to_string(&arguments_map(&claimed))
            .ok()
            .and_then(|text| digest_of(&text).ok())
            .ok_or(TaskProposalError::Refused)?;
        if self.stored_arguments_digest(ids)? == digest {
            Ok(())
        } else {
            Err(TaskProposalError::DigestMismatch)
        }
    }

    /// The stored action step commits to the proposal id, the operation and the
    /// content digest together.
    fn require_same_content(
        &self,
        ids: &Ids,
        prepared: &PreparedActionV1,
        otherwise: TaskProposalError,
    ) -> Result<(), TaskProposalError> {
        if self.stored_arguments_digest(ids)? == *prepared.arguments_digest() {
            Ok(())
        } else {
            Err(otherwise)
        }
    }

    fn snapshot(&self) -> Result<(Contract, CapabilityAvailabilitySnapshotV1), TaskProposalError> {
        let contract = Contract::build()?;
        let store = &self.core.store;
        let current = CapabilityRegistry::current_generation(store)?
            .filter(|current| current.manifest_digest() == contract.manifest.digest())
            .ok_or(TaskProposalError::NotEnabled)?;
        let eligibility: HashMap<Digest, bool> = contract
            .capabilities
            .iter()
            .map(|capability| (capability.descriptor_digest.clone(), true))
            .collect();
        let snapshot = block_on(CapabilityAvailabilitySnapshotV1::build_for_generation(
            contract.manifest.clone(),
            current.generation_id(),
            &contract.registry,
            store,
            HostEligibility::new(eligibility),
        ))
        .map_err(|_| TaskProposalError::Refused)?;
        Ok((contract, snapshot))
    }
}

/// Every durable identity is derived from the proposal id, so a reopened store
/// finds the same rows and a repeated call cannot create a second proposal.
struct Ids {
    proposal: ProposalId,
    task: TaskId,
    gate: StepId,
    action: StepId,
    approval: ApprovalId,
    grant: GrantId,
}

impl Ids {
    fn derive(proposal: &ProposalId) -> Result<Self, TaskProposalError> {
        let body = proposal
            .as_str()
            .strip_prefix(ProposalId::PREFIX)
            .ok_or(TaskProposalError::Refused)?;
        let refused = |_| TaskProposalError::Refused;
        Ok(Self {
            proposal: proposal.clone(),
            task: TaskId::new(format!("tsk_{body}")).map_err(refused)?,
            gate: StepId::new(format!("stp_{}", derived_body("gate", proposal)))
                .map_err(refused)?,
            action: StepId::new(format!("stp_{}", derived_body("action", proposal)))
                .map_err(refused)?,
            approval: ApprovalId::new(format!("apr_{body}")).map_err(refused)?,
            grant: GrantId::new(format!("grt_{body}")).map_err(refused)?,
        })
    }
}

/// A 26-character Crockford base32 body from a domain-separated hash.
fn derived_body(domain: &str, proposal: &ProposalId) -> String {
    const ALPHABET: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    let mut hash = Sha256::new();
    hash.update(b"serea/task-proposal/");
    hash.update(domain.as_bytes());
    hash.update([0]);
    hash.update(proposal.as_str().as_bytes());
    let mut bytes = [0_u8; 16];
    bytes.copy_from_slice(&hash.finalize()[..16]);
    let value = u128::from_be_bytes(bytes);
    (0..26)
        .rev()
        .map(|index| char::from(ALPHABET[((value >> (index * 5)) & 31) as usize]))
        .collect()
}

/// One reviewed capability.
struct Capability {
    operation: TaskProposalOperation,
    capability_id: CapabilityId,
    descriptor_digest: Digest,
    descriptor: CapabilityDescriptor,
}

/// The reviewed capabilities and their non-executing provider declaration.
struct Contract {
    capabilities: Vec<Capability>,
    manifest: CapabilityManifestV1,
    registry: ProviderRegistry,
}

impl Contract {
    fn build() -> Result<Self, TaskProposalError> {
        Self::with(&TaskProposalOperation::ALL)
    }

    /// The registry installed while the window could only add a task. It must
    /// stay as it was, so that such a store is recognised.
    fn add_only() -> Result<Self, TaskProposalError> {
        Self::with(&[TaskProposalOperation::AddTask])
    }

    fn of(&self, operation: TaskProposalOperation) -> Result<&Capability, TaskProposalError> {
        self.capabilities
            .iter()
            .find(|capability| capability.operation == operation)
            .ok_or(TaskProposalError::Refused)
    }

    fn with(operations: &[TaskProposalOperation]) -> Result<Self, TaskProposalError> {
        let refused = |_| TaskProposalError::Refused;
        let mut documents =
            BTreeMap::from([(OUTPUT_SCHEMA.to_owned(), OUTPUT_SCHEMA_DOCUMENT.to_owned())]);
        for operation in operations {
            let text = operation.text();
            documents.insert(
                text.input_schema.to_owned(),
                text.input_schema_document.to_owned(),
            );
        }
        let catalog =
            CapabilitySchemaCatalogV1::build(documents).map_err(|_| TaskProposalError::Refused)?;
        let schema_digest = |uri: &str| {
            catalog
                .document_digest(uri)
                .cloned()
                .ok_or(TaskProposalError::Refused)
        };
        let mut capabilities = Vec::new();
        let mut entries = Vec::new();
        for &operation in operations {
            let text = operation.text();
            let capability_id = CapabilityId::new(text.capability).map_err(refused)?;
            let descriptor = CapabilityDescriptor::new(CapabilityDescriptorDraft {
                id: capability_id.clone(),
                version: SemVer::new("1.0.0").map_err(refused)?,
                title: DescriptorTitle::new(text.title).map_err(refused)?,
                description: DescriptorDescription::new(text.description).map_err(refused)?,
                provider_id: ProviderId::new(PROVIDER).map_err(refused)?,
                implementation_id: None,
                input_schema: JsonSchemaRef::new(text.input_schema).map_err(refused)?,
                output_schema: JsonSchemaRef::new(OUTPUT_SCHEMA).map_err(refused)?,
                side_effect_class: SideEffectClass::DeviceState,
                risk_class: RiskClass::ReversibleWrite,
                required_authorization: Authorization::DeviceUser,
                replay_safety: ReplaySafety::Conditional,
                data_class: DataClass::Personal,
                root_requirement: RootRequirement::NotRequired,
                idempotency_support: IdempotencySupport::Emulated,
                max_duration_ms: 30_000,
                cost_class: CostClass::Free,
                experimental: false,
            })
            .map_err(refused)?;
            let descriptor_digest =
                serea_capability::descriptor_semantic_digest(&descriptor, &catalog)
                    .map_err(|_| TaskProposalError::Refused)?;
            entries.push(ManifestEntryV1 {
                descriptor: descriptor.clone(),
                candidate_priority: 0,
                descriptor_digest: descriptor_digest.clone(),
                input_schema_digest: schema_digest(text.input_schema)?,
                output_schema_digest: schema_digest(OUTPUT_SCHEMA)?,
            });
            capabilities.push(Capability {
                operation,
                capability_id,
                descriptor_digest,
                descriptor,
            });
        }
        let defaults = capabilities
            .iter()
            .map(|capability| {
                (
                    capability.capability_id.clone(),
                    capability.descriptor.version().clone(),
                )
            })
            .collect();
        let manifest = CapabilityManifestV1::build(entries, defaults, catalog)
            .map_err(|_| TaskProposalError::Refused)?;
        let provider: Arc<dyn CapabilityProvider> = Arc::new(TaskBook(
            capabilities
                .iter()
                .map(|capability| capability.descriptor.clone())
                .collect(),
        ));
        let registry =
            ProviderRegistry::build(vec![provider]).map_err(|_| TaskProposalError::Refused)?;
        Ok(Self {
            capabilities,
            manifest,
            registry,
        })
    }
}

struct TaskBook(Vec<CapabilityDescriptor>);

#[async_trait::async_trait]
impl CapabilityProvider for TaskBook {
    fn provider_id(&self) -> ProviderId {
        ProviderId::new(PROVIDER).expect("static provider id")
    }

    fn capabilities(&self) -> Vec<CapabilityDescriptor> {
        self.0.clone()
    }

    /// Core never writes the task book itself; the device does.
    async fn invoke(
        &self,
        _: &ActionRequest,
        _: &ProviderContext,
    ) -> Result<ActionResult, ActionError> {
        Err(ActionError {
            kind: ActionErrorKind::CapabilityUnavailable,
            code: ErrorCode::new("TASK_BOOK_NOT_EXECUTABLE").expect("static error code"),
            message: ErrorMessage::new("Core does not execute the task book operation")
                .expect("static error message"),
            retryable: false,
            host_action: HostAction::new("NONE").expect("static host action"),
            details: Map::new(),
        })
    }

    async fn health(&self) -> ProviderHealth {
        ProviderHealth::Ready
    }
}

struct Verifier<'a> {
    responder: &'a TaskProposalResponder,
    authenticator: &'a dyn TaskProposalAuthenticator,
}

impl ApprovalAuthenticationVerifier for Verifier<'_> {
    fn verify(&self, _: &ApprovalResponseCandidateV1) -> Result<(), ApprovalAuthenticationError> {
        if self.authenticator.verify(self.responder) {
            Ok(())
        } else {
            Err(ApprovalAuthenticationError::StaleActorSession)
        }
    }
}

fn require_responder(
    responder: &TaskProposalResponder,
    authenticator: &dyn TaskProposalAuthenticator,
) -> Result<(), TaskProposalError> {
    if authenticator.verify(responder) {
        Ok(())
    } else {
        Err(TaskProposalError::NotAuthenticated)
    }
}

/// Runs before any lookup: an unverified caller learns nothing about which
/// proposals exist or what they contain, and changes nothing.
fn authenticate(
    ids: &Ids,
    decision: ApprovalResponseDecisionV1,
    responder: &TaskProposalResponder,
    authenticator: &dyn TaskProposalAuthenticator,
    now: EpochMillis,
) -> Result<AuthenticatedApprovalResponseV1, TaskProposalError> {
    let grant = decision == ApprovalResponseDecisionV1::Grant;
    let candidate = ApprovalResponseCandidateV1::new(
        ids.approval.clone(),
        decision,
        ApprovalPrincipalV1::User,
        Some(responder.device_id.clone()),
        Some(responder.session_id.clone()),
        ApprovalAuthenticationStrengthV1::Session,
        now,
        None,
        if grant {
            vec![ids.action.clone()]
        } else {
            Vec::new()
        },
        grant.then_some(1),
        None,
    );
    AuthenticatedApprovalResponseV1::authenticate(
        candidate,
        &Verifier {
            responder,
            authenticator,
        },
    )
    .map_err(|_| TaskProposalError::NotAuthenticated)
}

fn permit_owner() -> Result<LeaseOwner, TaskProposalError> {
    LeaseOwner::new(PERMIT_OWNER).map_err(|_| TaskProposalError::Refused)
}

fn approve_before(request: &ApprovalRequestState) -> Result<EpochMillis, TaskProposalError> {
    after(request.expires_at, -TASK_PROPOSAL_EXECUTION_WINDOW_MS)
}

fn host_context<'a>(actor_id: &'a ActorId, actor_version: &'a SemVer) -> TransitionContext<'a> {
    TransitionContext {
        actor_kind: ActorKind::Host,
        actor_id,
        actor_version,
        causation_id: None,
    }
}

/// Every field is a fixed string or an identity; no task content can reach it.
fn receipt(
    ids: &Ids,
    operation: TaskProposalOperation,
    action: &StepRecord,
    now: EpochMillis,
) -> Result<SideEffectReceipt, TaskProposalError> {
    let refused = |_| TaskProposalError::Refused;
    let body = ids
        .proposal
        .as_str()
        .strip_prefix(ProposalId::PREFIX)
        .ok_or(TaskProposalError::Refused)?;
    Ok(SideEffectReceipt {
        receipt_id: ReceiptId::new(format!("rcp_{body}")).map_err(refused)?,
        capability_id: CapabilityId::new(operation.text().capability).map_err(refused)?,
        idempotency_key: action
            .step
            .idempotency_key
            .clone()
            .ok_or(TaskProposalError::Refused)?,
        // Names the device's own record of the write: its `proposal_receipts`
        // row for this proposal.
        provider_reference: Some(
            ProviderReference::new(format!("proposal_receipts:{}", ids.proposal.as_str()))
                .map_err(refused)?,
        ),
        effect_summary: EffectSummary::new(operation.text().applied).map_err(refused)?,
        observed_at: Timestamp::from_epoch_millis(now),
        replay_safe: false,
    })
}

struct RequestFacts {
    plan_revision: i64,
    generation_id: i64,
    arguments_digest: Digest,
    raised_at: EpochMillis,
    expires_at: EpochMillis,
    policy_revision: i64,
}

/// The single builder for raising a request and for rebuilding it after a
/// restart. Storage compares the action-set digest, so a mismatch fails closed.
fn approval_request(
    contract: &Contract,
    ids: &Ids,
    operation: TaskProposalOperation,
    facts: &RequestFacts,
) -> Result<ApprovalRequestV1, TaskProposalError> {
    let refused = |_| TaskProposalError::Refused;
    let action = ApprovalActionV1::new(
        ids.action.clone(),
        facts.arguments_digest.clone(),
        json!({
            "operation": operation.text().wire_name,
            "policy_revision": facts.policy_revision,
            "proposal_id": ids.proposal.as_str(),
        }),
        DataClass::Personal,
    )
    .map_err(|_| TaskProposalError::Refused)?;
    let capability = contract.of(operation)?;
    let descriptor = &capability.descriptor;
    ApprovalRequestV1::new(ApprovalRequestDraftV1 {
        approval_id: ids.approval.clone(),
        task_id: ids.task.clone(),
        task_kind: TaskKind::UserRequest,
        plan_revision: facts.plan_revision,
        capability_id: capability.capability_id.clone(),
        capability_version: descriptor.version().clone(),
        registry_generation: facts.generation_id,
        descriptor_digest: capability.descriptor_digest.clone(),
        risk_class: descriptor.risk_class(),
        side_effect_class: descriptor.side_effect_class(),
        authorization: descriptor.required_authorization(),
        data_class: DataClass::Personal,
        requested_by: RequestedBy::Model,
        actions: ApprovalActionSetV1::new(vec![action]).map_err(|_| TaskProposalError::Refused)?,
        summary: SafeApprovalSummaryV1::from_host_builder(
            operation.text().capability,
            operation.text().title,
            DataClass::Personal,
        )
        .map_err(refused)?,
        raised_at: facts.raised_at,
        expires_at: facts.expires_at,
    })
    .map_err(refused)
}

fn arguments_map(proposal: &TaskProposal) -> Map<String, Value> {
    let mut map = Map::new();
    map.insert(
        "content_digest".into(),
        Value::String(proposal.content_digest.as_str().to_owned()),
    );
    map.insert(
        "operation".into(),
        Value::String(proposal.operation.text().wire_name.to_owned()),
    );
    map.insert(
        "proposal_id".into(),
        Value::String(proposal.proposal_id.as_str().to_owned()),
    );
    map
}

fn arguments(proposal: &TaskProposal) -> ClassifiedArgumentsV1 {
    ClassifiedArgumentsV1::new_trusted(arguments_map(proposal), DataClass::Personal)
}

fn prepare(
    contract: &Contract,
    snapshot: &CapabilityAvailabilitySnapshotV1,
    ids: &Ids,
    proposal: &TaskProposal,
) -> Result<PreparedActionV1, TaskProposalError> {
    serea_capability::prepare_action(
        snapshot,
        &contract.of(proposal.operation)?.capability_id,
        ids.task.clone(),
        ids.action.clone(),
        &arguments(proposal),
        RequestedBy::Model,
        None,
        None,
    )
    .map_err(|_| TaskProposalError::Refused)
}

/// A proposal's Task has one of the fixed titles and either no plan yet or the
/// proposal's own action step.
fn is_proposal_task<'a>(title: &str, steps: impl Iterator<Item = &'a StepId>, ids: &Ids) -> bool {
    let mut steps = steps.peekable();
    TaskProposalOperation::ALL
        .iter()
        .any(|operation| operation.text().title == title)
        && (steps.peek().is_none() || steps.any(|step| *step == ids.action))
}

fn new_task(
    ids: &Ids,
    operation: TaskProposalOperation,
    now: EpochMillis,
) -> Result<NewTask, TaskProposalError> {
    Ok(NewTask {
        task_id: ids.task.clone(),
        kind: TaskKind::UserRequest,
        title: TaskTitle::new(operation.text().title).map_err(|_| TaskProposalError::Refused)?,
        origin: TaskOrigin {
            kind: TaskOriginKind::new("USER_MESSAGE").map_err(|_| TaskProposalError::Refused)?,
            device_id: None,
            message_id: None,
            extensions: Default::default(),
        },
        data_class: DataClass::Personal,
        policy_class: RiskClass::ReversibleWrite,
        attempt_budget: AttemptBudget {
            max_model_calls: 1,
            max_tool_calls: 1,
            max_attempts_per_step: 1,
            extensions: Default::default(),
        },
        created_at: now,
        deadline_at: None,
        extensions: Default::default(),
    })
}

fn actor(name: &str) -> Result<ActorId, TaskProposalError> {
    ActorId::new(name).map_err(|_| TaskProposalError::Refused)
}

fn version() -> Result<SemVer, TaskProposalError> {
    SemVer::new(env!("CARGO_PKG_VERSION")).map_err(|_| TaskProposalError::Refused)
}

fn after(now: EpochMillis, millis: i64) -> Result<EpochMillis, TaskProposalError> {
    now.get()
        .checked_add(millis)
        .and_then(|value| EpochMillis::new(value).ok())
        .ok_or(TaskProposalError::Refused)
}

/// Drives the one future the capability snapshot needs; the declared provider
/// answers its health check immediately.
fn block_on<F: std::future::Future>(future: F) -> F::Output {
    use std::task::{Context, Poll, Wake, Waker};
    struct ThreadWake(std::thread::Thread);
    impl Wake for ThreadWake {
        fn wake(self: Arc<Self>) {
            self.0.unpark();
        }
    }
    let waker = Waker::from(Arc::new(ThreadWake(std::thread::current())));
    let mut context = Context::from_waker(&waker);
    let mut future = std::pin::pin!(future);
    loop {
        match future.as_mut().poll(&mut context) {
            Poll::Ready(output) => return output,
            Poll::Pending => std::thread::park(),
        }
    }
}
