use serea_core::memory_contract::{
    MemoryApi, MemoryApiError, MemoryAuthorizationPurpose, MemoryBackend, MemoryCandidate,
    MemoryCandidateError, MemoryKind, MemoryOperationReceipt, MemoryOwnerAuthenticator,
    MemoryOwnerCapability, MemorySearchRequest, MemorySearchResult, MemorySourceMetadata,
    MemorySourceOrigin, preflight_memory_operation,
};
use serea_protocol::DataClass;

fn provenance(class: DataClass, origin: MemorySourceOrigin) -> MemorySourceMetadata {
    MemorySourceMetadata::new(
        "owner-synthetic-1",
        "conversation-1",
        "message-1",
        class,
        origin,
    )
    .unwrap()
}

struct TestAuth;
impl TestAuth {
    fn capability(&self, purpose: MemoryAuthorizationPurpose) -> MemoryOwnerCapability {
        struct Auth;
        impl MemoryOwnerAuthenticator for Auth {
            fn authenticate_owner(
                &self,
                _: &str,
                _: MemoryAuthorizationPurpose,
            ) -> Result<(), serea_core::memory_contract::MemoryAuthorizationError> {
                Ok(())
            }
        }
        MemoryOwnerCapability::authorize(&Auth, "owner-synthetic-1", purpose).unwrap()
    }
}

#[derive(Default)]
struct EmptyBackend {
    calls: usize,
}
impl MemoryBackend for EmptyBackend {
    fn register(
        &mut self,
        _: &MemoryOwnerCapability,
        _: MemoryCandidate,
        receipt: MemoryOperationReceipt,
    ) -> Result<MemoryOperationReceipt, MemoryApiError> {
        self.calls += 1;
        Ok(receipt)
    }
    fn search(
        &self,
        _: &MemoryOwnerCapability,
        request: &MemorySearchRequest,
    ) -> Result<MemorySearchResult, MemoryApiError> {
        Ok(MemorySearchResult {
            candidates: vec![],
            generation: request.generation(),
        })
    }
    fn delete(
        &mut self,
        _: &MemoryOwnerCapability,
        _: &str,
        generation: u64,
    ) -> Result<u64, MemoryApiError> {
        self.calls += 1;
        Ok(generation + 1)
    }
}

#[test]
fn facade_rejects_wrong_capability_before_backend_mutation() {
    let auth = TestAuth;
    let wrong_scope = auth.capability(MemoryAuthorizationPurpose::MemorySearch);
    let mut api = MemoryApi::new(EmptyBackend::default());
    let candidate = MemoryCandidate::new(
        "memory-1".into(),
        "summary".into(),
        MemoryKind::Episodic,
        vec![provenance(
            DataClass::Public,
            MemorySourceOrigin::UserAuthored,
        )],
    )
    .unwrap();
    let receipt = MemoryOperationReceipt::new("op-1".into(), [1; 32], [2; 32], 1, 1).unwrap();
    assert_eq!(
        api.register(wrong_scope, candidate, receipt),
        Err(MemoryApiError::Unauthorized)
    );
}

#[test]
fn register_requires_receipt_for_the_same_owner_generation_and_lineage() {
    let source = provenance(DataClass::Personal, MemorySourceOrigin::UserAuthored);
    let preflight = preflight_memory_operation(
        "owner-synthetic-1",
        "conversation-1",
        "user-message-1",
        "assistant-message-1",
        3,
        1,
        &[source],
    )
    .unwrap();
    let receipt = MemoryOperationReceipt::new(
        "operation-1".into(),
        [7; 32],
        *preflight.lineage_identity().as_bytes(),
        3,
        1,
    )
    .unwrap();
    let candidate = MemoryCandidate::new(
        "memory-1".into(),
        "synthetic personal summary".into(),
        MemoryKind::Semantic,
        vec![source],
    )
    .unwrap();
    let capability = TestAuth.capability(MemoryAuthorizationPurpose::MemoryRegister);
    let mut api = MemoryApi::new(EmptyBackend::default());
    assert!(api.register(capability, candidate, receipt).is_ok());
}

#[test]
fn generic_candidate_requires_bounded_identity_body_and_eligible_provenance() {
    let candidate = MemoryCandidate::new(
        "memory-1".into(),
        "A synthetic preference summary.".into(),
        MemoryKind::Semantic,
        vec![provenance(
            DataClass::Personal,
            MemorySourceOrigin::UserAuthored,
        )],
    )
    .unwrap();
    assert_eq!(candidate.memory_id(), "memory-1");
    assert_eq!(candidate.body(), "A synthetic preference summary.");
    assert_eq!(candidate.kind(), MemoryKind::Semantic);
    assert_eq!(candidate.classification(), DataClass::Personal);
    assert_eq!(candidate.provenance().len(), 1);
    assert!(!format!("{candidate:?}").contains("A synthetic preference summary."));
}

#[test]
fn candidate_rejects_invalid_ids_empty_or_oversized_content_and_disallowed_lineage() {
    assert_eq!(
        MemoryCandidate::new(
            "bad id".into(),
            "summary".into(),
            MemoryKind::Episodic,
            vec![provenance(
                DataClass::Public,
                MemorySourceOrigin::UserAuthored,
            )],
        ),
        Err(MemoryCandidateError::InvalidIdentifier),
    );
    assert_eq!(
        MemoryCandidate::new(
            "memory-1".into(),
            String::new(),
            MemoryKind::Episodic,
            vec![provenance(
                DataClass::Public,
                MemorySourceOrigin::UserAuthored,
            )],
        ),
        Err(MemoryCandidateError::InvalidBody),
    );
    assert_eq!(
        MemoryCandidate::new(
            "memory-1".into(),
            "x".repeat(4097),
            MemoryKind::Episodic,
            vec![provenance(
                DataClass::Public,
                MemorySourceOrigin::UserAuthored,
            )],
        ),
        Err(MemoryCandidateError::BodyTooLarge),
    );
    assert_eq!(
        MemoryCandidate::new(
            "memory-1".into(),
            "summary".into(),
            MemoryKind::Episodic,
            vec![provenance(
                DataClass::Secret,
                MemorySourceOrigin::UserAuthored
            )],
        ),
        Err(MemoryCandidateError::IneligibleProvenance),
    );
}
