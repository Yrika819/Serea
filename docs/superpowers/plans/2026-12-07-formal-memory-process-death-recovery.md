# Formal Memory Room/Rust process-death recovery plan

## Goal and boundaries

Complete plan task 4 in `2026-12-03-room-rust-generation-fence.md` for the opt-in synthetic Gate C lane. Exercise actual Android process termination/restart against the formal Room outbox and Rust Memory API. Production/Gate D activation, real Owner authentication, real data/provider access, local AVDs, and distribution remain out of scope.

## Acceptance criteria

1. **Outbox native-commit / Room-ack boundary:** a host-authorized isolated target creates one synthetic completed-turn operation; real Rust applies it; a source-set-only Room store decorator kills the target process immediately before Room acknowledgement. After process restart and lease expiry, the worker retries the same operation identity, Room acknowledges it, and Rust exposes exactly one resulting memory record.
2. **Room source-deletion commit / Rust tombstone boundary:** after creating a synthetic memory, the harness commits the Room deletion intent and kills the target before calling Rust. A fresh process recovers the same intent, commits the Rust tombstone, completes Room, and retrieval returns no records for the deleted source.
3. **Rust tombstone / Room-completion boundary:** a fresh synthetic source is created; the harness commits the Room intent, calls the real Rust delete API, and kills the process after Rust returns but before Room completion. A fresh process repeats the same deletion operation identity, receives the idempotent Rust result, completes Room, and retrieval remains empty.
4. Each intentional kill has a content-free, unique request marker, a changed PID, a fresh `app.serea.android.isolated` package/data namespace, and cleanup/evidence handled by the existing CI cloud-probe harness. All new phases fail closed outside the disposable API 35/4 KB GitHub emulator.
5. Existing normal/Demo composition remains without Memory ports. No local AVD is started. Tests/evidence are run via GitHub CI; CI test identity/provenance manifests stay exact.

## Implementation sequence (TDD)

1. Add an Android instrumentation test using file-backed Room and a deterministic idempotent fake Core port. Inject failure at `acknowledge`, close/reopen Room, advance beyond the claim lease, retry, and assert the same operation ID is applied once and eventually acknowledged. Run it red, implement only the needed injection/fence behavior, then run green.
2. Add optional internal injection seams to the synthetic runtime factory for an outbox store, deletion Core port, and bounded lease duration. Defaults preserve the existing production composition and synthetic runtime behavior.
3. Add a Debug/synthetic-only formal-runtime process-death receiver harness. Seed only synthetic values; kill at the three boundaries above. Verify after restart through the formal worker/coordinator and protected native Memory API. Do not log source text, memory summaries, credentials, or keys.
4. Extend `ProcessDeathHarnessReceiver` phase authorization/consumption and add an exact CI mode/case that reuses the already allowlisted formal runtime test identity. Retain unique campaign/request IDs, APK provenance/signature checks, IPv4/IPv6 loopback-only firewall evidence, package freshness, and cleanup.
5. Run focused Android/JVM tests and compile locally only (no AVD); then push and rely on the exact disposable CI campaign and required formal matrix. Preserve failed attempts/evidence and use a new campaign identity on retries.
6. Update the room-rust-generation-fence plan/spec evidence with the final SHA, CI run and the exact boundaries demonstrated.

## Failure classification

- Failure before target instrumentation/harness starts: `NOT_EXECUTED`/host infrastructure; do not consume or reuse a campaign identity incorrectly.
- Boundary marker logged and target process killed, but restart/recovery fails: attempted synthetic runtime failure; retain evidence and diagnose without rewriting prior evidence.
- A process kill before an asserted commit marker: the boundary is not proven; do not report the boundary as covered.
- Any evidence indicating non-isolated package, pre-existing DB, unexpected connected device, non-emulator device, non-API35/4KB configuration, or non-loopback egress remains fail-closed.
