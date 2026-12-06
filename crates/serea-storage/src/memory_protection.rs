//! Disabled-by-default contract for encrypted Memory envelopes and bounded retention.
//!
//! This module intentionally defines ports and validation only. It supplies no
//! cipher, key custody, platform protection, SQLite schema, or production backend.

/// Accepted ADR-0043 retention categories.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryRetentionKind {
    /// Working facts: seven days from creation.
    Working,
    /// Episodic facts: ninety days from creation.
    Episodic,
    /// Semantic facts: 365 days from creation.
    Semantic,
    /// Owner preferences: 365 days from creation.
    Preference,
}

impl MemoryRetentionKind {
    /// ADR-0043 base retention duration in days, never renewed by retrieval.
    pub const fn retention_days(self) -> u16 {
        match self {
            Self::Working => 7,
            Self::Episodic => 90,
            Self::Semantic | Self::Preference => 365,
        }
    }

    /// Compute immutable expiry from creation time; retrieval never renews it.
    pub fn expiry_from_creation_ms(self, created_at_ms: u64) -> Option<u64> {
        created_at_ms.checked_add(u64::from(self.retention_days()) * 86_400_000)
    }
}

/// ADR-0043 V1 active-memory resource ceilings.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct MemoryResourcePolicy {
    /// Maximum active items per Owner.
    max_active_items: usize,
    /// Maximum UTF-8 bytes per item body.
    max_body_bytes: usize,
    /// Maximum aggregate active body bytes per Owner.
    max_total_body_bytes: usize,
    /// Maximum logical full-text source bytes per Owner.
    max_logical_fts_source_bytes: usize,
    max_extraction_starts_per_utc_day: usize,
    max_concurrent_extractions: usize,
}

impl MemoryResourcePolicy {
    /// Accepted bounded V1 limits recorded in ADR-0043.
    pub const ADR_0043_V1: Self = Self {
        max_active_items: 1_000,
        max_body_bytes: 4_096,
        max_total_body_bytes: 4 * 1_024 * 1_024,
        max_logical_fts_source_bytes: 8 * 1_024 * 1_024,
        max_extraction_starts_per_utc_day: 20,
        max_concurrent_extractions: 1,
    };

    /// Maximum active rows per Owner.
    pub const fn max_active_items(self) -> usize {
        self.max_active_items
    }
    /// Maximum one body size in UTF-8 bytes.
    pub const fn max_body_bytes(self) -> usize {
        self.max_body_bytes
    }
    /// Maximum aggregate active body bytes per Owner.
    pub const fn max_total_body_bytes(self) -> usize {
        self.max_total_body_bytes
    }
    /// Maximum logical FTS source bytes per Owner.
    pub const fn max_logical_fts_source_bytes(self) -> usize {
        self.max_logical_fts_source_bytes
    }

    /// Maximum extraction starts per UTC day.
    pub const fn max_extraction_starts_per_utc_day(self) -> usize {
        self.max_extraction_starts_per_utc_day
    }
    /// Maximum concurrent extractions per Owner.
    pub const fn max_concurrent_extractions(self) -> usize {
        self.max_concurrent_extractions
    }

    /// Check logical full-text source bytes against the per-Owner hard ceiling.
    pub fn admits_fts_source(self, aggregate_source_bytes: usize) -> bool {
        aggregate_source_bytes <= self.max_logical_fts_source_bytes
    }

    /// Check daily extraction starts and concurrent Owner lease ceilings.
    pub fn admits_extraction(self, starts_today: usize, active_extractions: usize) -> bool {
        starts_today < self.max_extraction_starts_per_utc_day
            && active_extractions < self.max_concurrent_extractions
    }

    /// Check one proposed item against immutable policy values.
    pub fn admits_body(
        self,
        body_bytes: usize,
        active_items: usize,
        active_body_bytes: usize,
    ) -> bool {
        body_bytes > 0
            && body_bytes <= self.max_body_bytes
            && active_items < self.max_active_items
            && active_body_bytes
                .checked_add(body_bytes)
                .is_some_and(|total| total <= self.max_total_body_bytes)
    }
}

/// Opaque ciphertext row suitable for handing to a protected storage port.
#[derive(Clone, Eq, PartialEq)]
pub struct EncryptedMemoryEnvelope {
    key_version: u32,
    nonce: Vec<u8>,
    ciphertext: Vec<u8>,
    associated_data_digest: [u8; 32],
    retention_kind: MemoryRetentionKind,
    created_at_ms: u64,
    expires_at_ms: u64,
}

impl EncryptedMemoryEnvelope {
    /// Validate cipher output before persistence. This validates structure only,
    /// not cryptographic strength or authenticated-encryption correctness.
    pub fn new(
        key_version: u32,
        nonce: Vec<u8>,
        ciphertext: Vec<u8>,
        associated_data_digest: [u8; 32],
        retention_kind: MemoryRetentionKind,
        created_at_ms: u64,
    ) -> Result<Self, MemoryProtectionError> {
        if key_version == 0 || nonce.is_empty() || nonce.len() > 64 || ciphertext.is_empty() {
            return Err(MemoryProtectionError::InvalidEnvelope);
        }
        if associated_data_digest.iter().all(|byte| *byte == 0) {
            return Err(MemoryProtectionError::InvalidEnvelope);
        }
        let expires_at_ms = retention_kind
            .expiry_from_creation_ms(created_at_ms)
            .ok_or(MemoryProtectionError::InvalidEnvelope)?;
        Ok(Self {
            key_version,
            nonce,
            ciphertext,
            associated_data_digest,
            retention_kind,
            created_at_ms,
            expires_at_ms,
        })
    }

    /// Opaque key-version identifier; not a key.
    pub fn key_version(&self) -> u32 {
        self.key_version
    }
    /// Cipher nonce/IV, not secret.
    pub fn nonce(&self) -> &[u8] {
        &self.nonce
    }
    /// Ciphertext only; plaintext is never represented in this envelope type.
    pub fn ciphertext(&self) -> &[u8] {
        &self.ciphertext
    }
    /// Digest of canonical external associated data.
    pub fn associated_data_digest(&self) -> &[u8; 32] {
        &self.associated_data_digest
    }
    /// Retention class captured once at creation.
    pub fn retention_kind(&self) -> MemoryRetentionKind {
        self.retention_kind
    }
    /// Immutable creation time in epoch milliseconds.
    pub fn created_at_ms(&self) -> u64 {
        self.created_at_ms
    }
    /// Immutable expiry from creation; reads must not renew it.
    pub fn expires_at_ms(&self) -> u64 {
        self.expires_at_ms
    }
}

impl std::fmt::Debug for EncryptedMemoryEnvelope {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("EncryptedMemoryEnvelope([CIPHERTEXT REDACTED])")
    }
}

/// Persisted row including the generation used in its associated-data binding.
/// Owner-wide generations may advance after unrelated deletions; callers need
/// this original generation to authenticate an unchanged surviving envelope.
#[derive(Clone, Eq, PartialEq)]
pub struct StoredMemoryEnvelope {
    record_generation: u64,
    envelope: EncryptedMemoryEnvelope,
}

impl StoredMemoryEnvelope {
    /// Construct a stored row projection. This does not authenticate the row.
    pub fn new(
        record_generation: u64,
        envelope: EncryptedMemoryEnvelope,
    ) -> Result<Self, MemoryProtectionError> {
        if record_generation == 0 {
            return Err(MemoryProtectionError::InvalidEnvelope);
        }
        Ok(Self {
            record_generation,
            envelope,
        })
    }

    /// Generation used when the envelope's associated data was sealed.
    pub fn record_generation(&self) -> u64 {
        self.record_generation
    }
    /// Opaque ciphertext envelope.
    pub fn envelope(&self) -> &EncryptedMemoryEnvelope {
        &self.envelope
    }
}

impl std::fmt::Debug for StoredMemoryEnvelope {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("StoredMemoryEnvelope([CIPHERTEXT REDACTED])")
    }
}

/// One opaque stored item and its associated-data generation.
#[derive(Clone, Eq, PartialEq)]
pub struct StoredMemoryRecord {
    memory_id: String,
    stored: StoredMemoryEnvelope,
}

impl StoredMemoryRecord {
    /// Construct a record projection returned by a protected-store adapter.
    pub fn new(
        memory_id: String,
        stored: StoredMemoryEnvelope,
    ) -> Result<Self, MemoryProtectionError> {
        if memory_id.is_empty()
            || memory_id.len() > 128
            || !memory_id
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
        {
            return Err(MemoryProtectionError::InvalidRequest);
        }
        Ok(Self { memory_id, stored })
    }

    /// Opaque stable item identifier; do not log or display without user review.
    pub fn memory_id(&self) -> &str {
        &self.memory_id
    }
    /// Stored envelope and the generation used in its authenticated data.
    pub fn record(&self) -> &StoredMemoryEnvelope {
        &self.stored
    }
}

impl std::fmt::Debug for StoredMemoryRecord {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("StoredMemoryRecord([IDENTITY AND CIPHERTEXT REDACTED])")
    }
}

/// Content-free protected-memory contract failure.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryProtectionError {
    /// Envelope fields or required metadata were invalid.
    InvalidEnvelope,
    /// Capacity reservation identity or requested logical accounting was invalid.
    InvalidReservation,
    /// Read/list request bounds or identifiers were invalid.
    InvalidRequest,
    /// Key material was unavailable, revoked, or an unsupported version.
    KeyUnavailable,
    /// Cipher rejected authentication or failed closed.
    CipherFailure,
    /// Storage failed unexpectedly and no state change is acknowledged.
    StorageFailure,
    /// Transactional admission reached an ADR-0043 hard ceiling.
    CapacityExceeded,
    /// Extraction start quota or single-concurrency owner limit was reached.
    ExtractionLimit,
    /// Explicit UTC day or retention cutoff moved backwards relative to persisted time.
    ClockRollback,
    /// Operation was fenced by an active deletion or generation change.
    StaleGeneration,
}

/// Platform-neutral key handle. Implementations must keep actual key bytes
/// inside the platform/key-provider boundary and must never serialize them.
pub trait MemoryKeyProvider {
    /// An opaque, non-loggable handle whose implementation must redact Debug.
    type KeyHandle;

    /// Select the active key version for a new synthetic or platform-controlled write.
    fn current_key_version(&self, owner_binding: &[u8; 32]) -> Result<u32, MemoryProtectionError>;

    /// Obtain an Owner-scoped key version for an explicit synthetic/test or
    /// platform-controlled purpose. Missing keys fail closed; no silent reset.
    fn key_for_owner(
        &self,
        owner_binding: &[u8; 32],
        key_version: u32,
    ) -> Result<Self::KeyHandle, MemoryProtectionError>;
}

/// Authenticated encryption port. Implementations must bind owner/item/generation,
/// classification, retention kind, and immutable creation-time metadata as associated
/// data; validate the envelope's associated-data digest; and reject tampering before
/// returning plaintext. The selected algorithm remains an explicit host decision.
pub trait MemoryCipher<K> {
    /// Seal plaintext under the opaque key handle and canonical associated data.
    /// The returned digest must commit to exactly these associated-data bytes.
    fn seal(
        &self,
        key: &K,
        associated_data: &[u8],
        plaintext: &[u8],
    ) -> Result<EncryptedMemoryEnvelope, MemoryProtectionError>;

    /// Authenticate and open one envelope. Verify AAD, metadata digest, nonce,
    /// key version, and tag before returning bytes; never return unauthenticated data.
    fn open(
        &self,
        key: &K,
        associated_data: &[u8],
        envelope: &EncryptedMemoryEnvelope,
    ) -> Result<Vec<u8>, MemoryProtectionError>;
}

/// Stable, content-free identity and accounting request for a transactional
/// storage reservation. Constructing this value is not authorization: storage
/// must durably admit it and revalidate it when committing the ciphertext.
#[derive(Clone, Eq, PartialEq)]
pub struct MemoryCapacityReservation {
    owner_binding: [u8; 32],
    reservation_id: String,
    memory_id: String,
    generation: u64,
    body_bytes: usize,
    logical_fts_source_bytes: usize,
}

impl MemoryCapacityReservation {
    /// Create a bounded reservation request. `reservation_id` must be stable
    /// across retries so a storage implementation can recover admission after a
    /// process restart; it must reject reuse with different bound values.
    pub fn new(
        owner_binding: [u8; 32],
        reservation_id: String,
        memory_id: String,
        generation: u64,
        body_bytes: usize,
        logical_fts_source_bytes: usize,
    ) -> Result<Self, MemoryProtectionError> {
        fn valid_identifier(value: &str) -> bool {
            !value.is_empty()
                && value.len() <= 128
                && value
                    .bytes()
                    .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
        }
        let policy = MemoryResourcePolicy::ADR_0043_V1;
        if owner_binding.iter().all(|byte| *byte == 0)
            || !valid_identifier(&reservation_id)
            || !valid_identifier(&memory_id)
            || generation == 0
            || body_bytes == 0
            || body_bytes > policy.max_body_bytes()
            || logical_fts_source_bytes > policy.max_logical_fts_source_bytes()
        {
            return Err(MemoryProtectionError::InvalidReservation);
        }
        Ok(Self {
            owner_binding,
            reservation_id,
            memory_id,
            generation,
            body_bytes,
            logical_fts_source_bytes,
        })
    }

    /// Opaque owner binding used for durable quota scoping.
    pub fn owner_binding(&self) -> &[u8; 32] {
        &self.owner_binding
    }
    /// Stable idempotency key; not an authorization capability.
    pub fn reservation_id(&self) -> &str {
        &self.reservation_id
    }
    /// Item identity whose capacity is reserved.
    pub fn memory_id(&self) -> &str {
        &self.memory_id
    }
    /// Expected source generation fenced by the storage transaction.
    pub fn generation(&self) -> u64 {
        self.generation
    }
    /// Logical UTF-8 body size to account on commit.
    pub fn body_bytes(&self) -> usize {
        self.body_bytes
    }
    /// Logical full-text source size to account on commit.
    pub fn logical_fts_source_bytes(&self) -> usize {
        self.logical_fts_source_bytes
    }
}

impl std::fmt::Debug for MemoryCapacityReservation {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("MemoryCapacityReservation([IDENTITY REDACTED])")
    }
}

/// Durable conversation-source deletion barrier. The conversation binding and operation ID are
/// correlatable and are deliberately redacted from Debug output.
#[derive(Clone, Eq, PartialEq)]
pub struct MemorySourceTombstone {
    owner_binding: [u8; 32],
    conversation_binding: [u8; 32],
    source_generation: u64,
    tombstone_generation: u64,
    operation_id: String,
    state: MemorySourceTombstoneState,
    result_owner_generation: Option<u64>,
}

/// Persistent state of a source-scoped tombstone operation.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemorySourceTombstoneState {
    /// Durable barrier installed; cleanup may need to be resumed after process death.
    Pending,
    /// All existing matching memory rows have been tombstoned.
    Complete,
}

impl MemorySourceTombstone {
    /// Validate the content-free deletion identity loaded from protected storage.
    pub fn new(
        owner_binding: [u8; 32],
        conversation_binding: [u8; 32],
        source_generation: u64,
        tombstone_generation: u64,
        operation_id: String,
        state: MemorySourceTombstoneState,
        result_owner_generation: Option<u64>,
    ) -> Result<Self, MemoryProtectionError> {
        let valid_id = |value: &str| {
            !value.is_empty()
                && value.len() <= 128
                && value
                    .bytes()
                    .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
        };
        if owner_binding.iter().all(|byte| *byte == 0)
            || conversation_binding.iter().all(|byte| *byte == 0)
            || tombstone_generation <= source_generation
            || !valid_id(&operation_id)
            || (state == MemorySourceTombstoneState::Pending && result_owner_generation.is_some())
            || (state == MemorySourceTombstoneState::Complete
                && result_owner_generation.is_none_or(|generation| generation == 0))
        {
            return Err(MemoryProtectionError::InvalidRequest);
        }
        Ok(Self {
            owner_binding,
            conversation_binding,
            source_generation,
            tombstone_generation,
            operation_id,
            state,
            result_owner_generation,
        })
    }

    /// Authenticated Owner storage scope.
    pub fn owner_binding(&self) -> &[u8; 32] {
        &self.owner_binding
    }
    /// Opaque conversation binding, never a plain conversation ID.
    pub fn conversation_binding(&self) -> &[u8; 32] {
        &self.conversation_binding
    }
    /// Room generation whose source rows are fenced by this deletion.
    pub fn source_generation(&self) -> u64 {
        self.source_generation
    }
    /// Room generation advanced by the deletion intent.
    pub fn tombstone_generation(&self) -> u64 {
        self.tombstone_generation
    }
    /// Content-free idempotency key for cross-store reconciliation.
    pub fn operation_id(&self) -> &str {
        &self.operation_id
    }
    /// Current durable reconciliation state.
    pub fn state(&self) -> MemorySourceTombstoneState {
        self.state
    }
    /// Owner storage generation returned by a completed deletion, if any.
    pub fn result_owner_generation(&self) -> Option<u64> {
        self.result_owner_generation
    }
}

impl std::fmt::Debug for MemorySourceTombstone {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("MemorySourceTombstone([IDENTITY REDACTED])")
    }
}

/// Durability boundary for encrypted blobs and tombstone/generation metadata.
/// Implementations must never persist candidate plaintext or key material.
pub trait ProtectedMemoryStorage {
    /// Durably reserve capacity under the current owner accounting. This is an
    /// idempotent request keyed by `reservation_id`; replays with different
    /// owner/item/generation/size fields must fail closed. The implementation
    /// enforces all `MemoryResourcePolicy::ADR_0043_V1` limits rather than
    /// trusting caller-supplied totals, and persists the reservation so a caller
    /// can re-submit the same request after process death.
    fn reserve_capacity(
        &mut self,
        reservation: MemoryCapacityReservation,
    ) -> Result<MemoryCapacityReservation, MemoryProtectionError>;

    /// Release only the exact matching durable reservation after a definite
    /// pre-commit failure. Missing/mismatched reservations fail closed.
    fn release_capacity(
        &mut self,
        reservation: &MemoryCapacityReservation,
    ) -> Result<(), MemoryProtectionError>;

    /// Atomically admit one extraction start under daily quota and owner lease.
    fn reserve_extraction(
        &mut self,
        owner_binding: [u8; 32],
        utc_day_ordinal: u32,
        lease_id: &str,
    ) -> Result<(), MemoryProtectionError>;

    /// Release only the matching extraction lease; preserve daily start count.
    fn release_extraction(
        &mut self,
        owner_binding: [u8; 32],
        lease_id: &str,
    ) -> Result<(), MemoryProtectionError>;

    /// Atomically store ciphertext and consume the exact durable reservation.
    /// The backend must compare every reservation field, verify the generation,
    /// and account the replacement item atomically with the envelope write.
    fn put(
        &mut self,
        reservation: &MemoryCapacityReservation,
        envelope: EncryptedMemoryEnvelope,
    ) -> Result<(), MemoryProtectionError>;

    /// Atomically admit an envelope only if none of its opaque source bindings has a durable
    /// deletion barrier. Implementations without this capability fail closed.
    fn put_with_source_fences(
        &mut self,
        reservation: &MemoryCapacityReservation,
        envelope: EncryptedMemoryEnvelope,
        source_bindings: &[[u8; 32]],
    ) -> Result<(), MemoryProtectionError> {
        if source_bindings.is_empty() {
            self.put(reservation, envelope)
        } else {
            Err(MemoryProtectionError::StaleGeneration)
        }
    }

    /// Install or replay the exact content-free Room source-deletion intent.
    fn begin_source_tombstone(
        &mut self,
        _owner_binding: [u8; 32],
        _conversation_binding: [u8; 32],
        _source_generation: u64,
        _tombstone_generation: u64,
        _operation_id: &str,
    ) -> Result<MemorySourceTombstone, MemoryProtectionError> {
        Err(MemoryProtectionError::StorageFailure)
    }

    /// Read durable source-deletion barriers for one authenticated Owner.
    fn source_tombstones(
        &self,
        _owner_binding: [u8; 32],
    ) -> Result<Vec<MemorySourceTombstone>, MemoryProtectionError> {
        Err(MemoryProtectionError::StorageFailure)
    }

    /// Finish the exact pending source-deletion operation after all matching records are fenced.
    fn complete_source_tombstone(
        &mut self,
        _owner_binding: [u8; 32],
        _conversation_binding: [u8; 32],
        _operation_id: &str,
        _result_owner_generation: u64,
    ) -> Result<MemorySourceTombstone, MemoryProtectionError> {
        Err(MemoryProtectionError::StorageFailure)
    }

    /// Return the current durable Owner generation, defaulting to the initial generation 1.
    fn current_generation(&self, owner_binding: [u8; 32]) -> Result<u64, MemoryProtectionError>;

    /// Read an active envelope only if its owner generation matches and its
    /// immutable retention deadline is later than the explicit caller cutoff.
    /// Passing time explicitly keeps tests deterministic and prevents ambient
    /// clock use in storage.
    fn get(
        &self,
        owner_binding: [u8; 32],
        memory_id: &str,
        generation: u64,
        time_cutoff_ms: u64,
    ) -> Result<Option<StoredMemoryEnvelope>, MemoryProtectionError>;

    /// Return one bounded stable page of active owner records after an optional
    /// opaque cursor. Enforce owner generation and explicit retention cutoff;
    /// each row preserves its original associated-data generation.
    fn list_active(
        &self,
        owner_binding: [u8; 32],
        generation: u64,
        time_cutoff_ms: u64,
        after_memory_id: Option<&str>,
        limit: u16,
    ) -> Result<Vec<StoredMemoryRecord>, MemoryProtectionError>;

    /// Durably fence a deletion before acknowledgement; repeated calls are idempotent.
    fn tombstone(
        &mut self,
        owner_binding: [u8; 32],
        memory_id: &str,
        expected_generation: u64,
    ) -> Result<u64, MemoryProtectionError>;

    /// Forget all active rows for one owner and advance the generation atomically.
    fn forget_owner(
        &mut self,
        owner_binding: [u8; 32],
        expected_generation: u64,
    ) -> Result<u64, MemoryProtectionError>;

    /// Tombstone expired records from immutable creation deadlines before retrieval.
    /// The operation must advance affected owner generations and never reveal IDs.
    fn expire_due(&mut self, time_cutoff_ms: u64) -> Result<usize, MemoryProtectionError>;

    /// Reconcile interrupted writes/deletions before serving reads.
    fn recover(&mut self) -> Result<(), MemoryProtectionError>;
}

#[cfg(test)]
mod tests {
    use super::*;
    use sha2::{Digest, Sha256};

    struct TestKey([u8; 32]);
    impl std::fmt::Debug for TestKey {
        fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            f.write_str("TestKey([REDACTED])")
        }
    }

    struct TestKeyProvider;
    impl MemoryKeyProvider for TestKeyProvider {
        type KeyHandle = TestKey;
        fn current_key_version(
            &self,
            _owner_binding: &[u8; 32],
        ) -> Result<u32, MemoryProtectionError> {
            Ok(1)
        }
        fn key_for_owner(
            &self,
            owner_binding: &[u8; 32],
            key_version: u32,
        ) -> Result<Self::KeyHandle, MemoryProtectionError> {
            let mut material = *owner_binding;
            material[0] ^= key_version as u8;
            Ok(TestKey(material))
        }
    }

    // Insecure XOR test double only. Never use as a cipher or promote to runtime.
    struct TestOnlyInsecureCipher;
    impl MemoryCipher<TestKey> for TestOnlyInsecureCipher {
        fn seal(
            &self,
            key: &TestKey,
            associated_data: &[u8],
            plaintext: &[u8],
        ) -> Result<EncryptedMemoryEnvelope, MemoryProtectionError> {
            let ciphertext = plaintext
                .iter()
                .enumerate()
                .map(|(index, byte)| byte ^ key.0[index % key.0.len()])
                .collect();
            EncryptedMemoryEnvelope::new(
                1,
                vec![7; 12],
                ciphertext,
                Sha256::digest(associated_data).into(),
                MemoryRetentionKind::Episodic,
                1_000,
            )
        }

        fn open(
            &self,
            key: &TestKey,
            associated_data: &[u8],
            envelope: &EncryptedMemoryEnvelope,
        ) -> Result<Vec<u8>, MemoryProtectionError> {
            let associated_data_digest: [u8; 32] = Sha256::digest(associated_data).into();
            if &associated_data_digest != envelope.associated_data_digest() {
                return Err(MemoryProtectionError::CipherFailure);
            }
            Ok(envelope
                .ciphertext
                .iter()
                .enumerate()
                .map(|(index, byte)| byte ^ key.0[index % key.0.len()])
                .collect())
        }
    }

    #[test]
    fn capacity_reservation_binds_owner_item_generation_and_bounded_accounting() {
        let owner = [9; 32];
        let reservation = MemoryCapacityReservation::new(
            owner,
            "reserve-123".into(),
            "memory-456".into(),
            7,
            128,
            512,
        )
        .unwrap();
        assert_eq!(reservation.owner_binding(), &owner);
        assert_eq!(reservation.reservation_id(), "reserve-123");
        assert_eq!(reservation.memory_id(), "memory-456");
        assert_eq!(reservation.generation(), 7);
        assert_eq!(reservation.body_bytes(), 128);
        assert_eq!(reservation.logical_fts_source_bytes(), 512);
        assert!(!format!("{reservation:?}").contains("reserve-123"));

        for (reservation_id, memory_id, generation, body_bytes, fts_bytes) in [
            ("", "memory-456", 7, 1, 0),
            ("reserve-123", "", 7, 1, 0),
            ("reserve-123", "memory-456", 0, 1, 0),
            ("reserve-123", "memory-456", 7, 0, 0),
            ("reserve-123", "memory-456", 7, 4097, 0),
            ("reserve-123", "memory-456", 7, 1, 8 * 1024 * 1024 + 1),
            ("bad/id", "memory-456", 7, 1, 0),
        ] {
            assert_eq!(
                MemoryCapacityReservation::new(
                    owner,
                    reservation_id.into(),
                    memory_id.into(),
                    generation,
                    body_bytes,
                    fts_bytes,
                ),
                Err(MemoryProtectionError::InvalidReservation),
            );
        }
    }

    #[test]
    fn synthetic_key_cipher_port_round_trips_and_rejects_changed_associated_data() {
        let provider = TestKeyProvider;
        let cipher = TestOnlyInsecureCipher;
        let owner = [5; 32];
        let key = provider.key_for_owner(&owner, 1).unwrap();
        let aad = b"owner/item/generation/class/retention/created";
        let sealed = cipher.seal(&key, aad, b"synthetic plaintext only").unwrap();
        assert!(!format!("{key:?}").contains("5, 5"));
        assert_eq!(
            cipher.open(&key, aad, &sealed).unwrap(),
            b"synthetic plaintext only"
        );
        assert_eq!(
            cipher.open(&key, b"different owner", &sealed),
            Err(MemoryProtectionError::CipherFailure),
        );
    }

    #[test]
    fn accepted_retention_and_capacity_limits_are_explicit_and_fail_closed() {
        assert_eq!(MemoryRetentionKind::Working.retention_days(), 7);
        assert_eq!(MemoryRetentionKind::Episodic.retention_days(), 90);
        assert_eq!(MemoryRetentionKind::Semantic.retention_days(), 365);
        assert_eq!(MemoryRetentionKind::Preference.retention_days(), 365);
        assert_eq!(
            MemoryRetentionKind::Working.expiry_from_creation_ms(0),
            Some(7 * 86_400_000)
        );
        assert_eq!(
            MemoryRetentionKind::Preference.expiry_from_creation_ms(u64::MAX),
            None
        );
        let policy = MemoryResourcePolicy::ADR_0043_V1;
        assert_eq!(policy.max_active_items(), 1_000);
        assert_eq!(policy.max_body_bytes(), 4_096);
        assert_eq!(policy.max_total_body_bytes(), 4 * 1024 * 1024);
        assert_eq!(policy.max_logical_fts_source_bytes(), 8 * 1024 * 1024);
        assert_eq!(policy.max_extraction_starts_per_utc_day(), 20);
        assert_eq!(policy.max_concurrent_extractions(), 1);
        assert!(policy.admits_body(4096, 999, 4 * 1024 * 1024 - 4096));
        assert!(!policy.admits_body(4097, 1, 0));
        assert!(!policy.admits_body(1, 1000, 0));
        assert!(!policy.admits_body(1, 1, 4 * 1024 * 1024));
        assert!(!policy.admits_body(0, 1, 0));
        assert!(policy.admits_fts_source(8 * 1024 * 1024));
        assert!(!policy.admits_fts_source(8 * 1024 * 1024 + 1));
        assert!(policy.admits_extraction(19, 0));
        assert!(!policy.admits_extraction(20, 0));
        assert!(!policy.admits_extraction(0, 1));
    }

    #[test]
    fn malformed_or_unbound_ciphertext_envelopes_fail_closed_and_debug_redacts() {
        assert_eq!(
            EncryptedMemoryEnvelope::new(
                0,
                vec![1],
                vec![2],
                [3; 32],
                MemoryRetentionKind::Episodic,
                1000,
            ),
            Err(MemoryProtectionError::InvalidEnvelope),
        );
        assert_eq!(
            EncryptedMemoryEnvelope::new(
                1,
                vec![],
                vec![2],
                [3; 32],
                MemoryRetentionKind::Episodic,
                1000,
            ),
            Err(MemoryProtectionError::InvalidEnvelope),
        );
        assert_eq!(
            EncryptedMemoryEnvelope::new(
                1,
                vec![1],
                vec![2],
                [0; 32],
                MemoryRetentionKind::Episodic,
                1000,
            ),
            Err(MemoryProtectionError::InvalidEnvelope),
        );
        assert_eq!(
            EncryptedMemoryEnvelope::new(
                1,
                vec![1],
                vec![2],
                [3; 32],
                MemoryRetentionKind::Working,
                u64::MAX,
            ),
            Err(MemoryProtectionError::InvalidEnvelope),
        );
        let envelope = EncryptedMemoryEnvelope::new(
            1,
            vec![1, 2],
            b"synthetic-ciphertext".to_vec(),
            [3; 32],
            MemoryRetentionKind::Episodic,
            1000,
        )
        .unwrap();
        assert_eq!(envelope.created_at_ms(), 1000);
        assert_eq!(envelope.expires_at_ms(), 1000 + 90 * 86_400_000);
        assert!(!format!("{envelope:?}").contains("synthetic-ciphertext"));
        assert_eq!(envelope.ciphertext(), b"synthetic-ciphertext");
    }
}
