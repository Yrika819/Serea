//! Task-book proposals: propose, ask a person, record the answer.
//!
//! This is stage 1 of the line conversation → proposal → approval → task book
//! (`docs/plans/2026-12-30-task-proposal-approval-stages.md`). One operation
//! exists, "add one task to the Android task book", and it always needs a human
//! decision. Nothing here permits or performs that operation.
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
    AttemptBudget, Authorization, CapabilityDescriptor, CapabilityDescriptorDraft, CapabilityId,
    CostClass, DataClass, DescriptorDescription, DescriptorTitle, DeviceId, Digest, EpochMillis,
    ErrorCode, ErrorMessage, GrantId, HostAction, IdempotencySupport, JsonSchemaRef, ProposalId,
    ProviderContext, ProviderHealth, ProviderId, ReasonCode, ReplaySafety, RequestedBy, RiskClass,
    RootRequirement, SemVer, SessionId, SideEffectClass, StepId, TaskId, TaskKind, TaskOrigin,
    TaskOriginKind, TaskState, TaskTitle,
};
use serea_scheduler::{ScheduleError, Scheduler};
use serea_storage::{
    ApprovalRequestState, ApprovalRequestStatus, ApprovalResponseStorageOutcome, PolicyActorClass,
    Store, StoreError,
};
use serea_task_engine::{
    CapabilityPlanStep, EngineError, MixedCapabilityPlanStep, NewTask, TaskEngine, TaskRecord,
    TransitionContext,
};
use sha2::{Digest as _, Sha256};

use crate::{Core, FixedClock};

/// The only capability a task proposal can name.
pub const TASK_PROPOSAL_CAPABILITY: &str = "device.tasks.create";
/// How long a proposal waits for a decision. The bound is inclusive: a proposal
/// is expired at the instant `expires_at`. This is the policy crate's maximum
/// approval lifetime of thirty minutes.
pub const TASK_PROPOSAL_LIFETIME_MS: i64 = 30 * 60 * 1000;

const PROVIDER: &str = "device";
const INPUT_SCHEMA: &str = "https://serea.local/schemas/task-book-add-input.json";
const OUTPUT_SCHEMA: &str = "https://serea.local/schemas/task-book-add-output.json";
const INPUT_SCHEMA_DOCUMENT: &str = r#"{"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":false,"required":["content_digest","operation","proposal_id"],"properties":{"content_digest":{"type":"string","maxLength":71},"operation":{"type":"string","maxLength":8,"enum":["ADD_TASK"]},"proposal_id":{"type":"string","maxLength":31}}}"#;
const OUTPUT_SCHEMA_DOCUMENT: &str = r#"{"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":false,"properties":{"recorded":{"type":"boolean"}}}"#;
// Fixed text only: these reach durable rows and audit records.
const TASK_TITLE: &str = "Add one task to the task book";
const SUMMARY_KIND: &str = "device.tasks.create";
const SUMMARY_TEXT: &str = "Add one task to the task book";
const CONSUMER: &str = "task-proposal";
const CONSUMER_LEASE_MS: i64 = 120_000;
/// Bounds one settle pass to 64 event pages; a longer backlog is finished by a
/// later call.
const MAX_SETTLE_PAGES: u16 = 64;

/// The operation a proposal asks for.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TaskProposalOperation {
    /// Add one task to the Android task book.
    AddTask,
}

impl TaskProposalOperation {
    const fn wire_name(self) -> &'static str {
        match self {
            Self::AddTask => "ADD_TASK",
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
    /// A person approved it. This is not yet permission to execute.
    Approved,
    /// A person denied it.
    Denied,
    /// It reached its expiry without a decision.
    Expired,
}

/// Durable facts about one proposal.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TaskProposalStatus {
    /// Recorded decision.
    pub state: TaskProposalState,
    /// Inclusive expiry instant.
    pub expires_at: EpochMillis,
    /// Whether the underlying Task has followed the decision. A decision is
    /// durable even while this is `false`; repeating the call catches up.
    pub task_settled: bool,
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
    /// The proposal expired.
    Expired,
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
            Self::Expired => "task proposal expired",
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
    /// Installs the one capability and, only when the store has no policy at
    /// all, a policy that requires approval for it. Safe to repeat. An
    /// existing capability registry or policy is never replaced.
    pub fn enable(&mut self, now: EpochMillis) -> Result<(), TaskProposalError> {
        let contract = Contract::build()?;
        let store = &self.core.store;
        let events = &self.core.events;
        if CapabilityRegistry::current_generation(store)?
            .is_some_and(|current| current.manifest_digest() != contract.manifest.digest())
        {
            return Err(TaskProposalError::RegistryInUse);
        }
        serea_capability::install(store, events, &contract.manifest, &contract.registry, now)
            .map_err(|_| TaskProposalError::Refused)?;
        // Approval does not depend on this rule: the descriptor itself requires
        // DEVICE_USER authorization, which no Allow rule can lower.
        if serea_policy::load_active_revision(store)
            .map_err(|_| TaskProposalError::Refused)?
            .is_none()
        {
            let rule = PolicyRule::new(
                "require_task_book_approval",
                100,
                true,
                RuleMatch {
                    capability_id: Some(contract.capability_id.clone()),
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
                .create_task(new_task(&ids, now)?, &context)?,
            Err(error) => return Err(error.into()),
        };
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
                        capability_id: contract.capability_id.clone(),
                        arguments: arguments(proposal),
                        requested_by: RequestedBy::Model,
                    }),
                ],
                now,
                &context,
            )?;
        }
        self.require_same_content(&ids, &prepared, TaskProposalError::Conflict)?;

        let evaluation = self.core.tasks.evaluate_prepared_action(&prepared)?;
        if !matches!(evaluation.decision, PolicyDecision::RequireApproval(_)) {
            return Err(TaskProposalError::Refused);
        }
        let expires_at = after(now, TASK_PROPOSAL_LIFETIME_MS)?;
        let request = approval_request(
            &contract,
            &ids,
            &RequestFacts {
                plan_revision: evaluation.evidence.input_facts().plan_revision,
                generation_id: prepared.generation_id(),
                arguments_digest: prepared.arguments_digest().clone(),
                raised_at: now,
                expires_at,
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

    /// Records a person's approval of exactly the content they were shown.
    /// Repeating an approval creates no second grant.
    pub fn approve(
        &mut self,
        proposal_id: &ProposalId,
        content_digest: &Digest,
        responder: &TaskProposalResponder,
        authenticator: &dyn TaskProposalAuthenticator,
        now: EpochMillis,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        let ids = Ids::derive(proposal_id)?;
        let request = self.require_request(&ids)?;
        let (contract, snapshot) = self.snapshot()?;
        let claimed = TaskProposal {
            proposal_id: proposal_id.clone(),
            operation: TaskProposalOperation::AddTask,
            content_digest: content_digest.clone(),
        };
        let prepared = prepare(&contract, &snapshot, &ids, &claimed)?;
        self.require_same_content(&ids, &prepared, TaskProposalError::DigestMismatch)?;
        self.decide(
            &ids,
            &request,
            ApprovalResponseDecisionV1::Grant,
            responder,
            authenticator,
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
        let request = self.require_request(&ids)?;
        self.decide(
            &ids,
            &request,
            ApprovalResponseDecisionV1::Deny,
            responder,
            authenticator,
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

    fn decide(
        &mut self,
        ids: &Ids,
        request: &ApprovalRequestState,
        decision: ApprovalResponseDecisionV1,
        responder: &TaskProposalResponder,
        authenticator: &dyn TaskProposalAuthenticator,
        now: EpochMillis,
    ) -> Result<TaskProposalStatus, TaskProposalError> {
        let grant = decision == ApprovalResponseDecisionV1::Grant;
        // Authentication comes first: an unverified caller learns nothing and
        // changes nothing.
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
        let authenticated = AuthenticatedApprovalResponseV1::authenticate(
            candidate,
            &Verifier {
                responder,
                authenticator,
            },
        )
        .map_err(|_| TaskProposalError::NotAuthenticated)?;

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

        let contract = Contract::build()?;
        let generation_id = self
            .core
            .store
            .get_task_registry_generation(&ids.task)?
            .ok_or(TaskProposalError::Refused)?;
        let rebuilt = approval_request(
            &contract,
            ids,
            &RequestFacts {
                plan_revision: request.plan_revision,
                generation_id,
                arguments_digest: self.stored_arguments_digest(ids)?,
                raised_at: request.raised_at,
                expires_at: request.expires_at,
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
        Ok(TaskProposalStatus {
            state: match request.status {
                ApprovalRequestStatus::Pending => TaskProposalState::Pending,
                ApprovalRequestStatus::Approved => TaskProposalState::Approved,
                ApprovalRequestStatus::Denied => TaskProposalState::Denied,
                ApprovalRequestStatus::Expired => TaskProposalState::Expired,
            },
            expires_at: request.expires_at,
            task_settled: request.status == ApprovalRequestStatus::Pending
                || task.task.state != TaskState::WaitingApproval,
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

    fn stored_arguments_digest(&self, ids: &Ids) -> Result<Digest, TaskProposalError> {
        let record: TaskRecord = self.core.tasks.load(ids.task.clone())?;
        record
            .steps
            .iter()
            .find(|item| item.step.step_id == ids.action)
            .map(|item| item.step.input_digest.clone())
            .ok_or(TaskProposalError::Refused)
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
        let mut eligibility = HashMap::new();
        eligibility.insert(contract.descriptor_digest.clone(), true);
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

/// The one reviewed capability and its non-executing provider declaration.
struct Contract {
    capability_id: CapabilityId,
    descriptor_digest: Digest,
    descriptor: CapabilityDescriptor,
    manifest: CapabilityManifestV1,
    registry: ProviderRegistry,
}

impl Contract {
    fn build() -> Result<Self, TaskProposalError> {
        let refused = |_| TaskProposalError::Refused;
        let capability_id = CapabilityId::new(TASK_PROPOSAL_CAPABILITY).map_err(refused)?;
        let descriptor = CapabilityDescriptor::new(CapabilityDescriptorDraft {
            id: capability_id.clone(),
            version: SemVer::new("1.0.0").map_err(refused)?,
            title: DescriptorTitle::new(TASK_TITLE).map_err(refused)?,
            description: DescriptorDescription::new(
                "Add one task, kept by the device, after a person approves it",
            )
            .map_err(refused)?,
            provider_id: ProviderId::new(PROVIDER).map_err(refused)?,
            implementation_id: None,
            input_schema: JsonSchemaRef::new(INPUT_SCHEMA).map_err(refused)?,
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
        let catalog = CapabilitySchemaCatalogV1::build(BTreeMap::from([
            (INPUT_SCHEMA.to_owned(), INPUT_SCHEMA_DOCUMENT.to_owned()),
            (OUTPUT_SCHEMA.to_owned(), OUTPUT_SCHEMA_DOCUMENT.to_owned()),
        ]))
        .map_err(|_| TaskProposalError::Refused)?;
        let descriptor_digest = serea_capability::descriptor_semantic_digest(&descriptor, &catalog)
            .map_err(|_| TaskProposalError::Refused)?;
        let schema_digest = |uri: &str| {
            catalog
                .document_digest(uri)
                .cloned()
                .ok_or(TaskProposalError::Refused)
        };
        let entry = ManifestEntryV1 {
            descriptor: descriptor.clone(),
            candidate_priority: 0,
            descriptor_digest: descriptor_digest.clone(),
            input_schema_digest: schema_digest(INPUT_SCHEMA)?,
            output_schema_digest: schema_digest(OUTPUT_SCHEMA)?,
        };
        let manifest = CapabilityManifestV1::build(
            vec![entry],
            vec![(capability_id.clone(), descriptor.version().clone())],
            catalog,
        )
        .map_err(|_| TaskProposalError::Refused)?;
        let provider: Arc<dyn CapabilityProvider> = Arc::new(TaskBook(descriptor.clone()));
        let registry =
            ProviderRegistry::build(vec![provider]).map_err(|_| TaskProposalError::Refused)?;
        Ok(Self {
            capability_id,
            descriptor_digest,
            descriptor,
            manifest,
            registry,
        })
    }
}

struct TaskBook(CapabilityDescriptor);

#[async_trait::async_trait]
impl CapabilityProvider for TaskBook {
    fn provider_id(&self) -> ProviderId {
        self.0.provider_id().clone()
    }

    fn capabilities(&self) -> Vec<CapabilityDescriptor> {
        vec![self.0.clone()]
    }

    /// Core never adds the task itself; the device does, in a later stage.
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

struct RequestFacts {
    plan_revision: i64,
    generation_id: i64,
    arguments_digest: Digest,
    raised_at: EpochMillis,
    expires_at: EpochMillis,
}

/// The single builder for raising a request and for rebuilding it after a
/// restart. Storage compares the action-set digest, so a mismatch fails closed.
fn approval_request(
    contract: &Contract,
    ids: &Ids,
    facts: &RequestFacts,
) -> Result<ApprovalRequestV1, TaskProposalError> {
    let refused = |_| TaskProposalError::Refused;
    let action = ApprovalActionV1::new(
        ids.action.clone(),
        facts.arguments_digest.clone(),
        json!({
            "operation": TaskProposalOperation::AddTask.wire_name(),
            "proposal_id": ids.proposal.as_str(),
        }),
        DataClass::Personal,
    )
    .map_err(|_| TaskProposalError::Refused)?;
    let descriptor = &contract.descriptor;
    ApprovalRequestV1::new(ApprovalRequestDraftV1 {
        approval_id: ids.approval.clone(),
        task_id: ids.task.clone(),
        task_kind: TaskKind::UserRequest,
        plan_revision: facts.plan_revision,
        capability_id: contract.capability_id.clone(),
        capability_version: descriptor.version().clone(),
        registry_generation: facts.generation_id,
        descriptor_digest: contract.descriptor_digest.clone(),
        risk_class: descriptor.risk_class(),
        side_effect_class: descriptor.side_effect_class(),
        authorization: descriptor.required_authorization(),
        data_class: DataClass::Personal,
        requested_by: RequestedBy::Model,
        actions: ApprovalActionSetV1::new(vec![action]).map_err(|_| TaskProposalError::Refused)?,
        summary: SafeApprovalSummaryV1::from_host_builder(
            SUMMARY_KIND,
            SUMMARY_TEXT,
            DataClass::Personal,
        )
        .map_err(refused)?,
        raised_at: facts.raised_at,
        expires_at: facts.expires_at,
    })
    .map_err(refused)
}

fn arguments(proposal: &TaskProposal) -> ClassifiedArgumentsV1 {
    let mut map = Map::new();
    map.insert(
        "content_digest".into(),
        Value::String(proposal.content_digest.as_str().to_owned()),
    );
    map.insert(
        "operation".into(),
        Value::String(proposal.operation.wire_name().to_owned()),
    );
    map.insert(
        "proposal_id".into(),
        Value::String(proposal.proposal_id.as_str().to_owned()),
    );
    ClassifiedArgumentsV1::new_trusted(map, DataClass::Personal)
}

fn prepare(
    contract: &Contract,
    snapshot: &CapabilityAvailabilitySnapshotV1,
    ids: &Ids,
    proposal: &TaskProposal,
) -> Result<PreparedActionV1, TaskProposalError> {
    serea_capability::prepare_action(
        snapshot,
        &contract.capability_id,
        ids.task.clone(),
        ids.action.clone(),
        &arguments(proposal),
        RequestedBy::Model,
        None,
        None,
    )
    .map_err(|_| TaskProposalError::Refused)
}

fn new_task(ids: &Ids, now: EpochMillis) -> Result<NewTask, TaskProposalError> {
    Ok(NewTask {
        task_id: ids.task.clone(),
        kind: TaskKind::UserRequest,
        title: TaskTitle::new(TASK_TITLE).map_err(|_| TaskProposalError::Refused)?,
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
