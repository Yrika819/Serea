//! The bridge functions of the task-proposal validation build.
#![cfg(feature = "task-proposal-dev")]

use serea_android_bridge::{
    TaskProposalBridgeError as Error, TaskProposalBridgeOperation as Operation,
    TaskProposalBridgeResult as Outcome, TaskProposalBridgeState as State, close, initialize,
    task_proposal_approve, task_proposal_deny, task_proposal_expire, task_proposal_open,
    task_proposal_permit, task_proposal_propose, task_proposal_record_result, task_proposal_status,
    task_proposal_unfinished, task_proposal_withdraw,
};
use std::path::PathBuf;
use std::sync::{Mutex, MutexGuard};

/// The bridge holds one Core per process, so these tests take turns.
static TURN: Mutex<()> = Mutex::new(());

const PROPOSAL: &str = "prop_01ARZ3NDEKTSV4RRFFQ69G5FAV";
const OTHER_SESSION: &str = "ses_01ARZ3NDEKTSV4RRFFQ69G5FAV";

struct Db {
    directory: PathBuf,
    handle: u64,
    _turn: MutexGuard<'static, ()>,
}

impl Db {
    fn open() -> Self {
        let turn = TURN.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut random = [0_u8; 8];
        getrandom::fill(&mut random).unwrap();
        let directory = std::env::temp_dir().join(format!(
            "serea-bridge-proposal-{}-{}",
            std::process::id(),
            u64::from_ne_bytes(random)
        ));
        std::fs::create_dir(&directory).unwrap();
        let handle = initialize(Self::path(&directory)).unwrap();
        Self {
            directory,
            handle,
            _turn: turn,
        }
    }

    fn path(directory: &std::path::Path) -> String {
        directory.join("core.db").to_str().unwrap().to_owned()
    }

    fn reopen(&mut self) {
        close(self.handle).unwrap();
        self.handle = initialize(Self::path(&self.directory)).unwrap();
    }

    fn contains(&self, needle: &str) -> bool {
        std::fs::read_dir(&self.directory).unwrap().any(|entry| {
            let bytes = std::fs::read(entry.unwrap().path()).unwrap();
            bytes
                .windows(needle.len())
                .any(|window| window == needle.as_bytes())
        })
    }
}

impl Drop for Db {
    fn drop(&mut self) {
        let _ = close(self.handle);
        let _ = std::fs::remove_dir_all(&self.directory);
    }
}

fn digest(fill: char) -> String {
    format!("sha256:{}", fill.to_string().repeat(64))
}

fn propose(db: &Db) {
    let status =
        task_proposal_propose(db.handle, PROPOSAL.into(), Operation::AddTask, digest('a')).unwrap();
    assert_eq!(status.state, State::Pending);
    assert_eq!(status.result, None);
}

#[test]
fn approve_permit_and_report_once() {
    let db = Db::open();
    let session = task_proposal_open(db.handle).unwrap();
    propose(&db);
    let approved = task_proposal_approve(
        db.handle,
        session.clone(),
        PROPOSAL.into(),
        Operation::AddTask,
        digest('a'),
    )
    .unwrap();
    assert_eq!(approved.state, State::Approved);
    assert!(approved.task_settled);
    let report = |outcome| {
        task_proposal_record_result(
            db.handle,
            session.clone(),
            PROPOSAL.into(),
            Operation::AddTask,
            digest('a'),
            outcome,
        )
    };
    assert_eq!(report(Outcome::Succeeded), Err(Error::NotPermitted));

    let permit = task_proposal_permit(
        db.handle,
        session.clone(),
        PROPOSAL.into(),
        Operation::AddTask,
        digest('a'),
    )
    .unwrap();
    assert_eq!(permit.proposal_id, PROPOSAL);
    assert_eq!(permit.operation, Operation::AddTask);
    assert_eq!(permit.content_digest, digest('a'));
    assert!(!permit.idempotency_key.is_empty());
    assert_eq!(permit.expires_at_ms, approved.expires_at_ms);
    assert_eq!(
        task_proposal_permit(
            db.handle,
            session.clone(),
            PROPOSAL.into(),
            Operation::AddTask,
            digest('a')
        ),
        Err(Error::AlreadyPermitted)
    );

    assert_eq!(
        report(Outcome::Succeeded).unwrap().result,
        Some(Outcome::Succeeded)
    );
    assert_eq!(
        report(Outcome::Succeeded).unwrap().result,
        Some(Outcome::Succeeded)
    );
    assert_eq!(report(Outcome::Failed), Err(Error::ResultConflict));
    assert_eq!(
        task_proposal_status(db.handle, PROPOSAL.into())
            .unwrap()
            .unwrap()
            .result,
        Some(Outcome::Succeeded)
    );
}

#[test]
fn only_this_cores_session_value_can_decide_permit_or_report() {
    let db = Db::open();
    assert_eq!(
        task_proposal_propose(db.handle, PROPOSAL.into(), Operation::AddTask, digest('a')),
        Err(Error::NotEnabled)
    );
    let session = task_proposal_open(db.handle).unwrap();
    assert_eq!(
        task_proposal_open(db.handle),
        Err(Error::SessionAlreadyIssued)
    );
    propose(&db);
    for wrong in [OTHER_SESSION, "", "not-a-session"] {
        let wrong = wrong.to_owned();
        assert_eq!(
            task_proposal_approve(
                db.handle,
                wrong.clone(),
                PROPOSAL.into(),
                Operation::AddTask,
                digest('a')
            ),
            Err(Error::NotAuthenticated)
        );
        assert_eq!(
            task_proposal_deny(db.handle, wrong.clone(), PROPOSAL.into()),
            Err(Error::NotAuthenticated)
        );
        assert_eq!(
            task_proposal_permit(
                db.handle,
                wrong.clone(),
                PROPOSAL.into(),
                Operation::AddTask,
                digest('a')
            ),
            Err(Error::NotAuthenticated)
        );
        assert_eq!(
            task_proposal_record_result(
                db.handle,
                wrong,
                PROPOSAL.into(),
                Operation::AddTask,
                digest('a'),
                Outcome::Succeeded
            ),
            Err(Error::NotAuthenticated)
        );
    }
    let status = task_proposal_status(db.handle, PROPOSAL.into())
        .unwrap()
        .unwrap();
    assert_eq!(status.state, State::Pending);
    task_proposal_approve(
        db.handle,
        session,
        PROPOSAL.into(),
        Operation::AddTask,
        digest('a'),
    )
    .unwrap();
}

#[test]
fn a_reopened_core_refuses_the_old_session_and_takes_the_late_report() {
    let mut db = Db::open();
    let first = task_proposal_open(db.handle).unwrap();
    propose(&db);
    task_proposal_approve(
        db.handle,
        first.clone(),
        PROPOSAL.into(),
        Operation::AddTask,
        digest('a'),
    )
    .unwrap();
    task_proposal_permit(
        db.handle,
        first.clone(),
        PROPOSAL.into(),
        Operation::AddTask,
        digest('a'),
    )
    .unwrap();
    let closed = db.handle;
    db.reopen();
    assert_eq!(
        task_proposal_status(closed, PROPOSAL.into()),
        Err(Error::InvalidHandle)
    );
    // No session is issued yet for the new Core.
    assert_eq!(
        task_proposal_record_result(
            db.handle,
            first.clone(),
            PROPOSAL.into(),
            Operation::AddTask,
            digest('a'),
            Outcome::Succeeded
        ),
        Err(Error::NotAuthenticated)
    );
    let second = task_proposal_open(db.handle).unwrap();
    assert_ne!(first, second);
    assert_eq!(
        task_proposal_permit(
            db.handle,
            first,
            PROPOSAL.into(),
            Operation::AddTask,
            digest('a')
        ),
        Err(Error::NotAuthenticated)
    );
    assert_eq!(
        task_proposal_permit(
            db.handle,
            second.clone(),
            PROPOSAL.into(),
            Operation::AddTask,
            digest('a')
        ),
        Err(Error::AlreadyPermitted)
    );
    let status = task_proposal_record_result(
        db.handle,
        second,
        PROPOSAL.into(),
        Operation::AddTask,
        digest('a'),
        Outcome::Succeeded,
    )
    .unwrap();
    assert_eq!(status.result, Some(Outcome::Succeeded));
}

#[test]
fn a_denied_or_changed_proposal_gets_no_permit() {
    let db = Db::open();
    let session = task_proposal_open(db.handle).unwrap();
    propose(&db);
    assert_eq!(
        task_proposal_approve(
            db.handle,
            session.clone(),
            PROPOSAL.into(),
            Operation::AddTask,
            digest('b')
        ),
        Err(Error::DigestMismatch)
    );
    assert_eq!(
        task_proposal_permit(
            db.handle,
            session.clone(),
            PROPOSAL.into(),
            Operation::AddTask,
            digest('a')
        ),
        Err(Error::NotApproved)
    );
    // Not overdue, so nothing changes.
    assert_eq!(
        task_proposal_expire(db.handle, PROPOSAL.into())
            .unwrap()
            .state,
        State::Pending
    );
    assert_eq!(
        task_proposal_deny(db.handle, session.clone(), PROPOSAL.into())
            .unwrap()
            .state,
        State::Denied
    );
    assert_eq!(
        task_proposal_approve(
            db.handle,
            session.clone(),
            PROPOSAL.into(),
            Operation::AddTask,
            digest('a')
        ),
        Err(Error::AlreadyDecided)
    );
    assert_eq!(
        task_proposal_permit(
            db.handle,
            session,
            PROPOSAL.into(),
            Operation::AddTask,
            digest('a')
        ),
        Err(Error::AlreadyDecided)
    );
}

#[test]
fn malformed_values_are_refused_before_core() {
    let db = Db::open();
    task_proposal_open(db.handle).unwrap();
    for (proposal, content) in [
        ("prop_short".to_owned(), digest('a')),
        (PROPOSAL.to_owned(), "a task title".to_owned()),
    ] {
        assert_eq!(
            task_proposal_propose(db.handle, proposal, Operation::AddTask, content),
            Err(Error::InvalidInput)
        );
    }
    assert_eq!(task_proposal_status(db.handle, PROPOSAL.into()), Ok(None));
    assert_eq!(
        task_proposal_status(db.handle + 1000, PROPOSAL.into()),
        Err(Error::InvalidHandle)
    );
    // Windows refuses to read the owner lock while the Core holds it.
    close(db.handle).unwrap();
    assert!(!db.contains("a task title"));
}

#[test]
fn a_reopened_core_lists_what_is_left_and_withdraws_the_unpermitted_one() {
    let mut db = Db::open();
    let first = task_proposal_open(db.handle).unwrap();
    propose(&db);
    task_proposal_approve(
        db.handle,
        first.clone(),
        PROPOSAL.into(),
        Operation::AddTask,
        digest('a'),
    )
    .unwrap();
    db.reopen();
    let second = task_proposal_open(db.handle).unwrap();

    assert_eq!(
        task_proposal_unfinished(db.handle, first.clone(), None, 64),
        Err(Error::NotAuthenticated)
    );
    assert_eq!(
        task_proposal_withdraw(db.handle, first, PROPOSAL.into()),
        Err(Error::NotAuthenticated)
    );
    let listed = task_proposal_unfinished(db.handle, second.clone(), None, 64).unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].proposal_id, PROPOSAL);
    assert_eq!(listed[0].state, State::Approved);
    assert_eq!(listed[0].content_digest, Some(digest('a')));
    assert_eq!(listed[0].result, None);
    assert_eq!(
        task_proposal_unfinished(db.handle, second.clone(), Some(PROPOSAL.into()), 64),
        Ok(Vec::new())
    );

    let withdrawn = task_proposal_withdraw(db.handle, second.clone(), PROPOSAL.into()).unwrap();
    assert_eq!(withdrawn.state, State::Withdrawn);
    assert_eq!(
        task_proposal_permit(
            db.handle,
            second.clone(),
            PROPOSAL.into(),
            Operation::AddTask,
            digest('a')
        ),
        Err(Error::Withdrawn)
    );
    assert_eq!(
        task_proposal_approve(
            db.handle,
            second.clone(),
            PROPOSAL.into(),
            Operation::AddTask,
            digest('a')
        ),
        Err(Error::Withdrawn)
    );
    assert_eq!(
        task_proposal_unfinished(db.handle, second, None, 64),
        Ok(Vec::new())
    );
}

#[test]
fn completing_and_changing_are_refused_under_another_operation() {
    for operation in [Operation::CompleteTask, Operation::UpdateTask] {
        let mut db = Db::open();
        let session = task_proposal_open(db.handle).unwrap();
        task_proposal_propose(db.handle, PROPOSAL.into(), operation, digest('a')).unwrap();
        assert_eq!(
            task_proposal_approve(
                db.handle,
                session.clone(),
                PROPOSAL.into(),
                Operation::AddTask,
                digest('a')
            ),
            Err(Error::DigestMismatch)
        );
        task_proposal_approve(
            db.handle,
            session.clone(),
            PROPOSAL.into(),
            operation,
            digest('a'),
        )
        .unwrap();
        assert_eq!(
            task_proposal_permit(
                db.handle,
                session.clone(),
                PROPOSAL.into(),
                Operation::AddTask,
                digest('a')
            ),
            Err(Error::DigestMismatch)
        );
        let permit =
            task_proposal_permit(db.handle, session, PROPOSAL.into(), operation, digest('a'))
                .unwrap();
        assert_eq!(permit.operation, operation);

        db.reopen();
        let session = task_proposal_open(db.handle).unwrap();
        let listed = task_proposal_unfinished(db.handle, session.clone(), None, 64).unwrap();
        assert_eq!(listed[0].operation, Some(operation));
        let report = |operation| {
            task_proposal_record_result(
                db.handle,
                session.clone(),
                PROPOSAL.into(),
                operation,
                digest('a'),
                Outcome::Succeeded,
            )
        };
        assert_eq!(report(Operation::AddTask), Err(Error::DigestMismatch));
        assert_eq!(report(operation).unwrap().result, Some(Outcome::Succeeded));
    }
}
