from __future__ import annotations

import unittest
from io import StringIO
from unittest.mock import patch

from tools.android_pending_alarm import count_pending_alarms, has_pending_alarm, main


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

    def test_android_15_alarm_dump_counts_action_without_exposing_task_data_uri(self) -> None:
        dump = """Current Alarm Manager state:
Pending alarms:
  RTC_WAKEUP #13: Alarm{f174ba2 type 0 app.serea.android.isolated}
    tag=*walarm*:app.serea.android.tasks.ACTION_TASK_DEADLINE
    type=RTC_WAKEUP origWhen=2026-12-16 16:15:02.000 window=+44m59s527ms repeatInterval=0
    operation=PendingIntent{742c033: PendingIntentRecord{86d8ff0 app.serea.android.isolated broadcastIntent}}
Recent Wakeup History:
  none
"""

        self.assertEqual(
            1,
            count_pending_alarms(
                dump,
                "app.serea.android.tasks.ACTION_TASK_DEADLINE",
            ),
        )
        self.assertEqual(
            0,
            count_pending_alarms(
                dump,
                "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                "serea://task-deadline/task-123",
            ),
        )
        output = StringIO()
        with (
            patch(
                "sys.argv",
                [
                    "android_pending_alarm.py",
                    "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                    "--expect-count",
                    "1",
                ],
            ),
            patch("sys.stdin", StringIO(dump)),
            patch("sys.stdout", output),
        ):
            self.assertEqual(0, main())
        self.assertEqual("pending_alarm_count=1 expected=1\n", output.getvalue())


if __name__ == "__main__":
    unittest.main()
