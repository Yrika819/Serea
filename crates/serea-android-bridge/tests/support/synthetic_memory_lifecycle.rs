use super::*;

#[test]
fn memory_operation_holds_owner_lock_until_completion() {
    let dir = std::env::temp_dir().join(format!("serea-memory-owner-{}", std::process::id()));
    std::fs::create_dir(&dir).unwrap();
    let handle = initialize(dir.join("core.db").to_string_lossy().into_owned()).unwrap();
    assert!(matches!(
        synthetic_memory_queue_completed_chat(
            handle,
            "synthetic-chat-invalid".into(),
            "not-hex".into(),
            "a2".into()
        ),
        Err(BridgeError::InvalidSyntheticInput)
    ));
    with_development_memory_adapter(handle, |_| {
        assert!(matches!(
            STATE.try_lock(),
            Err(std::sync::TryLockError::WouldBlock)
        ));
        Ok(())
    })
    .unwrap();
    let request = synthetic_memory_queue_completed_chat_text(
        handle,
        "synthetic-chat-text".into(),
        "aa".into(),
        "bb".into(),
        1,
        1,
        "Synthetic preference: Lisbon".into(),
        "PERSONAL".into(),
        "USER_AUTHORED".into(),
    )
    .unwrap();
    let result = synthetic_memory_process_and_find_fixture(handle, request.clone()).unwrap();
    assert_eq!(result.split('|').next(), Some(request.as_str()));
    assert!(result.contains("Lisbon"));
    let searched =
        synthetic_memory_search_text_fixture(handle, "Lisbon".into(), "PERSONAL".into()).unwrap();
    let fields = searched.split('|').collect::<Vec<_>>();
    assert_eq!(fields.len(), 3);
    assert_eq!(fields[1], "Synthetic note: Synthetic preference: Lisbon");
    assert_eq!(fields[2], "aa");
    let context =
        synthetic_memory_search_context_fixture(handle, "Lisbon".into(), "PERSONAL".into())
            .unwrap()
            .unwrap();
    assert_eq!(context.memory_id, fields[0]);
    assert_eq!(context.source_conversation_id, "synthetic-chat-text");
    assert_eq!(context.source_message_ids, vec!["aa"]);
    assert_eq!(context.operation_id, request);
    assert_eq!(context.source_generation, 1);
    assert_eq!(context.contract_version, 1);
    assert!(
        synthetic_memory_context_is_current(
            handle,
            context.operation_id.clone(),
            context.memory_id.clone(),
            context.source_conversation_id.clone(),
            context.source_generation,
            context.contract_version,
            context.identity_digest.clone(),
            context.lineage_digest.clone(),
        )
        .unwrap()
    );
    assert!(matches!(
        synthetic_memory_search_text_fixture(handle, "unapproved query".into(), "PERSONAL".into()),
        Err(BridgeError::InvalidSyntheticInput)
    ));
    let deletion_id =
        serea_core::dev_memory::stable_synthetic_deletion_operation_id("synthetic-chat-text", 1, 2)
            .unwrap();
    synthetic_memory_delete_conversation(handle, "synthetic-chat-text".into(), 1, 2, deletion_id)
        .unwrap();
    assert!(
        !synthetic_memory_context_is_current(
            handle,
            context.operation_id.clone(),
            context.memory_id.clone(),
            context.source_conversation_id.clone(),
            context.source_generation,
            context.contract_version,
            context.identity_digest.clone(),
            context.lineage_digest.clone(),
        )
        .unwrap()
    );
    assert!(
        synthetic_memory_search_text_fixture(handle, "Lisbon".into(), "PERSONAL".into())
            .unwrap()
            .is_empty()
    );
    assert!(matches!(
        synthetic_memory_queue_completed_chat_text(
            handle,
            "synthetic-chat-text".into(),
            "aa".into(),
            "bb".into(),
            1,
            1,
            "unapproved data".into(),
            "PERSONAL".into(),
            "USER_AUTHORED".into(),
        ),
        Err(BridgeError::InvalidSyntheticInput)
    ));
    let deletion_id = serea_core::dev_memory::stable_synthetic_deletion_operation_id(
        "synthetic-chat-deleted",
        0,
        1,
    )
    .unwrap();
    synthetic_memory_delete_conversation(
        handle,
        "synthetic-chat-deleted".into(),
        0,
        1,
        deletion_id,
    )
    .unwrap();
    assert!(matches!(
        synthetic_memory_queue_completed_chat(
            handle,
            "synthetic-chat-deleted".into(),
            "a1".into(),
            "a2".into()
        ),
        Err(BridgeError::SyntheticConversationDeleted)
    ));
    close(handle).unwrap();
    let replacement =
        initialize(dir.join("replacement.db").to_string_lossy().into_owned()).unwrap();
    assert_ne!(handle, replacement);
    assert!(matches!(
        synthetic_memory_queue_completed_chat(
            handle,
            "synthetic-chat-stale".into(),
            "a1".into(),
            "a2".into()
        ),
        Err(BridgeError::InvalidHandle)
    ));
    assert!(matches!(
        synthetic_memory_process_and_find_fixture(handle, "synthetic-request".into()),
        Err(BridgeError::InvalidHandle)
    ));
    assert!(matches!(
        synthetic_memory_forget_fixture(handle, "stale".into()),
        Err(BridgeError::InvalidHandle)
    ));
    assert!(
        synthetic_memory_process_and_find_fixture(replacement, "synthetic-request".into())
            .unwrap()
            .is_empty()
    );
    close(replacement).unwrap();
    std::fs::remove_dir_all(dir).unwrap();
}
