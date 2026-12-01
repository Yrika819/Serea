//! Content-free Memory operation identity primitives.
//!
//! An identity is not an authenticated owner, permission, deletion fence, or
//! evidence that any Memory was admitted. No storage or provider is activated.
//! Hosts must authenticate the owner and validate source lineage independently.

use serea_protocol::DataClass;
use sha2::{Digest as _, Sha256};
use std::fmt;

const DOMAIN: &[u8] = b"serea.memory.operation.v1\0";
const MAX_IDENTIFIER_BYTES: usize = 128;

/// A stable digest over a length-delimited Memory source tuple.
///
/// This digest can correlate operations and must be treated as sensitive
/// metadata. Its debug representation deliberately does not print the digest.
#[derive(Clone, Copy, Eq, PartialEq, Hash)]
pub struct MemoryOperationIdentity([u8; 32]);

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
        if fields.iter().any(|field| {
            field.is_empty()
                || field.len() > MAX_IDENTIFIER_BYTES
                || !field
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
        }) {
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
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct MemorySourceMetadata {
    /// Sensitivity assigned by the trusted source classification boundary.
    pub classification: DataClass,
    /// Attributed origin; this value is not itself evidence of authorship.
    pub origin: MemorySourceOrigin,
}

/// Content-free rejection reason for a proposed Memory source lineage.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemorySourceError {
    /// Lineage was empty or exceeded the bounded contract size.
    InvalidLineage,
    /// At least one source was not eligible for this conservative policy.
    Ineligible,
}

impl fmt::Display for MemorySourceError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str(match self {
            Self::InvalidLineage => "invalid memory source lineage",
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
