use serea_android_bridge::{
    BridgeError, begin_initialization, cancel_initialization, initialize_cancellable,
};

#[test]
fn cancellation_before_native_entry_prevents_database_open_and_consumes_operation() {
    let operation_id = begin_initialization().expect("synthetic operation id");
    let missing_path = std::env::temp_dir().join(format!(
        "serea-cancel-before-entry-{}-{operation_id}.db/missing/core.db",
        std::process::id()
    ));
    assert!(!missing_path.exists());

    assert!(cancel_initialization(operation_id).expect("cancel request"));
    assert_eq!(
        initialize_cancellable(missing_path.to_string_lossy().into_owned(), operation_id),
        Err(BridgeError::Cancelled)
    );
    assert!(
        !missing_path.exists(),
        "cancelled initialization must not create storage"
    );
    assert!(
        !cancel_initialization(operation_id).expect("completed operation is no longer active"),
        "the operation token must be removed when native initialization returns"
    );
}

#[test]
fn cancellation_request_ids_do_not_alias_each_other() {
    let first = begin_initialization().expect("first synthetic operation id");
    let second = begin_initialization().expect("second synthetic operation id");

    assert_ne!(first, second);
    assert!(cancel_initialization(first).expect("first cancellation"));
    assert!(
        cancel_initialization(second).expect("second operation cancellation request"),
        "cancelling the first operation must not consume the second operation's token"
    );
    assert!(!cancel_initialization(first).expect("duplicate request is not new"));
    assert!(!cancel_initialization(second).expect("duplicate request is not new"));
    assert!(!cancel_initialization(u64::MAX).expect("unknown id is fail-closed"));

    for operation_id in [first, second] {
        assert_eq!(
            initialize_cancellable("not-created/cancelled.db".to_owned(), operation_id),
            Err(BridgeError::Cancelled)
        );
    }
}
