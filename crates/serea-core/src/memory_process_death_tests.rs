//! Isolated, synthetic SQLite adapter used only to exercise formal API crash boundaries.
//! This test adapter stores test-only plaintext and is never compiled into production.

use super::*;
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::Barrier;
use std::sync::atomic::{AtomicU64, Ordering};

use crate::memory_extraction::{
    MemoryExtractionSource, MemoryModelError, MemoryProposal, MemoryProposalModel,
    extract_candidates,
};

const OWNER: &str = "owner-synthetic-process-test";
const WRITER_ENV: &str = "SEREA_MEMORY_PROCESS_TEST_DB";
const UNCOMMITTED_ENV: &str = "SEREA_MEMORY_UNCOMMITTED_TEST_DB";
static TEMP_SEQUENCE: AtomicU64 = AtomicU64::new(0);

struct SqliteTestBackend {
    path: PathBuf,
}

impl SqliteTestBackend {
    fn open(path: impl AsRef<Path>) -> Result<Self, MemoryApiError> {
        let path = path.as_ref().to_path_buf();
        let connection = Connection::open(&path).map_err(|_| MemoryApiError::Storage)?;
        connection
            .execute_batch(
                "PRAGMA synchronous=FULL;
                 CREATE TABLE IF NOT EXISTS memory_state (
                   owner BLOB PRIMARY KEY NOT NULL, generation INTEGER NOT NULL
                 );
                 CREATE TABLE IF NOT EXISTS memory_records (
                   owner BLOB NOT NULL, id TEXT NOT NULL, body TEXT NOT NULL,
                   kind INTEGER NOT NULL, class INTEGER NOT NULL, active INTEGER NOT NULL,
                   PRIMARY KEY(owner,id)
                 );
                 CREATE TABLE IF NOT EXISTS memory_sources (
                   owner BLOB NOT NULL, id TEXT NOT NULL, ordinal INTEGER NOT NULL,
                   owner_binding BLOB NOT NULL, conversation_binding BLOB NOT NULL,
                   source_reference BLOB NOT NULL, class INTEGER NOT NULL, origin INTEGER NOT NULL,
                   PRIMARY KEY(owner,id,ordinal)
                 );
                 CREATE TABLE IF NOT EXISTS memory_receipts (
                   owner BLOB NOT NULL, operation_id TEXT NOT NULL,
                   identity BLOB NOT NULL, lineage BLOB NOT NULL,
                   source_generation INTEGER NOT NULL, owner_generation INTEGER NOT NULL,
                   contract_version INTEGER NOT NULL,
                   PRIMARY KEY(owner,operation_id)
                 );",
            )
            .map_err(|_| MemoryApiError::Storage)?;
        Ok(Self { path })
    }

    fn connection(&self) -> Result<Connection, MemoryApiError> {
        let connection = Connection::open(&self.path).map_err(|_| MemoryApiError::Storage)?;
        connection
            .busy_timeout(std::time::Duration::from_secs(5))
            .map_err(|_| MemoryApiError::Storage)?;
        connection
            .execute_batch("PRAGMA synchronous=FULL;")
            .map_err(|_| MemoryApiError::Storage)?;
        Ok(connection)
    }

    fn owner_binding(owner_id: &str) -> [u8; 32] {
        hash_owner(owner_id)
    }

    fn generation(connection: &Connection, owner: &[u8; 32]) -> Result<u64, MemoryApiError> {
        let generation: Option<i64> = connection
            .query_row(
                "SELECT generation FROM memory_state WHERE owner=?1",
                params![owner.as_slice()],
                |row| row.get(0),
            )
            .optional()
            .map_err(|_| MemoryApiError::Storage)?;
        Ok(generation.unwrap_or(1).max(1) as u64)
    }

    fn ensure_owner(connection: &Connection, owner: &[u8; 32]) -> Result<(), MemoryApiError> {
        connection
            .execute(
                "INSERT OR IGNORE INTO memory_state(owner,generation) VALUES(?1,1)",
                params![owner.as_slice()],
            )
            .map_err(|_| MemoryApiError::Storage)?;
        Ok(())
    }

    fn class_code(class: DataClass) -> i64 {
        match class {
            DataClass::Public => 0,
            DataClass::Personal => 1,
            DataClass::Private => 2,
            DataClass::Secret => 3,
            DataClass::Credential => 4,
        }
    }

    fn class_from_code(value: i64) -> Result<DataClass, MemoryApiError> {
        match value {
            0 => Ok(DataClass::Public),
            1 => Ok(DataClass::Personal),
            2 => Ok(DataClass::Private),
            3 => Ok(DataClass::Secret),
            4 => Ok(DataClass::Credential),
            _ => Err(MemoryApiError::Storage),
        }
    }

    fn kind_code(kind: MemoryKind) -> i64 {
        match kind {
            MemoryKind::Working => 0,
            MemoryKind::Episodic => 1,
            MemoryKind::Semantic => 2,
            MemoryKind::Preference => 3,
        }
    }

    fn kind_from_code(value: i64) -> Result<MemoryKind, MemoryApiError> {
        match value {
            0 => Ok(MemoryKind::Working),
            1 => Ok(MemoryKind::Episodic),
            2 => Ok(MemoryKind::Semantic),
            3 => Ok(MemoryKind::Preference),
            _ => Err(MemoryApiError::Storage),
        }
    }

    fn origin_code(origin: MemorySourceOrigin) -> i64 {
        match origin {
            MemorySourceOrigin::UserAuthored => 0,
            MemorySourceOrigin::ModelOutput => 1,
            MemorySourceOrigin::GoogleOrigin => 2,
            MemorySourceOrigin::Unknown => 3,
        }
    }

    fn origin_from_code(value: i64) -> Result<MemorySourceOrigin, MemoryApiError> {
        match value {
            0 => Ok(MemorySourceOrigin::UserAuthored),
            1 => Ok(MemorySourceOrigin::ModelOutput),
            2 => Ok(MemorySourceOrigin::GoogleOrigin),
            3 => Ok(MemorySourceOrigin::Unknown),
            _ => Err(MemoryApiError::Storage),
        }
    }

    fn reconstruct(
        connection: &Connection,
        owner: &[u8; 32],
        id: String,
        body: String,
        kind: i64,
        classification: i64,
    ) -> Result<MemoryCandidate, MemoryApiError> {
        let mut statement = connection
            .prepare(
                "SELECT owner_binding,conversation_binding,source_reference,class,origin
                 FROM memory_sources WHERE owner=?1 AND id=?2 ORDER BY ordinal",
            )
            .map_err(|_| MemoryApiError::Storage)?;
        let rows = statement
            .query_map(params![owner.as_slice(), &id], |row| {
                let owner_binding: Vec<u8> = row.get(0)?;
                let conversation_binding: Vec<u8> = row.get(1)?;
                let source_reference: Vec<u8> = row.get(2)?;
                let class: i64 = row.get(3)?;
                let origin: i64 = row.get(4)?;
                Ok((
                    owner_binding,
                    conversation_binding,
                    source_reference,
                    class,
                    origin,
                ))
            })
            .map_err(|_| MemoryApiError::Storage)?;
        let mut provenance = Vec::new();
        for row in rows {
            let (owner_binding, conversation_binding, source_reference, class, origin) =
                row.map_err(|_| MemoryApiError::Storage)?;
            provenance.push(MemorySourceMetadata {
                owner_binding: owner_binding
                    .try_into()
                    .map_err(|_| MemoryApiError::Storage)?,
                conversation_binding: conversation_binding
                    .try_into()
                    .map_err(|_| MemoryApiError::Storage)?,
                source_reference: source_reference
                    .try_into()
                    .map_err(|_| MemoryApiError::Storage)?,
                classification: Self::class_from_code(class)?,
                origin: Self::origin_from_code(origin)?,
            });
        }
        Ok(MemoryCandidate {
            memory_id: id,
            body,
            kind: Self::kind_from_code(kind)?,
            provenance,
            classification: Self::class_from_code(classification)?,
        })
    }
}

impl MemoryBackend for SqliteTestBackend {
    fn register(
        &mut self,
        capability: &MemoryOwnerCapability,
        candidate: MemoryCandidate,
        _preflight: &MemoryOperationPreflight,
        receipt: MemoryOperationReceipt,
    ) -> Result<MemoryOperationReceipt, MemoryApiError> {
        let owner = Self::owner_binding(capability.owner_id());
        let mut connection = self.connection()?;
        let transaction = connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| MemoryApiError::Storage)?;
        Self::ensure_owner(&transaction, &owner)?;
        if Self::generation(&transaction, &owner)? != receipt.owner_generation() {
            return Err(MemoryApiError::StaleGeneration);
        }
        if let Some((identity, lineage, source_generation, owner_generation, version)) = transaction
            .query_row(
                "SELECT identity,lineage,source_generation,owner_generation,contract_version
                 FROM memory_receipts WHERE owner=?1 AND operation_id=?2",
                params![owner.as_slice(), receipt.operation_id()],
                |row| {
                    Ok((
                        row.get::<_, Vec<u8>>(0)?,
                        row.get::<_, Vec<u8>>(1)?,
                        row.get::<_, i64>(2)?,
                        row.get::<_, i64>(3)?,
                        row.get::<_, i64>(4)?,
                    ))
                },
            )
            .optional()
            .map_err(|_| MemoryApiError::Storage)?
        {
            let matches = identity == receipt.identity_digest()
                && lineage == receipt.lineage_digest()
                && source_generation as u64 == receipt.source_generation()
                && owner_generation as u64 == receipt.owner_generation()
                && version as u32 == receipt.contract_version();
            if matches {
                transaction.commit().map_err(|_| MemoryApiError::Storage)?;
                return Ok(receipt);
            }
            return Err(MemoryApiError::ReceiptMismatch);
        }
        transaction
            .execute(
                "INSERT INTO memory_records(owner,id,body,kind,class,active)
                 VALUES(?1,?2,?3,?4,?5,1)",
                params![
                    owner.as_slice(),
                    candidate.memory_id,
                    candidate.body,
                    Self::kind_code(candidate.kind),
                    Self::class_code(candidate.classification),
                ],
            )
            .map_err(|_| MemoryApiError::Storage)?;
        for (ordinal, source) in candidate.provenance.iter().enumerate() {
            transaction
                .execute(
                    "INSERT INTO memory_sources(owner,id,ordinal,owner_binding,conversation_binding,source_reference,class,origin)
                     VALUES(?1,?2,?3,?4,?5,?6,?7,?8)",
                    params![
                        owner.as_slice(),
                        candidate.memory_id,
                        ordinal as i64,
                        source.owner_binding.as_slice(),
                        source.conversation_binding.as_slice(),
                        source.source_reference.as_slice(),
                        Self::class_code(source.classification),
                        Self::origin_code(source.origin),
                    ],
                )
                .map_err(|_| MemoryApiError::Storage)?;
        }
        transaction
            .execute(
                "INSERT INTO memory_receipts(owner,operation_id,identity,lineage,source_generation,owner_generation,contract_version)
                 VALUES(?1,?2,?3,?4,?5,?6,?7)",
                params![
                    owner.as_slice(),
                    receipt.operation_id(),
                    receipt.identity_digest().as_slice(),
                    receipt.lineage_digest().as_slice(),
                    receipt.source_generation() as i64,
                    receipt.owner_generation() as i64,
                    receipt.contract_version() as i64,
                ],
            )
            .map_err(|_| MemoryApiError::Storage)?;
        transaction.commit().map_err(|_| MemoryApiError::Storage)?;
        Ok(receipt)
    }

    fn search(
        &self,
        capability: &MemoryOwnerCapability,
        request: &MemorySearchRequest,
    ) -> Result<MemorySearchResult, MemoryApiError> {
        let owner = Self::owner_binding(capability.owner_id());
        let connection = self.connection()?;
        if Self::generation(&connection, &owner)? != request.generation() {
            return Err(MemoryApiError::StaleGeneration);
        }
        let mut statement = connection
            .prepare(
                "SELECT id,body,kind,class FROM memory_records
                 WHERE owner=?1 AND active=1 AND body LIKE ?2 ORDER BY id LIMIT ?3",
            )
            .map_err(|_| MemoryApiError::Storage)?;
        let pattern = format!("%{}%", request.query());
        let rows = statement
            .query_map(
                params![owner.as_slice(), pattern, i64::from(request.limit())],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, i64>(2)?,
                        row.get::<_, i64>(3)?,
                    ))
                },
            )
            .map_err(|_| MemoryApiError::Storage)?;
        let stored = rows
            .collect::<Result<Vec<_>, _>>()
            .map_err(|_| MemoryApiError::Storage)?;
        let candidates = stored
            .into_iter()
            .map(|(id, body, kind, classification)| {
                Self::reconstruct(&connection, &owner, id, body, kind, classification)
            })
            .collect::<Result<Vec<_>, _>>()?;
        Ok(MemorySearchResult {
            candidates,
            metadata: Vec::new(),
            generation: request.generation(),
        })
    }

    fn list(
        &self,
        capability: &MemoryOwnerCapability,
        request: &MemoryListRequest,
    ) -> Result<MemoryListResult, MemoryApiError> {
        let owner = Self::owner_binding(capability.owner_id());
        let connection = self.connection()?;
        if Self::generation(&connection, &owner)? != request.generation() {
            return Err(MemoryApiError::StaleGeneration);
        }
        let mut statement = connection
            .prepare(
                "SELECT id,body,kind,class FROM memory_records
                 WHERE owner=?1 AND active=1 AND (?2 IS NULL OR id>?2)
                 ORDER BY id COLLATE BINARY ASC LIMIT ?3",
            )
            .map_err(|_| MemoryApiError::Storage)?;
        let rows = statement
            .query_map(
                params![
                    owner.as_slice(),
                    request.after_memory_id(),
                    i64::from(request.limit()) + 1
                ],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, i64>(2)?,
                        row.get::<_, i64>(3)?,
                    ))
                },
            )
            .map_err(|_| MemoryApiError::Storage)?;
        let stored = rows
            .collect::<Result<Vec<_>, _>>()
            .map_err(|_| MemoryApiError::Storage)?;
        let mut candidates = stored
            .into_iter()
            .map(|(id, body, kind, class)| {
                Self::reconstruct(&connection, &owner, id, body, kind, class)
            })
            .collect::<Result<Vec<_>, _>>()?;
        let next_cursor = if candidates.len() > usize::from(request.limit()) {
            candidates.truncate(usize::from(request.limit()));
            candidates
                .last()
                .map(|candidate| candidate.memory_id().to_owned())
        } else {
            None
        };
        MemoryListResult::new(candidates, next_cursor, request.generation())
    }

    fn current_generation(
        &self,
        capability: &MemoryOwnerCapability,
    ) -> Result<u64, MemoryApiError> {
        let owner = Self::owner_binding(capability.owner_id());
        let connection = self.connection()?;
        Self::generation(&connection, &owner)
    }

    fn delete(
        &mut self,
        capability: &MemoryOwnerCapability,
        memory_id: &str,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError> {
        let owner = Self::owner_binding(capability.owner_id());
        let mut connection = self.connection()?;
        let transaction = connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| MemoryApiError::Storage)?;
        Self::ensure_owner(&transaction, &owner)?;
        if Self::generation(&transaction, &owner)? != expected_generation {
            return Err(MemoryApiError::StaleGeneration);
        }
        let expected_generation_sql =
            i64::try_from(expected_generation).map_err(|_| MemoryApiError::StaleGeneration)?;
        transaction
            .execute(
                "UPDATE memory_records SET active=0 WHERE owner=?1 AND id=?2 AND active=1",
                params![owner.as_slice(), memory_id],
            )
            .map_err(|_| MemoryApiError::Storage)?;
        let updated = transaction
            .execute(
                "UPDATE memory_state SET generation=generation+1 WHERE owner=?1 AND generation=?2",
                params![owner.as_slice(), expected_generation_sql],
            )
            .map_err(|_| MemoryApiError::Storage)?;
        if updated != 1 {
            return Err(MemoryApiError::StaleGeneration);
        }
        let generation = expected_generation
            .checked_add(1)
            .ok_or(MemoryApiError::StaleGeneration)?;
        transaction.commit().map_err(|_| MemoryApiError::Storage)?;
        Ok(generation)
    }

    fn forget_owner(
        &mut self,
        capability: &MemoryOwnerCapability,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError> {
        let owner = Self::owner_binding(capability.owner_id());
        let mut connection = self.connection()?;
        let transaction = connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| MemoryApiError::Storage)?;
        Self::ensure_owner(&transaction, &owner)?;
        if Self::generation(&transaction, &owner)? != expected_generation {
            return Err(MemoryApiError::StaleGeneration);
        }
        let expected_generation_sql =
            i64::try_from(expected_generation).map_err(|_| MemoryApiError::StaleGeneration)?;
        transaction
            .execute(
                "UPDATE memory_records SET active=0 WHERE owner=?1 AND active=1",
                params![owner.as_slice()],
            )
            .map_err(|_| MemoryApiError::Storage)?;
        let updated = transaction
            .execute(
                "UPDATE memory_state SET generation=generation+1 WHERE owner=?1 AND generation=?2",
                params![owner.as_slice(), expected_generation_sql],
            )
            .map_err(|_| MemoryApiError::Storage)?;
        if updated != 1 {
            return Err(MemoryApiError::StaleGeneration);
        }
        let generation = expected_generation
            .checked_add(1)
            .ok_or(MemoryApiError::StaleGeneration)?;
        transaction.commit().map_err(|_| MemoryApiError::Storage)?;
        Ok(generation)
    }
}

struct TestAuthenticator;
impl MemoryOwnerAuthenticator for TestAuthenticator {
    fn authenticate_owner(
        &self,
        owner_id: &str,
        _: MemoryAuthorizationPurpose,
    ) -> Result<(), MemoryAuthorizationError> {
        if owner_id == OWNER {
            Ok(())
        } else {
            Err(MemoryAuthorizationError::Denied)
        }
    }
}

struct SyntheticProposalModel;
impl MemoryProposalModel for SyntheticProposalModel {
    fn propose(
        &self,
        sources: &[MemoryExtractionSource],
    ) -> Result<Vec<MemoryProposal>, MemoryModelError> {
        Ok(sources
            .iter()
            .enumerate()
            .map(|(index, source)| {
                MemoryProposal::new(
                    format!("synthetic-summary:{}", source.text()),
                    MemoryKind::Semantic,
                    vec![index],
                )
            })
            .collect())
    }
}

fn prepare(
    conversation: &str,
    message: &str,
    text: &str,
) -> (
    MemoryCandidate,
    MemoryOperationPreflight,
    MemoryOperationReceipt,
) {
    let input = [MemoryExtractionSource::new(
        OWNER,
        conversation,
        message,
        DataClass::Personal,
        MemorySourceOrigin::UserAuthored,
        text.to_owned(),
    )
    .unwrap()];
    let extraction_capability = capability(MemoryAuthorizationPurpose::MemoryExtract);
    let candidate = extract_candidates(extraction_capability, &SyntheticProposalModel, &input, 1)
        .unwrap()
        .into_iter()
        .next()
        .unwrap();
    let source = MemorySourceMetadata::new(
        OWNER,
        conversation,
        message,
        DataClass::Personal,
        MemorySourceOrigin::UserAuthored,
    )
    .unwrap();
    let preflight = preflight_memory_operation(
        OWNER,
        conversation,
        &format!("user-{message}"),
        &format!("assistant-{message}"),
        1,
        1,
        &[source],
    )
    .unwrap();
    let receipt = MemoryOperationReceipt::new(
        format!("operation-{conversation}-{message}"),
        *preflight.identity().as_bytes(),
        *preflight.lineage_identity().as_bytes(),
        1,
        1,
        1,
    )
    .unwrap();
    (candidate, preflight, receipt)
}

fn capability(purpose: MemoryAuthorizationPurpose) -> MemoryOwnerCapability {
    MemoryOwnerCapability::authorize(&TestAuthenticator, OWNER, purpose).unwrap()
}

struct TempDatabase(PathBuf);
impl Drop for TempDatabase {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

#[test]
fn writer_child() {
    let Ok(path) = std::env::var(WRITER_ENV) else {
        return;
    };
    let backend = SqliteTestBackend::open(path).unwrap();
    let mut api = MemoryApi::new(backend);
    for (conversation, message, text) in [
        (
            "conversation-synthetic-a",
            "message-synthetic-a",
            "a synthetic preference that varies with the source text",
        ),
        (
            "conversation-synthetic-b",
            "message-synthetic-b",
            "another synthetic event with distinct semantic content",
        ),
    ] {
        let (candidate, preflight, receipt) = prepare(conversation, message, text);
        api.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            candidate,
            &preflight,
            receipt,
        )
        .unwrap();
    }
}

#[test]
fn formal_memory_api_serializes_registration_with_owner_delete() {
    let sequence = TEMP_SEQUENCE.fetch_add(1, Ordering::Relaxed);
    let path = std::env::temp_dir().join(format!(
        "serea-memory-delete-race-{}-{sequence}.sqlite",
        std::process::id(),
    ));
    let database = TempDatabase(path.clone());
    let (candidate, preflight, receipt) = prepare(
        "conversation-synthetic-race",
        "message-synthetic-race",
        "synthetic race input only",
    );
    let memory_id = candidate.memory_id().to_owned();
    let registration_api = MemoryApi::new(SqliteTestBackend::open(&path).unwrap());
    let deletion_api = MemoryApi::new(SqliteTestBackend::open(&path).unwrap());
    let barrier = std::sync::Arc::new(Barrier::new(3));

    let registration_barrier = std::sync::Arc::clone(&barrier);
    let registration = std::thread::spawn(move || {
        let mut api = registration_api;
        registration_barrier.wait();
        api.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            candidate,
            &preflight,
            receipt,
        )
    });
    let deletion_barrier = std::sync::Arc::clone(&barrier);
    let deletion = std::thread::spawn(move || {
        let mut api = deletion_api;
        deletion_barrier.wait();
        api.delete(
            capability(MemoryAuthorizationPurpose::MemoryDelete),
            &memory_id,
            1,
        )
    });

    barrier.wait();
    let registration_result = registration.join().unwrap();
    assert!(matches!(
        registration_result,
        Ok(_) | Err(MemoryApiError::StaleGeneration)
    ));
    assert_eq!(deletion.join().unwrap(), Ok(2));

    let api = MemoryApi::new(SqliteTestBackend::open(&database.0).unwrap());
    let page = api
        .list(
            capability(MemoryAuthorizationPurpose::MemoryList),
            &MemoryListRequest::new(2, None, 10).unwrap(),
        )
        .unwrap();
    assert!(page.candidates().is_empty());
}

#[test]
fn uncommitted_transaction_child() {
    let Ok(path) = std::env::var(UNCOMMITTED_ENV) else {
        return;
    };
    let backend = SqliteTestBackend::open(path).unwrap();
    let mut connection = backend.connection().unwrap();
    let transaction = connection.transaction().unwrap();
    let owner = SqliteTestBackend::owner_binding(OWNER);
    transaction
        .execute(
            "INSERT INTO memory_state(owner,generation) VALUES(?1,1)",
            params![owner.as_slice()],
        )
        .unwrap();
    transaction
        .execute(
            "INSERT INTO memory_records(owner,id,body,kind,class,active) VALUES(?1,'memory-uncommitted','synthetic only',2,1,1)",
            params![owner.as_slice()],
        )
        .unwrap();
    transaction
        .execute(
            "INSERT INTO memory_receipts(owner,operation_id,identity,lineage,source_generation,owner_generation,contract_version) VALUES(?1,'operation-uncommitted',zeroblob(32),zeroblob(32),1,1,1)",
            params![owner.as_slice()],
        )
        .unwrap();

    // Simulate process death while both Memory and its operation receipt are in
    // the same uncommitted transaction. `exit` deliberately skips Rust Drop.
    std::process::exit(0);
}

#[test]
fn synthetic_sqlite_rolls_back_memory_and_receipt_on_process_death_inside_transaction() {
    let sequence = TEMP_SEQUENCE.fetch_add(1, Ordering::Relaxed);
    let path = std::env::temp_dir().join(format!(
        "serea-memory-uncommitted-{}-{sequence}.sqlite",
        std::process::id(),
    ));
    let database = TempDatabase(path.clone());
    let output = Command::new(std::env::current_exe().unwrap())
        .args([
            "--exact",
            "memory_contract::process_death_tests::uncommitted_transaction_child",
            "--nocapture",
        ])
        .env(UNCOMMITTED_ENV, &path)
        .output()
        .unwrap();
    assert!(
        output.status.success(),
        "synthetic interrupted transaction subprocess failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );

    let backend = SqliteTestBackend::open(&database.0).unwrap();
    let connection = backend.connection().unwrap();
    let owner = SqliteTestBackend::owner_binding(OWNER);
    let records: i64 = connection
        .query_row(
            "SELECT COUNT(*) FROM memory_records WHERE owner=?1",
            params![owner.as_slice()],
            |row| row.get(0),
        )
        .unwrap();
    let receipts: i64 = connection
        .query_row(
            "SELECT COUNT(*) FROM memory_receipts WHERE owner=?1",
            params![owner.as_slice()],
            |row| row.get(0),
        )
        .unwrap();
    assert_eq!(records, 0);
    assert_eq!(receipts, 0);
    assert_eq!(
        SqliteTestBackend::generation(&connection, &owner).unwrap(),
        1
    );
}

#[test]
fn synthetic_sqlite_api_survives_writer_process_exit_and_fences_forget() {
    let sequence = TEMP_SEQUENCE.fetch_add(1, Ordering::Relaxed);
    let path = std::env::temp_dir().join(format!(
        "serea-memory-gate-c-{}-{sequence}.sqlite",
        std::process::id(),
    ));
    let database = TempDatabase(path.clone());
    let output = Command::new(std::env::current_exe().unwrap())
        .args([
            "--exact",
            "memory_contract::process_death_tests::writer_child",
            "--nocapture",
        ])
        .env(WRITER_ENV, &path)
        .output()
        .unwrap();
    assert!(
        output.status.success(),
        "synthetic writer subprocess failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );

    let backend = SqliteTestBackend::open(&database.0).unwrap();
    let api = MemoryApi::new(backend);
    let hits = api
        .search(
            capability(MemoryAuthorizationPurpose::MemorySearch),
            &MemorySearchRequest::new("synthetic-summary".into(), 1, 10).unwrap(),
        )
        .unwrap();
    assert_eq!(hits.candidates.len(), 2);
    let first_page = api
        .list(
            capability(MemoryAuthorizationPurpose::MemoryList),
            &MemoryListRequest::new(1, None, 1).unwrap(),
        )
        .unwrap();
    assert_eq!(first_page.candidates().len(), 1);
    let cursor = first_page.next_cursor().unwrap().to_owned();
    let second_page = api
        .list(
            capability(MemoryAuthorizationPurpose::MemoryList),
            &MemoryListRequest::new(1, Some(cursor), 1).unwrap(),
        )
        .unwrap();
    assert_eq!(second_page.candidates().len(), 1);
    assert!(second_page.next_cursor().is_none());

    let first_id = hits.candidates[0].memory_id().to_owned();
    let stale = prepare(
        "conversation-stale",
        "message-stale",
        "Synthetic stale regeneration",
    );
    let mut api = MemoryApi::new(SqliteTestBackend::open(&database.0).unwrap());
    assert_eq!(
        api.delete(
            capability(MemoryAuthorizationPurpose::MemoryDelete),
            &first_id,
            1
        ),
        Ok(2),
    );
    assert_eq!(
        api.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            stale.0.clone(),
            &stale.1,
            stale.2.clone(),
        ),
        Err(MemoryApiError::StaleGeneration),
    );
    assert_eq!(
        MemoryApi::new(SqliteTestBackend::open(&database.0).unwrap())
            .search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("synthetic-summary".into(), 2, 10).unwrap(),
            )
            .unwrap()
            .candidates
            .len(),
        1,
    );
    assert_eq!(
        MemoryApi::new(SqliteTestBackend::open(&database.0).unwrap())
            .forget(capability(MemoryAuthorizationPurpose::MemoryForget), 2),
        Ok(3),
    );
    assert_eq!(
        MemoryApi::new(SqliteTestBackend::open(&database.0).unwrap())
            .search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("synthetic-summary".into(), 3, 10).unwrap(),
            )
            .unwrap()
            .candidates
            .len(),
        0,
    );
    assert_eq!(
        MemoryApi::new(SqliteTestBackend::open(&database.0).unwrap()).register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            stale.0,
            &stale.1,
            stale.2,
        ),
        Err(MemoryApiError::StaleGeneration),
    );
}
