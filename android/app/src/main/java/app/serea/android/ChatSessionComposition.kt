package app.serea.android

import android.content.Context
import androidx.lifecycle.ViewModelStoreOwner

/** A Chat dependency bundle selected once by the Activity's build-gated composition root. */
internal data class ChatSessionComposition(
    val modelChatPort: ModelChatPort,
    val historyRepository: ConversationHistoryPort?,
    val usageRepository: UsageRepository?,
    val embeddedCoreDiagnostic: Boolean,
    /** Null in every normal composition; opt-in synthetic lane only. */
    val memoryRuntimeOutboxIdentityPort: MemoryRuntimeOutboxIdentityPort? = null,
    /** Null unless an explicitly constructed synthetic runtime worker is available. */
    val completedTurnObserver: CompletedTurnObserver? = null,
    /** Management surface is absent in normal composition and opt-in outside synthetic builds. */
    val memoryManagementRepository: MemoryManagementRepository? = null,
    /** Context retrieval is disabled unless an explicitly opted-in synthetic factory supplies it. */
    val memoryContextPort: MemoryContextPort? = null,
    /** Source-deletion recovery is absent in normal composition. */
    val memoryRuntimeDeletionCoordinator: MemoryRuntimeDeletionCoordinator? = null,
    /** Durable wake and worker ports are absent in normal composition. */
    val memoryRuntimeWakeScheduler: MemoryRuntimeWakeScheduler? = null,
    val memoryRuntimeOutboxWorkPort: MemoryRuntimeOutboxWorkPort? = null,
)

/** Implemented only in the explicitly opted-in isolated Embedded Core source set. */
internal interface EmbeddedCoreDiagnosticChatSessionFactory {
    fun create(owner: ViewModelStoreOwner, applicationContext: Context): ChatSessionComposition
}

internal interface EmbeddedCoreCloudChatPortFactory {
    fun wrap(owner: ViewModelStoreOwner, applicationContext: Context, cloudPort: GatedCloudModelChatPort): ModelChatPort
}

internal interface SyntheticMemoryManagementRepositoryFactory {
    fun create(modelChatPort: ModelChatPort): MemoryManagementRepository
}

/** Connects the formal Memory runtime only in the dedicated synthetic source set. */
internal interface SyntheticMemoryRuntimeChatSessionFactory {
    fun connect(
        applicationContext: Context,
        base: ChatSessionComposition,
        databaseOverride: SereaHistoryDatabase? = null,
        historyCipherOverride: KeystoreAesGcm? = null,
        memoryRuntimeWakeSchedulerOverride: MemoryRuntimeWakeScheduler? = null,
        memoryRuntimeOutboxStoreOverride: MemoryRuntimeOutboxStore? = null,
        memoryRuntimeOutboxCoreOverride: MemoryRuntimeCorePort? = null,
        memoryRuntimeSourceDeletionCoreOverride: MemoryRuntimeSourceDeletionCorePort? = null,
        memoryRuntimeOutboxLeaseDurationMs: Long = 60_000L,
    ): ChatSessionComposition
}

internal object SyntheticMemoryRuntimeChatSessionFactoryLoader {
    private const val PROVIDER_CLASS = "app.serea.android.SyntheticFormalMemoryRuntimeChatSessionFactory"

    fun loadOrNull(): SyntheticMemoryRuntimeChatSessionFactory? = try {
        Class.forName(PROVIDER_CLASS).getDeclaredConstructor().newInstance()
            as SyntheticMemoryRuntimeChatSessionFactory
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: LinkageError) {
        null
    }
}

internal object SyntheticMemoryManagementRepositoryFactoryLoader {
    private const val PROVIDER_CLASS = "app.serea.android.SyntheticFormalMemoryManagementRepositoryFactory"

    fun loadOrNull(): SyntheticMemoryManagementRepositoryFactory? = try {
        Class.forName(PROVIDER_CLASS).getDeclaredConstructor().newInstance()
            as SyntheticMemoryManagementRepositoryFactory
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: LinkageError) {
        null
    }
}

internal object EmbeddedCoreCloudChatPortFactoryLoader {
    private const val PROVIDER_CLASS = "app.serea.android.EmbeddedCoreDiagnosticChatSessionProvider"

    fun loadOrNull(): EmbeddedCoreCloudChatPortFactory? = try {
        Class.forName(PROVIDER_CLASS).getDeclaredConstructor().newInstance() as EmbeddedCoreCloudChatPortFactory
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: LinkageError) {
        null
    }
}

internal object EmbeddedCoreDiagnosticChatSessionFactoryLoader {
    private const val PROVIDER_CLASS = "app.serea.android.EmbeddedCoreDiagnosticChatSessionProvider"

    fun load(): EmbeddedCoreDiagnosticChatSessionFactory =
        Class.forName(PROVIDER_CLASS).getDeclaredConstructor().newInstance() as EmbeddedCoreDiagnosticChatSessionFactory
}

internal object ChatSessionCompositionFactory {
    fun normalDemo(
        modelChatPort: ModelChatPort,
        historyRepository: ConversationHistoryPort?,
        usageRepository: UsageRepository?,
    ) = ChatSessionComposition(
        modelChatPort = modelChatPort,
        historyRepository = historyRepository,
        usageRepository = usageRepository,
        embeddedCoreDiagnostic = false,
    )

    fun create(
        embeddedCoreDiagnosticEnabled: Boolean,
        demo: () -> ChatSessionComposition,
        embeddedCoreDiagnostic: () -> ChatSessionComposition,
    ): ChatSessionComposition {
        if (!embeddedCoreDiagnosticEnabled) return demo()
        return try {
            embeddedCoreDiagnostic().copy(embeddedCoreDiagnostic = true)
        } catch (_: Exception) {
            unavailableDiagnosticSession()
        } catch (_: LinkageError) {
            unavailableDiagnosticSession()
        }
    }

    private fun unavailableDiagnosticSession() = ChatSessionComposition(
        modelChatPort = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                throw ModelChatFailure("Embedded Core diagnostic is unavailable; the local Chat request was not sent.")
        },
        // Never fall back to the Room-backed product history or Usage path in a broken diagnostic build.
        historyRepository = null,
        usageRepository = null,
        embeddedCoreDiagnostic = true,
    )
}
