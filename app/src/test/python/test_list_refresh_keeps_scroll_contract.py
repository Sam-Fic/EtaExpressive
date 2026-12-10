"""删除 / 批量操作后列表原位刷新的源码契约（不依赖编译）。

症状：媒体语义搜索结果页长按多选删掉一个文件，确认删除后列表跳回顶部。
根因是刷新走了「先清空数据源再重跑」的路径——所有 keyed item 同帧被摘掉，换成一条
`fillParentMaxSize()` 的 loading 条目，`LazyListState` 的可见索引被夹回 0，等新数据到达
时列表已经在顶部。同一目录的内容其实只差被删掉的那几条，本可以原位保留旧列表、等新列表
到达后整体替换（消失的行由 `animateItem` 淡出补位），既不闪 loading 也不丢滚动位置。

本测试守住三处已修复的调用点：

1. `MediaSearchScreen` 的批量移出索引 / 删除文件 / 移动复制，收尾必须走
   `runSearch(silent = true)`，不许退回裸 `runSearch()`（那条分支会清 `result` 与 `partialHits`）；
2. `LinuxFilesScreen` 列举目录的 `LaunchedEffect` 里不得出现 `entries = null`
   （切目录与顶栏刷新都在调用点自己置空，effect 里再清一次只伤害同目录重列举）；
3. `WorkspaceScreen` 同理。

已知盲区（改源码结构时请同步更新本文件）：
- 只做文本级结构断言，不证明运行时真的没有跳顶（真机手感需手动验证）；
- 函数体靠花括号配对截取，假定这些函数内的字符串字面量不含裸花括号；
- 只覆盖上述三个文件；新增列表页若在删除后清空数据源，本测试不会报出来。
"""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[3]
UI = ROOT / 'src/main/kotlin/io/github/mangi/eta/ui'
MEDIA_SEARCH = UI / 'screens/search/MediaSearchScreen.kt'
LINUX_FILES = UI / 'screens/terminal/LinuxFilesScreen.kt'
WORKSPACE = UI / 'screens/terminal/WorkspaceScreen.kt'

# 三个批量操作：收尾刷新必须原位、不得清场。
MEDIA_BATCH_FUNS = ['runRemoveFromIndex', 'runDeleteFiles', 'runBatchToTarget']


def _strip_comments(source: str) -> str:
    # 逐行剔除，不用 `/\*.*?\*/` 正则配对：WorkspaceScreen 里有 `arrayOf("*/*")`，
    # 字符串里的 `/*` 会把后面几百行整段吞掉，断言就变成在空文本上通过。
    kept = []
    in_block = False
    for line in source.splitlines():
        text = line.strip()
        if in_block:
            if text.endswith('*/'):
                in_block = False
            continue
        if text.startswith('//') or text.startswith('*'):
            continue
        if text.startswith('/*'):
            if not text.endswith('*/'):
                in_block = True
            continue
        kept.append(line)
    return '\n'.join(kept)


def _read(path: Path) -> str:
    return _strip_comments(path.read_text(encoding='utf-8'))


def _block(source: str, opener: str, label: str) -> str:
    """取 `opener` 之后第一个花括号块的完整文本（含首尾括号）。"""
    start = source.find(opener)
    if start < 0:
        raise AssertionError(f'{label}：找不到 {opener}')
    brace = source.index('{', start + len(opener))
    depth = 0
    for index in range(brace, len(source)):
        char = source[index]
        if char == '{':
            depth += 1
        elif char == '}':
            depth -= 1
            if depth == 0:
                return source[brace:index + 1]
    raise AssertionError(f'{label}：花括号不配对')


class ListRefreshKeepsScrollContractTest(unittest.TestCase):
    def test_media_search_run_search_has_silent_mode(self):
        # 原位刷新的入口：runSearch 的 silent 参数（阈值滑杆与批量操作共用）。
        media = _read(MEDIA_SEARCH)
        self.assertIn('silent: Boolean = false', media)
        self.assertIn('val silentRecheck = silent && !searching', media)

    def test_batch_operations_refresh_in_place(self):
        media = _read(MEDIA_SEARCH)
        for name in MEDIA_BATCH_FUNS:
            with self.subTest(fun=name):
                body = _block(media, f'fun {name}(', 'MediaSearchScreen')
                self.assertIn(
                    'runSearch(silent = true)',
                    body,
                    f'{name} 收尾没走原位静默重检，删除 / 移动后列表会跳回顶部',
                )
                self.assertNotIn(
                    'runSearch()',
                    body,
                    f'{name} 仍在调显式检索（该分支清空 result 与 partialHits，会跳顶）',
                )

    def test_explicit_search_still_resets_the_list(self):
        # 换词 / 点搜索记录 / 提交查询是真正的新检索，清场出 loading 是对的，别一并改掉。
        media = _read(MEDIA_SEARCH)
        self.assertGreaterEqual(len(re.findall(r'\brunSearch\(\)', media)), 3)

    def test_linux_files_effect_does_not_wipe_entries(self):
        files = _read(LINUX_FILES)
        effect = _block(files, 'LaunchedEffect(currentPath, linuxDistribution, listRevision)', 'LinuxFilesScreen')
        self.assertNotIn('entries = null', effect, '列举同一目录时清空条目会让删完文件跳回顶部')
        # 但切目录 / 手动刷新仍须在调用点作废，否则加载期会残留上一层目录结构。
        self.assertGreaterEqual(
            files.count('entries = null'),
            2,
            'LinuxFilesScreen 的目录调用点不再置空 entries，切目录会残留上一层结构',
        )

    def test_workspace_effect_does_not_wipe_entries(self):
        workspace = _read(WORKSPACE)
        effect = _block(workspace, 'LaunchedEffect(path, revision, linuxReady, distribution, backend)', 'WorkspaceScreen')
        self.assertNotIn('entries = null', effect, '重新列举同一目录时清空条目会让删完文件跳回顶部')
        self.assertGreaterEqual(
            workspace.count('entries = null'),
            2,
            'WorkspaceScreen 的目录调用点不再置空 entries，切目录会残留上一层结构',
        )


if __name__ == '__main__':
    unittest.main()
