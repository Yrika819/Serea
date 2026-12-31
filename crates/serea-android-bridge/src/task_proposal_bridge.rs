//! Task-proposal window of the validation build (`task-proposal-dev`).
//!
//! Only a proposal id, the operation, the salted content digest, the state, the
//! expiry instants, the idempotency key and the result cross this boundary.
//! Titles, descriptions and due dates stay in Android.
//!
//! Each opened Core issues one session value, once. Approval, denial, the
//! permit, the result report, withdrawal and the unfinished list must present
//! it.

use super::{Ids, STATE, WallClock};
use serea_core::task_proposal::{
    TaskProposal, TaskProposalAuthenticator, TaskProposalError, TaskProposalOperation,
    TaskProposalResponder, TaskProposalResult, TaskProposalState, TaskProposalStatus,
    TaskProposals, UnfinishedTaskProposal,
};
use serea_protocol::{
    Clock, DeviceId, Digest, EpochMillis, IdMinter, ProposalId, SessionId, TimestampMs,
};
use std::sync::Mutex;

/// The operation a proposal asks for.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TaskProposalBridgeOperation {
    AddTask,
    CompleteTask,
    UpdateTask,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TaskProposalBridgeState {
    Pending,
    Approved,
    Denied,
    Expired,
    /// Ended by the host before any permit. Not a denial by the person.
    Withdrawn,
}

/// `Failed` means the device confirmed that it wrote nothing.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TaskProposalBridgeResult {
    Succeeded,
    Failed,
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct TaskProposalBridgeStatus {
    pub state: TaskProposalBridgeState,
    pub expires_at_ms: i64,
    pub approve_before_ms: i64,
    pub task_settled: bool,
    pub result: Option<TaskProposalBridgeResult>,
}

/// One proposal that still needs something from the device. `operation` and
/// `content_digest` are absent only when the proposal was interrupted before
/// they were stored.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TaskProposalBridgeUnfinished {
    pub proposal_id: String,
    pub state: TaskProposalBridgeState,
    pub operation: Option<TaskProposalBridgeOperation>,
    pub content_digest: Option<String>,
    pub expires_at_ms: i64,
    pub result: Option<TaskProposalBridgeResult>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TaskProposalBridgePermit {
    pub proposal_id: String,
    pub operation: TaskProposalBridgeOperation,
    pub content_digest: String,
    pub idempotency_key: String,
    pub expires_at_ms: i64,
}

/// No variant carries caller input.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Error)]
pub enum TaskProposalBridgeError {
    InvalidHandle,
    InvalidInput,
    SessionAlreadyIssued,
    NotAuthenticated,
    NotEnabled,
    NotFound,
    Conflict,
    DigestMismatch,
    AlreadyDecided,
    TooLateToApprove,
    NotApproved,
    NotSettled,
    AlreadyPermitted,
    NotPermitted,
    ResultConflict,
    Expired,
    Withdrawn,
    Refused,
    Unavailable,
}

impl std::fmt::Display for TaskProposalBridgeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl std::error::Error for TaskProposalBridgeError {}

type Error = TaskProposalBridgeError;

fn map_error(error: TaskProposalError) -> Error {
    match error {
        TaskProposalError::NotEnabled => Error::NotEnabled,
        TaskProposalError::RegistryInUse | TaskProposalError::Refused => Error::Refused,
        TaskProposalError::NotFound => Error::NotFound,
        TaskProposalError::Conflict => Error::Conflict,
        TaskProposalError::DigestMismatch => Error::DigestMismatch,
        TaskProposalError::AlreadyDecided => Error::AlreadyDecided,
        TaskProposalError::TooLateToApprove => Error::TooLateToApprove,
        TaskProposalError::NotApproved => Error::NotApproved,
        TaskProposalError::NotSettled => Error::NotSettled,
        TaskProposalError::AlreadyPermitted => Error::AlreadyPermitted,
        TaskProposalError::NotPermitted => Error::NotPermitted,
        TaskProposalError::ResultConflict => Error::ResultConflict,
        TaskProposalError::Expired => Error::Expired,
        TaskProposalError::Withdrawn => Error::Withdrawn,
        TaskProposalError::NotAuthenticated => Error::NotAuthenticated,
        TaskProposalError::Storage(_) | TaskProposalError::TaskEngine(_) => Error::Unavailable,
    }
}

/// The session issued for one Core handle. Handles are never reused, so a value
/// left behind by a closed Core can never match a later one.
struct IssuedSession {
    handle: u64,
    responder: TaskProposalResponder,
}

static SESSION: Mutex<Option<IssuedSession>> = Mutex::new(None);

impl TaskProposalAuthenticator for IssuedSession {
    fn verify(&self, responder: &TaskProposalResponder) -> bool {
        *responder == self.responder
    }
}

fn now() -> Result<EpochMillis, Error> {
    WallClock.now_ms().map_err(|_| Error::Unavailable)
}

fn mint(now: EpochMillis) -> Result<IdMinter<Ids>, Error> {
    let time = u64::try_from(now.get()).map_err(|_| Error::Unavailable)?;
    let mut entropy = [0; 10];
    getrandom::fill(&mut entropy).map_err(|_| Error::Unavailable)?;
    Ok(IdMinter::new(Ids {
        time: TimestampMs::new(time).map_err(|_| Error::Unavailable)?,
        entropy,
    }))
}

fn with_proposals<T>(
    handle: u64,
    call: impl FnOnce(TaskProposals<'_>) -> Result<T, Error>,
) -> Result<T, Error> {
    let mut state = STATE.lock().map_err(|_| Error::Unavailable)?;
    let (_, core, _, _) = state
        .current
        .as_mut()
        .filter(|(current, _, _, _)| *current == handle)
        .ok_or(Error::InvalidHandle)?;
    call(core.task_proposals())
}

/// Runs a call that must come from the holder of this Core's session value.
fn with_session<T>(
    handle: u64,
    session: &str,
    call: impl FnOnce(
        TaskProposals<'_>,
        &TaskProposalResponder,
        &dyn TaskProposalAuthenticator,
    ) -> Result<T, Error>,
) -> Result<T, Error> {
    with_proposals(handle, |proposals| {
        let issued = SESSION.lock().map_err(|_| Error::Unavailable)?;
        let issued = issued
            .as_ref()
            .filter(|issued| issued.handle == handle)
            .ok_or(Error::NotAuthenticated)?;
        let responder = TaskProposalResponder {
            device_id: issued.responder.device_id.clone(),
            session_id: SessionId::new(session).map_err(|_| Error::NotAuthenticated)?,
        };
        call(proposals, &responder, issued)
    })
}

fn proposal_id(value: String) -> Result<ProposalId, Error> {
    ProposalId::new(value).map_err(|_| Error::InvalidInput)
}

fn content_digest(value: String) -> Result<Digest, Error> {
    Digest::new(value).map_err(|_| Error::InvalidInput)
}

fn core_operation(operation: TaskProposalBridgeOperation) -> TaskProposalOperation {
    match operation {
        TaskProposalBridgeOperation::AddTask => TaskProposalOperation::AddTask,
        TaskProposalBridgeOperation::CompleteTask => TaskProposalOperation::CompleteTask,
        TaskProposalBridgeOperation::UpdateTask => TaskProposalOperation::UpdateTask,
    }
}

fn bridge_operation(operation: TaskProposalOperation) -> TaskProposalBridgeOperation {
    match operation {
        TaskProposalOperation::AddTask => TaskProposalBridgeOperation::AddTask,
        TaskProposalOperation::CompleteTask => TaskProposalBridgeOperation::CompleteTask,
        TaskProposalOperation::UpdateTask => TaskProposalBridgeOperation::UpdateTask,
    }
}

/// The values a call names again, so that another operation or content is refused.
fn claimed(
    proposal: String,
    operation: TaskProposalBridgeOperation,
    digest: String,
) -> Result<TaskProposal, Error> {
    Ok(TaskProposal {
        proposal_id: proposal_id(proposal)?,
        operation: core_operation(operation),
        content_digest: content_digest(digest)?,
    })
}

fn bridge_result(result: TaskProposalResult) -> TaskProposalBridgeResult {
    match result {
        TaskProposalResult::Succeeded => TaskProposalBridgeResult::Succeeded,
        TaskProposalResult::Failed => TaskProposalBridgeResult::Failed,
        TaskProposalResult::Unknown => TaskProposalBridgeResult::Unknown,
    }
}

fn bridge_state(state: TaskProposalState) -> TaskProposalBridgeState {
    match state {
        TaskProposalState::Pending => TaskProposalBridgeState::Pending,
        TaskProposalState::Approved => TaskProposalBridgeState::Approved,
        TaskProposalState::Denied => TaskProposalBridgeState::Denied,
        TaskProposalState::Expired => TaskProposalBridgeState::Expired,
        TaskProposalState::Withdrawn => TaskProposalBridgeState::Withdrawn,
    }
}

fn bridge_unfinished(entry: UnfinishedTaskProposal) -> TaskProposalBridgeUnfinished {
    TaskProposalBridgeUnfinished {
        proposal_id: entry.proposal_id.as_str().to_owned(),
        state: bridge_state(entry.state),
        operation: entry.operation.map(bridge_operation),
        content_digest: entry
            .content_digest
            .map(|digest| digest.as_str().to_owned()),
        expires_at_ms: entry.expires_at.get(),
        result: entry.result.map(bridge_result),
    }
}

fn bridge_status(status: TaskProposalStatus) -> TaskProposalBridgeStatus {
    TaskProposalBridgeStatus {
        state: bridge_state(status.state),
        expires_at_ms: status.expires_at.get(),
        approve_before_ms: status.approve_before.get(),
        task_settled: status.task_settled,
        result: status.result.map(bridge_result),
    }
}

/// Enables the task-proposal window and returns this Core's session value. It
/// succeeds once per opened Core.
#[uniffi::export]
pub fn task_proposal_open(handle: u64) -> Result<String, Error> {
    with_proposals(handle, |mut proposals| {
        let mut issued = SESSION.lock().map_err(|_| Error::Unavailable)?;
        if issued
            .as_ref()
            .is_some_and(|issued| issued.handle == handle)
        {
            return Err(Error::SessionAlreadyIssued);
        }
        let now = now()?;
        proposals.enable(now).map_err(map_error)?;
        let mut ids = mint(now)?;
        let device_id: DeviceId = ids.next_device_id();
        let session_id = ids.next_session_id();
        let value = session_id.as_str().to_owned();
        *issued = Some(IssuedSession {
            handle,
            responder: TaskProposalResponder {
                device_id,
                session_id,
            },
        });
        Ok(value)
    })
}

#[uniffi::export]
pub fn task_proposal_propose(
    handle: u64,
    proposal: String,
    operation: TaskProposalBridgeOperation,
    digest: String,
) -> Result<TaskProposalBridgeStatus, Error> {
    let proposal = claimed(proposal, operation, digest)?;
    with_proposals(handle, |mut proposals| {
        proposals
            .propose(&proposal, now()?)
            .map(bridge_status)
            .map_err(map_error)
    })
}

/// `None` means no proposal with this id was ever recorded.
#[uniffi::export]
pub fn task_proposal_status(
    handle: u64,
    proposal: String,
) -> Result<Option<TaskProposalBridgeStatus>, Error> {
    let proposal = proposal_id(proposal)?;
    with_proposals(handle, |proposals| {
        proposals
            .status(&proposal)
            .map(|status| status.map(bridge_status))
            .map_err(map_error)
    })
}

/// Call this only for the person's own press of the approve control.
#[uniffi::export]
pub fn task_proposal_approve(
    handle: u64,
    session: String,
    proposal: String,
    operation: TaskProposalBridgeOperation,
    digest: String,
) -> Result<TaskProposalBridgeStatus, Error> {
    let proposal = claimed(proposal, operation, digest)?;
    with_session(
        handle,
        &session,
        |mut proposals, responder, authenticator| {
            proposals
                .approve(&proposal, responder, authenticator, now()?)
                .map(bridge_status)
                .map_err(map_error)
        },
    )
}

#[uniffi::export]
pub fn task_proposal_deny(
    handle: u64,
    session: String,
    proposal: String,
) -> Result<TaskProposalBridgeStatus, Error> {
    let proposal = proposal_id(proposal)?;
    with_session(
        handle,
        &session,
        |mut proposals, responder, authenticator| {
            proposals
                .deny(&proposal, responder, authenticator, now()?)
                .map(bridge_status)
                .map_err(map_error)
        },
    )
}

/// Records the expiry of an overdue, undecided proposal.
#[uniffi::export]
pub fn task_proposal_expire(
    handle: u64,
    proposal: String,
) -> Result<TaskProposalBridgeStatus, Error> {
    let proposal = proposal_id(proposal)?;
    with_proposals(handle, |mut proposals| {
        proposals
            .expire(&proposal, now()?)
            .map(bridge_status)
            .map_err(map_error)
    })
}

/// Issues the one permit. The device must not write without it.
#[uniffi::export]
pub fn task_proposal_permit(
    handle: u64,
    session: String,
    proposal: String,
    operation: TaskProposalBridgeOperation,
    digest: String,
) -> Result<TaskProposalBridgePermit, Error> {
    let proposal = claimed(proposal, operation, digest)?;
    with_session(
        handle,
        &session,
        |mut proposals, responder, authenticator| {
            proposals
                .permit(&proposal, responder, authenticator, now()?)
                .map(|permit| TaskProposalBridgePermit {
                    proposal_id: permit.proposal_id.as_str().to_owned(),
                    operation: bridge_operation(permit.operation),
                    content_digest: permit.content_digest.as_str().to_owned(),
                    idempotency_key: permit.idempotency_key.as_str().to_owned(),
                    expires_at_ms: permit.expires_at.get(),
                })
                .map_err(map_error)
        },
    )
}

#[uniffi::export]
pub fn task_proposal_record_result(
    handle: u64,
    session: String,
    proposal: String,
    operation: TaskProposalBridgeOperation,
    digest: String,
    result: TaskProposalBridgeResult,
) -> Result<TaskProposalBridgeStatus, Error> {
    let proposal = claimed(proposal, operation, digest)?;
    let result = match result {
        TaskProposalBridgeResult::Succeeded => TaskProposalResult::Succeeded,
        TaskProposalBridgeResult::Failed => TaskProposalResult::Failed,
        TaskProposalBridgeResult::Unknown => TaskProposalResult::Unknown,
    };
    with_session(
        handle,
        &session,
        |mut proposals, responder, authenticator| {
            proposals
                .record_result(&proposal, result, responder, authenticator, now()?)
                .map(bridge_status)
                .map_err(map_error)
        },
    )
}

/// Ends a proposal that was never permitted. It is not recorded as a denial.
#[uniffi::export]
pub fn task_proposal_withdraw(
    handle: u64,
    session: String,
    proposal: String,
) -> Result<TaskProposalBridgeStatus, Error> {
    let proposal = proposal_id(proposal)?;
    with_session(
        handle,
        &session,
        |mut proposals, responder, authenticator| {
            proposals
                .withdraw(&proposal, responder, authenticator, now()?)
                .map(bridge_status)
                .map_err(map_error)
        },
    )
}

/// Lists what a restarted device still has to settle, at most 64 at a time, in
/// proposal-id order after `after`.
#[uniffi::export]
pub fn task_proposal_unfinished(
    handle: u64,
    session: String,
    after: Option<String>,
    limit: u16,
) -> Result<Vec<TaskProposalBridgeUnfinished>, Error> {
    let after = after.map(proposal_id).transpose()?;
    with_session(handle, &session, |proposals, responder, authenticator| {
        if !authenticator.verify(responder) {
            return Err(Error::NotAuthenticated);
        }
        proposals
            .unfinished(after.as_ref(), limit)
            .map(|entries| entries.into_iter().map(bridge_unfinished).collect())
            .map_err(map_error)
    })
}
