//! Content-free Memory operation identity primitives.
//!
//! An identity is not an authenticated owner, permission, deletion fence, or
//! evidence that any Memory was admitted. No storage or provider is activated.
//! Hosts must authenticate the owner and validate source lineage independently.

use serea_protocol::DataClass;
use sha2::{Digest as _, Sha256};
use std::fmt;

const DOMAIN: &[u8] = b"serea.memory.operation.v1\0";
const OWNER_DOMAIN: &[u8] = b"serea.memory.owner-binding.v1\0";
const SOURCE_DOMAIN: &[u8] = b"serea.memory.source-reference.v1\0";
const LINEAGE_DOMAIN: &[u8] = b"serea.memory.lineage.v1\0";
const MAX_IDENTIFIER_BYTES: usize = 128;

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

fn hash_source_reference(owner: &str, conversation: &str, message: &str) -> [u8; 32] {
    let mut digest = Sha256::new();
    digest.update(SOURCE_DOMAIN);
    for (index, field) in [owner, conversation, message].iter().enumerate() {
        add_field(&mut digest, index as u8 + 1, field.as_bytes());
    }
    digest.finalize().into()
}

fn hash_lineage(
    owner: &str,
    generation: u64,
    references: &[([u8; 32], DataClass, MemorySourceOrigin)],
) -> MemoryLineageIdentity {
    let mut digest = Sha256::new();
    digest.update(LINEAGE_DOMAIN);
    add_field(&mut digest, 1, owner.as_bytes());
    add_field(&mut digest, 2, &generation.to_be_bytes());
    for (source_reference, classification, origin) in references {
        add_field(&mut digest, 3, source_reference);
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
        add_field(&mut digest, 4, &[class_tag]);
        add_field(&mut digest, 5, &[origin_tag]);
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
    contract_version: u32,
}

/// Content-free validation errors for a Memory operation receipt.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryOperationReceiptError {
    /// Operation reference was not a bounded canonical identifier.
    InvalidOperationId,
    /// Source generation or contract version was zero.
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
        contract_version: u32,
    ) -> Result<Self, MemoryOperationReceiptError> {
        if !valid_identifier(&operation_id) {
            return Err(MemoryOperationReceiptError::InvalidOperationId);
        }
        if source_generation == 0 || contract_version == 0 {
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
            source_reference: hash_source_reference(owner, conversation, message),
            classification,
            origin,
        })
    }
}

impl fmt::Debug for MemorySourceMetadata {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("MemorySourceMetadata")
            .field("classification", &self.classification)
            .field("origin", &self.origin)
            .field("owner_binding", &"[REDACTED]")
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
#[derive(Clone, Copy, Eq, PartialEq)]
pub struct MemoryOperationPreflight {
    identity: MemoryOperationIdentity,
    lineage_identity: MemoryLineageIdentity,
    classification: DataClass,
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

    /// Conservative maximum sensitivity of the supplied eligible lineage.
    pub fn classification(&self) -> DataClass {
        self.classification
    }
}

impl fmt::Debug for MemoryOperationPreflight {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("MemoryOperationPreflight")
            .field("identity", &self.identity)
            .field("lineage_identity", &self.lineage_identity)
            .field("classification", &self.classification)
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
                source.source_reference,
                source.classification,
                source.origin,
            ))
        })
        .collect::<Result<Vec<_>, _>>()
        .map_err(MemoryPreflightError::Source)?;
    references.sort_unstable_by_key(|(source_reference, _, _)| *source_reference);
    if references.windows(2).any(|pair| pair[0].0 == pair[1].0) {
        return Err(MemoryPreflightError::Source(
            MemorySourceError::DuplicateSource,
        ));
    }
    let lineage_identity = hash_lineage(owner, generation, &references);
    Ok(MemoryOperationPreflight {
        identity,
        lineage_identity,
        classification,
    })
}
