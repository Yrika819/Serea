//! Feature-gated native synchronization points for synthetic diagnostics only.
use std::sync::{Condvar, Mutex};
use std::time::Duration;

use crate::BridgeError;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Phase {
    Idle,
    Armed,
    Entered,
    Released,
}

type Gate = (Mutex<Phase>, Condvar);
static OPEN_GATE: Gate = (Mutex::new(Phase::Idle), Condvar::new());
static PUBLISH_GATE: Gate = (Mutex::new(Phase::Idle), Condvar::new());
const LIMIT: Duration = Duration::from_secs(60);

fn arm_gate(gate: &Gate) -> Result<(), BridgeError> {
    let mut phase = gate.0.lock().map_err(|_| BridgeError::Internal)?;
    if *phase != Phase::Idle {
        return Err(BridgeError::Internal);
    }
    *phase = Phase::Armed;
    Ok(())
}

fn wait_entered_gate(gate: &Gate) -> Result<(), BridgeError> {
    let phase = gate.0.lock().map_err(|_| BridgeError::Internal)?;
    let (mut phase, timeout) = gate
        .1
        .wait_timeout_while(phase, LIMIT, |current| *current == Phase::Armed)
        .map_err(|_| BridgeError::Internal)?;
    if *phase == Phase::Entered {
        Ok(())
    } else {
        if timeout.timed_out() && *phase == Phase::Armed {
            *phase = Phase::Idle;
            gate.1.notify_all();
        }
        Err(BridgeError::Internal)
    }
}

fn release_gate(gate: &Gate) -> Result<(), BridgeError> {
    let mut phase = gate.0.lock().map_err(|_| BridgeError::Internal)?;
    if *phase != Phase::Entered {
        return Err(BridgeError::Internal);
    }
    *phase = Phase::Released;
    gate.1.notify_all();
    Ok(())
}

fn checkpoint_gate(gate: &Gate) -> Result<(), BridgeError> {
    let mut phase = gate.0.lock().map_err(|_| BridgeError::Internal)?;
    if *phase == Phase::Idle {
        return Ok(());
    }
    if *phase != Phase::Armed {
        return Err(BridgeError::Internal);
    }
    *phase = Phase::Entered;
    gate.1.notify_all();
    let (mut phase, timeout) = gate
        .1
        .wait_timeout_while(phase, LIMIT, |current| *current == Phase::Entered)
        .map_err(|_| BridgeError::Internal)?;
    if *phase == Phase::Released {
        *phase = Phase::Idle;
        return Ok(());
    }
    if timeout.timed_out() && *phase == Phase::Entered {
        *phase = Phase::Idle;
        gate.1.notify_all();
    }
    Err(BridgeError::Internal)
}

pub(crate) fn arm() -> Result<(), BridgeError> {
    arm_gate(&OPEN_GATE)
}

pub(crate) fn wait_entered() -> Result<(), BridgeError> {
    wait_entered_gate(&OPEN_GATE)
}

pub(crate) fn release() -> Result<(), BridgeError> {
    release_gate(&OPEN_GATE)
}

pub(crate) fn checkpoint() -> Result<(), BridgeError> {
    checkpoint_gate(&OPEN_GATE)
}

pub(crate) fn arm_before_publish() -> Result<(), BridgeError> {
    arm_gate(&PUBLISH_GATE)
}

pub(crate) fn wait_before_publish_entered() -> Result<(), BridgeError> {
    wait_entered_gate(&PUBLISH_GATE)
}

pub(crate) fn release_before_publish() -> Result<(), BridgeError> {
    release_gate(&PUBLISH_GATE)
}

pub(crate) fn checkpoint_before_publish() -> Result<(), BridgeError> {
    checkpoint_gate(&PUBLISH_GATE)
}
