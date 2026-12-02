//! Synthetic Core-to-P7 Memory adapter for isolated development fixtures.
//!
//! This adapter deliberately consumes the existing storage-owned
//! `P7DevCompletedConversation` contract. Core has no shared Chat/Conversation
//! DTO yet, so this module does not introduce one. It is not a production
//! adapter and must only receive synthetic fixture values.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Cursor, Read, Write};
use std::path::{Path, PathBuf};

use serea_protocol::{Clock, EpochMillis};
use serea_storage::p7_gate_c::LedgerError;
use serea_storage::{
    MemoryRetrievalPage, P7DevCompletedConversation, P7DevConnection, P7DevExtractionError,
    P7DevForgetStatus, P7DevTurnClass,
};
use sha2::{Digest, Sha256};

const MAX_QUEUE_ENTRIES: usize = 64;
const MAX_QUEUE_BYTES: usize = 256 * 1024;
const MAX_FIXTURE_TEXT_BYTES: usize = 16 * 1024;
const MAX_FIXTURE_TURNS: usize = 32;

fn fixture_source_message_id(lineage: &str) -> Option<&str> {
    let first_citation = lineage
        .strip_prefix("p7-conversation-v1|")?
        .split('|')
        .nth(1)?;
    let (length, attributed_source) = first_citation.split_once(':')?;
    let (source_id, attribution) = attributed_source.split_once(':')?;
    if length.parse::<usize>().ok()? != source_id.len()
        || source_id.is_empty()
        || source_id.len() > 64
        || !source_id
            .bytes()
            .all(|byte| byte.is_ascii_hexdigit() || byte == b'-')
        || !matches!(
            attribution,
            "PUBLIC:USER_AUTHORED" | "PERSONAL:USER_AUTHORED"
        )
    {
        return None;
    }
    Some(source_id)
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
        let extraction_request_id = stable_extraction_request_id(conversation);
        let extraction = match lock_completion_queue(&self.queue_path) {
            Err(_) => Err(P7DevExtractionError::StorageFailed),
            Ok(_lock) if !matches!(self.connection.pending_conversation_deletion(), Ok(false)) => {
                Err(P7DevExtractionError::StorageFailed)
            }
            Ok(_lock) => match self
                .connection
                .conversation_deleted(&conversation.conversation_id)
            {
                Ok(false) => self.connection.extract_and_save_completed(
                    conversation,
                    &extraction_request_id,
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
        let extraction_request_id = stable_extraction_request_id(conversation);
        let extraction = match self
            .connection
            .conversation_deleted(&conversation.conversation_id)
        {
            Ok(false) => self.connection.extract_and_save_completed(
                conversation,
                &extraction_request_id,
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
            "Synthetic fixture preference: remember Kyoto as the test destination.",
            "Synthetic fixture acknowledged Kyoto.",
            P7DevTurnClass::Personal,
        )
    }

    /// Development-only extraction from an exact allowlist of synthetic user turns.
    /// It is not a production API and cannot accept arbitrary conversation text.
    pub fn queue_android_synthetic_text_fixture(
        &self,
        conversation_id: String,
        user_message_id: String,
        assistant_message_id: String,
        user_text: String,
        memory_class: String,
        user_source_origin: String,
    ) -> io::Result<String> {
        if !matches!(
            user_text.as_str(),
            "Synthetic preference: Kyoto" | "Synthetic preference: Lisbon"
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
            &user_text,
            "Synthetic fixture acknowledged.",
            if memory_class == "PUBLIC" {
                P7DevTurnClass::Public
            } else {
                P7DevTurnClass::Personal
            },
        )
    }

    fn queue_android_fixture_parts(
        &self,
        conversation_id: String,
        user_message_id: String,
        assistant_message_id: String,
        user_text: &str,
        assistant_text: &str,
        class: P7DevTurnClass,
    ) -> io::Result<String> {
        if !conversation_id.starts_with("synthetic-chat-")
            || conversation_id.len() > 96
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
            request_id.is_none_or(|id| stable_extraction_request_id(conversation) == id)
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
        let request_id = stable_extraction_request_id(conversation);
        let mut queued = read_completion_queue(&self.queue_path)?;
        if !queued
            .iter()
            .any(|item| stable_extraction_request_id(item) == request_id)
        {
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
            if result
                .extraction
                .as_ref()
                .is_err_and(is_transient_extraction_error)
            {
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
        _clock: &dyn Clock,
    ) -> io::Result<()> {
        if conversation_id.is_empty() || conversation_id.len() > 128 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid synthetic conversation identity",
            ));
        }
        let _lock = lock_completion_queue(&self.queue_path)?;
        self.connection
            .begin_conversation_deletion(conversation_id)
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
            .complete_conversation_deletion(conversation_id)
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
    if &magic != b"SEREAQC1" {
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
    bytes.extend_from_slice(b"SEREAQC1");
    write_u64(&mut bytes, queued.len() as u64);
    for conversation in queued {
        write_string(&mut bytes, &conversation.conversation_id)?;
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

fn stable_extraction_request_id(conversation: &P7DevCompletedConversation) -> String {
    let mut digest = Sha256::new();
    digest.update(b"serea-core-p7-dev-extraction-request-v1");
    hash_field(&mut digest, conversation.conversation_id.as_bytes());
    for turn in &conversation.turns {
        hash_field(&mut digest, turn.turn_id.as_bytes());
        hash_field(&mut digest, turn.text.as_bytes());
        hash_field(
            &mut digest,
            match turn.role {
                serea_storage::P7DevTurnRole::User => b"user",
                serea_storage::P7DevTurnRole::Assistant => b"assistant",
            },
        );
        hash_field(
            &mut digest,
            match turn.class {
                P7DevTurnClass::Public => b"public",
                P7DevTurnClass::Personal => b"personal",
            },
        );
    }
    let encoded = digest
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>();
    format!("core-p7-dev-{encoded}")
}

fn hash_field(digest: &mut Sha256, value: &[u8]) {
    digest.update((value.len() as u64).to_le_bytes());
    digest.update(value);
}
