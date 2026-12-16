from __future__ import annotations

import unittest
from io import StringIO
from unittest.mock import patch

from tools.android_pending_intent import count_task_pending_intents, main


PACKAGE = "app.serea.android.isolated"
ACTION = "app.serea.android.tasks.ACTION_TASK_DEADLINE"
IDENTITY = "serea://task-deadline/task-123"


class PendingIntentDumpTests(unittest.TestCase):
    def test_dumpsys_activity_intents_proves_exact_isolated_task_pending_intent(self) -> None:
        dump = f"""ACTIVITY MANAGER PENDING INTENTS (dumpsys activity intents)
  * {PACKAGE}: 1 items
    #0: PendingIntentRecord{{4b12 {PACKAGE} broadcastIntent}}
      uid=10209 packageName={PACKAGE} featureId=null type=broadcastIntent flags=0x4000000
      requestCode=0 requestResolvedType=null
      requestIntent=Intent {{ act={ACTION} dat={IDENTITY} flg=0x4 cmp={PACKAGE}/app.serea.android.tasks.TaskDeadlineReminderReceiver }}
"""

        self.assertEqual(1, count_task_pending_intents(dump, PACKAGE, ACTION, IDENTITY))

    def test_action_and_identity_must_belong_to_the_same_pending_intent_record(self) -> None:
        dump = f"""ACTIVITY MANAGER PENDING INTENTS
  * {PACKAGE}: 2 items
    #0: PendingIntentRecord{{a1 {PACKAGE} broadcastIntent}}
      uid=10209 packageName={PACKAGE} type=broadcastIntent
      requestIntent=Intent {{ act={ACTION} dat=serea://task-deadline/other cmp={PACKAGE}/app.serea.android.tasks.TaskDeadlineReminderReceiver }}
    #1: PendingIntentRecord{{a2 {PACKAGE} broadcastIntent}}
      uid=10209 packageName={PACKAGE} type=broadcastIntent
      requestIntent=Intent {{ act=app.serea.android.tasks.ACTION_OTHER dat={IDENTITY} cmp={PACKAGE}/app.serea.android.tasks.TaskDeadlineReminderReceiver }}
"""

        self.assertEqual(0, count_task_pending_intents(dump, PACKAGE, ACTION, IDENTITY))

    def test_matching_pending_intent_from_another_package_is_not_accepted(self) -> None:
        other_package = "app.serea.android.other"
        dump = f"""ACTIVITY MANAGER PENDING INTENTS
  * {other_package}: 1 items
    #0: PendingIntentRecord{{b1 {other_package} broadcastIntent}}
      uid=10210 packageName={other_package} type=broadcastIntent
      requestIntent=Intent {{ act={ACTION} dat={IDENTITY} cmp={other_package}/app.serea.android.tasks.TaskDeadlineReminderReceiver }}
"""

        self.assertEqual(0, count_task_pending_intents(dump, PACKAGE, ACTION, IDENTITY))

    def test_cancelled_task_pending_intent_is_not_counted_as_restored(self) -> None:
        dump = f"""ACTIVITY MANAGER PENDING INTENTS
  * {PACKAGE}: 1 items
    #0: PendingIntentRecord{{c1 {PACKAGE} broadcastIntent}}
      uid=10209 packageName={PACKAGE} type=broadcastIntent
      requestIntent=Intent {{ act={ACTION} dat={IDENTITY} cmp={PACKAGE}/app.serea.android.tasks.TaskDeadlineReminderReceiver }}
      sent=false canceled=true cancelReason=cancelled
"""

        self.assertEqual(0, count_task_pending_intents(dump, PACKAGE, ACTION, IDENTITY))

    def test_task_identity_must_match_the_complete_data_uri(self) -> None:
        dump = f"""ACTIVITY MANAGER PENDING INTENTS
  * {PACKAGE}: 1 items
    #0: PendingIntentRecord{{d1 {PACKAGE} broadcastIntent}}
      uid=10209 packageName={PACKAGE} type=broadcastIntent
      requestIntent=Intent {{ act={ACTION} dat=serea://task-deadline/task-1234 cmp={PACKAGE}/app.serea.android.tasks.TaskDeadlineReminderReceiver }}
"""

        self.assertEqual(0, count_task_pending_intents(dump, PACKAGE, ACTION, IDENTITY))

    def test_multiple_request_intent_lines_fail_closed(self) -> None:
        dump = f"""ACTIVITY MANAGER PENDING INTENTS
  * {PACKAGE}: 1 items
    #0: PendingIntentRecord{{d2 {PACKAGE} broadcastIntent}}
      uid=10209 packageName={PACKAGE} type=broadcastIntent
      requestIntent=Intent {{ act={ACTION} dat={IDENTITY} cmp={PACKAGE}/app.serea.android.tasks.TaskDeadlineReminderReceiver }}
      requestIntent=Intent {{ act={ACTION} dat=serea://task-deadline/other cmp={PACKAGE}/app.serea.android.tasks.TaskDeadlineReminderReceiver }}
"""

        self.assertEqual(0, count_task_pending_intents(dump, PACKAGE, ACTION, IDENTITY))

    def test_cli_requires_one_matching_active_task_pending_intent(self) -> None:
        dump = f"""ACTIVITY MANAGER PENDING INTENTS
  * {PACKAGE}: 1 items
    #0: PendingIntentRecord{{e1 {PACKAGE} broadcastIntent}}
      uid=10209 packageName={PACKAGE} featureId=null type=broadcastIntent flags=0x4000000
      requestCode=0 requestResolvedType=null
      requestIntent=Intent {{ act={ACTION} dat={IDENTITY} flg=0x4 cmp={PACKAGE}/app.serea.android.tasks.TaskDeadlineReminderReceiver }}
"""
        output = StringIO()
        with (
            patch(
                "sys.argv",
                [
                    "android_pending_intent.py",
                    PACKAGE,
                    ACTION,
                    "--identity",
                    IDENTITY,
                    "--expect-count",
                    "1",
                ],
            ),
            patch("sys.stdin", StringIO(dump)),
            patch("sys.stdout", output),
        ):
            self.assertEqual(0, main())
        self.assertEqual("pending_intent_count=1 expected=1\n", output.getvalue())


if __name__ == "__main__":
    unittest.main()
