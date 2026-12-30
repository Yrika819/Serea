use serea_core::memory_contract::{MemoryOperationReceipt, MemoryOperationReceiptError};

fn operation_id() -> String {
    format!("core-p7-dev-{}", "a".repeat(64))
}

#[test]
fn receipt_binds_operation_identity_lineage_generation_and_contract_without_debugging_them() {
    let identity = [0x11; 32];
    let lineage = [0x22; 32];
    let receipt = MemoryOperationReceipt::new(operation_id(), identity, lineage, 7, 3, 1).unwrap();

    assert_eq!(receipt.operation_id(), operation_id());
    assert_eq!(receipt.identity_digest(), &identity);
    assert_eq!(receipt.lineage_digest(), &lineage);
    assert_eq!(receipt.source_generation(), 7);
    assert_eq!(receipt.owner_generation(), 3);
    assert_eq!(receipt.contract_version(), 1);
    assert_eq!(format!("{receipt:?}"), "MemoryOperationReceipt([REDACTED])");
}

#[test]
fn receipt_rejects_incomplete_or_noncanonical_identity() {
    assert_eq!(
        MemoryOperationReceipt::new("bad id".into(), [1; 32], [2; 32], 1, 1, 1),
        Err(MemoryOperationReceiptError::InvalidOperationId),
    );
    assert_eq!(
        MemoryOperationReceipt::new(operation_id(), [1; 32], [2; 32], 0, 1, 1),
        Err(MemoryOperationReceiptError::InvalidVersion),
    );
    assert_eq!(
        MemoryOperationReceipt::new(operation_id(), [1; 32], [2; 32], 1, 0, 1),
        Err(MemoryOperationReceiptError::InvalidVersion),
    );
    assert_eq!(
        MemoryOperationReceipt::new(operation_id(), [1; 32], [2; 32], 1, 1, 0),
        Err(MemoryOperationReceiptError::InvalidVersion),
    );
    assert_eq!(
        MemoryOperationReceipt::new(operation_id(), [0; 32], [2; 32], 1, 1, 1),
        Err(MemoryOperationReceiptError::EmptyDigest),
    );
    assert_eq!(
        MemoryOperationReceipt::new(operation_id(), [1; 32], [0; 32], 1, 1, 1),
        Err(MemoryOperationReceiptError::EmptyDigest),
    );
}
