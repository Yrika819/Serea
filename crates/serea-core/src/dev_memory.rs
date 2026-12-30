//! Synthetic Core-to-P7 Memory adapter for isolated development fixtures.
//!
//! This adapter deliberately consumes the existing storage-owned
//! `P7DevCompletedConversation` contract. Core has no shared Chat/Conversation
//! DTO yet, so this module does not introduce one. It is not a production
//! adapter and must only receive synthetic fixture values.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Cursor, Read, Write};
use std::path::{Path, PathBuf};

use crate::memory_contract::{
    MemoryOperationReceipt, MemoryPreflightError, MemorySourceMetadata, MemorySourceOrigin,
    preflight_memory_operation,
};
use serea_protocol::{Clock, DataClass, EpochMillis};
use serea_storage::p7_gate_c::LedgerError;
use serea_storage::{
    MemoryClass, MemoryRetrievalPage, P7DevCompletedConversation, P7DevConnection,
    P7DevExtractionError, P7DevForgetStatus, P7DevTurnClass,
};
use sha2::{Digest, Sha256};

const MAX_QUEUE_ENTRIES: usize = 64;
const MAX_QUEUE_BYTES: usize = 256 * 1024;
const MAX_FIXTURE_TEXT_BYTES: usize = 16 * 1024;
const MAX_FIXTURE_TURNS: usize = 32;
const SYNTHETIC_MEMORY_OWNER_ID: &str = "own_00000000000000000000000000000071";

/// A bounded synthetic context candidate carrying its durable Core source receipt.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SyntheticMemoryContextRecord {
    /// Stable P7 Memory record identifier.
    pub memory_id: String,
    /// Allowlisted synthetic summary text; never arbitrary stored content.
    pub body: String,
    /// Conversation that supplied the source turn.
    pub source_conversation_id: String,
    /// User-authored message identifiers supporting this candidate.
    pub source_message_ids: Vec<String>,
    /// Synthetic owner scope used by this development fixture.
    pub owner_id: String,
    /// Stable operation reference persisted with the extraction receipt.
    pub operation_id: String,
    /// Source generation recorded at extraction admission.
    pub source_generation: u64,
    /// Version of the extraction contract recorded at admission.
    pub contract_version: u32,
    /// Digest of the typed operation identity bound to the receipt.
    pub identity_digest: [u8; 32],
    /// Digest of the source lineage bound to the receipt.
    pub lineage_digest: [u8; 32],
    /// Memory classification, limited to public or personal synthetic values.
    pub classification: String,
    /// Origin type of the source turns.
    pub source_origin: String,
    /// Absolute expiration time for this candidate.
    pub expires_at_ms: i64,
}

fn fixture_source_references(lineage: &str) -> Option<(String, Vec<String>)> {
    fn take_sized(value: &str) -> Option<(&str, &str)> {
        let (length, rest) = value.split_once(':')?;
        let length = length.parse::<usize>().ok()?;
        if length == 0 || length > 128 || !rest.is_char_boundary(length) || rest.len() < length {
            return None;
        }
        Some(rest.split_at(length))
    }

    let mut rest = lineage.strip_prefix("p7-conversation-v1|")?;
    let (conversation_id, tail) = take_sized(rest)?;
    if !is_canonical_synthetic_identifier(conversation_id) {
        return None;
    }
    rest = tail.strip_prefix('|')?;
    let mut message_ids = Vec::new();
    while !rest.is_empty() {
        let (source_id, tail) = take_sized(rest)?;
        let is_message_id = source_id.len() <= 64
            && source_id
                .bytes()
                .all(|byte| byte.is_ascii_hexdigit() || byte == b'-');
        let is_synthetic_alias = source_id.starts_with("synthetic-source-")
            && source_id.len() <= 128
            && source_id
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-');
        if !is_message_id && !is_synthetic_alias {
            return None;
        }
        let attribution = tail.strip_prefix(':')?;
        let (attribution, next) = match attribution.split_once('|') {
            Some((attribution, next)) => (attribution, next),
            None => (attribution, ""),
        };
        if !matches!(
            attribution,
            "PUBLIC:USER_AUTHORED" | "PERSONAL:USER_AUTHORED"
        ) {
            return None;
        }
        if is_message_id {
            if message_ids.iter().any(|prior| prior == source_id) {
                return None;
            }
            message_ids.push(source_id.to_owned());
        }
        rest = next;
    }
    (!message_ids.is_empty()).then(|| (conversation_id.to_owned(), message_ids))
}

fn fixture_source_message_id(lineage: &str) -> Option<String> {
    fixture_source_references(lineage)?.1.into_iter().next()
}

/// Independent development adapter around the C-08 synthetic P7 connection.
///
/// It does not alter Core initialization, Store ownership, TaskEngine,
/// authorization policy, or WAL handling. The P7 fixture keeps its existing
/// synthetic Owner and authentication boundary.
pub struct DevMemoryAdapter {
    connection: P7DevConnection,
    database_path: PathBuf,
    ledger_path: PathBuf,
    checkpoint_path: PathBuf,
    queue_path: PathBuf,
}

/// The original completed Chat result and best-effort synthetic Memory result.
///
/// Keeping `chat_result` generic ensures extraction errors cannot replace or
/// invalidate the completed Chat result. This type says nothing about failed,
/// cancelled, or in-progress chats; callers must invoke the adapter only from
/// the completed-result path and must pass synthetic fixture conversations.
pub struct CompletedChatMemory<R> {
    /// The completed Chat result, returned unchanged even when extraction fails.
    pub chat_result: R,
    /// Stable, content-derived extraction request identifier for this fixture.
    pub extraction_request_id: String,
    /// The existing P7 admission summary's inserted count, or its extraction error.
    pub extraction: Result<usize, P7DevExtractionError>,
}

impl DevMemoryAdapter {
    /// Opens the dedicated synthetic P7 fixture at these paths.
    ///
    /// Callers must provide new temporary fixture paths. This does not open or
    /// migrate an ordinary Core database.
    pub fn open(
        database_path: impl AsRef<Path>,
        ledger_path: impl AsRef<Path>,
        checkpoint_path: impl AsRef<Path>,
    ) -> Result<Self, serea_storage::StoreError> {
        let database_path = database_path.as_ref().to_path_buf();
        let ledger_path = ledger_path.as_ref().to_path_buf();
        let checkpoint_path = checkpoint_path.as_ref().to_path_buf();
        let queue_path = completion_queue_path(&database_path);
        let connection = P7DevConnection::open(&database_path, &ledger_path, &checkpoint_path)?;
        Ok(Self {
            connection,
            database_path,
            ledger_path,
            checkpoint_path,
            queue_path,
        })
    }

    /// Opens a fresh synthetic fixture or recovers an existing one after process restart.
    pub fn open_or_recover(
        database_path: impl AsRef<Path>,
        ledger_path: impl AsRef<Path>,
        checkpoint_path: impl AsRef<Path>,
    ) -> Result<Self, serea_storage::StoreError> {
        let database_path = database_path.as_ref().to_path_buf();
        let ledger_path = ledger_path.as_ref().to_path_buf();
        let checkpoint_path = checkpoint_path.as_ref().to_path_buf();
        let queue_path = completion_queue_path(&database_path);
        let _lock =
            lock_completion_queue(&queue_path).map_err(|_| serea_storage::StoreError::Busy)?;
        let connection = if database_path.exists() {
            P7DevConnection::reopen(&database_path, &ledger_path, &checkpoint_path)?
        } else {
            P7DevConnection::open(&database_path, &ledger_path, &checkpoint_path)?
        };
        Ok(Self {
            connection,
            database_path,
            ledger_path,
            checkpoint_path,
            queue_path,
        })
    }

    /// Reopens the same synthetic fixture through the existing recovery barrier.
    pub fn reopen(&self) -> Result<Self, serea_storage::StoreError> {
        let _lock =
            lock_completion_queue(&self.queue_path).map_err(|_| serea_storage::StoreError::Busy)?;
        let connection = P7DevConnection::reopen(
            &self.database_path,
            &self.ledger_path,
            &self.checkpoint_path,
        )?;
        Ok(Self {
            connection,
            database_path: self.database_path.clone(),
            ledger_path: self.ledger_path.clone(),
            checkpoint_path: self.checkpoint_path.clone(),
            queue_path: self.queue_path.clone(),
        })
    }

    /// Composes a successful synthetic Chat result with the C-08 completed
    /// conversation fixture. The C-08 Mock extractor and existing storage
    /// admission/lease, provenance, persistence, and Forget paths remain
    /// authoritative.
    ///
    /// Failed or cancelled Chat results pass through unchanged and do not run
    /// extraction. An unfinished Chat has no successful result to pass. This
    /// method still accepts only synthetic fixture conversations; that type is
    /// not a production conversation contract.
    pub fn on_chat_result<R, E>(
        &self,
        chat_result: Result<R, E>,
        conversation: &P7DevCompletedConversation,
        clock: &dyn Clock,
    ) -> Result<CompletedChatMemory<R>, E> {
        let chat_result = chat_result?;
        let extraction_receipt = match stable_extraction_receipt(conversation) {
            Ok(receipt) => receipt,
            Err(error) => {
                return Ok(CompletedChatMemory {
                    chat_result,
                    extraction_request_id: String::new(),
                    extraction: Err(error),
                });
            }
        };
        let extraction_request_id = extraction_receipt.operation_id().to_owned();
        let extraction = match lock_completion_queue(&self.queue_path) {
            Err(_) => Err(P7DevExtractionError::StorageFailed),
            Ok(_lock) if !matches!(self.connection.pending_conversation_deletion(), Ok(false)) => {
                Err(P7DevExtractionError::StorageFailed)
            }
            Ok(_lock) => match self
                .connection
                .conversation_deleted(&conversation.conversation_id)
            {
                Ok(false) => self.connection.extract_and_save_completed_with_receipt(
                    conversation,
                    extraction_receipt.operation_id(),
                    extraction_receipt.identity_digest(),
                    extraction_receipt.lineage_digest(),
                    clock,
                ),
                Ok(true) => Err(P7DevExtractionError::StaleGeneration),
                Err(_) => Err(P7DevExtractionError::StorageFailed),
            },
        };
        Ok(CompletedChatMemory {
            chat_result,
            extraction_request_id,
            extraction,
        })
    }

    fn extract_completed<R>(
        &self,
        chat_result: R,
        conversation: &P7DevCompletedConversation,
        clock: &dyn Clock,
    ) -> CompletedChatMemory<R> {
        let extraction_receipt = match stable_extraction_receipt(conversation) {
            Ok(receipt) => receipt,
            Err(error) => {
                return CompletedChatMemory {
                    chat_result,
                    extraction_request_id: String::new(),
                    extraction: Err(error),
                };
            }
        };
        let extraction_request_id = extraction_receipt.operation_id().to_owned();
        let extraction = match self
            .connection
            .conversation_deleted(&conversation.conversation_id)
        {
            Ok(false) => self.connection.extract_and_save_completed_with_receipt(
                conversation,
                extraction_receipt.operation_id(),
                extraction_receipt.identity_digest(),
                extraction_receipt.lineage_digest(),
                clock,
            ),
            Ok(true) => Err(P7DevExtractionError::StaleGeneration),
            Err(_) => Err(P7DevExtractionError::StorageFailed),
        };
        CompletedChatMemory {
            chat_result,
            extraction_request_id,
            extraction,
        }
    }

    /// Durably queues an explicitly completed synthetic fixture conversation.
    ///
    /// Re-queueing the same content is idempotent. This method cannot accept
    /// ordinary Chat data because it retains the P7 development fixture type.
    pub fn queue_android_synthetic_fixture(
        &self,
        conversation_id: String,
        user_message_id: String,
        assistant_message_id: String,
    ) -> io::Result<String> {
        self.queue_android_fixture_parts(
            conversation_id,
            user_message_id,
            assistant_message_id,
            1,
            1,
            "Synthetic fixture preference: remember Kyoto as the test destination.",
            "Synthetic fixture acknowledged Kyoto.",
            P7DevTurnClass::Personal,
        )
    }

    /// Development-only extraction from an exact allowlist of synthetic user turns.
    /// It is not a production API and cannot accept arbitrary conversation text.
    // Preserve the explicit synthetic source identity at this dev-only bridge boundary.
    #[allow(clippy::too_many_arguments)]
    pub fn queue_android_synthetic_text_fixture(
        &self,
        conversation_id: String,
        user_message_id: String,
        assistant_message_id: String,
        source_generation: u64,
        contract_version: u32,
        user_text: String,
        memory_class: String,
        user_source_origin: String,
    ) -> io::Result<String> {
        if !matches!(
            user_text.as_str(),
            "Synthetic preference: Kyoto"
                | "Synthetic preference: Lisbon"
                | "Synthetic preference: Sapporo"
        ) || !matches!(memory_class.as_str(), "PUBLIC" | "PERSONAL")
            || user_source_origin != "USER_AUTHORED"
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "non-allowlisted synthetic fixture text",
            ));
        }
        self.queue_android_fixture_parts(
            conversation_id,
            user_message_id,
            assistant_message_id,
            source_generation,
            contract_version,
            &user_text,
            "Synthetic fixture acknowledged.",
            if memory_class == "PUBLIC" {
                P7DevTurnClass::Public
            } else {
                P7DevTurnClass::Personal
            },
        )
    }

    // The helper mirrors the validated fields passed by the synthetic Android fixture API.
    #[allow(clippy::too_many_arguments)]
    fn queue_android_fixture_parts(
        &self,
        conversation_id: String,
        user_message_id: String,
        assistant_message_id: String,
        source_generation: u64,
        contract_version: u32,
        user_text: &str,
        assistant_text: &str,
        class: P7DevTurnClass,
    ) -> io::Result<String> {
        if !conversation_id.starts_with("synthetic-chat-")
            || conversation_id.len() > 96
            || source_generation == 0
            || contract_version == 0
            || !conversation_id
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
            || [user_message_id.as_str(), assistant_message_id.as_str()]
                .iter()
                .any(|id| {
                    id.is_empty()
                        || id.len() > 64
                        || !id
                            .bytes()
                            .all(|byte| byte.is_ascii_hexdigit() || byte == b'-')
                })
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid synthetic Android identity",
            ));
        }
        let conversation = P7DevCompletedConversation {
            conversation_id,
            source_generation,
            contract_version,
            turns: vec![
                serea_storage::P7DevTurn {
                    turn_id: user_message_id,
                    role: serea_storage::P7DevTurnRole::User,
                    class,
                    text: user_text.into(),
                },
                serea_storage::P7DevTurn {
                    turn_id: assistant_message_id,
                    role: serea_storage::P7DevTurnRole::Assistant,
                    class,
                    text: assistant_text.into(),
                },
            ],
        };
        self.queue_completed(&conversation)
    }

    /// Process and retrieve one Android integration fixture by its queue identity.
    pub fn process_android_synthetic_fixture(
        &self,
        clock: &dyn Clock,
    ) -> io::Result<Option<(String, String, String)>> {
        self.process_android_fixture_selected(None, clock)
    }

    /// Process only the specified durable extraction request; other queue entries remain untouched.
    pub fn process_android_synthetic_fixture_for(
        &self,
        request_id: &str,
        clock: &dyn Clock,
    ) -> io::Result<Option<(String, String, String)>> {
        self.process_android_fixture_selected(Some(request_id), clock)
    }

    fn process_android_fixture_selected(
        &self,
        request_id: Option<&str>,
        clock: &dyn Clock,
    ) -> io::Result<Option<(String, String, String)>> {
        let _lock = lock_completion_queue(&self.queue_path)?;
        if !matches!(self.connection.pending_conversation_deletion(), Ok(false)) {
            return Err(io::Error::other("synthetic deletion pending"));
        }
        let mut queued = read_completion_queue(&self.queue_path)?;
        let Some(index) = queued.iter().position(|conversation| {
            stable_extraction_request_id(conversation)
                .is_ok_and(|queued_id| request_id.is_none_or(|id| queued_id == id))
        }) else {
            return Ok(None);
        };
        let result = self.extract_completed((), &queued[index], clock);
        match &result.extraction {
            Err(error) if is_transient_extraction_error(error) => {
                return Err(io::Error::other("synthetic extraction requires retry"));
            }
            Err(_) => {
                queued.remove(index);
                write_completion_queue(&self.queue_path, &queued)?;
                return Ok(None);
            }
            Ok(_) => {}
        }
        let now = clock
            .now_ms()
            .map_err(|_| io::Error::other("clock unavailable"))?;
        let found = self
            .connection
            .find_extraction_result(&result.extraction_request_id, now)
            .map_err(|_| io::Error::other("memory retrieval failed"))?;
        let Some((memory_id, body)) = found else {
            if result.extraction == Ok(0) {
                queued.remove(index);
                write_completion_queue(&self.queue_path, &queued)?;
                return Ok(None);
            }
            return Err(io::Error::other(
                "processed fixture absent from exact lookup",
            ));
        };
        let found = (result.extraction_request_id, memory_id, body);
        queued.remove(index);
        write_completion_queue(&self.queue_path, &queued)?;
        Ok(Some(found))
    }

    /// Forget an Android synthetic fixture using the integration's stable operation identity.
    pub fn forget_android_synthetic_fixture(&self, memory_id: &str) -> Result<bool, LedgerError> {
        let digest = Sha256::digest(memory_id.as_bytes());
        let encoded = digest
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect::<String>();
        let operation_id = format!("android-forget-v2-{encoded}");
        self.forget(&operation_id, memory_id).map(|status| {
            matches!(
                status,
                P7DevForgetStatus::Completed | P7DevForgetStatus::AlreadyCompleted
            )
        })
    }

    /// Queue an explicitly completed P7 development fixture with stable extraction identity.
    pub fn queue_completed(&self, conversation: &P7DevCompletedConversation) -> io::Result<String> {
        let _lock = lock_completion_queue(&self.queue_path)?;
        validate_fixture_size(conversation)?;
        match self
            .connection
            .conversation_deleted(&conversation.conversation_id)
        {
            Ok(false) => {}
            Ok(true) => {
                return Err(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "synthetic conversation deleted",
                ));
            }
            Err(_) => return Err(io::Error::other("synthetic deletion barrier unavailable")),
        }
        let request_id = stable_extraction_request_id(conversation).map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid synthetic completion identity",
            )
        })?;
        let mut queued = read_completion_queue(&self.queue_path)?;
        if let Some(existing) = queued
            .iter()
            .find(|item| stable_extraction_request_id(item).is_ok_and(|id| id == request_id))
        {
            if existing != conversation {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "synthetic completion identity reused with different payload",
                ));
            }
        } else {
            if queued.len() >= MAX_QUEUE_ENTRIES {
                return Err(io::Error::new(
                    io::ErrorKind::WouldBlock,
                    "synthetic completion queue is full",
                ));
            }
            queued.push(conversation.clone());
            write_completion_queue(&self.queue_path, &queued)?;
        }
        Ok(request_id)
    }

    /// Processes durably queued completed synthetic conversations.
    ///
    /// Successful extraction attempts are removed; failures remain queued for
    /// retry after transient storage or clock failures.
    ///
    /// The file replacement supports recovery after process restart. An OS file
    /// lock serializes open, enqueue, process, and Forget across adapter instances.
    pub fn process_pending(&self, clock: &dyn Clock) -> io::Result<Vec<CompletedChatMemory<()>>> {
        let _lock = lock_completion_queue(&self.queue_path)?;
        if !matches!(self.connection.pending_conversation_deletion(), Ok(false)) {
            return Err(io::Error::other("synthetic deletion pending"));
        }
        let queued = read_completion_queue(&self.queue_path)?;
        if queued.is_empty() {
            return Ok(Vec::new());
        }

        let mut results = Vec::with_capacity(queued.len());
        let mut retry = Vec::new();
        for conversation in &queued {
            let result = self.extract_completed((), conversation, clock);
            if result.extraction.as_ref().is_err_and(|error| {
                is_transient_extraction_error(error)
                    || matches!(
                        error,
                        P7DevExtractionError::InvalidRequestId
                            | P7DevExtractionError::ConversationNotComplete
                            | P7DevExtractionError::InvalidSourceLineage
                    )
            }) {
                retry.push(conversation.clone());
            }
            results.push(result);
        }
        write_completion_queue(&self.queue_path, &retry)?;
        Ok(results)
    }

    /// Persist and complete a synthetic-only conversation deletion. All adapter operations
    /// share the queue lock; a crash leaves PENDING and blocks fixture retrieval until retry.
    pub fn delete_synthetic_conversation(
        &self,
        conversation_id: &str,
        source_generation: u64,
        tombstone_generation: u64,
        operation_id: &str,
        _clock: &dyn Clock,
    ) -> io::Result<()> {
        if !is_canonical_synthetic_identifier(conversation_id)
            || tombstone_generation <= source_generation
            || stable_synthetic_deletion_operation_id(
                conversation_id,
                source_generation,
                tombstone_generation,
            ) != Some(operation_id.to_owned())
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid synthetic deletion identity",
            ));
        }
        let _lock = lock_completion_queue(&self.queue_path)?;
        self.connection
            .begin_conversation_deletion(
                conversation_id,
                source_generation,
                tombstone_generation,
                operation_id,
            )
            .map_err(|_| io::Error::other("deletion intent unavailable"))?;
        for memory_id in self
            .connection
            .conversation_memory_ids(conversation_id)
            .map_err(|_| io::Error::other("deletion provenance unavailable"))?
        {
            let digest = Sha256::digest(memory_id.as_bytes());
            let encoded = digest
                .iter()
                .map(|byte| format!("{byte:02x}"))
                .collect::<String>();
            let operation_id = format!("android-forget-v2-{encoded}");
            match self.connection.forget(&operation_id, &memory_id) {
                Ok(P7DevForgetStatus::Completed | P7DevForgetStatus::AlreadyCompleted) => {}
                _ => return Err(io::Error::other("synthetic forget pending")),
            }
        }
        let mut queued = read_completion_queue(&self.queue_path)?;
        queued.retain(|item| item.conversation_id != conversation_id);
        write_completion_queue(&self.queue_path, &queued)?;
        self.connection
            .complete_conversation_deletion(conversation_id, operation_id)
            .map_err(|_| io::Error::other("deletion completion unavailable"))
    }

    /// Return only the exact allowlisted note associated with a synthetic search term.
    pub fn search_android_synthetic_text_fixture(
        &self,
        query: &str,
        class: &str,
        clock: &dyn Clock,
    ) -> io::Result<String> {
        if !matches!(query, "Kyoto" | "Lisbon") || !matches!(class, "PUBLIC" | "PERSONAL") {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "non-allowlisted synthetic query",
            ));
        }
        let now = clock
            .now_ms()
            .map_err(|_| io::Error::other("clock unavailable"))?;
        let page = self
            .retrieve(
                if class == "PUBLIC" {
                    P7DevTurnClass::Public
                } else {
                    P7DevTurnClass::Personal
                },
                query,
                now,
                4096,
            )
            .map_err(|_| io::Error::other("synthetic retrieval unavailable"))?;
        let expected = format!("Synthetic note: Synthetic preference: {query}");
        Ok(page
            .entries
            .iter()
            .find(|entry| entry.record.body == expected)
            .and_then(|entry| {
                let source_id = fixture_source_message_id(&entry.provenance.source_id)?;
                Some(format!(
                    "{}|{}|{}",
                    entry.record.memory_id, entry.record.body, source_id
                ))
            })
            .unwrap_or_default())
    }

    /// Return a typed, source-bound context record for the exact synthetic fixture.
    /// The record is eligible for local test Chat only; it grants no provider egress.
    pub fn search_android_synthetic_context_fixture(
        &self,
        query: &str,
        class: &str,
        clock: &dyn Clock,
    ) -> io::Result<Option<SyntheticMemoryContextRecord>> {
        if !matches!(query, "Kyoto" | "Lisbon") || !matches!(class, "PUBLIC" | "PERSONAL") {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "non-allowlisted synthetic query",
            ));
        }
        let now = clock
            .now_ms()
            .map_err(|_| io::Error::other("clock unavailable"))?;
        let page = self
            .retrieve(
                if class == "PUBLIC" {
                    P7DevTurnClass::Public
                } else {
                    P7DevTurnClass::Personal
                },
                query,
                now,
                4096,
            )
            .map_err(|_| io::Error::other("synthetic retrieval unavailable"))?;
        let expected = format!("Synthetic note: Synthetic preference: {query}");
        let Some(entry) = page
            .entries
            .iter()
            .find(|entry| entry.record.body == expected)
        else {
            return Ok(None);
        };
        let (source_conversation_id, source_message_ids) =
            fixture_source_references(&entry.provenance.source_id).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidData,
                    "invalid synthetic source receipt",
                )
            })?;
        let source_task = entry.provenance.source_task_id.as_deref().ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                "missing synthetic operation receipt",
            )
        })?;
        let (operation_id, source_memory_id) = source_task.rsplit_once(':').ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid synthetic operation receipt",
            )
        })?;
        if source_memory_id != entry.record.memory_id {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "mismatched synthetic memory receipt",
            ));
        }
        let Some((
            receipt_conversation,
            source_generation,
            contract_version,
            identity_digest,
            lineage_digest,
        )) = self
            .connection
            .source_operation_receipt(operation_id, &entry.record.memory_id, now)
            .map_err(|_| io::Error::other("synthetic receipt lookup unavailable"))?
        else {
            return Ok(None);
        };
        if receipt_conversation != source_conversation_id
            || identity_digest == [0; 32]
            || lineage_digest == [0; 32]
            || entry.record.expires_at_ms <= now.get()
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "synthetic memory receipt mismatch",
            ));
        }
        let classification = match entry.record.class {
            MemoryClass::Public => "PUBLIC",
            MemoryClass::Personal => "PERSONAL",
        };
        if classification != class {
            return Ok(None);
        }
        Ok(Some(SyntheticMemoryContextRecord {
            memory_id: entry.record.memory_id.clone(),
            body: entry.record.body.clone(),
            source_conversation_id,
            source_message_ids,
            owner_id: SYNTHETIC_MEMORY_OWNER_ID.to_owned(),
            operation_id: operation_id.to_owned(),
            source_generation,
            contract_version,
            identity_digest,
            lineage_digest,
            classification: classification.to_owned(),
            source_origin: "USER_AUTHORED".to_owned(),
            expires_at_ms: entry.record.expires_at_ms,
        }))
    }

    /// Verify a retrieved record again after Chat context construction and before dispatch.
    // Revalidate every independent provenance field at the synthetic dispatch fence.
    #[allow(clippy::too_many_arguments)]
    pub fn android_synthetic_context_is_current(
        &self,
        operation_id: &str,
        memory_id: &str,
        conversation_id: &str,
        source_generation: u64,
        contract_version: u32,
        identity_digest: &[u8; 32],
        lineage_digest: &[u8; 32],
        clock: &dyn Clock,
    ) -> io::Result<bool> {
        let now = clock
            .now_ms()
            .map_err(|_| io::Error::other("clock unavailable"))?;
        let _lock = lock_completion_queue(&self.queue_path)
            .map_err(|_| io::Error::other("synthetic context lock unavailable"))?;
        self.connection
            .memory_context_is_current(
                operation_id,
                memory_id,
                conversation_id,
                source_generation,
                contract_version,
                identity_digest,
                lineage_digest,
                now,
            )
            .map_err(|_| io::Error::other("synthetic context revalidation unavailable"))
    }

    /// Retrieves bounded lexical results from the existing synthetic fixture.
    pub fn retrieve(
        &self,
        class: P7DevTurnClass,
        query: &str,
        now: EpochMillis,
        context_budget_bytes: usize,
    ) -> Result<MemoryRetrievalPage, serea_storage::StoreError> {
        let _lock =
            lock_completion_queue(&self.queue_path).map_err(|_| serea_storage::StoreError::Busy)?;
        if self.connection.pending_conversation_deletion()? {
            return Err(serea_storage::StoreError::LeaseFenced);
        }
        self.connection
            .retrieve(class, query, now, context_budget_bytes)
    }

    /// Applies the existing synthetic authenticated Forget operation.
    pub fn forget(
        &self,
        operation_id: &str,
        memory_id: &str,
    ) -> Result<P7DevForgetStatus, LedgerError> {
        let _lock = lock_completion_queue(&self.queue_path).map_err(|_| LedgerError::Io)?;
        self.connection.forget(operation_id, memory_id)
    }
}

fn completion_queue_path(database_path: &Path) -> PathBuf {
    let mut path = database_path.as_os_str().to_os_string();
    path.push(".completed-chat-queue");
    PathBuf::from(path)
}

fn lock_completion_queue(path: &Path) -> io::Result<File> {
    let mut lock_path = path.as_os_str().to_os_string();
    lock_path.push(".lock");
    let file = OpenOptions::new()
        .create(true)
        .truncate(false)
        .read(true)
        .write(true)
        .open(lock_path)?;
    file.try_lock()?;
    Ok(file)
}

fn validate_fixture_size(conversation: &P7DevCompletedConversation) -> io::Result<()> {
    let invalid = || {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "synthetic fixture exceeds queue limits",
        )
    };
    if conversation.conversation_id.is_empty()
        || conversation.source_generation == 0
        || conversation.contract_version == 0
        || conversation.conversation_id.len() > 128
        || conversation.turns.is_empty()
        || conversation.turns.len() > MAX_FIXTURE_TURNS
        || conversation.turns.iter().any(|turn| {
            turn.turn_id.is_empty()
                || turn.turn_id.len() > 128
                || turn.text.len() > MAX_FIXTURE_TEXT_BYTES
        })
    {
        return Err(invalid());
    }
    Ok(())
}

fn is_transient_extraction_error(error: &P7DevExtractionError) -> bool {
    matches!(
        error,
        P7DevExtractionError::StorageFailed
            | P7DevExtractionError::ClockRollback
            | P7DevExtractionError::ConcurrentExtraction
            | P7DevExtractionError::DailyLimitReached
            | P7DevExtractionError::LeaseExpired
            | P7DevExtractionError::StaleLease
            | P7DevExtractionError::ExtractorFailed
    )
}

fn read_completion_queue(path: &Path) -> io::Result<Vec<P7DevCompletedConversation>> {
    if !path.exists() {
        return Ok(Vec::new());
    }
    if fs::metadata(path)?.len() > MAX_QUEUE_BYTES as u64 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "synthetic completion queue exceeds size limit",
        ));
    }
    let bytes = fs::read(path)?;
    let mut cursor = Cursor::new(bytes.as_slice());
    let mut magic = [0; 8];
    cursor.read_exact(&mut magic)?;
    let version_two = magic == *b"SEREAQC2";
    if !version_two && magic != *b"SEREAQC1" {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid synthetic completion queue header",
        ));
    }
    let count = read_u64(&mut cursor)?;
    if count > MAX_QUEUE_ENTRIES as u64 || count > (bytes.len() / 16) as u64 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid synthetic completion queue entry count",
        ));
    }
    let mut queued = Vec::new();
    for _ in 0..count {
        let conversation_id = read_string(&mut cursor)?;
        let (source_generation, contract_version) = if version_two {
            (read_u64(&mut cursor)?, read_u32(&mut cursor)?)
        } else {
            (0, 0)
        };
        let turn_count = read_u64(&mut cursor)?;
        if turn_count > MAX_FIXTURE_TURNS as u64 || turn_count > (bytes.len() / 18) as u64 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid synthetic completion queue turn count",
            ));
        }
        let mut turns = Vec::new();
        for _ in 0..turn_count {
            let turn_id = read_string(&mut cursor)?;
            let role = match read_byte(&mut cursor)? {
                0 => serea_storage::P7DevTurnRole::User,
                1 => serea_storage::P7DevTurnRole::Assistant,
                _ => {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "invalid turn role",
                    ));
                }
            };
            let class = match read_byte(&mut cursor)? {
                0 => P7DevTurnClass::Public,
                1 => P7DevTurnClass::Personal,
                _ => {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "invalid turn class",
                    ));
                }
            };
            let text = read_string(&mut cursor)?;
            if turn_id.len() > 128 || text.len() > MAX_FIXTURE_TEXT_BYTES {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "synthetic queue entry exceeds input limits",
                ));
            }
            turns.push(serea_storage::P7DevTurn {
                turn_id,
                role,
                class,
                text,
            });
        }
        if conversation_id.is_empty() || conversation_id.len() > 128 || turns.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid synthetic queue entry",
            ));
        }
        queued.push(P7DevCompletedConversation {
            conversation_id,
            source_generation,
            contract_version,
            turns,
        });
    }
    if cursor.position() != bytes.len() as u64 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "trailing data in synthetic completion queue",
        ));
    }
    Ok(queued)
}

fn write_completion_queue(path: &Path, queued: &[P7DevCompletedConversation]) -> io::Result<()> {
    let mut bytes = Vec::new();
    bytes.extend_from_slice(b"SEREAQC2");
    write_u64(&mut bytes, queued.len() as u64);
    for conversation in queued {
        write_string(&mut bytes, &conversation.conversation_id)?;
        write_u64(&mut bytes, conversation.source_generation);
        write_u32(&mut bytes, conversation.contract_version);
        write_u64(&mut bytes, conversation.turns.len() as u64);
        for turn in &conversation.turns {
            write_string(&mut bytes, &turn.turn_id)?;
            bytes.push(match turn.role {
                serea_storage::P7DevTurnRole::User => 0,
                serea_storage::P7DevTurnRole::Assistant => 1,
            });
            bytes.push(match turn.class {
                P7DevTurnClass::Public => 0,
                P7DevTurnClass::Personal => 1,
            });
            write_string(&mut bytes, &turn.text)?;
        }
    }

    if bytes.len() > MAX_QUEUE_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "synthetic completion queue exceeds size limit",
        ));
    }
    let mut temporary_path = path.as_os_str().to_os_string();
    temporary_path.push(".tmp");
    let temporary_path = PathBuf::from(temporary_path);
    let mut file = fs::File::create(&temporary_path)?;
    file.write_all(&bytes)?;
    file.sync_all()?;
    fs::rename(temporary_path, path)?;
    #[cfg(unix)]
    if let Some(parent) = path.parent() {
        File::open(parent)?.sync_all()?;
    }
    Ok(())
}

fn write_u32(bytes: &mut Vec<u8>, value: u32) {
    bytes.extend_from_slice(&value.to_le_bytes());
}

fn read_u32(cursor: &mut Cursor<&[u8]>) -> io::Result<u32> {
    let mut bytes = [0; 4];
    cursor.read_exact(&mut bytes)?;
    Ok(u32::from_le_bytes(bytes))
}

fn write_u64(bytes: &mut Vec<u8>, value: u64) {
    bytes.extend_from_slice(&value.to_le_bytes());
}

fn read_u64(cursor: &mut Cursor<&[u8]>) -> io::Result<u64> {
    let mut bytes = [0; 8];
    cursor.read_exact(&mut bytes)?;
    Ok(u64::from_le_bytes(bytes))
}

fn read_byte(cursor: &mut Cursor<&[u8]>) -> io::Result<u8> {
    let mut byte = [0];
    cursor.read_exact(&mut byte)?;
    Ok(byte[0])
}

fn write_string(bytes: &mut Vec<u8>, value: &str) -> io::Result<()> {
    write_u64(
        bytes,
        u64::try_from(value.len())
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "string too large"))?,
    );
    bytes.extend_from_slice(value.as_bytes());
    Ok(())
}

fn read_string(cursor: &mut Cursor<&[u8]>) -> io::Result<String> {
    let length = usize::try_from(read_u64(cursor)?)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "string length overflow"))?;
    let position = usize::try_from(cursor.position()).unwrap_or(usize::MAX);
    let remaining = cursor.get_ref().len().saturating_sub(position);
    if length > remaining {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "synthetic completion queue string exceeds remaining data",
        ));
    }
    let mut bytes = vec![0; length];
    cursor.read_exact(&mut bytes)?;
    String::from_utf8(bytes).map_err(|error| io::Error::new(io::ErrorKind::InvalidData, error))
}

fn is_canonical_synthetic_identifier(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 128
        && value
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
}

/// Content-free operation identifier used by the synthetic deletion journal.
pub fn stable_synthetic_deletion_operation_id(
    conversation_id: &str,
    source_generation: u64,
    tombstone_generation: u64,
) -> Option<String> {
    if !is_canonical_synthetic_identifier(conversation_id)
        || source_generation > i64::MAX as u64
        || tombstone_generation > i64::MAX as u64
        || tombstone_generation <= source_generation
    {
        return None;
    }
    let mut digest = Sha256::new();
    digest.update(b"serea.core.p7.dev.deletion-receipt.v1\0");
    digest.update((conversation_id.len() as u64).to_be_bytes());
    digest.update(conversation_id.as_bytes());
    digest.update(source_generation.to_be_bytes());
    digest.update(tombstone_generation.to_be_bytes());
    let encoded = digest
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>();
    Some(format!("core-p7-dev-delete-{encoded}"))
}

fn stable_extraction_request_id(
    conversation: &P7DevCompletedConversation,
) -> Result<String, P7DevExtractionError> {
    stable_extraction_receipt(conversation).map(|receipt| receipt.operation_id().to_owned())
}

fn stable_extraction_receipt(
    conversation: &P7DevCompletedConversation,
) -> Result<MemoryOperationReceipt, P7DevExtractionError> {
    const OWNER: &str = "own_00000000000000000000000000000071";
    if conversation.source_generation == 0
        || conversation.source_generation > i64::MAX as u64
        || conversation.contract_version == 0
    {
        return Err(P7DevExtractionError::InvalidRequestId);
    }
    if conversation.turns.is_empty() {
        return Err(P7DevExtractionError::NoEligibleTurns);
    }
    if !conversation.turns.len().is_multiple_of(2)
        || !conversation.turns.as_chunks::<2>().0.iter().all(|pair| {
            pair[0].role == serea_storage::P7DevTurnRole::User
                && pair[1].role == serea_storage::P7DevTurnRole::Assistant
        })
    {
        return Err(P7DevExtractionError::ConversationNotComplete);
    }

    let mut sources = Vec::with_capacity(conversation.turns.len() / 2);
    for pair in conversation.turns.as_chunks::<2>().0 {
        let classification = match pair[0].class {
            P7DevTurnClass::Public => DataClass::Public,
            P7DevTurnClass::Personal => DataClass::Personal,
        };
        sources.push(
            MemorySourceMetadata::new(
                OWNER,
                &conversation.conversation_id,
                &pair[0].turn_id,
                classification,
                MemorySourceOrigin::UserAuthored,
            )
            .map_err(|_| P7DevExtractionError::InvalidSourceLineage)?,
        );
    }

    let mut receipt = Sha256::new();
    receipt.update(b"serea.core.p7.dev.extraction-receipt.v1\0");
    let mut identities = Sha256::new();
    identities.update(b"serea.core.p7.dev.operation-identities.v1\0");
    identities.update(((conversation.turns.len() / 2) as u64).to_be_bytes());
    let mut lineage_digest: Option<[u8; 32]> = None;
    for pair in conversation.turns.as_chunks::<2>().0 {
        let preflight = preflight_memory_operation(
            OWNER,
            &conversation.conversation_id,
            &pair[0].turn_id,
            &pair[1].turn_id,
            conversation.source_generation,
            conversation.contract_version,
            &sources,
        )
        .map_err(|error| match error {
            MemoryPreflightError::Identity(_) => P7DevExtractionError::InvalidRequestId,
            MemoryPreflightError::Source(_) => P7DevExtractionError::InvalidSourceLineage,
        })?;
        receipt.update(preflight.identity().as_bytes());
        receipt.update(preflight.lineage_identity().as_bytes());
        identities.update(preflight.identity().as_bytes());
        match lineage_digest {
            Some(previous) if previous != *preflight.lineage_identity().as_bytes() => {
                return Err(P7DevExtractionError::InvalidSourceLineage);
            }
            None => lineage_digest = Some(*preflight.lineage_identity().as_bytes()),
            _ => {}
        }
    }
    let encoded = receipt
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>();
    let identity_digest = identities.finalize().into();
    let lineage_digest = lineage_digest.ok_or(P7DevExtractionError::NoEligibleTurns)?;
    MemoryOperationReceipt::new(
        format!("core-p7-dev-{encoded}"),
        identity_digest,
        lineage_digest,
        conversation.source_generation,
        1,
        conversation.contract_version,
    )
    .map_err(|_| P7DevExtractionError::InvalidRequestId)
}
