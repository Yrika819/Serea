//! Stage 1 of the task-book line: proposal, decision and expiry. No provider is
//! invoked and no task content exists anywhere in these tests' Core state.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};

use serea_core::Core;
use serea_core::task_proposal::{
    TASK_PROPOSAL_LIFETIME_MS, TaskProposal, TaskProposalAuthenticator, TaskProposalError,
    TaskProposalOperation, TaskProposalResponder, TaskProposalState,
};
use serea_event_bus::EventBus;
use serea_protocol::{
    ActorId, Clock, DeviceId, Digest, EpochMillis, ProposalId, ProtocolError, ReasonCode, SemVer,
    SessionId, TaskId, TaskState, digest_of,
};
use serea_scheduler::Scheduler;
use serea_storage::{PolicyActorClass, Store};
use serea_task_engine::TaskEngine;
use serea_testkit::DeterministicUlidSource;

const START: i64 = 1_700_000_000_000;

struct Fixed(i64);
impl Clock for Fixed {
    fn now_ms(&self) -> Result<EpochMillis, ProtocolError> {
        EpochMillis::new(self.0)
    }
}

fn at(offset: i64) -> EpochMillis {
    EpochMillis::new(START + offset).unwrap()
}

struct Db(PathBuf);
impl Db {
    fn new() -> Self {
        static NEXT: AtomicU32 = AtomicU32::new(0);
        let path = std::env::temp_dir().join(format!(
            "serea-task-proposal-{}-{}.sqlite",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::SeqCst)
        ));
        let _ = std::fs::remove_file(&path);
        Self(path)
    }
    fn path(&self) -> &Path {
        &self.0
    }
    /// Each open uses its own identifier range, as a restarted host would.
    fn open(&self, generation: u64) -> Core {
        Core::open(self.path(), &Fixed(START), events(generation)).unwrap()
    }
    fn count(&self, sql: &str) -> i64 {
        rusqlite::Connection::open(self.path())
            .unwrap()
            .query_row(sql, [], |row| row.get(0))
            .unwrap()
    }
    fn text(&self, sql: &str) -> String {
        rusqlite::Connection::open(self.path())
            .unwrap()
            .query_row(sql, [], |row| row.get(0))
            .unwrap()
    }
}
impl Drop for Db {
    fn drop(&mut self) {
        for suffix in ["", "-wal", "-shm"] {
            let mut name = self.0.clone().into_os_string();
            name.push(suffix);
            let _ = std::fs::remove_file(name);
        }
    }
}

fn events(generation: u64) -> EventBus {
    EventBus::new(
        DeterministicUlidSource::starting_at(START as u64 + generation * 1_000_000).unwrap(),
    )
}

fn id(suffix: char) -> ProposalId {
    ProposalId::new(format!("prop_0000000000000000000000000{suffix}")).unwrap()
}

/// Stands in for the host's salted digest of content Core never sees.
fn digest(salted: &str) -> Digest {
    digest_of(&format!("\"{salted}\"")).unwrap()
}

fn proposal(suffix: char, salted: &str) -> TaskProposal {
    TaskProposal {
        proposal_id: id(suffix),
        operation: TaskProposalOperation::AddTask,
        content_digest: digest(salted),
    }
}

fn responder() -> TaskProposalResponder {
    TaskProposalResponder {
        device_id: DeviceId::new("dev_00000000000000000000000001").unwrap(),
        session_id: SessionId::new("ses_00000000000000000000000001").unwrap(),
    }
}

struct Verified(bool);
impl TaskProposalAuthenticator for Verified {
    fn verify(&self, _: &TaskProposalResponder) -> bool {
        self.0
    }
}

fn task_of(suffix: char) -> TaskId {
    TaskId::new(format!("tsk_0000000000000000000000000{suffix}")).unwrap()
}

fn grants(db: &Db) -> i64 {
    db.count("SELECT COUNT(*) FROM approval_grants")
}

fn enabled(db: &Db) -> Core {
    let mut core = db.open(0);
    core.task_proposals().enable(at(0)).unwrap();
    core
}

#[test]
fn approval_is_recorded_once_and_the_task_becomes_ready_without_execution() {
    let db = Db::new();
    let mut core = enabled(&db);
    let mut port = core.task_proposals();
    let proposed = port.propose(&proposal('1', "salt-a"), at(10)).unwrap();
    assert_eq!(proposed.state, TaskProposalState::Pending);
    assert_eq!(proposed.expires_at, at(10 + TASK_PROPOSAL_LIFETIME_MS));
    assert_eq!(port.status(&id('1')).unwrap(), Some(proposed));

    let approved = port
        .approve(
            &id('1'),
            &digest("salt-a"),
            &responder(),
            &Verified(true),
            at(20),
        )
        .unwrap();
    assert_eq!(approved.state, TaskProposalState::Approved);
    assert!(approved.task_settled);
    assert_eq!(
        core.load_task(task_of('1')).unwrap().task.state,
        TaskState::Ready
    );
    assert_eq!(grants(&db), 1);
    assert_eq!(db.count("SELECT uses_remaining FROM approval_grants"), 1);
    assert_eq!(
        db.count("SELECT COUNT(*) FROM task_steps WHERE kind='CAPABILITY' AND status<>'PLANNED'"),
        0,
        "stage 1 neither permits nor performs the action"
    );
}

#[test]
fn a_second_approval_adds_no_grant_and_cannot_be_reversed() {
    let db = Db::new();
    let mut core = enabled(&db);
    let mut port = core.task_proposals();
    port.propose(&proposal('1', "salt-a"), at(10)).unwrap();
    let first = port
        .approve(
            &id('1'),
            &digest("salt-a"),
            &responder(),
            &Verified(true),
            at(20),
        )
        .unwrap();
    let second = port
        .approve(
            &id('1'),
            &digest("salt-a"),
            &responder(),
            &Verified(true),
            at(30),
        )
        .unwrap();
    assert_eq!(first, second);
    assert!(matches!(
        port.deny(&id('1'), &responder(), &Verified(true), at(40)),
        Err(TaskProposalError::AlreadyDecided)
    ));
    assert_eq!(grants(&db), 1);
}

#[test]
fn denial_is_recorded_and_cannot_be_approved_afterwards() {
    let db = Db::new();
    let mut core = enabled(&db);
    let mut port = core.task_proposals();
    port.propose(&proposal('1', "salt-a"), at(10)).unwrap();
    let denied = port
        .deny(&id('1'), &responder(), &Verified(true), at(20))
        .unwrap();
    assert_eq!(denied.state, TaskProposalState::Denied);
    assert!(denied.task_settled);
    assert_eq!(
        port.deny(&id('1'), &responder(), &Verified(true), at(30))
            .unwrap(),
        denied
    );
    assert!(matches!(
        port.approve(
            &id('1'),
            &digest("salt-a"),
            &responder(),
            &Verified(true),
            at(40)
        ),
        Err(TaskProposalError::AlreadyDecided)
    ));
    assert_eq!(
        core.load_task(task_of('1')).unwrap().task.state,
        TaskState::Failed
    );
    assert_eq!(grants(&db), 0);
}

#[test]
fn expiry_is_inclusive_and_a_late_approval_is_refused() {
    let db = Db::new();
    let mut core = enabled(&db);
    let mut port = core.task_proposals();
    port.propose(&proposal('1', "salt-a"), at(10)).unwrap();
    port.propose(&proposal('2', "salt-b"), at(10)).unwrap();
    let due = 10 + TASK_PROPOSAL_LIFETIME_MS;

    let early = port.expire(&id('1'), at(due - 1)).unwrap();
    assert_eq!(early.state, TaskProposalState::Pending);
    let expired = port.expire(&id('1'), at(due)).unwrap();
    assert_eq!(expired.state, TaskProposalState::Expired);
    assert!(expired.task_settled);
    assert_eq!(port.expire(&id('1'), at(due + 1)).unwrap(), expired);
    assert!(matches!(
        port.approve(
            &id('1'),
            &digest("salt-a"),
            &responder(),
            &Verified(true),
            at(due + 2)
        ),
        Err(TaskProposalError::Expired)
    ));

    // Nobody called expire for the second one: the late approval records it.
    assert!(matches!(
        port.approve(
            &id('2'),
            &digest("salt-b"),
            &responder(),
            &Verified(true),
            at(due + 3)
        ),
        Err(TaskProposalError::Expired)
    ));
    assert_eq!(
        port.status(&id('2')).unwrap().unwrap().state,
        TaskProposalState::Expired
    );
    for suffix in ['1', '2'] {
        assert_eq!(
            core.load_task(task_of(suffix)).unwrap().task.state,
            TaskState::Failed
        );
    }
    assert_eq!(grants(&db), 0);
}

#[test]
fn an_approval_applies_only_to_its_own_proposal() {
    let db = Db::new();
    let mut core = enabled(&db);
    let mut port = core.task_proposals();
    port.propose(&proposal('1', "salt-a"), at(10)).unwrap();
    port.propose(&proposal('2', "salt-b"), at(11)).unwrap();

    assert!(matches!(
        port.approve(
            &id('2'),
            &digest("salt-a"),
            &responder(),
            &Verified(true),
            at(20)
        ),
        Err(TaskProposalError::DigestMismatch)
    ));
    assert!(matches!(
        port.approve(
            &id('3'),
            &digest("salt-a"),
            &responder(),
            &Verified(true),
            at(21)
        ),
        Err(TaskProposalError::NotFound)
    ));
    port.approve(
        &id('1'),
        &digest("salt-a"),
        &responder(),
        &Verified(true),
        at(22),
    )
    .unwrap();
    assert_eq!(
        port.status(&id('2')).unwrap().unwrap().state,
        TaskProposalState::Pending
    );
    assert_eq!(
        core.load_task(task_of('2')).unwrap().task.state,
        TaskState::WaitingApproval
    );
    assert_eq!(grants(&db), 1);
}

#[test]
fn a_different_content_digest_neither_approves_nor_replaces_a_proposal() {
    let db = Db::new();
    let mut core = enabled(&db);
    let mut port = core.task_proposals();
    let first = port.propose(&proposal('1', "salt-a"), at(10)).unwrap();
    assert_eq!(
        port.propose(&proposal('1', "salt-a"), at(20)).unwrap(),
        first
    );
    assert!(matches!(
        port.propose(&proposal('1', "salt-other"), at(30)),
        Err(TaskProposalError::Conflict)
    ));
    assert!(matches!(
        port.approve(
            &id('1'),
            &digest("salt-other"),
            &responder(),
            &Verified(true),
            at(40)
        ),
        Err(TaskProposalError::DigestMismatch)
    ));
    assert_eq!(port.status(&id('1')).unwrap(), Some(first));
    assert_eq!(db.count("SELECT COUNT(*) FROM approval_requests"), 1);
    assert_eq!(grants(&db), 0);
}

#[test]
fn an_unverified_responder_changes_nothing() {
    let db = Db::new();
    let mut core = enabled(&db);
    let mut port = core.task_proposals();
    let pending = port.propose(&proposal('1', "salt-a"), at(10)).unwrap();
    for outcome in [
        port.approve(
            &id('1'),
            &digest("salt-a"),
            &responder(),
            &Verified(false),
            at(20),
        ),
        port.deny(&id('1'), &responder(), &Verified(false), at(21)),
    ] {
        assert!(matches!(outcome, Err(TaskProposalError::NotAuthenticated)));
    }
    assert_eq!(port.status(&id('1')).unwrap(), Some(pending));
    assert_eq!(grants(&db), 0);
}

#[test]
fn pending_and_decided_proposals_survive_reopening() {
    let db = Db::new();
    let mut core = enabled(&db);
    let pending = core
        .task_proposals()
        .propose(&proposal('1', "salt-a"), at(10))
        .unwrap();
    core.task_proposals()
        .propose(&proposal('2', "salt-b"), at(11))
        .unwrap();
    core.shutdown().unwrap();

    let mut core = db.open(1);
    let report = core.recover(at(100), "restart-1").unwrap();
    assert_eq!(report.task_recovery.invariant_violations, 0);
    assert_eq!(
        core.task_proposals().status(&id('1')).unwrap(),
        Some(pending)
    );
    core.task_proposals()
        .approve(
            &id('1'),
            &digest("salt-a"),
            &responder(),
            &Verified(true),
            at(200),
        )
        .unwrap();
    core.task_proposals()
        .deny(&id('2'), &responder(), &Verified(true), at(201))
        .unwrap();
    core.shutdown().unwrap();

    let mut core = db.open(2);
    let report = core.recover(at(300), "restart-2").unwrap();
    assert_eq!(report.task_recovery.invariant_violations, 0);
    for (suffix, state, task) in [
        ('1', TaskProposalState::Approved, TaskState::Ready),
        ('2', TaskProposalState::Denied, TaskState::Failed),
    ] {
        let status = core.task_proposals().status(&id(suffix)).unwrap().unwrap();
        assert_eq!(status.state, state);
        assert!(status.task_settled);
        assert_eq!(core.load_task(task_of(suffix)).unwrap().task.state, task);
    }
    assert_eq!(grants(&db), 1);
}

#[test]
fn a_decision_is_durable_while_another_consumer_delays_the_task() {
    let db = Db::new();
    let mut core = enabled(&db);
    core.task_proposals()
        .propose(&proposal('1', "salt-a"), at(10))
        .unwrap();
    let other = Scheduler::new(
        Store::open(db.path(), &Fixed(START)).unwrap(),
        TaskEngine::new(Store::open(db.path(), &Fixed(START)).unwrap(), events(7)),
        events(7),
    );
    let lease = other
        .claim_event_consumer("other", at(15), at(60_000))
        .unwrap();

    let delayed = core
        .task_proposals()
        .approve(
            &id('1'),
            &digest("salt-a"),
            &responder(),
            &Verified(true),
            at(20),
        )
        .unwrap();
    assert_eq!(delayed.state, TaskProposalState::Approved);
    assert!(!delayed.task_settled);

    other.release_event_consumer(&lease).unwrap();
    let caught_up = core
        .task_proposals()
        .approve(
            &id('1'),
            &digest("salt-a"),
            &responder(),
            &Verified(true),
            at(30),
        )
        .unwrap();
    assert!(caught_up.task_settled);
    assert_eq!(
        core.load_task(task_of('1')).unwrap().task.state,
        TaskState::Ready
    );
    assert_eq!(grants(&db), 1);
}

#[test]
fn enabling_is_explicit_repeatable_and_keeps_an_existing_policy() {
    let db = Db::new();
    let mut core = db.open(0);
    assert!(matches!(
        core.task_proposals()
            .propose(&proposal('1', "salt-a"), at(1)),
        Err(TaskProposalError::NotEnabled)
    ));

    // A host policy that allows everything must not remove the human decision.
    let store = Store::open(db.path(), &Fixed(START)).unwrap();
    let allow = serea_policy::PolicyRule::new(
        "allow_everything",
        1_000,
        true,
        Default::default(),
        serea_policy::RuleDecision::Allow,
    )
    .unwrap();
    let revision = serea_policy::prepare_revision(
        &store,
        vec![allow],
        at(2),
        PolicyActorClass::Host,
        ActorId::new("policy-host").unwrap(),
        ReasonCode::new("POLICY_IMPORT").unwrap(),
    )
    .unwrap();
    serea_policy::activate_revision(
        &store,
        &events(5),
        &revision,
        at(3),
        SemVer::new("0.1.0").unwrap(),
    )
    .unwrap();

    core.task_proposals().enable(at(4)).unwrap();
    core.task_proposals().enable(at(5)).unwrap();
    assert_eq!(db.count("SELECT COUNT(*) FROM policy_revisions"), 1);
    assert_eq!(
        db.count("SELECT COUNT(*) FROM capability_registry_generations"),
        1
    );
    let status = core
        .task_proposals()
        .propose(&proposal('1', "salt-a"), at(10))
        .unwrap();
    assert_eq!(status.state, TaskProposalState::Pending);
}

#[test]
fn durable_text_is_fixed_and_refusals_echo_no_input() {
    let db = Db::new();
    let mut core = enabled(&db);
    core.task_proposals()
        .propose(&proposal('1', "salt-a"), at(10))
        .unwrap();
    assert_eq!(
        db.text("SELECT title FROM tasks"),
        "Add one task to the task book"
    );
    assert_eq!(
        db.text("SELECT summary FROM approval_requests"),
        "Add one task to the task book"
    );
    assert_eq!(
        db.text("SELECT scope FROM approval_request_actions"),
        r#"{"operation":"ADD_TASK","proposal_id":"prop_00000000000000000000000001"}"#
    );
    let refusal = core
        .task_proposals()
        .propose(&proposal('1', "salt-other"), at(20))
        .unwrap_err();
    for rendered in [refusal.to_string(), format!("{refusal:?}")] {
        assert!(!rendered.contains("prop_"), "{rendered}");
        assert!(!rendered.contains("sha256:"), "{rendered}");
    }
}

#[test]
fn a_proposal_interrupted_before_its_request_is_completed_by_proposing_again() {
    for (suffix, table) in [('1', "task_steps"), ('2', "approval_requests")] {
        let db = Db::new();
        let mut core = enabled(&db);
        let fault = rusqlite::Connection::open(db.path()).unwrap();
        fault
            .execute_batch(&format!(
                "CREATE TRIGGER injected BEFORE INSERT ON {table}
                 BEGIN SELECT RAISE(ABORT, 'injected'); END;"
            ))
            .unwrap();
        core.task_proposals()
            .propose(&proposal(suffix, "salt-a"), at(10))
            .unwrap_err();
        assert_eq!(core.task_proposals().status(&id(suffix)).unwrap(), None);
        fault.execute_batch("DROP TRIGGER injected").unwrap();
        drop(core);

        let mut core = db.open(1);
        let report = core.recover(at(20), "after-crash").unwrap();
        assert_eq!(report.task_recovery.invariant_violations, 0);
        let status = core
            .task_proposals()
            .propose(&proposal(suffix, "salt-a"), at(30))
            .unwrap();
        assert_eq!(status.state, TaskProposalState::Pending);
        assert_eq!(db.count("SELECT COUNT(*) FROM tasks"), 1);
        assert_eq!(db.count("SELECT COUNT(*) FROM approval_requests"), 1);
    }
}
