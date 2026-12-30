//! Experimental, synthetic-only Android Core bootstrap. Not a product API.
use serea_core::Core;
use serea_event_bus::EventBus;
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
use serea_protocol::DataClass;
use serea_protocol::{
    Clock, EpochMillis, ProtocolError, TimestampMs, UlidSource, UlidValue, ValueField,
    ValueRejection,
};
use std::{
    collections::HashMap,
    fs::{File, OpenOptions},
    path::Path,
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicBool, Ordering},
    },
    time::{SystemTime, UNIX_EPOCH},
};

uniffi::setup_scaffolding!();

#[cfg(feature = "s1b-diagnostic")]
mod diagnostic_gate;

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
mod synthetic_memory_runtime;

#[cfg(feature = "task-proposal-dev")]
mod task_proposal_bridge;
#[cfg(feature = "task-proposal-dev")]
pub use task_proposal_bridge::*;

#[cfg(feature = "s1b-diagnostic")]
#[uniffi::export]
pub fn diagnostic_arm() -> Result<(), BridgeError> {
    diagnostic_gate::arm()
}

#[cfg(feature = "s1b-diagnostic")]
#[uniffi::export]
pub fn diagnostic_wait_entered() -> Result<(), BridgeError> {
    diagnostic_gate::wait_entered()
}

#[cfg(feature = "s1b-diagnostic")]
#[uniffi::export]
pub fn diagnostic_release() -> Result<(), BridgeError> {
    diagnostic_gate::release()
}

#[cfg(feature = "s1b-diagnostic")]
#[uniffi::export]
pub fn diagnostic_arm_before_publish() -> Result<(), BridgeError> {
    diagnostic_gate::arm_before_publish()
}

#[cfg(feature = "s1b-diagnostic")]
#[uniffi::export]
pub fn diagnostic_wait_before_publish_entered() -> Result<(), BridgeError> {
    diagnostic_gate::wait_before_publish_entered()
}

#[cfg(feature = "s1b-diagnostic")]
#[uniffi::export]
pub fn diagnostic_release_before_publish() -> Result<(), BridgeError> {
    diagnostic_gate::release_before_publish()
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum BridgeError {
    AlreadyInitialized,
    InvalidHandle,
    StorageUnavailable,
    InvalidSyntheticInput,
    SyntheticConversationDeleted,
    MemoryStaleGeneration,
    RecoveryFailed,
    Cancelled,
    InvalidInitializationOperation,
    Internal,
}
impl std::fmt::Display for BridgeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{:?}", self)
    }
}
impl std::error::Error for BridgeError {}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
const SYNTHETIC_RUNTIME_OWNER: &str = "own_0123456789abcdef0123456789abcdef";

/// Classification accepted by the feature-gated synthetic runtime identity preflight.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[derive(Clone, Copy, Debug, Eq, PartialEq, uniffi::Enum)]
pub enum MemoryRuntimeSourceClassification {
    Public,
    Personal,
}

/// Content-free Core identity metadata; it is not proof of Room source authenticity.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[derive(Clone, Eq, PartialEq, uniffi::Record)]
pub struct MemoryRuntimeOperationIdentity {
    pub operation_id: String,
    pub owner_binding: String,
    pub identity_digest: String,
    pub lineage_digest: String,
    pub source_generation: u64,
    pub contract_version: u32,
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
impl std::fmt::Debug for MemoryRuntimeOperationIdentity {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("MemoryRuntimeOperationIdentity")
            .field("operation_id", &"REDACTED")
            .field("owner_binding", &"REDACTED")
            .field("identity_digest", &"REDACTED")
            .field("lineage_digest", &"REDACTED")
            .field("source_generation", &self.source_generation)
            .field("contract_version", &self.contract_version)
            .finish()
    }
}

/// Pure Core preflight used only by the synthetic integration variant. The host must first
/// authenticate the Owner and verify the source records against durable encrypted Chat rows.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_runtime_identity(
    conversation: String,
    user_message: String,
    assistant_message: String,
    source_generation: u64,
    contract_version: u32,
    classification: MemoryRuntimeSourceClassification,
) -> Result<MemoryRuntimeOperationIdentity, BridgeError> {
    use serea_core::memory_contract::{
        MemorySourceMetadata, MemorySourceOrigin, preflight_memory_operation,
    };

    if source_generation == 0 || contract_version == 0 {
        return Err(BridgeError::InvalidSyntheticInput);
    }
    let class = match classification {
        MemoryRuntimeSourceClassification::Public => DataClass::Public,
        MemoryRuntimeSourceClassification::Personal => DataClass::Personal,
    };
    let owner = SYNTHETIC_RUNTIME_OWNER;
    let source = MemorySourceMetadata::new(
        owner,
        &conversation,
        &user_message,
        class,
        MemorySourceOrigin::UserAuthored,
    )
    .map_err(|_| BridgeError::InvalidSyntheticInput)?;
    let preflight = preflight_memory_operation(
        owner,
        &conversation,
        &user_message,
        &assistant_message,
        source_generation,
        contract_version,
        &[source],
    )
    .map_err(|_| BridgeError::InvalidSyntheticInput)?;
    let identity_digest = hex_digest(preflight.identity().as_bytes());
    Ok(MemoryRuntimeOperationIdentity {
        operation_id: format!("memory-op-{identity_digest}"),
        owner_binding: hex_digest(&preflight.owner_binding_digest()),
        identity_digest,
        lineage_digest: hex_digest(preflight.lineage_identity().as_bytes()),
        source_generation,
        contract_version,
    })
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
fn hex_digest(bytes: &[u8; 32]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut encoded = String::with_capacity(64);
    for byte in bytes {
        encoded.push(HEX[(byte >> 4) as usize] as char);
        encoded.push(HEX[(byte & 0x0f) as usize] as char);
    }
    encoded
}

struct WallClock;
impl Clock for WallClock {
    fn now_ms(&self) -> Result<EpochMillis, ProtocolError> {
        let invalid = || ProtocolError::MalformedValue {
            field: ValueField::Timestamp,
            reason: ValueRejection::OutOfRange,
        };
        // The isolated Android process boundary supplies time through Core's Clock port.
        #[allow(clippy::disallowed_methods)]
        let now = SystemTime::now();
        let ms = now
            .duration_since(UNIX_EPOCH)
            .map_err(|_| invalid())?
            .as_millis();
        EpochMillis::new(i64::try_from(ms).map_err(|_| invalid())?)
    }
}
struct Ids {
    time: TimestampMs,
    entropy: [u8; 10],
}
impl UlidSource for Ids {
    fn next_ulid(&mut self) -> UlidValue {
        let value = UlidValue::new(self.time, self.entropy);
        let mut carry = true;
        for byte in self.entropy.iter_mut().rev() {
            if !carry {
                break;
            }
            let (n, c) = byte.overflowing_add(1);
            *byte = n;
            carry = c;
        }
        assert!(!carry, "identifier source exhausted");
        self.time = self.time.checked_next().unwrap_or(self.time);
        value
    }
}
struct State {
    next: u64,
    current: Option<(u64, Core, File, String)>,
}
static STATE: Mutex<State> = Mutex::new(State {
    next: 1,
    current: None,
});

static NEXT_INITIALIZATION_ID: Mutex<u64> = Mutex::new(1);
static INITIALIZATION_OPERATIONS: OnceLock<Mutex<HashMap<u64, Arc<AtomicBool>>>> = OnceLock::new();

fn initialization_operations() -> &'static Mutex<HashMap<u64, Arc<AtomicBool>>> {
    INITIALIZATION_OPERATIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn check_initialization_cancelled(token: Option<&AtomicBool>) -> Result<(), BridgeError> {
    if token.is_some_and(|token| token.load(Ordering::Acquire)) {
        Err(BridgeError::Cancelled)
    } else {
        Ok(())
    }
}

struct InitializationRegistration(u64);

impl Drop for InitializationRegistration {
    fn drop(&mut self) {
        if let Ok(mut operations) = initialization_operations().lock() {
            operations.remove(&self.0);
        }
    }
}

/// Reserves an operation-scoped token before an Android worker starts synchronous native work.
#[uniffi::export]
pub fn begin_initialization() -> Result<u64, BridgeError> {
    let operation_id = {
        let mut next = NEXT_INITIALIZATION_ID
            .lock()
            .map_err(|_| BridgeError::Internal)?;
        let operation_id = *next;
        *next = next.checked_add(1).ok_or(BridgeError::Internal)?;
        operation_id
    };
    let mut operations = initialization_operations()
        .lock()
        .map_err(|_| BridgeError::Internal)?;
    if operations.contains_key(&operation_id) {
        return Err(BridgeError::Internal);
    }
    operations.insert(operation_id, Arc::new(AtomicBool::new(false)));
    Ok(operation_id)
}

/// Requests cooperative cancellation. `true` means the request was newly accepted, not that
/// already-running SQLite/Core work was preempted; callers must await native completion and cleanup.
#[uniffi::export]
pub fn cancel_initialization(operation_id: u64) -> Result<bool, BridgeError> {
    let mut operations = initialization_operations()
        .lock()
        .map_err(|_| BridgeError::Internal)?;
    let Some(token) = operations.remove(&operation_id) else {
        return Ok(false);
    };
    Ok(!token.swap(true, Ordering::AcqRel))
}

/// Non-UniFFI entry point retained for Rust-owned tests and synchronous internal use.
pub fn initialize(path: String) -> Result<u64, BridgeError> {
    initialize_inner(path, None)
}

/// Initializes the synthetic Core with a registered cooperative-cancellation token.
#[uniffi::export]
pub fn initialize_cancellable(path: String, operation_id: u64) -> Result<u64, BridgeError> {
    let token = initialization_operations()
        .lock()
        .map_err(|_| BridgeError::Internal)?
        .get(&operation_id)
        .cloned()
        // A missing token is the expected result when cancellation wins before FFI entry.
        .ok_or(BridgeError::Cancelled)?;
    let _registration = InitializationRegistration(operation_id);
    initialize_inner(path, Some((operation_id, token)))
}

fn initialize_inner(
    path: String,
    operation: Option<(u64, Arc<AtomicBool>)>,
) -> Result<u64, BridgeError> {
    let token = operation.as_ref().map(|(_, token)| token.as_ref());
    check_initialization_cancelled(token)?;
    let mut state = STATE.lock().map_err(|_| BridgeError::Internal)?;
    if state.current.is_some() {
        return Err(BridgeError::AlreadyInitialized);
    }
    check_initialization_cancelled(token)?;

    // Reserve the sidecar namespace so no bridge may open a lock as a DB.
    const LOCK_SUFFIX: &str = ".serea-owner-lock";
    let reserved = |name: &str| {
        [LOCK_SUFFIX, "-wal", "-shm", "-journal"]
            .iter()
            .any(|suffix| name.ends_with(suffix))
    };
    if reserved(&path) {
        return Err(BridgeError::StorageUnavailable);
    }
    // SQLite must be free to manage its own locks. Use a persistent sidecar
    // next to the canonical database path; never remove it on close or failure.
    // The DB directory must be private to cooperating callers: unlinking or
    // replacing either file while owned would defeat path-based coordination.
    let db = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .open(&path)
        .map_err(|_| BridgeError::StorageUnavailable)?;
    check_initialization_cancelled(token)?;
    let metadata = db.metadata().map_err(|_| BridgeError::StorageUnavailable)?;
    if !metadata.is_file() {
        return Err(BridgeError::StorageUnavailable);
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if metadata.nlink() != 1 {
            return Err(BridgeError::StorageUnavailable);
        }
    }
    let canonical = std::fs::canonicalize(&path).map_err(|_| BridgeError::StorageUnavailable)?;
    if reserved(&canonical.as_os_str().to_string_lossy()) {
        return Err(BridgeError::StorageUnavailable);
    }
    check_initialization_cancelled(token)?;
    let mut lock_path = canonical.into_os_string();
    lock_path.push(LOCK_SUFFIX);
    let ownership = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .open(lock_path)
        .map_err(|_| BridgeError::StorageUnavailable)?;
    ownership
        .try_lock()
        .map_err(|_| BridgeError::StorageUnavailable)?;
    check_initialization_cancelled(token)?;

    let now = WallClock.now_ms().map_err(|_| BridgeError::Internal)?;
    let time = TimestampMs::new(u64::try_from(now.get()).map_err(|_| BridgeError::Internal)?)
        .map_err(|_| BridgeError::Internal)?;
    let mut entropy = [0; 10];
    getrandom::fill(&mut entropy).map_err(|_| BridgeError::Internal)?;
    let mut core = Core::open(
        Path::new(&path),
        &WallClock,
        EventBus::new(Ids { time, entropy }),
    )
    .map_err(|_| BridgeError::StorageUnavailable)?;
    check_initialization_cancelled(token)?;

    // Diagnostic builds pause at a safe native stage boundary: the Core is open, but recovery has
    // not started. Cancellation here prevents recovery and handle publication. Once entered,
    // Core::recover is synchronous and cannot be preempted by this bridge; its result is checked
    // immediately after it returns.
    #[cfg(feature = "s1b-diagnostic")]
    diagnostic_gate::checkpoint()?;
    check_initialization_cancelled(token)?;
    core.recover(now, "android-synthetic")
        .map_err(|_| BridgeError::RecoveryFailed)?;
    check_initialization_cancelled(token)?;
    // Test-only gate after recovery and its final cancellation check, but before the fenced handle
    // publication. It makes the cancellation/publication race deterministic without interrupting
    // Core::recover or altering the production path.
    #[cfg(feature = "s1b-diagnostic")]
    diagnostic_gate::checkpoint_before_publish()?;

    let handle = state.next;
    let next_handle = handle.checked_add(1).ok_or(BridgeError::Internal)?;
    if let Some((operation_id, token)) = operation {
        let mut operations = initialization_operations()
            .lock()
            .map_err(|_| BridgeError::Internal)?;
        let registered = operations
            .get(&operation_id)
            .ok_or(BridgeError::Cancelled)?;
        if !Arc::ptr_eq(registered, &token) {
            return Err(BridgeError::InvalidInitializationOperation);
        }
        check_initialization_cancelled(Some(token.as_ref()))?;
        // Keep the cancellation registry lock through publication: cancel either wins before
        // publication or observes that the operation already completed; no stale publish race.
        state.next = next_handle;
        state.current = Some((handle, core, ownership, path));
        operations.remove(&operation_id);
    } else {
        state.next = next_handle;
        state.current = Some((handle, core, ownership, path));
    }
    Ok(handle)
}
#[uniffi::export]
pub fn get_status(handle: u64) -> Result<bool, BridgeError> {
    let state = STATE.lock().map_err(|_| BridgeError::Internal)?;
    if state
        .current
        .as_ref()
        .is_some_and(|(h, _, _, _)| *h == handle)
    {
        #[cfg(feature = "s1b-diagnostic")]
        diagnostic_gate::checkpoint()?;
        Ok(true)
    } else {
        Err(BridgeError::InvalidHandle)
    }
}
#[uniffi::export]
pub fn schema_version(handle: u64) -> Result<u32, BridgeError> {
    let state = STATE.lock().map_err(|_| BridgeError::Internal)?;
    let (_, core, _, _) = state
        .current
        .as_ref()
        .filter(|(h, _, _, _)| *h == handle)
        .ok_or(BridgeError::InvalidHandle)?;
    core.schema_version()
        .map_err(|_| BridgeError::StorageUnavailable)
}
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SyntheticMemoryContextRecord {
    pub memory_id: String,
    pub body: String,
    pub source_conversation_id: String,
    pub source_message_ids: Vec<String>,
    pub owner_id: String,
    pub operation_id: String,
    pub source_generation: u64,
    pub contract_version: u32,
    pub identity_digest: String,
    pub lineage_digest: String,
    pub classification: String,
    pub source_origin: String,
    pub expires_at_ms: i64,
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
fn with_development_memory_adapter<T>(
    handle: u64,
    operation: impl FnOnce(&serea_core::dev_memory::DevMemoryAdapter) -> Result<T, BridgeError>,
) -> Result<T, BridgeError> {
    // Validate the caller's exact Core generation and keep it alive through the operation.
    let state = STATE.lock().map_err(|_| BridgeError::Internal)?;
    let (_, _, _, path) = state
        .current
        .as_ref()
        .filter(|(current, _, _, _)| *current == handle)
        .ok_or(BridgeError::InvalidHandle)?;
    let database = format!("{path}.synthetic-memory-fixture.sqlite");
    let adapter = serea_core::dev_memory::DevMemoryAdapter::open_or_recover(
        &database,
        format!("{database}.forget-ledger"),
        format!("{database}.checkpoint"),
    )
    .map_err(|_| BridgeError::StorageUnavailable)?;
    operation(&adapter)
}

/// Enqueue a fixed synthetic Memory fixture for a committed Android Chat identity.
/// Only identifiers cross this bridge; Chat text and response bodies are never accepted.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_queue_completed_chat(
    handle: u64,
    conversation_id: String,
    user_message_id: String,
    assistant_message_id: String,
) -> Result<String, BridgeError> {
    with_development_memory_adapter(handle, |adapter| {
        adapter
            .queue_android_synthetic_fixture(conversation_id, user_message_id, assistant_message_id)
            .map_err(|error| match error.kind() {
                std::io::ErrorKind::InvalidInput => BridgeError::InvalidSyntheticInput,
                std::io::ErrorKind::PermissionDenied => BridgeError::SyntheticConversationDeleted,
                _ => BridgeError::StorageUnavailable,
            })
    })
}

/// Test-only content-derived extraction. Only allowlisted synthetic user turns are accepted.
// Keep the explicit fields at this UniFFI boundary to preserve Kotlin-side identity attestation.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[allow(clippy::too_many_arguments)]
#[uniffi::export]
pub fn synthetic_memory_queue_completed_chat_text(
    handle: u64,
    conversation_id: String,
    user_message_id: String,
    assistant_message_id: String,
    source_generation: u64,
    contract_version: u32,
    user_text: String,
    memory_class: String,
    user_source_origin: String,
) -> Result<String, BridgeError> {
    with_development_memory_adapter(handle, |adapter| {
        adapter
            .queue_android_synthetic_text_fixture(
                conversation_id,
                user_message_id,
                assistant_message_id,
                source_generation,
                contract_version,
                user_text,
                memory_class,
                user_source_origin,
            )
            .map_err(|error| match error.kind() {
                std::io::ErrorKind::InvalidInput => BridgeError::InvalidSyntheticInput,
                std::io::ErrorKind::PermissionDenied => BridgeError::SyntheticConversationDeleted,
                _ => BridgeError::StorageUnavailable,
            })
    })
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_process_and_find_fixture(
    handle: u64,
    request_id: String,
) -> Result<String, BridgeError> {
    with_development_memory_adapter(handle, |adapter| {
        Ok(adapter
            .process_android_synthetic_fixture_for(&request_id, &WallClock)
            .map_err(|_| BridgeError::StorageUnavailable)?
            .map(|(request_id, memory_id, body)| format!("{request_id}|{memory_id}|{body}"))
            .unwrap_or_default())
    })
}

/// Search only allowlisted synthetic notes; never returns arbitrary Memory content.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_search_text_fixture(
    handle: u64,
    query: String,
    memory_class: String,
) -> Result<String, BridgeError> {
    if !matches!(query.as_str(), "Kyoto" | "Lisbon")
        || !matches!(memory_class.as_str(), "PUBLIC" | "PERSONAL")
    {
        return Err(BridgeError::InvalidSyntheticInput);
    }
    with_development_memory_adapter(handle, |adapter| {
        adapter
            .search_android_synthetic_text_fixture(&query, &memory_class, &WallClock)
            .map_err(|_| BridgeError::StorageUnavailable)
    })
}

/// Return an allowlisted synthetic memory together with its durable source receipt.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_search_context_fixture(
    handle: u64,
    query: String,
    memory_class: String,
) -> Result<Option<SyntheticMemoryContextRecord>, BridgeError> {
    if !matches!(query.as_str(), "Kyoto" | "Lisbon")
        || !matches!(memory_class.as_str(), "PUBLIC" | "PERSONAL")
    {
        return Err(BridgeError::InvalidSyntheticInput);
    }
    with_development_memory_adapter(handle, |adapter| {
        let Some(record) = adapter
            .search_android_synthetic_context_fixture(&query, &memory_class, &WallClock)
            .map_err(|_| BridgeError::StorageUnavailable)?
        else {
            return Ok(None);
        };
        Ok(Some(SyntheticMemoryContextRecord {
            memory_id: record.memory_id,
            body: record.body,
            source_conversation_id: record.source_conversation_id,
            source_message_ids: record.source_message_ids,
            owner_id: record.owner_id,
            operation_id: record.operation_id,
            source_generation: record.source_generation,
            contract_version: record.contract_version,
            identity_digest: record
                .identity_digest
                .iter()
                .map(|byte| format!("{byte:02x}"))
                .collect(),
            lineage_digest: record
                .lineage_digest
                .iter()
                .map(|byte| format!("{byte:02x}"))
                .collect(),
            classification: record.classification,
            source_origin: record.source_origin,
            expires_at_ms: record.expires_at_ms,
        }))
    })
}

/// Revalidate a previously retrieved fixture against durable Forget/deletion state before Chat dispatch.
// Keep each attested provenance field explicit at this UniFFI dispatch fence.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[allow(clippy::too_many_arguments)]
#[uniffi::export]
pub fn synthetic_memory_context_is_current(
    handle: u64,
    operation_id: String,
    memory_id: String,
    conversation_id: String,
    source_generation: u64,
    contract_version: u32,
    identity_digest: String,
    lineage_digest: String,
) -> Result<bool, BridgeError> {
    fn digest(value: &str) -> Option<[u8; 32]> {
        if value.len() != 64
            || !value
                .bytes()
                .all(|byte| byte.is_ascii_hexdigit() && !byte.is_ascii_uppercase())
        {
            return None;
        }
        let mut result = [0; 32];
        for (index, pair) in value.as_bytes().as_chunks::<2>().0.iter().enumerate() {
            result[index] = u8::from_str_radix(std::str::from_utf8(pair).ok()?, 16).ok()?;
        }
        Some(result)
    }
    let identity_digest = digest(&identity_digest).ok_or(BridgeError::InvalidSyntheticInput)?;
    let lineage_digest = digest(&lineage_digest).ok_or(BridgeError::InvalidSyntheticInput)?;
    with_development_memory_adapter(handle, |adapter| {
        adapter
            .android_synthetic_context_is_current(
                &operation_id,
                &memory_id,
                &conversation_id,
                source_generation,
                contract_version,
                &identity_digest,
                &lineage_digest,
                &WallClock,
            )
            .map_err(|_| BridgeError::StorageUnavailable)
    })
}

/// Complete a synthetic-only conversation deletion. This does not persist Android's intent.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_delete_conversation(
    handle: u64,
    conversation_id: String,
    source_generation: u64,
    tombstone_generation: u64,
    operation_id: String,
) -> Result<(), BridgeError> {
    if !conversation_id.starts_with("synthetic-chat-")
        || conversation_id.len() > 96
        || !conversation_id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-')
    {
        return Err(BridgeError::InvalidSyntheticInput);
    }
    with_development_memory_adapter(handle, |adapter| {
        adapter
            .delete_synthetic_conversation(
                &conversation_id,
                source_generation,
                tombstone_generation,
                &operation_id,
                &WallClock,
            )
            .map_err(|error| match error.kind() {
                std::io::ErrorKind::InvalidInput => BridgeError::InvalidSyntheticInput,
                std::io::ErrorKind::PermissionDenied => BridgeError::SyntheticConversationDeleted,
                _ => BridgeError::StorageUnavailable,
            })
    })
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
const SYNTHETIC_MEMORY_API_SEED_TOKEN: &str = "gate-c-memory-api-seed-v1";
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
const SYNTHETIC_MEMORY_API_LIST_TOKEN: &str = "gate-c-memory-api-list-v1";
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
const SYNTHETIC_MEMORY_API_SEARCH_TOKEN: &str = "gate-c-memory-api-search-v1";
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
const SYNTHETIC_MEMORY_API_DELETE_TOKEN: &str = "gate-c-memory-api-delete-v1";
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
const SYNTHETIC_MEMORY_API_SOURCE_DELETE_TOKEN: &str = "gate-c-memory-api-source-delete-v1";
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
const SYNTHETIC_MEMORY_API_FORGET_TOKEN: &str = "gate-c-memory-api-forget-v1";

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SyntheticMemoryApiRecord {
    pub memory_id: String,
    pub summary: String,
    pub kind: String,
    pub classification: String,
    pub created_at_ms: Option<u64>,
    pub expires_at_ms: Option<u64>,
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SyntheticMemoryApiSnapshot {
    pub generation: u64,
    pub records: Vec<SyntheticMemoryApiRecord>,
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SyntheticMemoryApiMutationKind {
    Applied,
    Stale,
    Unauthorized,
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SyntheticMemoryApiMutation {
    pub kind: SyntheticMemoryApiMutationKind,
    pub generation: Option<u64>,
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
fn synthetic_memory_api_mutation(
    result: Result<u64, serea_core::memory_contract::MemoryApiError>,
) -> Result<SyntheticMemoryApiMutation, BridgeError> {
    use serea_core::memory_contract::MemoryApiError;
    match result {
        Ok(generation) => Ok(SyntheticMemoryApiMutation {
            kind: SyntheticMemoryApiMutationKind::Applied,
            generation: Some(generation),
        }),
        Err(MemoryApiError::StaleGeneration) => Ok(SyntheticMemoryApiMutation {
            kind: SyntheticMemoryApiMutationKind::Stale,
            generation: None,
        }),
        Err(MemoryApiError::Unauthorized) => Ok(SyntheticMemoryApiMutation {
            kind: SyntheticMemoryApiMutationKind::Unauthorized,
            generation: None,
        }),
        Err(MemoryApiError::Storage) => Err(BridgeError::StorageUnavailable),
        Err(MemoryApiError::InvalidRequest | MemoryApiError::ReceiptMismatch) => {
            Err(BridgeError::InvalidSyntheticInput)
        }
    }
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
fn validate_synthetic_memory_api_token(
    token: &str,
    purpose: serea_core::memory_contract::MemoryAuthorizationPurpose,
) -> Result<(), BridgeError> {
    use serea_core::memory_contract::MemoryAuthorizationPurpose as Purpose;
    let expected = match purpose {
        Purpose::MemoryRegister => SYNTHETIC_MEMORY_API_SEED_TOKEN,
        Purpose::MemoryList => SYNTHETIC_MEMORY_API_LIST_TOKEN,
        Purpose::MemorySearch => SYNTHETIC_MEMORY_API_SEARCH_TOKEN,
        Purpose::MemoryDelete => SYNTHETIC_MEMORY_API_DELETE_TOKEN,
        Purpose::MemorySourceDelete => SYNTHETIC_MEMORY_API_SOURCE_DELETE_TOKEN,
        Purpose::MemoryForget => SYNTHETIC_MEMORY_API_FORGET_TOKEN,
        Purpose::MemoryExtract => return Err(BridgeError::InvalidSyntheticInput),
    };
    if token == expected {
        Ok(())
    } else {
        Err(BridgeError::InvalidSyntheticInput)
    }
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
fn with_protected_memory_api<T>(
    handle: u64,
    operation: impl FnOnce(
        &mut serea_core::synthetic_memory_api_dev::SyntheticMemoryApiDev,
    ) -> Result<T, BridgeError>,
) -> Result<T, BridgeError> {
    let state = STATE.lock().map_err(|_| BridgeError::Internal)?;
    let (_, _, _, path) = state
        .current
        .as_ref()
        .filter(|(current, _, _, _)| *current == handle)
        .ok_or(BridgeError::InvalidHandle)?;
    let database = format!("{path}.protected-memory-api.sqlite");
    let mut api = serea_core::synthetic_memory_api_dev::SyntheticMemoryApiDev::open(
        std::path::Path::new(&database),
    )
    .map_err(|_| BridgeError::StorageUnavailable)?;
    operation(&mut api)
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
fn synthetic_memory_api_snapshot(
    api: &mut serea_core::synthetic_memory_api_dev::SyntheticMemoryApiDev,
    capability_token: &str,
    query: Option<&str>,
) -> Result<SyntheticMemoryApiSnapshot, BridgeError> {
    use serea_core::memory_contract::MemoryAuthorizationPurpose;
    validate_synthetic_memory_api_token(
        capability_token,
        if query.is_some() {
            MemoryAuthorizationPurpose::MemorySearch
        } else {
            MemoryAuthorizationPurpose::MemoryList
        },
    )?;
    let generation = api
        .current_generation()
        .map_err(|_| BridgeError::StorageUnavailable)?;
    let listed = api
        .list(generation, 100)
        .map_err(|_| BridgeError::StorageUnavailable)?;
    let candidates = if let Some(query) = query {
        api.search(query, generation, 100)
            .map_err(|_| BridgeError::StorageUnavailable)?
            .candidates
    } else {
        listed.candidates().to_vec()
    };
    let records = candidates
        .into_iter()
        .map(|candidate| {
            let metadata = listed
                .metadata()
                .iter()
                .find(|metadata| metadata.memory_id() == candidate.memory_id())
                .ok_or(BridgeError::StorageUnavailable)?;
            Ok(SyntheticMemoryApiRecord {
                memory_id: candidate.memory_id().to_owned(),
                summary: candidate.body().to_owned(),
                kind: format!("{:?}", candidate.kind()).to_uppercase(),
                classification: format!("{:?}", candidate.classification()).to_uppercase(),
                created_at_ms: Some(metadata.created_at_ms()),
                expires_at_ms: Some(metadata.expires_at_ms()),
            })
        })
        .collect::<Result<Vec<_>, BridgeError>>()?;
    Ok(SyntheticMemoryApiSnapshot {
        generation,
        records,
    })
}

/// Insert two fixed synthetic candidates through the generic formal Memory API.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_api_seed_fixture(
    handle: u64,
    capability_token: String,
) -> Result<u64, BridgeError> {
    validate_synthetic_memory_api_token(
        &capability_token,
        serea_core::memory_contract::MemoryAuthorizationPurpose::MemoryRegister,
    )?;
    with_protected_memory_api(handle, |api| {
        api.seed_fixture()
            .map_err(|_| BridgeError::StorageUnavailable)
    })
}

/// List only the fixed synthetic Owner fixture through `MemoryApi`.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_api_list_fixture(
    handle: u64,
    capability_token: String,
) -> Result<SyntheticMemoryApiSnapshot, BridgeError> {
    with_protected_memory_api(handle, |api| {
        synthetic_memory_api_snapshot(api, &capability_token, None)
    })
}

/// Search the fixed synthetic Owner fixture through `MemoryApi`.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_api_search_fixture(
    handle: u64,
    capability_token: String,
    query: String,
) -> Result<SyntheticMemoryApiSnapshot, BridgeError> {
    if !["Kyoto", "synthetic"]
        .iter()
        .any(|allowed| query.eq_ignore_ascii_case(allowed))
    {
        return Err(BridgeError::InvalidSyntheticInput);
    }
    with_protected_memory_api(handle, |api| {
        synthetic_memory_api_snapshot(api, &capability_token, Some(&query))
    })
}

/// Delete one fixture item with the caller's expected Owner generation.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_api_delete_fixture(
    handle: u64,
    capability_token: String,
    memory_id: String,
    expected_generation: u64,
) -> Result<SyntheticMemoryApiMutation, BridgeError> {
    if !matches!(
        memory_id.as_str(),
        "memory-synthetic-kyoto" | "memory-synthetic-quiet"
    ) {
        return Err(BridgeError::InvalidSyntheticInput);
    }
    validate_synthetic_memory_api_token(
        &capability_token,
        serea_core::memory_contract::MemoryAuthorizationPurpose::MemoryDelete,
    )?;
    with_protected_memory_api(handle, |api| {
        synthetic_memory_api_mutation(api.delete(&memory_id, expected_generation))
    })
}

/// Forget all items for the fixed synthetic Owner with a generation fence.
#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_api_forget_fixture(
    handle: u64,
    capability_token: String,
    expected_generation: u64,
) -> Result<SyntheticMemoryApiMutation, BridgeError> {
    validate_synthetic_memory_api_token(
        &capability_token,
        serea_core::memory_contract::MemoryAuthorizationPurpose::MemoryForget,
    )?;
    with_protected_memory_api(handle, |api| {
        synthetic_memory_api_mutation(api.forget(expected_generation))
    })
}

#[cfg(feature = "chat-memory-synthetic-integration-dev")]
#[uniffi::export]
pub fn synthetic_memory_forget_fixture(
    handle: u64,
    memory_id: String,
) -> Result<bool, BridgeError> {
    with_development_memory_adapter(handle, |adapter| {
        adapter
            .forget_android_synthetic_fixture(&memory_id)
            .map_err(|_| BridgeError::StorageUnavailable)
    })
}

#[cfg(all(test, feature = "chat-memory-synthetic-integration-dev"))]
#[path = "../tests/support/synthetic_memory_lifecycle.rs"]
mod synthetic_memory_lifecycle_tests;

#[cfg(all(test, feature = "chat-memory-synthetic-integration-dev"))]
mod memory_runtime_identity_tests {
    use super::*;

    #[test]
    fn identity_is_core_derived_deterministic_and_binds_source_classification() {
        let identity = || {
            synthetic_memory_runtime_identity(
                "synthetic-chat-a".into(),
                "user-a".into(),
                "assistant-a".into(),
                7,
                2,
                MemoryRuntimeSourceClassification::Public,
            )
            .unwrap()
        };
        let first = identity();
        let second = identity();
        assert_eq!(first, second);
        assert!(first.operation_id.starts_with("memory-op-"));
        assert_eq!(first.identity_digest.len(), 64);
        assert_eq!(first.lineage_digest.len(), 64);
        let debug = format!("{first:?}");
        assert!(debug.contains("REDACTED"));
        assert!(!debug.contains(&first.identity_digest));
        assert_eq!(first.owner_binding.len(), 64);

        let personal = synthetic_memory_runtime_identity(
            "synthetic-chat-a".into(),
            "user-a".into(),
            "assistant-a".into(),
            7,
            2,
            MemoryRuntimeSourceClassification::Personal,
        )
        .unwrap();
        assert_eq!(first.identity_digest, personal.identity_digest);
        assert_ne!(first.lineage_digest, personal.lineage_digest);
    }

    #[test]
    fn identity_rejects_non_synthetic_or_zero_generation_inputs() {
        for (conversation, generation) in [("", 1), ("synthetic-chat-a", 0)] {
            assert_eq!(
                synthetic_memory_runtime_identity(
                    conversation.into(),
                    "user-a".into(),
                    "assistant-a".into(),
                    generation,
                    2,
                    MemoryRuntimeSourceClassification::Public,
                ),
                Err(BridgeError::InvalidSyntheticInput),
            );
        }
    }
}

#[uniffi::export]
pub fn close(handle: u64) -> Result<(), BridgeError> {
    let mut state = STATE.lock().map_err(|_| BridgeError::Internal)?;
    if state
        .current
        .as_ref()
        .is_none_or(|(h, _, _, _)| *h != handle)
    {
        return Err(BridgeError::InvalidHandle);
    }
    let (_, core, _ownership, _path) = state.current.take().ok_or(BridgeError::Internal)?;
    core.shutdown()
        .map_err(|_| BridgeError::StorageUnavailable)?;
    Ok(())
}
