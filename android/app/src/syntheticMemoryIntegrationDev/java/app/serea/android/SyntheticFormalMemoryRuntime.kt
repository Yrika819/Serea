package app.serea.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import android.content.Context
import kotlinx.coroutines.withContext
import uniffi.serea_android_bridge.BridgeException
import uniffi.serea_android_bridge.MemoryRuntimeOperationIdentity
import uniffi.serea_android_bridge.MemoryRuntimeSourceClassification
import uniffi.serea_android_bridge.SyntheticMemoryRuntimeApplyRequest
import uniffi.serea_android_bridge.SyntheticMemoryRuntimePage
import uniffi.serea_android_bridge.SyntheticMemoryRuntimeRecord
import uniffi.serea_android_bridge.SyntheticMemoryRuntimeSearch
import uniffi.serea_android_bridge.syntheticMemoryRuntimeApply
import uniffi.serea_android_bridge.syntheticMemoryRuntimeDelete
import uniffi.serea_android_bridge.syntheticMemoryRuntimeDeleteConversation
import uniffi.serea_android_bridge.syntheticMemoryRuntimeForget
import uniffi.serea_android_bridge.syntheticMemoryRuntimeGeneration
import uniffi.serea_android_bridge.syntheticMemoryRuntimeIdentity
import uniffi.serea_android_bridge.syntheticMemoryRuntimeList
import uniffi.serea_android_bridge.syntheticMemoryRuntimeSearch

/** This lane is deliberately restricted to the exact synthetic Chat fixture. */
internal const val SYNTHETIC_FORMAL_MEMORY_PROMPT = "S1-02 synthetic runtime check"
private const val SYNTHETIC_OWNER_AUTH_TTL_MS = 60_000L
private const val SYNTHETIC_RETRY_DELAY_MS = 30_000L
private const val MAX_MANAGEMENT_PAGE_SIZE = 32
private const val MAX_MANAGEMENT_PAGES = 4
private const val DEFAULT_DATABASE_NAME = "serea-history.db"
private const val DEFAULT_HISTORY_KEY_ALIAS = "serea-history-v1"

internal class SyntheticFormalMemoryRuntimeChatSessionFactory : SyntheticMemoryRuntimeChatSessionFactory {
    override fun connect(
        applicationContext: Context,
        base: ChatSessionComposition,
        databaseOverride: SereaHistoryDatabase?,
        historyCipherOverride: KeystoreAesGcm?,
        memoryRuntimeWakeSchedulerOverride: MemoryRuntimeWakeScheduler?,
        memoryRuntimeOutboxStoreOverride: MemoryRuntimeOutboxStore?,
        memoryRuntimeOutboxCoreOverride: MemoryRuntimeCorePort?,
        memoryRuntimeSourceDeletionCoreOverride: MemoryRuntimeSourceDeletionCorePort?,
        memoryRuntimeOutboxLeaseDurationMs: Long,
    ): ChatSessionComposition {
        // The volatile diagnostic Chat uses an in-memory history port and must never be
        // replaced by the formal Room runtime. Room-backed diagnostic Chat still needs this
        // factory for durable deletion and recovery; the separate JobService base has no history.
        if (base.embeddedCoreDiagnostic && base.historyRepository is InMemoryDiagnosticConversationHistory) {
            require(
                databaseOverride == null && historyCipherOverride == null &&
                    memoryRuntimeWakeSchedulerOverride == null && memoryRuntimeOutboxStoreOverride == null &&
                    memoryRuntimeOutboxCoreOverride == null && memoryRuntimeSourceDeletionCoreOverride == null &&
                    memoryRuntimeOutboxLeaseDurationMs == 60_000L,
            ) { "Formal Memory cannot be attached to the volatile diagnostic Chat session." }
            return base
        }
        require(databaseOverride == null && historyCipherOverride == null || memoryRuntimeWakeSchedulerOverride != null) {
            "Synthetic Memory overrides require an explicit wake scheduler."
        }
        val embeddedPort = base.modelChatPort as? EmbeddedCoreModelChatPort
            ?: throw IllegalStateException("Synthetic Memory Core is unavailable.")
        val database = databaseOverride ?: SereaHistoryDatabase.open(applicationContext)
        val historyCipher = historyCipherOverride ?: KeystoreAesGcm(DEFAULT_HISTORY_KEY_ALIAS)
        val wakeScheduler = memoryRuntimeWakeSchedulerOverride ?: SyntheticFormalMemoryRuntimeScheduler(
            applicationContext,
            DEFAULT_DATABASE_NAME,
            DEFAULT_HISTORY_KEY_ALIAS,
        )
        val startupRecoveryScheduled = wakeScheduler.scheduleStartupRecovery()
        check(startupRecoveryScheduled || wakeScheduler === NoOpMemoryRuntimeWakeScheduler) {
            "Synthetic Memory persistent recovery is unavailable."
        }
        val usage = UsageRepository(database.usageDao())
        val localDemoPort = DemoChatComposition.create(usage, demoPort = embeddedPort)
        val clock = AndroidMemoryRuntimeClock(applicationContext)
        val coreHandle: suspend () -> ULong = { embeddedPort.prepareSyntheticFixtureHandle() }
        val coreGeneration = SyntheticMemoryRuntimeCoreGenerationPort {
            val now = clock.nowMs()
            syntheticMemoryRuntimeGeneration(
                coreHandle(),
                "synthetic-memory-list-v1",
                now.toULong(),
            ).toLong()
        }
        val managementRepository = base.memoryManagementRepository
            ?: SyntheticMemoryManagementRepositoryFactoryLoader.loadOrNull()
                ?.create(embeddedPort)
                ?: throw IllegalStateException("Synthetic formal Memory management is unavailable.")
        val deletionCoordinator = MemoryRuntimeDeletionCoordinator(
            dao = database.historyDao(),
            authorizer = SyntheticFormalMemoryRuntimeSourceDeletionAuthorizer(database.historyDao()),
            core = memoryRuntimeSourceDeletionCoreOverride
                ?: SyntheticFormalMemoryRuntimeSourceDeletionCorePort(coreHandle, clock),
            clock = clock::nowMs,
            wakeScheduler = wakeScheduler,
        )
        val history = ConversationRepository(
            database.historyDao(),
            historyCipher,
            memoryRuntimeDeletionCoordinator = deletionCoordinator,
        )
        val worker = SyntheticFormalMemoryRuntimeOutboxWorker(
            store = memoryRuntimeOutboxStoreOverride ?: RoomMemoryRuntimeOutboxStore(database.historyDao()),
            coreHandle = coreHandle,
            history = history,
            clock = clock,
            coreGeneration = coreGeneration,
            deletionCoordinator = deletionCoordinator,
            leaseDurationMs = memoryRuntimeOutboxLeaseDurationMs,
            coreOverride = memoryRuntimeOutboxCoreOverride,
        )
        return base.copy(
            modelChatPort = localDemoPort,
            historyRepository = history,
            usageRepository = usage,
            completedTurnObserver = SyntheticFormalMemoryRuntimeCompletedTurnObserver(worker, wakeScheduler),
            memoryRuntimeOutboxIdentityPort = SyntheticFormalMemoryRuntimeIdentityPort(history, coreGeneration),
            memoryManagementRepository = managementRepository,
            memoryContextPort = SyntheticFormalMemoryContextProvider(
                database = database,
                history = history,
                memory = managementRepository,
                coreGeneration = coreGeneration,
                clock = clock,
            ),
            memoryRuntimeDeletionCoordinator = deletionCoordinator,
            memoryRuntimeWakeScheduler = wakeScheduler,
            memoryRuntimeOutboxWorkPort = worker,
        )
    }
}

internal class SyntheticFormalMemoryManagementRepositoryFactory : SyntheticMemoryManagementRepositoryFactory {
    override fun create(modelChatPort: ModelChatPort): MemoryManagementRepository {
        val embeddedPort = modelChatPort as? EmbeddedCoreModelChatPort
            ?: throw IllegalStateException("Synthetic Memory Core is unavailable.")
        return SyntheticFormalMemoryManagementRepository(
            coreHandle = { embeddedPort.prepareSyntheticFixtureHandle() },
        )
    }
}

/** Core-derived identity only after the encrypted Chat row is verified as the exact fixture. */
internal fun interface SyntheticMemoryRuntimeIdentityNativePort {
    fun identity(turn: CompletedTurnIdentity, sourceGeneration: Long): MemoryRuntimeOperationIdentity
}

internal fun interface SyntheticMemoryRuntimeCoreGenerationPort {
    suspend fun currentOwnerGeneration(): Long
}

/** Core-derived identity only after the encrypted Chat row is verified as the exact fixture. */
internal class SyntheticFormalMemoryRuntimeIdentityPort(
    private val history: ConversationHistoryPort,
    private val coreGeneration: SyntheticMemoryRuntimeCoreGenerationPort,
    private val nativeIdentity: SyntheticMemoryRuntimeIdentityNativePort = SyntheticMemoryRuntimeIdentityNativePort { turn, generation ->
        syntheticMemoryRuntimeIdentity(
            turn.conversationId,
            turn.userMessageId,
            turn.assistantMessageId,
            generation.toULong(),
            SYNTHETIC_MEMORY_EXTRACTION_CONTRACT_VERSION.toUInt(),
            MemoryRuntimeSourceClassification.PUBLIC,
        )
    },
) : MemoryRuntimeOutboxIdentityPort {
    override suspend fun identityFor(
        turn: CompletedTurnIdentity,
        sourceGeneration: Long,
    ): MemoryRuntimeOutboxRow {
        require(sourceGeneration > 0) { "Synthetic Memory source generation is invalid." }
        val conversation = history.get(turn.conversationId)
            ?: throw IllegalStateException("Synthetic Memory source is unavailable.")
        require(conversation.id == turn.conversationId) { "Synthetic Memory source is unavailable." }
        val source = conversation.messages.singleOrNull {
            it.id == turn.userMessageId && it.conversationId == turn.conversationId
        } ?: throw IllegalStateException("Synthetic Memory source is unavailable.")
        require(isSyntheticUserSource(source, pending = true)) {
            "Synthetic Memory source is not eligible."
        }
        val identity = nativeIdentity.identity(turn, sourceGeneration)
        val coreOwnerGeneration = coreGeneration.currentOwnerGeneration()
        require(coreOwnerGeneration > 0) { "Synthetic Memory Core generation is invalid." }
        return MemoryRuntimeOutboxRow(
            operationId = identity.operationId,
            ownerBinding = identity.ownerBinding,
            conversationId = turn.conversationId,
            userMessageId = turn.userMessageId,
            assistantMessageId = turn.assistantMessageId,
            sourceGeneration = identity.sourceGeneration.toLong(),
            coreOwnerGeneration = coreOwnerGeneration,
            contractVersion = identity.contractVersion.toInt(),
            identityDigest = identity.identityDigest,
            lineageDigest = identity.lineageDigest,
        ).also { require(it.isValid()) { "Synthetic Memory operation identity is invalid." } }
    }
}

/** Synthetic Owner authorization is not OS/human authentication and is never a production adapter. */
internal class SyntheticFormalMemoryRuntimeOwnerAuthenticator(
    private val history: ConversationHistoryPort,
    private val clock: MemoryRuntimeClock,
    private val coreGeneration: SyntheticMemoryRuntimeCoreGenerationPort,
    private val nativeIdentity: SyntheticMemoryRuntimeIdentityNativePort = SyntheticMemoryRuntimeIdentityNativePort { turn, generation ->
        syntheticMemoryRuntimeIdentity(
            turn.conversationId,
            turn.userMessageId,
            turn.assistantMessageId,
            generation.toULong(),
            SYNTHETIC_MEMORY_EXTRACTION_CONTRACT_VERSION.toUInt(),
            MemoryRuntimeSourceClassification.PUBLIC,
        )
    },
) : MemoryRuntimeOwnerAuthenticator {
    override suspend fun authorize(row: MemoryRuntimeOutboxRow): MemoryRuntimeCapability? {
        if (!row.isValid() || !isVerifiedCompletedTurn(history, row)) return null
        val identity = nativeIdentity.identity(
            CompletedTurnIdentity(row.conversationId, row.userMessageId, row.assistantMessageId),
            row.sourceGeneration,
        )
        if (!identity.matches(row) || coreGeneration.currentOwnerGeneration() != row.coreOwnerGeneration) return null
        val nowMs = clock.nowMs()
        if (nowMs < 0) return null
        val expiresAtMs = runCatching { Math.addExact(nowMs, SYNTHETIC_OWNER_AUTH_TTL_MS) }.getOrNull()
            ?: return null
        return MemoryRuntimeCapability.issue(row, expiresAtMs, "synthetic-memory-register-v1")
    }
}

/** Applies only the fixed synthetic source to the formal protected-storage MemoryApi. */
internal class SyntheticFormalMemoryRuntimeCorePort(
    private val coreHandle: suspend () -> ULong,
    private val history: ConversationHistoryPort,
    private val clock: MemoryRuntimeClock,
) : MemoryRuntimeCorePort {
    override suspend fun apply(
        row: MemoryRuntimeOutboxRow,
        capability: MemoryRuntimeCapability,
    ): MemoryRuntimeCoreResult = withContext(Dispatchers.IO) {
        val initialSample = clock.sample()
        if (!capability.isLeaseWindowOpen(initialSample) || capability.isExpiredAt(initialSample)) {
            return@withContext MemoryRuntimeCoreResult.LeaseExpired
        }
        if (!capability.isBoundTo(row, initialSample)) return@withContext MemoryRuntimeCoreResult.Denied
        val source = try {
            verifiedCompletedSource(history, row)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: HistoryUnavailableException) {
            return@withContext retryAt(initialSample.wallTimeMs)
        } catch (_: Exception) {
            return@withContext MemoryRuntimeCoreResult.Denied
        } ?: return@withContext MemoryRuntimeCoreResult.Denied
        val handle = try {
            coreHandle()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withContext retryAt(clock.nowMs())
        }
        val dispatchSample = clock.sample()
        if (!capability.isLeaseWindowOpen(dispatchSample) || capability.isExpiredAt(dispatchSample)) {
            return@withContext MemoryRuntimeCoreResult.LeaseExpired
        }
        val token = capability.consumeForCore(row, dispatchSample)
            ?: return@withContext MemoryRuntimeCoreResult.Denied
        val nowMs = dispatchSample.wallTimeMs
        if (nowMs < 0) return@withContext MemoryRuntimeCoreResult.LeaseExpired
        try {
            val receipt = syntheticMemoryRuntimeApply(
                handle,
                token,
                SyntheticMemoryRuntimeApplyRequest(
                    conversationId = row.conversationId,
                    userMessageId = row.userMessageId,
                    assistantMessageId = row.assistantMessageId,
                    sourceGeneration = row.sourceGeneration.toULong(),
                    expectedOwnerGeneration = row.coreOwnerGeneration.toULong(),
                    contractVersion = row.contractVersion.toUInt(),
                    classification = MemoryRuntimeSourceClassification.PUBLIC,
                    expectedOwnerBinding = row.ownerBinding,
                    expectedIdentityDigest = row.identityDigest,
                    expectedLineageDigest = row.lineageDigest,
                    userText = source.text,
                ),
                nowMs.toULong(),
            )
            if (receipt.operationId == row.operationId &&
                receipt.ownerBinding == row.ownerBinding &&
                receipt.sourceGeneration.toLong() == row.sourceGeneration &&
                receipt.ownerGeneration.toLong() == row.coreOwnerGeneration &&
                receipt.identityDigest == row.identityDigest &&
                receipt.lineageDigest == row.lineageDigest &&
                receipt.contractVersion.toInt() == row.contractVersion
            ) {
                MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(row))
            } else {
                MemoryRuntimeCoreResult.Denied
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: BridgeException.MemoryStaleGeneration) {
            MemoryRuntimeCoreResult.Denied
        } catch (_: BridgeException.InvalidSyntheticInput) {
            MemoryRuntimeCoreResult.Denied
        } catch (_: BridgeException.StorageUnavailable) {
            retryAt(nowMs)
        } catch (_: Exception) {
            retryAt(nowMs)
        }
    }

    private fun retryAt(nowMs: Long): MemoryRuntimeCoreResult =
        runCatching { Math.addExact(nowMs, SYNTHETIC_RETRY_DELAY_MS) }.getOrNull()
            ?.let(MemoryRuntimeCoreResult::RetryAt) ?: MemoryRuntimeCoreResult.LeaseExpired
}

/** Explicit host trigger for synthetic tests; normal composition has no scheduler or provider. */
internal class SyntheticFormalMemoryRuntimeSourceDeletionAuthorizer(
    private val dao: HistoryDao,
) : MemoryRuntimeSourceDeletionAuthorizer {
    override suspend fun authorize(conversationId: String): Boolean =
        dao.conversation(conversationId)?.deletedAt == null
}

internal class SyntheticFormalMemoryRuntimeSourceDeletionCorePort(
    private val coreHandle: suspend () -> ULong,
    private val clock: MemoryRuntimeClock = MemoryRuntimeClock { System.currentTimeMillis() },
) : MemoryRuntimeSourceDeletionCorePort {
    override suspend fun deleteSource(intent: MemoryRuntimeDeletionRow): Long = withContext(Dispatchers.IO) {
        require(intent.isValid() && intent.state == "PENDING")
        val nowMs = maxOf(clock.nowMs(), intent.requestedAtMs)
        require(nowMs >= 0L)
        syntheticMemoryRuntimeDeleteConversation(
            coreHandle(),
            SOURCE_DELETE_AUTHORIZATION_TOKEN,
            nowMs.toULong(),
            intent.conversationId,
            intent.sourceGeneration.toULong(),
            intent.tombstoneGeneration.toULong(),
            intent.operationId,
        ).toLong()
    }

    private companion object {
        const val SOURCE_DELETE_AUTHORIZATION_TOKEN = "synthetic-memory-source-delete-v1"
    }
}

internal class SyntheticFormalMemoryRuntimeOutboxWorker(
    store: MemoryRuntimeOutboxStore,
    coreHandle: suspend () -> ULong,
    history: ConversationHistoryPort,
    clock: MemoryRuntimeClock,
    coreGeneration: SyntheticMemoryRuntimeCoreGenerationPort,
    private val deletionCoordinator: MemoryRuntimeDeletionCoordinator,
    private val coreOverride: MemoryRuntimeCorePort? = null,
    leaseDurationMs: Long = 60_000L,
) : MemoryRuntimeOutboxWorkPort {
    private val processor = MemoryRuntimeOutboxProcessor(
        store = store,
        ownerAuthenticator = SyntheticFormalMemoryRuntimeOwnerAuthenticator(history, clock, coreGeneration = coreGeneration),
        core = coreOverride ?: SyntheticFormalMemoryRuntimeCorePort(coreHandle, history, clock),
        clock = clock,
    )
    private val worker = MemoryRuntimeOutboxWorker(
        store = store,
        processor = processor,
        clock = clock,
        leaseDurationMs = leaseDurationMs,
        maxBatchSize = MAX_MANAGEMENT_PAGE_SIZE,
    )

    override suspend fun processDue(): MemoryRuntimeOutboxWorkerReport =
        if (deletionCoordinator.recoverPending()) worker.processDue()
        else MemoryRuntimeOutboxWorkerReport(0, emptyList(), discoveryFailed = true)
}

internal class SyntheticFormalMemoryRuntimeCompletedTurnObserver(
    private val worker: MemoryRuntimeOutboxWorkPort,
    private val wakeScheduler: MemoryRuntimeWakeScheduler,
) : CompletedTurnObserver {
    override suspend fun onCompleted(turn: CompletedTurnIdentity) {
        wakeScheduler.onRecoveryNeeded(minimumLatencyMs = RECOVERY_WAKE_DELAY_MS)
        val report = worker.processDue()
        if (report.discoveryFailed || report.invalidClock || report.outcomes.any {
                it == MemoryRuntimeProcessingOutcome.RETRY_SCHEDULED ||
                    it == MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
            }) {
            wakeScheduler.onRecoveryNeeded(minimumLatencyMs = RECOVERY_WAKE_DELAY_MS)
        }
    }

    private companion object {
        const val RECOVERY_WAKE_DELAY_MS = 60_000L
    }
}

/** Formal MemoryApi management repository for the synthetic integration build only. */
internal class SyntheticFormalMemoryManagementRepository(
    private val coreHandle: suspend () -> ULong,
    private val clock: MemoryRuntimeClock = MemoryRuntimeClock { System.currentTimeMillis() },
) : MemoryManagementRepository by AuthenticatedMemoryManagementRepository(
    ownerAuth = MemoryManagementOwnerAuthPort { operation ->
        MemoryManagementOwnerAuthorization.Granted(
            MemoryManagementOwnerCapability(operation, syntheticManagementToken(operation)),
        )
    },
    core = SyntheticFormalMemoryManagementCorePort(coreHandle, clock),
)

private class SyntheticFormalMemoryManagementCorePort(
    private val coreHandle: suspend () -> ULong,
    private val clock: MemoryRuntimeClock,
) : MemoryManagementCorePort {
    override suspend fun list(capability: MemoryManagementOwnerCapability) = withContext(Dispatchers.IO) {
        try {
            val token = capability.tokenFor(MemoryManagementOperation.List)
            val handle = coreHandle()
            val nowMs = clock.nowMs().toULong()
            var page = syntheticMemoryRuntimeList(
                handle, token, nowMs, null, MAX_MANAGEMENT_PAGE_SIZE.toUShort(),
            )
            val generation = page.generation
            val records = page.records.toMutableList()
            var pageCount = 1
            while (page.nextCursor != null) {
                if (pageCount >= MAX_MANAGEMENT_PAGES) return@withContext MemoryManagementReadResult.Failed
                page = syntheticMemoryRuntimeList(
                    handle, token, nowMs, page.nextCursor, MAX_MANAGEMENT_PAGE_SIZE.toUShort(),
                )
                if (page.generation != generation) return@withContext MemoryManagementReadResult.Failed
                records += page.records
                pageCount++
            }
            MemoryManagementReadResult.Ready(
                MemoryManagementSnapshot(generation.toLong(), records.map { it.toManagementRecord() }),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            MemoryManagementReadResult.Failed
        }
    }

    override suspend fun search(
        capability: MemoryManagementOwnerCapability,
        query: String,
    ) = withContext(Dispatchers.IO) {
        try {
            syntheticMemoryRuntimeSearch(
                coreHandle(),
                capability.tokenFor(MemoryManagementOperation.Search),
                clock.nowMs().toULong(),
                query,
                MAX_MANAGEMENT_PAGE_SIZE.toUShort(),
            ).toReadResult()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            MemoryManagementReadResult.Failed
        }
    }

    override suspend fun delete(
        capability: MemoryManagementOwnerCapability,
        memoryId: String,
        expectedGeneration: Long,
    ) = withContext(Dispatchers.IO) {
        try {
            syntheticMemoryRuntimeDelete(
                coreHandle(),
                capability.tokenFor(MemoryManagementOperation.Delete),
                clock.nowMs().toULong(),
                memoryId,
                expectedGeneration.toULong(),
            ).toMutationResult()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: BridgeException.MemoryStaleGeneration) {
            MemoryManagementMutationResult.StaleGeneration
        } catch (_: Exception) {
            MemoryManagementMutationResult.Failed
        }
    }

    override suspend fun forget(
        capability: MemoryManagementOwnerCapability,
        expectedGeneration: Long,
    ) = withContext(Dispatchers.IO) {
        try {
            syntheticMemoryRuntimeForget(
                coreHandle(),
                capability.tokenFor(MemoryManagementOperation.Forget),
                clock.nowMs().toULong(),
                expectedGeneration.toULong(),
            ).toMutationResult()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: BridgeException.MemoryStaleGeneration) {
            MemoryManagementMutationResult.StaleGeneration
        } catch (_: Exception) {
            MemoryManagementMutationResult.Failed
        }
    }
}

private suspend fun isVerifiedCompletedTurn(
    history: ConversationHistoryPort,
    row: MemoryRuntimeOutboxRow,
): Boolean {
    val conversation = try {
        history.get(row.conversationId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } ?: return false
    return conversation.id == row.conversationId &&
        conversation.messages.singleOrNull { it.id == row.userMessageId }
            ?.let { isSyntheticUserSource(it, pending = false) } == true &&
        conversation.messages.singleOrNull { it.id == row.assistantMessageId }
            ?.let {
                it.conversationId == row.conversationId && it.role == MessageRole.ASSISTANT &&
                    it.status == "COMPLETED" && it.origin == DataOrigin.MODEL_OUTPUT
            } == true
}

private suspend fun verifiedCompletedSource(
    history: ConversationHistoryPort,
    row: MemoryRuntimeOutboxRow,
): StoredMessage? {
    val conversation = history.get(row.conversationId) ?: return null
    if (conversation.id != row.conversationId) return null
    val user = conversation.messages.singleOrNull { it.id == row.userMessageId }
        ?.takeIf { isSyntheticUserSource(it, pending = false) } ?: return null
    val assistant = conversation.messages.singleOrNull { it.id == row.assistantMessageId } ?: return null
    if (assistant.conversationId != row.conversationId || assistant.role != MessageRole.ASSISTANT ||
        assistant.status != "COMPLETED" || assistant.origin != DataOrigin.MODEL_OUTPUT
    ) return null
    return user
}

private fun isSyntheticUserSource(message: StoredMessage, pending: Boolean): Boolean =
    message.role == MessageRole.USER && message.text == SYNTHETIC_FORMAL_MEMORY_PROMPT &&
        message.origin == DataOrigin.USER_AUTHORED && message.sourceLineage == setOf(DataOrigin.USER_AUTHORED) &&
        message.classification == DataClassification.UNKNOWN &&
        message.status == if (pending) "PENDING" else "COMPLETED"

private fun MemoryRuntimeOperationIdentity.matches(row: MemoryRuntimeOutboxRow): Boolean =
    operationId == row.operationId && ownerBinding == row.ownerBinding &&
        sourceGeneration.toLong() == row.sourceGeneration && contractVersion.toInt() == row.contractVersion &&
        identityDigest == row.identityDigest && lineageDigest == row.lineageDigest

private fun SyntheticMemoryRuntimePage.toReadResult() = MemoryManagementReadResult.Ready(
    MemoryManagementSnapshot(generation.toLong(), records.map(SyntheticMemoryRuntimeRecord::toManagementRecord)),
)

private fun SyntheticMemoryRuntimeSearch.toReadResult() = MemoryManagementReadResult.Ready(
    MemoryManagementSnapshot(generation.toLong(), records.map(SyntheticMemoryRuntimeRecord::toManagementRecord)),
)

private fun SyntheticMemoryRuntimeRecord.toManagementRecord() = MemoryManagementRecord(
    memoryId = memoryId,
    summary = summary,
    kind = kind,
    classification = classification,
    createdAtMs = createdAtMs.toLong(),
    expiresAtMs = expiresAtMs.toLong(),
)

private fun ULong.toMutationResult() = MemoryManagementMutationResult.Applied(toLong())

private fun syntheticManagementToken(operation: MemoryManagementOperation) = when (operation) {
    MemoryManagementOperation.List -> "synthetic-memory-list-v1"
    MemoryManagementOperation.Search -> "synthetic-memory-search-v1"
    MemoryManagementOperation.Delete -> "synthetic-memory-delete-v1"
    MemoryManagementOperation.Forget -> "synthetic-memory-forget-v1"
}

private fun MemoryManagementOwnerCapability.tokenFor(operation: MemoryManagementOperation): String {
    check(this.operation == operation) { "Synthetic Memory capability scope mismatch." }
    return opaqueToken
}
