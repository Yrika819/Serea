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
        "Synthetic preference: Lisbon".into(),
    )
    .unwrap();
    let result = synthetic_memory_process_and_find_fixture(handle, request.clone()).unwrap();
    assert_eq!(result.split('|').next(), Some(request.as_str()));
    assert!(result.contains("Lisbon"));
    let searched = synthetic_memory_search_text_fixture(handle, "Lisbon".into()).unwrap();
    assert!(searched.contains("Synthetic preference: Lisbon"));
    assert!(matches!(
        synthetic_memory_search_text_fixture(handle, "unapproved query".into()),
        Err(BridgeError::InvalidSyntheticInput)
    ));
    synthetic_memory_delete_conversation(handle, "synthetic-chat-text".into()).unwrap();
    assert!(
        synthetic_memory_search_text_fixture(handle, "Lisbon".into())
            .unwrap()
            .is_empty()
    );
    assert!(matches!(
        synthetic_memory_queue_completed_chat_text(
            handle,
            "synthetic-chat-text".into(),
            "aa".into(),
            "bb".into(),
            "unapproved data".into()
        ),
        Err(BridgeError::InvalidSyntheticInput)
    ));
    synthetic_memory_delete_conversation(handle, "synthetic-chat-deleted".into()).unwrap();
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
