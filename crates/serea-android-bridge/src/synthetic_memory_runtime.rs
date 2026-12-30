//! Feature-gated synthetic adapter from Android's Room outbox/management ports to the formal
//! MemoryApi and protected-storage backend. The key and cipher in this module are intentionally
//! insecure fixtures; inputs are restricted to one synthetic Owner and one exact prompt.

use crate::{
    BridgeError, MemoryRuntimeOperationIdentity, MemoryRuntimeSourceClassification, STATE,
};
use serea_core::{
    memory_contract::{
        MemoryApi, MemoryApiError, MemoryAuthorizationError, MemoryAuthorizationPurpose,
        MemoryCandidate, MemoryKind, MemoryListRequest, MemoryOperationPreflight,
        MemoryOperationReceipt, MemoryOwnerAuthenticator, MemoryOwnerCapability,
        MemorySearchRequest, MemorySourceMetadata, MemorySourceOrigin, preflight_memory_operation,
    },
    synthetic_memory_runtime::{
        SyntheticMemoryRuntimeBackend as RuntimeBackend, open_synthetic_memory_api,
    },
};
use serea_protocol::DataClass;
use std::path::{Path, PathBuf};

const OWNER: &str = "own_0123456789abcdef0123456789abcdef";
const SOURCE_TEXT: &str = "S1-02 synthetic runtime check";
const SUMMARY: &str = "Synthetic runtime memory: S1-02 synthetic runtime check";
const CONTRACT_VERSION: u32 = 1;
const MAX_PAGE_SIZE: u16 = 32;

#[derive(Clone, PartialEq, Eq, uniffi::Record)]
pub struct SyntheticMemoryRuntimeApplyRequest {
    pub conversation_id: String,
    pub user_message_id: String,
    pub assistant_message_id: String,
    pub source_generation: u64,
    pub expected_owner_generation: u64,
    pub contract_version: u32,
    pub classification: MemoryRuntimeSourceClassification,
    pub expected_owner_binding: String,
    pub expected_identity_digest: String,
    pub expected_lineage_digest: String,
    pub user_text: String,
}

impl std::fmt::Debug for SyntheticMemoryRuntimeApplyRequest {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("SyntheticMemoryRuntimeApplyRequest")
            .field("conversation_id", &"REDACTED")
            .field("user_message_id", &"REDACTED")
            .field("assistant_message_id", &"REDACTED")
            .field("source_generation", &self.source_generation)
            .field("expected_owner_generation", &self.expected_owner_generation)
            .field("contract_version", &self.contract_version)
            .field("classification", &self.classification)
            .field("expected_owner_binding", &"REDACTED")
            .field("expected_identity_digest", &"REDACTED")
            .field("expected_lineage_digest", &"REDACTED")
            .field("user_text", &"REDACTED")
            .finish()
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) enum SyntheticMemoryRuntimeError {
    Unauthorized,
    InvalidInput,
    StaleGeneration,
    Storage,
}

#[derive(Clone, PartialEq, Eq, uniffi::Record)]
pub struct SyntheticMemoryRuntimeReceipt {
    pub operation_id: String,
    pub memory_id: String,
    pub owner_binding: String,
    pub source_generation: u64,
    pub identity_digest: String,
    pub lineage_digest: String,
    pub contract_version: u32,
    pub owner_generation: u64,
}

impl std::fmt::Debug for SyntheticMemoryRuntimeReceipt {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("SyntheticMemoryRuntimeReceipt")
            .field("operation_id", &"REDACTED")
            .field("memory_id", &"REDACTED")
            .field("owner_binding", &"REDACTED")
            .field("source_generation", &self.source_generation)
            .field("identity_digest", &"REDACTED")
            .field("lineage_digest", &"REDACTED")
            .field("contract_version", &self.contract_version)
            .field("owner_generation", &self.owner_generation)
            .finish()
    }
}

#[derive(Clone, PartialEq, Eq, uniffi::Record)]
pub struct SyntheticMemoryRuntimeRecord {
    pub memory_id: String,
    pub summary: String,
    pub kind: String,
    pub classification: String,
    pub created_at_ms: u64,
    pub expires_at_ms: u64,
}

impl std::fmt::Debug for SyntheticMemoryRuntimeRecord {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("SyntheticMemoryRuntimeRecord")
            .field("memory_id", &"REDACTED")
            .field("summary", &"REDACTED")
            .field("kind", &self.kind)
            .field("classification", &self.classification)
            .field("created_at_ms", &self.created_at_ms)
            .field("expires_at_ms", &self.expires_at_ms)
            .finish()
    }
}

#[derive(Clone, PartialEq, Eq, uniffi::Record)]
pub struct SyntheticMemoryRuntimePage {
    pub generation: u64,
    pub records: Vec<SyntheticMemoryRuntimeRecord>,
    pub next_cursor: Option<String>,
}

impl std::fmt::Debug for SyntheticMemoryRuntimePage {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("SyntheticMemoryRuntimePage")
            .field("generation", &self.generation)
            .field("record_count", &self.records.len())
            .field(
                "next_cursor",
                &self.next_cursor.as_ref().map(|_| "REDACTED"),
            )
            .finish()
    }
}

#[derive(Clone, PartialEq, Eq, uniffi::Record)]
pub struct SyntheticMemoryRuntimeSearch {
    pub generation: u64,
    pub records: Vec<SyntheticMemoryRuntimeRecord>,
}

impl std::fmt::Debug for SyntheticMemoryRuntimeSearch {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("SyntheticMemoryRuntimeSearch")
            .field("generation", &self.generation)
            .field("record_count", &self.records.len())
            .finish()
    }
}

struct SyntheticRuntimeAuth;

impl MemoryOwnerAuthenticator for SyntheticRuntimeAuth {
    fn authenticate_owner(
        &self,
        owner_id: &str,
        _purpose: MemoryAuthorizationPurpose,
    ) -> Result<(), MemoryAuthorizationError> {
        (owner_id == OWNER)
            .then_some(())
            .ok_or(MemoryAuthorizationError::Denied)
    }
}

fn open_api(
    path: &Path,
    now_ms: u64,
) -> Result<MemoryApi<RuntimeBackend>, SyntheticMemoryRuntimeError> {
    if now_ms == 0 {
        return Err(SyntheticMemoryRuntimeError::InvalidInput);
    }
    open_synthetic_memory_api(path, now_ms).map_err(|_| SyntheticMemoryRuntimeError::Storage)
}

fn authorize(
    purpose: MemoryAuthorizationPurpose,
) -> Result<MemoryOwnerCapability, SyntheticMemoryRuntimeError> {
    MemoryOwnerCapability::authorize(&SyntheticRuntimeAuth, OWNER, purpose)
        .map_err(|_| SyntheticMemoryRuntimeError::Unauthorized)
}

fn runtime_identity(
    conversation: &str,
    user_message: &str,
    assistant_message: &str,
    source_generation: u64,
    contract_version: u32,
    classification: MemoryRuntimeSourceClassification,
) -> Result<(MemoryRuntimeOperationIdentity, MemoryOperationPreflight), SyntheticMemoryRuntimeError>
{
    let identity = crate::synthetic_memory_runtime_identity(
        conversation.to_owned(),
        user_message.to_owned(),
        assistant_message.to_owned(),
        source_generation,
        contract_version,
        classification,
    )
    .map_err(|_| SyntheticMemoryRuntimeError::InvalidInput)?;
    let class = match classification {
        MemoryRuntimeSourceClassification::Public => DataClass::Public,
        MemoryRuntimeSourceClassification::Personal => DataClass::Personal,
    };
    let source = MemorySourceMetadata::new(
        OWNER,
        conversation,
        user_message,
        class,
        MemorySourceOrigin::UserAuthored,
    )
    .map_err(|_| SyntheticMemoryRuntimeError::InvalidInput)?;
    let preflight = preflight_memory_operation(
        OWNER,
        conversation,
        user_message,
        assistant_message,
        source_generation,
        contract_version,
        &[source],
    )
    .map_err(|_| SyntheticMemoryRuntimeError::InvalidInput)?;
    Ok((identity, preflight))
}

fn register_at(
    path: &Path,
    now_ms: u64,
    request: &SyntheticMemoryRuntimeApplyRequest,
    authorization_token: &str,
) -> Result<SyntheticMemoryRuntimeReceipt, SyntheticMemoryRuntimeError> {
    if authorization_token != "synthetic-memory-register-v1" {
        return Err(SyntheticMemoryRuntimeError::Unauthorized);
    }
    if request.user_text != SOURCE_TEXT
        || request.source_generation == 0
        || request.expected_owner_generation == 0
        || request.contract_version != CONTRACT_VERSION
    {
        return Err(SyntheticMemoryRuntimeError::InvalidInput);
    }
    let (identity, preflight) = runtime_identity(
        &request.conversation_id,
        &request.user_message_id,
        &request.assistant_message_id,
        request.source_generation,
        request.contract_version,
        request.classification,
    )?;
    if identity.owner_binding != request.expected_owner_binding
        || identity.identity_digest != request.expected_identity_digest
        || identity.lineage_digest != request.expected_lineage_digest
    {
        return Err(SyntheticMemoryRuntimeError::InvalidInput);
    }
    let source = MemorySourceMetadata::new(
        OWNER,
        &request.conversation_id,
        &request.user_message_id,
        match request.classification {
            MemoryRuntimeSourceClassification::Public => DataClass::Public,
            MemoryRuntimeSourceClassification::Personal => DataClass::Personal,
        },
        MemorySourceOrigin::UserAuthored,
    )
    .map_err(|_| SyntheticMemoryRuntimeError::InvalidInput)?;
    let candidate = MemoryCandidate::new(
        format!("memory-item-{}", identity.identity_digest),
        SUMMARY.to_owned(),
        MemoryKind::Episodic,
        vec![source],
    )
    .map_err(|_| SyntheticMemoryRuntimeError::InvalidInput)?;
    let mut api = open_api(path, now_ms)?;
    let owner_generation = api
        .current_generation(authorize(MemoryAuthorizationPurpose::MemoryList)?)
        .map_err(map_api_error)?;
    if owner_generation != request.expected_owner_generation {
        return Err(SyntheticMemoryRuntimeError::StaleGeneration);
    }
    let receipt = MemoryOperationReceipt::new(
        identity.operation_id.clone(),
        digest_bytes(&identity.identity_digest)?,
        digest_bytes(&identity.lineage_digest)?,
        request.source_generation,
        owner_generation,
        request.contract_version,
    )
    .map_err(|_| SyntheticMemoryRuntimeError::InvalidInput)?;
    let committed = api
        .register(
            authorize(MemoryAuthorizationPurpose::MemoryRegister)?,
            candidate,
            &preflight,
            receipt,
        )
        .map_err(map_api_error)?;
    Ok(SyntheticMemoryRuntimeReceipt {
        operation_id: committed.operation_id().to_owned(),
        memory_id: format!("memory-item-{}", identity.identity_digest),
        owner_binding: identity.owner_binding,
        source_generation: committed.source_generation(),
        identity_digest: hex(committed.identity_digest()),
        lineage_digest: hex(committed.lineage_digest()),
        contract_version: committed.contract_version(),
        owner_generation: committed.owner_generation(),
    })
}

#[cfg(test)]
fn list_at(
    path: &Path,
    now_ms: u64,
    authorization_token: &str,
    expected_generation: u64,
    after: Option<String>,
    limit: u16,
) -> Result<SyntheticMemoryRuntimePage, SyntheticMemoryRuntimeError> {
    if authorization_token != "synthetic-memory-list-v1" || limit == 0 || limit > MAX_PAGE_SIZE {
        return Err(SyntheticMemoryRuntimeError::Unauthorized);
    }
    let api = open_api(path, now_ms)?;
    let result = api
        .list(
            authorize(MemoryAuthorizationPurpose::MemoryList)?,
            &MemoryListRequest::new(expected_generation, after, limit).map_err(map_api_error)?,
        )
        .map_err(map_api_error)?;
    let records = result
        .candidates()
        .iter()
        .zip(result.metadata())
        .map(|(candidate, metadata)| SyntheticMemoryRuntimeRecord {
            memory_id: candidate.memory_id().to_owned(),
            summary: candidate.body().to_owned(),
            kind: kind_name(candidate.kind()).to_owned(),
            classification: class_name(candidate.classification()).to_owned(),
            created_at_ms: metadata.created_at_ms(),
            expires_at_ms: metadata.expires_at_ms(),
        })
        .collect();
    Ok(SyntheticMemoryRuntimePage {
        generation: result.generation(),
        records,
        next_cursor: result.next_cursor().map(str::to_owned),
    })
}

fn list_current_at(
    path: &Path,
    now_ms: u64,
    authorization_token: &str,
    after: Option<String>,
    limit: u16,
) -> Result<SyntheticMemoryRuntimePage, SyntheticMemoryRuntimeError> {
    if authorization_token != "synthetic-memory-list-v1" || limit == 0 || limit > MAX_PAGE_SIZE {
        return Err(SyntheticMemoryRuntimeError::Unauthorized);
    }
    let api = open_api(path, now_ms)?;
    let generation = api
        .current_generation(authorize(MemoryAuthorizationPurpose::MemoryList)?)
        .map_err(map_api_error)?;
    let request = MemoryListRequest::new(generation, after, limit).map_err(map_api_error)?;
    let result = api
        .list(authorize(MemoryAuthorizationPurpose::MemoryList)?, &request)
        .map_err(map_api_error)?;
    let records = result
        .candidates()
        .iter()
        .zip(result.metadata())
        .map(|(candidate, metadata)| SyntheticMemoryRuntimeRecord {
            memory_id: candidate.memory_id().to_owned(),
            summary: candidate.body().to_owned(),
            kind: kind_name(candidate.kind()).to_owned(),
            classification: class_name(candidate.classification()).to_owned(),
            created_at_ms: metadata.created_at_ms(),
            expires_at_ms: metadata.expires_at_ms(),
        })
        .collect();
    Ok(SyntheticMemoryRuntimePage {
        generation: result.generation(),
        records,
        next_cursor: result.next_cursor().map(str::to_owned),
    })
}

fn valid_search_query(query: &str) -> bool {
    !query.trim().is_empty() && query.len() <= 256 && !query.chars().any(char::is_control)
}

fn search_current_at(
    path: &Path,
    now_ms: u64,
    authorization_token: &str,
    query: &str,
    limit: u16,
) -> Result<SyntheticMemoryRuntimeSearch, SyntheticMemoryRuntimeError> {
    if authorization_token != "synthetic-memory-search-v1"
        || !valid_search_query(query)
        || limit == 0
        || limit > MAX_PAGE_SIZE
    {
        return Err(SyntheticMemoryRuntimeError::Unauthorized);
    }
    let api = open_api(path, now_ms)?;
    let generation = api
        .current_generation(authorize(MemoryAuthorizationPurpose::MemoryList)?)
        .map_err(map_api_error)?;
    search_at(path, now_ms, authorization_token, generation, query, limit)
}

fn search_at(
    path: &Path,
    now_ms: u64,
    authorization_token: &str,
    expected_generation: u64,
    query: &str,
    limit: u16,
) -> Result<SyntheticMemoryRuntimeSearch, SyntheticMemoryRuntimeError> {
    if authorization_token != "synthetic-memory-search-v1"
        || !valid_search_query(query)
        || limit == 0
        || limit > MAX_PAGE_SIZE
    {
        return Err(SyntheticMemoryRuntimeError::Unauthorized);
    }
    let api = open_api(path, now_ms)?;
    let result = api
        .search(
            authorize(MemoryAuthorizationPurpose::MemorySearch)?,
            &MemorySearchRequest::new(query.to_owned(), expected_generation, limit)
                .map_err(map_api_error)?,
        )
        .map_err(map_api_error)?;
    if result.metadata.len() != result.candidates.len() {
        return Err(SyntheticMemoryRuntimeError::Storage);
    }
    Ok(SyntheticMemoryRuntimeSearch {
        generation: result.generation,
        records: result
            .candidates
            .iter()
            .zip(&result.metadata)
            .map(|(candidate, metadata)| SyntheticMemoryRuntimeRecord {
                memory_id: candidate.memory_id().to_owned(),
                summary: candidate.body().to_owned(),
                kind: kind_name(candidate.kind()).to_owned(),
                classification: class_name(candidate.classification()).to_owned(),
                created_at_ms: metadata.created_at_ms(),
                expires_at_ms: metadata.expires_at_ms(),
            })
            .collect(),
    })
}

fn generation_at(
    path: &Path,
    now_ms: u64,
    authorization_token: &str,
) -> Result<u64, SyntheticMemoryRuntimeError> {
    if authorization_token != "synthetic-memory-list-v1" {
        return Err(SyntheticMemoryRuntimeError::Unauthorized);
    }
    open_api(path, now_ms)?
        .current_generation(authorize(MemoryAuthorizationPurpose::MemoryList)?)
        .map_err(map_api_error)
}

fn delete_at(
    path: &Path,
    now_ms: u64,
    authorization_token: &str,
    memory_id: &str,
    expected_generation: u64,
) -> Result<u64, SyntheticMemoryRuntimeError> {
    if authorization_token != "synthetic-memory-delete-v1" {
        return Err(SyntheticMemoryRuntimeError::Unauthorized);
    }
    open_api(path, now_ms)?
        .delete(
            authorize(MemoryAuthorizationPurpose::MemoryDelete)?,
            memory_id,
            expected_generation,
        )
        .map_err(map_api_error)
}

fn delete_source_at(
    path: &Path,
    now_ms: u64,
    authorization_token: &str,
    conversation_id: &str,
    source_generation: u64,
    tombstone_generation: u64,
    operation_id: &str,
) -> Result<u64, SyntheticMemoryRuntimeError> {
    if authorization_token != "synthetic-memory-source-delete-v1" {
        return Err(SyntheticMemoryRuntimeError::Unauthorized);
    }
    open_api(path, now_ms)?
        .delete_source(
            authorize(MemoryAuthorizationPurpose::MemorySourceDelete)?,
            conversation_id,
            source_generation,
            tombstone_generation,
            operation_id,
        )
        .map_err(map_api_error)
}

fn forget_at(
    path: &Path,
    now_ms: u64,
    authorization_token: &str,
    expected_generation: u64,
) -> Result<u64, SyntheticMemoryRuntimeError> {
    if authorization_token != "synthetic-memory-forget-v1" {
        return Err(SyntheticMemoryRuntimeError::Unauthorized);
    }
    open_api(path, now_ms)?
        .forget(
            authorize(MemoryAuthorizationPurpose::MemoryForget)?,
            expected_generation,
        )
        .map_err(map_api_error)
}

fn map_api_error(error: MemoryApiError) -> SyntheticMemoryRuntimeError {
    match error {
        MemoryApiError::Unauthorized => SyntheticMemoryRuntimeError::Unauthorized,
        MemoryApiError::StaleGeneration => SyntheticMemoryRuntimeError::StaleGeneration,
        MemoryApiError::InvalidRequest | MemoryApiError::ReceiptMismatch => {
            SyntheticMemoryRuntimeError::InvalidInput
        }
        MemoryApiError::Storage => SyntheticMemoryRuntimeError::Storage,
    }
}

fn digest_bytes(value: &str) -> Result<[u8; 32], SyntheticMemoryRuntimeError> {
    if value.len() != 64 {
        return Err(SyntheticMemoryRuntimeError::InvalidInput);
    }
    let mut output = [0_u8; 32];
    let (pairs, remainder) = value.as_bytes().as_chunks::<2>();
    if !remainder.is_empty() {
        return Err(SyntheticMemoryRuntimeError::InvalidInput);
    }
    for (index, pair) in pairs.iter().enumerate() {
        let text =
            std::str::from_utf8(pair).map_err(|_| SyntheticMemoryRuntimeError::InvalidInput)?;
        output[index] =
            u8::from_str_radix(text, 16).map_err(|_| SyntheticMemoryRuntimeError::InvalidInput)?;
    }
    Ok(output)
}

fn hex(bytes: &[u8; 32]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut result = String::with_capacity(64);
    for byte in bytes {
        result.push(HEX[(byte >> 4) as usize] as char);
        result.push(HEX[(byte & 0x0f) as usize] as char);
    }
    result
}

fn kind_name(kind: MemoryKind) -> &'static str {
    match kind {
        MemoryKind::Working => "WORKING",
        MemoryKind::Episodic => "EPISODIC",
        MemoryKind::Semantic => "SEMANTIC",
        MemoryKind::Preference => "PREFERENCE",
    }
}

fn class_name(class: DataClass) -> &'static str {
    match class {
        DataClass::Public => "PUBLIC",
        DataClass::Personal => "PERSONAL",
        _ => "UNKNOWN",
    }
}

fn runtime_path_for_handle(handle: u64) -> Result<PathBuf, BridgeError> {
    let state = STATE.lock().map_err(|_| BridgeError::Internal)?;
    let (_, _, _, core_path) = state
        .current
        .as_ref()
        .filter(|(current, _, _, _)| *current == handle)
        .ok_or(BridgeError::InvalidHandle)?;
    Ok(PathBuf::from(format!(
        "{core_path}.formal-memory-runtime.sqlite"
    )))
}

fn map_bridge_error(error: SyntheticMemoryRuntimeError) -> BridgeError {
    match error {
        SyntheticMemoryRuntimeError::Unauthorized | SyntheticMemoryRuntimeError::InvalidInput => {
            BridgeError::InvalidSyntheticInput
        }
        SyntheticMemoryRuntimeError::StaleGeneration => BridgeError::MemoryStaleGeneration,
        SyntheticMemoryRuntimeError::Storage => BridgeError::StorageUnavailable,
    }
}

#[uniffi::export]
pub fn synthetic_memory_runtime_apply(
    handle: u64,
    authorization_token: String,
    request: SyntheticMemoryRuntimeApplyRequest,
    now_ms: u64,
) -> Result<SyntheticMemoryRuntimeReceipt, BridgeError> {
    register_at(
        &runtime_path_for_handle(handle)?,
        now_ms,
        &request,
        &authorization_token,
    )
    .map_err(map_bridge_error)
}

#[uniffi::export]
pub fn synthetic_memory_runtime_generation(
    handle: u64,
    authorization_token: String,
    now_ms: u64,
) -> Result<u64, BridgeError> {
    generation_at(
        &runtime_path_for_handle(handle)?,
        now_ms,
        &authorization_token,
    )
    .map_err(map_bridge_error)
}

#[uniffi::export]
pub fn synthetic_memory_runtime_list(
    handle: u64,
    authorization_token: String,
    now_ms: u64,
    after_memory_id: Option<String>,
    limit: u16,
) -> Result<SyntheticMemoryRuntimePage, BridgeError> {
    list_current_at(
        &runtime_path_for_handle(handle)?,
        now_ms,
        &authorization_token,
        after_memory_id,
        limit,
    )
    .map_err(map_bridge_error)
}

#[uniffi::export]
pub fn synthetic_memory_runtime_search(
    handle: u64,
    authorization_token: String,
    now_ms: u64,
    query: String,
    limit: u16,
) -> Result<SyntheticMemoryRuntimeSearch, BridgeError> {
    search_current_at(
        &runtime_path_for_handle(handle)?,
        now_ms,
        &authorization_token,
        &query,
        limit,
    )
    .map_err(map_bridge_error)
}

#[uniffi::export]
pub fn synthetic_memory_runtime_delete(
    handle: u64,
    authorization_token: String,
    now_ms: u64,
    memory_id: String,
    expected_generation: u64,
) -> Result<u64, BridgeError> {
    delete_at(
        &runtime_path_for_handle(handle)?,
        now_ms,
        &authorization_token,
        &memory_id,
        expected_generation,
    )
    .map_err(map_bridge_error)
}

#[uniffi::export]
pub fn synthetic_memory_runtime_delete_conversation(
    handle: u64,
    authorization_token: String,
    now_ms: u64,
    conversation_id: String,
    source_generation: u64,
    tombstone_generation: u64,
    operation_id: String,
) -> Result<u64, BridgeError> {
    delete_source_at(
        &runtime_path_for_handle(handle)?,
        now_ms,
        &authorization_token,
        &conversation_id,
        source_generation,
        tombstone_generation,
        &operation_id,
    )
    .map_err(map_bridge_error)
}

#[uniffi::export]
pub fn synthetic_memory_runtime_forget(
    handle: u64,
    authorization_token: String,
    now_ms: u64,
    expected_generation: u64,
) -> Result<u64, BridgeError> {
    forget_at(
        &runtime_path_for_handle(handle)?,
        now_ms,
        &authorization_token,
        expected_generation,
    )
    .map_err(map_bridge_error)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::synthetic_memory_runtime_identity;
    use std::sync::atomic::{AtomicU64, Ordering};

    const USER_TEXT: &str = "S1-02 synthetic runtime check";
    static TEMP_SEQUENCE: AtomicU64 = AtomicU64::new(0);

    struct TempDb(PathBuf);

    impl TempDb {
        fn new() -> Self {
            let id = TEMP_SEQUENCE.fetch_add(1, Ordering::Relaxed);
            Self(std::env::temp_dir().join(format!(
                "serea-android-formal-memory-runtime-{}-{id}.sqlite",
                std::process::id(),
            )))
        }
    }

    impl Drop for TempDb {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(&self.0);
            let _ = std::fs::remove_file(format!("{}-wal", self.0.display()));
            let _ = std::fs::remove_file(format!("{}-shm", self.0.display()));
        }
    }

    fn identity() -> MemoryRuntimeOperationIdentity {
        synthetic_memory_runtime_identity(
            "synthetic-chat-runtime-a".into(),
            "user-runtime-a".into(),
            "assistant-runtime-a".into(),
            1,
            1,
            MemoryRuntimeSourceClassification::Public,
        )
        .unwrap()
    }

    fn apply_request(user_text: &str) -> SyntheticMemoryRuntimeApplyRequest {
        let identity = identity();
        SyntheticMemoryRuntimeApplyRequest {
            conversation_id: "synthetic-chat-runtime-a".into(),
            user_message_id: "user-runtime-a".into(),
            assistant_message_id: "assistant-runtime-a".into(),
            source_generation: 1,
            expected_owner_generation: 1,
            contract_version: 1,
            classification: MemoryRuntimeSourceClassification::Public,
            expected_owner_binding: identity.owner_binding,
            expected_identity_digest: identity.identity_digest,
            expected_lineage_digest: identity.lineage_digest,
            user_text: user_text.to_owned(),
        }
    }

    #[test]
    fn formal_runtime_registration_is_encrypted_idempotent_and_generation_fenced() {
        let db = TempDb::new();
        let identity = identity();
        let register = |token: &str| register_at(&db.0, 1_000, &apply_request(USER_TEXT), token);
        let receipt = register("synthetic-memory-register-v1").unwrap();
        let replay = register("synthetic-memory-register-v1").unwrap();
        assert_eq!(receipt, replay);
        assert_eq!(receipt.operation_id, identity.operation_id);
        assert_eq!(receipt.identity_digest, identity.identity_digest);
        assert_eq!(receipt.lineage_digest, identity.lineage_digest);
        let metadata_db = rusqlite::Connection::open(&db.0).unwrap();
        let mut metadata = metadata_db
            .prepare(
                "SELECT owner, memory_id, key_version, created_at_ms, expires_at_ms, body_bytes, fts_bytes FROM memory_envelopes",
            )
            .unwrap();
        let rows = metadata
            .query_map([], |row| {
                Ok((
                    row.get::<_, Vec<u8>>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, u32>(2)?,
                    row.get::<_, i64>(3)?,
                    row.get::<_, i64>(4)?,
                    row.get::<_, i64>(5)?,
                    row.get::<_, i64>(6)?,
                ))
            })
            .unwrap();
        for row in rows {
            let metadata = format!("{:?}", row.unwrap());
            assert!(!metadata.contains(SUMMARY));
            assert!(!metadata.contains(USER_TEXT));
            assert!(!metadata.contains(OWNER));
        }

        let listed = list_at(&db.0, 1_000, "synthetic-memory-list-v1", 1, None, 10).unwrap();
        assert_eq!(listed.generation, 1);
        assert_eq!(listed.records.len(), 1);
        assert_eq!(listed.records[0].memory_id, receipt.memory_id);
        assert!(listed.records[0].summary.contains("synthetic"));
        let fresh_list =
            list_current_at(&db.0, 1_000, "synthetic-memory-list-v1", None, 10).unwrap();
        assert_eq!(fresh_list.generation, listed.generation);
        assert_eq!(fresh_list.records, listed.records);

        let search = search_at(
            &db.0,
            1_000,
            "synthetic-memory-search-v1",
            1,
            SOURCE_TEXT,
            5,
        )
        .unwrap();
        assert_eq!(search.records.len(), 1);
        assert_eq!(search.records[0].memory_id, receipt.memory_id);
        let fresh_search =
            search_current_at(&db.0, 1_000, "synthetic-memory-search-v1", SOURCE_TEXT, 5).unwrap();
        assert_eq!(fresh_search.generation, search.generation);
        assert_eq!(fresh_search.records, search.records);
        assert_eq!(
            search_at(&db.0, 1_000, "synthetic-memory-search-v1", 1, "", 5),
            Err(SyntheticMemoryRuntimeError::Unauthorized),
        );

        assert_eq!(
            delete_at(
                &db.0,
                1_000,
                "synthetic-memory-delete-v1",
                &receipt.memory_id,
                2
            ),
            Err(SyntheticMemoryRuntimeError::StaleGeneration),
        );
        assert_eq!(
            delete_at(
                &db.0,
                1_000,
                "synthetic-memory-delete-v1",
                &receipt.memory_id,
                1
            )
            .unwrap(),
            2
        );
        assert_eq!(
            register("synthetic-memory-register-v1"),
            Err(SyntheticMemoryRuntimeError::StaleGeneration)
        );
        assert_eq!(
            list_at(&db.0, 1_000, "synthetic-memory-list-v1", 1, None, 10),
            Err(SyntheticMemoryRuntimeError::StaleGeneration),
        );
        assert_eq!(
            forget_at(&db.0, 1_000, "synthetic-memory-forget-v1", 2).unwrap(),
            3
        );
        assert_eq!(
            register("synthetic-memory-register-v1"),
            Err(SyntheticMemoryRuntimeError::StaleGeneration)
        );
        assert!(
            list_at(&db.0, 1_000, "synthetic-memory-list-v1", 3, None, 10)
                .unwrap()
                .records
                .is_empty()
        );
    }

    #[test]
    fn formal_runtime_source_delete_persists_a_room_tombstone_and_denies_replay() {
        let db = TempDb::new();
        let request = apply_request(USER_TEXT);
        let receipt = register_at(&db.0, 1_000, &request, "synthetic-memory-register-v1").unwrap();
        assert_eq!(
            delete_source_at(
                &db.0,
                1_000,
                "synthetic-memory-source-delete-v1",
                &request.conversation_id,
                request.source_generation,
                request.source_generation + 1,
                "room-source-delete-1",
            ),
            Ok(2),
        );
        assert!(
            list_current_at(&db.0, 1_000, "synthetic-memory-list-v1", None, 10)
                .unwrap()
                .records
                .is_empty()
        );
        assert_eq!(
            register_at(&db.0, 1_000, &request, "synthetic-memory-register-v1"),
            Err(SyntheticMemoryRuntimeError::StaleGeneration),
        );
        assert_eq!(
            delete_source_at(
                &db.0,
                1_000,
                "synthetic-memory-source-delete-v1",
                &request.conversation_id,
                request.source_generation,
                request.source_generation + 1,
                "room-source-delete-1",
            ),
            Ok(2),
        );
        assert_eq!(receipt.operation_id, identity().operation_id);
    }

    #[test]
    fn formal_runtime_requires_exact_synthetic_input_and_purpose_capability() {
        let db = TempDb::new();
        let register =
            |text: &str, token: &str| register_at(&db.0, 1_000, &apply_request(text), token);
        assert_eq!(
            register(
                "a real personal phrase must not be stored",
                "synthetic-memory-register-v1"
            ),
            Err(SyntheticMemoryRuntimeError::InvalidInput)
        );
        assert_eq!(
            register(USER_TEXT, "synthetic-memory-list-v1"),
            Err(SyntheticMemoryRuntimeError::Unauthorized)
        );
        assert_eq!(
            list_at(&db.0, 1_000, "synthetic-memory-delete-v1", 1, None, 10),
            Err(SyntheticMemoryRuntimeError::Unauthorized)
        );
    }
}
