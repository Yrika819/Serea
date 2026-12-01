use serea_core::memory_contract::{MemoryOperationIdentity, MemoryOperationIdentityError};

fn identity(
    owner: &str,
    conversation: &str,
    user: &str,
    assistant: &str,
    generation: u64,
    version: u32,
) -> MemoryOperationIdentity {
    MemoryOperationIdentity::new(owner, conversation, user, assistant, generation, version).unwrap()
}

#[test]
fn operation_identity_is_deterministic_and_domain_separates_each_field() {
    let base = identity("owner-a", "conversation-a", "user-a", "assistant-a", 7, 1);
    // Independent SHA-256 vector for the named, length-delimited v1 framing.
    assert_eq!(
        base.as_bytes(),
        &[
            0x75, 0xeb, 0x1d, 0x0f, 0xf7, 0x96, 0x80, 0x3d, 0xef, 0x70, 0x2f, 0xa1, 0xfb, 0x94,
            0x85, 0xdc, 0x3a, 0x44, 0x28, 0x4e, 0x08, 0x8f, 0x17, 0x11, 0xcf, 0x02, 0x7c, 0x5e,
            0x5a, 0x97, 0x91, 0x3b,
        ]
    );
    assert_eq!(
        base,
        identity("owner-a", "conversation-a", "user-a", "assistant-a", 7, 1)
    );
    for changed in [
        identity("owner-b", "conversation-a", "user-a", "assistant-a", 7, 1),
        identity("owner-a", "conversation-b", "user-a", "assistant-a", 7, 1),
        identity("owner-a", "conversation-a", "user-b", "assistant-a", 7, 1),
        identity("owner-a", "conversation-a", "user-a", "assistant-b", 7, 1),
        identity("owner-a", "conversation-a", "user-a", "assistant-a", 8, 1),
        identity("owner-a", "conversation-a", "user-a", "assistant-a", 7, 2),
    ] {
        assert_ne!(base, changed);
    }
}

#[test]
fn length_delimited_fields_defeat_concatenation_boundary_ambiguity() {
    let a = identity("a", "bc", "d", "e", 0, 1);
    let b = identity("ab", "c", "d", "e", 0, 1);
    assert_ne!(a, b);
    for split in 1..64 {
        let joined = "a".repeat(65);
        let left = identity(&joined[..split], &joined[split..], "u", "a", 0, 1);
        for other in (split + 1)..65 {
            let right = identity(&joined[..other], &joined[other..], "u", "a", 0, 1);
            assert_ne!(left, right, "different field boundaries must not alias");
        }
    }
}

#[test]
fn empty_oversize_and_noncanonical_identifiers_and_zero_version_are_rejected() {
    for bad in ["", "two words", "a/b", "é", &"a".repeat(129)] {
        assert_eq!(
            MemoryOperationIdentity::new(bad, "c", "u", "a", 0, 1),
            Err(MemoryOperationIdentityError::InvalidIdentifier)
        );
        assert_eq!(
            MemoryOperationIdentity::new("o", bad, "u", "a", 0, 1),
            Err(MemoryOperationIdentityError::InvalidIdentifier)
        );
        assert_eq!(
            MemoryOperationIdentity::new("o", "c", bad, "a", 0, 1),
            Err(MemoryOperationIdentityError::InvalidIdentifier)
        );
        assert_eq!(
            MemoryOperationIdentity::new("o", "c", "u", bad, 0, 1),
            Err(MemoryOperationIdentityError::InvalidIdentifier)
        );
    }
    assert_eq!(
        MemoryOperationIdentity::new("o", "c", "u", "a", 0, 0),
        Err(MemoryOperationIdentityError::InvalidVersion)
    );
    assert!(
        MemoryOperationIdentity::new(&"a".repeat(128), "c", "u", "a", u64::MAX, u32::MAX).is_ok()
    );
}

#[test]
fn debug_does_not_disclose_source_identifiers() {
    let value = identity(
        "owner-sensitive",
        "conversation-sensitive",
        "user-sensitive",
        "assistant-sensitive",
        7,
        1,
    );
    let debug = format!("{value:?}");
    for source in [
        "owner-sensitive",
        "conversation-sensitive",
        "user-sensitive",
        "assistant-sensitive",
    ] {
        assert!(!debug.contains(source));
    }
}
