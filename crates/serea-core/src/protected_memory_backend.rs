//! Adapter from the purpose-bound generic Memory API to the protected storage ports.
//!
//! The adapter owns no production key service, cipher, authenticator, or ambient clock.

use crate::memory_contract::{
    MAX_MEMORY_PAGE_SIZE, MemoryApiError, MemoryBackend, MemoryCandidate, MemoryKind,
    MemoryListRequest, MemoryListResult, MemoryOperationPreflight, MemoryOperationReceipt,
    MemoryOwnerCapability, MemoryRecordMetadata, MemorySearchRequest, MemorySearchResult,
    MemorySourceMetadata, MemorySourceOrigin,
};
use serea_protocol::DataClass;
use serea_storage::{
    MemoryCapacityReservation, MemoryCipher, MemoryKeyProvider, MemoryProtectionError,
    MemoryRetentionKind, MemorySourceTombstone, MemorySourceTombstoneState, ProtectedMemoryStorage,
    StoredMemoryRecord,
};
use sha2::{Digest, Sha256};
use std::sync::Mutex;

const RECORD_MAGIC: &[u8; 4] = b"SMR1";
const AAD_DOMAIN: &[u8] = b"serea.memory.envelope.v1\0";
const MAX_RECORD_BYTES: usize = 16 * 1024;

/// Explicit time source for retention and encrypted record creation.
pub trait MemoryClock {
    /// Current UTC epoch milliseconds; a rollback is rejected by protected storage.
    fn now_ms(&self) -> u64;
}

/// Formal Memory API backend using only caller-supplied protected storage and crypto ports.
pub struct ProtectedMemoryBackend<S, K, C, T> {
    storage: Mutex<S>,
    recovery_complete: Mutex<bool>,
    keys: K,
    cipher: C,
    clock: T,
}

impl<S, K, C, T> ProtectedMemoryBackend<S, K, C, T>
where
    S: ProtectedMemoryStorage,
    K: MemoryKeyProvider,
    C: MemoryCipher<K::KeyHandle>,
    T: MemoryClock,
{
    /// Construct a backend without activating any production storage or authority.
    pub fn new(storage: S, keys: K, cipher: C, clock: T) -> Self {
        Self {
            storage: Mutex::new(storage),
            recovery_complete: Mutex::new(false),
            keys,
            cipher,
            clock,
        }
    }

    fn recover_source_tombstone(
        storage: &mut S,
        keys: &K,
        cipher: &C,
        capability: &MemoryOwnerCapability,
        tombstone: &MemorySourceTombstone,
        now: u64,
    ) -> Result<u64, MemoryApiError> {
        let owner = capability.owner_binding();
        let mut cursor: Option<String> = None;
        let mut current_generation = storage
            .current_generation(owner)
            .map_err(map_storage_error)?;
        loop {
            let rows = match storage.list_active(
                owner,
                current_generation,
                now,
                cursor.as_deref(),
                MAX_MEMORY_PAGE_SIZE,
            ) {
                Ok(rows) => rows,
                Err(MemoryProtectionError::StaleGeneration) => {
                    current_generation = storage
                        .current_generation(owner)
                        .map_err(map_storage_error)?;
                    cursor = None;
                    continue;
                }
                Err(error) => return Err(map_storage_error(error)),
            };
            if rows.is_empty() {
                break;
            }
            let page_len = rows.len();
            let mut restart_from_beginning = false;
            for row in rows {
                cursor = Some(row.memory_id().to_owned());
                let (candidate, _) = Self::open_record(keys, cipher, capability, &row)?;
                if !candidate
                    .provenance()
                    .iter()
                    .any(|source| source.conversation_binding() == tombstone.conversation_binding())
                {
                    continue;
                }
                current_generation = storage
                    .current_generation(owner)
                    .map_err(map_storage_error)?;
                match storage.tombstone(owner, row.memory_id(), current_generation) {
                    Ok(_) => {}
                    Err(MemoryProtectionError::StaleGeneration) => {
                        let latest_generation = storage
                            .current_generation(owner)
                            .map_err(map_storage_error)?;
                        if storage
                            .get(owner, row.memory_id(), latest_generation, now)
                            .map_err(map_storage_error)?
                            .is_some()
                        {
                            cursor = None;
                            restart_from_beginning = true;
                            break;
                        }
                    }
                    Err(error) => return Err(map_storage_error(error)),
                }
            }
            if restart_from_beginning {
                current_generation = storage
                    .current_generation(owner)
                    .map_err(map_storage_error)?;
                continue;
            }
            if page_len < usize::from(MAX_MEMORY_PAGE_SIZE) {
                break;
            }
            current_generation = storage
                .current_generation(owner)
                .map_err(map_storage_error)?;
        }
        storage.current_generation(owner).map_err(map_storage_error)
    }

    /// Run storage-wide crash recovery once, before this backend can hold live leases.
    fn ensure_storage_recovered(&self) -> Result<(), MemoryApiError> {
        let mut recovery_complete = self
            .recovery_complete
            .lock()
            .map_err(|_| MemoryApiError::Storage)?;
        if *recovery_complete {
            return Ok(());
        }
        self.storage
            .lock()
            .map_err(|_| MemoryApiError::Storage)?
            .recover()
            .map_err(map_storage_error)?;
        *recovery_complete = true;
        Ok(())
    }

    fn recover_pending_source_tombstones(
        storage: &mut S,
        keys: &K,
        cipher: &C,
        capability: &MemoryOwnerCapability,
        now: u64,
    ) -> Result<(), MemoryApiError> {
        storage.expire_due(now).map_err(map_storage_error)?;
        for tombstone in storage
            .source_tombstones(capability.owner_binding())
            .map_err(map_storage_error)?
        {
            if tombstone.state() != MemorySourceTombstoneState::Pending {
                continue;
            }
            let generation =
                Self::recover_source_tombstone(storage, keys, cipher, capability, &tombstone, now)?;
            storage
                .complete_source_tombstone(
                    *tombstone.owner_binding(),
                    *tombstone.conversation_binding(),
                    tombstone.operation_id(),
                    generation,
                )
                .map_err(map_storage_error)?;
        }
        Ok(())
    }

    fn load_page(
        &self,
        capability: &MemoryOwnerCapability,
        generation: u64,
        after_memory_id: Option<&str>,
        limit: u16,
    ) -> Result<
        Vec<(
            MemoryCandidate,
            MemoryOperationReceipt,
            MemoryRecordMetadata,
        )>,
        MemoryApiError,
    > {
        self.ensure_storage_recovered()?;
        let owner = capability.owner_binding();
        let now = self.clock.now_ms();
        let mut storage = self.storage.lock().map_err(|_| MemoryApiError::Storage)?;
        Self::recover_pending_source_tombstones(
            &mut storage,
            &self.keys,
            &self.cipher,
            capability,
            now,
        )?;
        let source_tombstones = storage
            .source_tombstones(owner)
            .map_err(map_storage_error)?;
        let rows = storage
            .list_active(owner, generation, now, after_memory_id, limit)
            .map_err(map_storage_error)?;
        rows.iter()
            .map(|row| {
                let (candidate, receipt) =
                    Self::open_record(&self.keys, &self.cipher, capability, row)?;
                if candidate.provenance().iter().any(|source| {
                    source_tombstones.iter().any(|tombstone| {
                        source.conversation_binding() == tombstone.conversation_binding()
                    })
                }) {
                    return Err(MemoryApiError::StaleGeneration);
                }
                let envelope = row.record().envelope();
                let metadata = MemoryRecordMetadata::new(
                    row.memory_id().to_owned(),
                    envelope.created_at_ms(),
                    envelope.expires_at_ms(),
                )?;
                Ok((candidate, receipt, metadata))
            })
            .collect()
    }

    fn open_record(
        keys: &K,
        cipher: &C,
        capability: &MemoryOwnerCapability,
        row: &StoredMemoryRecord,
    ) -> Result<(MemoryCandidate, MemoryOperationReceipt), MemoryApiError> {
        let owner = capability.owner_binding();
        let stored = row.record();
        let envelope = stored.envelope();
        let key = keys
            .key_for_owner(&owner, envelope.key_version())
            .map_err(map_storage_error)?;
        for class in [DataClass::Public, DataClass::Personal] {
            let aad = associated_data(EnvelopeMetadata {
                owner: &owner,
                memory_id: row.memory_id(),
                generation: stored.record_generation(),
                classification: class,
                retention: envelope.retention_kind(),
                key_version: envelope.key_version(),
                created_at_ms: envelope.created_at_ms(),
                expires_at_ms: envelope.expires_at_ms(),
            });
            if Sha256::digest(&aad).as_slice() != envelope.associated_data_digest() {
                continue;
            }
            let plaintext = cipher
                .open(&key, &aad, envelope)
                .map_err(map_storage_error)?;
            let (candidate, receipt) = decode_record(&plaintext)?;
            if candidate.memory_id() != row.memory_id()
                || candidate.classification() != class
                || candidate.kind().retention_kind() != envelope.retention_kind()
                || !candidate.is_bound_to(capability.owner_id())
                || receipt.owner_generation() != stored.record_generation()
            {
                return Err(MemoryApiError::ReceiptMismatch);
            }
            return Ok((candidate, receipt));
        }
        Err(MemoryApiError::Storage)
    }
}

impl<S, K, C, T> std::fmt::Debug for ProtectedMemoryBackend<S, K, C, T> {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("ProtectedMemoryBackend([STORAGE, KEYS, CIPHER REDACTED])")
    }
}

impl<S, K, C, T> MemoryBackend for ProtectedMemoryBackend<S, K, C, T>
where
    S: ProtectedMemoryStorage,
    K: MemoryKeyProvider,
    C: MemoryCipher<K::KeyHandle>,
    T: MemoryClock,
{
    fn register(
        &mut self,
        capability: &MemoryOwnerCapability,
        candidate: MemoryCandidate,
        preflight: &MemoryOperationPreflight,
        receipt: MemoryOperationReceipt,
    ) -> Result<MemoryOperationReceipt, MemoryApiError> {
        if receipt.source_generation() != preflight.source_generation()
            || receipt.contract_version() != preflight.contract_version()
            || !candidate.is_bound_to(capability.owner_id())
        {
            return Err(MemoryApiError::ReceiptMismatch);
        }
        self.ensure_storage_recovered()?;
        let owner = capability.owner_binding();
        let owner_generation = receipt.owner_generation();
        let now = self.clock.now_ms();
        let storage = self
            .storage
            .get_mut()
            .map_err(|_| MemoryApiError::Storage)?;
        Self::recover_pending_source_tombstones(
            storage,
            &self.keys,
            &self.cipher,
            capability,
            now,
        )?;
        if storage
            .current_generation(owner)
            .map_err(map_storage_error)?
            != owner_generation
        {
            return Err(MemoryApiError::StaleGeneration);
        }

        let source_bindings = candidate
            .provenance()
            .iter()
            .map(|source| *source.conversation_binding())
            .collect::<Vec<_>>();
        if storage
            .source_tombstones(owner)
            .map_err(map_storage_error)?
            .iter()
            .any(|tombstone| source_bindings.contains(tombstone.conversation_binding()))
        {
            return Err(MemoryApiError::StaleGeneration);
        }
        if let Some(stored) = storage
            .get(owner, candidate.memory_id(), owner_generation, now)
            .map_err(map_storage_error)?
        {
            let existing = StoredMemoryRecord::new(candidate.memory_id().to_owned(), stored)
                .map_err(map_storage_error)?;
            let (previous_candidate, previous_receipt) =
                Self::open_record(&self.keys, &self.cipher, capability, &existing)?;
            if previous_receipt.operation_id() == receipt.operation_id() {
                return if previous_candidate == candidate && previous_receipt == receipt {
                    Ok(receipt)
                } else {
                    Err(MemoryApiError::ReceiptMismatch)
                };
            }
        }

        let key_version = self
            .keys
            .current_key_version(&owner)
            .map_err(map_storage_error)?;
        if key_version == 0 {
            return Err(MemoryApiError::Storage);
        }
        let kind = candidate.kind().retention_kind();
        let aad = associated_data(EnvelopeMetadata {
            owner: &owner,
            memory_id: candidate.memory_id(),
            generation: owner_generation,
            classification: candidate.classification(),
            retention: kind,
            key_version,
            created_at_ms: now,
            expires_at_ms: kind
                .expiry_from_creation_ms(now)
                .ok_or(MemoryApiError::Storage)?,
        });
        let plaintext = encode_record(&candidate, &receipt)?;
        let key = self
            .keys
            .key_for_owner(&owner, key_version)
            .map_err(map_storage_error)?;
        let envelope = self
            .cipher
            .seal(&key, &aad, &plaintext)
            .map_err(map_storage_error)?;
        if envelope.key_version() != key_version
            || envelope.retention_kind() != kind
            || envelope.created_at_ms() != now
            || Sha256::digest(&aad).as_slice() != envelope.associated_data_digest()
        {
            return Err(MemoryApiError::Storage);
        }
        let reservation_id = reservation_id(receipt.operation_id(), candidate.memory_id());
        let bytes = candidate.body().len();
        let reservation = MemoryCapacityReservation::new(
            owner,
            reservation_id,
            candidate.memory_id().to_owned(),
            owner_generation,
            bytes,
            bytes,
        )
        .map_err(map_storage_error)?;
        storage
            .reserve_capacity(reservation.clone())
            .map_err(map_storage_error)?;
        if let Err(write_error) =
            storage.put_with_source_fences(&reservation, envelope, &source_bindings)
        {
            if write_error == MemoryProtectionError::StaleGeneration {
                return Err(MemoryApiError::StaleGeneration);
            }
            // A commit error can be outcome-unknown. Re-read and acknowledge only
            // the exact authenticated candidate and receipt that this operation owns.
            if let Some(stored) = storage
                .get(owner, candidate.memory_id(), owner_generation, now)
                .map_err(map_storage_error)?
            {
                let existing = StoredMemoryRecord::new(candidate.memory_id().to_owned(), stored)
                    .map_err(map_storage_error)?;
                let (written_candidate, written_receipt) =
                    Self::open_record(&self.keys, &self.cipher, capability, &existing)?;
                if written_candidate == candidate && written_receipt == receipt {
                    return Ok(receipt);
                }
                if written_receipt.operation_id() == receipt.operation_id() {
                    return Err(MemoryApiError::ReceiptMismatch);
                }
            }
            return Err(map_storage_error(write_error));
        }
        Ok(receipt)
    }

    fn search(
        &self,
        capability: &MemoryOwnerCapability,
        request: &MemorySearchRequest,
    ) -> Result<MemorySearchResult, MemoryApiError> {
        let mut rows = self
            .load_page(capability, request.generation(), None, MAX_MEMORY_PAGE_SIZE)?
            .into_iter()
            .map(|(candidate, _, metadata)| (candidate, metadata))
            .filter(|(candidate, _)| {
                candidate
                    .body()
                    .to_lowercase()
                    .contains(&request.query().to_lowercase())
            })
            .take(usize::from(request.limit()))
            .collect::<Vec<_>>();
        rows.sort_by(|left, right| left.0.memory_id().cmp(right.0.memory_id()));
        MemorySearchResult::new_with_metadata(
            rows.iter()
                .map(|(candidate, _)| candidate.clone())
                .collect(),
            rows.iter().map(|(_, metadata)| metadata.clone()).collect(),
            request.generation(),
        )
    }

    fn list(
        &self,
        capability: &MemoryOwnerCapability,
        request: &MemoryListRequest,
    ) -> Result<MemoryListResult, MemoryApiError> {
        let fetch_limit = request.limit().saturating_add(1).min(MAX_MEMORY_PAGE_SIZE);
        let mut rows = self.load_page(
            capability,
            request.generation(),
            request.after_memory_id(),
            fetch_limit,
        )?;
        let has_more = rows.len() > usize::from(request.limit());
        rows.truncate(usize::from(request.limit()));
        let candidates = rows
            .iter()
            .map(|(candidate, _, _)| candidate.clone())
            .collect::<Vec<_>>();
        let metadata = rows
            .iter()
            .map(|(_, _, metadata)| metadata.clone())
            .collect::<Vec<_>>();
        let next_cursor = has_more
            .then(|| {
                candidates
                    .last()
                    .map(|candidate| candidate.memory_id().to_owned())
            })
            .flatten();
        MemoryListResult::new_with_metadata(candidates, metadata, next_cursor, request.generation())
    }

    fn current_generation(
        &self,
        capability: &MemoryOwnerCapability,
    ) -> Result<u64, MemoryApiError> {
        self.ensure_storage_recovered()?;
        let mut storage = self.storage.lock().map_err(|_| MemoryApiError::Storage)?;
        Self::recover_pending_source_tombstones(
            &mut storage,
            &self.keys,
            &self.cipher,
            capability,
            self.clock.now_ms(),
        )?;
        storage
            .current_generation(capability.owner_binding())
            .map_err(map_storage_error)
    }

    fn delete(
        &mut self,
        capability: &MemoryOwnerCapability,
        memory_id: &str,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError> {
        self.ensure_storage_recovered()?;
        let storage = self
            .storage
            .get_mut()
            .map_err(|_| MemoryApiError::Storage)?;
        Self::recover_pending_source_tombstones(
            storage,
            &self.keys,
            &self.cipher,
            capability,
            self.clock.now_ms(),
        )?;
        storage
            .tombstone(capability.owner_binding(), memory_id, expected_generation)
            .map_err(map_storage_error)
    }

    fn delete_source(
        &mut self,
        capability: &MemoryOwnerCapability,
        conversation_binding: [u8; 32],
        source_generation: u64,
        tombstone_generation: u64,
        operation_id: &str,
    ) -> Result<u64, MemoryApiError> {
        self.ensure_storage_recovered()?;
        let owner = capability.owner_binding();
        let now = self.clock.now_ms();
        let storage = self
            .storage
            .get_mut()
            .map_err(|_| MemoryApiError::Storage)?;
        Self::recover_pending_source_tombstones(
            storage,
            &self.keys,
            &self.cipher,
            capability,
            now,
        )?;
        let tombstone = storage
            .begin_source_tombstone(
                owner,
                conversation_binding,
                source_generation,
                tombstone_generation,
                operation_id,
            )
            .map_err(map_storage_error)?;
        if tombstone.state() == MemorySourceTombstoneState::Complete {
            return tombstone
                .result_owner_generation()
                .ok_or(MemoryApiError::Storage);
        }
        let generation = Self::recover_source_tombstone(
            storage,
            &self.keys,
            &self.cipher,
            capability,
            &tombstone,
            now,
        )?;
        storage
            .complete_source_tombstone(
                *tombstone.owner_binding(),
                *tombstone.conversation_binding(),
                tombstone.operation_id(),
                generation,
            )
            .map_err(map_storage_error)?
            .result_owner_generation()
            .ok_or(MemoryApiError::Storage)
    }

    fn forget_owner(
        &mut self,
        capability: &MemoryOwnerCapability,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError> {
        self.ensure_storage_recovered()?;
        let storage = self
            .storage
            .get_mut()
            .map_err(|_| MemoryApiError::Storage)?;
        Self::recover_pending_source_tombstones(
            storage,
            &self.keys,
            &self.cipher,
            capability,
            self.clock.now_ms(),
        )?;
        storage
            .forget_owner(capability.owner_binding(), expected_generation)
            .map_err(map_storage_error)
    }
}

struct EnvelopeMetadata<'a> {
    owner: &'a [u8; 32],
    memory_id: &'a str,
    generation: u64,
    classification: DataClass,
    retention: MemoryRetentionKind,
    key_version: u32,
    created_at_ms: u64,
    expires_at_ms: u64,
}

fn associated_data(metadata: EnvelopeMetadata<'_>) -> Vec<u8> {
    let mut aad = Vec::with_capacity(AAD_DOMAIN.len() + 32 + metadata.memory_id.len() + 64);
    aad.extend_from_slice(AAD_DOMAIN);
    aad.extend_from_slice(metadata.owner);
    put_string(&mut aad, metadata.memory_id);
    aad.extend_from_slice(&metadata.generation.to_be_bytes());
    aad.push(classification_code(metadata.classification));
    aad.push(retention_code(metadata.retention));
    aad.extend_from_slice(&metadata.key_version.to_be_bytes());
    aad.extend_from_slice(&metadata.created_at_ms.to_be_bytes());
    aad.extend_from_slice(&metadata.expires_at_ms.to_be_bytes());
    aad
}

fn encode_record(
    candidate: &MemoryCandidate,
    receipt: &MemoryOperationReceipt,
) -> Result<Vec<u8>, MemoryApiError> {
    if candidate.provenance().is_empty() || candidate.provenance().len() > 64 {
        return Err(MemoryApiError::InvalidRequest);
    }
    let mut bytes = Vec::with_capacity(512 + candidate.body().len());
    bytes.extend_from_slice(RECORD_MAGIC);
    put_string(&mut bytes, candidate.memory_id());
    put_string(&mut bytes, candidate.body());
    bytes.push(kind_code(candidate.kind()));
    bytes.push(classification_code(candidate.classification()));
    bytes.push(candidate.provenance().len() as u8);
    for source in candidate.provenance() {
        bytes.extend_from_slice(source.owner_binding());
        bytes.extend_from_slice(source.conversation_binding());
        bytes.extend_from_slice(source.source_reference());
        bytes.push(classification_code(source.classification()));
        bytes.push(origin_code(source.origin()));
    }
    put_string(&mut bytes, receipt.operation_id());
    bytes.extend_from_slice(receipt.identity_digest());
    bytes.extend_from_slice(receipt.lineage_digest());
    bytes.extend_from_slice(&receipt.source_generation().to_be_bytes());
    bytes.extend_from_slice(&receipt.owner_generation().to_be_bytes());
    bytes.extend_from_slice(&receipt.contract_version().to_be_bytes());
    if bytes.len() > MAX_RECORD_BYTES {
        return Err(MemoryApiError::InvalidRequest);
    }
    Ok(bytes)
}

fn decode_record(
    bytes: &[u8],
) -> Result<(MemoryCandidate, MemoryOperationReceipt), MemoryApiError> {
    if bytes.len() > MAX_RECORD_BYTES || !bytes.starts_with(RECORD_MAGIC) {
        return Err(MemoryApiError::Storage);
    }
    let mut reader = RecordReader::new(&bytes[RECORD_MAGIC.len()..]);
    let memory_id = reader.string(128)?;
    let body = reader.string(4096)?;
    let kind = kind_from_code(reader.u8()?)?;
    let expected_class = classification_from_code(reader.u8()?)?;
    let source_count = usize::from(reader.u8()?);
    if source_count == 0 || source_count > 64 {
        return Err(MemoryApiError::Storage);
    }
    let mut provenance = Vec::with_capacity(source_count);
    for _ in 0..source_count {
        let owner_binding = reader.array32()?;
        let conversation_binding = reader.array32()?;
        let source_reference = reader.array32()?;
        let class = classification_from_code(reader.u8()?)?;
        let origin = origin_from_code(reader.u8()?)?;
        provenance.push(
            MemorySourceMetadata::from_persisted_hashes(
                owner_binding,
                conversation_binding,
                source_reference,
                class,
                origin,
            )
            .map_err(|_| MemoryApiError::Storage)?,
        );
    }
    let operation_id = reader.string(128)?;
    let identity_digest = reader.array32()?;
    let lineage_digest = reader.array32()?;
    let source_generation = reader.u64()?;
    let owner_generation = reader.u64()?;
    let contract_version = reader.u32()?;
    if !reader.is_finished() {
        return Err(MemoryApiError::Storage);
    }
    let candidate = MemoryCandidate::new(memory_id, body, kind, provenance)
        .map_err(|_| MemoryApiError::Storage)?;
    if candidate.classification() != expected_class {
        return Err(MemoryApiError::Storage);
    }
    let receipt = MemoryOperationReceipt::new(
        operation_id,
        identity_digest,
        lineage_digest,
        source_generation,
        owner_generation,
        contract_version,
    )
    .map_err(|_| MemoryApiError::Storage)?;
    Ok((candidate, receipt))
}

fn reservation_id(operation_id: &str, memory_id: &str) -> String {
    let mut digest = Sha256::new();
    digest.update(b"serea.memory.capacity-reservation.v1\0");
    digest.update((operation_id.len() as u16).to_be_bytes());
    digest.update(operation_id.as_bytes());
    digest.update((memory_id.len() as u16).to_be_bytes());
    digest.update(memory_id.as_bytes());
    let mut result = String::with_capacity(65);
    result.push('r');
    for byte in digest.finalize() {
        use std::fmt::Write as _;
        let _ = write!(&mut result, "{byte:02x}");
    }
    result
}

fn put_string(output: &mut Vec<u8>, value: &str) {
    output.extend_from_slice(&(value.len() as u16).to_be_bytes());
    output.extend_from_slice(value.as_bytes());
}

struct RecordReader<'a> {
    bytes: &'a [u8],
    offset: usize,
}

impl<'a> RecordReader<'a> {
    fn new(bytes: &'a [u8]) -> Self {
        Self { bytes, offset: 0 }
    }

    fn take(&mut self, count: usize) -> Result<&'a [u8], MemoryApiError> {
        let end = self
            .offset
            .checked_add(count)
            .filter(|end| *end <= self.bytes.len())
            .ok_or(MemoryApiError::Storage)?;
        let value = &self.bytes[self.offset..end];
        self.offset = end;
        Ok(value)
    }

    fn u8(&mut self) -> Result<u8, MemoryApiError> {
        Ok(self.take(1)?[0])
    }

    fn u32(&mut self) -> Result<u32, MemoryApiError> {
        Ok(u32::from_be_bytes(
            self.take(4)?
                .try_into()
                .map_err(|_| MemoryApiError::Storage)?,
        ))
    }

    fn u64(&mut self) -> Result<u64, MemoryApiError> {
        Ok(u64::from_be_bytes(
            self.take(8)?
                .try_into()
                .map_err(|_| MemoryApiError::Storage)?,
        ))
    }

    fn array32(&mut self) -> Result<[u8; 32], MemoryApiError> {
        self.take(32)?
            .try_into()
            .map_err(|_| MemoryApiError::Storage)
    }

    fn string(&mut self, max_bytes: usize) -> Result<String, MemoryApiError> {
        let len = u16::from_be_bytes(
            self.take(2)?
                .try_into()
                .map_err(|_| MemoryApiError::Storage)?,
        ) as usize;
        if len == 0 || len > max_bytes {
            return Err(MemoryApiError::Storage);
        }
        String::from_utf8(self.take(len)?.to_vec()).map_err(|_| MemoryApiError::Storage)
    }

    fn is_finished(&self) -> bool {
        self.offset == self.bytes.len()
    }
}

fn kind_code(kind: MemoryKind) -> u8 {
    match kind {
        MemoryKind::Working => 0,
        MemoryKind::Episodic => 1,
        MemoryKind::Semantic => 2,
        MemoryKind::Preference => 3,
    }
}

fn kind_from_code(code: u8) -> Result<MemoryKind, MemoryApiError> {
    match code {
        0 => Ok(MemoryKind::Working),
        1 => Ok(MemoryKind::Episodic),
        2 => Ok(MemoryKind::Semantic),
        3 => Ok(MemoryKind::Preference),
        _ => Err(MemoryApiError::Storage),
    }
}

fn classification_code(classification: DataClass) -> u8 {
    match classification {
        DataClass::Public => 0,
        DataClass::Personal => 1,
        DataClass::Private => 2,
        DataClass::Secret => 3,
        DataClass::Credential => 4,
    }
}

fn classification_from_code(code: u8) -> Result<DataClass, MemoryApiError> {
    match code {
        0 => Ok(DataClass::Public),
        1 => Ok(DataClass::Personal),
        2 => Ok(DataClass::Private),
        3 => Ok(DataClass::Secret),
        4 => Ok(DataClass::Credential),
        _ => Err(MemoryApiError::Storage),
    }
}

fn origin_code(origin: MemorySourceOrigin) -> u8 {
    match origin {
        MemorySourceOrigin::UserAuthored => 0,
        MemorySourceOrigin::ModelOutput => 1,
        MemorySourceOrigin::GoogleOrigin => 2,
        MemorySourceOrigin::Unknown => 3,
    }
}

fn origin_from_code(code: u8) -> Result<MemorySourceOrigin, MemoryApiError> {
    match code {
        0 => Ok(MemorySourceOrigin::UserAuthored),
        1 => Ok(MemorySourceOrigin::ModelOutput),
        2 => Ok(MemorySourceOrigin::GoogleOrigin),
        3 => Ok(MemorySourceOrigin::Unknown),
        _ => Err(MemoryApiError::Storage),
    }
}

fn retention_code(kind: MemoryRetentionKind) -> u8 {
    match kind {
        MemoryRetentionKind::Working => 0,
        MemoryRetentionKind::Episodic => 1,
        MemoryRetentionKind::Semantic => 2,
        MemoryRetentionKind::Preference => 3,
    }
}

fn map_storage_error(error: MemoryProtectionError) -> MemoryApiError {
    match error {
        MemoryProtectionError::InvalidEnvelope
        | MemoryProtectionError::InvalidReservation
        | MemoryProtectionError::InvalidRequest => MemoryApiError::InvalidRequest,
        MemoryProtectionError::StaleGeneration => MemoryApiError::StaleGeneration,
        _ => MemoryApiError::Storage,
    }
}

#[cfg(test)]
#[cfg(feature = "p7-memory-integration-dev")]
mod tests {
    use super::{MemoryClock, ProtectedMemoryBackend, decode_record, encode_record};
    use crate::memory_contract::{
        MemoryApi, MemoryApiError, MemoryAuthorizationError, MemoryAuthorizationPurpose,
        MemoryBackend, MemoryCandidate, MemoryKind, MemoryListRequest, MemoryOperationPreflight,
        MemoryOperationReceipt, MemoryOwnerAuthenticator, MemoryOwnerCapability,
        MemorySearchRequest, MemorySourceMetadata, MemorySourceOrigin, preflight_memory_operation,
    };
    use crate::memory_extraction::{
        MemoryExtractionSource, MemoryModelError, MemoryProposal, MemoryProposalModel,
        MemoryRelation, MemoryRelationshipModel, extract_candidates_for_owner,
        resolve_candidate_relations,
    };
    use rusqlite::{Connection, params};
    use serea_protocol::DataClass;
    use serea_storage::{
        EncryptedMemoryEnvelope, MemoryCipher, MemoryKeyProvider, MemoryProtectionError,
        MemoryRetentionKind, ProtectedMemoryStorage, SyntheticSqliteMemoryStorage,
    };
    use sha2::{Digest, Sha256};
    use std::path::PathBuf;
    use std::process::Command;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::sync::{Arc, Barrier};
    use std::thread;

    const OWNER: &str = "owner-synthetic-backend-test";
    const BODY: &str = "Synthetic owner prefers coastal walks.";
    const PROTECTED_WRITER_ENV: &str = "SEREA_PROTECTED_MEMORY_PROCESS_TEST_DB";
    static TEMP_SEQUENCE: AtomicU64 = AtomicU64::new(0);

    struct TempDb(PathBuf);

    impl TempDb {
        fn new() -> Self {
            let id = TEMP_SEQUENCE.fetch_add(1, Ordering::Relaxed);
            Self(std::env::temp_dir().join(format!(
                "serea-protected-memory-backend-{}-{id}.sqlite",
                std::process::id(),
            )))
        }

        fn path(&self) -> &PathBuf {
            &self.0
        }
    }

    impl Drop for TempDb {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(&self.0);
            let _ = std::fs::remove_file(format!("{}-wal", self.0.display()));
            let _ = std::fs::remove_file(format!("{}-shm", self.0.display()));
        }
    }

    struct SyntheticOwnerAuth;

    impl MemoryOwnerAuthenticator for SyntheticOwnerAuth {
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

    struct SyntheticKey([u8; 32]);

    impl std::fmt::Debug for SyntheticKey {
        fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            formatter.write_str("SyntheticKey([REDACTED])")
        }
    }

    struct SyntheticKeyProvider(u8);

    impl MemoryKeyProvider for SyntheticKeyProvider {
        type KeyHandle = SyntheticKey;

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
            let mut key = *owner_binding;
            key[0] ^= self.0;
            for (index, byte) in key.iter_mut().enumerate() {
                *byte ^= key_version.wrapping_add(index as u32) as u8;
            }
            Ok(SyntheticKey(key))
        }
    }

    /// Insecure test-only XOR fixture. Never use as an application cipher.
    struct SyntheticTestCipher;

    impl MemoryCipher<SyntheticKey> for SyntheticTestCipher {
        fn seal(
            &self,
            key: &SyntheticKey,
            associated_data: &[u8],
            plaintext: &[u8],
        ) -> Result<EncryptedMemoryEnvelope, MemoryProtectionError> {
            let mut ciphertext = plaintext
                .iter()
                .enumerate()
                .map(|(index, byte)| byte ^ key.0[index % key.0.len()])
                .collect::<Vec<_>>();
            let tag = test_tag(key, associated_data, &ciphertext);
            ciphertext.extend_from_slice(&tag);
            let retention_kind = match associated_data[associated_data.len() - 21] {
                0 => MemoryRetentionKind::Working,
                1 => MemoryRetentionKind::Episodic,
                2 => MemoryRetentionKind::Semantic,
                3 => MemoryRetentionKind::Preference,
                _ => return Err(MemoryProtectionError::InvalidEnvelope),
            };
            let created_at_ms = u64::from_be_bytes(
                associated_data[associated_data.len() - 16..associated_data.len() - 8]
                    .try_into()
                    .map_err(|_| MemoryProtectionError::InvalidEnvelope)?,
            );
            EncryptedMemoryEnvelope::new(
                1,
                vec![0x5a; 12],
                ciphertext,
                Sha256::digest(associated_data).into(),
                retention_kind,
                created_at_ms,
            )
        }

        fn open(
            &self,
            key: &SyntheticKey,
            associated_data: &[u8],
            envelope: &EncryptedMemoryEnvelope,
        ) -> Result<Vec<u8>, MemoryProtectionError> {
            if Sha256::digest(associated_data).as_slice() != envelope.associated_data_digest()
                || envelope.ciphertext().len() < 32
            {
                return Err(MemoryProtectionError::CipherFailure);
            }
            let split = envelope.ciphertext().len() - 32;
            let (encrypted, tag) = envelope.ciphertext().split_at(split);
            if test_tag(key, associated_data, encrypted).as_slice() != tag {
                return Err(MemoryProtectionError::CipherFailure);
            }
            Ok(encrypted
                .iter()
                .enumerate()
                .map(|(index, byte)| byte ^ key.0[index % key.0.len()])
                .collect())
        }
    }

    fn test_tag(key: &SyntheticKey, associated_data: &[u8], ciphertext: &[u8]) -> [u8; 32] {
        let mut digest = Sha256::new();
        digest.update(b"test-only-synthetic-cipher-tag-v1");
        digest.update(key.0);
        digest.update(associated_data);
        digest.update(ciphertext);
        digest.finalize().into()
    }

    fn fixture() -> (
        MemoryCandidate,
        MemoryOperationPreflight,
        MemoryOperationReceipt,
    ) {
        let source = MemorySourceMetadata::new(
            OWNER,
            "conversation-1",
            "user-message-1",
            DataClass::Personal,
            MemorySourceOrigin::UserAuthored,
        )
        .unwrap();
        let preflight = preflight_memory_operation(
            OWNER,
            "conversation-1",
            "user-message-1",
            "assistant-message-1",
            1,
            1,
            &[source],
        )
        .unwrap();
        let candidate = MemoryCandidate::new(
            "memory-coastal-walks".into(),
            BODY.into(),
            MemoryKind::Episodic,
            vec![source],
        )
        .unwrap();
        let receipt = MemoryOperationReceipt::new(
            "operation-1".into(),
            *preflight.identity().as_bytes(),
            *preflight.lineage_identity().as_bytes(),
            preflight.source_generation(),
            1,
            preflight.contract_version(),
        )
        .unwrap();
        (candidate, preflight, receipt)
    }

    fn second_fixture() -> (
        MemoryCandidate,
        MemoryOperationPreflight,
        MemoryOperationReceipt,
    ) {
        let source = MemorySourceMetadata::new(
            OWNER,
            "conversation-2",
            "user-message-2",
            DataClass::Personal,
            MemorySourceOrigin::UserAuthored,
        )
        .unwrap();
        let preflight = preflight_memory_operation(
            OWNER,
            "conversation-2",
            "user-message-2",
            "assistant-message-2",
            1,
            1,
            &[source],
        )
        .unwrap();
        let candidate = MemoryCandidate::new(
            "memory-z-park".into(),
            "Synthetic owner also enjoys coastal hikes.".into(),
            MemoryKind::Episodic,
            vec![source],
        )
        .unwrap();
        let receipt = MemoryOperationReceipt::new(
            "operation-2".into(),
            *preflight.identity().as_bytes(),
            *preflight.lineage_identity().as_bytes(),
            preflight.source_generation(),
            1,
            preflight.contract_version(),
        )
        .unwrap();
        (candidate, preflight, receipt)
    }

    fn capability(purpose: MemoryAuthorizationPurpose) -> MemoryOwnerCapability {
        MemoryOwnerCapability::authorize(&SyntheticOwnerAuth, OWNER, purpose).unwrap()
    }

    struct ForeignOwnerAuth;

    impl MemoryOwnerAuthenticator for ForeignOwnerAuth {
        fn authenticate_owner(
            &self,
            owner_id: &str,
            _purpose: MemoryAuthorizationPurpose,
        ) -> Result<(), MemoryAuthorizationError> {
            (owner_id == "owner-synthetic-foreign")
                .then_some(())
                .ok_or(MemoryAuthorizationError::Denied)
        }
    }

    fn foreign_capability(purpose: MemoryAuthorizationPurpose) -> MemoryOwnerCapability {
        MemoryOwnerCapability::authorize(&ForeignOwnerAuth, "owner-synthetic-foreign", purpose)
            .unwrap()
    }

    #[derive(Clone)]
    struct SyntheticClock(Arc<AtomicU64>);

    impl SyntheticClock {
        fn at(now_ms: u64) -> Self {
            Self(Arc::new(AtomicU64::new(now_ms)))
        }
    }

    impl MemoryClock for SyntheticClock {
        fn now_ms(&self) -> u64 {
            self.0.load(Ordering::SeqCst)
        }
    }

    type TestBackend = ProtectedMemoryBackend<
        SyntheticSqliteMemoryStorage,
        SyntheticKeyProvider,
        SyntheticTestCipher,
        SyntheticClock,
    >;

    fn backend(path: &PathBuf) -> TestBackend {
        backend_with_key_and_clock(path, 0, SyntheticClock::at(1_000))
    }

    fn backend_with_key_and_clock(
        path: &PathBuf,
        key_salt: u8,
        clock: SyntheticClock,
    ) -> TestBackend {
        ProtectedMemoryBackend::new(
            SyntheticSqliteMemoryStorage::open(path).unwrap(),
            SyntheticKeyProvider(key_salt),
            SyntheticTestCipher,
            clock,
        )
    }

    #[derive(Clone)]
    struct PreparedSyntheticCandidate {
        candidate: MemoryCandidate,
        preflight: MemoryOperationPreflight,
        receipt: MemoryOperationReceipt,
    }

    struct GenericSyntheticProposalModel;

    impl MemoryProposalModel for GenericSyntheticProposalModel {
        fn propose(
            &self,
            sources: &[MemoryExtractionSource],
        ) -> Result<Vec<MemoryProposal>, MemoryModelError> {
            Ok(sources
                .iter()
                .enumerate()
                .map(|(index, source)| {
                    MemoryProposal::new(
                        source
                            .text()
                            .split_whitespace()
                            .take(16)
                            .collect::<Vec<_>>()
                            .join(" "),
                        MemoryKind::Semantic,
                        vec![index],
                    )
                })
                .collect())
        }
    }

    fn extracted_synthetic_candidates() -> Vec<PreparedSyntheticCandidate> {
        let sources = [
            (
                "conversation-rainy-day",
                "message-tea-preference",
                "assistant-tea-summary",
                "I prefer cedar tea while reading after rain.",
            ),
            (
                "conversation-river-workshop",
                "message-workshop-location",
                "assistant-workshop-summary",
                "My workshop occupies a small shed beside the eastern river.",
            ),
        ];
        let extraction_sources = sources
            .iter()
            .map(|(conversation, message, _, text)| {
                MemoryExtractionSource::new(
                    OWNER,
                    conversation,
                    message,
                    DataClass::Personal,
                    MemorySourceOrigin::UserAuthored,
                    (*text).into(),
                )
                .unwrap()
            })
            .collect::<Vec<_>>();
        let candidates = extract_candidates_for_owner(
            &SyntheticOwnerAuth,
            OWNER,
            &GenericSyntheticProposalModel,
            &extraction_sources,
            1,
        )
        .unwrap();
        assert_eq!(candidates.len(), sources.len());
        sources
            .iter()
            .zip(candidates)
            .map(
                |((conversation, user_message, assistant_message, _), candidate)| {
                    let preflight = preflight_memory_operation(
                        OWNER,
                        conversation,
                        user_message,
                        assistant_message,
                        1,
                        1,
                        candidate.provenance(),
                    )
                    .unwrap();
                    let receipt = MemoryOperationReceipt::new(
                        format!("operation-{conversation}"),
                        *preflight.identity().as_bytes(),
                        *preflight.lineage_identity().as_bytes(),
                        preflight.source_generation(),
                        1,
                        preflight.contract_version(),
                    )
                    .unwrap();
                    PreparedSyntheticCandidate {
                        candidate,
                        preflight,
                        receipt,
                    }
                },
            )
            .collect()
    }

    #[test]
    fn ordinary_memory_reads_preserve_live_extraction_lease() {
        let db = TempDb::new();
        let backend = backend(db.path());
        let capability = MemoryOwnerCapability::authorize(
            &SyntheticOwnerAuth,
            OWNER,
            MemoryAuthorizationPurpose::MemoryList,
        )
        .unwrap();
        let owner = capability.owner_binding();

        assert_eq!(backend.current_generation(&capability).unwrap(), 1);
        backend
            .storage
            .lock()
            .unwrap()
            .reserve_extraction(owner, 20_000, "live-extraction")
            .unwrap();

        assert_eq!(backend.current_generation(&capability).unwrap(), 1);
        let competing = backend.storage.lock().unwrap().reserve_extraction(
            owner,
            20_000,
            "competing-extraction",
        );
        assert_eq!(competing, Err(MemoryProtectionError::ExtractionLimit));
    }

    #[test]
    fn protected_writer_child() {
        let Ok(path) = std::env::var(PROTECTED_WRITER_ENV) else {
            return;
        };
        let mut api = MemoryApi::new(backend(&PathBuf::from(path)));
        for prepared in extracted_synthetic_candidates() {
            api.register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                prepared.candidate,
                &prepared.preflight,
                prepared.receipt,
            )
            .unwrap();
        }
    }

    #[test]
    fn generic_extraction_survives_protected_writer_exit_and_fences_delete_and_forget() {
        let database = TempDb::new();
        let output = Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "protected_memory_backend::tests::protected_writer_child",
                "--nocapture",
            ])
            .env(PROTECTED_WRITER_ENV, database.path())
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "protected synthetic writer subprocess failed: {}",
            String::from_utf8_lossy(&output.stderr),
        );

        let prepared = extracted_synthetic_candidates();
        let first = prepared[0].clone();
        let second = prepared[1].clone();
        let api = MemoryApi::new(backend(database.path()));
        assert_eq!(
            api.search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("cedar".into(), 1, 8).unwrap(),
            )
            .unwrap()
            .candidates,
            vec![first.candidate.clone()],
        );
        assert_eq!(
            api.search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("workshop".into(), 1, 8).unwrap(),
            )
            .unwrap()
            .candidates,
            vec![second.candidate.clone()],
        );
        for suffix in ["", "-wal", "-shm"] {
            let path = PathBuf::from(format!("{}{}", database.path().display(), suffix));
            if let Ok(bytes) = std::fs::read(path) {
                for private_text in [
                    "I prefer cedar tea while reading after rain.",
                    "My workshop occupies a small shed beside the eastern river.",
                ] {
                    assert!(
                        !bytes
                            .windows(private_text.len())
                            .any(|window| window == private_text.as_bytes())
                    );
                }
            }
        }

        let delete_path = database.path().clone();
        let register_path = database.path().clone();
        let barrier = Arc::new(Barrier::new(3));
        let delete_barrier = barrier.clone();
        let delete_id = first.candidate.memory_id().to_owned();
        let deletion = thread::spawn(move || {
            let mut api = MemoryApi::new(backend(&delete_path));
            delete_barrier.wait();
            api.delete(
                capability(MemoryAuthorizationPurpose::MemoryDelete),
                &delete_id,
                1,
            )
        });
        let register_barrier = barrier.clone();
        let registration = thread::spawn(move || {
            let mut api = MemoryApi::new(backend(&register_path));
            register_barrier.wait();
            api.register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                first.candidate,
                &first.preflight,
                first.receipt,
            )
        });
        barrier.wait();
        assert_eq!(deletion.join().unwrap(), Ok(2));
        match registration.join().unwrap() {
            Ok(receipt) => assert_eq!(receipt, prepared[0].receipt),
            Err(MemoryApiError::StaleGeneration) => {}
            Err(other) => panic!("unexpected generation-race result: {other:?}"),
        }

        let mut reopened = MemoryApi::new(backend(database.path()));
        assert_eq!(
            reopened.current_generation(capability(MemoryAuthorizationPurpose::MemoryList)),
            Ok(2),
        );
        assert!(
            reopened
                .search(
                    capability(MemoryAuthorizationPurpose::MemorySearch),
                    &MemorySearchRequest::new("cedar".into(), 2, 8).unwrap(),
                )
                .unwrap()
                .candidates
                .is_empty()
        );
        assert_eq!(
            reopened
                .search(
                    capability(MemoryAuthorizationPurpose::MemorySearch),
                    &MemorySearchRequest::new("workshop".into(), 2, 8).unwrap(),
                )
                .unwrap()
                .candidates,
            vec![second.candidate.clone()],
        );
        assert_eq!(
            reopened.register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                prepared[0].candidate.clone(),
                &prepared[0].preflight,
                prepared[0].receipt.clone(),
            ),
            Err(MemoryApiError::StaleGeneration),
        );
        assert_eq!(
            reopened.forget(capability(MemoryAuthorizationPurpose::MemoryForget), 2,),
            Ok(3),
        );
        drop(reopened);

        let mut final_api = MemoryApi::new(backend(database.path()));
        assert_eq!(
            final_api.current_generation(capability(MemoryAuthorizationPurpose::MemoryList)),
            Ok(3),
        );
        assert!(
            final_api
                .search(
                    capability(MemoryAuthorizationPurpose::MemorySearch),
                    &MemorySearchRequest::new("workshop".into(), 3, 8).unwrap(),
                )
                .unwrap()
                .candidates
                .is_empty()
        );
        assert_eq!(
            final_api
                .list(
                    capability(MemoryAuthorizationPurpose::MemoryList),
                    &MemoryListRequest::new(3, None, 8).unwrap(),
                )
                .unwrap()
                .candidates(),
            &[],
        );
        assert_eq!(
            final_api.register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                prepared[1].candidate.clone(),
                &prepared[1].preflight,
                prepared[1].receipt.clone(),
            ),
            Err(MemoryApiError::StaleGeneration),
        );
    }

    struct SyntheticRelationshipModel(String);

    impl MemoryRelationshipModel for SyntheticRelationshipModel {
        fn relate(
            &self,
            candidates: &[MemoryCandidate],
            _existing: &[MemoryCandidate],
        ) -> Result<Vec<MemoryRelation>, MemoryModelError> {
            if candidates.len() != 3 {
                return Err(MemoryModelError::Failed);
            }
            Ok(vec![
                MemoryRelation::DuplicateOf(self.0.clone()),
                MemoryRelation::ConflictsWith(self.0.clone()),
                MemoryRelation::New,
            ])
        }
    }

    #[test]
    fn synthetic_conversations_extract_register_retrieve_and_delete_independently() {
        let conversations = [
            (
                "conversation-winter-tea",
                "message-winter-tea",
                "assistant-winter-tea",
                "During long winters I brew cardamom tea beside the fireplace.",
            ),
            (
                "conversation-music-room",
                "message-music-room",
                "assistant-music-room",
                "The upstairs music room has a walnut harpsichord and blue curtains.",
            ),
            (
                "conversation-paper-craft",
                "message-paper-craft",
                "assistant-paper-craft",
                "On quiet Sundays I fold origami cranes from recycled paper.",
            ),
        ];
        let sources = conversations
            .iter()
            .map(|(conversation, message, _, text)| {
                MemoryExtractionSource::new(
                    OWNER,
                    conversation,
                    message,
                    DataClass::Personal,
                    MemorySourceOrigin::UserAuthored,
                    (*text).to_owned(),
                )
                .unwrap()
            })
            .collect::<Vec<_>>();
        let candidates = extract_candidates_for_owner(
            &SyntheticOwnerAuth,
            OWNER,
            &GenericSyntheticProposalModel,
            &sources,
            1,
        )
        .unwrap();
        assert_eq!(candidates.len(), conversations.len());

        let (existing, existing_preflight, existing_receipt) = fixture();
        let related = resolve_candidate_relations(
            OWNER,
            candidates.clone(),
            std::slice::from_ref(&existing),
            &SyntheticRelationshipModel(existing.memory_id().to_owned()),
        )
        .unwrap();
        assert_eq!(related.len(), 3);
        assert_eq!(
            related[0].relation,
            MemoryRelation::DuplicateOf(existing.memory_id().to_owned())
        );
        assert_eq!(
            related[1].relation,
            MemoryRelation::ConflictsWith(existing.memory_id().to_owned())
        );
        assert_eq!(related[2].relation, MemoryRelation::New);

        let database = TempDb::new();
        let mut api = MemoryApi::new(backend(database.path()));
        let prepared = conversations
            .iter()
            .zip(candidates)
            .map(
                |((conversation, user_message, assistant_message, _), candidate)| {
                    let preflight = preflight_memory_operation(
                        OWNER,
                        conversation,
                        user_message,
                        assistant_message,
                        1,
                        1,
                        candidate.provenance(),
                    )
                    .unwrap();
                    let receipt = MemoryOperationReceipt::new(
                        format!("operation-{conversation}"),
                        *preflight.identity().as_bytes(),
                        *preflight.lineage_identity().as_bytes(),
                        preflight.source_generation(),
                        1,
                        preflight.contract_version(),
                    )
                    .unwrap();
                    (candidate, preflight, receipt)
                },
            )
            .collect::<Vec<_>>();

        assert_eq!(
            api.register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                existing.clone(),
                &existing_preflight,
                existing_receipt.clone(),
            ),
            Ok(existing_receipt.clone()),
        );
        let (new_candidate, new_preflight, new_receipt) = &prepared[2];
        assert_eq!(
            api.register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                new_candidate.clone(),
                new_preflight,
                new_receipt.clone(),
            ),
            Ok(new_receipt.clone()),
        );
        drop(api);

        let mut reopened = MemoryApi::new(backend(database.path()));
        for (candidate, preflight, receipt) in [
            (&existing, &existing_preflight, &existing_receipt),
            (new_candidate, new_preflight, new_receipt),
        ] {
            assert_eq!(
                reopened.register(
                    capability(MemoryAuthorizationPurpose::MemoryRegister),
                    candidate.clone(),
                    preflight,
                    receipt.clone(),
                ),
                Ok(receipt.clone()),
            );
        }
        for query in ["cardamom", "harpsichord"] {
            assert!(
                reopened
                    .search(
                        capability(MemoryAuthorizationPurpose::MemorySearch),
                        &MemorySearchRequest::new(query.to_owned(), 1, 8).unwrap(),
                    )
                    .unwrap()
                    .candidates
                    .is_empty(),
                "duplicate and conflict proposals must not be auto-registered",
            );
        }
        assert_eq!(
            reopened
                .search(
                    capability(MemoryAuthorizationPurpose::MemorySearch),
                    &MemorySearchRequest::new("origami".to_owned(), 1, 8).unwrap(),
                )
                .unwrap()
                .candidates,
            vec![new_candidate.clone()],
        );

        let (deleted, _, receipt) = &prepared[2];
        let conflicting_replay = MemoryCandidate::new(
            deleted.memory_id().to_owned(),
            "A different synthetic fact must not replace a committed memory.".to_owned(),
            deleted.kind(),
            deleted.provenance().to_vec(),
        )
        .unwrap();
        assert_eq!(
            reopened.register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                conflicting_replay,
                &prepared[2].1,
                receipt.clone(),
            ),
            Err(MemoryApiError::ReceiptMismatch),
        );
        assert_eq!(
            reopened.delete(
                capability(MemoryAuthorizationPurpose::MemoryDelete),
                deleted.memory_id(),
                1,
            ),
            Ok(2),
        );
        assert!(
            reopened
                .search(
                    capability(MemoryAuthorizationPurpose::MemorySearch),
                    &MemorySearchRequest::new("origami".to_owned(), 2, 8).unwrap(),
                )
                .unwrap()
                .candidates
                .is_empty()
        );
        assert_eq!(
            reopened
                .search(
                    capability(MemoryAuthorizationPurpose::MemorySearch),
                    &MemorySearchRequest::new("coastal".to_owned(), 2, 8).unwrap(),
                )
                .unwrap()
                .candidates,
            vec![existing],
            "deleting one extracted memory must preserve the existing unrelated item",
        );
        assert_eq!(
            reopened
                .list(
                    capability(MemoryAuthorizationPurpose::MemoryList),
                    &MemoryListRequest::new(2, None, 8).unwrap(),
                )
                .unwrap()
                .candidates()
                .len(),
            1,
        );
    }

    #[test]
    fn bounded_codec_rejects_malformed_and_trailing_record_bytes() {
        assert_eq!(
            decode_record(b"SMR2"),
            Err(crate::memory_contract::MemoryApiError::Storage),
        );
        assert_eq!(
            decode_record(&[b'S', b'M', b'R', b'1', 0xff, 0xff]),
            Err(crate::memory_contract::MemoryApiError::Storage),
        );
        let (candidate, _, receipt) = fixture();
        let mut encoded = encode_record(&candidate, &receipt).unwrap();
        assert_eq!(decode_record(&encoded), Ok((candidate, receipt)));
        encoded.push(0);
        assert_eq!(
            decode_record(&encoded),
            Err(crate::memory_contract::MemoryApiError::Storage),
        );
    }

    #[test]
    fn register_reopen_and_replay_return_only_the_authenticated_stored_candidate() {
        let database = TempDb::new();
        let (candidate, preflight, receipt) = fixture();
        let mut api = MemoryApi::new(backend(database.path()));
        assert_eq!(
            api.current_generation(capability(MemoryAuthorizationPurpose::MemoryList)),
            Ok(1),
        );
        assert_eq!(
            api.current_generation(capability(MemoryAuthorizationPurpose::MemorySearch)),
            Err(crate::memory_contract::MemoryApiError::Unauthorized),
        );
        let committed = api
            .register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                candidate.clone(),
                &preflight,
                receipt.clone(),
            )
            .unwrap();
        assert_eq!(committed, receipt);
        drop(api);

        let mut reopened = MemoryApi::new(backend(database.path()));
        let replay = reopened
            .register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                candidate.clone(),
                &preflight,
                receipt.clone(),
            )
            .unwrap();
        assert_eq!(replay, receipt);
        let conflicting_candidate = MemoryCandidate::new(
            candidate.memory_id().to_owned(),
            "A conflicting replay must never replace the committed candidate.".into(),
            candidate.kind(),
            candidate.provenance().to_vec(),
        )
        .unwrap();
        assert_eq!(
            reopened.register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                conflicting_candidate,
                &preflight,
                receipt.clone(),
            ),
            Err(crate::memory_contract::MemoryApiError::ReceiptMismatch),
        );
        let results = reopened
            .search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("coastal".into(), 1, 10).unwrap(),
            )
            .unwrap();
        assert_eq!(results.candidates, vec![fixture().0]);
        assert_eq!(results.metadata.len(), 1);
        assert_eq!(results.metadata[0].memory_id(), "memory-coastal-walks");
        assert_eq!(results.metadata[0].created_at_ms(), 1_000);
        assert_eq!(
            results.metadata[0].expires_at_ms(),
            MemoryRetentionKind::Episodic
                .expiry_from_creation_ms(1_000)
                .unwrap(),
        );

        let database_bytes = std::fs::read(database.path()).unwrap();
        assert!(
            !database_bytes
                .windows(BODY.len())
                .any(|window| window == BODY.as_bytes())
        );
        assert!(
            !database_bytes
                .windows("operation-1".len())
                .any(|window| window == b"operation-1")
        );
        assert!(
            !database_bytes
                .windows(OWNER.len())
                .any(|window| window == OWNER.as_bytes())
        );
        drop(reopened);

        let wrong_key = MemoryApi::new(backend_with_key_and_clock(
            database.path(),
            0xff,
            SyntheticClock::at(1_000),
        ));
        assert_eq!(
            wrong_key.search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("coastal".into(), 1, 10).unwrap(),
            ),
            Err(crate::memory_contract::MemoryApiError::Storage),
        );
    }

    #[test]
    fn ciphertext_tampering_fails_closed_before_search_returns_a_candidate() {
        let database = TempDb::new();
        let (candidate, preflight, receipt) = fixture();
        let mut api = MemoryApi::new(backend(database.path()));
        api.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            candidate,
            &preflight,
            receipt,
        )
        .unwrap();
        drop(api);
        let owner_binding = capability(MemoryAuthorizationPurpose::MemorySearch).owner_binding();
        let connection = Connection::open(database.path()).unwrap();
        connection
            .execute(
                "UPDATE memory_envelopes SET ciphertext=zeroblob(length(ciphertext)) WHERE owner=?1 AND memory_id=?2",
                params![owner_binding.as_slice(), "memory-coastal-walks"],
            )
            .unwrap();
        drop(connection);

        let api = MemoryApi::new(backend(database.path()));
        assert_eq!(
            api.search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("coastal".into(), 1, 10).unwrap(),
            ),
            Err(crate::memory_contract::MemoryApiError::Storage),
        );
    }

    #[test]
    fn records_are_not_visible_across_authenticated_owner_scopes() {
        let database = TempDb::new();
        let (candidate, preflight, receipt) = fixture();
        let mut api = MemoryApi::new(backend(database.path()));
        api.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            candidate,
            &preflight,
            receipt,
        )
        .unwrap();
        assert!(
            api.search(
                foreign_capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("coastal".into(), 1, 10).unwrap(),
            )
            .unwrap()
            .candidates
            .is_empty()
        );
    }

    #[test]
    fn retention_expiry_advances_owner_generation_and_hides_expired_items() {
        let database = TempDb::new();
        let (candidate, preflight, receipt) = fixture();
        let clock = SyntheticClock::at(1_000);
        let advance_clock = Arc::clone(&clock.0);
        let mut api = MemoryApi::new(backend_with_key_and_clock(database.path(), 0, clock));
        api.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            candidate,
            &preflight,
            receipt,
        )
        .unwrap();

        let before_expiry = api
            .list(
                capability(MemoryAuthorizationPurpose::MemoryList),
                &MemoryListRequest::new(1, None, 10).unwrap(),
            )
            .unwrap();
        assert_eq!(before_expiry.metadata().len(), 1);
        assert_eq!(
            before_expiry.metadata()[0].memory_id(),
            "memory-coastal-walks"
        );
        assert_eq!(before_expiry.metadata()[0].created_at_ms(), 1_000);
        assert_eq!(
            before_expiry.metadata()[0].expires_at_ms(),
            MemoryRetentionKind::Episodic
                .expiry_from_creation_ms(1_000)
                .unwrap(),
        );

        advance_clock.store(1_000 + 90 * 24 * 60 * 60 * 1_000 + 1, Ordering::SeqCst);
        assert_eq!(
            api.current_generation(capability(MemoryAuthorizationPurpose::MemoryList)),
            Ok(2),
        );
        assert_eq!(
            api.search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("coastal".into(), 1, 10).unwrap(),
            ),
            Err(crate::memory_contract::MemoryApiError::StaleGeneration),
        );
        assert!(
            api.search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("coastal".into(), 2, 10).unwrap(),
            )
            .unwrap()
            .candidates
            .is_empty()
        );
    }

    #[test]
    fn conversation_tombstone_survives_reopen_and_blocks_stale_re_registration() {
        let database = TempDb::new();
        let (candidate, preflight, receipt) = fixture();
        let (other_candidate, other_preflight, other_receipt) = second_fixture();
        let mut api = MemoryApi::new(backend(database.path()));
        api.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            candidate.clone(),
            &preflight,
            receipt.clone(),
        )
        .unwrap();
        api.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            other_candidate,
            &other_preflight,
            other_receipt,
        )
        .unwrap();

        assert_eq!(
            api.delete_source(
                capability(MemoryAuthorizationPurpose::MemorySourceDelete),
                "conversation-1",
                1,
                2,
                "source-delete-1",
            ),
            Ok(2),
        );
        let listed = api
            .list(
                capability(MemoryAuthorizationPurpose::MemoryList),
                &MemoryListRequest::new(2, None, 10).unwrap(),
            )
            .unwrap();
        assert_eq!(
            listed
                .candidates()
                .iter()
                .map(MemoryCandidate::memory_id)
                .collect::<Vec<_>>(),
            vec!["memory-z-park"],
        );
        let retry_candidate = MemoryCandidate::new(
            "memory-after-delete".into(),
            candidate.body().to_owned(),
            candidate.kind(),
            candidate.provenance().to_vec(),
        )
        .unwrap();
        let retry_receipt = MemoryOperationReceipt::new(
            "operation-after-delete".into(),
            *preflight.identity().as_bytes(),
            *preflight.lineage_identity().as_bytes(),
            preflight.source_generation(),
            2,
            preflight.contract_version(),
        )
        .unwrap();
        assert_eq!(
            api.register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                retry_candidate,
                &preflight,
                retry_receipt,
            ),
            Err(crate::memory_contract::MemoryApiError::StaleGeneration),
        );
        drop(api);

        let mut reopened = MemoryApi::new(backend(database.path()));
        assert_eq!(
            reopened.delete_source(
                capability(MemoryAuthorizationPurpose::MemorySourceDelete),
                "conversation-1",
                1,
                2,
                "source-delete-1",
            ),
            Ok(2),
        );
        let reopened_list = reopened
            .list(
                capability(MemoryAuthorizationPurpose::MemoryList),
                &MemoryListRequest::new(2, None, 10).unwrap(),
            )
            .unwrap();
        assert_eq!(
            reopened_list
                .candidates()
                .iter()
                .map(MemoryCandidate::memory_id)
                .collect::<Vec<_>>(),
            vec!["memory-z-park"],
        );
        assert_eq!(
            reopened.delete_source(
                capability(MemoryAuthorizationPurpose::MemoryList),
                "conversation-1",
                1,
                2,
                "source-delete-1",
            ),
            Err(crate::memory_contract::MemoryApiError::Unauthorized),
        );
    }

    #[test]
    fn management_pages_and_generation_fenced_deletion_use_protected_storage() {
        let database = TempDb::new();
        let (candidate, preflight, receipt) = fixture();
        let mut api = MemoryApi::new(backend(database.path()));
        api.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            candidate,
            &preflight,
            receipt,
        )
        .unwrap();
        let (second_candidate, second_preflight, second_receipt) = second_fixture();
        api.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            second_candidate.clone(),
            &second_preflight,
            second_receipt,
        )
        .unwrap();
        let first_page = api
            .list(
                capability(MemoryAuthorizationPurpose::MemoryList),
                &MemoryListRequest::new(1, None, 1).unwrap(),
            )
            .unwrap();
        assert_eq!(first_page.candidates(), &[fixture().0]);
        assert_eq!(first_page.metadata().len(), 1);
        assert_eq!(first_page.metadata()[0].memory_id(), "memory-coastal-walks");
        assert_eq!(first_page.next_cursor(), Some("memory-coastal-walks"));
        let second_page = api
            .list(
                capability(MemoryAuthorizationPurpose::MemoryList),
                &MemoryListRequest::new(1, first_page.next_cursor().map(str::to_owned), 1).unwrap(),
            )
            .unwrap();
        assert_eq!(second_page.candidates(), &[second_candidate]);
        assert_eq!(second_page.metadata().len(), 1);
        assert_eq!(second_page.metadata()[0].memory_id(), "memory-z-park");
        assert_eq!(second_page.next_cursor(), None);

        assert_eq!(
            api.delete(
                capability(MemoryAuthorizationPurpose::MemoryDelete),
                "memory-coastal-walks",
                1,
            ),
            Ok(2),
        );
        assert_eq!(
            api.current_generation(capability(MemoryAuthorizationPurpose::MemoryList)),
            Ok(2),
        );
        assert_eq!(
            api.search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("coastal".into(), 1, 10).unwrap(),
            ),
            Err(crate::memory_contract::MemoryApiError::StaleGeneration),
        );
        let (stale_candidate, stale_preflight, stale_receipt) = fixture();
        assert_eq!(
            api.register(
                capability(MemoryAuthorizationPurpose::MemoryRegister),
                stale_candidate,
                &stale_preflight,
                stale_receipt,
            ),
            Err(crate::memory_contract::MemoryApiError::StaleGeneration),
        );
        assert_eq!(
            api.search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("coastal".into(), 2, 10).unwrap(),
            )
            .unwrap()
            .candidates,
            vec![second_fixture().0],
        );
        assert_eq!(
            api.forget(capability(MemoryAuthorizationPurpose::MemoryForget), 2,),
            Ok(3),
        );
        assert_eq!(
            api.search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("coastal".into(), 3, 10).unwrap(),
            )
            .unwrap()
            .candidates,
            Vec::new(),
        );
    }
}
