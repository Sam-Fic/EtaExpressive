"""判断模型选择器的结构契约：决策类型独立成类，不再借用压缩模型的对话过滤。"""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[4]
KOTLIN = ROOT / "app/src/main/kotlin/io/github/mangi/eta"
RES = ROOT / "app/src/main/res"


class DecisionModelPickerContractTest(unittest.TestCase):
    """锁的用户可感知语义：

    - 「判断模型」走 /v1/systemone 的结构化协议，不按对话能力（supportsChatTurn）筛；
    - 决策模型有独立类型判定（DecisionModels），管理页与选择器共用同一出处；
    - 模型管理页只标类型、不隐藏条目：决策与远端已下架都以标签表达。"""

    def test_decision_picker_does_not_reuse_compression_filter(self):
        ui = (KOTLIN / "ui/DecisionModelSettingsScreen.kt").read_text(encoding="utf-8")
        picker = ui.split("private suspend fun buildDecisionModelPickerState(", 1)[1]
        self.assertNotIn("buildCompressModelPickerState(", picker)
        self.assertIn("includeNonSceneModels = true", picker)
        self.assertIn("it.isDecisionModel", picker)
        # 存量已选模型必须留在列表里，否则面板回填与行摘要会与 Prefs 脱节。
        self.assertIn("keepSelected", picker)

    def test_decision_type_has_single_source(self):
        decision = (KOTLIN / "data/model/DecisionModels.kt").read_text(encoding="utf-8")
        self.assertIn("lingdt-decision", decision)
        self.assertIn("systemone", decision)
        model = (KOTLIN / "data/model/Model.kt").read_text(encoding="utf-8")
        self.assertIn("val isDecisionModel", model)
        self.assertIn("val isRemoteMissing", model)
        self.assertIn("REMOTE_STALE", model)

    def test_provider_models_tab_tags_decision_and_missing(self):
        tab = (KOTLIN / "ui/pages/providers/ProviderModelsTab.kt").read_text(encoding="utf-8")
        self.assertIn(
            "model.isDecisionModel -> context.getString(R.string.provider_tag_decision)", tab
        )
        self.assertIn(
            "if (model.isRemoteMissing) add(context.getString(R.string.provider_tag_remote_missing))",
            tab,
        )
        # 添加弹窗在勾选前就标明类型（远端候选都是新拉取项，不会有下架标签）。
        picker = tab.split("private fun RemoteModelPickDialog(", 1)[1]
        self.assertIn("modelTypeTags(model)", picker)

    def test_strings_complete_in_all_locales(self):
        keys = (
            "provider_tag_decision",
            "provider_tag_remote_missing",
            "provider_models_sync_summary_missing",
            "decision_model_picker_empty",
        )
        for locale in ("values", "values-b+zh+Hans", "values-b+zh+Hant"):
            with self.subTest(locale=locale):
                root = ET.parse(RES / locale / "strings.xml").getroot()
                for key in keys:
                    self.assertIsNotNone(root.find(f"string[@name='{key}']"), f"{locale} 缺 {key}")


if __name__ == "__main__":
    unittest.main()
