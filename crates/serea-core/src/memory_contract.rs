//! Content-free Memory operation identity primitives.
//!
//! An identity is not an authenticated owner, permission, deletion fence, or
//! evidence that any Memory was admitted. No storage or provider is activated.
//! Hosts must authenticate the owner and validate source lineage independently.

use serea_protocol::DataClass;
use serea_storage::MemoryRetentionKind;
use sha2::{Digest as _, Sha256};
use std::fmt;

const DOMAIN: &[u8] = b"serea.memory.operation.v1\0";
const OWNER_DOMAIN: &[u8] = b"serea.memory.owner-binding.v1\0";
const CONVERSATION_DOMAIN: &[u8] = b"serea.memory.conversation-binding.v1\0";
const SOURCE_DOMAIN: &[u8] = b"serea.memory.source-reference.v1\0";
const LINEAGE_DOMAIN: &[u8] = b"serea.memory.lineage.v1\0";
const MAX_IDENTIFIER_BYTES: usize = 128;
pub(crate) const MAX_MEMORY_PAGE_SIZE: u16 = 1000;

/// Sensitive Memory operations require a fresh host-authentication decision
/// scoped to exactly one operation family.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryAuthorizationPurpose {
    /// Process eligible source text for candidate extraction; authorization is checked before model dispatch.
    MemoryExtract,
    /// Admit or update a Memory candidate.
    MemoryRegister,
    /// Retrieve and search stored Memory.
    MemorySearch,
    /// List stored Memory for owner management.
    MemoryList,
    /// Remove one Memory item.
    MemoryDelete,
    /// Tombstone and remove Memory sourced from one authenticated conversation.
    MemorySourceDelete,
    /// Remove all Memory in the authenticated owner scope.
    MemoryForget,
}

/// Content-free host authorization failure.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryAuthorizationError {
    /// Authentication was absent, stale, or not valid for this owner and purpose.
    Denied,
    /// The owner reference was not a canonical bounded identifier.
    InvalidOwner,
}

/// Trusted host boundary that performs fresh, purpose-bound owner authentication.
/// Implementations must not treat device possession or a caller-provided owner
/// string as proof of human authentication. This trait is an integration seam;
/// it does not implement or certify any platform authenticator.
pub trait MemoryOwnerAuthenticator {
    /// Authenticate the requested owner for this exact operation purpose.
    fn authenticate_owner(
        &self,
        owner_id: &str,
        purpose: MemoryAuthorizationPurpose,
    ) -> Result<(), MemoryAuthorizationError>;
}

/// Non-cloneable authority token minted only after successful host authentication.
/// It grants one operation purpose and is not a production OS-authentication
/// implementation. Keep tokens short-lived and never serialize or log them.
pub struct MemoryOwnerCapability {
    owner_id: String,
    purpose: MemoryAuthorizationPurpose,
}

impl MemoryOwnerCapability {
    /// Ask the trusted host boundary to authenticate this owner for one operation.
    /// A caller cannot construct the capability by supplying an owner string alone.
    pub fn authorize(
        authenticator: &impl MemoryOwnerAuthenticator,
        owner_id: &str,
        purpose: MemoryAuthorizationPurpose,
    ) -> Result<Self, MemoryAuthorizationError> {
        if !valid_identifier(owner_id) {
            return Err(MemoryAuthorizationError::InvalidOwner);
        }
        authenticator.authenticate_owner(owner_id, purpose)?;
        Ok(Self {
            owner_id: owner_id.to_owned(),
            purpose,
        })
    }

    /// Authenticated opaque owner scope. Treat as sensitive correlatable metadata.
    pub fn owner_id(&self) -> &str {
        &self.owner_id
    }

    pub(crate) fn owner_binding(&self) -> [u8; 32] {
        hash_owner(&self.owner_id)
    }

    /// The single operation purpose authorized by the host.
    pub fn purpose(&self) -> MemoryAuthorizationPurpose {
        self.purpose
    }

    /// Check a token's scope without granting additional authority.
    pub fn permits(&self, purpose: MemoryAuthorizationPurpose) -> bool {
        self.purpose == purpose
    }

    fn require(&self, purpose: MemoryAuthorizationPurpose) -> Result<(), MemoryApiError> {
        if self.purpose == purpose {
            Ok(())
        } else {
            Err(MemoryApiError::Unauthorized)
        }
    }
}

/// Generic Memory search request. Query text is caller data and must not be logged.
#[derive(Clone, Eq, PartialEq)]
pub struct MemorySearchRequest {
    query: String,
    generation: u64,
    limit: u16,
}

impl MemorySearchRequest {
    /// Construct a bounded search request; generation zero is reserved.
    pub fn new(query: String, generation: u64, limit: u16) -> Result<Self, MemoryApiError> {
        if query.trim().is_empty()
            || query.len() > 4096
            || limit == 0
            || limit > MAX_MEMORY_PAGE_SIZE
            || generation == 0
        {
            return Err(MemoryApiError::InvalidRequest);
        }
        Ok(Self {
            query,
            generation,
            limit,
        })
    }

    /// Search text, which may contain sensitive information.
    pub fn query(&self) -> &str {
        &self.query
    }
    /// Expected current source generation for fail-closed stale-result checks.
    pub fn generation(&self) -> u64 {
        self.generation
    }
    /// Maximum rows requested.
    pub fn limit(&self) -> u16 {
        self.limit
    }
}

impl fmt::Debug for MemorySearchRequest {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("MemorySearchRequest([REDACTED])")
    }
}

/// Bounded stable-page request for authenticated Owner Memory management.
#[derive(Clone, Eq, PartialEq)]
pub struct MemoryListRequest {
    generation: u64,
    after_memory_id: Option<String>,
    limit: u16,
}

impl MemoryListRequest {
    /// Construct a bounded page request. The cursor is an opaque canonical ID.
    pub fn new(
        generation: u64,
        after_memory_id: Option<String>,
        limit: u16,
    ) -> Result<Self, MemoryApiError> {
        if generation == 0
            || limit == 0
            || limit > MAX_MEMORY_PAGE_SIZE
            || after_memory_id
                .as_deref()
                .is_some_and(|id| !valid_identifier(id))
        {
            return Err(MemoryApiError::InvalidRequest);
        }
        Ok(Self {
            generation,
            after_memory_id,
            limit,
        })
    }

    /// Expected current Owner generation.
    pub fn generation(&self) -> u64 {
        self.generation
    }
    /// Last returned ID, if paging after a prior stable page.
    pub fn after_memory_id(&self) -> Option<&str> {
        self.after_memory_id.as_deref()
    }
    /// Maximum number of records in the response.
    pub fn limit(&self) -> u16 {
        self.limit
    }
}

impl fmt::Debug for MemoryListRequest {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("MemoryListRequest([CURSOR REDACTED])")
    }
}

/// Content-free lifecycle metadata for one stored Memory item.
#[derive(Clone, Eq, PartialEq)]
pub struct MemoryRecordMetadata {
    memory_id: String,
    created_at_ms: u64,
    expires_at_ms: u64,
}

impl MemoryRecordMetadata {
    /// Construct metadata from the authenticated protected-storage envelope.
    pub fn new(
        memory_id: String,
        created_at_ms: u64,
        expires_at_ms: u64,
    ) -> Result<Self, MemoryApiError> {
        if !valid_identifier(&memory_id) || created_at_ms == 0 || expires_at_ms <= created_at_ms {
            return Err(MemoryApiError::InvalidRequest);
        }
        Ok(Self {
            memory_id,
            created_at_ms,
            expires_at_ms,
        })
    }

    /// Stable identifier for correlating metadata with the matching list result.
    pub fn memory_id(&self) -> &str {
        &self.memory_id
    }
    /// Protected-storage creation time in UTC epoch milliseconds.
    pub fn created_at_ms(&self) -> u64 {
        self.created_at_ms
    }
    /// Retention-policy expiry time in UTC epoch milliseconds.
    pub fn expires_at_ms(&self) -> u64 {
        self.expires_at_ms
    }
}

impl fmt::Debug for MemoryRecordMetadata {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("MemoryRecordMetadata([ID, TIMES REDACTED])")
    }
}

/// Generic response from authenticated Owner Memory listing.
#[derive(Clone, Eq, PartialEq)]
pub struct MemoryListResult {
    candidates: Vec<MemoryCandidate>,
    metadata: Vec<MemoryRecordMetadata>,
    next_cursor: Option<String>,
    generation: u64,
}

impl MemoryListResult {
    /// Construct a stable ordered page without lifecycle metadata (e.g. a test fake).
    pub fn new(
        candidates: Vec<MemoryCandidate>,
        next_cursor: Option<String>,
        generation: u64,
    ) -> Result<Self, MemoryApiError> {
        Self::build(candidates, Vec::new(), next_cursor, generation, false)
    }

    /// Construct a stable ordered page with metadata exactly aligned to each candidate.
    pub fn new_with_metadata(
        candidates: Vec<MemoryCandidate>,
        metadata: Vec<MemoryRecordMetadata>,
        next_cursor: Option<String>,
        generation: u64,
    ) -> Result<Self, MemoryApiError> {
        Self::build(candidates, metadata, next_cursor, generation, true)
    }

    fn build(
        candidates: Vec<MemoryCandidate>,
        metadata: Vec<MemoryRecordMetadata>,
        next_cursor: Option<String>,
        generation: u64,
        require_metadata: bool,
    ) -> Result<Self, MemoryApiError> {
        if generation == 0
            || next_cursor
                .as_deref()
                .is_some_and(|id| !valid_identifier(id))
            || candidates
                .windows(2)
                .any(|pair| pair[0].memory_id() >= pair[1].memory_id())
            || next_cursor.as_deref().is_some_and(|cursor| {
                candidates
                    .last()
                    .is_none_or(|last| last.memory_id() != cursor)
            })
            || (require_metadata && metadata.len() != candidates.len())
            || metadata
                .iter()
                .zip(&candidates)
                .any(|(metadata, candidate)| metadata.memory_id() != candidate.memory_id())
        {
            return Err(MemoryApiError::InvalidRequest);
        }
        Ok(Self {
            candidates,
            metadata,
            next_cursor,
            generation,
        })
    }

    /// Owner-scoped page contents with source lineage preserved.
    pub fn candidates(&self) -> &[MemoryCandidate] {
        &self.candidates
    }
    /// Protected creation and expiry metadata in the same stable order as candidates.
    pub fn metadata(&self) -> &[MemoryRecordMetadata] {
        &self.metadata
    }
    /// Cursor for the next page, if additional records exist.
    pub fn next_cursor(&self) -> Option<&str> {
        self.next_cursor.as_deref()
    }
    /// Generation used for this listing fence.
    pub fn generation(&self) -> u64 {
        self.generation
    }
}

impl fmt::Debug for MemoryListResult {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("MemoryListResult([ITEMS REDACTED])")
    }
}

/// Generic response from authenticated Memory search.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct MemorySearchResult {
    /// Results in backend-defined stable order.
    pub candidates: Vec<MemoryCandidate>,
    /// Protected lifecycle metadata aligned with `candidates`, when available.
    pub metadata: Vec<MemoryRecordMetadata>,
    /// Generation used by the backend's read fence.
    pub generation: u64,
}

impl MemorySearchResult {
    /// Synthetic/test result without lifecycle metadata.
    pub fn new(candidates: Vec<MemoryCandidate>, generation: u64) -> Result<Self, MemoryApiError> {
        Self::build(candidates, Vec::new(), generation)
    }

    /// Protected result with lifecycle metadata aligned to each candidate.
    pub fn new_with_metadata(
        candidates: Vec<MemoryCandidate>,
        metadata: Vec<MemoryRecordMetadata>,
        generation: u64,
    ) -> Result<Self, MemoryApiError> {
        Self::build(candidates, metadata, generation)
    }

    fn build(
        candidates: Vec<MemoryCandidate>,
        metadata: Vec<MemoryRecordMetadata>,
        generation: u64,
    ) -> Result<Self, MemoryApiError> {
        if generation == 0
            || (!metadata.is_empty() && metadata.len() != candidates.len())
            || metadata
                .iter()
                .zip(&candidates)
                .any(|(metadata, candidate)| metadata.memory_id() != candidate.memory_id())
        {
            return Err(MemoryApiError::InvalidRequest);
        }
        Ok(Self {
            candidates,
            metadata,
            generation,
        })
    }
}

/// Content-free Memory API failure. Backend errors must not include data.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryApiError {
    /// Request data or generation was invalid.
    InvalidRequest,
    /// Capability was missing or scoped to a different operation.
    Unauthorized,
    /// Current owner generation differs or deletion is pending.
    StaleGeneration,
    /// Receipt does not bind this operation, candidate owner, lineage, or generation.
    ReceiptMismatch,
    /// Underlying protected storage failed closed.
    Storage,
}

/// Host implementation boundary for generic Memory persistence.
///
/// Implementations must atomically bind registration and its receipt, filter all
/// reads by `capability.owner_id()`, enforce source classification/provenance,
/// honor generation and tombstone fences, and report deletion only after durable
/// intent is recorded. This trait provides no storage, encryption, key custody,
/// or production authorization by itself.
pub trait MemoryBackend {
    /// Persist one candidate and its idempotent receipt under one transaction.
    /// The receipt's owner generation is a separate durable storage fence from
    /// its source generation and must be checked atomically before admission.
    fn register(
        &mut self,
        capability: &MemoryOwnerCapability,
        candidate: MemoryCandidate,
        preflight: &MemoryOperationPreflight,
        receipt: MemoryOperationReceipt,
    ) -> Result<MemoryOperationReceipt, MemoryApiError>;

    /// Search only the authenticated owner's active items at the requested generation.
    fn search(
        &self,
        capability: &MemoryOwnerCapability,
        request: &MemorySearchRequest,
    ) -> Result<MemorySearchResult, MemoryApiError>;

    /// List one stable page of the authenticated owner's active items.
    fn list(
        &self,
        capability: &MemoryOwnerCapability,
        request: &MemoryListRequest,
    ) -> Result<MemoryListResult, MemoryApiError>;

    /// Return the authenticated Owner's current storage generation for a fresh list session.
    /// Backends that cannot read durable generation state fail closed by default.
    fn current_generation(
        &self,
        _capability: &MemoryOwnerCapability,
    ) -> Result<u64, MemoryApiError> {
        Err(MemoryApiError::Storage)
    }

    /// Record deletion intent/tombstone before acknowledging the deletion request.
    fn delete(
        &mut self,
        capability: &MemoryOwnerCapability,
        memory_id: &str,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError>;

    /// Install a durable conversation-source tombstone and remove all matching rows.
    fn delete_source(
        &mut self,
        _capability: &MemoryOwnerCapability,
        _conversation_binding: [u8; 32],
        _source_generation: u64,
        _tombstone_generation: u64,
        _operation_id: &str,
    ) -> Result<u64, MemoryApiError> {
        Err(MemoryApiError::Storage)
    }

    /// Atomically tombstone all Owner rows and advance the Owner generation.
    fn forget_owner(
        &mut self,
        capability: &MemoryOwnerCapability,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError>;
}

/// Purpose-enforcing facade over a host-supplied Memory backend.
pub struct MemoryApi<B> {
    backend: B,
}

impl<B: MemoryBackend> MemoryApi<B> {
    /// Wrap the caller-owned backend; constructing this facade activates no storage.
    pub fn new(backend: B) -> Self {
        Self { backend }
    }

    /// Register/update an item with an idempotent operation receipt.
    pub fn register(
        &mut self,
        capability: MemoryOwnerCapability,
        candidate: MemoryCandidate,
        preflight: &MemoryOperationPreflight,
        receipt: MemoryOperationReceipt,
    ) -> Result<MemoryOperationReceipt, MemoryApiError> {
        capability.require(MemoryAuthorizationPurpose::MemoryRegister)?;
        if !preflight.covers_candidate(capability.owner_id(), &candidate)
            || receipt.identity_digest() != preflight.identity().as_bytes()
            || receipt.lineage_digest() != preflight.lineage_identity().as_bytes()
            || receipt.source_generation() != preflight.source_generation()
            || receipt.contract_version() != preflight.contract_version()
        {
            return Err(MemoryApiError::ReceiptMismatch);
        }
        let expected_receipt = receipt.clone();
        let returned_receipt = self
            .backend
            .register(&capability, candidate, preflight, receipt)?;
        if returned_receipt != expected_receipt {
            return Err(MemoryApiError::ReceiptMismatch);
        }
        Ok(returned_receipt)
    }

    /// Retrieve a bounded, generation-fenced page for the authenticated owner.
    pub fn search(
        &self,
        capability: MemoryOwnerCapability,
        request: &MemorySearchRequest,
    ) -> Result<MemorySearchResult, MemoryApiError> {
        capability.require(MemoryAuthorizationPurpose::MemorySearch)?;
        let result = self.backend.search(&capability, request)?;
        if result.generation != request.generation() {
            return Err(MemoryApiError::StaleGeneration);
        }
        if result.candidates.len() > usize::from(request.limit()) {
            return Err(MemoryApiError::InvalidRequest);
        }
        if result
            .candidates
            .iter()
            .any(|candidate| !candidate.is_bound_to(capability.owner_id()))
        {
            return Err(MemoryApiError::Unauthorized);
        }
        if (!result.metadata.is_empty() && result.metadata.len() != result.candidates.len())
            || result
                .metadata
                .iter()
                .zip(&result.candidates)
                .any(|(metadata, candidate)| metadata.memory_id() != candidate.memory_id())
        {
            return Err(MemoryApiError::InvalidRequest);
        }
        Ok(result)
    }

    /// List a stable, bounded page for owner-authorized Memory management.
    pub fn list(
        &self,
        capability: MemoryOwnerCapability,
        request: &MemoryListRequest,
    ) -> Result<MemoryListResult, MemoryApiError> {
        capability.require(MemoryAuthorizationPurpose::MemoryList)?;
        let result = self.backend.list(&capability, request)?;
        if result.generation != request.generation() {
            return Err(MemoryApiError::StaleGeneration);
        }
        if result
            .candidates
            .iter()
            .any(|candidate| !candidate.is_bound_to(capability.owner_id()))
        {
            return Err(MemoryApiError::Unauthorized);
        }
        if result.candidates.len() > usize::from(request.limit())
            || result.candidates.iter().any(|candidate| {
                request
                    .after_memory_id()
                    .is_some_and(|cursor| candidate.memory_id() <= cursor)
            })
            || result
                .candidates
                .windows(2)
                .any(|pair| pair[0].memory_id() >= pair[1].memory_id())
            || result.next_cursor.as_deref().is_some_and(|cursor| {
                result.candidates.len() != usize::from(request.limit())
                    || result
                        .candidates
                        .last()
                        .is_none_or(|last| last.memory_id() != cursor)
            })
        {
            return Err(MemoryApiError::InvalidRequest);
        }
        Ok(result)
    }

    /// Read current Owner storage generation before constructing a list/search request.
    /// This requires the same fresh Owner authentication as listing Memory.
    pub fn current_generation(
        &self,
        capability: MemoryOwnerCapability,
    ) -> Result<u64, MemoryApiError> {
        capability.require(MemoryAuthorizationPurpose::MemoryList)?;
        let generation = self.backend.current_generation(&capability)?;
        if generation == 0 {
            return Err(MemoryApiError::StaleGeneration);
        }
        Ok(generation)
    }

    /// Delete one item; backend must durably fence stale extraction before success.
    pub fn delete(
        &mut self,
        capability: MemoryOwnerCapability,
        memory_id: &str,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError> {
        capability.require(MemoryAuthorizationPurpose::MemoryDelete)?;
        if !valid_identifier(memory_id) || expected_generation == 0 {
            return Err(MemoryApiError::InvalidRequest);
        }
        let next_generation = expected_generation
            .checked_add(1)
            .ok_or(MemoryApiError::StaleGeneration)?;
        let generation = self
            .backend
            .delete(&capability, memory_id, expected_generation)?;
        if generation != next_generation {
            return Err(MemoryApiError::StaleGeneration);
        }
        Ok(generation)
    }

    /// Delete all Memory derived from one conversation after durably installing its Room
    /// generation fence. The source binding is hashed before it crosses the backend boundary;
    /// the raw conversation reference is never stored by protected storage.
    pub fn delete_source(
        &mut self,
        capability: MemoryOwnerCapability,
        conversation_id: &str,
        source_generation: u64,
        tombstone_generation: u64,
        operation_id: &str,
    ) -> Result<u64, MemoryApiError> {
        capability.require(MemoryAuthorizationPurpose::MemorySourceDelete)?;
        if !valid_identifier(conversation_id)
            || !valid_identifier(operation_id)
            || tombstone_generation <= source_generation
        {
            return Err(MemoryApiError::InvalidRequest);
        }
        let conversation_binding =
            hash_conversation_binding(capability.owner_id(), conversation_id);
        let generation = self.backend.delete_source(
            &capability,
            conversation_binding,
            source_generation,
            tombstone_generation,
            operation_id,
        )?;
        if generation == 0 {
            return Err(MemoryApiError::StaleGeneration);
        }
        Ok(generation)
    }

    /// Forget all Memory for this Owner after advancing a durable generation fence.
    pub fn forget(
        &mut self,
        capability: MemoryOwnerCapability,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError> {
        capability.require(MemoryAuthorizationPurpose::MemoryForget)?;
        if expected_generation == 0 {
            return Err(MemoryApiError::InvalidRequest);
        }
        let next_generation = expected_generation
            .checked_add(1)
            .ok_or(MemoryApiError::StaleGeneration)?;
        let generation = self
            .backend
            .forget_owner(&capability, expected_generation)?;
        if generation != next_generation {
            return Err(MemoryApiError::StaleGeneration);
        }
        Ok(generation)
    }
}

impl fmt::Debug for MemoryOwnerCapability {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("MemoryOwnerCapability([REDACTED])")
    }
}

fn valid_identifier(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= MAX_IDENTIFIER_BYTES
        && value
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
}

fn add_field(digest: &mut Sha256, tag: u8, value: &[u8]) {
    digest.update([tag]);
    digest.update((value.len() as u16).to_be_bytes());
    digest.update(value);
}

fn hash_owner(owner: &str) -> [u8; 32] {
    let mut digest = Sha256::new();
    digest.update(OWNER_DOMAIN);
    add_field(&mut digest, 1, owner.as_bytes());
    digest.finalize().into()
}

fn hash_conversation_binding(owner: &str, conversation: &str) -> [u8; 32] {
    let mut digest = Sha256::new();
    digest.update(CONVERSATION_DOMAIN);
    add_field(&mut digest, 1, owner.as_bytes());
    add_field(&mut digest, 2, conversation.as_bytes());
    digest.finalize().into()
}

fn hash_source_reference(owner: &str, conversation: &str, message: &str) -> [u8; 32] {
    let mut digest = Sha256::new();
    digest.update(SOURCE_DOMAIN);
    for (index, field) in [owner, conversation, message].iter().enumerate() {
        add_field(&mut digest, index as u8 + 1, field.as_bytes());
    }
    digest.finalize().into()
}

pub(crate) fn extracted_candidate_id(
    owner: &str,
    generation: u64,
    sources: &[MemorySourceMetadata],
    ordinal: usize,
) -> Option<String> {
    if generation == 0 || assess_memory_source_lineage(sources).is_err() {
        return None;
    }
    let owner_binding = hash_owner(owner);
    let mut references = sources
        .iter()
        .map(|source| {
            (source.owner_binding == owner_binding).then_some((
                source.conversation_binding,
                source.source_reference,
                source.classification,
                source.origin,
            ))
        })
        .collect::<Option<Vec<_>>>()?;
    references.sort_unstable_by_key(|(conversation, reference, _, _)| (*conversation, *reference));
    if references.windows(2).any(|pair| pair[0].1 == pair[1].1) {
        return None;
    }
    let lineage = hash_lineage(owner, generation, &references);
    let mut encoded = String::with_capacity(64);
    for byte in lineage.as_bytes() {
        use fmt::Write as _;
        write!(&mut encoded, "{byte:02x}").ok()?;
    }
    Some(format!("memory-{encoded}-{ordinal}"))
}

fn hash_lineage(
    owner: &str,
    generation: u64,
    references: &[([u8; 32], [u8; 32], DataClass, MemorySourceOrigin)],
) -> MemoryLineageIdentity {
    let mut digest = Sha256::new();
    digest.update(LINEAGE_DOMAIN);
    add_field(&mut digest, 1, owner.as_bytes());
    add_field(&mut digest, 2, &generation.to_be_bytes());
    for (conversation_binding, source_reference, classification, origin) in references {
        add_field(&mut digest, 3, conversation_binding);
        add_field(&mut digest, 4, source_reference);
        let class_tag = match classification {
            DataClass::Public => 1,
            DataClass::Personal => 2,
            DataClass::Private => 3,
            DataClass::Secret => 4,
            DataClass::Credential => 5,
        };
        let origin_tag = match origin {
            MemorySourceOrigin::UserAuthored => 1,
            MemorySourceOrigin::ModelOutput => 2,
            MemorySourceOrigin::GoogleOrigin => 3,
            MemorySourceOrigin::Unknown => 4,
        };
        add_field(&mut digest, 5, &[class_tag]);
        add_field(&mut digest, 6, &[origin_tag]);
    }
    MemoryLineageIdentity(digest.finalize().into())
}

/// A stable digest over a length-delimited Memory source tuple.
///
/// This digest can correlate operations and must be treated as sensitive
/// metadata. Its debug representation deliberately does not print the digest.
#[derive(Clone, Copy, Eq, PartialEq, Hash)]
pub struct MemoryOperationIdentity([u8; 32]);

/// Stable digest of a canonical, owner-bound source-reference set.
///
/// The digest is correlatable metadata and must not be logged by default.
#[derive(Clone, Copy, Eq, PartialEq, Hash)]
pub struct MemoryLineageIdentity([u8; 32]);

/// Validation failure without any source value or user content.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryOperationIdentityError {
    /// An identifier was empty, too long, or not in the canonical ASCII grammar.
    InvalidIdentifier,
    /// A zero extraction contract version is reserved and cannot be admitted.
    InvalidVersion,
}

impl fmt::Display for MemoryOperationIdentityError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str(match self {
            Self::InvalidIdentifier => "invalid memory operation identifier",
            Self::InvalidVersion => "invalid memory operation contract version",
        })
    }
}

impl std::error::Error for MemoryOperationIdentityError {}

impl MemoryOperationIdentity {
    /// Derive the stable identity for one owner-scoped completed Chat turn.
    ///
    /// Identifiers are opaque canonical ASCII references, not authenticated
    /// capabilities. Callers must not pass plaintext messages or credentials.
    /// This function alone does not validate owner authority or source state.
    ///
    /// # Errors
    /// Returns an error if any reference is empty, exceeds 128 bytes, contains
    /// characters outside `[A-Za-z0-9_-]`, or if `contract_version` is zero.
    pub fn new(
        owner: &str,
        conversation: &str,
        user_message: &str,
        assistant_message: &str,
        generation: u64,
        contract_version: u32,
    ) -> Result<Self, MemoryOperationIdentityError> {
        let fields = [owner, conversation, user_message, assistant_message];
        if fields.iter().any(|field| !valid_identifier(field)) {
            return Err(MemoryOperationIdentityError::InvalidIdentifier);
        }
        if contract_version == 0 {
            return Err(MemoryOperationIdentityError::InvalidVersion);
        }
        let mut digest = Sha256::new();
        digest.update(DOMAIN);
        for (index, field) in fields.iter().enumerate() {
            // The validated maximum is 128, so both casts are bounded.
            digest.update([index as u8 + 1]);
            digest.update((field.len() as u16).to_be_bytes());
            digest.update(field.as_bytes());
        }
        digest.update(generation.to_be_bytes());
        digest.update(contract_version.to_be_bytes());
        Ok(Self(digest.finalize().into()))
    }

    /// Raw stable bytes for an authenticated durable receipt or database key.
    /// Treat the value as correlatable metadata; do not log it by default.
    pub fn as_bytes(&self) -> &[u8; 32] {
        &self.0
    }
}

impl fmt::Debug for MemoryOperationIdentity {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("MemoryOperationIdentity([REDACTED])")
    }
}

impl MemoryLineageIdentity {
    /// Raw digest bytes for binding a durable receipt to a verified source set.
    /// Treat as correlatable metadata; do not log it by default.
    pub fn as_bytes(&self) -> &[u8; 32] {
        &self.0
    }
}

impl fmt::Debug for MemoryLineageIdentity {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("MemoryLineageIdentity([REDACTED])")
    }
}

/// Opaque operation and lineage reference to persist with an extraction receipt.
/// This is a content-free contract value, not proof that the caller authenticated its source.
#[derive(Clone, Eq, PartialEq)]
pub struct MemoryOperationReceipt {
    operation_id: String,
    identity_digest: [u8; 32],
    lineage_digest: [u8; 32],
    source_generation: u64,
    owner_generation: u64,
    contract_version: u32,
}

/// Content-free validation errors for a Memory operation receipt.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryOperationReceiptError {
    /// Operation reference was not a bounded canonical identifier.
    InvalidOperationId,
    /// Source generation, owner generation, or contract version was zero.
    InvalidVersion,
    /// Identity or lineage digest was absent.
    EmptyDigest,
}

impl MemoryOperationReceipt {
    /// Construct a receipt after the caller has verified and preflighted the complete source.
    /// The caller must persist all fields atomically with the Memory admission.
    pub fn new(
        operation_id: String,
        identity_digest: [u8; 32],
        lineage_digest: [u8; 32],
        source_generation: u64,
        owner_generation: u64,
        contract_version: u32,
    ) -> Result<Self, MemoryOperationReceiptError> {
        if !valid_identifier(&operation_id) {
            return Err(MemoryOperationReceiptError::InvalidOperationId);
        }
        if source_generation == 0 || owner_generation == 0 || contract_version == 0 {
            return Err(MemoryOperationReceiptError::InvalidVersion);
        }
        if identity_digest == [0; 32] || lineage_digest == [0; 32] {
            return Err(MemoryOperationReceiptError::EmptyDigest);
        }
        Ok(Self {
            operation_id,
            identity_digest,
            lineage_digest,
            source_generation,
            owner_generation,
            contract_version,
        })
    }

    /// Opaque, stable reference to the committed operation.
    pub fn operation_id(&self) -> &str {
        &self.operation_id
    }
    /// Digest of the typed operation identity set.
    pub fn identity_digest(&self) -> &[u8; 32] {
        &self.identity_digest
    }
    /// Digest of the verified source lineage.
    pub fn lineage_digest(&self) -> &[u8; 32] {
        &self.lineage_digest
    }
    /// Source generation bound to the operation.
    pub fn source_generation(&self) -> u64 {
        self.source_generation
    }
    /// Durable Owner-storage generation captured by the host before this operation.
    /// It is distinct from the source conversation generation.
    pub fn owner_generation(&self) -> u64 {
        self.owner_generation
    }
    /// Extraction contract version bound to the operation.
    pub fn contract_version(&self) -> u32 {
        self.contract_version
    }
}

impl fmt::Debug for MemoryOperationReceipt {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("MemoryOperationReceipt([REDACTED])")
    }
}

/// Generic retained-memory category, independent of source phrasing or language.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryKind {
    /// Short-lived working fact.
    Working,
    /// Event or episodic fact.
    Episodic,
    /// Generalized semantic fact.
    Semantic,
    /// Owner preference.
    Preference,
}

impl MemoryKind {
    /// ADR-0043 storage retention class for this candidate kind.
    pub const fn retention_kind(self) -> MemoryRetentionKind {
        match self {
            Self::Working => MemoryRetentionKind::Working,
            Self::Episodic => MemoryRetentionKind::Episodic,
            Self::Semantic => MemoryRetentionKind::Semantic,
            Self::Preference => MemoryRetentionKind::Preference,
        }
    }
}

/// Content-free candidate validation failure.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryCandidateError {
    /// Candidate reference was not canonical and bounded.
    InvalidIdentifier,
    /// Candidate body was empty or contained only whitespace.
    InvalidBody,
    /// Candidate exceeded the ADR-0043 accepted 4,096 UTF-8-byte body ceiling.
    BodyTooLarge,
    /// Candidate has no eligible source lineage or uses a disallowed class/origin.
    IneligibleProvenance,
}

/// Generic candidate supplied to the Memory registration contract.
///
/// This value is not authenticated, admitted, persisted, or suitable for model
/// context by itself. A host must validate source records, obtain a matching
/// purpose-bound capability, and atomically persist its receipt and lineage.
#[derive(Clone, Eq, PartialEq)]
pub struct MemoryCandidate {
    memory_id: String,
    body: String,
    kind: MemoryKind,
    provenance: Vec<MemorySourceMetadata>,
    classification: DataClass,
}

impl MemoryCandidate {
    /// Validate a generic candidate and compute its conservative class from sources.
    pub fn new(
        memory_id: String,
        body: String,
        kind: MemoryKind,
        provenance: Vec<MemorySourceMetadata>,
    ) -> Result<Self, MemoryCandidateError> {
        if !valid_identifier(&memory_id) {
            return Err(MemoryCandidateError::InvalidIdentifier);
        }
        if body.trim().is_empty() {
            return Err(MemoryCandidateError::InvalidBody);
        }
        if body.len() > 4096 {
            return Err(MemoryCandidateError::BodyTooLarge);
        }
        let classification = assess_memory_source_lineage(&provenance)
            .map_err(|_| MemoryCandidateError::IneligibleProvenance)?;
        Ok(Self {
            memory_id,
            body,
            kind,
            provenance,
            classification,
        })
    }

    /// Opaque candidate identity.
    pub fn memory_id(&self) -> &str {
        &self.memory_id
    }
    /// Candidate text; callers must preserve its classification and provenance.
    pub fn body(&self) -> &str {
        &self.body
    }
    /// Semantic retention category.
    pub fn kind(&self) -> MemoryKind {
        self.kind
    }
    /// Conservative maximum source classification.
    pub fn classification(&self) -> DataClass {
        self.classification
    }
    /// Immutable source attribution asserted by the caller and requiring host validation.
    pub fn provenance(&self) -> &[MemorySourceMetadata] {
        &self.provenance
    }

    pub(crate) fn is_bound_to(&self, owner_id: &str) -> bool {
        let binding = hash_owner(owner_id);
        self.provenance
            .iter()
            .all(|source| source.owner_binding == binding)
    }
}

impl fmt::Debug for MemoryCandidate {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("MemoryCandidate")
            .field("memory_id", &"[REDACTED]")
            .field("body", &"[REDACTED]")
            .field("kind", &self.kind)
            .field("provenance", &self.provenance)
            .field("classification", &self.classification)
            .finish()
    }
}

/// Reported origin of one source. This value is metadata, not authentication.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemorySourceOrigin {
    /// Text authored by the user, after trusted host verification.
    UserAuthored,
    /// Model-generated output. Excluded by this initial conservative policy.
    ModelOutput,
    /// Google-origin content; no automatic Memory admission is authorized.
    GoogleOrigin,
    /// Source attribution is absent or unverified.
    Unknown,
}

/// Caller-supplied metadata. The host must independently verify its truth and
/// bind it to an authenticated owner and the actual durable source before use.
/// An unknown classification cannot be represented by the frozen `DataClass`;
/// the host must reject it rather than coerce it to an eligible class.
#[derive(Clone, Copy, Eq, PartialEq)]
pub struct MemorySourceMetadata {
    owner_binding: [u8; 32],
    conversation_binding: [u8; 32],
    source_reference: [u8; 32],
    classification: DataClass,
    origin: MemorySourceOrigin,
}

impl MemorySourceMetadata {
    /// Build a content-free, owner-bound source reference from canonical durable IDs.
    /// This records caller assertions only; it does not authenticate or verify them.
    pub fn new(
        owner: &str,
        conversation: &str,
        message: &str,
        classification: DataClass,
        origin: MemorySourceOrigin,
    ) -> Result<Self, MemorySourceError> {
        if !valid_identifier(owner) || !valid_identifier(conversation) || !valid_identifier(message)
        {
            return Err(MemorySourceError::InvalidReference);
        }
        Ok(Self {
            owner_binding: hash_owner(owner),
            conversation_binding: hash_conversation_binding(owner, conversation),
            source_reference: hash_source_reference(owner, conversation, message),
            classification,
            origin,
        })
    }

    pub(crate) fn from_persisted_hashes(
        owner_binding: [u8; 32],
        conversation_binding: [u8; 32],
        source_reference: [u8; 32],
        classification: DataClass,
        origin: MemorySourceOrigin,
    ) -> Result<Self, MemorySourceError> {
        if owner_binding == [0; 32]
            || conversation_binding == [0; 32]
            || source_reference == [0; 32]
        {
            return Err(MemorySourceError::InvalidReference);
        }
        Ok(Self {
            owner_binding,
            conversation_binding,
            source_reference,
            classification,
            origin,
        })
    }

    pub(crate) fn owner_binding(&self) -> &[u8; 32] {
        &self.owner_binding
    }

    pub(crate) fn conversation_binding(&self) -> &[u8; 32] {
        &self.conversation_binding
    }

    pub(crate) fn source_reference(&self) -> &[u8; 32] {
        &self.source_reference
    }

    pub(crate) fn classification(&self) -> DataClass {
        self.classification
    }

    pub(crate) fn origin(&self) -> MemorySourceOrigin {
        self.origin
    }
}

impl fmt::Debug for MemorySourceMetadata {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("MemorySourceMetadata")
            .field("classification", &self.classification)
            .field("origin", &self.origin)
            .field("owner_binding", &"[REDACTED]")
            .field("conversation_binding", &"[REDACTED]")
            .field("source_reference", &"[REDACTED]")
            .finish()
    }
}

/// Content-free rejection reason for a proposed Memory source lineage.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemorySourceError {
    /// Lineage was empty or exceeded the bounded contract size.
    InvalidLineage,
    /// A source reference was not a canonical bounded identifier.
    InvalidReference,
    /// A source reference did not bind to the operation's owner.
    OwnerMismatch,
    /// A source reference appeared more than once in one lineage.
    DuplicateSource,
    /// At least one source was not eligible for this conservative policy.
    Ineligible,
}

impl fmt::Display for MemorySourceError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str(match self {
            Self::InvalidLineage => "invalid memory source lineage",
            Self::InvalidReference => "invalid memory source reference",
            Self::OwnerMismatch => "memory source owner mismatch",
            Self::DuplicateSource => "duplicate memory source reference",
            Self::Ineligible => "memory source is not eligible",
        })
    }
}

impl std::error::Error for MemorySourceError {}

/// Assess a bounded, already verified source lineage without reading content.
///
/// This conservative first policy permits only user-authored PUBLIC/PERSONAL
/// sources; it rejects an entire mixed lineage if any source is ineligible.
/// It does not prove origin, authorize an owner, grant storage/egress, invoke an
/// extractor, or activate Memory. Production authority must be checked by a
/// separate host boundary. The 64-source ceiling is an implementation bound,
/// not an Owner-approved retention or capacity guarantee.
///
/// # Errors
/// Returns an error for empty or oversized lineage, or for any source outside
/// the conservative origin/classification allowlist.
pub fn assess_memory_source_lineage(
    sources: &[MemorySourceMetadata],
) -> Result<DataClass, MemorySourceError> {
    if sources.is_empty() || sources.len() > 64 {
        return Err(MemorySourceError::InvalidLineage);
    }
    let mut classification = DataClass::Public;
    for source in sources {
        if source.origin != MemorySourceOrigin::UserAuthored
            || !matches!(
                source.classification,
                DataClass::Public | DataClass::Personal
            )
        {
            return Err(MemorySourceError::Ineligible);
        }
        classification = DataClass::compose(classification, source.classification);
    }
    Ok(classification)
}

/// Content-free result of validating a Memory operation's identity tuple and
/// supplied source metadata. This is deliberately not an admission capability:
/// callers must separately authenticate the owner and verify that the metadata
/// describes the actual durable Chat rows before extraction, storage, retrieval,
/// or dispatch.
#[derive(Clone, Eq, PartialEq)]
pub struct MemoryOperationPreflight {
    identity: MemoryOperationIdentity,
    lineage_identity: MemoryLineageIdentity,
    classification: DataClass,
    source_generation: u64,
    contract_version: u32,
    source_metadata: Vec<MemorySourceMetadata>,
}

impl MemoryOperationPreflight {
    /// Stable operation identity. Treat as sensitive correlatable metadata.
    pub fn identity(&self) -> MemoryOperationIdentity {
        self.identity
    }

    /// Stable digest of the canonical, owner-bound source-reference set.
    pub fn lineage_identity(&self) -> MemoryLineageIdentity {
        self.lineage_identity
    }

    /// Digest binding the entire preflight to its canonical Owner identity.
    /// Treat it as correlatable metadata; never log it by default.
    pub fn owner_binding_digest(&self) -> [u8; 32] {
        *self.source_metadata[0].owner_binding()
    }

    /// Conservative maximum sensitivity of the supplied eligible lineage.
    pub fn classification(&self) -> DataClass {
        self.classification
    }

    /// Generation represented in the operation identity and lineage.
    pub fn source_generation(&self) -> u64 {
        self.source_generation
    }

    /// Extractor contract version represented in the operation identity.
    pub fn contract_version(&self) -> u32 {
        self.contract_version
    }

    fn covers_candidate(&self, owner_id: &str, candidate: &MemoryCandidate) -> bool {
        let owner_binding = hash_owner(owner_id);
        self.source_metadata
            .iter()
            .all(|source| source.owner_binding == owner_binding)
            && candidate
                .provenance
                .iter()
                .all(|candidate_source| self.source_metadata.contains(candidate_source))
    }
}

impl fmt::Debug for MemoryOperationPreflight {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("MemoryOperationPreflight")
            .field("identity", &self.identity)
            .field("lineage_identity", &self.lineage_identity)
            .field("classification", &self.classification)
            .field("source_generation", &self.source_generation)
            .field("contract_version", &self.contract_version)
            .field("source_count", &self.source_metadata.len())
            .finish()
    }
}

/// Content-free validation error; it never contains identifiers or source text.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryPreflightError {
    /// Operation identity references or contract version are invalid.
    Identity(MemoryOperationIdentityError),
    /// Source lineage is empty, oversized, or outside the conservative policy.
    Source(MemorySourceError),
}

impl fmt::Display for MemoryPreflightError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str(match self {
            Self::Identity(_) => "invalid memory operation identity",
            Self::Source(_) => "memory source lineage is not eligible",
        })
    }
}

impl std::error::Error for MemoryPreflightError {}

/// Validate an owner-scoped operation tuple and a bounded, caller-verified
/// source lineage without reading content or activating any Memory subsystem.
///
/// This pure preflight does **not** authenticate `owner`, prove that identifiers
/// refer to durable records, establish that the supplied metadata is true,
/// authorize extraction/storage, or grant egress. A trusted host must do each of
/// those independently before using the result. No default host authority is
/// provided.
pub fn preflight_memory_operation(
    owner: &str,
    conversation: &str,
    user_message: &str,
    assistant_message: &str,
    generation: u64,
    contract_version: u32,
    sources: &[MemorySourceMetadata],
) -> Result<MemoryOperationPreflight, MemoryPreflightError> {
    let identity = MemoryOperationIdentity::new(
        owner,
        conversation,
        user_message,
        assistant_message,
        generation,
        contract_version,
    )
    .map_err(MemoryPreflightError::Identity)?;
    let classification =
        assess_memory_source_lineage(sources).map_err(MemoryPreflightError::Source)?;
    let owner_binding = hash_owner(owner);
    let mut references = sources
        .iter()
        .map(|source| {
            if source.owner_binding != owner_binding {
                return Err(MemorySourceError::OwnerMismatch);
            }
            Ok((
                source.conversation_binding,
                source.source_reference,
                source.classification,
                source.origin,
            ))
        })
        .collect::<Result<Vec<_>, _>>()
        .map_err(MemoryPreflightError::Source)?;
    references.sort_unstable_by_key(|(conversation, source_reference, _, _)| {
        (*conversation, *source_reference)
    });
    if references.windows(2).any(|pair| pair[0].1 == pair[1].1) {
        return Err(MemoryPreflightError::Source(
            MemorySourceError::DuplicateSource,
        ));
    }
    let lineage_identity = hash_lineage(owner, generation, &references);
    Ok(MemoryOperationPreflight {
        identity,
        lineage_identity,
        classification,
        source_generation: generation,
        contract_version,
        source_metadata: sources.to_vec(),
    })
}

#[cfg(test)]
#[path = "memory_process_death_tests.rs"]
mod process_death_tests;

#[cfg(test)]
mod search_request_tests {
    use super::{MemoryApiError, MemorySearchRequest};

    #[test]
    fn search_request_limit_matches_the_shared_memory_page_ceiling() {
        assert!(MemorySearchRequest::new("q".into(), 1, 1).is_ok());
        assert!(MemorySearchRequest::new("q".into(), 1, 1000).is_ok());
        for limit in [0, 1001, u16::MAX] {
            assert_eq!(
                MemorySearchRequest::new("q".into(), 1, limit).unwrap_err(),
                MemoryApiError::InvalidRequest,
            );
        }
    }
}
