package app.serea.android.tasks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskDeadlineReminderPersistenceTest {
    @Test fun reminderIndexIsEncryptedAndRoundTripsWithoutTaskText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("task_deadline_reminder_index", android.content.Context.MODE_PRIVATE)
        val index = AndroidTaskDeadlineReminderIndex(context, KeystoreTaskCipher())
        val previous = index.read()
        val firstId = "00000000-0000-0000-0000-000000000098"
        val secondId = "00000000-0000-0000-0000-000000000097"
        val plans = listOf(
            TaskDeadlineReminderPlan(firstId, 7, Instant.parse("2026-10-25T09:00:00Z").toEpochMilli()),
            TaskDeadlineReminderPlan(secondId, 3, Instant.parse("2026-10-26T16:30:00Z").toEpochMilli()),
        )
        val expected = previous + plans
        try {
            index.replace(expected)
            val storedCiphertext = requireNotNull(preferences.getString("plans", null))
            assertFalse("The persisted alarm index must not contain plaintext task IDs.", storedCiphertext.contains(firstId))
            assertFalse("The persisted alarm index must not contain plaintext task IDs.", storedCiphertext.contains(secondId))
            assertEquals(expected, index.read())
        } finally {
            index.replace(previous)
        }
    }
}
