package app.serea.android

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Debug-only process-death campaign for the formal synthetic Room/Rust runtime. This is compiled
 * only by the opt-in synthetic-memory integration source set and is invoked through the already
 * authenticated isolated-process-death receiver.
 */
internal object SyntheticFormalMemoryProcessDeathHarness {
    private const val TAG = "SereaFormalMemoryDeath"
    private const val PREFS = "synthetic-formal-memory-process-death-v1"
    private const val HISTORY_KEY_ALIAS = "serea-history-v1"
    private const val LEASE_DURATION_MS = 10_000L

    @JvmStatic
    fun run(context: Context, phase: String, token: String, requestId: String) = runBlocking {
        check(context.packageName == "app.serea.android.isolated")
        check(token.matches(Regex("[A-Za-z0-9-]{1,120}")))
        check(requestId.matches(Regex("[A-Za-z0-9-]{1,120}")))
        when (phase) {
            "formal-outbox-seed" -> seedNativeCommitBeforeRoomAck(context, token, requestId)
            "formal-outbox-verify" -> recoverNativeCommitBeforeRoomAck(context, token)
            "formal-outbox-claim-seed" -> seedOutboxCrashBoundary(context, token, requestId, "claim", "OUTBOX_CLAIMED_BEFORE_OWNER_AUTH", afterOwnerAuth = false)
            "formal-outbox-claim-verify" -> verifyOutboxClaimCrashBoundary(context)
            "formal-outbox-auth-seed" -> seedOutboxCrashBoundary(context, token, requestId, "auth", "OUTBOX_OWNER_AUTHORIZED_BEFORE_NATIVE", afterOwnerAuth = true)
            "formal-outbox-auth-verify" -> verifyOutboxAuthCrashBoundary(context)
            "formal-room-delete-seed" -> seedRoomDeleteIntentBeforeRust(context, token, requestId)
            "formal-room-delete-verify" -> recoverRoomDeleteAndPrepareRustBoundary(context, token)
            "formal-rust-delete-seed" -> seedRustTombstoneBeforeRoomAck(context, token, requestId)
            "formal-rust-delete-verify" -> recoverRustTombstoneBeforeRoomAck(context, token)
            else -> error("Unsupported formal Memory process-death phase")
        }
    }

    private suspend fun seedNativeCommitBeforeRoomAck(context: Context, token: String, requestId: String) {
        check(context.databaseList().isEmpty()) { "Refusing formal process-death seed in a non-fresh Room namespace" }
        val preferences = preferences(context)
        check(preferences.all.isEmpty()) { "Refusing to replace formal process-death evidence" }
        val database = SereaHistoryDatabase.open(context)
        val dao = database.historyDao()
        val baseStore = RoomMemoryRuntimeOutboxStore(dao)
        val crashingStore = object : MemoryRuntimeOutboxStore by baseStore {
            override suspend fun acknowledge(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean {
                check(row.state == "CLAIMED" && row.attempts == 1)
                check(preferences.edit()
                    .putInt("outboxOriginalPid", Process.myPid())
                    .putString("outboxOperationId", row.operationId)
                    .putString("outboxConversationId", row.conversationId)
                    .commit())
                // This seam runs only after the real Rust API returned and the worker validated its
                // durable receipt, immediately before the Room acknowledgement transaction.
                Log.i(TAG, "BOUNDARY:OUTBOX_NATIVE_COMMITTED_BEFORE_ROOM_ACK:$requestId")
                terminateCurrentProcess()
            }
        }
        val runtime = openRuntime(context, database, outboxStoreOverride = crashingStore)
        createAndEnqueueSyntheticTurn(runtime.session, token, "outbox")
        val report = checkNotNull(runtime.session.memoryRuntimeOutboxWorkPort).processDue()
        error("Formal outbox did not terminate at the native-commit/Room-ack boundary: $report")
    }

    private suspend fun recoverNativeCommitBeforeRoomAck(context: Context, token: String) {
        val dispatchedRequests = mutableListOf<ModelChatRequest>()
        val provider = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                dispatchedRequests += request
                return MockModelChatPort(responseDelayMillis = 0).send(request)
            }
        }
        val embeddedPort = EmbeddedCoreChatComposition.create(context, provider)
        withRuntime(context, embeddedPort) { runtime ->
            val preferences = preferences(context)
            val originalPid = preferences.getInt("outboxOriginalPid", -1)
            val operationId = checkNotNull(preferences.getString("outboxOperationId", null))
            val conversationId = conversationId(token, "outbox")
            check(originalPid > 0 && originalPid != Process.myPid())
            check(preferences.getString("outboxConversationId", null) == conversationId)
            val before = checkNotNull(runtime.database.historyDao().memoryRuntimeOperation(operationId))
            check(before.conversationId == conversationId && before.state == "CLAIMED" && before.attempts == 1)
            delay(LEASE_DURATION_MS + 250L)

            val report = checkNotNull(runtime.session.memoryRuntimeOutboxWorkPort).processDue()
            check(report.outcomes == listOf(MemoryRuntimeProcessingOutcome.ACKNOWLEDGED))
            val recovered = checkNotNull(runtime.database.historyDao().memoryRuntimeOperation(operationId))
            check(recovered.state == "ACKNOWLEDGED" && recovered.attempts == 2)
            check(recovered.operationId == operationId && recovered.conversationId == conversationId)
            check(memoryRecords(runtime.session).size == 1)
            check(checkNotNull(runtime.session.memoryContextPort)
                .contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT).size == 1)
            Log.i(TAG, "VERIFIED:OUTBOX_RETRIED_SAME_OPERATION_ON_FRESH_PID")

            val nextConversationId = conversationId(token, "post-restart-chat")
            val now = System.currentTimeMillis()
            val history = runtime.session.historyRepository as? ConversationRepository
                ?: error("Synthetic formal history repository is unavailable")
            history.create(nextConversationId, "Synthetic post-restart chat", now = now)
            val chat = ChatViewModel(
                modelChat = runtime.session.modelChatPort,
                historyRepository = history,
                usageRepository = runtime.session.usageRepository,
                initialConversation = Conversation(nextConversationId, createdAt = Instant.ofEpochMilli(now)),
                memoryContextPort = checkNotNull(runtime.session.memoryContextPort),
            )
            chat.updateInput(SYNTHETIC_FORMAL_MEMORY_PROMPT)
            chat.sendMessage()
            val completed = withTimeout(30_000) {
                chat.state.first { state ->
                    state.conversation.messages.any { it.role == MessageRole.ASSISTANT } &&
                        !state.isLoading && !state.isFinalizing
                }
            }
            check(completed.errorMessage == null && completed.conversation.messages.size == 2)
            val dispatched = dispatchedRequests.single()
            val context = dispatched.context.singleOrNull { it.carriesMemoryMetadata() }
                ?: error("Post-restart Chat did not receive formal Memory context")
            check(context.isVerifiedMemoryFor(nextConversationId, System.currentTimeMillis()))
            check(context.sourceConversationId == conversationId)
            check(dispatched.egressContract?.target == EgressTarget.LOCAL_DEMO)
            check(dispatched.memoryDispatchAuthorization?.crossedBoundary() == true)
            Log.i(TAG, "VERIFIED:POST_RESTART_CHAT_MEMORY_CONTEXT_DISPATCHED_LOCALLY")
        }
    }

    private suspend fun seedOutboxCrashBoundary(
        context: Context,
        token: String,
        requestId: String,
        purpose: String,
        boundary: String,
        afterOwnerAuth: Boolean,
    ) {
        Log.i(TAG, "OUTBOX_SEED_STAGE:purpose=$purpose:stage=started")
        val database = SereaHistoryDatabase.open(context)
        Log.i(TAG, "OUTBOX_SEED_STAGE:purpose=$purpose:stage=database-opened")
        val preferences = preferences(context)
        val prefix = "outbox${purpose.replaceFirstChar { it.uppercase() }}"
        check(!preferences.contains("${prefix}OperationId"))
        val runtime = openRuntime(context, database)
        Log.i(TAG, "OUTBOX_SEED_STAGE:purpose=$purpose:stage=runtime-opened")
        drainDueOutbox(runtime.session)
        Log.i(TAG, "OUTBOX_SEED_STAGE:purpose=$purpose:stage=outbox-drained")
        val baselineCount = memoryRecords(runtime.session).size
        val turn = createAndEnqueueSyntheticTurn(runtime.session, token, "outbox-$purpose")
        Log.i(TAG, "OUTBOX_SEED_STAGE:purpose=$purpose:stage=turn-enqueued")
        val operation = checkNotNull(database.historyDao().memoryRuntimeOperationsForConversation(turn.conversationId).singleOrNull())
        check(operation.state == "PENDING" && operation.isValid())
        Log.i(TAG, "OUTBOX_SEED_STAGE:purpose=$purpose:stage=operation-validated")
        check(preferences.edit()
            .putInt("${prefix}OriginalPid", Process.myPid())
            .putString("${prefix}OperationId", operation.operationId)
            .putString("${prefix}ConversationId", turn.conversationId)
            .putInt("${prefix}BaselineMemoryCount", baselineCount)
            .commit())
        Log.i(TAG, "OUTBOX_SEED_STAGE:purpose=$purpose:stage=metadata-persisted")

        val storeOverride = if (!afterOwnerAuth) {
            val delegate = RoomMemoryRuntimeOutboxStore(database.historyDao())
            object : MemoryRuntimeOutboxStore by delegate {
                override suspend fun claim(
                    operationId: String,
                    sample: MemoryRuntimeClockSample,
                    leaseToken: String,
                    leaseUntilMs: Long,
                    leaseStartedElapsedMs: Long,
                    leaseUntilElapsedMs: Long,
                ): MemoryRuntimeOutboxRow? {
                    val claimed = delegate.claim(
                        operationId, sample, leaseToken, leaseUntilMs,
                        leaseStartedElapsedMs, leaseUntilElapsedMs,
                    ) ?: return null
                    if (operationId == operation.operationId) {
                        check(claimed.state == "CLAIMED" && claimed.attempts == 1)
                        Log.i(TAG, "BOUNDARY:$boundary:$requestId")
                        terminateCurrentProcess()
                    }
                    return claimed
                }
            }
        } else null
        val coreOverride = if (afterOwnerAuth) {
            MemoryRuntimeCorePort { claimed, capability ->
                val operationMatches = claimed.operationId == operation.operationId && claimed.attempts == 1
                if (!operationMatches) {
                    Log.i(
                        TAG,
                        "OUTBOX_NATIVE_CALLBACK:purpose=auth:operationMatches=false:capabilityBound=NOT_CHECKED:attempts=${claimed.attempts}",
                    )
                    check(operationMatches)
                }
                val capabilityBound = capability.isBoundTo(claimed, AndroidMemoryRuntimeClock(context).sample())
                Log.i(
                    TAG,
                    "OUTBOX_NATIVE_CALLBACK:purpose=auth:operationMatches=true:capabilityBound=$capabilityBound:attempts=${claimed.attempts}",
                )
                check(capabilityBound)
                Log.i(TAG, "BOUNDARY:$boundary:$requestId")
                terminateCurrentProcess()
            }
        } else null
        val crashRuntime = openRuntime(
            context,
            database,
            outboxStoreOverride = storeOverride,
            outboxCoreOverride = coreOverride,
            embeddedPort = runtime.embeddedPort,
        )
        Log.i(TAG, "OUTBOX_SEED_STAGE:purpose=$purpose:stage=crash-runtime-opened")
        Log.i(TAG, "OUTBOX_SEED_STAGE:purpose=$purpose:stage=before-process-due")
        val report = checkNotNull(crashRuntime.session.memoryRuntimeOutboxWorkPort).processDue()
        val outcomeCounts = report.outcomes
            .groupingBy { it.name }
            .eachCount()
            .entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}=${it.value}" }
            .ifEmpty { "NONE" }
        Log.i(
            TAG,
            "OUTBOX_PROCESS_DUE_RETURNED:purpose=$purpose:outcomes=$outcomeCounts:enumerated=${report.enumerated}:discoveryFailed=${report.discoveryFailed}:invalidClock=${report.invalidClock}",
        )
        error("Formal outbox did not terminate at $boundary")
    }

    private suspend fun verifyOutboxClaimCrashBoundary(context: Context) {
        Log.i(TAG, "OUTBOX_RECOVERY_PHASE:START:phase=formal-outbox-claim-verify")
        var result = "FAILED"
        try {
            recoverOutboxCrashBoundary(context, "claim", "OUTBOX_CLAIMED_BEFORE_OWNER_AUTH")
            result = "PASS"
        } finally {
            Log.i(TAG, "OUTBOX_RECOVERY_PHASE:TERMINAL:phase=formal-outbox-claim-verify:result=$result")
        }
    }

    private suspend fun verifyOutboxAuthCrashBoundary(context: Context) {
        Log.i(TAG, "OUTBOX_RECOVERY_PHASE:START:phase=formal-outbox-auth-verify")
        var result = "FAILED"
        try {
            recoverOutboxCrashBoundary(
                context,
                "auth",
                "OUTBOX_OWNER_AUTHORIZED_BEFORE_NATIVE",
            )
            result = "PASS"
        } finally {
            Log.i(TAG, "OUTBOX_RECOVERY_PHASE:TERMINAL:phase=formal-outbox-auth-verify:result=$result")
        }
    }

    private suspend fun recoverOutboxCrashBoundary(
        context: Context,
        purpose: String,
        boundary: String,
    ) = withRuntime(context) { runtime ->
        val preferences = preferences(context)
        val prefix = "outbox${purpose.replaceFirstChar { it.uppercase() }}"
        val originalPid = preferences.getInt("${prefix}OriginalPid", -1)
        val operationId = requireOutboxValue(
            purpose,
            "operation-id-present",
            preferences.getString("${prefix}OperationId", null),
        )
        val conversationId = requireOutboxValue(
            purpose,
            "conversation-id-present",
            preferences.getString("${prefix}ConversationId", null),
        )
        val baselineCount = preferences.getInt("${prefix}BaselineMemoryCount", -1)
        requireOutboxInvariant(purpose, "fresh-process", originalPid > 0 && originalPid != Process.myPid())
        requireOutboxInvariant(purpose, "baseline-count-valid", baselineCount >= 0)
        val dao = runtime.database.historyDao()
        val before = requireOutboxValue(purpose, "claimed-row-present", dao.memoryRuntimeOperation(operationId))
        requireOutboxInvariant(purpose, "claimed-row-state", before.state == "CLAIMED" && before.attempts == 1)
        requireOutboxInvariant(purpose, "claimed-row-binding", before.conversationId == conversationId && before.isValid())
        Log.i(
            TAG,
            "OUTBOX_RECOVERY_STATE:purpose=$purpose:before:rowState=${before.state}:attemptCount=${before.attempts}:bindingValid=${before.isValid()}",
        )
        delay(LEASE_DURATION_MS + 250L)
        val workPort = requireOutboxValue(purpose, "work-port-present", runtime.session.memoryRuntimeOutboxWorkPort)
        val processStartedElapsedMs = SystemClock.elapsedRealtime()
        val report = workPort.processDue()
        val processDurationMs = (SystemClock.elapsedRealtime() - processStartedElapsedMs).coerceIn(0L, 60_000L)
        val outcomeCounts = report.outcomes
            .groupingBy { it.name }
            .eachCount()
            .entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}=${it.value}" }
            .ifEmpty { "NONE" }
        Log.i(
            TAG,
            "OUTBOX_RECOVERY_STATE:purpose=$purpose:report:outcomes=$outcomeCounts:enumerated=${report.enumerated}:durationMs=$processDurationMs",
        )
        requireOutboxInvariant(
            purpose,
            "acknowledged-outcome",
            report.outcomes == listOf(MemoryRuntimeProcessingOutcome.ACKNOWLEDGED),
        )
        val recovered = requireOutboxValue(purpose, "recovered-row-present", dao.memoryRuntimeOperation(operationId))
        requireOutboxInvariant(purpose, "recovered-row-state", recovered.state == "ACKNOWLEDGED" && recovered.attempts == 2)
        requireOutboxInvariant(
            purpose,
            "same-operation-binding",
            recovered.operationId == before.operationId && recovered.conversationId == conversationId,
        )
        Log.i(
            TAG,
            "OUTBOX_RECOVERY_STATE:purpose=$purpose:after:rowState=${recovered.state}:attemptCount=${recovered.attempts}",
        )
        val memoryCountDelta = memoryRecords(runtime.session).size - baselineCount
        Log.i(TAG, "OUTBOX_RECOVERY_STATE:purpose=$purpose:memoryCountDelta=$memoryCountDelta")
        requireOutboxInvariant(purpose, "single-memory-record-added", memoryCountDelta == 1)
        val contextPort = requireOutboxValue(purpose, "context-port-present", runtime.session.memoryContextPort)
        val recoveredContexts = contextPort.contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT)
        val contextSourceVerified = recoveredContexts.any { it.sourceConversationId == conversationId }
        val contextOperationVerified = recoveredContexts.any { it.memoryProvenance?.operationId == operationId }
        val contextVerified = contextSourceVerified && contextOperationVerified
        Log.i(
            TAG,
            "OUTBOX_RECOVERY_STATE:purpose=$purpose:contextSourceVerified=$contextSourceVerified:contextOperationVerified=$contextOperationVerified",
        )
        requireOutboxInvariant(purpose, "owner-source-context", contextVerified)
        Log.i(TAG, "VERIFIED:$boundary:RECLAIMED_SAME_OPERATION_ON_FRESH_PID")
    }

    private suspend fun seedRoomDeleteIntentBeforeRust(context: Context, token: String, requestId: String) =
        withRuntime(context) { runtime ->
            val preferences = preferences(context)
            check(preferences.getString("outboxOperationId", null) != null)
            val conversationId = conversationId(token, "outbox")
            val baselineMemoryCount = memoryRecords(runtime.session).size
            check(baselineMemoryCount >= 1)
            check(checkNotNull(runtime.session.memoryContextPort)
                .contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT)
                .any { it.sourceConversationId == conversationId })
            Log.i(TAG, "STAGE:ROOM_DELETE_SOURCE_VERIFIED")

            val history = checkNotNull(runtime.session.historyRepository)
            history.delete(conversationId)
            Log.i(TAG, "STAGE:ROOM_DELETE_ROOM_OPERATION_RETURNED")
            val intent = checkNotNull(runtime.database.historyDao().pendingMemoryRuntimeDeletion(conversationId))
            check(intent.isValid() && intent.state == "PENDING")
            check(runtime.database.historyDao().conversation(conversationId) == null)
            check(preferences.edit()
                .putInt("roomDeleteOriginalPid", Process.myPid())
                .putString("roomDeleteConversationId", conversationId)
                .putString("roomDeleteOperationId", intent.operationId)
                .putInt("roomDeleteBaselineMemoryCount", baselineMemoryCount)
                .commit())
            Log.i(TAG, "BOUNDARY:ROOM_DELETE_INTENT_COMMITTED_BEFORE_RUST:$requestId")
            terminateCurrentProcess()
        }

    private suspend fun recoverRoomDeleteAndPrepareRustBoundary(context: Context, token: String) =
        withRuntime(context) { runtime ->
            val preferences = preferences(context)
            val originalPid = preferences.getInt("roomDeleteOriginalPid", -1)
            val conversationId = conversationId(token, "outbox")
            val operationId = checkNotNull(preferences.getString("roomDeleteOperationId", null))
            val baselineMemoryCount = preferences.getInt("roomDeleteBaselineMemoryCount", -1)
            check(baselineMemoryCount >= 1)
            check(originalPid > 0 && originalPid != Process.myPid())
            check(preferences.getString("roomDeleteConversationId", null) == conversationId)
            check(runtime.database.historyDao().pendingMemoryRuntimeDeletion(conversationId)?.operationId == operationId)

            check(checkNotNull(runtime.session.memoryRuntimeDeletionCoordinator).recoverPending())
            check(runtime.database.historyDao().latestMemoryRuntimeDeletion(conversationId)?.state == "COMPLETE")
            check(runtime.database.historyDao().conversation(conversationId) == null)
            check(runtime.database.historyDao().conversationIncludingDeleted(conversationId)?.deletedAt != null)
            check(checkNotNull(runtime.session.historyRepository).get(conversationId) == null)
            val memoryContextPort = checkNotNull(runtime.session.memoryContextPort)
            check(memoryContextPort.contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT)
                .none { it.sourceConversationId == conversationId })
            check(memoryContextPort.contextFor(conversationId(token, "post-restart-chat"), SYNTHETIC_FORMAL_MEMORY_PROMPT)
                .none { it.sourceConversationId == conversationId })
            check(memoryRecords(runtime.session).size == baselineMemoryCount - 1)

            val rustConversationId = createAndEnqueueSyntheticTurn(runtime.session, token, "rust-delete").conversationId
            processAndRequireAck(runtime.session, rustConversationId)
            check(memoryRecords(runtime.session).size == baselineMemoryCount)
            check(preferences.edit().putInt("rustDeleteBaselineMemoryCount", baselineMemoryCount).commit())
            Log.i(TAG, "VERIFIED:ROOM_INTENT_RECOVERED_TO_RUST_TOMBSTONE")
        }

    private suspend fun seedRustTombstoneBeforeRoomAck(context: Context, token: String, requestId: String) {
        val database = SereaHistoryDatabase.open(context)
        val embeddedPort = EmbeddedCoreChatComposition.create(context)
        val nativeDeletionCore = SyntheticFormalMemoryRuntimeSourceDeletionCorePort(
            coreHandle = { embeddedPort.prepareSyntheticFixtureHandle() },
        )
        val preferences = preferences(context)
        val baselineMemoryCount = preferences.getInt("rustDeleteBaselineMemoryCount", -1)
        check(baselineMemoryCount >= 1)
        val crashingDeletionCore = MemoryRuntimeSourceDeletionCorePort { intent ->
            val committedGeneration = nativeDeletionCore.deleteSource(intent)
            check(committedGeneration > 0)
            check(preferences.edit()
                .putInt("rustDeleteOriginalPid", Process.myPid())
                .putString("rustDeleteConversationId", intent.conversationId)
                .putString("rustDeleteOperationId", intent.operationId)
                .commit())
            // Rust has committed the source tombstone; kill before the coordinator can complete
            // the corresponding Room journal row.
            Log.i(TAG, "BOUNDARY:RUST_TOMBSTONE_COMMITTED_BEFORE_ROOM_ACK:$requestId")
            terminateCurrentProcess()
        }
        val runtime = openRuntime(context, database, sourceDeletionCoreOverride = crashingDeletionCore, embeddedPort = embeddedPort)
        check(memoryRecords(runtime.session).size == baselineMemoryCount)
        val conversationId = conversationId(token, "rust-delete")
        check(runtime.database.historyDao().conversation(conversationId) != null)
        check(checkNotNull(runtime.session.memoryContextPort)
            .contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT)
            .any { it.sourceConversationId == conversationId })
        Log.i(TAG, "STAGE:RUST_DELETE_SOURCE_VERIFIED")
        val history = checkNotNull(runtime.session.historyRepository)
        history.delete(conversationId)
        Log.i(TAG, "STAGE:RUST_DELETE_ROOM_INTENT_COMMITTED")
        val pending = checkNotNull(runtime.database.historyDao().pendingMemoryRuntimeDeletion(conversationId))
        check(pending.isValid() && pending.state == "PENDING")
        Log.i(TAG, "STAGE:RUST_DELETE_INTENT_VERIFIED")
        check(checkNotNull(runtime.session.memoryRuntimeDeletionCoordinator).recoverPending())
        error("Formal source deletion did not terminate after the Rust tombstone commit")
    }

    private suspend fun recoverRustTombstoneBeforeRoomAck(context: Context, token: String) = withRuntime(context) { runtime ->
        val preferences = preferences(context)
        val originalPid = preferences.getInt("rustDeleteOriginalPid", -1)
        val conversationId = conversationId(token, "rust-delete")
        val operationId = checkNotNull(preferences.getString("rustDeleteOperationId", null))
        check(originalPid > 0 && originalPid != Process.myPid())
        check(preferences.getString("rustDeleteConversationId", null) == conversationId)
        val pending = checkNotNull(runtime.database.historyDao().pendingMemoryRuntimeDeletion(conversationId))
        check(pending.operationId == operationId && pending.state == "PENDING")

        check(checkNotNull(runtime.session.memoryRuntimeDeletionCoordinator).recoverPending())
        check(runtime.database.historyDao().latestMemoryRuntimeDeletion(conversationId)?.state == "COMPLETE")
        check(runtime.database.historyDao().pendingMemoryRuntimeDeletions().isEmpty())
        check(runtime.database.historyDao().conversationIncludingDeleted(conversationId)?.deletedAt != null)
        check(checkNotNull(runtime.session.historyRepository).get(conversationId) == null)
        check(checkNotNull(runtime.session.memoryContextPort)
            .contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT)
            .none { it.sourceConversationId == conversationId })
        val baselineMemoryCount = preferences.getInt("rustDeleteBaselineMemoryCount", -1)
        check(baselineMemoryCount >= 1)
        check(memoryRecords(runtime.session).size == baselineMemoryCount - 1)
        check(checkNotNull(runtime.session.memoryContextPort)
            .contextFor(conversationId(token, "outbox"), SYNTHETIC_FORMAL_MEMORY_PROMPT)
            .none { it.sourceConversationId == conversationId(token, "outbox") })
        check(checkNotNull(runtime.session.memoryContextPort)
            .contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT)
            .none { it.sourceConversationId == conversationId })
        Log.i(TAG, "VERIFIED:RUST_TOMBSTONE_REPLAYED_IDEMPOTENTLY_AND_ROOM_COMPLETED")
    }

    private suspend fun createAndEnqueueSyntheticTurn(
        session: ChatSessionComposition,
        token: String,
        purpose: String,
    ): CompletedTurnIdentity {
        val conversationId = conversationId(token, purpose)
        val userId = messageId(token, purpose, "user")
        val assistantId = messageId(token, purpose, "assistant")
        val now = System.currentTimeMillis()
        val history = session.historyRepository as? ConversationRepository
            ?: error("Synthetic formal history repository is unavailable")
        history.createWithFirstMessage(
            conversationId,
            "Synthetic formal recovery fixture",
            StoredMessage(
                id = userId,
                conversationId = conversationId,
                role = MessageRole.USER,
                text = SYNTHETIC_FORMAL_MEMORY_PROMPT,
                classification = DataClassification.UNKNOWN,
                createdAt = now,
                status = "PENDING",
                origin = DataOrigin.USER_AUTHORED,
                sourceLineage = setOf(DataOrigin.USER_AUTHORED),
            ),
        )
        val turn = CompletedTurnIdentity(conversationId, userId, assistantId)
        val sourceGeneration = checkNotNull(history.nextMemoryRuntimeSourceGeneration(conversationId))
        val operation = checkNotNull(session.memoryRuntimeOutboxIdentityPort)
            .identityFor(turn, sourceGeneration)
        check(history.completeTurnWithMemoryRuntimeOperation(
            userMessageId = userId,
            assistant = StoredMessage(
                id = assistantId,
                conversationId = conversationId,
                role = MessageRole.ASSISTANT,
                text = "Synthetic fixture response",
                classification = DataClassification.UNKNOWN,
                createdAt = now + 1,
                status = "COMPLETED",
                origin = DataOrigin.MODEL_OUTPUT,
            ),
            operation = operation,
        ))
        return turn
    }

    private suspend fun processAndRequireAck(session: ChatSessionComposition, conversationId: String) {
        val report = checkNotNull(session.memoryRuntimeOutboxWorkPort).processDue()
        check(report.outcomes == listOf(MemoryRuntimeProcessingOutcome.ACKNOWLEDGED))
        val rows = checkNotNull(session.historyRepository).get(conversationId)
        check(rows?.messages?.size == 2)
    }

    private suspend fun drainDueOutbox(session: ChatSessionComposition) {
        repeat(8) {
            val report = checkNotNull(session.memoryRuntimeOutboxWorkPort).processDue()
            check(!report.discoveryFailed && !report.invalidClock)
            if (report.enumerated == 0) return
            check(report.outcomes.size == report.enumerated)
            check(report.outcomes.all { it == MemoryRuntimeProcessingOutcome.ACKNOWLEDGED })
        }
        error("Synthetic process-death fixture did not drain due Memory outbox rows")
    }

    private suspend fun memoryRecords(session: ChatSessionComposition): List<MemoryManagementRecord> =
        when (val result = checkNotNull(session.memoryManagementRepository).list()) {
            is MemoryManagementReadResult.Ready -> result.snapshot.records
            else -> error("Synthetic formal Memory list was unavailable")
        }

    private suspend fun openRuntime(
        context: Context,
        database: SereaHistoryDatabase,
        outboxStoreOverride: MemoryRuntimeOutboxStore? = null,
        outboxCoreOverride: MemoryRuntimeCorePort? = null,
        sourceDeletionCoreOverride: MemoryRuntimeSourceDeletionCorePort? = null,
        embeddedPort: EmbeddedCoreModelChatPort = EmbeddedCoreChatComposition.create(context),
    ): OpenRuntime {
        val base = ChatSessionComposition(
            modelChatPort = embeddedPort,
            historyRepository = null,
            usageRepository = null,
            embeddedCoreDiagnostic = true,
        )
        val session = SyntheticFormalMemoryRuntimeChatSessionFactory().connect(
            applicationContext = context.applicationContext,
            base = base,
            databaseOverride = database,
            historyCipherOverride = KeystoreAesGcm(HISTORY_KEY_ALIAS),
            memoryRuntimeWakeSchedulerOverride = NoOpMemoryRuntimeWakeScheduler,
            memoryRuntimeOutboxStoreOverride = outboxStoreOverride,
            memoryRuntimeOutboxCoreOverride = outboxCoreOverride,
            memoryRuntimeSourceDeletionCoreOverride = sourceDeletionCoreOverride,
            memoryRuntimeOutboxLeaseDurationMs = LEASE_DURATION_MS,
        )
        return OpenRuntime(database, embeddedPort, session)
    }

    private suspend fun withRuntime(
        context: Context,
        embeddedPort: EmbeddedCoreModelChatPort = EmbeddedCoreChatComposition.create(context),
        block: suspend (OpenRuntime) -> Unit,
    ) {
        val database = SereaHistoryDatabase.open(context)
        val runtime = openRuntime(context, database, embeddedPort = embeddedPort)
        try {
            block(runtime)
        } finally {
            // SereaHistoryDatabase.open() is an app-process singleton. Keep it alive across
            // harness broadcasts; an actual process kill is the only close/reopen boundary.
            runCatching { runtime.embeddedPort.close() }
        }
    }

    private fun requireOutboxInvariant(purpose: String, code: String, condition: Boolean) {
        val result = if (condition) "PASS" else "FAIL"
        Log.i(TAG, "OUTBOX_RECOVERY_INVARIANT:purpose=$purpose:invariantCode=$code:result=$result")
        if (!condition) {
            val phase = when (purpose) {
                "claim" -> "CLAIM"
                "auth" -> "AUTH"
                else -> throw IllegalArgumentException("Unsupported formal outbox recovery purpose")
            }
            throw IllegalStateException("FORMAL_OUTBOX_${phase}_RECOVERY_$code")
        }
    }

    private fun <T : Any> requireOutboxValue(purpose: String, code: String, value: T?): T {
        requireOutboxInvariant(purpose, code, value != null)
        return checkNotNull(value)
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun conversationId(token: String, purpose: String): String =
        "conversation-${UUID.nameUUIDFromBytes("$token:$purpose".toByteArray(Charsets.UTF_8))}"

    private fun messageId(token: String, purpose: String, role: String): String =
        "message-${UUID.nameUUIDFromBytes("$token:$purpose:$role".toByteArray(Charsets.UTF_8))}"

    private fun terminateCurrentProcess(): Nothing {
        Process.killProcess(Process.myPid())
        error("Process termination unexpectedly returned")
    }

    private data class OpenRuntime(
        val database: SereaHistoryDatabase,
        val embeddedPort: EmbeddedCoreModelChatPort,
        val session: ChatSessionComposition,
    )
}
