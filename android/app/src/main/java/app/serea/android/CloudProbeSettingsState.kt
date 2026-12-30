package app.serea.android

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val CLOUD_PROBE_CATALOG_REFRESH_INTERVAL_MILLIS = 1_000L

/** Re-evaluates time-bounded catalog evidence while the Settings route remains visible. */
internal suspend fun pollCloudProbeCatalogStatus(
    nowMillis: () -> Long = System::currentTimeMillis,
    refreshIntervalMillis: Long = CLOUD_PROBE_CATALOG_REFRESH_INTERVAL_MILLIS,
    onStatus: (CloudProbeCatalogStatus) -> Unit,
) {
    require(refreshIntervalMillis > 0L)
    while (true) {
        onStatus(CloudCandidatePort.catalogStatus(nowMillis()))
        delay(refreshIntervalMillis)
    }
}

/** Refreshes Settings aggregates after probe settlement, including failures and cancellation. */
internal suspend fun <T> withUsageSnapshotRefresh(
    snapshotReader: suspend () -> UsageSnapshot?,
    onSnapshot: (UsageSnapshot?) -> Unit,
    operation: suspend () -> T,
): T {
    try {
        return operation()
    } finally {
        withContext(NonCancellable) {
            onSnapshot(runCatching { snapshotReader() }.getOrNull())
        }
    }
}
