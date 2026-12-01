# Chat / Cloud / Embedded Core / Memory Synthetic Integration — 2026-11-30

## Scope and authorization

This continuation builds synthetic-only development paths on PR #278, which remains Draft and targets PR #277. The accepted C-09C fixed-probe runtime is not being modified or manually re-executed. Real provider communication, real credentials, billing, real-user Memory persistence/egress, production signing, physical-device operation, main merge, and Draft-to-Ready remain disabled.

## Implemented in this continuation

- Added a source-set instrumentation test, `EmbeddedCoreChatHistoryIntegrationTest`, that composes `ChatViewModel`, encrypted Room history, the existing test-only HTTPS loopback `MockHttpChatPort`, Usage accounting, and the real Embedded Core lifecycle. Its test response is synthetic; it does not call a Cloud provider or rely on external network access.
- Extended the opt-in Rust Core development Memory adapter with a bounded, durable file-backed queue accepting only P7 development fixtures. File locking serializes adapter open/enqueue/process/Forget across writers; input and queue byte/count limits are enforced; transient extraction errors retry while permanent refusals (including post-Forget generation/tombstone rejection) are removed. Stable request identity deduplicates work and `open_or_recover` tests process-restart recovery.
- Added a feature-gated UniFFI bridge that takes only a synthetic conversation ID and Android message IDs; it creates a fixed canned fixture and never accepts Chat content. The bridge is absent from normal Android composition and requires an explicit isolated-build Gradle opt-in.
- Joined the Android Chat completion observer to that bridge. The joined test verifies one fixture's request identity, Core close/reopen before processing, Rust extraction and Memory search, Forget and refusal of reprocessing after Forget. This does not test reopening after Memory has been saved.
- CI runs the fixed Cloud/Core probe and joined Chat/Memory method in separate matrix jobs, each with its own disposable API 35 emulator and one-use namespace. APK DEX, source provenance, exact method, count, IPv4/IPv6 loopback firewall and cleanup checks remain required.

## Verification evidence

- `android-common check` — PASS; shared SDK/AVD volume UUID and configured worktree output location verified. Gradle logged `SEREA_LOCAL_BUILD_DIR=/Volumes/Tahoe - Data/Users/yuta/DevelopmentStorage/AndroidBuild/serea-v13-s1-01b-core-r-b72097e7e5f54a4a`.
- `android-common run ... ./gradlew ... -PsereaEmbeddedCore=true -PsereaEmbeddedCoreSyntheticMemoryIntegrationDev=true :app:compileIsolatedAndroidTestKotlin` — BUILD SUCCESSFUL for x86_64 and arm64 Rust, UniFFI generation, and Android test compilation. An earlier attempt with the CI-signing property was rejected by the existing safety guard before build; rerun without that property succeeded. No local instrumentation/emulator run.
- `cargo fmt --all -- --check` — PASS.
- `cargo test -p serea-core --features p7-memory-integration-dev` — PASS (4 queue-boundary tests plus the crate's other feature-enabled tests: restart/dedup/transient retry/Forget refusal, queue limits and writer exclusivity).
- `cargo check -p serea-android-bridge --features chat-memory-synthetic-integration-dev` — PASS; direct Android-bridge dependency remains Core-only, with the bounded fixture API owned by Core.
- `cargo +1.89.0 clippy --workspace --all-targets --all-features --locked -- -D warnings` — PASS; `python3 tests/workspace_smoke.py` — PASS.
- Cloud/Core artifact/result-decision, runner fence, exact-method/test-only bridge Python tests — PASS (7 + 3); shell syntax and `git diff --check` — PASS.
- On exact PR #278 HEAD `0df3e6e6d8075ccce8b9b712cb2eb57a63feb90c` (tree `97b8e28987471cb7e6b273105438102232e3a64b`), GitHub Android workflow [run 46449278187](https://github.com/Yrika819/Serea/actions/runs/46449278187) completed successfully with 16/16 jobs; the dedicated [joined-chat-memory API 35 / 4KB job](https://github.com/Yrika819/Serea/actions/runs/46449278187/job/141988652170) passed. Owner confirmed eight workflows passed at this HEAD. Earlier HOST_INFRA and failed attempts remain historical evidence, not the result of this successful run.

## Explicit limits / remaining work

- This is a synthetic fixture bridge, not a general production Memory pipeline. It does not send the user's Chat text to Rust or activate a real Cloud/provider path.
- Android uses in-memory Room. A durable Android completion outbox and recovery from process death immediately after Chat commit are not demonstrated.
- The test closes/reopens Core before queued Memory processing, not after Memory persistence; post-save close/reopen retrieval is not demonstrated by this Android runtime.
- The Rust fixture text is fixed: extraction from real Chat content and injection of retrieved Memory into normal Chat are not implemented or demonstrated.
- The Android bridge now requires an explicit queued extraction request identity when processing; the targeted adapter method leaves unrelated queued work untouched. A reversed-order two-request test and the other eight adapter tests pass locally. Updated Android sources compile with the generated binding; runtime on this HEAD remains pending.
- The initial multi-target defects at `0df3e6e` were addressed subsequently: process one queued fixture at a time, match the saved entry's request-and-memory provenance, and derive a distinct stable Forget operation ID per Memory. Exact owner-scoped provenance lookup now avoids the lexical retrieval page limit; 25 successive fixture requests passed in a focused regression test. Eight Rust adapter tests passed, including existing Memory, multiple Forget operations, post-save reopen and replay after save before queue acknowledgment. Bridge fixture calls now require the current Core handle under the owner mutex; the Rust test checks stale calls after close/reinitialize. Embedded Core Android test sources compile with generated bindings, but the changed runtime has not yet been demonstrated on CI. This does not retract the earlier single-fixture PASS. Full lifecycle and fault-injected queue-update review remain open.
- No APK distribution, real data, provider credentials, or billing is involved.

## Status

The bounded synthetic bridge runtime is **PASS / Owner accepted** at `0df3e6e6d8075ccce8b9b712cb2eb57a63feb90c`: Android Chat → Embedded Core → loopback/Egress+Usage → in-memory Room completion observer → feature-gated Rust synthetic queue → Core close/reopen before processing → fixed P7 fixture save/search → Forget/reprocess-refusal. This resolves the prior review's T1 gap only for that bounded joined synthetic runtime. Production Chat/Memory integration, post-save reopen, Android durable outbox and process-death recovery remain **PARTIAL / not demonstrated**. Multi-target defects noted above require repair and regression coverage. C-09C's fixed probe is a separate job and is not used as evidence for joined Memory.
