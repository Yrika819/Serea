package app.serea.android.tasks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test fun corruptReminderIndexIsRebuiltFromProvidedTasks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences(
            "task_deadline_reminder_index", android.content.Context.MODE_PRIVATE,
        )
        val previousCiphertext = preferences.getString("plans", null)
        val index = AndroidTaskDeadlineReminderIndex(context, KeystoreTaskCipher())
        val now = Instant.parse("2026-10-20T00:00:00Z")
        val task = Task(
            "00000000-0000-0000-0000-000000000096", "Synthetic reminder", "",
            TaskStatus.TODO, TaskPriority.NORMAL, now, now,
            LocalDate.parse("2026-10-25"), LocalTime.of(18, 0), "Asia/Tokyo",
        )
        val expected = TaskDeadlineReminderPlanner.plan(task, now)!!
        val scheduled = mutableListOf<TaskDeadlineReminderPlan>()
        val backend = object : TaskDeadlineReminderBackend {
            override fun schedule(plan: TaskDeadlineReminderPlan) { scheduled += plan }
            override fun cancel(taskId: String) = Unit
            override fun dismissNotification(taskId: String) = Unit
        }

        try {
            assertTrue(preferences.edit().putString("plans", "invalid-ciphertext").commit())
            TaskDeadlineReminderCoordinator(index, backend).reconcile(listOf(task), now)

            assertEquals(listOf(expected), scheduled)
            assertEquals(setOf(expected), index.read())
            assertFalse(requireNotNull(preferences.getString("plans", null)).contains(task.id))
        } finally {
            val editor = preferences.edit()
            if (previousCiphertext == null) editor.remove("plans") else editor.putString("plans", previousCiphertext)
            assertTrue(editor.commit())
        }
    }
}
