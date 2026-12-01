use super::*;

#[test]
fn memory_operation_holds_owner_lock_until_completion() {
    let dir = std::env::temp_dir().join(format!("serea-memory-owner-{}", std::process::id()));
    std::fs::create_dir(&dir).unwrap();
    let handle = initialize(dir.join("core.db").to_string_lossy().into_owned()).unwrap();
    with_development_memory_adapter(|_| {
        assert!(matches!(
            STATE.try_lock(),
            Err(std::sync::TryLockError::WouldBlock)
        ));
        Ok(())
    })
    .unwrap();
    close(handle).unwrap();
    assert!(matches!(
        with_development_memory_adapter(|_| Ok(())),
        Err(BridgeError::InvalidHandle)
    ));
    std::fs::remove_dir_all(dir).unwrap();
}
