# Chat / Cloud / Embedded Core / Memory Synthetic Integration — 2026-11-30

## Scope and authorization

This continuation builds synthetic-only development paths on PR #278, which remains Draft and targets PR #277. The accepted C-09C fixed-probe runtime is not being modified or manually re-executed. Real provider communication, real credentials, billing, real-user Memory persistence/egress, production signing, physical-device operation, main merge, and Draft-to-Ready remain disabled.

## Implemented in this continuation

- Added a source-set instrumentation test, `EmbeddedCoreChatHistoryIntegrationTest`, that composes `ChatViewModel`, encrypted Room history, the existing test-only HTTPS loopback `MockHttpChatPort`, Usage accounting, and the real Embedded Core lifecycle. Its test response is synthetic; it does not call a Cloud provider or rely on external network access.
- Extended the opt-in Rust Core development Memory adapter with a durable file-backed queue accepting only the existing P7 completed-conversation development fixture. Enqueue deduplicates by stable extraction identity; pending processing survives adapter reopen, retries extraction errors, removes successful work, and delegates extraction/retrieval/Forget to the existing P7 synthetic storage boundary. Queue use currently requires a single writer and is not connected to ordinary Android history.
- Added a feature-enabled Rust integration test for queue/reopen/idempotency/retry/retrieval/Forget behavior.

## Verification evidence

- `android-common check` — PASS.
- `android-common run env JAVA_HOME=/Users/yuta/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home ./gradlew --no-daemon :app:compileIsolatedAndroidTestKotlin` — BUILD SUCCESSFUL. The first invocation exceeded the 120-second tool timeout while the Kotlin AndroidTest compile was executing; no Gradle process remained, and the bounded retry completed successfully in 1m18s. No emulator runtime was run locally.
- `cargo fmt -p serea-core -- --check` — PASS.
- `cargo test -p serea-core --features p7-memory-integration-dev` — PASS (five integration tests total across the feature-enabled suite; 2 in the Core external adapter suite, 1 each in scheduler wake, startup, and synthetic WAL recovery).
- `git diff --check` — PASS.
- Exact-source GitHub CI/runtime and independent review are pending until the Draft PR receives the new commit.

## Explicit limits / remaining work

- The Android test executes Chat → Embedded Core → loopback model response → Room/Usage, but does not dispatch through the live Cloud provider implementation. Normal external Cloud dispatch remains fail-closed except for the separately accepted fixed synthetic probe.
- Rust Memory processing is connected to an explicitly supplied synthetic P7 completion fixture, not to Android's `CompletedTurnObserver` or ordinary `ConversationHistoryPort`. There is no Android-to-Rust Memory bridge, no persistent Android completion outbox, and no test yet that runs one Android Chat completion through Rust Memory save/search. Ordinary Chat content is not passed into P7.
- The new Android test has been compiled but has not been executed on an emulator. Runtime proof requires the existing disposable GitHub CI emulator path or another explicitly designated disposable emulator; never use a physical device.
- No new CI result, APK candidate, or end-to-end Chat-to-Memory completion claim is made by this report.

## Status

The Chat/Core/history/Usage test path and durable synthetic P7 queue are implemented as independently verifiable slices. Full connected Android Chat-to-Rust Memory save/search/restart/Forget lifecycle remains **INCOMPLETE** pending a narrow feature-gated bridge/adapter and a joined disposable-CI runtime test. C-09C remains COMPLETE at its accepted source and its provider-runtime status remains NOT_RUN for this continuation.
