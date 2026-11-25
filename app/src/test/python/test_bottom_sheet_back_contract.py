"""底部面板返回键的源码契约（不依赖编译）。

背景见 docs/RULES.md §3.3.2：material3 的 `ModalBottomSheet` 在独立对话框窗口里，
内部 `PredictiveBackHandler` 读的是 `LocalNavigationEventDispatcherOwner`；miuix
`NavDisplay` 给每个 entry 显式提供了这个 Local，对话框子组合继承后把处理者注册到
entry 上，系统返回投给顶层对话框窗口时无人处理——表现就是「按返回键关不掉面板」。

因此全仓必须统一经 `ui/adaptive/EtaModalBottomSheet.kt` 这一层打开面板。本测试守住两件事：

1. 任何业务文件都不许直接调用 material3 `ModalBottomSheet(`（绕过外壳就没有返回键修复）；
2. 外壳里必须保留三个关键动作：取回对话框自己的分发器、重绑 CompositionLocal、
   自带 `NavigationBackHandler`，且关闭路径先 `hide()` 再无条件下发 dismiss。

已知盲区（改源码结构时请同步更新本文件）：
- 只做文本级正则匹配，不证明运行时真的收到返回事件（运行时行为见
  `EtaModalBottomSheetBackTest`）；若外壳改用别的 API 名（如换掉 `NavigationBackHandler`），
  需要同步改这里的断言，否则会误报失败。
- 只扫描 `app/src/main/kotlin` 下的 `.kt`；新增模块或改用其它文件后缀会漏检。
- 注释先剥离；但字符串字面量里出现 `ModalBottomSheet(` 仍会被误判（当前无此写法）。
"""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[3]
SRC = ROOT / 'src/main/kotlin'
UI = SRC / 'io/github/mangi/eta/ui'
WRAPPER = UI / 'adaptive/EtaModalBottomSheet.kt'

# 已确认的调用点：任何一个不再走外壳，都说明返回键修复被绕过了。
CALL_SITES = [
    UI / 'adaptive/EtaPickerSheet.kt',
    UI / 'components/AgentChatComposerPickerM3.kt',
    UI / 'components/ContextCompactedSummarySheet.kt',
    UI / 'components/ItemDescriptionDialog.kt',
    UI / 'screens/search/MediaSearchScreen.kt',
    UI / 'screens/assistants/AssistantPickerDialogs.kt',
    SRC / 'io/github/mangi/eta/agent/browser/ported/ui/browser/BrowserDownloadsSheet.kt',
    SRC / 'io/github/mangi/eta/agent/browser/ported/ui/browser/BrowserHistorySheet.kt',
]

# 排除外壳自身：`EtaModalBottomSheet(` 里也含 `ModalBottomSheet(`。
RAW_SHEET = re.compile(r'(?<!Eta)\bModalBottomSheet\s*\(')
WRAPPED_SHEET = re.compile(r'\bEtaModalBottomSheet\s*\(')
M3_IMPORT = re.compile(r'^import\s+androidx\.compose\.material3\.ModalBottomSheet\s*$', re.M)


def _strip_comments(source: str) -> str:
    source = re.sub(r'/\*.*?\*/', '', source, flags=re.S)
    return re.sub(r'//[^\n]*', '', source)


def _read(path: Path) -> str:
    return path.read_text(encoding='utf-8')


class BottomSheetBackContractTest(unittest.TestCase):
    def test_wrapper_exists(self):
        self.assertTrue(WRAPPER.is_file(), '缺少底部面板统一外壳 EtaModalBottomSheet.kt')

    def test_no_raw_modal_bottom_sheet_call_outside_wrapper(self):
        offenders = []
        for path in SRC.rglob('*.kt'):
            if path == WRAPPER:
                continue
            if RAW_SHEET.search(_strip_comments(_read(path))):
                offenders.append(str(path.relative_to(ROOT)))
        self.assertEqual(
            offenders, [],
            '以下文件直接调用了 material3 ModalBottomSheet(，必须改走 EtaModalBottomSheet：'
            + ', '.join(offenders),
        )

    def test_wrapper_keeps_back_dismiss_wiring(self):
        source = _strip_comments(_read(WRAPPER))
        # 防真空通过：文件被整体改写后下面的断言不应靠零命中成立。
        self.assertRegex(source, r'\bModalBottomSheet\s*\(')
        for token in (
            'findViewTreeNavigationEventDispatcherOwner()',
            'LocalNavigationEventDispatcherOwner provides',
            'NavigationBackHandler(',
            'sheetState.hide()',
            'onDismissRequest()',
            'canDismissOnBack',
        ):
            self.assertIn(token, source, f'EtaModalBottomSheet 缺少返回键关键动作：{token}')

    def test_call_sites_use_wrapper(self):
        for path in CALL_SITES:
            self.assertTrue(path.is_file(), f'调用点文件不存在：{path}')
            source = _strip_comments(_read(path))
            self.assertRegex(
                source, WRAPPED_SHEET,
                f'{path.relative_to(ROOT)} 未使用 EtaModalBottomSheet(',
            )
            self.assertIsNone(
                M3_IMPORT.search(source),
                f'{path.relative_to(ROOT)} 仍 import 了 material3 ModalBottomSheet',
            )


if __name__ == '__main__':
    unittest.main()
