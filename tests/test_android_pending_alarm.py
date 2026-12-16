from __future__ import annotations

import unittest

from tools.android_pending_alarm import count_pending_alarms, has_pending_alarm


class PendingAlarmIdentityTests(unittest.TestCase):
    def test_pending_alarm_can_be_bound_to_the_task_data_uri(self) -> None:
        dump = """Pending alarms:
    Alarm{c100 task deadline}
      intent=Intent { act=app.serea.android.tasks.ACTION_TASK_DEADLINE dat=serea://task-deadline/task-123 }
Recent Wakeup History:
    Alarm{unrelated}
"""
        self.assertTrue(
            has_pending_alarm(
                dump,
                "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                "serea://task-deadline/task-123",
            )
        )

    def test_pending_alarm_identity_cannot_be_satisfied_by_recent_history(self) -> None:
        dump = """Pending alarms:
    Alarm{c100 task deadline}
      intent=Intent { act=app.serea.android.tasks.ACTION_TASK_DEADLINE dat=serea://task-deadline/other }
Recent Wakeup History:
    Alarm{c100 task deadline}
      intent=Intent { act=app.serea.android.tasks.ACTION_TASK_DEADLINE dat=serea://task-deadline/task-123 }
"""
        self.assertFalse(
            has_pending_alarm(
                dump,
                "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                "serea://task-deadline/task-123",
            )
        )

    def test_pending_alarm_count_rejects_duplicate_same_task_alarms(self) -> None:
        dump = """Pending alarms:
    Alarm{c100 first task alarm}
      intent=Intent { act=app.serea.android.tasks.ACTION_TASK_DEADLINE dat=serea://task-deadline/task-123 }
    Alarm{c101 duplicate task alarm}
      intent=Intent { act=app.serea.android.tasks.ACTION_TASK_DEADLINE dat=serea://task-deadline/task-123 }
Recent Wakeup History:
    none
"""
        self.assertEqual(
            2,
            count_pending_alarms(
                dump,
                "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                "serea://task-deadline/task-123",
            ),
        )

    def test_pending_alarm_action_only_keeps_existing_boolean_contract(self) -> None:
        dump = """Pending alarms:
    Alarm{c100 task deadline}
      intent=Intent { act=app.serea.android.tasks.ACTION_TASK_DEADLINE dat=serea://task-deadline/task-123 }
Recent Wakeup History:
    none
"""
        self.assertTrue(
            has_pending_alarm(dump, "app.serea.android.tasks.ACTION_TASK_DEADLINE")
        )


if __name__ == "__main__":
    unittest.main()
