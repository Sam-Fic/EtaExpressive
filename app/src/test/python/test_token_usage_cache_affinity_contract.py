"""Token 用量页的缓存粘滞与异常值契约（文本级，不编译 Kotlin）。

背景：一条真实会话里前三轮 cached=0、后两轮命中 87%，页面上只看到 44%，
既分不清「前缀被改写」还是「网关分片」，也会把「provider 没上报」显示成 0。
这里锁住三件事：

1. 会话粘滞状态（official / rule / none）从诊断聚合到用量页；
2. 「命中量 > 输入量」的异常回执不计入合计，命中率显示占位；
3. 未配置粘滞时的 0% 不再当 0.0% 展示，而是给占位 + 原因。
"""
from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[3]
MAIN = APP / 'src/main/kotlin/io/github/mangi/eta'
RES = APP / 'src/main/res'


def source(path):
    return (MAIN / path).read_text(encoding='utf-8')


def res(path):
    return (RES / path).read_text(encoding='utf-8')


class TokenUsageCacheAffinityContractTest(unittest.TestCase):
    def setUp(self):
        self.ui_state = source('ui/model/AgentChatUiState.kt')
        self.screen = source('ui/screens/chat/ConversationTokenUsageScreen.kt')

    def test_ui_model_carries_affinity_and_anomaly(self):
        self.assertIn('val cacheKeyState: String? = null', self.ui_state)
        self.assertIn('val cacheAnomaly: Boolean = false', self.ui_state)
        self.assertIn('val cacheShardSuspected: Boolean = false', self.ui_state)
        self.assertIn('message.usageDiagnostics?.cacheKeyState?.let { cacheKeyState = it }', self.ui_state)

    def test_inflated_cache_read_is_excluded_from_totals(self):
        # 命中量是输入的子集；超过输入只可能是网关回报错误。
        self.assertIn('if (hit > reportedInput)', self.ui_state)
        self.assertIn('cacheAnomaly = true', self.ui_state)
        self.assertIn('cached += hit', self.ui_state)

    def test_projection_rescans_when_diagnostics_change(self):
        self.assertIn('old.usageDiagnostics == new.usageDiagnostics', self.ui_state)

    def test_screen_shows_affinity_row_and_explains_zero(self):
        for key in (
            'R.string.token_usage_cache_affinity',
            'R.string.token_usage_cache_affinity_official',
            'R.string.token_usage_cache_affinity_rule',
            'R.string.token_usage_cache_affinity_none',
            'R.string.token_usage_cache_anomaly',
            'R.string.token_usage_cache_unattributed',
            'R.string.token_usage_cache_shard_hint',
        ):
            self.assertIn(key, self.screen)
        # 未上报/异常时显示占位，不拿 0 冒充「一次都没命中」。
        self.assertIn('private const val NO_VALUE = "—"', self.screen)
        self.assertIn('if (usage.cachedReported && !usage.cacheAnomaly)', self.screen)
        self.assertIn('reported = usage.cachedReported && !usage.cacheAnomaly && !unattributedZero', self.screen)
        self.assertIn('usage.cacheKeyState == "none"', self.screen)


class TokenUsageLocaleResourceContractTest(unittest.TestCase):
    KEYS = (
        'token_usage_cache_affinity',
        'token_usage_cache_affinity_official',
        'token_usage_cache_affinity_rule',
        'token_usage_cache_affinity_none',
        'token_usage_cache_anomaly',
        'token_usage_cache_unattributed',
        'token_usage_cache_shard_hint',
    )

    def test_all_locales_define_cache_affinity_labels(self):
        for path in ('values/strings.xml', 'values-b+zh+Hans/strings.xml', 'values-b+zh+Hant/strings.xml'):
            text = res(path)
            for key in self.KEYS:
                self.assertIn('name="%s"' % key, text, '%s 缺少 %s' % (path, key))


if __name__ == '__main__':
    unittest.main()
