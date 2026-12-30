package app.serea.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SyntheticMemoryOutboxJobServiceTest {
    @Test fun staleScheduleTokenCannotFinishOrRemoveItsReplacement() {
        data class Run(val scheduleToken: String)

        val runs = ActiveJobRunRegistry<Run>()
        val staleRun = Run("stale-schedule")
        val currentRun = Run("current-schedule")
        assertSame(null, runs.replace(41, staleRun))
        assertSame(staleRun, runs.replace(41, currentRun))
        var staleFinishCalls = 0

        assertFalse(
            runs.finishIfOwner(41, staleRun, mayFinish = { true }) {
                staleFinishCalls++
            },
        )
        assertSame(null, runs.removeIfOwner(41) { it.scheduleToken == staleRun.scheduleToken })
        assertEquals(0, staleFinishCalls)
        assertTrue(runs.finishIfOwner(41, currentRun, mayFinish = { true }) { })
        assertTrue(runs.isEmpty())
    }

    @Test fun matchingScheduleTokenCanRemoveOnlyItsRun() {
        data class Run(val scheduleToken: String)

        val runs = ActiveJobRunRegistry<Run>()
        val run = Run("current-schedule")
        runs.replace(42, run)

        assertSame(run, runs.removeIfOwner(42) { it.scheduleToken == "current-schedule" })
        assertTrue(runs.isEmpty())
    }

    @Test fun refusedFinishKeepsCurrentOwnerForItsNextCompletion() {
        val runs = ActiveJobRunRegistry<Any>()
        val currentRun = Any()
        runs.replace(42, currentRun)
        var finishCalls = 0

        assertFalse(
            runs.finishIfOwner(42, currentRun, mayFinish = { false }) {
                finishCalls++
            },
        )
        assertEquals(0, finishCalls)
        assertTrue(runs.finishIfOwner(42, currentRun, mayFinish = { true }) { finishCalls++ })
        assertEquals(1, finishCalls)
        assertTrue(runs.isEmpty())
    }
}
