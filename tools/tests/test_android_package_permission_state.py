import unittest

from tools.android_package_permission_state import (
    RuntimePermissionStateError,
    runtime_permission_state,
)


PERMISSION = "android.permission.POST_NOTIFICATIONS"


class RuntimePermissionStateTest(unittest.TestCase):
    def test_reads_granted_state_for_user_zero_not_another_user(self):
        dump = (
            "Package [app.serea.android.isolated] (1234):\n"
            "  User 0:\n"
            "    install permissions:\n"
            "      android.permission.INTERNET: granted=true\n"
            "    runtime permissions:\n"
            f"      {PERMISSION}: granted=true, flags=[USER_SET]\n"
            "  User 10:\n"
            "    runtime permissions:\n"
            f"      {PERMISSION}: granted=false, flags=[USER_SET]\n"
        )
        self.assertEqual("granted", runtime_permission_state(dump, PERMISSION))
        self.assertEqual("denied", runtime_permission_state(dump, PERMISSION, user_id=10))

    def test_reads_denied_state(self):
        dump = (
            "  User 0:\n"
            "    runtime permissions:\n"
            f"      {PERMISSION}: granted=false, flags=[USER_SET]\n"
        )
        self.assertEqual("denied", runtime_permission_state(dump, PERMISSION))

    def test_does_not_confuse_install_permissions_with_runtime_state(self):
        dump = (
            "  User 0:\n"
            "    install permissions:\n"
            f"      {PERMISSION}: granted=true\n"
        )
        with self.assertRaises(RuntimePermissionStateError):
            runtime_permission_state(dump, PERMISSION)

    def test_missing_or_duplicate_user_runtime_state_fails_closed(self):
        with self.assertRaises(RuntimePermissionStateError):
            runtime_permission_state("  User 10:\n    runtime permissions:\n", PERMISSION)
        duplicate = (
            "  User 0:\n"
            "    runtime permissions:\n"
            f"      {PERMISSION}: granted=true\n"
            f"      {PERMISSION}: granted=false\n"
        )
        with self.assertRaises(RuntimePermissionStateError):
            runtime_permission_state(duplicate, PERMISSION)

    def test_rejects_invalid_user_or_empty_permission(self):
        with self.assertRaises(ValueError):
            runtime_permission_state("", "")
        with self.assertRaises(ValueError):
            runtime_permission_state("", PERMISSION, user_id=-1)


if __name__ == "__main__":
    unittest.main()
