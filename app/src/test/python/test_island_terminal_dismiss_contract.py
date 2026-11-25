import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
NOTIFIER = ROOT / "app/src/main/kotlin/io/github/mangi/eta/agent/live/AgentCompletionNotifier.kt"
RUNTIME = ROOT / "app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeService.kt"
ACTIVITY = ROOT / "app/src/main/kotlin/io/github/mangi/eta/ui/MainActivity.kt"


class IslandTerminalDismissContractTest(unittest.TestCase):
    """终态提醒的结构不变量：岛优先且先于前台早退，抵达会话才撤岛，Service 不再直调岛。

    这三条都是「静默失效」型约束——顺序挪一位或某个调用漏掉，测试断言的只是行为结果，
    而真机上表现为「双响」或「岛挂死」，因此在源码层面钉住调用形态。
    """

    def test_notify_terminal_attempts_island_before_foreground_guard(self):
        body = NOTIFIER.read_text().split("fun notifyTerminal(", 1)[1].split("\n    private fun", 1)[0]
        island = body.index("if (notifyIslandTerminal(context, kind, conversationId, summary)) return")
        foreground = body.index("AppForeground.isForeground")
        self.assertLess(island, foreground, "岛优先必须在横幅的前台早退之前，否则前台完成的 run 永远不上岛")

    def test_island_terminal_reports_post_success_as_boolean(self):
        source = NOTIFIER.read_text()
        head = source.split("fun notifyIslandTerminal(", 1)[1]
        # 返回类型跟在括号外：split 命中即证明签名是 `): Boolean {`（跨行写法也一起锁住）。
        signature, matched, _ = head.partition("): Boolean {")
        self.assertTrue(matched)
        self.assertIn("summary: String", signature)
        # 只有真正首发成功才算「已提醒」，抛错必须回落横幅。
        self.assertIn(".isSuccess", source)
        self.assertIn('if (kind != TerminalKind.COMPLETED) return false', source)

    def test_arrival_at_conversation_is_the_only_dismiss_hook_and_it_lives_in_the_activity(self):
        activity = ACTIVITY.read_text()
        updater = activity.split("private fun updateNotificationTarget(", 1)[1].split("\n    private fun", 1)[0]
        self.assertIn("AgentCompletionNotifier.dismissOnConversationOpened(this, conversationId)", updater)
        dismiss = NOTIFIER.read_text().split("fun dismissOnConversationOpened(", 1)[1].split("\n    private fun", 1)[0]
        self.assertIn("manager.cancel(NOTIFICATION_TAG, notificationId(conversationId))", dismiss)
        self.assertIn("manager.cancel(ISLAND_NOTIFICATION_ID)", dismiss)

    def test_runtime_service_keeps_a_single_terminal_notifier_call(self):
        runtime = RUNTIME.read_text()
        overlay = runtime.split("private fun postTerminalOverlay(", 1)[1].split("\n    private fun", 1)[0]
        self.assertIn("AgentCompletionNotifier.notifyTerminal(", overlay)
        self.assertNotIn("AgentCompletionNotifier.notifyIslandTerminal", overlay)
        # 新 run 清槽的入口仍留在执行服务里（进程内单槽，开跑即复位）。
        self.assertIn(
            "AgentCompletionNotifier.cancelIslandTerminal(context)",
            (ROOT / "app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentExecutionService.kt").read_text(),
        )


if __name__ == "__main__":
    unittest.main()
