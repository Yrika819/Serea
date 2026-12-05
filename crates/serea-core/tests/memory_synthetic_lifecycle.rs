use serea_core::memory_contract::{
    MemoryApi, MemoryApiError, MemoryAuthorizationError, MemoryAuthorizationPurpose, MemoryBackend,
    MemoryCandidate, MemoryKind, MemoryOperationPreflight, MemoryOperationReceipt,
    MemoryOwnerAuthenticator, MemoryOwnerCapability, MemorySearchRequest, MemorySearchResult,
    MemorySourceMetadata, MemorySourceOrigin, preflight_memory_operation,
};
use serea_core::memory_extraction::{
    MemoryExtractionSource, MemoryModelError, MemoryProposal, MemoryProposalModel,
    extract_candidates,
};
use serea_protocol::DataClass;
use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};

const OWNER: &str = "owner-synthetic-e2e";
const INITIAL_GENERATION: u64 = 1;

struct SyntheticAuth;
impl MemoryOwnerAuthenticator for SyntheticAuth {
    fn authenticate_owner(
        &self,
        owner_id: &str,
        _: MemoryAuthorizationPurpose,
    ) -> Result<(), MemoryAuthorizationError> {
        if owner_id == OWNER {
            Ok(())
        } else {
            Err(MemoryAuthorizationError::Denied)
        }
    }
}

struct SyntheticModel(String);
impl MemoryProposalModel for SyntheticModel {
    fn propose(
        &self,
        sources: &[MemoryExtractionSource],
    ) -> Result<Vec<MemoryProposal>, MemoryModelError> {
        assert_eq!(sources.len(), 1);
        Ok(vec![MemoryProposal::new(
            self.0.clone(),
            MemoryKind::Semantic,
            vec![0],
        )])
    }
}

#[derive(Default)]
struct Ledger {
    generation: u64,
    records: BTreeMap<String, (MemoryCandidate, MemoryOperationReceipt)>,
    forgotten: bool,
}

#[derive(Clone, Default)]
struct SyntheticBackend(Arc<Mutex<Ledger>>);

impl MemoryBackend for SyntheticBackend {
    fn register(
        &mut self,
        _: &MemoryOwnerCapability,
        candidate: MemoryCandidate,
        preflight: &MemoryOperationPreflight,
        receipt: MemoryOperationReceipt,
    ) -> Result<MemoryOperationReceipt, MemoryApiError> {
        let mut ledger = self.0.lock().map_err(|_| MemoryApiError::Storage)?;
        if ledger.generation != preflight.source_generation() || ledger.forgotten {
            return Err(MemoryApiError::StaleGeneration);
        }
        if let Some((_, prior)) = ledger.records.get(candidate.memory_id()) {
            return if prior == &receipt {
                Ok(prior.clone())
            } else {
                Err(MemoryApiError::ReceiptMismatch)
            };
        }
        ledger.records.insert(
            candidate.memory_id().to_owned(),
            (candidate, receipt.clone()),
        );
        Ok(receipt)
    }

    fn search(
        &self,
        _: &MemoryOwnerCapability,
        request: &MemorySearchRequest,
    ) -> Result<MemorySearchResult, MemoryApiError> {
        let ledger = self.0.lock().map_err(|_| MemoryApiError::Storage)?;
        if ledger.generation != request.generation() {
            return Err(MemoryApiError::StaleGeneration);
        }
        let candidates = ledger
            .records
            .values()
            .take(usize::from(request.limit()))
            .map(|(candidate, _)| candidate.clone())
            .collect();
        Ok(MemorySearchResult {
            candidates,
            generation: ledger.generation,
        })
    }

    fn delete(
        &mut self,
        _: &MemoryOwnerCapability,
        memory_id: &str,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError> {
        let mut ledger = self.0.lock().map_err(|_| MemoryApiError::Storage)?;
        if ledger.generation != expected_generation || ledger.forgotten {
            return Err(MemoryApiError::StaleGeneration);
        }
        ledger.records.remove(memory_id);
        ledger.generation = ledger
            .generation
            .checked_add(1)
            .ok_or(MemoryApiError::StaleGeneration)?;
        Ok(ledger.generation)
    }

    fn forget_owner(
        &mut self,
        _: &MemoryOwnerCapability,
        expected_generation: u64,
    ) -> Result<u64, MemoryApiError> {
        let mut ledger = self.0.lock().map_err(|_| MemoryApiError::Storage)?;
        if ledger.generation != expected_generation || ledger.forgotten {
            return Err(MemoryApiError::StaleGeneration);
        }
        ledger.records.clear();
        ledger.forgotten = true;
        ledger.generation = ledger
            .generation
            .checked_add(1)
            .ok_or(MemoryApiError::StaleGeneration)?;
        Ok(ledger.generation)
    }
}

struct PreparedCandidate {
    candidate: MemoryCandidate,
    preflight: MemoryOperationPreflight,
    receipt: MemoryOperationReceipt,
}

fn prepare(
    conversation: &str,
    message: &str,
    source_text: &str,
    proposal: &str,
) -> PreparedCandidate {
    let input = vec![
        MemoryExtractionSource::new(
            OWNER,
            conversation,
            message,
            DataClass::Personal,
            MemorySourceOrigin::UserAuthored,
            source_text.to_owned(),
        )
        .unwrap(),
    ];
    let mut candidates = extract_candidates(
        &SyntheticModel(proposal.to_owned()),
        &input,
        INITIAL_GENERATION,
    )
    .unwrap();
    let candidate = candidates.pop().unwrap();
    let metadata = MemorySourceMetadata::new(
        OWNER,
        conversation,
        message,
        DataClass::Personal,
        MemorySourceOrigin::UserAuthored,
    )
    .unwrap();
    let preflight = preflight_memory_operation(
        OWNER,
        conversation,
        &format!("user-{message}"),
        &format!("assistant-{message}"),
        INITIAL_GENERATION,
        1,
        &[metadata],
    )
    .unwrap();
    let receipt = MemoryOperationReceipt::new(
        format!("operation-{conversation}-{message}"),
        *preflight.identity().as_bytes(),
        *preflight.lineage_identity().as_bytes(),
        INITIAL_GENERATION,
        1,
    )
    .unwrap();
    PreparedCandidate {
        candidate,
        preflight,
        receipt,
    }
}

fn capability(purpose: MemoryAuthorizationPurpose) -> MemoryOwnerCapability {
    MemoryOwnerCapability::authorize(&SyntheticAuth, OWNER, purpose).unwrap()
}

#[test]
fn multi_conversation_forget_fences_retrieval_and_stale_regeneration() {
    let first = prepare(
        "conversation-alpha",
        "message-alpha",
        "Synthetic user text in Spanish, unrelated to any fixed phrase.",
        "Prefers brief replies in Spanish",
    );
    let second = prepare(
        "conversation-beta",
        "message-beta",
        "Synthetic user text about weekend activities.",
        "Often goes trail running on Saturdays",
    );
    assert_ne!(first.candidate.memory_id(), second.candidate.memory_id());

    let backend = SyntheticBackend(Arc::new(Mutex::new(Ledger {
        generation: INITIAL_GENERATION,
        ..Ledger::default()
    })));
    let mut api = MemoryApi::new(backend.clone());
    api.register(
        capability(MemoryAuthorizationPurpose::MemoryRegister),
        first.candidate.clone(),
        &first.preflight,
        first.receipt.clone(),
    )
    .unwrap();
    api.register(
        capability(MemoryAuthorizationPurpose::MemoryRegister),
        second.candidate.clone(),
        &second.preflight,
        second.receipt.clone(),
    )
    .unwrap();

    // A new facade over the same synthetic backend models host reconstruction.
    let restarted = MemoryApi::new(backend.clone());
    let before_forget = restarted
        .search(
            capability(MemoryAuthorizationPurpose::MemorySearch),
            &MemorySearchRequest::new("synthetic context".into(), INITIAL_GENERATION, 10).unwrap(),
        )
        .unwrap();
    assert_eq!(before_forget.candidates.len(), 2);

    let mut reopened = MemoryApi::new(backend.clone());
    let after_delete_generation = reopened
        .delete(
            capability(MemoryAuthorizationPurpose::MemoryDelete),
            first.candidate.memory_id(),
            INITIAL_GENERATION,
        )
        .unwrap();
    assert_eq!(after_delete_generation, INITIAL_GENERATION + 1);

    let after_delete = MemoryApi::new(backend.clone());
    assert_eq!(
        after_delete
            .search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("synthetic context".into(), after_delete_generation, 10)
                    .unwrap(),
            )
            .unwrap()
            .candidates
            .len(),
        1,
    );
    let mut stale_race = MemoryApi::new(backend.clone());
    assert_eq!(
        stale_race.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            first.candidate.clone(),
            &first.preflight,
            first.receipt.clone(),
        ),
        Err(MemoryApiError::StaleGeneration),
    );

    let mut before_forget = MemoryApi::new(backend.clone());
    let next_generation = before_forget
        .forget(
            capability(MemoryAuthorizationPurpose::MemoryForget),
            after_delete_generation,
        )
        .unwrap();
    assert_eq!(next_generation, after_delete_generation + 1);

    let after_forget = MemoryApi::new(backend.clone());
    assert_eq!(
        after_forget
            .search(
                capability(MemoryAuthorizationPurpose::MemorySearch),
                &MemorySearchRequest::new("synthetic context".into(), next_generation, 10).unwrap(),
            )
            .unwrap()
            .candidates
            .len(),
        0,
    );
    assert_eq!(
        after_forget.search(
            capability(MemoryAuthorizationPurpose::MemorySearch),
            &MemorySearchRequest::new("synthetic context".into(), INITIAL_GENERATION, 10).unwrap(),
        ),
        Err(MemoryApiError::StaleGeneration),
    );

    let mut stale_retry = MemoryApi::new(backend);
    assert_eq!(
        stale_retry.register(
            capability(MemoryAuthorizationPurpose::MemoryRegister),
            first.candidate,
            &first.preflight,
            first.receipt,
        ),
        Err(MemoryApiError::StaleGeneration),
    );
}
