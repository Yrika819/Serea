# Serea

Serea is an offline-first assistant project with two parts: a Rust workspace that implements a durable task runtime, and a Kotlin Android demo app. It is pre-release software. Real AI inference and real capability providers are not active, and real Google Calendar access is off by default.

## Current status

Status words used in this README:

- **Implemented**: the code works locally and has tests in this repository. This is not a production or device certification.
- **Synthetic only**: the code exists but has been exercised only with fakes, fixtures, loopback servers, or test emulators.
- **Off by default**: available only when explicitly enabled at build time.
- **Not approved / disabled**: off, and using it needs a new Owner decision.

| Area | Status | Notes |
|---|---|---|
| Rust runtime: protocol, SQLite storage, task engine, Event Bus, Scheduler | Implemented | Durable transitions, lease fencing, recovery, and event sequencing. |
| Capability registry, policy and approval evaluation, model routing | Implemented (library) | No real capability or model provider is connected. |
| Host process | Synthetic only | Needs the non-default `synthetic` feature. |
| Embedded Core in Android, including Memory | Synthetic only | Opt-in isolated builds; not part of the ordinary app. |
| Android chat history and local tasks with deadline reminders | Implemented | Stored on the device with encryption. |
| Android chat replies | Synthetic only | Deterministic local demo replies. |
| Android Gmail and Calendar screens | Synthetic only | Fake providers with fictional data in default builds. |
| Local on-device model | Synthetic only | Diagnostic code; not connected to the ordinary chat. |
| Real Google Calendar read (Private Beta) | Off by default | The Owner reports one real read on 2026-11-23 with Private Beta v44; not independently verified. See [`android/README.md`](android/README.md). |
| Real Gmail access | Not approved / disabled | Not performed. |
| Live Cloud AI | Not approved / disabled | General Cloud chat sending is switched off in code. |
| Production signing, public distribution, physical-device operation | Not approved / disabled | Not covered by the standing development authorization. |

Not implemented: a GoalLatch provider, a Codex path, real capability providers, and PC pairing.

The retained approval boundaries are recorded in the [development operating model decision](docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md).

## Workspace

| Crate | Role |
|---|---|
| `serea-protocol` | Wire types, schemas, identifiers, and provider interfaces |
| `serea-storage` | SQLite storage (bundled SQLite), migrations, and leases |
| `serea-event-bus` | Event semantics over storage |
| `serea-task-engine` | Task lifecycle and recovery |
| `serea-scheduler` | Durable scheduling and recurrence |
| `serea-capability` | Capability manifest, registry, and action preparation |
| `serea-policy` | Policy evaluation and approval grants |
| `serea-model-router` | Deterministic model selection and call accounting |
| `serea-core` | Construction and lifecycle of the durable components |
| `serea-host` | Host executable (synthetic mode) |
| `serea-android-bridge` | Experimental, synthetic-only bridge from Android to Core |
| `serea-testkit` | Deterministic test doubles |

## Build and test

Requirements: Rust stable (MSRV 1.89.0) with `rustfmt` and `clippy`, Python 3, and a platform C toolchain for bundled SQLite.

```sh
cargo fetch --locked
cargo fmt --all -- --check
cargo check --workspace --all-targets --all-features --offline
cargo test --workspace --all-targets --offline
cargo test --workspace --all-features --offline
cargo clippy --workspace --all-targets --all-features --offline -- -D warnings
cargo test -p serea-host --features synthetic-test-hooks --test host_lifecycle --offline -- --test-threads=1
python3 tests/workspace_smoke.py
python3 -m unittest discover -s tests -p workspace_smoke_tests.py
python3 tools/validate_docs.py docs
```

The offline Cargo commands assume dependencies were fetched first. To check the MSRV, install Rust 1.89.0 and repeat the Cargo commands with `cargo +1.89.0`.

For the Android app, see [`android/README.md`](android/README.md).

## Synthetic Host process

The Host runs only in a `synthetic` feature build and never activates external capabilities. It requires an explicit data directory:

```sh
cargo run -p serea-host --features synthetic -- run --synthetic --data-dir ./serea-data
cargo run -p serea-host --features synthetic -- stop --synthetic --data-dir ./serea-data
```

See [`docs/plans/core-runtime-phase2-report.md`](docs/plans/core-runtime-phase2-report.md) for its scope and recorded limits.

## Evidence and limitations

The closure records ([P2](docs/plans/P2-closure.md), [P3](docs/plans/P3-closure.md)) describe their validation scope and nonclaims. Test and CI results are evidence for the environments they ran in only; they do not prove behavior on every device, guarantee power-loss durability, or certify production readiness.

## License

Serea is licensed under the [MIT License](LICENSE). Third-party and vendored components remain under their respective licenses.
