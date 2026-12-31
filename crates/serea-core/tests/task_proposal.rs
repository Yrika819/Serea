//! Stages 1 and 2 of the task-book line: proposal, decision, the one permit and
//! the device's report. No provider is invoked and no task content exists
//! anywhere in these tests' Core state.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};

use serea_core::Core;
use serea_core::task_proposal::{
    TASK_PROPOSAL_EXECUTION_WINDOW_MS, TASK_PROPOSAL_LIFETIME_MS, TASK_PROPOSAL_LIST_LIMIT,
    TaskProposal, TaskProposalAuthenticator, TaskProposalError, TaskProposalOperation,
    TaskProposalPermit, TaskProposalResponder, TaskProposalResult, TaskProposalState,
    UnfinishedTaskProposal,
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

/// The operation and content a call names again.
fn claim(suffix: char, operation: TaskProposalOperation, salted: &str) -> TaskProposal {
    TaskProposal {
        operation,
        ..proposal(suffix, salted)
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
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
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
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
            &responder(),
            &Verified(true),
            at(20),
        )
        .unwrap();
    let second = port
        .approve(
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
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
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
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
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
            &responder(),
            &Verified(true),
            at(due + 2)
        ),
        Err(TaskProposalError::Expired)
    ));

    // Nobody called expire for the second one: the late approval records it.
    assert!(matches!(
        port.approve(
            &claim('2', TaskProposalOperation::AddTask, "salt-b"),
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
            &claim('2', TaskProposalOperation::AddTask, "salt-a"),
            &responder(),
            &Verified(true),
            at(20)
        ),
        Err(TaskProposalError::DigestMismatch)
    ));
    assert!(matches!(
        port.approve(
            &claim('3', TaskProposalOperation::AddTask, "salt-a"),
            &responder(),
            &Verified(true),
            at(21)
        ),
        Err(TaskProposalError::NotFound)
    ));
    port.approve(
        &claim('1', TaskProposalOperation::AddTask, "salt-a"),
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
            &claim('1', TaskProposalOperation::AddTask, "salt-other"),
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
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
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
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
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
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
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
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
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
        r#"{"operation":"ADD_TASK","policy_revision":1,"proposal_id":"prop_00000000000000000000000001"}"#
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

/// The latest instant at which a proposal raised at offset 10 can be approved
/// is one millisecond before this.
const APPROVE_BEFORE: i64 = 10 + TASK_PROPOSAL_LIFETIME_MS - TASK_PROPOSAL_EXECUTION_WINDOW_MS;
const DUE: i64 = 10 + TASK_PROPOSAL_LIFETIME_MS;

fn approved(core: &mut Core, suffix: char, salted: &str) {
    let mut port = core.task_proposals();
    port.propose(&proposal(suffix, salted), at(10)).unwrap();
    port.approve(
        &claim(suffix, TaskProposalOperation::AddTask, salted),
        &responder(),
        &Verified(true),
        at(20),
    )
    .unwrap();
}

fn permit(
    core: &mut Core,
    suffix: char,
    salted: &str,
    offset: i64,
) -> Result<TaskProposalPermit, TaskProposalError> {
    core.task_proposals().permit(
        &claim(suffix, TaskProposalOperation::AddTask, salted),
        &responder(),
        &Verified(true),
        at(offset),
    )
}

fn report(
    core: &mut Core,
    suffix: char,
    result: TaskProposalResult,
    offset: i64,
) -> Result<Option<TaskProposalResult>, TaskProposalError> {
    core.task_proposals()
        .record_result(
            &claim(suffix, TaskProposalOperation::AddTask, "salt-a"),
            result,
            &responder(),
            &Verified(true),
            at(offset),
        )
        .map(|status| status.result)
}

fn result_of(core: &mut Core, suffix: char) -> Option<TaskProposalResult> {
    core.task_proposals()
        .status(&id(suffix))
        .unwrap()
        .unwrap()
        .result
}

/// Grant uses, remaining uses and started action steps.
fn spent(db: &Db) -> (i64, i64, i64) {
    (
        db.count("SELECT COUNT(*) FROM approval_grant_uses"),
        db.count("SELECT COALESCE(SUM(uses_remaining),0) FROM approval_grants"),
        db.count("SELECT COUNT(*) FROM task_steps WHERE kind='CAPABILITY' AND status<>'PLANNED'"),
    )
}

#[test]
fn a_permit_is_issued_once_and_names_only_what_the_device_needs() {
    let db = Db::new();
    let mut core = enabled(&db);
    approved(&mut core, '1', "salt-a");
    assert_eq!(result_of(&mut core, '1'), None);

    assert!(matches!(
        core.task_proposals().permit(
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
            &responder(),
            &Verified(false),
            at(30)
        ),
        Err(TaskProposalError::NotAuthenticated)
    ));
    assert_eq!(spent(&db), (0, 1, 0));

    let issued = permit(&mut core, '1', "salt-a", 40).unwrap();
    assert_eq!(
        issued,
        TaskProposalPermit {
            proposal_id: id('1'),
            operation: TaskProposalOperation::AddTask,
            content_digest: digest("salt-a"),
            idempotency_key: serea_protocol::IdempotencyKey::new(
                db.text("SELECT idempotency_key FROM task_steps WHERE kind='CAPABILITY'")
            )
            .unwrap(),
            expires_at: at(DUE),
        }
    );
    assert!(matches!(
        permit(&mut core, '1', "salt-a", 50),
        Err(TaskProposalError::AlreadyPermitted)
    ));
    assert_eq!(spent(&db), (1, 0, 1));
    assert_eq!(result_of(&mut core, '1'), Some(TaskProposalResult::Unknown));
    assert_eq!(
        core.load_task(task_of('1')).unwrap().task.state,
        TaskState::Executing
    );
}

#[test]
fn two_connections_asking_at_once_get_one_permit() {
    for round in 0..8 {
        let db = Db::new();
        let mut core = enabled(&db);
        approved(&mut core, '1', "salt-a");
        drop(core);

        let barrier = std::sync::Barrier::new(2);
        let outcomes: Vec<bool> = std::thread::scope(|scope| {
            let workers: Vec<_> = [1, 2]
                .map(|generation| {
                    let (db, barrier) = (&db, &barrier);
                    scope.spawn(move || {
                        let mut core = db.open(generation);
                        barrier.wait();
                        match permit(&mut core, '1', "salt-a", 30) {
                            Ok(_) => true,
                            Err(TaskProposalError::AlreadyPermitted) => false,
                            Err(error) => panic!("round {round}: {error:?}"),
                        }
                    })
                })
                .into_iter()
                .collect();
            workers
                .into_iter()
                .map(|worker| worker.join().unwrap())
                .collect()
        });
        assert_eq!(outcomes.iter().filter(|won| **won).count(), 1);
        assert_eq!(spent(&db), (1, 0, 1));
        assert_eq!(db.count("SELECT COUNT(*) FROM leases"), 1);
    }
}

#[test]
fn nothing_but_a_live_approval_of_the_same_content_is_permitted() {
    let db = Db::new();
    let mut core = enabled(&db);
    let mut port = core.task_proposals();
    for suffix in ['1', '2', '3', '4'] {
        port.propose(&proposal(suffix, "salt-a"), at(10)).unwrap();
    }
    port.deny(&id('2'), &responder(), &Verified(true), at(20))
        .unwrap();
    port.expire(&id('3'), at(DUE)).unwrap();
    port.approve(
        &claim('4', TaskProposalOperation::AddTask, "salt-a"),
        &responder(),
        &Verified(true),
        at(21),
    )
    .unwrap();

    assert!(matches!(
        permit(&mut core, '1', "salt-a", 30),
        Err(TaskProposalError::NotApproved)
    ));
    assert!(matches!(
        permit(&mut core, '2', "salt-a", 30),
        Err(TaskProposalError::AlreadyDecided)
    ));
    assert!(matches!(
        permit(&mut core, '3', "salt-a", 30),
        Err(TaskProposalError::Expired)
    ));
    assert!(matches!(
        permit(&mut core, '4', "salt-other", 30),
        Err(TaskProposalError::DigestMismatch)
    ));
    assert!(matches!(
        permit(&mut core, '4', "salt-a", DUE),
        Err(TaskProposalError::Expired)
    ));
    assert!(matches!(
        permit(&mut core, '5', "salt-a", 30),
        Err(TaskProposalError::NotFound)
    ));
    assert_eq!(spent(&db), (0, 1, 0));
    for suffix in ['1', '2', '3', '4'] {
        assert_eq!(result_of(&mut core, suffix), None);
    }
}

fn activate(db: &Db, decision: serea_policy::RuleDecision, name: &str) {
    let store = Store::open(db.path(), &Fixed(START)).unwrap();
    let rule =
        serea_policy::PolicyRule::new(name, 100, true, Default::default(), decision).unwrap();
    let revision = serea_policy::prepare_revision(
        &store,
        vec![rule],
        at(25),
        PolicyActorClass::Host,
        ActorId::new("policy-host").unwrap(),
        ReasonCode::new("POLICY_IMPORT").unwrap(),
    )
    .unwrap();
    serea_policy::activate_revision(
        &store,
        &events(5),
        &revision,
        at(26),
        SemVer::new("0.1.0").unwrap(),
    )
    .unwrap();
}

#[test]
fn any_policy_change_or_a_disabled_capability_refuses_the_permit() {
    for (decision, name) in [
        (
            serea_policy::RuleDecision::Deny(serea_policy::DenyReason::PolicyRuleDenied),
            "deny_everything",
        ),
        // Still asks for approval, but it is not the policy the person saw.
        (serea_policy::RuleDecision::RequireApproval, "ask_again"),
        (serea_policy::RuleDecision::Allow, "allow_everything"),
    ] {
        let db = Db::new();
        let mut core = enabled(&db);
        approved(&mut core, '1', "salt-a");
        activate(&db, decision, name);
        assert!(
            matches!(
                permit(&mut core, '1', "salt-a", 30),
                Err(TaskProposalError::Refused)
            ),
            "{name}"
        );
        assert_eq!(spent(&db), (0, 1, 0), "{name}");
    }

    // A change between proposal and decision refuses the permit too, while the
    // decision itself is still recorded.
    let db = Db::new();
    let mut core = enabled(&db);
    core.task_proposals()
        .propose(&proposal('1', "salt-a"), at(10))
        .unwrap();
    activate(
        &db,
        serea_policy::RuleDecision::RequireApproval,
        "ask_again",
    );
    let status = core
        .task_proposals()
        .approve(
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
            &responder(),
            &Verified(true),
            at(30),
        )
        .unwrap();
    assert_eq!(status.state, TaskProposalState::Approved);
    assert!(matches!(
        permit(&mut core, '1', "salt-a", 40),
        Err(TaskProposalError::Refused)
    ));
    assert_eq!(spent(&db), (0, 1, 0));

    let db = Db::new();
    let mut core = enabled(&db);
    approved(&mut core, '1', "salt-a");
    let store = Store::open(db.path(), &Fixed(START)).unwrap();
    serea_capability::CapabilityRegistry::set_overlay(
        &store,
        &events(5),
        serea_protocol::CapabilityId::new("device.tasks.create").unwrap(),
        0,
        serea_storage::CapabilityOverlayState::Disabled,
        false,
        at(25),
    )
    .unwrap();
    assert!(permit(&mut core, '1', "salt-a", 30).is_err());
    assert_eq!(spent(&db), (0, 1, 0));
}

#[test]
fn approval_closes_while_ten_minutes_of_execution_remain() {
    let db = Db::new();
    let mut core = enabled(&db);
    let mut port = core.task_proposals();
    let proposed = port.propose(&proposal('1', "salt-a"), at(10)).unwrap();
    port.propose(&proposal('2', "salt-a"), at(10)).unwrap();
    assert_eq!(proposed.approve_before, at(APPROVE_BEFORE));
    assert_eq!(proposed.expires_at, at(DUE));
    for offset in [APPROVE_BEFORE, DUE - 1] {
        assert!(matches!(
            port.approve(
                &claim('1', TaskProposalOperation::AddTask, "salt-a"),
                &responder(),
                &Verified(true),
                at(offset)
            ),
            Err(TaskProposalError::TooLateToApprove)
        ));
    }
    assert_eq!(grants(&db), 0);
    // Refusing is still possible, and so is expiring.
    assert_eq!(
        port.deny(&id('1'), &responder(), &Verified(true), at(APPROVE_BEFORE))
            .unwrap()
            .state,
        TaskProposalState::Denied
    );
    port.approve(
        &claim('2', TaskProposalOperation::AddTask, "salt-a"),
        &responder(),
        &Verified(true),
        at(APPROVE_BEFORE - 1),
    )
    .unwrap();
    let issued = permit(&mut core, '2', "salt-a", APPROVE_BEFORE - 1).unwrap();
    assert!(
        issued.expires_at.get() - at(APPROVE_BEFORE - 1).get() >= TASK_PROPOSAL_EXECUTION_WINDOW_MS
    );
}

#[test]
fn a_failure_inside_the_permit_transaction_spends_nothing() {
    for (table, event) in [
        (
            "approval_grant_uses",
            "BEFORE INSERT ON approval_grant_uses",
        ),
        ("leases", "BEFORE INSERT ON leases"),
        (
            "attempt",
            "BEFORE UPDATE OF status ON task_steps WHEN NEW.status='EXECUTING'",
        ),
    ] {
        let db = Db::new();
        let mut core = enabled(&db);
        approved(&mut core, '1', "salt-a");
        let fault = rusqlite::Connection::open(db.path()).unwrap();
        fault
            .execute_batch(&format!(
                "CREATE TRIGGER injected {event}
                 BEGIN SELECT RAISE(ABORT, 'injected'); END;"
            ))
            .unwrap();
        permit(&mut core, '1', "salt-a", 30).unwrap_err();
        assert_eq!(spent(&db), (0, 1, 0), "{table}");
        assert_eq!(db.count("SELECT COUNT(*) FROM leases"), 0, "{table}");
        assert_eq!(result_of(&mut core, '1'), None, "{table}");
        assert_eq!(
            core.load_task(task_of('1')).unwrap().task.state,
            TaskState::Ready,
            "{table}"
        );
        fault.execute_batch("DROP TRIGGER injected").unwrap();
        permit(&mut core, '1', "salt-a", 40).unwrap();
        assert_eq!(spent(&db), (1, 0, 1), "{table}");
    }
}

#[test]
fn a_crash_after_the_permit_never_reissues_it_and_the_result_arrives_late() {
    for (result, task) in [
        (TaskProposalResult::Succeeded, TaskState::Completed),
        (TaskProposalResult::Failed, TaskState::Failed),
    ] {
        let db = Db::new();
        let mut core = enabled(&db);
        approved(&mut core, '1', "salt-a");
        permit(&mut core, '1', "salt-a", 30).unwrap();
        drop(core);

        // Restart before the expiry, then after it.
        for (generation, offset) in [(1, 100), (2, DUE + 100)] {
            let mut core = db.open(generation);
            let recovered = core.recover(at(offset), "restart").unwrap();
            assert_eq!(recovered.task_recovery.invariant_violations, 0);
            assert_eq!(result_of(&mut core, '1'), Some(TaskProposalResult::Unknown));
            assert!(matches!(
                permit(&mut core, '1', "salt-a", offset + 1),
                Err(TaskProposalError::AlreadyPermitted)
            ));
            assert_eq!(spent(&db), (1, 0, 1));
        }
        let mut core = db.open(3);
        assert_eq!(
            core.load_task(task_of('1')).unwrap().task.state,
            TaskState::Blocked
        );
        assert_eq!(
            report(&mut core, '1', result, DUE + 200).unwrap(),
            Some(result)
        );
        assert_eq!(core.load_task(task_of('1')).unwrap().task.state, task);
        drop(core);

        let mut core = db.open(4);
        let recovered = core.recover(at(DUE + 300), "restart-again").unwrap();
        assert_eq!(recovered.task_recovery.invariant_violations, 0);
        assert_eq!(result_of(&mut core, '1'), Some(result));
        assert_eq!(core.load_task(task_of('1')).unwrap().task.state, task);
        assert_eq!(spent(&db), (1, 0, 1));
    }
}

#[test]
fn repeated_reports_agree_and_contradictions_are_refused() {
    use TaskProposalResult::{Failed, Succeeded, Unknown};
    for (first, opposite) in [(Succeeded, Failed), (Failed, Succeeded)] {
        let db = Db::new();
        let mut core = enabled(&db);
        approved(&mut core, '1', "salt-a");
        assert!(matches!(
            report(&mut core, '1', first, 25),
            Err(TaskProposalError::NotPermitted)
        ));
        permit(&mut core, '1', "salt-a", 30).unwrap();
        for offset in [40, 41] {
            assert_eq!(
                report(&mut core, '1', Unknown, offset).unwrap(),
                Some(Unknown)
            );
        }
        assert_eq!(
            core.load_task(task_of('1')).unwrap().task.state,
            TaskState::Blocked
        );
        assert!(matches!(
            core.task_proposals().record_result(
                &claim('1', TaskProposalOperation::AddTask, "salt-a"),
                first,
                &responder(),
                &Verified(false),
                at(42)
            ),
            Err(TaskProposalError::NotAuthenticated)
        ));
        assert!(matches!(
            core.task_proposals().record_result(
                &claim('1', TaskProposalOperation::AddTask, "salt-other"),
                first,
                &responder(),
                &Verified(true),
                at(43)
            ),
            Err(TaskProposalError::DigestMismatch)
        ));
        assert_eq!(result_of(&mut core, '1'), Some(Unknown));

        assert_eq!(report(&mut core, '1', first, 50).unwrap(), Some(first));
        let recorded = db.count("SELECT COUNT(*) FROM task_journal");
        assert_eq!(report(&mut core, '1', first, 51).unwrap(), Some(first));
        assert_eq!(report(&mut core, '1', Unknown, 52).unwrap(), Some(first));
        assert!(matches!(
            report(&mut core, '1', opposite, 53),
            Err(TaskProposalError::ResultConflict)
        ));
        assert_eq!(db.count("SELECT COUNT(*) FROM task_journal"), recorded);
        assert_eq!(result_of(&mut core, '1'), Some(first));
        assert_eq!(
            db.count("SELECT COUNT(*) FROM side_effect_receipts"),
            i64::from(first == Succeeded)
        );
    }
}

/// Every text and blob value of every table, one line each.
fn dump(db: &Db) -> Vec<(String, String)> {
    use rusqlite::types::ValueRef;
    let connection = rusqlite::Connection::open(db.path()).unwrap();
    let tables: Vec<String> = connection
        .prepare("SELECT name FROM sqlite_master WHERE type='table'")
        .unwrap()
        .query_map([], |row| row.get(0))
        .unwrap()
        .collect::<Result<_, _>>()
        .unwrap();
    let mut values = Vec::new();
    for table in tables {
        let mut statement = connection
            .prepare(&format!("SELECT * FROM \"{table}\""))
            .unwrap();
        let columns = statement.column_count();
        let mut rows = statement.query([]).unwrap();
        while let Some(row) = rows.next().unwrap() {
            for column in 0..columns {
                if let ValueRef::Text(bytes) | ValueRef::Blob(bytes) = row.get_ref(column).unwrap()
                {
                    values.push((table.clone(), String::from_utf8_lossy(bytes).into_owned()));
                }
            }
        }
    }
    values
}

#[test]
fn receipts_errors_and_events_hold_only_fixed_text() {
    let db = Db::new();
    let mut core = enabled(&db);
    approved(&mut core, '1', "salt-a");
    approved(&mut core, '2', "salt-a");
    permit(&mut core, '1', "salt-a", 30).unwrap();
    permit(&mut core, '2', "salt-a", 31).unwrap();
    report(&mut core, '1', TaskProposalResult::Succeeded, 40).unwrap();
    report(&mut core, '2', TaskProposalResult::Failed, 41).unwrap();

    assert_eq!(
        db.text("SELECT effect_summary FROM side_effect_receipts"),
        "Added one task to the task book"
    );
    assert_eq!(
        db.text("SELECT provider_reference FROM side_effect_receipts"),
        format!("proposal_receipts:{}", id('1').as_str())
    );
    assert_eq!(
        db.text("SELECT error_message FROM task_steps WHERE error_message IS NOT NULL"),
        "The device confirmed that nothing was written"
    );
    // The salted digest stays in the stored arguments and nowhere else.
    let secret = digest("salt-a");
    let holders: std::collections::BTreeSet<String> = dump(&db)
        .into_iter()
        .filter(|(_, value)| value.contains(secret.as_str()))
        .map(|(table, _)| table)
        .collect();
    assert_eq!(
        holders.into_iter().collect::<Vec<_>>(),
        ["blobs"],
        "digest appears only in the stored arguments"
    );
    let refusal = report(&mut core, '1', TaskProposalResult::Failed, 50).unwrap_err();
    for rendered in [refusal.to_string(), format!("{refusal:?}")] {
        assert!(!rendered.contains("prop_"), "{rendered}");
        assert!(!rendered.contains("sha256:"), "{rendered}");
    }
}

#[test]
fn a_decision_recorded_before_the_task_followed_survives_a_restart() {
    for (decision, state, task) in [
        ("approve", TaskProposalState::Approved, TaskState::Ready),
        ("deny", TaskProposalState::Denied, TaskState::Failed),
        ("expire", TaskProposalState::Expired, TaskState::Failed),
    ] {
        let db = Db::new();
        let mut core = enabled(&db);
        core.task_proposals()
            .propose(&proposal('1', "salt-a"), at(10))
            .unwrap();
        // Another consumer holds the wake stream, as if the process died right
        // after the decision was written.
        let other = Scheduler::new(
            Store::open(db.path(), &Fixed(START)).unwrap(),
            TaskEngine::new(Store::open(db.path(), &Fixed(START)).unwrap(), events(7)),
            events(7),
        );
        let decided_at = if decision == "expire" { DUE } else { 20 };
        other
            .claim_event_consumer("other", at(decided_at - 5), at(decided_at + 60_000))
            .unwrap();
        let mut port = core.task_proposals();
        let recorded = match decision {
            "approve" => port.approve(
                &claim('1', TaskProposalOperation::AddTask, "salt-a"),
                &responder(),
                &Verified(true),
                at(decided_at),
            ),
            "deny" => port.deny(&id('1'), &responder(), &Verified(true), at(decided_at)),
            _ => port.expire(&id('1'), at(decided_at)),
        }
        .unwrap();
        assert_eq!(recorded.state, state, "{decision}");
        assert!(!recorded.task_settled, "{decision}");
        drop(other);
        drop(core);

        let later = decided_at + 120_000;
        let mut core = db.open(1);
        let recovered = core.recover(at(later), "after-crash").unwrap();
        assert_eq!(
            recovered.task_recovery.invariant_violations, 0,
            "{decision}"
        );
        let mut port = core.task_proposals();
        let repeated = match decision {
            "approve" => port.approve(
                &claim('1', TaskProposalOperation::AddTask, "salt-a"),
                &responder(),
                &Verified(true),
                at(later + 1),
            ),
            "deny" => port.deny(&id('1'), &responder(), &Verified(true), at(later + 1)),
            _ => port.expire(&id('1'), at(later + 1)),
        }
        .unwrap();
        assert_eq!(repeated.state, state, "{decision}");
        assert!(repeated.task_settled, "{decision}");
        assert_eq!(
            core.load_task(task_of('1')).unwrap().task.state,
            task,
            "{decision}"
        );
        let recovered = core.recover(at(later + 2), "again").unwrap();
        assert_eq!(
            recovered.task_recovery.invariant_violations, 0,
            "{decision}"
        );
    }
}

#[test]
fn a_permit_first_applies_an_unreflected_decision_or_refuses() {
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
    core.task_proposals()
        .approve(
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
            &responder(),
            &Verified(true),
            at(20),
        )
        .unwrap();

    assert!(matches!(
        permit(&mut core, '1', "salt-a", 30),
        Err(TaskProposalError::NotSettled)
    ));
    assert_eq!(spent(&db), (0, 1, 0));
    other.release_event_consumer(&lease).unwrap();
    permit(&mut core, '1', "salt-a", 40).unwrap();
    assert_eq!(spent(&db), (1, 0, 1));
}

#[test]
fn a_reported_unknown_survives_a_restart_and_can_still_be_settled() {
    let db = Db::new();
    let mut core = enabled(&db);
    approved(&mut core, '1', "salt-a");
    permit(&mut core, '1', "salt-a", 30).unwrap();
    report(&mut core, '1', TaskProposalResult::Unknown, 40).unwrap();
    drop(core);

    let mut core = db.open(1);
    let recovered = core.recover(at(DUE + 100), "restart").unwrap();
    assert_eq!(recovered.task_recovery.invariant_violations, 0);
    assert_eq!(result_of(&mut core, '1'), Some(TaskProposalResult::Unknown));
    assert_eq!(
        report(&mut core, '1', TaskProposalResult::Succeeded, DUE + 200).unwrap(),
        Some(TaskProposalResult::Succeeded)
    );
    assert_eq!(
        core.load_task(task_of('1')).unwrap().task.state,
        TaskState::Completed
    );
}

#[test]
fn a_report_never_settles_a_lease_the_permit_did_not_take() {
    let db = Db::new();
    let mut core = enabled(&db);
    approved(&mut core, '1', "salt-a");
    permit(&mut core, '1', "salt-a", 30).unwrap();
    rusqlite::Connection::open(db.path())
        .unwrap()
        .execute_batch(
            "UPDATE leases SET owner='another-worker';
             UPDATE task_steps SET lease_owner='another-worker' WHERE lease_owner IS NOT NULL;",
        )
        .unwrap();
    report(&mut core, '1', TaskProposalResult::Succeeded, 40).unwrap_err();
    assert_eq!(result_of(&mut core, '1'), Some(TaskProposalResult::Unknown));
    assert_eq!(db.count("SELECT COUNT(*) FROM side_effect_receipts"), 0);
}

// ---- Stage 4: withdrawal and the unfinished list ----

fn withdraw(
    core: &mut Core,
    suffix: char,
    offset: i64,
) -> Result<TaskProposalState, TaskProposalError> {
    core.task_proposals()
        .withdraw(&id(suffix), &responder(), &Verified(true), at(offset))
        .map(|status| status.state)
}

fn unfinished(core: &mut Core) -> Vec<UnfinishedTaskProposal> {
    core.task_proposals()
        .unfinished(None, TASK_PROPOSAL_LIST_LIMIT)
        .unwrap()
}

fn assert_refused_as_withdrawn(core: &mut Core, suffix: char, offset: i64) {
    let mut port = core.task_proposals();
    assert!(matches!(
        port.approve(
            &claim(suffix, TaskProposalOperation::AddTask, "salt-a"),
            &responder(),
            &Verified(true),
            at(offset)
        ),
        Err(TaskProposalError::Withdrawn)
    ));
    assert!(matches!(
        port.deny(&id(suffix), &responder(), &Verified(true), at(offset)),
        Err(TaskProposalError::Withdrawn)
    ));
    assert!(matches!(
        permit(core, suffix, "salt-a", offset),
        Err(TaskProposalError::Withdrawn)
    ));
}

#[test]
fn a_withdrawn_proposal_can_be_neither_approved_nor_permitted_and_is_no_denial() {
    let db = Db::new();
    let mut core = enabled(&db);
    core.task_proposals()
        .propose(&proposal('1', "salt-a"), at(10))
        .unwrap();
    approved(&mut core, '2', "salt-a");

    for suffix in ['1', '2'] {
        assert_eq!(
            withdraw(&mut core, suffix, 30).unwrap(),
            TaskProposalState::Withdrawn
        );
        assert_eq!(
            withdraw(&mut core, suffix, 40).unwrap(),
            TaskProposalState::Withdrawn
        );
        assert_eq!(
            core.load_task(task_of(suffix)).unwrap().task.state,
            TaskState::Cancelled
        );
        assert_refused_as_withdrawn(&mut core, suffix, 50);
        let mut port = core.task_proposals();
        assert_eq!(
            port.propose(&proposal(suffix, "salt-a"), at(60))
                .unwrap()
                .state,
            TaskProposalState::Withdrawn
        );
        // Past the expiry a withdrawn proposal stays withdrawn.
        assert_eq!(
            port.expire(&id(suffix), at(DUE + 1)).unwrap().state,
            TaskProposalState::Withdrawn
        );
    }
    assert_eq!(
        db.count("SELECT COUNT(*) FROM approval_requests WHERE status='DENIED'"),
        0
    );
    assert_eq!(spent(&db).0, 0);
    assert_eq!(
        db.count("SELECT COUNT(*) FROM tasks WHERE state='READY'"),
        0
    );
    assert!(unfinished(&mut core).is_empty());

    drop(core);
    let mut core = db.open(1);
    let recovered = core.recover(at(DUE + 10), "restart").unwrap();
    assert_eq!(recovered.task_recovery.invariant_violations, 0);
    assert_refused_as_withdrawn(&mut core, '2', DUE + 20);
}

#[test]
fn withdrawal_is_refused_after_a_permit_and_leaves_decisions_that_already_ended() {
    let db = Db::new();
    let mut core = enabled(&db);
    approved(&mut core, '1', "salt-a");
    permit(&mut core, '1', "salt-a", 30).unwrap();
    assert!(matches!(
        withdraw(&mut core, '1', 40),
        Err(TaskProposalError::AlreadyPermitted)
    ));
    assert_eq!(result_of(&mut core, '1'), Some(TaskProposalResult::Unknown));
    report(&mut core, '1', TaskProposalResult::Succeeded, 50).unwrap();
    assert!(matches!(
        withdraw(&mut core, '1', 60),
        Err(TaskProposalError::AlreadyPermitted)
    ));

    let mut port = core.task_proposals();
    port.propose(&proposal('2', "salt-a"), at(70)).unwrap();
    port.deny(&id('2'), &responder(), &Verified(true), at(80))
        .unwrap();
    assert_eq!(
        withdraw(&mut core, '2', 90).unwrap(),
        TaskProposalState::Denied
    );
    assert!(matches!(
        withdraw(&mut core, '3', 90),
        Err(TaskProposalError::NotFound)
    ));
    core.task_proposals()
        .propose(&proposal('4', "salt-a"), at(100))
        .unwrap();
    assert!(matches!(
        core.task_proposals()
            .withdraw(&id('4'), &responder(), &Verified(false), at(110)),
        Err(TaskProposalError::NotAuthenticated)
    ));
    assert_eq!(unfinished(&mut core).len(), 1);
}

#[test]
fn the_unfinished_list_names_what_is_left_and_survives_a_restart() {
    let db = Db::new();
    let mut core = enabled(&db);
    core.task_proposals()
        .propose(&proposal('1', "salt-1"), at(10))
        .unwrap();
    approved(&mut core, '2', "salt-2");
    approved(&mut core, '3', "salt-3");
    permit(&mut core, '3', "salt-3", 30).unwrap();
    // Finished ones: succeeded, denied and withdrawn.
    approved(&mut core, '4', "salt-a");
    permit(&mut core, '4', "salt-a", 30).unwrap();
    report(&mut core, '4', TaskProposalResult::Succeeded, 40).unwrap();
    core.task_proposals()
        .propose(&proposal('5', "salt-5"), at(10))
        .unwrap();
    core.task_proposals()
        .deny(&id('5'), &responder(), &Verified(true), at(20))
        .unwrap();
    approved(&mut core, '6', "salt-6");
    withdraw(&mut core, '6', 30).unwrap();
    drop(core);

    let mut core = db.open(1);
    core.recover(at(100), "restart").unwrap();
    let journal = db.count("SELECT COUNT(*) FROM task_journal");
    let listed = unfinished(&mut core);
    assert_eq!(
        listed,
        [
            ('1', "salt-1", TaskProposalState::Pending, None),
            ('2', "salt-2", TaskProposalState::Approved, None),
            (
                '3',
                "salt-3",
                TaskProposalState::Approved,
                Some(TaskProposalResult::Unknown)
            ),
        ]
        .map(|(suffix, salted, state, result)| UnfinishedTaskProposal {
            proposal_id: id(suffix),
            state,
            operation: Some(TaskProposalOperation::AddTask),
            content_digest: Some(digest(salted)),
            expires_at: at(DUE),
            result,
        })
    );
    // One at a time, each page starting after the previous one.
    let mut paged = Vec::new();
    let mut after = None;
    while let Some(entry) = core
        .task_proposals()
        .unfinished(after.as_ref(), 1)
        .unwrap()
        .pop()
    {
        after = Some(entry.proposal_id.clone());
        paged.push(entry);
    }
    assert_eq!(paged, listed);
    assert_eq!(db.count("SELECT COUNT(*) FROM task_journal"), journal);
}

#[test]
fn a_proposal_interrupted_before_its_request_is_listed_and_withdrawn() {
    let db = Db::new();
    let mut core = enabled(&db);
    let fault = rusqlite::Connection::open(db.path()).unwrap();
    fault
        .execute_batch(
            "CREATE TRIGGER injected BEFORE INSERT ON approval_requests
             BEGIN SELECT RAISE(ABORT, 'injected'); END;",
        )
        .unwrap();
    core.task_proposals()
        .propose(&proposal('1', "salt-a"), at(10))
        .unwrap_err();
    fault.execute_batch("DROP TRIGGER injected").unwrap();
    drop(core);

    let mut core = db.open(1);
    core.recover(at(20), "after-crash").unwrap();
    let listed = unfinished(&mut core);
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].state, TaskProposalState::Pending);
    assert_eq!(listed[0].content_digest, Some(digest("salt-a")));
    assert_eq!(
        withdraw(&mut core, '1', 30).unwrap(),
        TaskProposalState::Withdrawn
    );
    assert_eq!(
        db.count("SELECT COUNT(*) FROM tasks WHERE state='READY'"),
        0
    );
    assert!(unfinished(&mut core).is_empty());
    assert!(matches!(
        core.task_proposals()
            .propose(&proposal('1', "salt-a"), at(40)),
        Err(TaskProposalError::Withdrawn)
    ));
}

#[test]
fn a_clock_that_moved_backwards_refuses_until_it_catches_up() {
    let db = Db::new();
    let mut core = enabled(&db);
    approved(&mut core, '1', "salt-a");
    approved(&mut core, '2', "salt-a");
    permit(&mut core, '2', "salt-a", 30).unwrap();

    withdraw(&mut core, '1', 5).unwrap_err();
    report(&mut core, '2', TaskProposalResult::Succeeded, 5).unwrap_err();
    assert_eq!(unfinished(&mut core).len(), 2);
    assert_eq!(result_of(&mut core, '2'), Some(TaskProposalResult::Unknown));

    assert_eq!(
        withdraw(&mut core, '1', 100).unwrap(),
        TaskProposalState::Withdrawn
    );
    assert_eq!(
        report(&mut core, '2', TaskProposalResult::Succeeded, 100).unwrap(),
        Some(TaskProposalResult::Succeeded)
    );
    assert!(unfinished(&mut core).is_empty());
}

#[test]
fn a_later_decision_wake_does_not_revive_a_withdrawn_proposal() {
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
    // Approved, but the Task has not followed yet.
    core.task_proposals()
        .approve(
            &claim('1', TaskProposalOperation::AddTask, "salt-a"),
            &responder(),
            &Verified(true),
            at(20),
        )
        .unwrap();
    assert_eq!(
        withdraw(&mut core, '1', 30).unwrap(),
        TaskProposalState::Withdrawn
    );
    other.release_event_consumer(&lease).unwrap();

    // Settling another proposal also processes the pending wake of the first.
    approved(&mut core, '2', "salt-a");
    assert_eq!(
        core.load_task(task_of('1')).unwrap().task.state,
        TaskState::Cancelled
    );
    assert_eq!(
        core.load_task(task_of('2')).unwrap().task.state,
        TaskState::Ready
    );
    assert_refused_as_withdrawn(&mut core, '1', 40);
}

// Completing and changing a task.

const CHANGES: [TaskProposalOperation; 2] = [
    TaskProposalOperation::CompleteTask,
    TaskProposalOperation::UpdateTask,
];

fn change(suffix: char, operation: TaskProposalOperation) -> TaskProposal {
    TaskProposal {
        operation,
        ..proposal(suffix, "salt-a")
    }
}

fn approve_as(
    core: &mut Core,
    suffix: char,
    operation: TaskProposalOperation,
    offset: i64,
) -> Result<TaskProposalState, TaskProposalError> {
    core.task_proposals()
        .approve(
            &claim(suffix, operation, "salt-a"),
            &responder(),
            &Verified(true),
            at(offset),
        )
        .map(|status| status.state)
}

fn permit_as(
    core: &mut Core,
    suffix: char,
    operation: TaskProposalOperation,
    offset: i64,
) -> Result<TaskProposalPermit, TaskProposalError> {
    core.task_proposals().permit(
        &claim(suffix, operation, "salt-a"),
        &responder(),
        &Verified(true),
        at(offset),
    )
}

fn report_as(
    core: &mut Core,
    suffix: char,
    operation: TaskProposalOperation,
    result: TaskProposalResult,
    offset: i64,
) -> Result<Option<TaskProposalResult>, TaskProposalError> {
    core.task_proposals()
        .record_result(
            &claim(suffix, operation, "salt-a"),
            result,
            &responder(),
            &Verified(true),
            at(offset),
        )
        .map(|status| status.result)
}

#[test]
fn completing_and_changing_need_a_person_and_are_permitted_once() {
    for (operation, wire, title, capability, applied) in [
        (
            TaskProposalOperation::CompleteTask,
            "COMPLETE_TASK",
            "Complete one task in the task book",
            "device.task_completion.write",
            "Completed one task in the task book",
        ),
        (
            TaskProposalOperation::UpdateTask,
            "UPDATE_TASK",
            "Change one task in the task book",
            "device.tasks.write",
            "Changed one task in the task book",
        ),
    ] {
        let db = Db::new();
        let mut core = enabled(&db);
        let status = core
            .task_proposals()
            .propose(&change('1', operation), at(10))
            .unwrap();
        assert_eq!(status.state, TaskProposalState::Pending);
        assert!(matches!(
            permit_as(&mut core, '1', operation, 15),
            Err(TaskProposalError::NotApproved)
        ));
        assert_eq!(db.text("SELECT title FROM tasks"), title);
        assert_eq!(db.text("SELECT summary FROM approval_requests"), title);
        assert_eq!(
            db.text("SELECT scope FROM approval_request_actions"),
            format!(
                r#"{{"operation":"{wire}","policy_revision":1,"proposal_id":"prop_00000000000000000000000001"}}"#
            )
        );
        assert_eq!(
            approve_as(&mut core, '1', operation, 20).unwrap(),
            TaskProposalState::Approved
        );
        let permit = permit_as(&mut core, '1', operation, 30).unwrap();
        assert_eq!(permit.operation, operation);
        assert!(matches!(
            permit_as(&mut core, '1', operation, 31),
            Err(TaskProposalError::AlreadyPermitted)
        ));
        assert_eq!(
            report_as(&mut core, '1', operation, TaskProposalResult::Succeeded, 40).unwrap(),
            Some(TaskProposalResult::Succeeded)
        );
        assert_eq!(db.count("SELECT COUNT(*) FROM approval_grants"), 1);
        assert_eq!(db.count("SELECT COUNT(*) FROM approval_grant_uses"), 1);
        assert_eq!(
            db.text("SELECT capability_id FROM side_effect_receipts"),
            capability
        );
        assert_eq!(
            db.text("SELECT effect_summary FROM side_effect_receipts"),
            applied
        );
    }
}

#[test]
fn an_allow_all_policy_does_not_remove_the_decision_on_a_change() {
    let db = Db::new();
    let mut core = db.open(0);
    activate(&db, serea_policy::RuleDecision::Allow, "allow_everything");
    core.task_proposals().enable(at(4)).unwrap();
    for (suffix, operation) in ['1', '2'].into_iter().zip(CHANGES) {
        let status = core
            .task_proposals()
            .propose(&change(suffix, operation), at(10))
            .unwrap();
        assert_eq!(status.state, TaskProposalState::Pending);
    }
    assert_eq!(grants(&db), 0);
}

#[test]
fn another_operation_is_neither_approved_permitted_nor_reported() {
    let all = [
        TaskProposalOperation::AddTask,
        TaskProposalOperation::CompleteTask,
        TaskProposalOperation::UpdateTask,
    ];
    for operation in all {
        let db = Db::new();
        let mut core = enabled(&db);
        core.task_proposals()
            .propose(&change('1', operation), at(10))
            .unwrap();
        let others: Vec<_> = all
            .into_iter()
            .filter(|other| *other != operation)
            .collect();
        for &other in &others {
            assert!(matches!(
                core.task_proposals().propose(&change('1', other), at(12)),
                Err(TaskProposalError::Conflict)
            ));
            assert!(matches!(
                approve_as(&mut core, '1', other, 14),
                Err(TaskProposalError::DigestMismatch)
            ));
        }
        approve_as(&mut core, '1', operation, 20).unwrap();
        for &other in &others {
            assert!(matches!(
                permit_as(&mut core, '1', other, 25),
                Err(TaskProposalError::DigestMismatch)
            ));
        }
        assert_eq!(spent(&db), (0, 1, 0));
        permit_as(&mut core, '1', operation, 30).unwrap();
        for &other in &others {
            assert!(matches!(
                report_as(&mut core, '1', other, TaskProposalResult::Succeeded, 40),
                Err(TaskProposalError::DigestMismatch)
            ));
        }
        assert_eq!(result_of(&mut core, '1'), Some(TaskProposalResult::Unknown));
    }
}

#[test]
fn an_interrupted_proposal_is_not_completed_as_another_operation() {
    let db = Db::new();
    let mut core = enabled(&db);
    let fault = rusqlite::Connection::open(db.path()).unwrap();
    fault
        .execute_batch(
            "CREATE TRIGGER injected BEFORE INSERT ON task_steps
             BEGIN SELECT RAISE(ABORT, 'injected'); END;",
        )
        .unwrap();
    core.task_proposals()
        .propose(&change('1', TaskProposalOperation::CompleteTask), at(10))
        .unwrap_err();
    fault.execute_batch("DROP TRIGGER injected").unwrap();
    assert!(matches!(
        core.task_proposals()
            .propose(&change('1', TaskProposalOperation::UpdateTask), at(20)),
        Err(TaskProposalError::Conflict)
    ));
    assert_eq!(
        unfinished(&mut core)[0].operation,
        None,
        "no step holds an operation yet"
    );
    assert_eq!(
        core.task_proposals()
            .propose(&change('1', TaskProposalOperation::CompleteTask), at(30))
            .unwrap()
            .state,
        TaskProposalState::Pending
    );
}

#[test]
fn a_change_left_by_a_crash_is_listed_with_its_operation_and_settled() {
    for operation in CHANGES {
        let db = Db::new();
        let mut core = enabled(&db);
        core.task_proposals()
            .propose(&change('1', operation), at(10))
            .unwrap();
        approve_as(&mut core, '1', operation, 20).unwrap();
        permit_as(&mut core, '1', operation, 30).unwrap();
        drop(core);

        let mut core = db.open(1);
        core.recover(at(100), "restart").unwrap();
        let listed = unfinished(&mut core);
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].operation, Some(operation));
        assert_eq!(listed[0].result, Some(TaskProposalResult::Unknown));
        assert_eq!(
            report_as(&mut core, '1', operation, TaskProposalResult::Failed, 110).unwrap(),
            Some(TaskProposalResult::Failed)
        );
        assert!(unfinished(&mut core).is_empty());
    }
}

// A store written by main, whose registry can only add a task.

fn add_only_store() -> Db {
    let db = Db::new();
    rusqlite::Connection::open(db.path())
        .unwrap()
        .execute_batch(include_str!("fixtures/task_proposal_add_only_registry.sql"))
        .unwrap();
    db
}

#[test]
fn the_add_only_registry_is_updated_once_and_its_proposals_are_only_settled() {
    let db = add_only_store();
    assert_eq!(
        db.count("SELECT COUNT(*) FROM capability_registry_generations"),
        1
    );
    let mut core = db.open(1);
    core.recover(at(100), "update").unwrap();
    core.task_proposals().enable(at(100)).unwrap();
    core.task_proposals().enable(at(101)).unwrap();
    assert_eq!(
        db.count("SELECT COUNT(*) FROM capability_registry_generations"),
        2
    );
    assert_eq!(
        db.count("SELECT active_generation_id FROM capability_registry_state"),
        2
    );
    assert_eq!(db.count("SELECT COUNT(*) FROM policy_revisions"), 1);

    let listed = unfinished(&mut core);
    let left: Vec<_> = listed
        .iter()
        .map(|entry| {
            (
                entry.proposal_id.clone(),
                entry.state,
                entry.operation,
                entry.result,
            )
        })
        .collect();
    let add = Some(TaskProposalOperation::AddTask);
    let unknown = Some(TaskProposalResult::Unknown);
    assert_eq!(
        left,
        [
            (id('1'), TaskProposalState::Pending, add, None),
            (id('2'), TaskProposalState::Approved, add, None),
            (id('3'), TaskProposalState::Approved, add, unknown),
            (id('4'), TaskProposalState::Approved, add, unknown),
            (id('5'), TaskProposalState::Pending, add, None),
        ]
    );

    // Nothing from before is executed under the new registry.
    let grants_before = grants(&db);
    let spent_before = spent(&db);
    assert!(matches!(
        approve_as(&mut core, '1', TaskProposalOperation::AddTask, 110),
        Err(TaskProposalError::Refused)
    ));
    assert!(matches!(
        permit_as(&mut core, '2', TaskProposalOperation::AddTask, 120),
        Err(TaskProposalError::Refused)
    ));
    assert!(
        core.task_proposals()
            .propose(&proposal('5', "salt-a"), at(125))
            .is_err()
    );
    assert_eq!(grants(&db), grants_before);
    assert_eq!(spent(&db), spent_before);

    // It is withdrawn or its report recorded, as at any start.
    for suffix in ['1', '2', '5'] {
        assert_eq!(
            withdraw(&mut core, suffix, 130).unwrap(),
            TaskProposalState::Withdrawn
        );
    }
    let add = TaskProposalOperation::AddTask;
    assert_eq!(
        report_as(&mut core, '3', add, TaskProposalResult::Succeeded, 140).unwrap(),
        Some(TaskProposalResult::Succeeded)
    );
    assert_eq!(
        report_as(&mut core, '4', add, TaskProposalResult::Failed, 150).unwrap(),
        Some(TaskProposalResult::Failed)
    );
    assert_eq!(
        result_of(&mut core, '6'),
        Some(TaskProposalResult::Succeeded)
    );
    assert!(unfinished(&mut core).is_empty());

    // New proposals of every kind work.
    for (suffix, operation) in ['7', '8', '9'].into_iter().zip([
        TaskProposalOperation::AddTask,
        TaskProposalOperation::CompleteTask,
        TaskProposalOperation::UpdateTask,
    ]) {
        core.task_proposals()
            .propose(&change(suffix, operation), at(200))
            .unwrap();
        approve_as(&mut core, suffix, operation, 210).unwrap();
        permit_as(&mut core, suffix, operation, 220).unwrap();
        assert_eq!(
            report_as(
                &mut core,
                suffix,
                operation,
                TaskProposalResult::Succeeded,
                230
            )
            .unwrap(),
            Some(TaskProposalResult::Succeeded)
        );
    }
}

#[test]
fn a_pending_add_from_before_the_update_can_still_be_denied() {
    let db = add_only_store();
    let mut core = db.open(1);
    core.recover(at(100), "update").unwrap();
    core.task_proposals().enable(at(100)).unwrap();
    let status = core
        .task_proposals()
        .deny(&id('1'), &responder(), &Verified(true), at(110))
        .unwrap();
    assert_eq!(status.state, TaskProposalState::Denied);
}

#[test]
fn a_registry_that_is_not_the_add_only_one_is_left_as_it_is() {
    for tamper in [
        "UPDATE capability_registry_generations SET manifest_digest = 'sha256:' || printf('%064d', 0)",
        "UPDATE capability_registry_generations SET schema_catalog_digest = 'sha256:' || printf('%064d', 0)",
        "DELETE FROM capability_generation_defaults",
    ] {
        let db = add_only_store();
        let edit = rusqlite::Connection::open(db.path()).unwrap();
        // The store guards these rows, so the guards are taken off first.
        let guards: Vec<String> = edit
            .prepare("SELECT name FROM sqlite_master WHERE type = 'trigger'")
            .unwrap()
            .query_map([], |row| row.get(0))
            .unwrap()
            .map(Result::unwrap)
            .collect();
        let saved: Vec<String> = edit
            .prepare("SELECT sql FROM sqlite_master WHERE type = 'trigger'")
            .unwrap()
            .query_map([], |row| row.get(0))
            .unwrap()
            .map(Result::unwrap)
            .collect();
        for name in &guards {
            edit.execute_batch(&format!("DROP TRIGGER \"{name}\""))
                .unwrap();
        }
        assert!(edit.execute(tamper, []).unwrap() > 0, "{tamper}");
        for sql in &saved {
            edit.execute_batch(sql).unwrap();
        }
        drop(edit);

        let mut core = db.open(1);
        let refused = core.task_proposals().enable(at(100)).unwrap_err();
        assert!(
            matches!(
                refused,
                TaskProposalError::RegistryInUse | TaskProposalError::Refused
            ),
            "{tamper}: {refused:?}"
        );
        assert_eq!(
            db.count("SELECT COUNT(*) FROM capability_registry_generations"),
            1,
            "{tamper}"
        );
    }
}
