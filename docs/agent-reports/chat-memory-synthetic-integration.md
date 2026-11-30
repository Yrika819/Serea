# Chat / Cloud / Embedded Core / Memory Synthetic Integration — 2026-11-30

## Scope and authorization

This continuation builds synthetic-only development paths on PR #278, which remains Draft and targets PR #277. The accepted C-09C fixed-probe runtime is not being modified or manually re-executed. Real provider communication, real credentials, billing, real-user Memory persistence/egress, production signing, physical-device operation, main merge, and Draft-to-Ready remain disabled.

## Implemented in this continuation

- Added a source-set instrumentation test, `EmbeddedCoreChatHistoryIntegrationTest`, that composes `ChatViewModel`, encrypted Room history, the existing test-only HTTPS loopback `MockHttpChatPort`, Usage accounting, and the real Embedded Core lifecycle. Its test response is synthetic; it does not call a Cloud provider or rely on external network access.
- Extended the opt-in Rust Core development Memory adapter with a bounded, durable file-backed queue accepting only P7 development fixtures. File locking serializes adapter open/enqueue/process/Forget across writers; input and queue byte/count limits are enforced; transient extraction errors retry while permanent refusals (including post-Forget generation/tombstone rejection) are removed. Stable request identity deduplicates work and `open_or_recover` tests process-restart recovery.
- Added a feature-gated UniFFI bridge that takes only a synthetic conversation ID and Android message IDs; it creates a fixed canned fixture and never accepts Chat content. The bridge is absent from normal Android composition and requires an explicit isolated-build Gradle opt-in.
- Joined the Android Chat completion observer to that bridge. The joined test now verifies identical request identity, close/reopen of Embedded Core, recovered Rust extraction, Memory search, Forget and refusal of reprocessing after Forget.
- CI runs the fixed Cloud/Core probe and joined Chat/Memory method in separate matrix jobs, each with its own disposable API 35 emulator and one-use namespace. APK DEX, source provenance, exact method, count, IPv4/IPv6 loopback firewall and cleanup checks remain required.

## Verification evidence

- `android-common check` — PASS; shared SDK/AVD volume UUID and configured worktree output location verified. Gradle logged `SEREA_LOCAL_BUILD_DIR=/Volumes/Tahoe - Data/Users/yuta/DevelopmentStorage/AndroidBuild/serea-v13-s1-01b-core-r-b72097e7e5f54a4a`.
- `android-common run ... ./gradlew ... -PsereaEmbeddedCore=true -PsereaEmbeddedCoreSyntheticMemoryIntegrationDev=true :app:compileIsolatedAndroidTestKotlin` — BUILD SUCCESSFUL for x86_64 and arm64 Rust, UniFFI generation, and Android test compilation. An earlier attempt with the CI-signing property was rejected by the existing safety guard before build; rerun without that property succeeded. No local instrumentation/emulator run.
- `cargo fmt --all -- --check` — PASS.
- `cargo test -p serea-core --features p7-memory-integration-dev` — PASS (4 queue-boundary tests plus the crate's other feature-enabled tests: restart/dedup/transient retry/Forget refusal, queue limits and writer exclusivity).
- `cargo check -p serea-android-bridge --features chat-memory-synthetic-integration-dev` — PASS; direct Android-bridge dependency remains Core-only, with the bounded fixture API owned by Core.
- `cargo +1.89.0 clippy --workspace --all-targets --all-features --locked -- -D warnings` — PASS; `python3 tests/workspace_smoke.py` — PASS.
- Cloud/Core artifact/result-decision, runner fence, exact-method/test-only bridge Python tests — PASS (7 + 3); shell syntax and `git diff --check` — PASS.
- Latest pushed-HEAD GitHub runtime/required-check outcome remains pending; first CI attempt exposed workspace/clippy and Windows queue portability issues, now repaired locally. Disposable emulator runtime has also hit host `HOST_INFRA` during libpulse preparation and still requires a successful fresh CI attempt.

## Explicit limits / remaining work

- This is a synthetic fixture bridge, not a general production Memory pipeline. It does not send the user's Chat text to Rust or activate a real Cloud/provider path.
- The Android joined test has compiled but has not yet run on the disposable GitHub emulator. Runtime proof and exact-SHA checks remain open; no passing runtime claim is made before CI completes.
- No APK distribution, real data, provider credentials, or billing is involved.

## Status

The Android Chat → Embedded Core → loopback/Egress+Usage → Room completion observer → feature-gated Rust synthetic queue → P7 save/search → Core close/reopen → Forget/reprocess-refusal path is now connected in one joined instrumentation method. Local build/unit evidence is green; the integration remains **PARTIAL** until the exact joined method passes disposable GitHub CI on the pushed PR HEAD and all required same-SHA checks complete. C-09C's existing fixed probe runs independently in its own matrix job; its PASS is not used as evidence for the joined method.
