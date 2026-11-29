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

    def test_runtime_result_uses_exact_test_count_without_platform_specific_code_marker(self):
        from pathlib import Path

        script = (Path(__file__).resolve().parents[1] / "tools/run_android_cloud_core_probe_ci.sh").read_text()
        self.assertIn("OK (1 test)", script)
        self.assertIn("OK (0 tests)", script)
        self.assertIn("FAILURES!!!", script)
        self.assertIn("INSTRUMENTATION_FAILED", script)
        self.assertNotIn("INSTRUMENTATION_CODE: -1", script)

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
