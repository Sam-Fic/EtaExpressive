from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[3]
MAIN = APP / "src/main/kotlin/io/github/mangi/eta"


def source(path):
    return (MAIN / path).read_text(encoding="utf-8")


class RootRetryContractTest(unittest.TestCase):
    def setUp(self):
        self.root_access = source("agent/device/RootAccess.kt")
        self.runtime = source("agent/runtime/AgentRuntimeRunExecutor.kt")
        self.service = source("agent/runtime/AgentRuntimeService.kt")
        self.local_tools = source("agent/tool/AgentLocalTools.kt")

    def test_runtime_retries_before_capability_catalog_is_captured(self):
        retry = self.runtime.index("RootAccess.awaitOrRetryIfPreviouslyGranted(appContext)")
        capability = self.runtime.index("AgentToolCapabilities.capture(appContext)")
        self.assertLess(retry, capability)
        self.assertIn("if (allowTerminal || allowDevice)", self.runtime[:retry])

    def test_service_fallback_keeps_strict_current_grant_on_main_thread(self):
        self.assertIn("val allowBoundFallback = RootAccess.isGranted", self.service)
        self.assertNotIn("RootAccess.awaitOrRetryIfPreviouslyGranted", self.service)

    def test_tool_root_gates_retry_before_rejecting(self):
        retry = "RootAccess.awaitOrRetryIfPreviouslyGranted(context)"
        self.assertGreaterEqual(self.local_tools.count(retry), 5)
        requirement_gate = self.local_tools.index('errorResult("ROOT_REQUIRED", "此操作需要 Root 授权，本次未执行")')
        self.assertLess(self.local_tools.index(retry), requirement_gate)
        virtual_gate = self.local_tools.index('errorResult("ROOT_REQUIRED", "后台副屏需要 Root")')
        self.assertLess(self.local_tools.rindex(retry, 0, virtual_gate), virtual_gate)
        recipe_gate = self.local_tools.index('errorResult("ROOT_REQUIRED", "该配方需要 Root 权限；未授权前不要重复调用本工具")')
        self.assertLess(self.local_tools.rindex(retry, 0, recipe_gate), recipe_gate)

    def test_runtime_handles_probe_still_running_after_bounded_wait(self):
        self.assertIn("val rootProbeSettled = RootAccess.awaitOrRetryIfPreviouslyGranted(appContext)", self.runtime)
        self.assertIn("if (!rootProbeSettled && !RootAccess.isGranted)", self.runtime)
        self.assertIn('action=continue_without_root', self.runtime)
        self.assertIn("): Boolean", self.root_access)

    def test_retry_wait_is_bounded_and_preserves_strict_grant_semantics(self):
        self.assertIn("private const val RETRY_COOLDOWN_MS = 5_000L", self.root_access)
        self.assertIn("withTimeoutOrNull(maxWaitMs.coerceAtLeast(200L))", self.root_access)
        self.assertIn("activeJob.join()", self.root_access)
        self.assertIn("val isGranted: Boolean get() = status == RootAccessStatus.GRANTED", self.root_access)


if __name__ == "__main__":
    unittest.main()
