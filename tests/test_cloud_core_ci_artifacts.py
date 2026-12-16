import unittest

from tools.verify_cloud_core_probe_apks import require_exact_method


class CloudCoreCiArtifactTests(unittest.TestCase):
    def test_dex_method_requires_exact_class_and_name(self):
        dump = """
Class descriptor  : 'Lapp/serea/android/EmbeddedCoreCloudChatIntegrationTest;'
  Direct methods -
    #0              : (in Lapp/serea/android/EmbeddedCoreCloudChatIntegrationTest;)
      name          : 'fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage'
Class descriptor  : 'Lapp/serea/android/OtherTest;'
  Direct methods -
    #0              : (in Lapp/serea/android/OtherTest;)
      name          : 'otherMethod'
"""
        require_exact_method(
            dump,
            "Lapp/serea/android/EmbeddedCoreCloudChatIntegrationTest;",
            "fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage",
        )

    def test_workflow_binds_provenance_to_pr_source_and_actual_build_checkout(self):
        from pathlib import Path

        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/android.yml").read_text()
        cloud_job = workflow.split("  android-cloud-core-loopback:\n", 1)[1].split("\n  android-unit:", 1)[0]
        self.assertIn('--build-sha "$GITHUB_SHA"', cloud_job)
        self.assertIn('--build-tree "$(git rev-parse \'HEAD^{tree}\')"', cloud_job)
        self.assertNotIn('--source-tree "$(git rev-parse \'HEAD^{tree}\')"', cloud_job)

    def test_runtime_result_decision_accepts_only_one_passing_test(self):
        from tools.verify_android_instrumentation_result import accepts_exactly_one_pass

        self.assertTrue(accepts_exactly_one_pass(0, "INSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)\n"))
        self.assertFalse(accepts_exactly_one_pass(0, "OK (0 tests)\n"))
        self.assertFalse(accepts_exactly_one_pass(0, "OK (2 tests)\n"))
        self.assertFalse(accepts_exactly_one_pass(0, "OK (1 test)\nFAILURES!!!\n"))
        self.assertFalse(accepts_exactly_one_pass(1, "OK (1 test)\n"))
        self.assertFalse(accepts_exactly_one_pass(0, "OK (1 test)\nOK (1 test)\n"))

    def test_chat_memory_method_is_exactly_selected_and_kept_test_only(self):
        from pathlib import Path

        root = Path(__file__).resolve().parents[1]
        workflow = (root / ".github/workflows/android.yml").read_text()
        script = (root / "tools/run_android_cloud_core_probe_ci.sh").read_text()
        bridge = (root / "crates/serea-android-bridge/src/lib.rs").read_text()
        ordinary = "\n".join(path.read_text() for path in (root / "android/app/src/main").rglob("*.kt"))
        method = "app.serea.android.EmbeddedCoreChatHistoryIntegrationTest#completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply"
        formal_memory_method = "app.serea.android.SyntheticFormalMemoryRuntimeNativeIntegrationTest#formalMemoryApiConsumesRoomOutboxAndSupportsAuthorizedManagement"
        self.assertIn(method, workflow)
        self.assertIn(method, script)
        self.assertIn(formal_memory_method, workflow)
        self.assertIn(formal_memory_method, script)
        self.assertIn('#[cfg(feature = "chat-memory-synthetic-integration-dev")]', bridge)
        self.assertNotIn("syntheticMemoryQueueCompletedChat", ordinary)
        self.assertIn("SEREA_CLOUD_CORE_METHOD", workflow)

    def test_runtime_script_accepts_kernel_reject_reason_without_loosening_firewall(self):
        from pathlib import Path

        script = (Path(__file__).resolve().parents[1] / "tools/run_android_cloud_core_probe_ci.sh").read_text()
        self.assertIn("-A OUTPUT -j REJECT --reject-with icmp-port-unreachable", script)
        self.assertIn("-A OUTPUT -j REJECT --reject-with icmp6-port-unreachable", script)

    def test_runtime_script_requires_ipv4_and_ipv6_loopback_only_output_rules(self):
        from pathlib import Path

        script = (Path(__file__).resolve().parents[1] / "tools/run_android_cloud_core_probe_ci.sh").read_text()
        self.assertIn("for firewall in iptables ip6tables", script)
        self.assertIn('"$firewall" -I OUTPUT 1 -j REJECT', script)
        self.assertIn('"$firewall" -I OUTPUT 1 -o lo -j ACCEPT', script)
        self.assertIn("SEREA_DISPOSABLE_CI_EMULATOR", script)
        self.assertIn("GITHUB_ACTIONS", script)

    def test_dex_archive_name_discovery_includes_double_digit_dex_files(self):
        from tools.verify_cloud_core_probe_apks import dex_names_from_archive

        self.assertEqual(
            dex_names_from_archive(["classes.dex", "classes2.dex", "classes10.dex", "other.dex", "classes1.dex"]),
            ["classes.dex", "classes10.dex", "classes2.dex"],
        )

    def test_required_methods_may_be_distributed_across_multidex_apk(self):
        from tools.verify_cloud_core_probe_apks import require_methods_across_dexdumps

        methods = (("Lprobe/FirstTest;", "firstMethod"), ("Lprobe/SecondTest;", "secondMethod"))
        first_dex = """Class descriptor  : 'Lprobe/FirstTest;'
  name : 'firstMethod'
"""
        second_dex = """Class descriptor  : 'Lprobe/SecondTest;'
  name : 'secondMethod'
"""
        require_methods_across_dexdumps([first_dex, second_dex], methods)
        with self.assertRaisesRegex(ValueError, "Lprobe/SecondTest;#secondMethod"):
            require_methods_across_dexdumps([first_dex], methods)

    def test_core_and_task_runtime_methods_are_exactly_bound_in_the_dex_verifier(self):
        from tools.verify_cloud_core_probe_apks import METHODS

        method = "app.serea.android.core.EmbeddedCoreAdapterTest#syntheticLifecycle"
        cancellation_method = "app.serea.android.core.EmbeddedCoreNativeRaceTest#cancellationLifecycleRaces"
        task_delivery_method = (
            "app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#"
            "inexactAlarmReachesTheOsReceiverAndPostsSyntheticNotification"
        )
        self.assertIn(method, METHODS)
        self.assertIn(cancellation_method, METHODS)
        self.assertIn(task_delivery_method, METHODS)
        self.assertIn(
            "app.serea.android.tasks.TaskDeadlineReminderOsIntegrationTest#seedSyntheticAlarmForHostReboot",
            METHODS,
        )
        require_exact_method(
            """
Class descriptor  : 'Lapp/serea/android/core/EmbeddedCoreAdapterTest;'
  Direct methods -
    #0              : (in Lapp/serea/android/core/EmbeddedCoreAdapterTest;)
      name          : 'syntheticLifecycle'
""",
            "Lapp/serea/android/core/EmbeddedCoreAdapterTest;",
            "syntheticLifecycle",
        )

    def test_dex_method_rejects_matching_name_in_different_class(self):
        dump = """
Class descriptor  : 'Lapp/serea/android/OtherTest;'
  Direct methods -
    #0              : (in Lapp/serea/android/OtherTest;)
      name          : 'fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage'
"""
        with self.assertRaisesRegex(ValueError, "exact method"):
            require_exact_method(
                dump,
                "Lapp/serea/android/EmbeddedCoreCloudChatIntegrationTest;",
                "fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage",
            )


if __name__ == "__main__":
    unittest.main()
