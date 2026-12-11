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
        val id = "00000000-0000-0000-0000-000000000098"
        val plan = TaskDeadlineReminderPlan(id, 7, Instant.parse("2026-10-25T09:00:00Z").toEpochMilli())
        try {
            index.replace(previous + plan)
            val storedCiphertext = requireNotNull(preferences.getString("plans", null))
            assertFalse("The persisted alarm index must not contain plaintext task IDs.", storedCiphertext.contains(id))
            assertEquals(previous + plan, index.read())
        } finally {
            index.replace(previous)
        }
    }
}
