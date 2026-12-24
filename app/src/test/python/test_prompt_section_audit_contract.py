"""Guard the prompt section ledger: every system message is named, priced and logged.

一次「你好」要付 9K 输入 token，而云端回执只给总数。这份契约保证三件事：

1. 每条系统消息都必须经 `emit` / `emitMessage` 命名，不允许出现匿名 system 消息；
2. 每条返回路径都必须过 `finish()`，否则尾段不计账、优化就会看错地方；
3. 计价日志只在文件日志开启时收集，关掉时零开销。
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
MODEL = ROOT / "app/src/main/kotlin/io/github/mangi/eta/agent/model"

SECTION_NAMES = [
    "persona", "calendar_fast", "preset_time", "entry_screen", "screen_observation",
    "delegation", "delegation_result", "pure_chat", "core_strategy", "report_strategy",
    "screen_strategy", "compaction_strategy", "terminal", "device", "hosted_web", "web",
    "browser", "memory", "skills", "group_index", "disabled_capabilities",
]


class PromptSectionAuditContract(unittest.TestCase):
    def setUp(self):
        self.audit = (MODEL / "AgentPromptAudit.kt").read_text()
        self.builder = (MODEL / "AgentPromptBuilder.kt").read_text()
        self.client = (MODEL / "AgentModelClient.kt").read_text()

    def test_section_names_are_stable_identifiers(self):
        self.assertIn("internal data class PromptSection(val name: String, val content: String)", self.audit)
        emitted = set(re.findall(r'emit(?:Message)?\(\s*"([a-z_]+)"', self.builder))
        for name in SECTION_NAMES:
            self.assertIn(name, emitted, f"缺少命名段 {name}")

    def test_no_anonymous_system_message_remains(self):
        # 全部系统消息只能走 emit/emitMessage；出现裸 messages.put(systemMessage(...)) 就无法记账。
        self.assertNotIn("messages.put(systemMessage(", self.builder)

    def test_every_return_path_books_the_ledger(self):
        body = self.builder[self.builder.index("fun buildSystemMessages("):]
        body = body[:body.index("private fun interactiveModePromptClause")]
        self.assertIn("fun finish(): JSONArray {", body)
        self.assertIn("return finish()", body)
        # buildSystemMessages 内部唯一允许直接返回 messages 的地方是 finish() 自己。
        self.assertEqual(1, body.count("return messages"))
        finish = body[body.index("fun finish(): JSONArray {"):]
        self.assertLess(finish.index("return messages"), finish.index("if (config.systemPrompt.isNotBlank())"))

    def test_ledger_is_only_allocated_for_callers_that_ask(self):
        self.assertIn("if (onPromptSections == null) null else ArrayList()", self.builder)
        self.assertIn("sections?.let { onPromptSections?.invoke(it) }", self.builder)

    def test_pricing_uses_the_shared_budget_estimator(self):
        self.assertIn('const val TAG = "[prompt-audit]"', self.audit)
        self.assertIn("fun line(sections: List<PromptSection>, toolsJson: String? = null): String", self.audit)
        self.assertIn("AgentContextBudget.countTokens(it.content)", self.audit)
        self.assertIn("AgentContextBudget.countTokens(it)", self.audit)
        # 空段不记账：内容为空的段既不在消息里，也不该出现在日志里。
        self.assertIn("it.name.isNotBlank() && it.content.isNotBlank()", self.audit)

    def test_audit_is_gated_by_the_file_logger(self):
        self.assertIn("val auditSections = if (AppFileLogger.isEnabled()) ArrayList<PromptSection>() else null", self.client)
        self.assertIn("AppFileLogger.info(AgentPromptAudit.line(it, tools.toString()))", self.client)
        self.assertIn('AppFileLogger.info("rebuild " + AgentPromptAudit.line(it, nextTools.toString()))', self.client)

    def test_capability_guidance_lives_in_its_own_message(self):
        """屏幕指引必须独立成段：段落边界就是「哪段属于哪个能力」的唯一凭据。"""
        self.assertIn('if (!pureChat && screenActive) emit(\n            "screen_strategy",', self.builder)
        # 屏幕指引不许再回到常驻核心段里（那会让审计把屏幕开销记到 core 头上）。
        core = self.builder[re.search(r'emit\(\s*"core_strategy"', self.builder).start():]
        core = core[:core.index('"report_strategy"')]
        self.assertNotIn("observe_screen 返回 canvas=virtual", core)
        self.assertNotIn("handoffPromptClause", core)


if __name__ == "__main__":
    unittest.main()
