#![cfg(feature = "p7-memory-integration-dev")]

//! Verifies the opt-in adapter through the public crate dependency surface.

use serea_core::dev_memory::{DevMemoryAdapter, stable_synthetic_deletion_operation_id};
use serea_protocol::{Clock, EpochMillis};
use serea_storage::{
    MemoryClass, P7DevCompletedConversation, P7DevConnection, P7DevExtractionError,
    P7DevForgetStatus, P7DevTurn, P7DevTurnClass, P7DevTurnRole, StoreError,
};
use serea_testkit::TestClock;
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

static NEXT: AtomicU64 = AtomicU64::new(1);

// `File::try_lock` turns a contended platform lock into a bare WouldBlock.
// Other tests spawn subprocesses; an inherited descriptor may briefly retain
// the lock between fork and exec. Retry only that bare error, never a logical
// queue-full error carrying its own message. The bound preserves failure for
// sustained contention and does not change production locking behavior.
fn retry_transient_queue_lock<T>(
    mut action: impl FnMut() -> std::io::Result<T>,
) -> std::io::Result<T> {
    for attempt in 0..=50 {
        match action() {
            Err(error)
                if error.kind() == std::io::ErrorKind::WouldBlock
                    && error.get_ref().is_none()
                    && error.raw_os_error().is_none()
                    && attempt < 50 =>
            {
                std::thread::sleep(std::time::Duration::from_millis(10));
            }
            result => return result,
        }
    }
    unreachable!("the last attempt always returns")
}

/// `retrieve` maps the same short-lived inherited queue lock to StoreError::Busy.
/// Retry only that documented retryable category; all authority/refusal errors remain immediate.
fn retry_transient_store_busy<T>(
    mut action: impl FnMut() -> Result<T, StoreError>,
) -> Result<T, StoreError> {
    for attempt in 0..=50 {
        match action() {
            Err(StoreError::Busy) if attempt < 50 => {
                std::thread::sleep(std::time::Duration::from_millis(10));
            }
            result => return result,
        }
    }
    unreachable!("the last attempt always returns")
}

/// The development Forget API currently collapses lock contention and durable
/// I/O faults to `LedgerError::Io`. Retrying the same idempotent operation is
/// bounded and still surfaces persistent failures; logical refusals are immediate.
fn retry_transient_ledger_io<T>(
    mut action: impl FnMut() -> Result<T, serea_storage::p7_gate_c::LedgerError>,
) -> Result<T, serea_storage::p7_gate_c::LedgerError> {
    for attempt in 0..=50 {
        match action() {
            Err(serea_storage::p7_gate_c::LedgerError::Io) if attempt < 50 => {
                std::thread::sleep(std::time::Duration::from_millis(10));
            }
            result => return result,
        }
    }
    unreachable!("the last attempt always returns")
}

#[test]
fn transient_lock_retry_is_bounded_and_never_retries_queue_full() {
    let mut calls = 0;
    let result = retry_transient_queue_lock(|| {
        calls += 1;
        if calls < 3 {
            Err(std::io::ErrorKind::WouldBlock.into())
        } else {
            Ok(7)
        }
    });
    assert_eq!(result.unwrap(), 7);
    assert_eq!(calls, 3);
    let mut full_calls = 0;
    let result: std::io::Result<()> = retry_transient_queue_lock(|| {
        full_calls += 1;
        Err(std::io::Error::new(
            std::io::ErrorKind::WouldBlock,
            "synthetic queue full",
        ))
    });
    assert_eq!(result.unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
    assert_eq!(full_calls, 1);
    let mut busy_calls = 0;
    let busy_retry = retry_transient_store_busy(|| {
        busy_calls += 1;
        if busy_calls < 3 {
            Err(StoreError::Busy)
        } else {
            Ok(9)
        }
    });
    assert_eq!(busy_retry.unwrap(), 9);
    assert_eq!(busy_calls, 3);
    let mut fenced_calls = 0;
    let fenced: Result<(), StoreError> = retry_transient_store_busy(|| {
        fenced_calls += 1;
        Err(StoreError::LeaseFenced)
    });
    assert_eq!(fenced.unwrap_err(), StoreError::LeaseFenced);
    assert_eq!(fenced_calls, 1);
    let mut ledger_calls = 0;
    let ledger_retry = retry_transient_ledger_io(|| {
        ledger_calls += 1;
        if ledger_calls < 3 {
            Err(serea_storage::p7_gate_c::LedgerError::Io)
        } else {
            Ok(11)
        }
    });
    assert_eq!(ledger_retry.unwrap(), 11);
    assert_eq!(ledger_calls, 3);
    let mut ledger_refusal_calls = 0;
    let ledger_refusal: Result<(), serea_storage::p7_gate_c::LedgerError> =
        retry_transient_ledger_io(|| {
            ledger_refusal_calls += 1;
            Err(serea_storage::p7_gate_c::LedgerError::Invalid)
        });
    assert_eq!(
        ledger_refusal.unwrap_err(),
        serea_storage::p7_gate_c::LedgerError::Invalid
    );
    assert_eq!(ledger_refusal_calls, 1);
    let mut lock_calls = 0;
    let result: std::io::Result<()> = retry_transient_queue_lock(|| {
        lock_calls += 1;
        Err(std::io::ErrorKind::WouldBlock.into())
    });
    assert_eq!(result.unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
    assert_eq!(lock_calls, 51);
}

struct Scratch(PathBuf);

impl Scratch {
    fn new() -> Self {
        let path = std::env::temp_dir().join(format!(
            "serea-core-p7-dev-external-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir_all(&path).unwrap();
        Self(path)
    }

    fn database(&self) -> PathBuf {
        self.0.join("memory.sqlite")
    }
    fn ledger(&self) -> PathBuf {
        self.0.join("forget.ledger")
    }
    fn checkpoint(&self) -> PathBuf {
        self.0.join("checkpoint")
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

struct FailFirstClock(AtomicU64);

impl Clock for FailFirstClock {
    fn now_ms(&self) -> Result<EpochMillis, serea_protocol::ProtocolError> {
        if self.0.fetch_add(1, Ordering::Relaxed) == 0 {
            EpochMillis::new(i64::MAX)
        } else {
            EpochMillis::new(0)
        }
    }
}

fn conversation() -> P7DevCompletedConversation {
    P7DevCompletedConversation {
        conversation_id: "synthetic-external-core-chat-1".into(),
        source_generation: 1,
        contract_version: 1,
        turns: vec![
            P7DevTurn {
                turn_id: "synthetic-external-core-turn-1".into(),
                role: P7DevTurnRole::User,
                class: P7DevTurnClass::Personal,
                text: "Synthetic external crate memory marker in Kyoto".into(),
            },
            P7DevTurn {
                turn_id: "synthetic-external-core-assistant-1".into(),
                role: P7DevTurnRole::Assistant,
                class: P7DevTurnClass::Public,
                text: "Synthetic acknowledgement".into(),
            },
        ],
    }
}

fn deletion_identity(conversation: &P7DevCompletedConversation) -> (u64, String) {
    let tombstone_generation = conversation.source_generation + 1;
    let operation_id = stable_synthetic_deletion_operation_id(
        &conversation.conversation_id,
        conversation.source_generation,
        tombstone_generation,
    )
    .unwrap();
    (tombstone_generation, operation_id)
}

fn delete_conversation(
    adapter: &DevMemoryAdapter,
    conversation: &P7DevCompletedConversation,
    clock: &dyn Clock,
) -> std::io::Result<()> {
    let (tombstone_generation, operation_id) = deletion_identity(conversation);
    retry_transient_queue_lock(|| {
        adapter.delete_synthetic_conversation(
            &conversation.conversation_id,
            conversation.source_generation,
            tombstone_generation,
            &operation_id,
            clock,
        )
    })
}

#[test]
fn invalid_source_generation_contract_and_references_fail_before_queueing() {
    let scratch = Scratch::new();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let mut invalid = conversation();
    invalid.source_generation = 0;
    assert_eq!(
        retry_transient_queue_lock(|| adapter.queue_completed(&invalid))
            .unwrap_err()
            .kind(),
        std::io::ErrorKind::InvalidInput,
    );
    invalid = conversation();
    invalid.source_generation = u64::MAX;
    assert_eq!(
        retry_transient_queue_lock(|| adapter.queue_completed(&invalid))
            .unwrap_err()
            .kind(),
        std::io::ErrorKind::InvalidInput,
    );
    invalid = conversation();
    invalid.contract_version = 0;
    assert_eq!(
        retry_transient_queue_lock(|| adapter.queue_completed(&invalid))
            .unwrap_err()
            .kind(),
        std::io::ErrorKind::InvalidInput,
    );
    invalid = conversation();
    invalid.turns[0].turn_id = "malformed source id".into();
    assert_eq!(
        retry_transient_queue_lock(|| adapter.queue_completed(&invalid))
            .unwrap_err()
            .kind(),
        std::io::ErrorKind::InvalidInput,
    );
}

#[test]
fn extraction_request_identity_binds_generation_contract_and_lineage() {
    assert_eq!(
        stable_synthetic_deletion_operation_id("synthetic-chat-delete", 1, 2).as_deref(),
        Some("core-p7-dev-delete-ae49407eb572d5c477369d0081262cbf755950fd0f29566dbd20232221593a95"),
    );
    let scratch = Scratch::new();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let source = conversation();

    let identity = retry_transient_queue_lock(|| adapter.queue_completed(&source)).unwrap();
    assert_eq!(
        retry_transient_queue_lock(|| adapter.queue_completed(&source)).unwrap(),
        identity
    );

    let mut next_generation = source.clone();
    next_generation.source_generation = 2;
    assert_ne!(
        retry_transient_queue_lock(|| adapter.queue_completed(&next_generation)).unwrap(),
        identity
    );

    let mut next_contract = source.clone();
    next_contract.contract_version = 2;
    assert_ne!(
        retry_transient_queue_lock(|| adapter.queue_completed(&next_contract)).unwrap(),
        identity
    );

    let mut next_lineage = source.clone();
    next_lineage.turns[0].class = P7DevTurnClass::Public;
    assert_ne!(
        retry_transient_queue_lock(|| adapter.queue_completed(&next_lineage)).unwrap(),
        identity
    );

    let mut changed_payload_without_generation = source.clone();
    changed_payload_without_generation.turns[0].text = "Synthetic changed payload".into();
    assert!(
        retry_transient_queue_lock(|| adapter.queue_completed(&changed_payload_without_generation))
            .is_err()
    );
}

#[test]
fn synthetic_process_exit_after_save_before_queue_ack_recovers_without_duplicate() {
    const CHILD: &str = "SEREA_SYNTHETIC_QUEUE_CRASH_DIR";
    if let Some(path) = std::env::var_os(CHILD) {
        let path = PathBuf::from(path);
        let adapter = DevMemoryAdapter::open(
            path.join("memory.sqlite"),
            path.join("forget.ledger"),
            path.join("checkpoint"),
        )
        .unwrap();
        let turn = conversation();
        retry_transient_queue_lock(|| adapter.queue_completed(&turn)).unwrap();
        assert_eq!(
            adapter
                .on_chat_result(Ok::<_, ()>(()), &turn, &TestClock::at_epoch())
                .unwrap()
                .extraction
                .unwrap(),
            1
        );
        // Simulate process loss after the Rust save, before queued work is acknowledged.
        std::process::exit(73);
    }
    let scratch = Scratch::new();
    let status = std::process::Command::new(std::env::current_exe().unwrap())
        .arg("--exact")
        .arg("synthetic_process_exit_after_save_before_queue_ack_recovers_without_duplicate")
        .arg("--nocapture")
        .env(CHILD, &scratch.0)
        .status()
        .unwrap();
    assert_eq!(status.code(), Some(73));
    let clock = TestClock::at_epoch();
    let recovered = DevMemoryAdapter::open_or_recover(
        scratch.database(),
        scratch.ledger(),
        scratch.checkpoint(),
    )
    .unwrap();
    let replay = recovered.process_pending(&clock).unwrap();
    assert_eq!(replay.len(), 1);
    assert!(replay[0].extraction.is_ok());
    assert!(recovered.process_pending(&clock).unwrap().is_empty());
    let found = recovered
        .retrieve(
            P7DevTurnClass::Personal,
            "Kyoto",
            clock.now_ms().unwrap(),
            4096,
        )
        .unwrap();
    assert_eq!(found.entries.len(), 1);
    let memory_id = found.entries[0].record.memory_id.clone();
    assert_eq!(
        recovered
            .forget("synthetic-crash-forget", &memory_id)
            .unwrap(),
        P7DevForgetStatus::Completed
    );
    retry_transient_queue_lock(|| recovered.queue_completed(&conversation())).unwrap();
    recovered.process_pending(&clock).unwrap();
    let reopened = recovered.reopen().unwrap();
    assert!(
        reopened
            .retrieve(
                P7DevTurnClass::Personal,
                "Kyoto",
                clock.now_ms().unwrap(),
                4096
            )
            .unwrap()
            .entries
            .is_empty()
    );
}

#[test]
fn synthetic_process_exit_after_deletion_intent_blocks_reads_until_recovery() {
    const CHILD: &str = "SEREA_SYNTHETIC_DELETION_CRASH_DIR";
    if let Some(path) = std::env::var_os(CHILD) {
        let path = PathBuf::from(path);
        let adapter = DevMemoryAdapter::open(
            path.join("memory.sqlite"),
            path.join("forget.ledger"),
            path.join("checkpoint"),
        )
        .unwrap();
        let source = conversation();
        retry_transient_queue_lock(|| adapter.queue_completed(&source)).unwrap();
        adapter.process_pending(&TestClock::at_epoch()).unwrap();
        drop(adapter);
        let storage = P7DevConnection::reopen(
            &path.join("memory.sqlite"),
            &path.join("forget.ledger"),
            &path.join("checkpoint"),
        )
        .unwrap();
        let (tombstone_generation, operation_id) = deletion_identity(&source);
        storage
            .begin_conversation_deletion(
                &source.conversation_id,
                source.source_generation,
                tombstone_generation,
                &operation_id,
            )
            .unwrap();
        std::process::exit(74);
    }
    let scratch = Scratch::new();
    let status = std::process::Command::new(std::env::current_exe().unwrap())
        .arg("--exact")
        .arg("synthetic_process_exit_after_deletion_intent_blocks_reads_until_recovery")
        .arg("--nocapture")
        .env(CHILD, &scratch.0)
        .status()
        .unwrap();
    assert_eq!(status.code(), Some(74));
    let clock = TestClock::at_epoch();
    let recovered = DevMemoryAdapter::open_or_recover(
        scratch.database(),
        scratch.ledger(),
        scratch.checkpoint(),
    )
    .unwrap();
    assert_eq!(
        retry_transient_store_busy(|| {
            recovered.retrieve(
                P7DevTurnClass::Personal,
                "Kyoto",
                clock.now_ms().unwrap(),
                4096,
            )
        })
        .unwrap_err(),
        serea_storage::StoreError::LeaseFenced
    );
    delete_conversation(&recovered, &conversation(), &clock).unwrap();
    assert!(
        retry_transient_store_busy(|| {
            recovered.retrieve(
                P7DevTurnClass::Personal,
                "Kyoto",
                clock.now_ms().unwrap(),
                4096,
            )
        })
        .unwrap()
        .entries
        .is_empty()
    );
}

#[test]
fn synthetic_conversation_deletion_fences_old_and_new_extractions_across_reopen() {
    let scratch = Scratch::new();
    let clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let first = conversation();
    let mut second = conversation();
    second.conversation_id = "synthetic-external-core-chat-2".into();
    second.turns[0].turn_id = "synthetic-external-core-turn-2".into();
    second.turns[0].text = "Synthetic unrelated preference for Lisbon".into();
    retry_transient_queue_lock(|| adapter.queue_completed(&first)).unwrap();
    retry_transient_queue_lock(|| adapter.queue_completed(&second)).unwrap();
    assert_eq!(adapter.process_pending(&clock).unwrap().len(), 2);
    retry_transient_queue_lock(|| adapter.queue_completed(&first)).unwrap(); // Old queued replay exists when deletion starts.
    delete_conversation(&adapter, &first, &clock).unwrap();
    drop(adapter);
    let reopened = DevMemoryAdapter::open_or_recover(
        scratch.database(),
        scratch.ledger(),
        scratch.checkpoint(),
    )
    .unwrap();
    assert!(
        retry_transient_store_busy(|| {
            reopened.retrieve(
                P7DevTurnClass::Personal,
                "Kyoto",
                clock.now_ms().unwrap(),
                4096,
            )
        })
        .unwrap()
        .entries
        .is_empty()
    );
    assert_eq!(
        retry_transient_store_busy(|| {
            reopened.retrieve(
                P7DevTurnClass::Personal,
                "Lisbon",
                clock.now_ms().unwrap(),
                4096,
            )
        })
        .unwrap()
        .entries
        .len(),
        1
    );
    let replay = retry_transient_queue_lock(|| reopened.queue_completed(&first));
    assert_eq!(
        replay.unwrap_err().kind(),
        std::io::ErrorKind::PermissionDenied
    );
    let mut reincarnated = first.clone();
    reincarnated.source_generation = 3;
    reincarnated.turns[0].turn_id = "synthetic-reused-user".into();
    reincarnated.turns[1].turn_id = "synthetic-reused-assistant".into();
    assert_eq!(
        retry_transient_queue_lock(|| reopened.queue_completed(&reincarnated))
            .unwrap_err()
            .kind(),
        std::io::ErrorKind::PermissionDenied,
    );
    let late = reopened
        .on_chat_result(Ok::<_, ()>(()), &first, &clock)
        .unwrap();
    assert!(late.extraction.is_err());
    assert!(reopened.process_pending(&clock).unwrap().is_empty());
    delete_conversation(&reopened, &first, &clock).unwrap();
}

#[test]
fn incomplete_synthetic_deletion_blocks_all_retrieval_until_resumed() {
    let scratch = Scratch::new();
    let clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let first = conversation();
    retry_transient_queue_lock(|| adapter.queue_completed(&first)).unwrap();
    adapter.process_pending(&clock).unwrap();
    let mut second = conversation();
    second.conversation_id = "synthetic-unrelated-during-delete".into();
    second.turns[0].turn_id = "synthetic-second-turn".into();
    second.turns[0].text = "Synthetic marker for Oslo".into();
    retry_transient_queue_lock(|| adapter.queue_completed(&second)).unwrap();
    drop(adapter);
    let storage = P7DevConnection::reopen(
        &scratch.database(),
        &scratch.ledger(),
        &scratch.checkpoint(),
    )
    .unwrap();
    let (tombstone_generation, operation_id) = deletion_identity(&first);
    storage
        .begin_conversation_deletion(
            &first.conversation_id,
            first.source_generation,
            tombstone_generation,
            &operation_id,
        )
        .unwrap();
    drop(storage);
    let recovered = DevMemoryAdapter::open_or_recover(
        scratch.database(),
        scratch.ledger(),
        scratch.checkpoint(),
    )
    .unwrap();
    assert_eq!(
        recovered
            .retrieve(
                P7DevTurnClass::Personal,
                "Kyoto",
                clock.now_ms().unwrap(),
                4096
            )
            .unwrap_err(),
        serea_storage::StoreError::LeaseFenced
    );
    assert_eq!(
        retry_transient_queue_lock(|| recovered.queue_completed(&first))
            .unwrap_err()
            .kind(),
        std::io::ErrorKind::PermissionDenied
    );
    assert!(recovered.process_pending(&clock).is_err());
    assert!(
        recovered
            .on_chat_result(Ok::<_, ()>(()), &second, &clock)
            .unwrap()
            .extraction
            .is_err()
    );
    delete_conversation(&recovered, &first, &clock).unwrap();
    assert_eq!(recovered.process_pending(&clock).unwrap().len(), 1);
    assert_eq!(
        recovered
            .retrieve(
                P7DevTurnClass::Personal,
                "Oslo",
                clock.now_ms().unwrap(),
                4096
            )
            .unwrap()
            .entries
            .len(),
        1
    );
    assert!(
        recovered
            .retrieve(
                P7DevTurnClass::Personal,
                "Kyoto",
                clock.now_ms().unwrap(),
                4096
            )
            .unwrap()
            .entries
            .is_empty()
    );
}

#[test]
fn queued_synthetic_completion_recovers_idempotently_and_respects_forget() {
    let scratch = Scratch::new();
    let clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let conversation = conversation();

    let request_id = retry_transient_queue_lock(|| adapter.queue_completed(&conversation)).unwrap();
    assert_eq!(
        retry_transient_queue_lock(|| adapter.queue_completed(&conversation)).unwrap(),
        request_id
    );
    let initial = retry_transient_store_busy(|| {
        adapter.retrieve(
            P7DevTurnClass::Personal,
            "Kyoto",
            clock.now_ms().unwrap(),
            4096,
        )
    })
    .unwrap();
    assert!(initial.entries.is_empty());

    drop(adapter);
    let reopened = DevMemoryAdapter::open_or_recover(
        scratch.database(),
        scratch.ledger(),
        scratch.checkpoint(),
    )
    .unwrap();
    let failed_attempt =
        retry_transient_queue_lock(|| reopened.process_pending(&FailFirstClock(AtomicU64::new(0))))
            .unwrap();
    assert_eq!(failed_attempt.len(), 1);
    assert_eq!(
        failed_attempt[0].extraction,
        Err(P7DevExtractionError::StorageFailed)
    );

    let recovered = retry_transient_store_busy(|| reopened.reopen()).unwrap();
    let processed = retry_transient_queue_lock(|| recovered.process_pending(&clock)).unwrap();
    assert_eq!(processed.len(), 1);
    assert_eq!(processed[0].extraction.as_ref().unwrap(), &1);
    assert_eq!(processed[0].extraction_request_id, request_id);
    assert!(
        retry_transient_queue_lock(|| recovered.process_pending(&clock))
            .unwrap()
            .is_empty()
    );

    let found = retry_transient_store_busy(|| {
        recovered.retrieve(
            P7DevTurnClass::Personal,
            "Kyoto",
            clock.now_ms().unwrap(),
            4096,
        )
    })
    .unwrap();
    assert_eq!(found.entries.len(), 1);
    let memory_id = found.entries[0].record.memory_id.clone();
    assert_eq!(
        retry_transient_ledger_io(|| { recovered.forget("synthetic-queued-forget-1", &memory_id) })
            .unwrap(),
        P7DevForgetStatus::Completed
    );

    let after_forget = retry_transient_store_busy(|| reopened.reopen()).unwrap();
    assert_eq!(
        retry_transient_queue_lock(|| after_forget.queue_completed(&conversation)).unwrap(),
        request_id
    );
    let replay = retry_transient_queue_lock(|| after_forget.process_pending(&clock)).unwrap();
    assert_eq!(replay.len(), 1);
    assert!(replay[0].extraction.is_err());
    assert!(
        retry_transient_queue_lock(|| after_forget.process_pending(&clock))
            .unwrap()
            .is_empty()
    );
    let after_forget_page = retry_transient_store_busy(|| {
        after_forget.retrieve(
            P7DevTurnClass::Personal,
            "Kyoto",
            clock.now_ms().unwrap(),
            4096,
        )
    })
    .unwrap();
    assert!(after_forget_page.entries.is_empty());
}

#[test]
fn android_fixture_results_follow_request_provenance_across_existing_and_pending_memories() {
    let scratch = Scratch::new();
    let clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let first_id = adapter
        .queue_android_synthetic_fixture("synthetic-chat-first".into(), "a1".into(), "a2".into())
        .unwrap();
    let first = adapter
        .process_android_synthetic_fixture(&clock)
        .unwrap()
        .unwrap();
    assert_eq!(first.0, first_id);
    let second_id = adapter
        .queue_android_synthetic_fixture("synthetic-chat-second".into(), "b1".into(), "b2".into())
        .unwrap();
    let third_id = adapter
        .queue_android_synthetic_fixture("synthetic-chat-third".into(), "c1".into(), "c2".into())
        .unwrap();
    let second = adapter
        .process_android_synthetic_fixture(&clock)
        .unwrap()
        .unwrap();
    let third = adapter
        .process_android_synthetic_fixture(&clock)
        .unwrap()
        .unwrap();
    assert_eq!(second.0, second_id);
    assert_eq!(third.0, third_id);
    assert_ne!(first.1, second.1);
    assert_ne!(second.1, third.1);
    let reopened = adapter.reopen().unwrap();
    let entries = reopened
        .retrieve(
            P7DevTurnClass::Personal,
            "Kyoto",
            clock.now_ms().unwrap(),
            4096,
        )
        .unwrap()
        .entries;
    for (request, memory, _) in [&first, &second, &third] {
        let entry = entries
            .iter()
            .find(|entry| &entry.record.memory_id == memory)
            .unwrap();
        assert_eq!(
            entry.provenance.source_task_id.as_deref(),
            Some(format!("{request}:{memory}").as_str())
        );
    }
    assert!(
        reopened
            .process_android_synthetic_fixture(&clock)
            .unwrap()
            .is_none()
    );
}

#[test]
fn android_synthetic_text_fixture_uses_allowlisted_turn_content_and_rejects_other_data() {
    let scratch = Scratch::new();
    let clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let first = adapter
        .queue_android_synthetic_text_fixture(
            "synthetic-chat-a".into(),
            "a1".into(),
            "a2".into(),
            1,
            1,
            "Synthetic preference: Kyoto".into(),
            "PUBLIC".into(),
            "USER_AUTHORED".into(),
        )
        .unwrap();
    let second = adapter
        .queue_android_synthetic_text_fixture(
            "synthetic-chat-b".into(),
            "b1".into(),
            "b2".into(),
            1,
            1,
            "Synthetic preference: Lisbon".into(),
            "PERSONAL".into(),
            "USER_AUTHORED".into(),
        )
        .unwrap();
    let third = adapter
        .queue_android_synthetic_text_fixture(
            "synthetic-chat-sapporo".into(),
            "c3".into(),
            "c4".into(),
            1,
            1,
            "Synthetic preference: Sapporo".into(),
            "PUBLIC".into(),
            "USER_AUTHORED".into(),
        )
        .unwrap();
    let third_memory = adapter
        .process_android_synthetic_fixture_for(&third, &clock)
        .unwrap()
        .unwrap();
    let second_memory = adapter
        .process_android_synthetic_fixture_for(&second, &clock)
        .unwrap()
        .unwrap();
    let first_memory = adapter
        .process_android_synthetic_fixture_for(&first, &clock)
        .unwrap()
        .unwrap();
    assert!(first_memory.2.contains("Kyoto"));
    assert!(second_memory.2.contains("Lisbon"));
    assert_ne!(first_memory.1, second_memory.1);
    assert_ne!(first_memory.1, third_memory.1);
    assert_ne!(second_memory.1, third_memory.1);
    assert!(third_memory.2.contains("Sapporo"));
    let retrieved = adapter
        .search_android_synthetic_text_fixture("Kyoto", "PUBLIC", &clock)
        .unwrap();
    assert!(
        !retrieved.contains("Sapporo"),
        "outbox-only Sapporo fixture must not shadow Kyoto retrieval: {retrieved:?}"
    );
    let lisbon = adapter
        .search_android_synthetic_text_fixture("Lisbon", "PERSONAL", &clock)
        .unwrap();
    assert!(
        lisbon.contains("Synthetic preference: Lisbon"),
        "unexpected Lisbon fixture result: {lisbon:?}"
    );
    assert_eq!(
        retrieved.split('|').count(),
        3,
        "retrieval fields: {retrieved:?}"
    );
    assert_eq!(retrieved.split('|').nth(2), Some("a1"));
    let context = adapter
        .search_android_synthetic_context_fixture("Kyoto", "PUBLIC", &clock)
        .unwrap()
        .unwrap();
    assert_eq!(context.memory_id, first_memory.1);
    assert_eq!(context.body, first_memory.2);
    assert_eq!(context.source_conversation_id, "synthetic-chat-a");
    assert_eq!(context.source_message_ids, vec!["a1"]);
    assert_eq!(context.owner_id, "own_00000000000000000000000000000071");
    assert_eq!(context.operation_id, first);
    assert_eq!(context.source_generation, 1);
    assert_eq!(context.contract_version, 1);
    assert_ne!(context.identity_digest, [0; 32]);
    assert_ne!(context.lineage_digest, [0; 32]);
    assert_eq!(context.classification, "PUBLIC");
    assert_eq!(context.source_origin, "USER_AUTHORED");
    assert!(
        adapter
            .android_synthetic_context_is_current(
                &context.operation_id,
                &context.memory_id,
                &context.source_conversation_id,
                context.source_generation,
                context.contract_version,
                &context.identity_digest,
                &context.lineage_digest,
                &clock,
            )
            .unwrap()
    );
    assert!(
        adapter
            .forget_android_synthetic_fixture(&context.memory_id)
            .unwrap()
    );
    assert!(
        !adapter
            .android_synthetic_context_is_current(
                &context.operation_id,
                &context.memory_id,
                &context.source_conversation_id,
                context.source_generation,
                context.contract_version,
                &context.identity_digest,
                &context.lineage_digest,
                &clock,
            )
            .unwrap()
    );
    assert!(
        adapter
            .search_android_synthetic_context_fixture("Kyoto", "PUBLIC", &clock)
            .unwrap()
            .is_none()
    );
    let denied_origin = adapter
        .queue_android_synthetic_text_fixture(
            "synthetic-chat-denied-origin".into(),
            "d1".into(),
            "d2".into(),
            1,
            1,
            "Synthetic preference: Kyoto".into(),
            "PUBLIC".into(),
            "OTHER".into(),
        )
        .unwrap_err();
    assert_eq!(denied_origin.kind(), std::io::ErrorKind::InvalidInput);
    let denied = adapter
        .queue_android_synthetic_text_fixture(
            "synthetic-chat-c".into(),
            "c1".into(),
            "c2".into(),
            1,
            1,
            "personal or unapproved content".into(),
            "PERSONAL".into(),
            "USER_AUTHORED".into(),
        )
        .unwrap_err();
    assert_eq!(denied.kind(), std::io::ErrorKind::InvalidInput);
}

#[test]
fn android_fixture_selects_only_requested_identity_even_when_order_is_reversed() {
    let scratch = Scratch::new();
    let clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let first = adapter
        .queue_android_synthetic_fixture("synthetic-chat-first".into(), "a1".into(), "a2".into())
        .unwrap();
    let second = adapter
        .queue_android_synthetic_fixture("synthetic-chat-second".into(), "b1".into(), "b2".into())
        .unwrap();
    assert!(
        adapter
            .process_android_synthetic_fixture_for("unknown-request", &clock)
            .unwrap()
            .is_none()
    );
    let second_result = adapter
        .process_android_synthetic_fixture_for(&second, &clock)
        .unwrap()
        .unwrap();
    assert_eq!(second_result.0, second);
    let first_result = adapter
        .process_android_synthetic_fixture_for(&first, &clock)
        .unwrap()
        .unwrap();
    assert_eq!(first_result.0, first);
    assert_ne!(first_result.1, second_result.1);
    assert!(
        adapter
            .process_android_synthetic_fixture_for(&second, &clock)
            .unwrap()
            .is_none()
    );
}

#[test]
fn android_fixture_finds_each_request_beyond_retrieval_page_budget() {
    let scratch = Scratch::new();
    let mut clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    for index in 0..25 {
        if index == 19 {
            clock
                .advance(std::time::Duration::from_secs(86_400))
                .unwrap();
        }
        let request = adapter
            .queue_android_synthetic_fixture(
                format!("synthetic-chat-{index}"),
                format!("{index:02x}a"),
                format!("{index:02x}b"),
            )
            .unwrap();
        let found = adapter
            .process_android_synthetic_fixture(&clock)
            .unwrap()
            .unwrap();
        assert_eq!(found.0, request);
    }
}

#[test]
fn android_fixture_recovers_when_save_precedes_queue_acknowledgement() {
    let scratch = Scratch::new();
    let clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let request = adapter
        .queue_android_synthetic_fixture("synthetic-chat-first".into(), "a1".into(), "a2".into())
        .unwrap();
    let saved = P7DevCompletedConversation {
        conversation_id: "synthetic-chat-first".into(),
        source_generation: 1,
        contract_version: 1,
        turns: vec![
            P7DevTurn {
                turn_id: "a1".into(),
                role: P7DevTurnRole::User,
                class: P7DevTurnClass::Personal,
                text: "Synthetic fixture preference: remember Kyoto as the test destination."
                    .into(),
            },
            P7DevTurn {
                turn_id: "a2".into(),
                role: P7DevTurnRole::Assistant,
                class: P7DevTurnClass::Personal,
                text: "Synthetic fixture acknowledged Kyoto.".into(),
            },
        ],
    };
    assert_eq!(
        adapter
            .on_chat_result(Ok::<_, ()>(()), &saved, &clock)
            .unwrap()
            .extraction
            .unwrap(),
        1
    );
    let result = adapter
        .process_android_synthetic_fixture(&clock)
        .unwrap()
        .unwrap();
    assert_eq!(result.0, request);
    assert!(
        adapter
            .process_android_synthetic_fixture(&clock)
            .unwrap()
            .is_none()
    );
}

#[test]
fn android_fixture_forget_is_idempotent_per_target_and_distinct_across_targets() {
    let scratch = Scratch::new();
    let clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    adapter
        .queue_android_synthetic_fixture("synthetic-chat-first".into(), "a1".into(), "a2".into())
        .unwrap();
    let first = adapter
        .process_android_synthetic_fixture(&clock)
        .unwrap()
        .unwrap();
    adapter
        .queue_android_synthetic_fixture("synthetic-chat-second".into(), "b1".into(), "b2".into())
        .unwrap();
    let second = adapter
        .process_android_synthetic_fixture(&clock)
        .unwrap()
        .unwrap();
    assert_ne!(first.1, second.1);
    assert!(adapter.forget_android_synthetic_fixture(&first.1).unwrap());
    assert!(adapter.forget_android_synthetic_fixture(&first.1).unwrap());
    assert!(adapter.forget_android_synthetic_fixture(&second.1).unwrap());
    let reopened = adapter.reopen().unwrap();
    assert!(
        reopened
            .retrieve(
                P7DevTurnClass::Personal,
                "Kyoto",
                clock.now_ms().unwrap(),
                4096
            )
            .unwrap()
            .entries
            .is_empty()
    );
}

#[test]
fn synthetic_conversation_text_is_extracted_separately_reopened_and_forgotten() {
    let scratch = Scratch::new();
    let clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let first = P7DevCompletedConversation {
        conversation_id: "synthetic-conversation-one".into(),
        source_generation: 1,
        contract_version: 1,
        turns: vec![
            P7DevTurn {
                turn_id: "turn-one".into(),
                role: P7DevTurnRole::User,
                class: P7DevTurnClass::Personal,
                text: "Synthetic preference: prefer cycling in Oslo".into(),
            },
            P7DevTurn {
                turn_id: "turn-one-assistant".into(),
                role: P7DevTurnRole::Assistant,
                class: P7DevTurnClass::Public,
                text: "Synthetic acknowledgement".into(),
            },
        ],
    };
    let second = P7DevCompletedConversation {
        conversation_id: "synthetic-conversation-two".into(),
        source_generation: 1,
        contract_version: 1,
        turns: vec![
            P7DevTurn {
                turn_id: "turn-two".into(),
                role: P7DevTurnRole::User,
                class: P7DevTurnClass::Personal,
                text: "Synthetic preference: prefer painting in Lima".into(),
            },
            P7DevTurn {
                turn_id: "turn-two-assistant".into(),
                role: P7DevTurnRole::Assistant,
                class: P7DevTurnClass::Public,
                text: "Synthetic acknowledgement".into(),
            },
        ],
    };
    let first_request = retry_transient_queue_lock(|| adapter.queue_completed(&first)).unwrap();
    let second_request = retry_transient_queue_lock(|| adapter.queue_completed(&second)).unwrap();
    let results = retry_transient_queue_lock(|| adapter.process_pending(&clock)).unwrap();
    assert_eq!(results.len(), 2);
    assert!(
        results
            .iter()
            .all(|result| result.extraction.as_ref() == Ok(&1))
    );
    drop(adapter);
    let recovered = DevMemoryAdapter::open_or_recover(
        scratch.database(),
        scratch.ledger(),
        scratch.checkpoint(),
    )
    .unwrap();
    let first_page = retry_transient_store_busy(|| {
        recovered.retrieve(
            P7DevTurnClass::Personal,
            "Oslo",
            clock.now_ms().unwrap(),
            4096,
        )
    })
    .unwrap();
    let second_page = retry_transient_store_busy(|| {
        recovered.retrieve(
            P7DevTurnClass::Personal,
            "Lima",
            clock.now_ms().unwrap(),
            4096,
        )
    })
    .unwrap();
    assert_eq!(first_page.entries.len(), 1);
    assert_eq!(second_page.entries.len(), 1);
    let first_entry = &first_page.entries[0];
    let second_entry = &second_page.entries[0];
    assert!(first_entry.record.body.contains("cycling in Oslo"));
    assert!(second_entry.record.body.contains("painting in Lima"));
    assert_eq!(
        first_entry.provenance.source_task_id.as_deref(),
        Some(format!("{}:{}", first_request, first_entry.record.memory_id).as_str())
    );
    assert_eq!(
        second_entry.provenance.source_task_id.as_deref(),
        Some(format!("{}:{}", second_request, second_entry.record.memory_id).as_str())
    );
    assert_ne!(first_entry.record.memory_id, second_entry.record.memory_id);
    assert_eq!(
        recovered
            .forget("synthetic-forget-oslo", &first_entry.record.memory_id)
            .unwrap(),
        P7DevForgetStatus::Completed
    );
    let reopened = retry_transient_store_busy(|| recovered.reopen()).unwrap();
    let reopened_oslo = retry_transient_store_busy(|| {
        reopened.retrieve(
            P7DevTurnClass::Personal,
            "Oslo",
            clock.now_ms().unwrap(),
            4096,
        )
    })
    .unwrap();
    assert!(reopened_oslo.entries.is_empty());
    let reopened_lima = retry_transient_store_busy(|| {
        reopened.retrieve(
            P7DevTurnClass::Personal,
            "Lima",
            clock.now_ms().unwrap(),
            4096,
        )
    })
    .unwrap();
    assert_eq!(reopened_lima.entries.len(), 1);
}

#[test]
fn full_android_fixture_queue_is_retryable_not_invalid_input() {
    let scratch = Scratch::new();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    for index in 0..64 {
        retry_transient_queue_lock(|| {
            adapter.queue_android_synthetic_fixture(
                format!("synthetic-chat-{index}"),
                format!("{index:02x}a"),
                format!("{index:02x}b"),
            )
        })
        .unwrap_or_else(|error| {
            panic!(
                "queue fill failed at index {index}: kind={:?} os={:?} detail={error}",
                error.kind(),
                error.raw_os_error()
            )
        });
    }
    let error = adapter
        .queue_android_synthetic_fixture("synthetic-chat-overflow".into(), "a1".into(), "a2".into())
        .unwrap_err();
    assert_eq!(error.kind(), std::io::ErrorKind::WouldBlock);
}

#[test]
fn completion_queue_enforces_exclusive_single_writer_lock() {
    use std::fs::OpenOptions;

    let scratch = Scratch::new();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let lock_path = format!("{}.completed-chat-queue.lock", scratch.database().display());
    let lock = OpenOptions::new()
        .create(true)
        .truncate(false)
        .read(true)
        .write(true)
        .open(lock_path)
        .unwrap();
    lock.try_lock().unwrap();
    assert!(retry_transient_queue_lock(|| adapter.queue_completed(&conversation())).is_err());
    drop(lock);
    assert!(retry_transient_queue_lock(|| adapter.queue_completed(&conversation())).is_ok());
}

#[test]
fn completion_queue_rejects_input_over_the_fixture_size_limit() {
    let scratch = Scratch::new();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let mut conversation = conversation();
    conversation.turns[0].text = "x".repeat(20_000);
    assert!(retry_transient_queue_lock(|| adapter.queue_completed(&conversation)).is_err());
}

#[test]
fn external_crate_can_use_dev_adapter_without_promoting_fixture_to_production_contract() {
    let scratch = Scratch::new();
    let clock = TestClock::at_epoch();
    let adapter =
        DevMemoryAdapter::open(scratch.database(), scratch.ledger(), scratch.checkpoint()).unwrap();
    let conversation = conversation();

    // Err is the only representation available here for failed, cancelled, and unfinished
    // calls. The fixture input alone cannot turn those outcomes into completed chats.
    for outcome in ["failed", "cancelled", "unfinished"] {
        assert!(
            adapter
                .on_chat_result::<(), _>(Err(outcome), &conversation, &clock)
                .is_err()
        );
    }
    assert!(
        adapter
            .retrieve(
                P7DevTurnClass::Personal,
                "Kyoto",
                clock.now_ms().unwrap(),
                4096
            )
            .unwrap()
            .entries
            .is_empty()
    );

    let first = adapter
        .on_chat_result(
            Ok::<_, ()>(String::from("synthetic completed response")),
            &conversation,
            &clock,
        )
        .unwrap();
    assert_eq!(first.chat_result, "synthetic completed response");
    assert_eq!(first.extraction.as_ref().unwrap(), &1);
    let request_id = first.extraction_request_id.clone();
    assert!(request_id.starts_with("core-p7-dev-"));

    let replay = adapter
        .on_chat_result(
            Ok::<_, ()>(String::from("synthetic replay response")),
            &conversation,
            &clock,
        )
        .unwrap();
    assert_eq!(replay.extraction_request_id, request_id);
    assert_eq!(replay.extraction.as_ref().unwrap(), &1);

    let failed_extraction = adapter
        .on_chat_result(
            Ok::<_, ()>(String::from("chat survives mock extraction failure")),
            &P7DevCompletedConversation {
                conversation_id: "synthetic-empty-chat".into(),
                source_generation: 1,
                contract_version: 1,
                turns: vec![],
            },
            &clock,
        )
        .unwrap();
    assert_eq!(
        failed_extraction.chat_result,
        "chat survives mock extraction failure"
    );
    assert_eq!(
        failed_extraction.extraction,
        Err(P7DevExtractionError::NoEligibleTurns)
    );

    let reopened = adapter.reopen().unwrap();
    let found = reopened
        .retrieve(
            P7DevTurnClass::Personal,
            "Kyoto",
            clock.now_ms().unwrap(),
            4096,
        )
        .unwrap();
    assert_eq!(found.entries.len(), 1);
    assert_eq!(found.entries[0].record.class, MemoryClass::Personal);
    assert_eq!(
        found.entries[0].provenance.source_class,
        MemoryClass::Personal
    );
    assert!(
        found.entries[0]
            .provenance
            .source_id
            .contains("synthetic-external-core-turn-1")
    );

    let memory_id = found.entries[0].record.memory_id.clone();
    assert_eq!(
        reopened
            .forget("synthetic-external-forget-1", &memory_id)
            .unwrap(),
        P7DevForgetStatus::Completed
    );
    let after_forget = reopened.reopen().unwrap();
    assert!(
        after_forget
            .retrieve(
                P7DevTurnClass::Personal,
                "Kyoto",
                clock.now_ms().unwrap(),
                4096
            )
            .unwrap()
            .entries
            .is_empty()
    );

    let refused = after_forget
        .on_chat_result(
            Ok::<_, ()>(String::from("chat preserved after forget")),
            &conversation,
            &clock,
        )
        .unwrap();
    assert_eq!(refused.chat_result, "chat preserved after forget");
    assert!(refused.extraction.is_err());
    assert!(
        after_forget
            .retrieve(
                P7DevTurnClass::Personal,
                "Kyoto",
                clock.now_ms().unwrap(),
                4096
            )
            .unwrap()
            .entries
            .is_empty()
    );
}
