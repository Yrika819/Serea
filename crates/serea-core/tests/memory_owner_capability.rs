use serea_core::memory_contract::{
    MemoryAuthorizationError, MemoryAuthorizationPurpose, MemoryOwnerAuthenticator,
    MemoryOwnerCapability,
};

struct SyntheticOwnerAuth {
    authenticated: bool,
}

impl MemoryOwnerAuthenticator for SyntheticOwnerAuth {
    fn authenticate_owner(
        &self,
        owner_id: &str,
        purpose: MemoryAuthorizationPurpose,
    ) -> Result<(), MemoryAuthorizationError> {
        if !self.authenticated || owner_id != "owner-synthetic-1" {
            return Err(MemoryAuthorizationError::Denied);
        }
        assert_eq!(purpose, MemoryAuthorizationPurpose::MemoryRegister);
        Ok(())
    }
}

#[test]
fn owner_capability_is_issued_only_after_purpose_bound_host_authentication() {
    let authenticator = SyntheticOwnerAuth {
        authenticated: true,
    };
    let capability = MemoryOwnerCapability::authorize(
        &authenticator,
        "owner-synthetic-1",
        MemoryAuthorizationPurpose::MemoryRegister,
    )
    .unwrap();
    assert_eq!(capability.owner_id(), "owner-synthetic-1");
    assert_eq!(
        capability.purpose(),
        MemoryAuthorizationPurpose::MemoryRegister
    );
    assert!(!format!("{capability:?}").contains("owner-synthetic-1"));
}

#[test]
fn unauthenticated_or_wrong_owner_requests_receive_no_capability() {
    let unauthenticated = SyntheticOwnerAuth {
        authenticated: false,
    };
    assert!(matches!(
        MemoryOwnerCapability::authorize(
            &unauthenticated,
            "owner-synthetic-1",
            MemoryAuthorizationPurpose::MemoryRegister,
        ),
        Err(MemoryAuthorizationError::Denied),
    ));

    let authenticated = SyntheticOwnerAuth {
        authenticated: true,
    };
    assert!(matches!(
        MemoryOwnerCapability::authorize(
            &authenticated,
            "attacker-selected-owner",
            MemoryAuthorizationPurpose::MemoryRegister,
        ),
        Err(MemoryAuthorizationError::Denied),
    ));
}

#[test]
fn capability_cannot_be_reused_for_a_different_sensitive_purpose() {
    let authenticator = SyntheticOwnerAuth {
        authenticated: true,
    };
    let register = MemoryOwnerCapability::authorize(
        &authenticator,
        "owner-synthetic-1",
        MemoryAuthorizationPurpose::MemoryRegister,
    )
    .unwrap();
    assert!(!register.permits(MemoryAuthorizationPurpose::MemoryDelete));
    assert!(!register.permits(MemoryAuthorizationPurpose::MemoryForget));
}
