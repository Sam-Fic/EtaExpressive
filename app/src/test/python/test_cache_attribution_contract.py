"""缓存归因导出链路的文本级契约：不编译 Kotlin，只锁住字段传递不中途丢失。

一次会话里 `cached=0` 有两种成因：请求前缀被我们改写，或上游缓存丢失。
AgentLoop 已经算出 tools/system/history 三段状态并发事件，但落库与导出此前
只留了 token 五项，事后无法区分。这里锁住「事件 → UI 行 → DB 列 → 导出」
每一环都在，以及导入后再次导出不丢。
"""
from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[3]
MAIN = APP / 'src/main/kotlin/io/github/mangi/eta'
DB = MAIN / 'data/db'
REPO = MAIN / 'data/repository'
UI = MAIN / 'ui'


def source(path):
    return (MAIN / path).read_text(encoding='utf-8')


class CacheAttributionContractTest(unittest.TestCase):
    def setUp(self):
        self.entities = source('data/db/ConversationEntities.kt')
        self.database = source('data/db/EtaDatabase.kt')
        self.format = source('data/repository/EtaConversationAnalysisFormat.kt')
        self.rounds = source('data/repository/EtaConversationAnalysisRounds.kt')
        self.repository = source('data/repository/EtaConversationAnalysisRepository.kt')
        self.store = source('ui/app/AgentConversationStore.kt')
        self.app_state = source('ui/app/AgentAppState.kt')
        self.ui_state = source('ui/model/AgentChatUiState.kt')
        self.codec = source('data/model/UsageDiagnostics.kt')

    def test_diagnostics_codec_covers_four_states_and_cache_writes(self):
        for key in ('prefixState', 'toolsState', 'systemState', 'historyState',
                    'cacheCreationTokens'):
            self.assertIn('val ' + key, self.codec)
        self.assertIn('fun encode(value: UsageDiagnostics?): String', self.codec)
        self.assertIn('fun decode(raw: String?): UsageDiagnostics?', self.codec)
        self.assertIn('runCatching { JSONObject(raw) }', self.codec)

    def test_schema_migration_adds_column_with_idempotent_guard(self):
        self.assertRegex(self.entities,
                         r'usage_diagnostics_json", defaultValue = "\'\'"')
        self.assertIn('internal const val ETA_SCHEMA_VERSION = 46', self.database)
        block = self.database.split('internal val MIGRATION_40_41 =', 1)[1]
        block = block.split('internal val MIGRATION_42_43', 1)[0]
        self.assertIn('Migration(40, 41)', block)
        self.assertIn('tableHasColumn(database, "conversation_messages", "usage_diagnostics_json")', block)
        self.assertIn('ALTER TABLE conversation_messages ADD COLUMN', block)
        self.assertIn('MIGRATION_40_41,', self.database.split('ALL_MIGRATIONS: Array<Migration>', 1)[1])

    def test_ui_row_keeps_diagnostics_and_is_persisted_both_ways(self):
        self.assertIn('val usageDiagnostics: UsageDiagnostics? = null', self.ui_state)
        self.assertIn('message.copy(usage = null, usageDiagnostics = null)', self.ui_state)
        self.assertIn('usageDiagnosticsJson = UsageDiagnosticsJson.encode(usageDiagnostics)', self.store)
        self.assertIn('usageDiagnostics = UsageDiagnosticsJson.decode(usageDiagnosticsJson)', self.store)
        # 真实回执带四段状态；本地估算不写诊断。
        branch = self.app_state.split('is AgentEvent.UsageReceived -> {', 1)[1]
        branch = branch.split('is AgentEvent.UserSupplementReceived', 1)[0]
        self.assertIn('event.requestPrefixState', branch)
        self.assertIn('event.requestToolsState', branch)
        self.assertIn('event.requestSystemState', branch)
        self.assertIn('event.requestHistoryState', branch)
        self.assertIn('event.usage.cacheCreationTokens', branch)
        self.assertIn('usageDiagnostics = diagnostics', self.app_state)
        self.assertIn('diagnostics ?: target.usageDiagnostics', self.app_state)

    def test_export_format_carries_round_level_and_message_level_evidence(self):
        self.assertIn('data class EtaConversationAnalysisCacheDiagnostics', self.format)
        for field in ('prefixState', 'toolsState', 'systemState', 'historyState',
                      'cacheCreationTokens'):
            self.assertIn('val ' + field, self.format)
        self.assertIn('val cache: EtaConversationAnalysisCacheDiagnostics? = null', self.format)
        self.assertIn('val cacheCreationTokens: Long = 0', self.format)
        self.assertIn('cacheCreationTokens = cacheCreationTokens + other.cacheCreationTokens',
                      self.format)
        self.assertIn('message.cache?.let { target.cache = it }', self.rounds)
        self.assertIn('cacheCreationTokens = message.cacheCreationTokens', self.rounds)

    def test_repository_decodes_for_export_and_reencodes_for_import(self):
        self.assertIn('val diagnostics = UsageDiagnosticsJson.decode(usageDiagnosticsJson)',
                      self.repository)
        self.assertIn('cacheCreationTokens = diagnostics?.cacheCreationTokens', self.repository)
        self.assertIn('cache = cache,', self.repository)
        self.assertIn('usageDiagnosticsJson = UsageDiagnosticsJson.encode(diagnostics)',
                      self.repository)


class PrefixDiagnosticsContractTest(unittest.TestCase):
    """缓存归因要能区分「尾部追加」与「中段改写」，并读全各家的命中字段。"""

    def setUp(self):
        self.loop = source('agent/model/AgentLoop.kt')
        self.relation = source('agent/model/AgentRequestPrefixRelation.kt')
        self.chat = source('agent/model/OpenAiChatCompletionsProvider.kt')
        self.responses = source('agent/model/OpenAiResponsesProvider.kt')
        self.responses_builder = source('agent/model/ResponsesRequestBuilder.kt')
        self.format = source('data/repository/EtaConversationAnalysisFormat.kt')
        self.policy = source('agent/model/SessionAffinityPolicy.kt')
        self.event = source('agent/runtime/AgentEvent.kt')
        self.wire = source('agent/runtime/AgentRuntimeWire.kt')
        self.diagnostics = source('data/model/UsageDiagnostics.kt')
        self.app_state = source('ui/app/AgentAppState.kt')

    def test_history_state_uses_prefix_relation_not_tail_digest(self):
        self.assertIn('internal object AgentRequestPrefixRelation', self.relation)
        self.assertIn('fun isPrefix(previous: List<String>, current: List<String>): Boolean', self.relation)
        self.assertIn('AgentRequestPrefixRelation.isPrefix(previous.messages, digests.messages)', self.loop)
        # 指纹必须基于真正发出的消息（已按媒体策略过滤）。
        self.assertIn('requestPrefixDigests(roundTools, filteredMessages)', self.loop)
        # 旧的「总字符 + 头尾摘要」口径会让每轮追加都判成 changed，已移除。
        self.assertNotIn('PREFIX_DIGEST_HEAD', self.loop)
        self.assertNotIn('historyCharsSnapshot', self.loop)

    def test_export_documents_the_append_friendly_semantics(self):
        self.assertIn('尾部追加工具结果', self.format)

    def test_gateways_reporting_top_level_cache_hits_are_parsed(self):
        self.assertIn('prompt_cache_hit_tokens', self.chat)
        self.assertIn('prompt_cache_hit_tokens', self.responses)

    def test_session_affinity_state_is_carried_into_the_trace(self):
        # 请求构建与诊断共用同一套判定，避免「实际写了 key、诊断说没写」。
        self.assertIn('SessionAffinityPolicy.keyFor(config, url, sessionId)', self.chat)
        self.assertIn('SessionAffinityPolicy.keyFor(config, url, sessionId)', self.responses_builder)
        self.assertIn('fun describe(config: AgentModelClient.ModelConfig, sessionId: String): String?', self.policy)
        self.assertIn('val cacheKeyState: String? = null', self.event)
        self.assertIn('cache_key_state', self.wire)
        self.assertIn('cacheKeyState = event.cacheKeyState', self.app_state)
        self.assertIn('val cacheKeyState: String? = null', self.diagnostics)
        self.assertIn('val cacheKeyState: String? = null', self.format)


if __name__ == '__main__':
    unittest.main()
