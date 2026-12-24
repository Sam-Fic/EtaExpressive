"""「Agent 能力 / 纯对话」双模式的静态契约。

守住四件事，任何一条掉链子都会让「纯对话」变成假象：

1. 会话级状态只走一条路：`AgentChatUiState.pureChat` → `RunRequest.pureChat` → Runtime
   与提示词，不在中途另存一份全局偏好；
2. Runtime 侧必须真的把工具目录清零（`presetToolNames = emptySet()` 不是可选项）；
3. 系统提示在人格之后立刻收口，不能再宣传任何域能力；
4. Chat Completions 空目录时不许写 `tools` / `tool_choice`（不少兼容网关直接 400）。
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
SRC = ROOT / "app/src/main/kotlin/io/github/mangi/eta"
RES = ROOT / "app/src/main/res"


def read(path):
    return (SRC / path).read_text(encoding="utf-8")


class ChatModeContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.wire = read("agent/runtime/AgentRuntimeWire.kt")
        cls.executor = read("agent/runtime/AgentRuntimeRunExecutor.kt")
        cls.client = read("agent/model/AgentModelClient.kt")
        cls.prompt = read("agent/model/AgentPromptBuilder.kt")
        cls.provider = read("agent/model/OpenAiChatCompletionsProvider.kt")
        cls.overhead = read("agent/model/AgentRequestOverhead.kt")
        cls.menu = read("ui/app/TopBarOverflowMenu.kt")
        cls.state = read("ui/model/AgentChatUiState.kt")
        cls.app_state = read("ui/app/AgentAppState.kt")
        cls.composer = read("ui/components/AgentChatComposerM3.kt")
        cls.entities = read("data/db/ConversationEntities.kt")
        cls.dao = read("data/db/ConversationDao.kt")
        cls.database = read("data/db/EtaDatabase.kt")
        cls.store = read("ui/app/AgentConversationStore.kt")

    def test_pure_chat_survives_the_runtime_bundle(self):
        self.assertIn('private const val KEY_PURE_CHAT = "pure_chat"', self.wire)
        self.assertIn("val pureChat: Boolean = false", self.wire)
        self.assertIn("putBoolean(KEY_PURE_CHAT, request.pureChat)", self.wire)
        self.assertIn("pureChat = bundle.getBoolean(KEY_PURE_CHAT, false)", self.wire)

    def test_runtime_reuses_the_zero_tool_preset_path(self):
        self.assertIn("val pureChatRun = request.pureChat", self.executor)
        # 纯对话必须压过语音预设与日程预热：一条工具都不给。
        self.assertIn("pureChatRun -> emptySet()", self.executor)
        self.assertIn("if (pureChatRun) null else AgentVoiceToolPresets.resolve(", self.executor)
        self.assertIn("pureChat = pureChatRun", self.executor)

    def test_model_client_drops_every_tool_source(self):
        self.assertIn("pureChat: Boolean = false", self.client)
        self.assertIn("val tools = if (pureChat) JSONArray() else initialTools", self.client)
        self.assertIn("pureChatMode = pureChat", self.client)
        # 每轮重建同样带着模式，否则第二轮会退回完整目录。
        self.assertIn("pureChatMode = pureChat,", self.client)

    def test_prompt_closes_right_after_the_persona(self):
        persona = self.prompt.index('emit("persona"')
        pure = self.prompt.index('emit(\n                "pure_chat"')
        calendar = self.prompt.index("if (calendarFastTask)")
        self.assertLess(persona, pure)
        self.assertLess(pure, calendar)
        body = self.prompt[self.prompt.index("fun buildSystemMessages("):]
        branch = body[body.index("if (pureChatMode) {"):body.index("if (calendarFastTask)")]
        self.assertIn("return finish()", branch)
        # 纯对话段之后不许再出现任何域规则：报告格式段在它前面就必须收口说明白。
        self.assertNotIn("report_strategy", branch)
        self.assertIn("pureChatMode: Boolean = false", self.prompt)

    def test_chat_completions_never_sends_an_empty_tool_array(self):
        body = self.provider[self.provider.index("internal fun buildRequestJson("):]
        self.assertIn("if (tools.length() > 0) {", body)
        self.assertIn('request.put("tools", tools)', body)
        # 无条件写在链式调用上的写法（曾经每轮都发 "tools": []）必须消失。
        self.assertNotRegex(body, r'\n\s*\.put\("tools", tools\)')

    def test_overhead_estimate_matches_the_real_request(self):
        self.assertIn("pureChat: Boolean = false", self.overhead)
        self.assertIn("val tools = if (pureChat) JSONArray() else AgentToolCatalog.build(", self.overhead)
        self.assertIn("pureChatMode = pureChat", self.overhead)

    def test_menu_row_toggles_the_conversation_state(self):
        self.assertIn("val showAgentCapability = !isRemoteTarget && !isDispatchConsole", self.menu)
        self.assertIn("val sectionSecondCount = if (showAgentCapability) 2 else 1", self.menu)
        self.assertIn('modifier = Modifier.testTag("top-bar-agent-capability-row")', self.menu)
        self.assertIn('Modifier.testTag("top-bar-agent-capability-switch")', self.menu)
        # 回调语义是「新的纯对话状态」：整行传翻转值，开关把 checked 反回来再翻转，
        # 两处漏一处就会出现「点了没反应」或「开一次反一次」。
        self.assertIn("onClick = { onTogglePureChat(!pureChat) }", self.menu)
        self.assertIn("onTogglePureChat(!agentEnabled)", self.menu)
        self.assertIn("checked = !pureChat", self.menu)
        self.assertIn("Icons.Rounded.SmartToy", self.menu)
        # 菜单不许自己读写偏好：模式是会话状态，必须由壳层传入。
        self.assertNotIn("PureChatPreference", self.menu)
        self.assertNotIn("Prefs.putBoolean", self.menu)

    def test_state_and_persistence_are_session_scoped(self):
        self.assertIn("val pureChat: Boolean = false", self.state)
        self.assertIn("fun setCurrentConversationPureChat(enabled: Boolean)", self.app_state)
        self.assertIn("pureChat = state.pureChat", self.app_state)
        self.assertIn('@ColumnInfo(name = "pure_chat", defaultValue = "0")', self.entities)
        self.assertIn('@ColumnInfo(name = "pure_chat") val pureChat: Boolean = false', self.entities)
        self.assertEqual(3, self.dao.count("pure_chat"))
        self.assertIn("internal val MIGRATION_45_46 = Migration(45, 46)", self.database)
        self.assertIn('"ALTER TABLE conversations ADD COLUMN pure_chat INTEGER NOT NULL DEFAULT 0"', self.database)
        self.assertIn("MIGRATION_45_46,", self.database)
        # 保存 / 读回两头都要带上，否则开关会在切会话后静默回退。
        self.assertIn("pureChat = state.pureChat", self.store)
        self.assertIn("pureChat = conversation.pureChat", self.store)

    def test_composer_hint_switches_with_the_mode(self):
        self.assertIn("pureChat = pureChat", self.composer)
        self.assertIn("R.string.chat_input_hint_pure_named", self.composer)
        for path in ("values/strings.xml", "values-b+zh+Hans/strings.xml", "values-b+zh+Hant/strings.xml"):
            text = (RES / path).read_text(encoding="utf-8")
            for name in ("action_agent_capability", "chat_input_hint_pure", "chat_input_hint_pure_named"):
                with self.subTest(res=path, string=name):
                    self.assertRegex(text, r'<string name="' + name + r'">')


if __name__ == "__main__":
    unittest.main()
