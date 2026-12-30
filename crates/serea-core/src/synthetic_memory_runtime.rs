//! Disabled-gate synthetic support for the Android Memory runtime integration test.
//!
//! The XOR + SHA-256 cipher and deterministic key derivation below are deliberately insecure
//! fixtures. This feature is development-only and must never be used for non-synthetic data or
//! production activation.

use crate::{
    memory_contract::{MemoryApi, MemoryApiError},
    protected_memory_backend::{MemoryClock, ProtectedMemoryBackend},
};
use serea_storage::{
    EncryptedMemoryEnvelope, MemoryCipher, MemoryKeyProvider, MemoryProtectionError,
    MemoryRetentionKind, SyntheticSqliteMemoryStorage,
};
use sha2::{Digest, Sha256};
use std::{
    path::Path,
    sync::atomic::{AtomicU64, Ordering},
};

static CIPHER_NONCE: AtomicU64 = AtomicU64::new(1);

/// Synthetic protected backend used only by the gated Android integration adapter.
/// Concrete protected backend for the isolated synthetic runtime bridge.
pub type SyntheticMemoryRuntimeBackend = ProtectedMemoryBackend<
    SyntheticSqliteMemoryStorage,
    SyntheticRuntimeKeys,
    SyntheticRuntimeCipher,
    SyntheticRuntimeClock,
>;

/// Fixed clock supplied by the synthetic runtime harness.
#[derive(Clone, Copy)]
pub struct SyntheticRuntimeClock(u64);

impl MemoryClock for SyntheticRuntimeClock {
    fn now_ms(&self) -> u64 {
        self.0
    }
}

/// Opaque, deterministic synthetic key handle; never suitable for production.
pub struct SyntheticRuntimeKey([u8; 32]);

impl std::fmt::Debug for SyntheticRuntimeKey {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("SyntheticRuntimeKey([REDACTED])")
    }
}

/// Test-only key provider for the isolated synthetic runtime.
pub struct SyntheticRuntimeKeys;

impl MemoryKeyProvider for SyntheticRuntimeKeys {
    type KeyHandle = SyntheticRuntimeKey;

    fn current_key_version(&self, owner_binding: &[u8; 32]) -> Result<u32, MemoryProtectionError> {
        if owner_binding == &[0; 32] {
            return Err(MemoryProtectionError::KeyUnavailable);
        }
        Ok(1)
    }

    fn key_for_owner(
        &self,
        owner_binding: &[u8; 32],
        key_version: u32,
    ) -> Result<Self::KeyHandle, MemoryProtectionError> {
        if key_version != 1 || owner_binding == &[0; 32] {
            return Err(MemoryProtectionError::KeyUnavailable);
        }
        let mut key = *owner_binding;
        for (index, byte) in key.iter_mut().enumerate() {
            *byte ^= (0x37_u32.wrapping_add(index as u32)) as u8;
        }
        Ok(SyntheticRuntimeKey(key))
    }
}

/// Test-only XOR cipher for the isolated synthetic runtime; not authenticated encryption.
pub struct SyntheticRuntimeCipher;

impl MemoryCipher<SyntheticRuntimeKey> for SyntheticRuntimeCipher {
    fn seal(
        &self,
        key: &SyntheticRuntimeKey,
        associated_data: &[u8],
        plaintext: &[u8],
    ) -> Result<EncryptedMemoryEnvelope, MemoryProtectionError> {
        let nonce_counter = CIPHER_NONCE.fetch_add(1, Ordering::Relaxed);
        let nonce = nonce_counter.to_be_bytes().to_vec();
        let mut ciphertext = plaintext
            .iter()
            .enumerate()
            .map(|(index, byte)| byte ^ key.0[index % key.0.len()] ^ nonce[index % nonce.len()])
            .collect::<Vec<_>>();
        let tag = synthetic_tag(key, associated_data, &nonce, &ciphertext);
        ciphertext.extend_from_slice(&tag);
        let retention = match associated_data[associated_data.len() - 21] {
            0 => MemoryRetentionKind::Working,
            1 => MemoryRetentionKind::Episodic,
            2 => MemoryRetentionKind::Semantic,
            3 => MemoryRetentionKind::Preference,
            _ => return Err(MemoryProtectionError::InvalidEnvelope),
        };
        let created_at = u64::from_be_bytes(
            associated_data[associated_data.len() - 16..associated_data.len() - 8]
                .try_into()
                .map_err(|_| MemoryProtectionError::InvalidEnvelope)?,
        );
        EncryptedMemoryEnvelope::new(
            1,
            nonce,
            ciphertext,
            Sha256::digest(associated_data).into(),
            retention,
            created_at,
        )
    }

    fn open(
        &self,
        key: &SyntheticRuntimeKey,
        associated_data: &[u8],
        envelope: &EncryptedMemoryEnvelope,
    ) -> Result<Vec<u8>, MemoryProtectionError> {
        if Sha256::digest(associated_data).as_slice() != envelope.associated_data_digest()
            || envelope.ciphertext().len() < 32
            || envelope.nonce().is_empty()
        {
            return Err(MemoryProtectionError::CipherFailure);
        }
        let split = envelope.ciphertext().len() - 32;
        let (encrypted, tag) = envelope.ciphertext().split_at(split);
        if synthetic_tag(key, associated_data, envelope.nonce(), encrypted).as_slice() != tag {
            return Err(MemoryProtectionError::CipherFailure);
        }
        Ok(encrypted
            .iter()
            .enumerate()
            .map(|(index, byte)| {
                byte ^ key.0[index % key.0.len()] ^ envelope.nonce()[index % envelope.nonce().len()]
            })
            .collect())
    }
}

fn synthetic_tag(
    key: &SyntheticRuntimeKey,
    associated_data: &[u8],
    nonce: &[u8],
    ciphertext: &[u8],
) -> [u8; 32] {
    let mut digest = Sha256::new();
    digest.update(b"serea-synthetic-memory-runtime-cipher-v1");
    digest.update(key.0);
    digest.update(associated_data);
    digest.update(nonce);
    digest.update(ciphertext);
    digest.finalize().into()
}

/// Open the test-only SQLite-backed formal Memory API for one synthetic integration session.
pub fn open_synthetic_memory_api(
    path: impl AsRef<Path>,
    now_ms: u64,
) -> Result<MemoryApi<SyntheticMemoryRuntimeBackend>, MemoryApiError> {
    if now_ms == 0 {
        return Err(MemoryApiError::InvalidRequest);
    }
    let storage = SyntheticSqliteMemoryStorage::open(path).map_err(|_| MemoryApiError::Storage)?;
    let backend = ProtectedMemoryBackend::new(
        storage,
        SyntheticRuntimeKeys,
        SyntheticRuntimeCipher,
        SyntheticRuntimeClock(now_ms),
    );
    Ok(MemoryApi::new(backend))
}
