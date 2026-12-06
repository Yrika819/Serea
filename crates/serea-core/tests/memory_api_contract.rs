use serea_core::memory_contract::{
    MemoryApi, MemoryApiError, MemoryAuthorizationPurpose, MemoryBackend, MemoryCandidate,
    MemoryCandidateError, MemoryKind, MemoryListRequest, MemoryListResult, MemoryOperationReceipt,
    MemoryOwnerAuthenticator, MemoryOwnerCapability, MemoryRecordMetadata, MemorySearchRequest,
    MemorySearchResult, MemorySourceMetadata, MemorySourceOrigin, preflight_memory_operation,
};
use serea_protocol::DataClass;
use serea_storage::MemoryRetentionKind;
use std::sync::{
    Arc,
    atomic::{AtomicUsize, Ordering},
};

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

#[derive(Clone, Default)]
struct EmptyBackend {
    calls: Arc<AtomicUsize>,
}
impl MemoryBackend for EmptyBackend {
    fn register(
        &mut self,
        _: &MemoryOwnerCapability,
        _: MemoryCandidate,
        _: &serea_core::memory_contract::MemoryOperationPreflight,
        receipt: MemoryOperationReceipt,
    ) -> Result<MemoryOperationReceipt, MemoryApiError> {
        self.calls.fetch_add(1, Ordering::SeqCst);
        Ok(receipt)
    }
    fn list(
        &self,
        _: &MemoryOwnerCapability,
        request: &MemoryListRequest,
    ) -> Result<MemoryListResult, MemoryApiError> {
        self.calls.fetch_add(1, Ordering::SeqCst);
        MemoryListResult::new(vec![], None, request.generation())
    }
    fn search(
        &self,
        _: &MemoryOwnerCapability,
        request: &MemorySearchRequest,
    ) -> Result<MemorySearchResult, MemoryApiError> {
        Ok(MemorySearchResult {
            candidates: vec![],
            metadata: Vec::new(),
            generation: request.generation(),
        })
    }
    fn delete(
        &mut self,
        _: &MemoryOwnerCapability,
        _: &str,
        generation: u64,
    ) -> Result<u64, MemoryApiError> {
        self.calls.fetch_add(1, Ordering::SeqCst);
        Ok(generation + 1)
    }
    fn forget_owner(
        &mut self,
        _: &MemoryOwnerCapability,
        generation: u64,
    ) -> Result<u64, MemoryApiError> {
        self.calls.fetch_add(1, Ordering::SeqCst);
        Ok(generation + 1)
    }
}

#[test]
fn list_requires_its_own_owner_capability_and_validates_bounded_pages() {
    let backend = EmptyBackend::default();
    let calls = backend.calls.clone();
    let api = MemoryApi::new(backend);
    let request = MemoryListRequest::new(3, None, 10).unwrap();
    assert_eq!(
        api.list(
            TestAuth.capability(MemoryAuthorizationPurpose::MemorySearch),
            &request
        ),
        Err(MemoryApiError::Unauthorized)
    );
    assert_eq!(calls.load(Ordering::SeqCst), 0);
    assert_eq!(
        api.list(
            TestAuth.capability(MemoryAuthorizationPurpose::MemoryList),
            &request
        ),
        Ok(MemoryListResult::new(vec![], None, 3).unwrap())
    );
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    assert_eq!(
        MemoryListRequest::new(0, None, 10),
        Err(MemoryApiError::InvalidRequest)
    );
    assert_eq!(
        MemoryListRequest::new(3, Some("bad/id".into()), 10),
        Err(MemoryApiError::InvalidRequest)
    );
}

#[test]
fn list_lifecycle_metadata_is_valid_and_bound_to_the_matching_candidate() {
    let candidate = MemoryCandidate::new(
        "memory-metadata-1".into(),
        "synthetic metadata fixture".into(),
        MemoryKind::Episodic,
        vec![provenance(
            DataClass::Personal,
            MemorySourceOrigin::UserAuthored,
        )],
    )
    .unwrap();
    let metadata = MemoryRecordMetadata::new("memory-metadata-1".into(), 100, 200).unwrap();
    let result =
        MemoryListResult::new_with_metadata(vec![candidate.clone()], vec![metadata], None, 3)
            .unwrap();
    assert_eq!(result.metadata()[0].memory_id(), candidate.memory_id());
    assert_eq!(result.metadata()[0].created_at_ms(), 100);
    assert_eq!(result.metadata()[0].expires_at_ms(), 200);
    assert_eq!(
        MemoryRecordMetadata::new("memory-metadata-1".into(), 200, 200),
        Err(MemoryApiError::InvalidRequest),
    );
    assert_eq!(
        MemoryListResult::new_with_metadata(vec![candidate.clone()], Vec::new(), None, 3,),
        Err(MemoryApiError::InvalidRequest),
    );
    assert_eq!(
        MemoryListResult::new_with_metadata(
            vec![candidate],
            vec![MemoryRecordMetadata::new("memory-other".into(), 100, 200).unwrap()],
            None,
            3,
        ),
        Err(MemoryApiError::InvalidRequest),
    );
}

#[test]
fn facade_rejects_wrong_capability_before_backend_mutation() {
    let auth = TestAuth;
    let wrong_scope = auth.capability(MemoryAuthorizationPurpose::MemorySearch);
    let backend = EmptyBackend::default();
    let calls = backend.calls.clone();
    let mut api = MemoryApi::new(backend);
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
    let source = provenance(DataClass::Public, MemorySourceOrigin::UserAuthored);
    let preflight = preflight_memory_operation(
        "owner-synthetic-1",
        "conversation-1",
        "user-1",
        "assistant-1",
        1,
        1,
        &[source],
    )
    .unwrap();
    let receipt = MemoryOperationReceipt::new(
        "op-1".into(),
        *preflight.identity().as_bytes(),
        *preflight.lineage_identity().as_bytes(),
        1,
        1,
        1,
    )
    .unwrap();
    assert_eq!(
        api.register(wrong_scope, candidate, &preflight, receipt),
        Err(MemoryApiError::Unauthorized)
    );
    assert_eq!(calls.load(Ordering::SeqCst), 0);
}

#[test]
fn register_requires_receipt_for_the_same_owner_generation_and_lineage() {
    let source = provenance(DataClass::Personal, MemorySourceOrigin::UserAuthored);
    let additional_source = MemorySourceMetadata::new(
        "owner-synthetic-1",
        "conversation-1",
        "message-2",
        DataClass::Personal,
        MemorySourceOrigin::UserAuthored,
    )
    .unwrap();
    let preflight = preflight_memory_operation(
        "owner-synthetic-1",
        "conversation-1",
        "user-message-1",
        "assistant-message-1",
        3,
        1,
        &[source, additional_source],
    )
    .unwrap();
    let receipt = MemoryOperationReceipt::new(
        "operation-1".into(),
        *preflight.identity().as_bytes(),
        *preflight.lineage_identity().as_bytes(),
        3,
        1,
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
    let backend = EmptyBackend::default();
    let calls = backend.calls.clone();
    let mut api = MemoryApi::new(backend);
    let wrong_identity = MemoryOperationReceipt::new(
        "operation-1".into(),
        [9; 32],
        *preflight.lineage_identity().as_bytes(),
        3,
        1,
        1,
    )
    .unwrap();
    assert_eq!(
        api.register(
            TestAuth.capability(MemoryAuthorizationPurpose::MemoryRegister),
            candidate.clone(),
            &preflight,
            wrong_identity,
        ),
        Err(MemoryApiError::ReceiptMismatch),
    );
    assert_eq!(calls.load(Ordering::SeqCst), 0);
    assert!(
        api.register(capability, candidate, &preflight, receipt)
            .is_ok()
    );
    assert_eq!(calls.load(Ordering::SeqCst), 1);
}

struct ForeignSearchBackend(MemorySearchResult);
impl MemoryBackend for ForeignSearchBackend {
    fn register(
        &mut self,
        _: &MemoryOwnerCapability,
        _: MemoryCandidate,
        _: &serea_core::memory_contract::MemoryOperationPreflight,
        _: MemoryOperationReceipt,
    ) -> Result<MemoryOperationReceipt, MemoryApiError> {
        Err(MemoryApiError::Storage)
    }
    fn search(
        &self,
        _: &MemoryOwnerCapability,
        _: &MemorySearchRequest,
    ) -> Result<MemorySearchResult, MemoryApiError> {
        Ok(self.0.clone())
    }
    fn list(
        &self,
        _: &MemoryOwnerCapability,
        _: &MemoryListRequest,
    ) -> Result<MemoryListResult, MemoryApiError> {
        MemoryListResult::new(self.0.candidates.clone(), None, self.0.generation)
    }
    fn delete(
        &mut self,
        _: &MemoryOwnerCapability,
        _: &str,
        _: u64,
    ) -> Result<u64, MemoryApiError> {
        Err(MemoryApiError::Storage)
    }
    fn forget_owner(&mut self, _: &MemoryOwnerCapability, _: u64) -> Result<u64, MemoryApiError> {
        Err(MemoryApiError::Storage)
    }
}

#[test]
fn forget_requires_its_own_capability_and_advances_generation() {
    let backend = EmptyBackend::default();
    let calls = backend.calls.clone();
    let mut api = MemoryApi::new(backend);
    let wrong_scope = TestAuth.capability(MemoryAuthorizationPurpose::MemoryDelete);
    assert_eq!(
        api.forget(wrong_scope, 5),
        Err(MemoryApiError::Unauthorized)
    );
    assert_eq!(calls.load(Ordering::SeqCst), 0);

    let capability = TestAuth.capability(MemoryAuthorizationPurpose::MemoryForget);
    assert_eq!(api.forget(capability, 5), Ok(6));
    assert_eq!(calls.load(Ordering::SeqCst), 1);
}

#[test]
fn search_rejects_foreign_owner_results_even_if_backend_returns_them() {
    let foreign_metadata = MemorySourceMetadata::new(
        "foreign-owner",
        "conversation-foreign",
        "message-foreign",
        DataClass::Personal,
        MemorySourceOrigin::UserAuthored,
    )
    .unwrap();
    let foreign_candidate = MemoryCandidate::new(
        "foreign-memory".into(),
        "synthetic foreign text".into(),
        MemoryKind::Semantic,
        vec![foreign_metadata],
    )
    .unwrap();
    let backend = ForeignSearchBackend(MemorySearchResult {
        candidates: vec![foreign_candidate.clone()],
        metadata: Vec::new(),
        generation: 8,
    });
    let api = MemoryApi::new(backend);
    let capability = TestAuth.capability(MemoryAuthorizationPurpose::MemorySearch);
    let request = MemorySearchRequest::new("synthetic query".into(), 8, 10).unwrap();
    assert_eq!(
        api.search(capability, &request),
        Err(MemoryApiError::Unauthorized)
    );
    let list_api = MemoryApi::new(ForeignSearchBackend(MemorySearchResult {
        candidates: vec![foreign_candidate],
        metadata: Vec::new(),
        generation: 8,
    }));
    assert_eq!(
        list_api.list(
            TestAuth.capability(MemoryAuthorizationPurpose::MemoryList),
            &MemoryListRequest::new(8, None, 10).unwrap(),
        ),
        Err(MemoryApiError::Unauthorized)
    );
}

#[test]
fn search_lifecycle_metadata_is_aligned_and_generation_fenced() {
    let candidate = MemoryCandidate::new(
        "memory-search-metadata-1".into(),
        "synthetic lifecycle metadata".into(),
        MemoryKind::Episodic,
        vec![provenance(
            DataClass::Public,
            MemorySourceOrigin::UserAuthored,
        )],
    )
    .unwrap();
    let metadata =
        MemoryRecordMetadata::new("memory-search-metadata-1".into(), 100, 10_000).unwrap();
    let result =
        MemorySearchResult::new_with_metadata(vec![candidate.clone()], vec![metadata.clone()], 8)
            .unwrap();
    let api = MemoryApi::new(ForeignSearchBackend(result));
    let request = MemorySearchRequest::new("synthetic".into(), 8, 10).unwrap();
    let searched = api
        .search(
            TestAuth.capability(MemoryAuthorizationPurpose::MemorySearch),
            &request,
        )
        .unwrap();
    assert_eq!(searched.metadata, vec![metadata]);

    let mismatched =
        MemoryRecordMetadata::new("memory-search-metadata-other".into(), 100, 10_000).unwrap();
    assert_eq!(
        MemorySearchResult::new_with_metadata(vec![candidate.clone()], vec![mismatched.clone()], 8),
        Err(MemoryApiError::InvalidRequest),
    );
    let malformed = MemorySearchResult {
        candidates: vec![candidate],
        metadata: vec![mismatched],
        generation: 8,
    };
    let api = MemoryApi::new(ForeignSearchBackend(malformed));
    assert_eq!(
        api.search(
            TestAuth.capability(MemoryAuthorizationPurpose::MemorySearch),
            &request
        ),
        Err(MemoryApiError::InvalidRequest),
    );
}

#[test]
fn candidate_kinds_map_to_accepted_adr_0043_retention_classes() {
    assert_eq!(
        MemoryKind::Working.retention_kind(),
        MemoryRetentionKind::Working
    );
    assert_eq!(
        MemoryKind::Episodic.retention_kind(),
        MemoryRetentionKind::Episodic
    );
    assert_eq!(
        MemoryKind::Semantic.retention_kind(),
        MemoryRetentionKind::Semantic
    );
    assert_eq!(
        MemoryKind::Preference.retention_kind(),
        MemoryRetentionKind::Preference
    );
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
