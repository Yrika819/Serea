//! Synthetic-only SQLite implementation used by the Android Memory API instrumentation lane.
//!
//! The fixture key and XOR/hash cipher are intentionally insecure and must never be enabled in a
//! product build. All content and Owner/source identifiers are fixed synthetic values.

use crate::memory_contract::{
    MemoryApi, MemoryApiError, MemoryAuthorizationError, MemoryAuthorizationPurpose,
    MemoryCandidate, MemoryKind, MemoryListRequest, MemoryListResult, MemoryOperationReceipt,
    MemoryOwnerAuthenticator, MemoryOwnerCapability, MemorySearchRequest, MemorySearchResult,
    MemorySourceMetadata, MemorySourceOrigin, preflight_memory_operation,
};
use crate::protected_memory_backend::{MemoryClock, ProtectedMemoryBackend};
use serea_protocol::DataClass;
use serea_storage::{
    EncryptedMemoryEnvelope, MemoryCipher, MemoryKeyProvider, MemoryProtectionError,
    SyntheticSqliteMemoryStorage,
};
use sha2::{Digest, Sha256};
use std::path::Path;

const OWNER: &str = "owner-gate-c-synthetic-api";
const CONVERSATION: &str = "synthetic-memory-api-conversation";

struct SyntheticKey([u8; 32]);

impl std::fmt::Debug for SyntheticKey {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("SyntheticMemoryApiKey([REDACTED])")
    }
}

struct SyntheticKeyProvider;

impl MemoryKeyProvider for SyntheticKeyProvider {
    type KeyHandle = SyntheticKey;

    fn current_key_version(&self, _owner_binding: &[u8; 32]) -> Result<u32, MemoryProtectionError> {
        Ok(1)
    }

    fn key_for_owner(
        &self,
        owner_binding: &[u8; 32],
        key_version: u32,
    ) -> Result<Self::KeyHandle, MemoryProtectionError> {
        let mut digest = Sha256::new();
        digest.update(b"INSECURE_GATE_C_TEST_KEY_ONLY\0");
        digest.update(owner_binding);
        digest.update(key_version.to_be_bytes());
        Ok(SyntheticKey(digest.finalize().into()))
    }
}

/// Insecure synthetic-only XOR/hash fixture. It is never a production cipher.
struct SyntheticCipher;

fn fixture_tag(key: &SyntheticKey, associated_data: &[u8], ciphertext: &[u8]) -> [u8; 32] {
    let mut digest = Sha256::new();
    digest.update(b"INSECURE_GATE_C_TEST_TAG_ONLY\0");
    digest.update(key.0);
    digest.update(associated_data);
    digest.update(ciphertext);
    digest.finalize().into()
}

impl MemoryCipher<SyntheticKey> for SyntheticCipher {
    fn seal(
        &self,
        key: &SyntheticKey,
        associated_data: &[u8],
        plaintext: &[u8],
    ) -> Result<EncryptedMemoryEnvelope, MemoryProtectionError> {
        let retention_offset = associated_data
            .len()
            .checked_sub(21)
            .ok_or(MemoryProtectionError::InvalidEnvelope)?;
        let created_at_start = associated_data
            .len()
            .checked_sub(16)
            .ok_or(MemoryProtectionError::InvalidEnvelope)?;
        let retention = match associated_data[retention_offset] {
            0 => serea_storage::MemoryRetentionKind::Working,
            1 => serea_storage::MemoryRetentionKind::Episodic,
            2 => serea_storage::MemoryRetentionKind::Semantic,
            3 => serea_storage::MemoryRetentionKind::Preference,
            _ => return Err(MemoryProtectionError::InvalidEnvelope),
        };
        let created_at_ms = u64::from_be_bytes(
            associated_data
                .get(created_at_start..created_at_start + 8)
                .ok_or(MemoryProtectionError::InvalidEnvelope)?
                .try_into()
                .map_err(|_| MemoryProtectionError::InvalidEnvelope)?,
        );
        let mut ciphertext = plaintext
            .iter()
            .enumerate()
            .map(|(index, byte)| byte ^ key.0[index % key.0.len()])
            .collect::<Vec<_>>();
        let tag = fixture_tag(key, associated_data, &ciphertext);
        ciphertext.extend_from_slice(&tag);
        EncryptedMemoryEnvelope::new(
            1,
            vec![0x6d; 12],
            ciphertext,
            Sha256::digest(associated_data).into(),
            retention,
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
        let (ciphertext, tag) = envelope.ciphertext().split_at(split);
        if fixture_tag(key, associated_data, ciphertext).as_slice() != tag {
            return Err(MemoryProtectionError::CipherFailure);
        }
        Ok(ciphertext
            .iter()
            .enumerate()
            .map(|(index, byte)| byte ^ key.0[index % key.0.len()])
            .collect())
    }
}

struct SyntheticClock;

impl MemoryClock for SyntheticClock {
    fn now_ms(&self) -> u64 {
        2_000_000_000_000
    }
}

struct SyntheticOwnerAuth;

impl MemoryOwnerAuthenticator for SyntheticOwnerAuth {
    fn authenticate_owner(
        &self,
        owner_id: &str,
        _purpose: MemoryAuthorizationPurpose,
    ) -> Result<(), MemoryAuthorizationError> {
        if owner_id == OWNER {
            Ok(())
        } else {
            Err(MemoryAuthorizationError::Denied)
        }
    }
}

/// Persistent synthetic store for an opt-in Android instrumentation campaign.
pub struct SyntheticMemoryApiDev {
    api: MemoryApi<
        ProtectedMemoryBackend<
            SyntheticSqliteMemoryStorage,
            SyntheticKeyProvider,
            SyntheticCipher,
            SyntheticClock,
        >,
    >,
}

impl SyntheticMemoryApiDev {
    /// Open only the dedicated synthetic database path supplied by the Android test harness.
    pub fn open(path: &Path) -> Result<Self, MemoryApiError> {
        let storage =
            SyntheticSqliteMemoryStorage::open(path).map_err(|_| MemoryApiError::Storage)?;
        let backend = ProtectedMemoryBackend::new(
            storage,
            SyntheticKeyProvider,
            SyntheticCipher,
            SyntheticClock,
        );
        Ok(Self {
            api: MemoryApi::new(backend),
        })
    }

    /// Seed two fixed synthetic Owner preferences through the generic authenticated API.
    pub fn seed_fixture(&mut self) -> Result<u64, MemoryApiError> {
        self.register_fixture(
            "memory-synthetic-kyoto",
            "Synthetic owner prefers Kyoto walks.",
            CONVERSATION,
            "synthetic-memory-api-user",
            "synthetic-memory-api-assistant",
            "synthetic-memory-api-operation",
        )?;
        self.register_fixture(
            "memory-synthetic-quiet",
            "Synthetic owner prefers quiet gardens.",
            "synthetic-memory-api-quiet-conversation",
            "synthetic-memory-api-quiet-user",
            "synthetic-memory-api-quiet-assistant",
            "synthetic-memory-api-quiet-operation",
        )?;
        self.current_generation()
    }

    fn register_fixture(
        &mut self,
        memory_id: &str,
        body: &str,
        conversation: &str,
        user_message: &str,
        assistant_message: &str,
        operation_id: &str,
    ) -> Result<(), MemoryApiError> {
        let source = MemorySourceMetadata::new(
            OWNER,
            conversation,
            user_message,
            DataClass::Personal,
            MemorySourceOrigin::UserAuthored,
        )
        .map_err(|_| MemoryApiError::InvalidRequest)?;
        let preflight = preflight_memory_operation(
            OWNER,
            conversation,
            user_message,
            assistant_message,
            1,
            1,
            std::slice::from_ref(&source),
        )
        .map_err(|_| MemoryApiError::InvalidRequest)?;
        let receipt = MemoryOperationReceipt::new(
            operation_id.to_owned(),
            *preflight.identity().as_bytes(),
            *preflight.lineage_identity().as_bytes(),
            preflight.source_generation(),
            self.current_generation()?,
            preflight.contract_version(),
        )
        .map_err(|_| MemoryApiError::InvalidRequest)?;
        self.api.register(
            self.capability(MemoryAuthorizationPurpose::MemoryRegister)?,
            MemoryCandidate::new(
                memory_id.to_owned(),
                body.to_owned(),
                MemoryKind::Preference,
                vec![source],
            )
            .map_err(|_| MemoryApiError::InvalidRequest)?,
            &preflight,
            receipt,
        )?;
        Ok(())
    }

    /// Read the current durable Owner generation using a synthetic list capability.
    pub fn current_generation(&mut self) -> Result<u64, MemoryApiError> {
        self.api
            .current_generation(self.capability(MemoryAuthorizationPurpose::MemoryList)?)
    }

    /// List protected synthetic records at an expected Owner generation.
    pub fn list(
        &mut self,
        generation: u64,
        limit: u16,
    ) -> Result<MemoryListResult, MemoryApiError> {
        self.api.list(
            self.capability(MemoryAuthorizationPurpose::MemoryList)?,
            &MemoryListRequest::new(generation, None, limit)?,
        )
    }

    /// Search protected synthetic records at an expected Owner generation.
    pub fn search(
        &mut self,
        query: &str,
        generation: u64,
        limit: u16,
    ) -> Result<MemorySearchResult, MemoryApiError> {
        self.api.search(
            self.capability(MemoryAuthorizationPurpose::MemorySearch)?,
            &MemorySearchRequest::new(query.to_owned(), generation, limit)?,
        )
    }

    /// Delete one fixed fixture item with a durable Owner-generation fence.
    pub fn delete(
        &mut self,
        memory_id: &str,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError> {
        self.api.delete(
            self.capability(MemoryAuthorizationPurpose::MemoryDelete)?,
            memory_id,
            expected_generation,
        )
    }

    /// Forget all fixture items with a durable Owner-generation fence.
    pub fn forget(&mut self, expected_generation: u64) -> Result<u64, MemoryApiError> {
        self.api.forget(
            self.capability(MemoryAuthorizationPurpose::MemoryForget)?,
            expected_generation,
        )
    }

    fn capability(
        &self,
        purpose: MemoryAuthorizationPurpose,
    ) -> Result<MemoryOwnerCapability, MemoryApiError> {
        MemoryOwnerCapability::authorize(&SyntheticOwnerAuth, OWNER, purpose)
            .map_err(|_| MemoryApiError::Unauthorized)
    }
}
