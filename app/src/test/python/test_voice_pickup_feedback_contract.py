"""屏幕取码结果卡反馈入口契约。

锁定三件事：
1. 三语提示词 key 齐全且占位符一致；
2. 反馈提交使用 pickup_rule 专用预设，普通渐进目录不保证首轮可用；
3. 预填入口的素材/清理/截图等待链路关键点仍在，避免后续重构悄悄退回。
"""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[3]
MAIN = ROOT / "src/main/kotlin/io/github/mangi/eta"
RES = ROOT / "src/main/res"
STRINGS = {
    "en": RES / "values/strings.xml",
    "zh-Hans": RES / "values-b+zh+Hans/strings.xml",
    "zh-Hant": RES / "values-b+zh+Hant/strings.xml",
}
FEEDBACK_KEYS = (
    "voice_pickup_feedback_prompt",
    "voice_pickup_feedback_no_code",
    "voice_pickup_feedback_raw_none",
)


def strings(path: Path) -> dict[str, str]:
    tree = ET.parse(path)
    return {node.attrib["name"]: node.text or "" for node in tree.getroot()}


class VoicePickupFeedbackContractTest(unittest.TestCase):
    def test_three_locales_define_feedback_prompt_with_same_placeholders(self):
        data = {name: strings(path) for name, path in STRINGS.items()}
        for name, values in data.items():
            for key in FEEDBACK_KEYS:
                self.assertIn(key, values, f"{name} missing {key}")
        signatures = {
            name: tuple(sorted(re.findall(r"%(\d+)\$[sd]", values["voice_pickup_feedback_prompt"])))
            for name, values in data.items()
        }
        self.assertEqual(1, len(set(signatures.values())), signatures)
        self.assertEqual(("1", "2"), signatures["en"])

    def test_feedback_submit_uses_pickup_rule_preset(self):
        presets = (MAIN / "agent/voice/AgentVoiceToolPresets.kt").read_text()
        self.assertIn('SCREEN_PICKUP_RULE = "screen_pickup_rule"', presets)
        self.assertIn("SCREEN_PICKUP_RULE to PICKUP_RULE_TOOLS", presets)
        self.assertIn('setOf("pickup_rule") + PICKUP_CODE_TOOLS', presets)

        service = (MAIN / "agent/voice/EtaAssistantOverlayService.kt").read_text()
        self.assertIn("AgentVoiceToolPresets.SCREEN_PICKUP_RULE", service)
        self.assertIn("pendingPickupFeedbackPreset", service)
        self.assertIn("submitPrompt(normalized, toolPreset = toolPreset)", service)

    def test_entry_is_hidden_while_drafting_or_running(self):
        panel = (MAIN / "agent/voice/EtaVoicePanel.kt").read_text()
        self.assertIn("val pickupFeedbackCardId: String? = null", panel)
        self.assertIn("val showPickupFeedback = state.pickupFeedbackCardId != null", panel)
        self.assertIn("!hasDraftContent", panel)
        self.assertIn("!processing", panel)
        self.assertIn("onPickupFeedback = onPickupFeedback", panel)

    def test_prefill_clears_material_and_waits_for_image(self):
        service = (MAIN / "agent/voice/EtaAssistantOverlayService.kt").read_text()
        self.assertIn("private fun requestPickupFeedback()", service)
        self.assertIn("clearPickupFeedback()", service)
        self.assertIn("pickupFeedbackCardId = cardId", service)
        # 三段清理：发送、提交、拆窗。
        self.assertGreaterEqual(service.count("clearPickupFeedback()"), 3)
        composer = (MAIN / "agent/voice/EtaAssistantComposerState.kt").read_text()
        self.assertIn("suspend fun attachImageAwait", composer)
        self.assertIn("releasePersistableUriPermission(uri)", composer)
        # 浮窗不得直接调主应用组合内的反馈入口。
        self.assertNotIn("openPickupRuleAssistant", service)


if __name__ == "__main__":
    unittest.main()