use serea_android_bridge::{BridgeError, close, get_status, initialize, schema_version};

#[test]
fn lifecycle_and_invalid_handles() {
    let path =
        std::env::temp_dir().join(format!("serea-bridge-{}-lifecycle.db", std::process::id()));
    let path = path.to_str().unwrap().to_owned();
    let h = initialize(path.clone()).unwrap();
    assert!(get_status(h).unwrap());
    assert!(schema_version(h).unwrap() > 0);
    #[cfg(feature = "chat-memory-synthetic-integration-dev")]
    {
        use serea_android_bridge::{
            SyntheticMemoryApiMutationKind, synthetic_memory_api_delete_fixture,
            synthetic_memory_api_forget_fixture, synthetic_memory_api_list_fixture,
            synthetic_memory_api_search_fixture, synthetic_memory_api_seed_fixture,
        };
        let seed_capability = "gate-c-memory-api-seed-v1".to_owned();
        let list_capability = "gate-c-memory-api-list-v1".to_owned();
        let search_capability = "gate-c-memory-api-search-v1".to_owned();
        let delete_capability = "gate-c-memory-api-delete-v1".to_owned();
        let forget_capability = "gate-c-memory-api-forget-v1".to_owned();
        let seeded_generation = synthetic_memory_api_seed_fixture(h, seed_capability).unwrap();

        let listed = synthetic_memory_api_list_fixture(h, list_capability.clone()).unwrap();
        assert_eq!(listed.generation, seeded_generation);
        assert_eq!(listed.records.len(), 2);
        let searched =
            synthetic_memory_api_search_fixture(h, search_capability.clone(), "Kyoto".to_owned())
                .unwrap();
        assert_eq!(searched.records.len(), 1);
        assert_eq!(searched.records[0].memory_id, "memory-synthetic-kyoto");
        assert_eq!(
            synthetic_memory_api_list_fixture(h, search_capability),
            Err(BridgeError::InvalidSyntheticInput),
        );
        let created_at_ms = searched.records[0].created_at_ms.unwrap();
        let expires_at_ms = searched.records[0].expires_at_ms.unwrap();
        assert!(expires_at_ms > created_at_ms);

        let deleted = synthetic_memory_api_delete_fixture(
            h,
            delete_capability.clone(),
            searched.records[0].memory_id.clone(),
            searched.generation,
        )
        .unwrap();
        assert_eq!(deleted.kind, SyntheticMemoryApiMutationKind::Applied);
        let after_delete = deleted.generation.unwrap();
        assert!(after_delete > searched.generation);
        let stale_delete = synthetic_memory_api_delete_fixture(
            h,
            delete_capability,
            "memory-synthetic-quiet".to_owned(),
            searched.generation,
        )
        .unwrap();
        assert_eq!(stale_delete.kind, SyntheticMemoryApiMutationKind::Stale);
        let remaining = synthetic_memory_api_list_fixture(h, list_capability.clone()).unwrap();
        assert_eq!(remaining.records.len(), 1);
        assert_eq!(remaining.records[0].memory_id, "memory-synthetic-quiet");

        let forgotten_result =
            synthetic_memory_api_forget_fixture(h, forget_capability, remaining.generation)
                .unwrap();
        assert_eq!(
            forgotten_result.kind,
            SyntheticMemoryApiMutationKind::Applied
        );
        let after_forget = forgotten_result.generation.unwrap();
        assert!(after_forget > remaining.generation);
        let forgotten = synthetic_memory_api_list_fixture(h, list_capability.clone()).unwrap();
        assert!(forgotten.records.is_empty());
        assert_eq!(forgotten.generation, after_forget);
        assert_eq!(
            synthetic_memory_api_list_fixture(h, "invalid-capability".to_owned()),
            Err(BridgeError::InvalidSyntheticInput),
        );
    }
    assert_eq!(
        initialize(path.clone()),
        Err(BridgeError::AlreadyInitialized)
    );
    close(h).unwrap();
    assert_eq!(close(h), Err(BridgeError::InvalidHandle));
    assert_eq!(get_status(h), Err(BridgeError::InvalidHandle));
    assert_eq!(schema_version(u64::MAX), Err(BridgeError::InvalidHandle));
    let h2 = initialize(path).unwrap();
    close(h2).unwrap();
    assert_eq!(
        initialize("/dev/null/serea-synthetic.db".to_owned()),
        Err(BridgeError::StorageUnavailable)
    );
}
