//! Model-agnostic, synthetic-testable Memory proposal extraction contract.
//!
//! The Core owns source attribution and validates proposal references. A model
//! adapter may propose generic summaries but cannot mint owner provenance,
//! authenticate the caller, admit candidates, persist them, or access providers.

use crate::memory_contract::{
    MemoryAuthorizationPurpose, MemoryCandidate, MemoryKind, MemoryOwnerAuthenticator,
    MemoryOwnerCapability, MemorySourceError, MemorySourceMetadata, MemorySourceOrigin,
    assess_memory_source_lineage, extracted_candidate_id,
};
use serea_protocol::DataClass;
use std::fmt;

/// One host-verified source supplied to a proposal model.
#[derive(Clone, Eq, PartialEq)]
pub struct MemoryExtractionSource {
    owner_id: String,
    metadata: MemorySourceMetadata,
    text: String,
}

impl MemoryExtractionSource {
    /// Build synthetic or host-verified source input with explicit provenance.
    pub fn new(
        owner: &str,
        conversation: &str,
        message: &str,
        classification: DataClass,
        origin: MemorySourceOrigin,
        text: String,
    ) -> Result<Self, MemoryExtractionError> {
        if text.trim().is_empty() || text.len() > 32_768 {
            return Err(MemoryExtractionError::InvalidSource);
        }
        let metadata =
            MemorySourceMetadata::new(owner, conversation, message, classification, origin)
                .map_err(|_| MemoryExtractionError::InvalidSource)?;
        Ok(Self {
            owner_id: owner.to_owned(),
            metadata,
            text,
        })
    }

    /// Content that the model may process. Never log this value.
    pub fn text(&self) -> &str {
        &self.text
    }
}

impl fmt::Debug for MemoryExtractionSource {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("MemoryExtractionSource([REDACTED])")
    }
}

/// Generic model-produced proposal referencing its source indexes.
#[derive(Clone, Eq, PartialEq)]
pub struct MemoryProposal {
    body: String,
    kind: MemoryKind,
    supporting_sources: Vec<usize>,
}

impl MemoryProposal {
    /// The proposal text and source indexes. Validated by `extract_candidates`.
    pub fn new(body: String, kind: MemoryKind, supporting_sources: Vec<usize>) -> Self {
        Self {
            body,
            kind,
            supporting_sources,
        }
    }
}

impl fmt::Debug for MemoryProposal {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("MemoryProposal([REDACTED])")
    }
}

/// Error returned by a model adapter, deliberately free of content.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryModelError {
    /// Synthetic or host model rejected the request.
    Failed,
}

/// Adapter interface; real provider calls are not enabled by this contract.
pub trait MemoryProposalModel {
    /// Return zero or more proposals and source indexes for arbitrary input text.
    fn propose(
        &self,
        sources: &[MemoryExtractionSource],
    ) -> Result<Vec<MemoryProposal>, MemoryModelError>;
}

/// Model-suggested relation to an existing item; it never performs the mutation.
#[derive(Clone, Eq, PartialEq)]
pub enum MemoryRelation {
    /// No existing item appears to represent the same fact.
    New,
    /// Semantically duplicate of this existing item; keep the existing item.
    DuplicateOf(String),
    /// New candidate updates and may supersede this existing item.
    UpdateOf(String),
    /// Keep both items, but mark their meaning as conflicting.
    ConflictsWith(String),
}

impl fmt::Debug for MemoryRelation {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        let name = match self {
            Self::New => "New",
            Self::DuplicateOf(_) => "DuplicateOf",
            Self::UpdateOf(_) => "UpdateOf",
            Self::ConflictsWith(_) => "ConflictsWith",
        };
        if matches!(self, Self::New) {
            formatter.write_str(name)
        } else {
            write!(formatter, "{name}([REDACTED])")
        }
    }
}

/// Host-resolved candidate and its proposed state transition.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ResolvedMemoryCandidate {
    /// Candidate proposal.
    pub candidate: MemoryCandidate,
    /// Model-suggested relation for a host transaction to verify and apply.
    pub relation: MemoryRelation,
}

/// Model interface for duplicate, conflict, and update detection.
pub trait MemoryRelationshipModel {
    /// Return exactly one relation per new candidate.
    fn relate(
        &self,
        candidates: &[MemoryCandidate],
        existing: &[MemoryCandidate],
    ) -> Result<Vec<MemoryRelation>, MemoryModelError>;
}

/// Validate model-proposed duplicate/conflict/update edges without mutating storage.
pub fn resolve_candidate_relations(
    owner_id: &str,
    candidates: Vec<MemoryCandidate>,
    existing: &[MemoryCandidate],
    model: &impl MemoryRelationshipModel,
) -> Result<Vec<ResolvedMemoryCandidate>, MemoryExtractionError> {
    if candidates
        .iter()
        .any(|candidate| !candidate.is_bound_to(owner_id))
        || existing
            .iter()
            .any(|candidate| !candidate.is_bound_to(owner_id))
    {
        return Err(MemoryExtractionError::IneligibleSource);
    }
    let mut existing_ids = std::collections::HashSet::new();
    if existing
        .iter()
        .any(|candidate| !existing_ids.insert(candidate.memory_id()))
    {
        return Err(MemoryExtractionError::InvalidProposal);
    }
    let relations = model
        .relate(&candidates, existing)
        .map_err(|_| MemoryExtractionError::ModelFailed)?;
    if relations.len() != candidates.len() {
        return Err(MemoryExtractionError::InvalidProposal);
    }
    for relation in &relations {
        let target = match relation {
            MemoryRelation::New => None,
            MemoryRelation::DuplicateOf(id)
            | MemoryRelation::UpdateOf(id)
            | MemoryRelation::ConflictsWith(id) => Some(id),
        };
        if target.is_some_and(|id| !existing_ids.contains(id.as_str())) {
            return Err(MemoryExtractionError::InvalidProposal);
        }
    }
    Ok(candidates
        .into_iter()
        .zip(relations)
        .map(|(candidate, relation)| ResolvedMemoryCandidate {
            candidate,
            relation,
        })
        .collect())
}

/// Content-free extraction validation failure.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MemoryExtractionError {
    /// Input source text or identity was invalid.
    InvalidSource,
    /// Owner authentication was absent, denied, or not scoped to extraction.
    Unauthorized,
    /// Source lineage was ineligible under the current conservative policy.
    IneligibleSource,
    /// Model call failed; no candidate is returned.
    ModelFailed,
    /// Model returned an empty, oversized, duplicate, or unsupported proposal.
    InvalidProposal,
    /// Candidate contract rejected the proposal.
    CandidateRejected,
}

/// Invoke one proposal model and validate every candidate against host-supplied sources.
///
/// This function does not save, admit, or return model output without the exact
/// user-origin lineage indices. One malformed proposal fails the whole batch.
pub fn extract_candidates_for_owner(
    authenticator: &impl MemoryOwnerAuthenticator,
    owner_id: &str,
    model: &impl MemoryProposalModel,
    sources: &[MemoryExtractionSource],
    generation: u64,
) -> Result<Vec<MemoryCandidate>, MemoryExtractionError> {
    let capability = MemoryOwnerCapability::authorize(
        authenticator,
        owner_id,
        MemoryAuthorizationPurpose::MemoryExtract,
    )
    .map_err(|_| MemoryExtractionError::Unauthorized)?;
    extract_candidates(capability, model, sources, generation)
}

/// Lower-level extraction requiring a one-purpose Owner capability. Platform
/// integrations should prefer `extract_candidates_for_owner` so denied auth
/// cannot be accidentally bypassed before model dispatch.
pub(crate) fn extract_candidates(
    capability: MemoryOwnerCapability,
    model: &impl MemoryProposalModel,
    sources: &[MemoryExtractionSource],
    generation: u64,
) -> Result<Vec<MemoryCandidate>, MemoryExtractionError> {
    if !capability.permits(MemoryAuthorizationPurpose::MemoryExtract) {
        return Err(MemoryExtractionError::Unauthorized);
    }
    if generation == 0 || sources.is_empty() {
        return Err(MemoryExtractionError::InvalidSource);
    }
    let owner_id = capability.owner_id();
    if sources.iter().any(|source| source.owner_id != owner_id) {
        return Err(MemoryExtractionError::IneligibleSource);
    }
    let metadata = sources
        .iter()
        .map(|source| source.metadata)
        .collect::<Vec<_>>();
    assess_memory_source_lineage(&metadata).map_err(|error| match error {
        MemorySourceError::InvalidLineage
        | MemorySourceError::InvalidReference
        | MemorySourceError::OwnerMismatch
        | MemorySourceError::DuplicateSource
        | MemorySourceError::Ineligible => MemoryExtractionError::IneligibleSource,
    })?;

    let proposals = model
        .propose(sources)
        .map_err(|_| MemoryExtractionError::ModelFailed)?;
    let mut candidates = Vec::with_capacity(proposals.len());
    for (ordinal, proposal) in proposals.into_iter().enumerate() {
        if proposal.supporting_sources.is_empty()
            || proposal
                .supporting_sources
                .iter()
                .any(|index| *index >= sources.len())
            || proposal
                .supporting_sources
                .iter()
                .enumerate()
                .any(|(position, index)| proposal.supporting_sources[..position].contains(index))
        {
            return Err(MemoryExtractionError::InvalidProposal);
        }
        let supporting = proposal
            .supporting_sources
            .iter()
            .map(|index| sources[*index].metadata)
            .collect::<Vec<_>>();
        let id = extracted_candidate_id(owner_id, generation, &supporting, ordinal)
            .ok_or(MemoryExtractionError::InvalidProposal)?;
        let candidate = MemoryCandidate::new(id, proposal.body, proposal.kind, supporting)
            .map_err(|_| MemoryExtractionError::CandidateRejected)?;
        candidates.push(candidate);
    }
    Ok(candidates)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::memory_contract::MemoryAuthorizationError;
    use std::cell::Cell;

    struct TestAuthenticator;
    impl MemoryOwnerAuthenticator for TestAuthenticator {
        fn authenticate_owner(
            &self,
            owner_id: &str,
            _: MemoryAuthorizationPurpose,
        ) -> Result<(), MemoryAuthorizationError> {
            if owner_id == "owner-synthetic-1" {
                Ok(())
            } else {
                Err(MemoryAuthorizationError::Denied)
            }
        }
    }

    struct DenyAuthenticator;
    impl MemoryOwnerAuthenticator for DenyAuthenticator {
        fn authenticate_owner(
            &self,
            _: &str,
            _: MemoryAuthorizationPurpose,
        ) -> Result<(), MemoryAuthorizationError> {
            Err(MemoryAuthorizationError::Denied)
        }
    }

    struct CountingModel(Cell<usize>);
    impl MemoryProposalModel for CountingModel {
        fn propose(
            &self,
            _: &[MemoryExtractionSource],
        ) -> Result<Vec<MemoryProposal>, MemoryModelError> {
            self.0.set(self.0.get() + 1);
            Ok(Vec::new())
        }
    }

    struct SyntheticModel(Vec<MemoryProposal>);
    impl MemoryProposalModel for SyntheticModel {
        fn propose(
            &self,
            _: &[MemoryExtractionSource],
        ) -> Result<Vec<MemoryProposal>, MemoryModelError> {
            Ok(self.0.clone())
        }
    }

    fn source(message: &str, text: &str) -> MemoryExtractionSource {
        MemoryExtractionSource::new(
            "owner-synthetic-1",
            "conversation-synthetic-1",
            message,
            DataClass::Personal,
            MemorySourceOrigin::UserAuthored,
            text.into(),
        )
        .unwrap()
    }

    fn authorized_extract(
        model: &impl MemoryProposalModel,
        sources: &[MemoryExtractionSource],
        generation: u64,
    ) -> Result<Vec<MemoryCandidate>, MemoryExtractionError> {
        extract_candidates_for_owner(
            &TestAuthenticator,
            "owner-synthetic-1",
            model,
            sources,
            generation,
        )
    }

    #[test]
    fn denied_owner_auth_wrong_purpose_and_foreign_sources_never_reach_proposal_model() {
        let sources = vec![source("message-a", "synthetic authorized source")];
        let model = CountingModel(Cell::new(0));
        assert_eq!(
            extract_candidates_for_owner(
                &DenyAuthenticator,
                "owner-synthetic-1",
                &model,
                &sources,
                1,
            ),
            Err(MemoryExtractionError::Unauthorized),
        );
        assert_eq!(model.0.get(), 0);

        let wrong_purpose = MemoryOwnerCapability::authorize(
            &TestAuthenticator,
            "owner-synthetic-1",
            MemoryAuthorizationPurpose::MemoryRegister,
        )
        .unwrap();
        assert_eq!(
            extract_candidates(wrong_purpose, &model, &sources, 1),
            Err(MemoryExtractionError::Unauthorized),
        );
        assert_eq!(model.0.get(), 0);

        let foreign = vec![
            MemoryExtractionSource::new(
                "different-owner",
                "conversation-synthetic-1",
                "message-b",
                DataClass::Personal,
                MemorySourceOrigin::UserAuthored,
                "foreign synthetic source".into(),
            )
            .unwrap(),
        ];
        assert_eq!(
            extract_candidates_for_owner(
                &TestAuthenticator,
                "owner-synthetic-1",
                &model,
                &foreign,
                1,
            ),
            Err(MemoryExtractionError::IneligibleSource),
        );
        assert_eq!(model.0.get(), 0);
    }

    #[test]
    fn multiple_generic_proposals_are_lineage_bound_without_phrase_rules() {
        let sources = vec![
            source("message-a", "Prefiero respuestas breves y concretas."),
            source("message-b", "On Saturdays I usually go trail running."),
        ];
        let model = SyntheticModel(vec![
            MemoryProposal::new(
                "Prefers concise responses".into(),
                MemoryKind::Preference,
                vec![0],
            ),
            MemoryProposal::new(
                "Enjoys trail running on Saturdays".into(),
                MemoryKind::Episodic,
                vec![1],
            ),
        ]);
        let candidates = authorized_extract(&model, &sources, 4).unwrap();
        assert_eq!(candidates.len(), 2);
        assert_ne!(candidates[0].memory_id(), candidates[1].memory_id());
        assert_eq!(candidates[0].body(), "Prefers concise responses");
        assert_eq!(candidates[1].body(), "Enjoys trail running on Saturdays");
        assert_eq!(candidates[0].provenance().len(), 1);
        assert_eq!(candidates[1].provenance().len(), 1);
    }

    struct SyntheticRelations(Vec<MemoryRelation>);
    impl MemoryRelationshipModel for SyntheticRelations {
        fn relate(
            &self,
            _: &[MemoryCandidate],
            _: &[MemoryCandidate],
        ) -> Result<Vec<MemoryRelation>, MemoryModelError> {
            Ok(self.0.clone())
        }
    }

    #[test]
    fn memory_relation_debug_redacts_referenced_ids() {
        let sources = vec![source("message-a", "Synthetic candidate source.")];
        let candidate = MemoryCandidate::new(
            "memory-candidate".into(),
            "synthetic candidate".into(),
            MemoryKind::Semantic,
            vec![sources[0].metadata],
        )
        .unwrap();
        let sentinel_id = "memory-private-sentinel";
        let relations = [
            MemoryRelation::DuplicateOf(sentinel_id.into()),
            MemoryRelation::UpdateOf(sentinel_id.into()),
            MemoryRelation::ConflictsWith(sentinel_id.into()),
        ];

        for relation in relations {
            let relation_debug = format!("{relation:?}");
            assert!(!relation_debug.contains(sentinel_id));
            assert!(relation_debug.contains("[REDACTED]"));

            let resolved = ResolvedMemoryCandidate {
                candidate: candidate.clone(),
                relation,
            };
            let resolved_debug = format!("{resolved:?}");
            assert!(!resolved_debug.contains(sentinel_id));
            assert!(resolved_debug.contains("[REDACTED]"));
        }
    }

    #[test]
    fn duplicate_conflict_and_update_relations_are_generic_validated_proposals() {
        let sources = vec![source("message-a", "Synthetic text varied by test input.")];
        let proposals = SyntheticModel(vec![
            MemoryProposal::new("same fact".into(), MemoryKind::Semantic, vec![0]),
            MemoryProposal::new("different fact".into(), MemoryKind::Semantic, vec![0]),
            MemoryProposal::new("updated fact".into(), MemoryKind::Preference, vec![0]),
        ]);
        let candidates = authorized_extract(&proposals, &sources, 5).unwrap();
        let existing = vec![
            MemoryCandidate::new(
                "memory-existing".into(),
                "prior fact".into(),
                MemoryKind::Semantic,
                vec![sources[0].metadata],
            )
            .unwrap(),
        ];
        let relationships = SyntheticRelations(vec![
            MemoryRelation::DuplicateOf("memory-existing".into()),
            MemoryRelation::ConflictsWith("memory-existing".into()),
            MemoryRelation::UpdateOf("memory-existing".into()),
        ]);
        let resolved =
            resolve_candidate_relations("owner-synthetic-1", candidates, &existing, &relationships)
                .unwrap();
        assert!(matches!(
            resolved[0].relation,
            MemoryRelation::DuplicateOf(_)
        ));
        assert!(matches!(
            resolved[1].relation,
            MemoryRelation::ConflictsWith(_)
        ));
        assert!(matches!(resolved[2].relation, MemoryRelation::UpdateOf(_)));
    }

    #[test]
    fn relationship_model_cannot_target_missing_items_or_other_owners() {
        let sources = vec![source("message-a", "Synthetic source text.")];
        let candidates = authorized_extract(
            &SyntheticModel(vec![MemoryProposal::new(
                "candidate".into(),
                MemoryKind::Semantic,
                vec![0],
            )]),
            &sources,
            2,
        )
        .unwrap();
        let existing = vec![
            MemoryCandidate::new(
                "memory-existing".into(),
                "prior".into(),
                MemoryKind::Semantic,
                vec![sources[0].metadata],
            )
            .unwrap(),
        ];
        let invalid = SyntheticRelations(vec![MemoryRelation::UpdateOf("missing".into())]);
        assert_eq!(
            resolve_candidate_relations(
                "owner-synthetic-1",
                candidates.clone(),
                &existing,
                &invalid
            ),
            Err(MemoryExtractionError::InvalidProposal),
        );
        let foreign = MemoryCandidate::new(
            "foreign-memory".into(),
            "foreign".into(),
            MemoryKind::Semantic,
            vec![
                MemorySourceMetadata::new(
                    "different-owner",
                    "conversation-synthetic-1",
                    "message-b",
                    DataClass::Personal,
                    MemorySourceOrigin::UserAuthored,
                )
                .unwrap(),
            ],
        )
        .unwrap();
        assert_eq!(
            resolve_candidate_relations(
                "owner-synthetic-1",
                candidates,
                &[foreign],
                &SyntheticRelations(vec![MemoryRelation::New]),
            ),
            Err(MemoryExtractionError::IneligibleSource),
        );
    }

    #[test]
    fn extraction_rejects_mixed_owner_sources_before_calling_the_model() {
        let sources = vec![
            source("message-a", "first synthetic owner input"),
            MemoryExtractionSource::new(
                "different-owner",
                "conversation-synthetic-1",
                "message-b",
                DataClass::Personal,
                MemorySourceOrigin::UserAuthored,
                "second synthetic owner input".into(),
            )
            .unwrap(),
        ];
        let model = SyntheticModel(vec![]);
        assert_eq!(
            authorized_extract(&model, &sources, 1),
            Err(MemoryExtractionError::IneligibleSource),
        );
    }

    #[test]
    fn model_cannot_cite_missing_or_duplicate_sources_or_expand_sensitive_lineage() {
        let sources = vec![source("message-a", "Any useful synthetic text.")];
        let invalid_index = SyntheticModel(vec![MemoryProposal::new(
            "unsupported summary".into(),
            MemoryKind::Semantic,
            vec![1],
        )]);
        assert_eq!(
            authorized_extract(&invalid_index, &sources, 1),
            Err(MemoryExtractionError::InvalidProposal)
        );
        let duplicate_index = SyntheticModel(vec![MemoryProposal::new(
            "repeated source".into(),
            MemoryKind::Semantic,
            vec![0, 0],
        )]);
        assert_eq!(
            authorized_extract(&duplicate_index, &sources, 1),
            Err(MemoryExtractionError::InvalidProposal)
        );

        let secret = MemoryExtractionSource::new(
            "owner-synthetic-1",
            "conversation-synthetic-1",
            "secret-message",
            DataClass::Secret,
            MemorySourceOrigin::UserAuthored,
            "secret-like synthetic input".into(),
        )
        .unwrap();
        assert_eq!(
            authorized_extract(&invalid_index, &[secret], 1),
            Err(MemoryExtractionError::IneligibleSource),
        );
    }
}
