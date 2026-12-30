use serea_core::memory_contract::{
    MemorySourceError, MemorySourceMetadata, MemorySourceOrigin, assess_memory_source_lineage,
};
use serea_protocol::DataClass;

fn source(classification: DataClass, origin: MemorySourceOrigin) -> MemorySourceMetadata {
    let message = format!(
        "source-{}-{}",
        class_tag(classification),
        origin_tag(origin)
    );
    MemorySourceMetadata::new(
        "owner-1",
        "conversation-1",
        &message,
        classification,
        origin,
    )
    .unwrap()
}

fn class_tag(classification: DataClass) -> u8 {
    match classification {
        DataClass::Public => 1,
        DataClass::Personal => 2,
        DataClass::Private => 3,
        DataClass::Secret => 4,
        DataClass::Credential => 5,
    }
}

fn origin_tag(origin: MemorySourceOrigin) -> u8 {
    match origin {
        MemorySourceOrigin::UserAuthored => 1,
        MemorySourceOrigin::ModelOutput => 2,
        MemorySourceOrigin::GoogleOrigin => 3,
        MemorySourceOrigin::Unknown => 4,
    }
}

#[test]
fn only_user_authored_public_and_personal_sources_are_eligible() {
    let classes = [
        DataClass::Public,
        DataClass::Personal,
        DataClass::Private,
        DataClass::Secret,
        DataClass::Credential,
    ];
    let origins = [
        MemorySourceOrigin::UserAuthored,
        MemorySourceOrigin::ModelOutput,
        MemorySourceOrigin::GoogleOrigin,
        MemorySourceOrigin::Unknown,
    ];
    for class in classes {
        for origin in origins {
            let result = assess_memory_source_lineage(&[source(class, origin)]);
            if origin == MemorySourceOrigin::UserAuthored
                && matches!(class, DataClass::Public | DataClass::Personal)
            {
                assert_eq!(result, Ok(class));
            } else {
                assert!(
                    result.is_err(),
                    "class {class:?} origin {origin:?} must fail closed"
                );
            }
        }
    }
}

#[test]
fn mixed_lineage_inherits_sensitivity_and_rejects_any_ineligible_source() {
    let public = source(DataClass::Public, MemorySourceOrigin::UserAuthored);
    let personal = source(DataClass::Personal, MemorySourceOrigin::UserAuthored);
    assert_eq!(
        assess_memory_source_lineage(&[public, personal]),
        Ok(DataClass::Personal)
    );
    assert_eq!(
        assess_memory_source_lineage(&[personal, public]),
        Ok(DataClass::Personal)
    );
    let unknown = source(DataClass::Public, MemorySourceOrigin::Unknown);
    assert_eq!(
        assess_memory_source_lineage(&[public, unknown]),
        Err(MemorySourceError::Ineligible)
    );
    assert_eq!(
        assess_memory_source_lineage(&[unknown, public]),
        Err(MemorySourceError::Ineligible)
    );
}

#[test]
fn empty_and_oversize_lineage_fail_closed() {
    let public = source(DataClass::Public, MemorySourceOrigin::UserAuthored);
    assert_eq!(
        assess_memory_source_lineage(&[]),
        Err(MemorySourceError::InvalidLineage)
    );
    assert_eq!(
        assess_memory_source_lineage(&[public; 64]),
        Ok(DataClass::Public)
    );
    assert_eq!(
        assess_memory_source_lineage(&[public; 65]),
        Err(MemorySourceError::InvalidLineage)
    );
}
