"""Static wiring guards for the scheduled tasks page; these do not compile Kotlin."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[3]
KOTLIN = ROOT / "src/main/kotlin/io/github/mangi/eta"
RES = ROOT / "src/main/res"

SCREEN = KOTLIN / "ui/screens/scheduled/ScheduledTasksScreen.kt"


def read(path):
    return path.read_text(encoding="utf-8")


class ScheduledTasksPageContractTest(unittest.TestCase):
    """执法 RULES §2.19：页面 FAB 一律 EtaExtendedFab 并带描述文字。

    本页曾裸用官方 FloatingActionButton（孤零零一个加号），按 §2.19 整改后由本测试兜底。
    """

    def test_fab_is_the_shared_extended_fab_with_label(self):
        source = read(SCREEN)
        # 统一组件 + 描述文字 + 滚动状态机（与 MCP / 助手 / 远程设备页同款）。
        for needle in (
            "EtaExtendedFab(",
            "expanded = fabExpanded",
            "rememberFabExpandedState(listState)",
            "listState = listState",
        ):
            self.assertIn(needle, source)
        self.assertIn(
            "text = stringResource(R.string.scheduled_tasks_add)",
            source,
            "FAB 必须带 stringResource 描述文字，不得只给图标",
        )
        # 禁止裸用官方图标 FAB（§2.19 红线）。
        self.assertNotIn("FloatingActionButton(", source)

    def test_strings_exist_in_every_locale(self):
        keys = {
            "settings_scheduled_tasks_title",
            "scheduled_tasks_add",
        }
        for locale in ("values", "values-b+zh+Hans", "values-b+zh+Hant"):
            root = ET.parse(RES / locale / "strings.xml").getroot()
            names = [element.attrib["name"] for element in root.findall("string")]
            for key in keys:
                self.assertEqual(1, names.count(key), f"{locale}: {key}")


if __name__ == "__main__":
    unittest.main()
