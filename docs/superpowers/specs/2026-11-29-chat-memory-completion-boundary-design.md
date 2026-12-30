# Chat-to-Memory Completion Boundary (Synthetic-Only) — Design

**Date:** 2026-11-29
**Status:** Implemented and synthetically verified
**Base:** `c1afd1ad3bcf73da38d95b22ff1ffba17d4c53d3`

## Objective

Build the first safe integration seam for ordinary Chat and future Memory orchestration without enabling real provider communication, durable personal Memory, or Memory context injection. A Chat result is eligible for a downstream Memory effect only after its assistant turn is durably committed as `COMPLETED`. Development adapters and test data remain synthetic-only.

## Existing contracts

- `ChatViewModel` persists the user request and commits the assistant result through `ConversationHistoryPort.completeTurn()` inside a `NonCancellable` finalization section. Failures, timeouts, cancellation, and stale conversation results do not take that success path.
- `ChatSessionComposition` selects Demo or an isolated Embedded Core diagnostic composition; production-like ordinary composition must not silently inherit diagnostic Core/Cloud behavior.
- Rust `DevMemoryAdapter` accepts only `P7DevCompletedConversation`, calls the existing P7 synthetic extraction/retrieval/Forget implementation, and preserves a successful Chat result on extraction failure. It is opt-in and does not provide an ordinary Android/Core Memory contract.
- ADR-0043 keeps P7 Gate C development-only and forbids promoting its fixtures to production storage. ADR-0044/0045 are proposals, not provider/data authorization. C-09C synthetic loopback evidence is accepted and is not repeated here.

## Options considered

1. **Connect P7 directly to ordinary Chat.** Rejected: it would make a synthetic-only fixture consume ordinary conversation content and imply a production Memory contract not present in Core.
2. **Inject an opaque post-commit notification into Chat and retain all Memory work behind a synthetic adapter.** Recommended: it proves ordering and lifecycle integration while keeping contents, extraction, persistence, retrieval, and context injection out of ordinary Chat.
3. **Build a complete production-grade Memory store now.** Rejected for this slice: production owner/authentication, formal classification, retention, key custody, recovery, and deletion authority are not approved or established. This would be a broad new framework and exceed the permitted data boundary.

## Design

### Completion event seam

Add an optional internal post-commit observer to the Chat orchestration layer. Its event carries only non-content identity/status metadata needed to correlate the completed operation (conversation ID and completed user/assistant message IDs); it never carries prompt text, response text, history rows, credentials, or provider payload. Invoke it only after `completeTurn()` succeeds and Chat state has accepted the matching active request. Observer exceptions are contained at the observer call and cannot revert Chat to failure; this slice adds no logging, retry, or diagnostic channel.

The observer must not execute for provider failure, usage rejection, cancellation, timeout, `OUTCOME_UNKNOWN`, conversation switch/late response, or failed history commit. A callback is best-effort and must be idempotently correlatable; retries and durable scheduling are not introduced in this first slice.

### Synthetic orchestration

Keep extraction and storage behind an explicitly synthetic-only development adapter. It consumes only synthetic fixtures and continues to delegate admission, classification/provenance, stable idempotency, retrieval, Forget, retention, and recovery to the existing P7 path. It must not resolve ordinary Android history by ID or gain a route to ordinary conversation text. No Memory is added to `ModelChatRequest.context`.

### Cloud/Core boundary

Do not change normal Chat's Demo composition into a live Cloud/Core path. Reuse existing `ModelChatPort`, gated Cloud path, and Core adapter as future seams, but this change must not enable credentials, provider HTTP, billing, or ordinary personal data egress. Synthetic Cloud/Core tests may use only existing loopback/fake infrastructure and must not re-run the accepted C-09C campaign without a demonstrated dependency.

### Failure and lifecycle behavior

- Durable Chat completion is authoritative; extraction/observer failure cannot erase or downgrade it.
- Cancellation/timeout/late result remain non-completed and cannot trigger the observer.
- Conversation switching is fenced by the existing active request and destination identity checks.
- Forget and retrieval remain P7 fixture operations. Tests ensure a forgotten synthetic item is not reinserted/retrieved through the fixture path.
- Memory use in outbound requests remains denied/not implemented; a test asserts there is no context injection route in this slice.

## Verification

Add focused unit tests around completion ordering and eligibility: callback occurs after repository commit; no callback on commit failure, model failure, cancellation, timeout, stale/late result, or usage refusal; observer failure leaves Chat completed. Existing Rust synthetic Core/P7 contract tests cover extraction/save, extraction failure preserving Chat, idempotent replay, provenance/classification, Forget/reopen, and no retrieval after Forget. Add synthetic Core/P7 contract tests for successful extraction, extraction failure preserving Chat, idempotent replay, provenance/classification, Forget/reopen, and no retrieval after Forget, reusing existing Rust coverage where sufficient rather than rerunning unrelated C-09C runtime gates. Run relevant Android unit tests and targeted Rust feature tests, then formatting/diff checks. Broader CI runs only if changes touch their gates.

## Out of scope and retained authorization boundaries

No live provider request, real API key, billing, real personal-data persistence or egress, ordinary production Memory schema, model-context injection, P7 Gate D, production signing, physical-device operation, main merge, or Draft-to-Ready transition. The implementation is synthetic-only and disabled from normal Memory use.

## Acceptance criteria

1. Only successfully committed `COMPLETED` turns can produce an observer notification.
2. The notification does not contain message contents or credentials.
3. Notification or extraction failure cannot invalidate completed Chat.
4. Existing ordinary Chat, Cloud egress, Usage, and Core composition behavior is unchanged.
5. P7 remains opt-in, development-only, and synthetic-only; no ordinary migration or context injection is introduced.
6. Focused tests prove cancellation, failure, timeout, late-result, commit-failure, usage-refusal, and Forget boundaries.

## Implementation evidence (2026-11-29)

- Added internal `CompletedTurnIdentity` containing only conversation, user-message, and assistant-message IDs, and a nullable synchronous observer seam in `ChatViewModel`.
- Notification happens after `ConversationHistoryPort.completeTurn()` returns successfully and only if the same request and conversation remain selected. No notification occurs with no history repository, on model failure, usage refusal, cancellation, timeout, history commit failure, or stale/late response. Observer exceptions are contained and cannot downgrade committed Chat.
- Ordinary Activity composition explicitly supplies no observer. No P7 adapter is connected to ordinary Chat; no conversation text is sent to Memory, no Memory is injected into model context, and no ordinary storage schema changed.
- Android verification: `JAVA_HOME=/Users/yuta/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home ./gradlew :app:testDebugUnitTest` — BUILD SUCCESSFUL; 44 XML reports, 536 tests, 0 failures, 0 errors, 0 skipped. Gradle verification reported Launcher JVM 17.0.21 and Daemon JVM at the required Temurin 17 path.
- Synthetic Core/P7 verification: the existing external-crate adapter contract integration test was run with `p7-memory-integration-dev` — 1 passed, 0 failed.
- Hygiene: `cargo fmt --all -- --check` and `git diff --check` passed before this evidence edit; re-run after documentation finalization.
- `NOT_RUN`: real provider communication, API-key registration, billing, real personal-data persistence/egress, Memory context injection, C-09C runtime campaign, physical-device operation, and production signing.
