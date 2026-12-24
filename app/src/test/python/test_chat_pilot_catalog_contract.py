"""Guard the chat-pilot catalog: 闲聊态只折叠可降级的三族，绝不折叠设备动作能力。

背景：一句「你好」要付 9K 输入 token，其中基础交互组的工具 schema 占近一半。判断模型
判 chatOnly 时可以把「纯对话用不到」的三族 schema 摘掉，但**不能**摘掉设备动作能力——
2026-11-14 的教训是：模型看不到某个能力时会谎称自己没有它。

本契约固定三件事：
1. 折叠范围就是技能读取、派发、朗读/翻译；增删必须改这份断言；
2. 折叠由 chatOnly 与 Pref 共同决定，提示侧（delegationAvailable）必须同步；
3. 回退开关默认开、且进本地键表（否则 Prefs 读不到它会当作 true，等于没有开关）。
"""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
MODEL = ROOT / "app/src/main/kotlin/io/github/mangi/eta/agent/model"
PREFS = ROOT / "app/src/main/kotlin/io/github/mangi/eta/config/Prefs.kt"


class ChatPilotCatalogContract(unittest.TestCase):
    def setUp(self):
        self.catalog = (MODEL / "AgentToolCatalog.kt").read_text()
        self.client = (MODEL / "AgentModelClient.kt").read_text()
        self.prefs = PREFS.read_text()

    def test_folds_only_the_downgradable_families(self):
        self.assertIn("chatPilotCatalog: Boolean = false", self.catalog)
        self.assertIn("if (basicTools && !chatPilotCatalog) AgentSpeechToolCatalog.appendTo(emitted)", self.catalog)
        self.assertIn("if (basicTools && !chatPilotCatalog) AgentTranslateToolCatalog.appendTo(emitted)", self.catalog)
        self.assertIn("if (basicTools && !chatPilotCatalog) {", self.catalog)
        self.assertIn("if (dispatchTools && !chatPilotCatalog) AgentDispatchToolCatalog.appendTo(emitted)", self.catalog)

    def test_never_folds_device_actions(self):
        """ask_user / get_current_context / search_apps / launch_app 必须无条件下发。"""
        self.assertIn("if (basicTools) AgentQuestionToolCatalog.appendTo(emitted)", self.catalog)
        context_app = self.catalog[self.catalog.index("AgentContextAppToolCatalog.appendTo("):]
        context_app = context_app[:context_app.index(")", context_app.index("entryScreenFallback"))]
        self.assertNotIn("chatPilotCatalog", context_app)
        self.assertIn("screenTools = screenTools", context_app)
        self.assertIn("basicTools = basicTools", context_app)

    def test_flag_comes_from_the_same_decision_as_prompt_trimming(self):
        self.assertIn(
            "val chatPilotCatalog = trimChatSections && Prefs.isEnabled(Prefs.Keys.AGENT_CHAT_PILOT_CATALOG)",
            self.client,
        )
        self.assertIn("chatPilotCatalog = chatPilotCatalog,", self.client)
        # 目录折叠了派发族，提示里的委派规则必须同步消失，否则就是「提示承诺、目录没有」。
        self.assertIn("val delegationAvailable = AgentPromptBuilder.delegationToolsAvailable(additionalTools) &&", self.client)

    def test_rollback_switch_defaults_on_and_is_locally_readable(self):
        self.assertIn('const val AGENT_CHAT_PILOT_CATALOG = "agent_chat_pilot_catalog"', self.prefs)
        self.assertIn("AGENT_CHAT_PILOT_CATALOG to true,", self.prefs)
        keys = self.prefs[self.prefs.index("val LOCAL_AGENT_KEYS"):]
        keys = keys[:keys.index(")", keys.index("setOf("))]
        self.assertIn("AGENT_CHAT_PILOT_CATALOG", keys)


if __name__ == "__main__":
    unittest.main()
