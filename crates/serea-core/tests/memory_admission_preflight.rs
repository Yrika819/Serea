use serea_core::memory_contract::{
    MemoryOperationIdentity, MemoryPreflightError, MemorySourceError, MemorySourceMetadata,
    MemorySourceOrigin, preflight_memory_operation,
};
use serea_protocol::DataClass;

fn user_source(classification: DataClass) -> MemorySourceMetadata {
    MemorySourceMetadata {
        classification,
        origin: MemorySourceOrigin::UserAuthored,
    }
}

#[test]
fn preflight_combines_identity_and_lineage_without_granting_admission() {
    let sources = [
        user_source(DataClass::Public),
        user_source(DataClass::Personal),
    ];
    let result = preflight_memory_operation(
        "owner-1",
        "conversation-1",
        "user-1",
        "assistant-1",
        7,
        2,
        &sources,
    )
    .unwrap();

    assert_eq!(result.classification(), DataClass::Personal);
    assert_eq!(
        result.identity(),
        MemoryOperationIdentity::new("owner-1", "conversation-1", "user-1", "assistant-1", 7, 2,)
            .unwrap()
    );
    assert!(!format!("{result:?}").contains("owner-1"));
    assert!(!format!("{result:?}").contains("conversation-1"));
}

#[test]
fn preflight_rejects_unknown_or_non_user_lineage_and_empty_sources() {
    let unknown = [MemorySourceMetadata {
        classification: DataClass::Personal,
        origin: MemorySourceOrigin::Unknown,
    }];
    assert!(matches!(
        preflight_memory_operation("o", "c", "u", "a", 0, 1, &unknown),
        Err(MemoryPreflightError::Source(MemorySourceError::Ineligible))
    ));

    let model_output = [MemorySourceMetadata {
        classification: DataClass::Public,
        origin: MemorySourceOrigin::ModelOutput,
    }];
    assert!(matches!(
        preflight_memory_operation("o", "c", "u", "a", 0, 1, &model_output),
        Err(MemoryPreflightError::Source(MemorySourceError::Ineligible))
    ));
    assert!(matches!(
        preflight_memory_operation("o", "c", "u", "a", 0, 1, &[]),
        Err(MemoryPreflightError::Source(
            MemorySourceError::InvalidLineage
        ))
    ));
}

#[test]
fn preflight_is_identity_bound_to_owner_turn_generation_and_contract() {
    let source = [user_source(DataClass::Personal)];
    let base = preflight_memory_operation("o", "c", "u", "a", 0, 1, &source).unwrap();
    let alternatives = [
        preflight_memory_operation("other", "c", "u", "a", 0, 1, &source).unwrap(),
        preflight_memory_operation("o", "other", "u", "a", 0, 1, &source).unwrap(),
        preflight_memory_operation("o", "c", "other", "a", 0, 1, &source).unwrap(),
        preflight_memory_operation("o", "c", "u", "other", 0, 1, &source).unwrap(),
        preflight_memory_operation("o", "c", "u", "a", 1, 1, &source).unwrap(),
        preflight_memory_operation("o", "c", "u", "a", 0, 2, &source).unwrap(),
    ];
    assert!(
        alternatives
            .iter()
            .all(|other| other.identity() != base.identity())
    );
}
