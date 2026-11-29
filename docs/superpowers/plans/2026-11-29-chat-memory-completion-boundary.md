# Chat-to-Memory Completion Boundary Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add an identity-only, best-effort post-commit seam from Android Chat to future Memory orchestration and prove its success/failure lifecycle without exposing conversation content to Memory.

**Architecture:** `ChatViewModel` notifies an optional observer only after `ConversationHistoryPort.completeTurn()` succeeds and the matching assistant response is accepted. The immutable notification carries conversation/user/assistant IDs only. Ordinary Chat composition leaves the observer unset; Rust P7 remains separate, opt-in, and synthetic-only, with no model context injection.

**Tech Stack:** Kotlin, Android ViewModel, kotlinx.coroutines, JUnit/Coroutine test utilities; existing Rust P7 development adapter and tests for the synthetic-only boundary.

**Spec:** `docs/superpowers/specs/2026-11-29-chat-memory-completion-boundary-design.md`

## Global Constraints

- No provider credentials, live provider communication, billing, or real personal-data egress/persistence.
- Only durable `COMPLETED` turns are eligible; failure, cancellation, timeout, stale result, and commit failure are excluded.
- The observer event contains IDs only, never message bodies, context, credentials, or provider payloads.
- Observer failure cannot downgrade or erase a durably completed Chat result.
- P7 remains opt-in and development-only; do not add an ordinary migration or model-context injection.
- Do not modify C-09C evidence, rerun its accepted runtime gate, merge to main, or mark any PR Ready.

---

### Task 1: Define the completed-turn observer contract

**Files:**
- Create: `android/app/src/main/java/app/serea/android/CompletedTurnObserver.kt`
- Test: `android/app/src/test/java/app/serea/android/CompletedTurnObserverTest.kt`

**Interfaces:**
- Produces `internal data class CompletedTurnIdentity(val conversationId: String, val userMessageId: String, val assistantMessageId: String)`.
- Produces `internal fun interface CompletedTurnObserver { fun onCompleted(turn: CompletedTurnIdentity) }`.
- The contract is an in-process notification only; it does not expose message content or imply durable queue/retry semantics.

- [x] **Step 1: Write a contract test that constructs an identity-only event**

```kotlin
@Test fun completedTurnIdentityContainsOnlyOpaqueIdentifiers() {
    val identity = CompletedTurnIdentity("conversation-id", "user-id", "assistant-id")
    assertEquals("conversation-id", identity.conversationId)
    assertEquals("user-id", identity.userMessageId)
    assertEquals("assistant-id", identity.assistantMessageId)
}
```

- [x] **Step 2: Run the focused test and verify it fails because the contract is absent**

Run from `android/` with Temurin JDK 17 explicitly set:

```bash
JAVA_HOME=/Users/yuta/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home ./gradlew :app:testDebugUnitTest --tests app.serea.android.CompletedTurnObserverTest
```

Expected: test compilation fails because `CompletedTurnIdentity` is not defined.

- [x] **Step 3: Add the immutable identity and observer interface**

```kotlin
internal data class CompletedTurnIdentity(
    val conversationId: String,
    val userMessageId: String,
    val assistantMessageId: String,
)

internal fun interface CompletedTurnObserver {
    fun onCompleted(turn: CompletedTurnIdentity)
}
```

- [x] **Step 4: Run the focused test and verify it passes**

Run the same Gradle command from `android/` with the same explicit `JAVA_HOME`.
Expected: `CompletedTurnObserverTest` passes.

- [x] **Step 5: Commit the contract**

```bash
git add android/app/src/main/java/app/serea/android/CompletedTurnObserver.kt android/app/src/test/java/app/serea/android/CompletedTurnObserverTest.kt
git commit -m "feat(android): define completed turn observer contract"
```

### Task 2: Wire observer after durable Chat completion

**Files:**
- Modify: `android/app/src/main/java/app/serea/android/MainActivity.kt:287-292, 521-538, 849-854`
- Test: `android/app/src/test/java/app/serea/android/ChatViewModelTest.kt`

**Interfaces:**
- Consumes `CompletedTurnObserver` and `CompletedTurnIdentity` from Task 1.
- `ChatViewModel` gains an optional final constructor/factory argument `completedTurnObserver: CompletedTurnObserver? = null` so existing positional callers retain their behavior.
- The notification is submitted only if `historyRepository.completeTurn()` returned successfully and the same request/conversation remains the selected completion. It is invoked exactly once per accepted response, outside mutation of repository state; any observer `Exception` is contained so Chat remains completed.

- [x] **Step 1: Add a test proving notification is not called before persistence commits**

Use `BlockingCompleteHistory`: inject a recording observer, send a message, wait for `completeStarted`, assert no notification, release `releaseComplete`, run current tasks, and assert one identity event whose IDs match the persisted user and assistant rows.

- [x] **Step 2: Run the single new test and verify it fails**

```bash
JAVA_HOME=/Users/yuta/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home ./gradlew :app:testDebugUnitTest --tests app.serea.android.ChatViewModelTest.completedTurnObserverRunsOnlyAfterHistoryCommit
```

Expected: compilation/test failure because `ChatViewModel` does not accept or invoke an observer.

- [x] **Step 3: Add optional observer constructor/factory wiring**

Append the optional parameter to `ChatViewModel` and `factory`; preserve existing argument order and defaults. Update only the Activity factory call to pass the default `null` unless a future composition explicitly supplies an observer. Do not connect the P7 adapter or ordinary history content.

- [x] **Step 4: Notify after successful persistence and accepted state update**

After `completeTurn()` succeeds and `turnFinalized` is true, invoke `completedTurnObserver?.onCompleted(CompletedTurnIdentity(conversationId, userMessage.id, assistant.id))` once. Wrap only the observer call in `try/catch (Exception)` so its failure cannot be treated as a Chat/History failure. Do not catch fatal `Error` values, log content, retry, or invoke for an absent history repository.

- [x] **Step 5: Run the focused test and verify it passes**

Run the same single-test Gradle command with Temurin JDK 17 explicitly set.
Expected: notification occurs once and only after persisted assistant/user completion is visible.

- [x] **Step 6: Commit the wiring**

```bash
git add android/app/src/main/java/app/serea/android/MainActivity.kt android/app/src/test/java/app/serea/android/ChatViewModelTest.kt
git commit -m "feat(android): notify observers after completed chat commit"
```

### Task 3: Prove negative lifecycle paths and failure isolation

**Files:**
- Modify: `android/app/src/test/java/app/serea/android/ChatViewModelTest.kt`

**Interfaces:**
- Consumes the observer API from Task 2.
- No production interface changes.

- [x] **Step 1: Add independent tests for model failure, timeout, explicit cancellation, history completion failure, and observer exception**

For model failure/timeout/cancel/commit failure/usage refusal, inject a counter observer and assert it remains zero and Chat status follows its existing failure/`OUTCOME_UNKNOWN` contract. Exercise usage refusal with a `ModelChatPort` that throws `UsageLimitExceededException` before producing a reply. For observer exception, return a successful model response and successful history commit, throw from `onCompleted`, then assert the user and assistant remain `COMPLETED`, the assistant response remains visible, and loading is false.

- [x] **Step 2: Run the focused lifecycle tests and verify new assertions fail before implementation if any path is incorrectly notified**

```bash
JAVA_HOME=/Users/yuta/Library/Java/VirtualMachines/temurin-17.jdk/Contents/Home ./gradlew :app:testDebugUnitTest --tests app.serea.android.ChatViewModelTest
```

Expected after Task 2: all focused tests pass; if any new test fails, repair the notification placement rather than weakening assertions.

- [x] **Step 3: Add a stale-result/conversation-switch assertion**

Use the existing delayed first-reply test fixture: switch to a second conversation/request before releasing the first reply, then assert the stale first result produced no observer event and the accepted second completion produces exactly one event for the second identity.

- [x] **Step 4: Re-run `ChatViewModelTest` and verify every lifecycle assertion passes**

Run the same command with Temurin JDK 17 explicitly set. Expected: the ChatViewModel test class passes with existing counts intact.

- [x] **Step 5: Commit lifecycle coverage**

```bash
git add android/app/src/test/java/app/serea/android/ChatViewModelTest.kt
git commit -m "test(android): cover completed chat observer lifecycle"
```

### Task 4: Validate synthetic-only boundary and record completion

**Files:**
- Modify: `docs/superpowers/specs/2026-11-29-chat-memory-completion-boundary-design.md`
- Modify: `docs/superpowers/plans/2026-11-29-chat-memory-completion-boundary.md`
- Test: the existing synthetic external-crate Core/P7 adapter integration test and existing relevant Android unit tests (no source change expected).

**Interfaces:**
- Consumes the completed-turn observer implementation and existing `DevMemoryAdapter` contract.
- Produces an evidence note with exactly which tests ran and any failure classifications; it does not claim real provider/Memory readiness.

- [x] **Step 1: Run relevant Android unit coverage**

From `android/`, run with Temurin JDK 17:

```bash
JAVA_HOME=/Users/yuta/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home ./gradlew :app:testDebugUnitTest
```

Expected: PASS; existing tests remain present, with the new completion lifecycle tests included.

- [x] **Step 2: Run the existing synthetic Core/P7 adapter test only**

From repository root, run the existing synthetic external-crate Core/P7 adapter integration test with the explicit `p7-memory-integration-dev` feature. Locate it among the existing integration test sources under `crates/serea-core/tests/`; do not change or broaden the test inventory.

Expected: the synthetic extraction/idempotency/provenance/Forget contract test passes; no ordinary feature/schema is enabled.

- [x] **Step 3: Run formatting and patch hygiene**

```bash
cargo fmt --all -- --check
git diff --check
```

Expected: both pass; no C-09C runtime or CI gate is repeated without dependency.

- [x] **Step 4: Record truthful evidence in the design document**

Record only the exact commands and results observed; explicitly retain `NOT_RUN` for provider communication, personal-data persistence/egress, billing, and context injection.

- [x] **Step 5: Review branch diff and commit evidence**

```bash
git status --short --branch
git diff --check
git diff --stat
```

Ensure the C-09C review report and cache artifacts were not staged. Commit the design/plan and evidence in a separate documentation commit.
