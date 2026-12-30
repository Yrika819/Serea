use serea_core::memory_contract::{
    MemoryOperationIdentity, MemoryPreflightError, MemorySourceError, MemorySourceMetadata,
    MemorySourceOrigin, preflight_memory_operation,
};
use serea_protocol::DataClass;

fn source(
    owner: &str,
    conversation: &str,
    message: &str,
    classification: DataClass,
    origin: MemorySourceOrigin,
) -> MemorySourceMetadata {
    MemorySourceMetadata::new(owner, conversation, message, classification, origin).unwrap()
}

fn user_source(classification: DataClass, message: &str) -> MemorySourceMetadata {
    source(
        "owner-1",
        "conversation-1",
        message,
        classification,
        MemorySourceOrigin::UserAuthored,
    )
}

#[test]
fn preflight_combines_identity_and_lineage_without_granting_admission() {
    let sources = [
        user_source(DataClass::Public, "source-public"),
        user_source(DataClass::Personal, "source-personal"),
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
    let unknown = [source(
        "owner-1",
        "conversation-1",
        "source-unknown",
        DataClass::Personal,
        MemorySourceOrigin::Unknown,
    )];
    assert!(matches!(
        preflight_memory_operation("o", "c", "u", "a", 0, 1, &unknown),
        Err(MemoryPreflightError::Source(MemorySourceError::Ineligible))
    ));

    let model_output = [source(
        "owner-1",
        "conversation-1",
        "source-model",
        DataClass::Public,
        MemorySourceOrigin::ModelOutput,
    )];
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
fn source_references_reuse_the_canonical_identifier_bounds_without_disclosure() {
    let allowed = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-";
    for byte in 0u8..=127 {
        let message = format!("a{}b", char::from(byte));
        let result = MemorySourceMetadata::new(
            "owner-1",
            "conversation-1",
            &message,
            DataClass::Public,
            MemorySourceOrigin::UserAuthored,
        );
        if allowed.contains(&byte) {
            assert!(result.is_ok(), "ASCII byte {byte} should be allowed");
        } else {
            assert_eq!(result, Err(MemorySourceError::InvalidReference));
        }
    }
    assert!(
        MemorySourceMetadata::new(
            "owner-1",
            "conversation-1",
            &"m".repeat(128),
            DataClass::Public,
            MemorySourceOrigin::UserAuthored,
        )
        .is_ok()
    );
    assert_eq!(
        MemorySourceMetadata::new(
            "owner-1",
            "conversation-1",
            "m-é",
            DataClass::Public,
            MemorySourceOrigin::UserAuthored,
        ),
        Err(MemorySourceError::InvalidReference)
    );
    assert_eq!(
        MemorySourceMetadata::new(
            "owner-1",
            "conversation-1",
            &"m".repeat(129),
            DataClass::Public,
            MemorySourceOrigin::UserAuthored,
        ),
        Err(MemorySourceError::InvalidReference)
    );
}

#[test]
fn preflight_binds_lineage_to_same_owner_and_redacted_stable_source_references() {
    let single_source = [user_source(DataClass::Public, "source-public")];
    let single =
        preflight_memory_operation("owner-1", "conversation-1", "u", "a", 0, 1, &single_source)
            .unwrap();
    // Independent SHA-256 vector for the owner/conversation/source-bound lineage framing.
    assert_eq!(
        single.lineage_identity().as_bytes(),
        &[
            0xc5, 0x09, 0x1b, 0xf2, 0x41, 0x07, 0x79, 0x05, 0x48, 0xcc, 0x28, 0xec, 0x57, 0xc8,
            0x00, 0x30, 0x5e, 0x5a, 0xb2, 0x40, 0x33, 0xcf, 0xec, 0x0f, 0x34, 0x8b, 0x82, 0xca,
            0x40, 0x87, 0xe9, 0x59,
        ]
    );
    let one = user_source(DataClass::Public, "source-1");
    let two = user_source(DataClass::Personal, "source-2");
    let forward =
        preflight_memory_operation("owner-1", "conversation-1", "u", "a", 0, 1, &[one, two])
            .unwrap();
    let reverse =
        preflight_memory_operation("owner-1", "conversation-1", "u", "a", 0, 1, &[two, one])
            .unwrap();
    assert_eq!(forward.lineage_identity(), reverse.lineage_identity());
    let next_generation =
        preflight_memory_operation("owner-1", "conversation-1", "u", "a", 1, 1, &[one, two])
            .unwrap();
    assert_ne!(
        forward.lineage_identity(),
        next_generation.lineage_identity()
    );
    assert_eq!(forward.classification(), DataClass::Personal);
    assert!(!format!("{forward:?}").contains("source-1"));
    assert!(!format!("{forward:?}").contains("owner-1"));

    let other_owner_source = [source(
        "owner-2",
        "conversation-1",
        "source-1",
        DataClass::Public,
        MemorySourceOrigin::UserAuthored,
    )];
    assert!(matches!(
        preflight_memory_operation(
            "owner-1",
            "conversation-1",
            "u",
            "a",
            0,
            1,
            &other_owner_source
        ),
        Err(MemoryPreflightError::Source(
            MemorySourceError::OwnerMismatch
        ))
    ));
    assert!(matches!(
        preflight_memory_operation("owner-1", "conversation-1", "u", "a", 0, 1, &[one, one]),
        Err(MemoryPreflightError::Source(
            MemorySourceError::DuplicateSource
        ))
    ));
    let other_conversation_source = [source(
        "owner-1",
        "conversation-2",
        "source-1",
        DataClass::Public,
        MemorySourceOrigin::UserAuthored,
    )];
    let other_conversation = preflight_memory_operation(
        "owner-1",
        "conversation-1",
        "u",
        "a",
        0,
        1,
        &other_conversation_source,
    )
    .unwrap();
    assert_ne!(
        forward.lineage_identity(),
        other_conversation.lineage_identity()
    );

    let changed_source = [user_source(DataClass::Public, "source-3")];
    let changed =
        preflight_memory_operation("owner-1", "conversation-1", "u", "a", 0, 1, &changed_source)
            .unwrap();
    assert_ne!(forward.lineage_identity(), changed.lineage_identity());
    let changed_class_source = [user_source(DataClass::Personal, "source-public")];
    let changed_class = preflight_memory_operation(
        "owner-1",
        "conversation-1",
        "u",
        "a",
        0,
        1,
        &changed_class_source,
    )
    .unwrap();
    assert_ne!(
        preflight_memory_operation("owner-1", "conversation-1", "u", "a", 0, 1, &[one])
            .unwrap()
            .lineage_identity(),
        changed_class.lineage_identity()
    );
}

#[test]
fn preflight_is_identity_bound_to_owner_turn_generation_and_contract() {
    let base_source = [source(
        "o",
        "c",
        "source-one",
        DataClass::Personal,
        MemorySourceOrigin::UserAuthored,
    )];
    let base = preflight_memory_operation("o", "c", "u", "a", 0, 1, &base_source).unwrap();
    let sources_for = |owner: &str, conversation: &str| {
        [source(
            owner,
            conversation,
            "source-one",
            DataClass::Personal,
            MemorySourceOrigin::UserAuthored,
        )]
    };
    let other_owner = sources_for("other", "c");
    let other_conversation = sources_for("o", "other");
    let alternatives = [
        preflight_memory_operation("other", "c", "u", "a", 0, 1, &other_owner).unwrap(),
        preflight_memory_operation("o", "other", "u", "a", 0, 1, &other_conversation).unwrap(),
        preflight_memory_operation("o", "c", "other", "a", 0, 1, &base_source).unwrap(),
        preflight_memory_operation("o", "c", "u", "other", 0, 1, &base_source).unwrap(),
        preflight_memory_operation("o", "c", "u", "a", 1, 1, &base_source).unwrap(),
        preflight_memory_operation("o", "c", "u", "a", 0, 2, &base_source).unwrap(),
    ];
    assert!(
        alternatives
            .iter()
            .all(|other| other.identity() != base.identity())
    );
}
