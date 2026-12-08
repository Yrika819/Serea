package app.serea.android

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

/**
 * Android-backed clock for the disabled synthetic Memory runtime lane.
 * BOOT_COUNT distinguishes persisted leases from the previous kernel boot; elapsedRealtime
 * fences them within a boot even when wall time changes.
 */
internal class AndroidMemoryRuntimeClock(context: Context) : MemoryRuntimeClock {
    private val contentResolver = context.applicationContext.contentResolver

    override fun nowMs(): Long = System.currentTimeMillis()

    override fun sample(): MemoryRuntimeClockSample {
        val bootIdentity = try {
            Settings.Global.getString(contentResolver, Settings.Global.BOOT_COUNT)
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return MemoryRuntimeClockSample(
            wallTimeMs = System.currentTimeMillis(),
            bootIdentity = bootIdentity,
            elapsedRealtimeMs = SystemClock.elapsedRealtime(),
        )
    }
}
