"""短信检索与取码写入的文本级契约：不编译 Kotlin，只锁住「能力已下沉到工具」。

背景是一次真实会话（`Eta-整理短信取件码到取码列表`）：为了「最近一周的取件码」，
模型手工把 epoch 毫秒换算成日期（单轮 2.5k 推理 token），逐个猜品牌关键词搜了 9 次，
再发起 7 次单条保存。这组契约锁住对应的四个下沉点，防止以后又被改回「让模型自己算」：

1. `search_messages` 接受 start_time / end_time / keywords，并返回可读时间与零结果 facet；
2. `get_current_context` 同时给 epoch 毫秒，时间窗边界不需要模型心算；
3. `pickup_code` 支持 save_batch，回执按 created / duplicates / invalid 分桶；
4. 导出时敏感回合的 thinking 原文被替换，不再旁路泄漏短信内容。
"""
from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[3]
MAIN = APP / 'src/main/kotlin/io/github/mangi/eta'
RES = APP / 'src/main/res'
PY = APP / 'src/test/python'


def source(path):
    return (MAIN / path).read_text(encoding='utf-8')


def res(path):
    return (RES / path).read_text(encoding='utf-8')


class SearchMessagesTimeWindowContractTest(unittest.TestCase):
    def setUp(self):
        self.catalog = source('agent/model/AgentDeviceToolCatalog.kt')
        self.tools = source('agent/tool/AgentPersonalDataTools.kt')
        self.context = source('agent/tool/DeviceContextTool.kt')

    def test_schema_declares_time_window_and_keyword_list(self):
        self.assertNotIn(
            'searchFunction("search_messages"',
            self.catalog,
            'search_messages 不应退回只有 query/limit 的通用检索签名',
        )
        for token in ('"search_messages"', '"start_time"', '"end_time"', '"keywords"', '"days"'):
            self.assertIn(token, self.catalog)
        self.assertIn('ISO 8601', self.catalog)
        self.assertIn('recent_senders', self.catalog)

    def test_executor_filters_by_time_and_lists_without_keyword(self):
        self.assertIn('private fun searchMessages(args: JSONObject)', self.tools)
        # 时间条件进 SQL，边界由工具算，不由模型算；短信与其他工具共用 resolveTime。
        self.assertIn('resolveTime(args, SMS_TIME)', self.tools)
        self.assertIn('${time.column} >= ${providerEpoch(startMillis, time.unit)}', self.tools)
        self.assertIn('${time.column} < ${providerEpoch(requireNotNull(endMillis), time.unit)}', self.tools)
        # 多关键词一次说完，而不是一次一个词。
        self.assertIn('private fun messageKeywordClause', self.tools)
        self.assertIn('joinToString(" OR "', self.tools)
        self.assertIn('MAX_KEYWORDS = 8', self.tools)
        # 无关键词时不加 where 子句，直接按时间窗列举最近消息。
        self.assertIn('keywords.takeIf { it.isNotEmpty() }', self.tools)

    def test_rows_carry_readable_time_and_type(self):
        self.assertIn('row.put("date_iso"', self.tools)
        self.assertIn('row.put("age"', self.tools)
        self.assertIn('row.put("type_label"', self.tools)
        self.assertIn('OffsetDateTime.ofInstant(Instant.ofEpochMilli', self.tools)
        # 「命中多少 / 返回多少」分开报，模型据此调 limit 而不是重搜。
        self.assertIn('.put("matched", rows.size)', self.tools)
        # 拒绝无时区写法：否则「最近一周」会随手机时区漂一天。
        self.assertIn('需要 ISO 8601 且带时区偏移', self.tools)

    def test_zero_result_returns_sender_facet(self):
        self.assertIn('payload.put("recent_senders"', self.tools)
        self.assertIn('payload.put(', self.tools)
        self.assertIn('不要逐个猜品牌名', self.tools)
        # facet 只回发件方与计数，不回正文。
        self.assertIn('"address"', self.tools)
        self.assertIn('FACET_LIMIT', self.tools)

    def test_current_context_exposes_epoch_ms(self):
        self.assertIn('"epoch_ms"', self.context)


class PersonalDataTimeWindowContractTest(unittest.TestCase):
    """同一套时间窗必须覆盖其余「按时间被问最近」的工具，而不是只修短信。"""

    TOOLS = (
        'search_media',
        'search_recordings',
        'search_files',
        'search_call_history',
        'search_coloros_notes',
        'search_coloros_recordings',
    )

    def setUp(self):
        self.catalog = source('agent/model/AgentDeviceToolCatalog.kt')
        self.tools = source('agent/tool/AgentPersonalDataTools.kt')

    def test_schema_flags_each_recency_tool(self):
        for tool in self.TOOLS:
            pattern = r'searchFunction\("' + tool + r'",.*?timeFilter = true\)'
            self.assertRegex(
                self.catalog, pattern,
                '%s 应声明 timeFilter = true，否则模型没法传 start_time/days' % tool,
            )

    def test_executor_maps_each_tool_to_its_own_time_column_and_unit(self):
        # 通话是毫秒；MediaStore 的 date_modified 是秒；ColorOS 录音是毫秒。
        self.assertIn('val CALL_TIME = SearchTime("date", EpochUnit.MILLIS)', self.tools)
        self.assertIn('SearchTime("date_modified", EpochUnit.SECONDS)', self.tools)
        self.assertIn('SearchTime("update_time", EpochUnit.MILLIS)', self.tools)
        self.assertIn('SearchTime("date_modified", EpochUnit.MILLIS)', self.tools)
        self.assertGreaterEqual(self.tools.count('time = SearchTime('), 3)

    def test_query_helper_applies_filter_and_readable_time(self):
        self.assertIn('time: SearchTime? = null,', self.tools)
        self.assertIn('private fun resolveTime(args: JSONObject, time: SearchTime): ResolvedTime', self.tools)
        self.assertIn('private fun providerEpoch(millis: Long, unit: EpochUnit): Long', self.tools)
        self.assertIn('private fun decorateSearchTime(row: JSONObject, time: SearchTime?)', self.tools)
        self.assertIn('row.put("time_iso"', self.tools)
        self.assertIn('row.put("time_age"', self.tools)

    def test_notes_fallback_translates_days_into_start_time(self):
        # 原始便签路径认 days，历史索引只认绝对时间；回退前必须折算，否则筛选被静默丢弃。
        structured = source('agent/tool/AgentStructuredDeviceTools.kt')
        self.assertIn('withResolvedNoteStart(args)', structured)
        self.assertIn('private fun withResolvedNoteStart(args: JSONObject): JSONObject', structured)
        self.assertIn('minusDays(days.toLong())', structured)

    def test_notes_alias_does_not_promise_days(self):
        # search_notes 会回退到历史索引，那边只认绝对时间；不能声明 days 让它被静默忽略。
        notes = self.catalog.split('Alias of search_coloros_notes', 1)[1].split('"read_note"', 1)[0]
        self.assertIn('"start_time"', notes)
        self.assertIn('"end_time"', notes)
        self.assertNotIn('"days"', notes)


class PickupCodeBatchContractTest(unittest.TestCase):
    def setUp(self):
        self.catalog = source('agent/model/AgentPickupCodeToolCatalog.kt')
        self.tools = source('agent/tool/AgentPickupCodeTools.kt')

    def test_schema_declares_save_batch_with_items(self):
        self.assertIn('"save_batch"', self.catalog)
        self.assertIn('"items"', self.catalog)
        self.assertIn('created / duplicates / invalid', self.catalog)
        self.assertIn('maxItems", 20', self.catalog)

    def test_executor_keeps_idempotency_and_reports_buckets(self):
        self.assertIn('"save_batch" -> saveBatch(args)', self.tools)
        self.assertIn('private fun saveBatch(args: JSONObject)', self.tools)
        self.assertIn('findUnfinishedByCode(code)', self.tools)
        for token in ('"created_count"', '"duplicate_count"', '"invalid_count"', '"duplicates"'):
            self.assertIn(token, self.tools)
        self.assertIn('MAX_BATCH_ITEMS = 20', self.tools)
        # 单条无效不该让整批失败：错误按 index 收集。
        self.assertIn('batchInvalid(index', self.tools)


class SensitiveReasoningExportContractTest(unittest.TestCase):
    def setUp(self):
        self.format = source('data/repository/EtaConversationAnalysisFormat.kt')
        self.repository = source('data/repository/EtaConversationAnalysisRepository.kt')
        self.codec = source('agent/model/AgentConversationCodec.kt')

    def test_schema_carries_withheld_reasoning_ids(self):
        self.assertIn('val withheldReasoningIds: List<String>? = null', self.format)
        self.assertIn('SCHEMA_VERSION = 2', self.format)
        self.assertIn('withheldReasoningIds = withheldReasoningIds.takeIf', self.repository)

    def test_export_replaces_reasoning_in_sensitive_runs(self):
        self.assertIn('private fun withholdSensitiveReasoning', self.repository)
        self.assertIn('private fun sensitiveRunIdsOf', self.repository)
        self.assertIn('SENSITIVE_REASONING_OMITTED_TEXT', self.repository)
        self.assertIn('SENSITIVE_REASONING_OMITTED_TEXT', self.codec)
        self.assertIn('message.type == "thinking" && runIdOf(message.id) in sensitiveRunIds', self.repository)
        # 判定按 run 归并：同一 run 只要有敏感工具调用，thinking 就可能引用过它的结果。
        self.assertIn('runIdOf', self.repository)
        self.assertIn('"-tool-"', self.repository)
        self.assertIn('"-thinking-"', self.repository)

    def test_raw_runtime_io_drops_reasoning_for_sensitive_runs(self):
        self.assertIn('loadRuntimeRuns(database.runtimeRunDao(), runIds, sensitiveRunIds)', self.repository)
        self.assertIn('if (runId in sensitiveRunIds)', self.repository)
        self.assertIn('message.copy(reasoningContent = "", responsesReasoningJson = "")', self.repository)

    def test_history_reasoning_is_cleared_for_sensitive_runs(self):
        # 真实导出里 history[].reasoning_content 同样带着短信原文（本会话 5 条 assistant 行全有）。
        self.assertIn('message.reasoningContent.isNotBlank() && message.turnId in sensitiveRunIds', self.repository)
        self.assertIn('message.copy(reasoningContent = "")', self.repository)


class TraceAndConvergenceContractTest(unittest.TestCase):
    def setUp(self):
        self.formatter = source('agent/model/AgentTraceFormatter.kt')
        self.loop = source('agent/model/AgentLoop.kt')
        self.convergence = source('agent/model/AgentToolCallConvergence.kt')

    def test_pickup_code_has_argument_summary(self):
        self.assertIn('"pickup_code" -> summarizePickupCodeArguments', self.formatter)
        self.assertIn('private fun summarizePickupCodeArguments', self.formatter)
        self.assertIn('pickupSaveTitle', self.formatter)
        self.assertIn('trace_action_pickup_save', self.formatter)

    def test_search_repetition_gets_a_convergence_notice(self):
        self.assertIn('class AgentToolCallConvergence', self.convergence)
        self.assertIn('search_budget:', self.convergence)
        self.assertIn('recent_senders', self.convergence)
        self.assertIn('toolCallConvergence.note(toolCall.name)', self.loop)
        self.assertIn('withLoopNotice', self.loop)


class LocaleResourceContractTest(unittest.TestCase):
    """新增的卡片文案必须在三种语言里都有，否则 en-US 用户会看到中文。"""

    KEYS = (
        'trace_action_pickup_save',
        'trace_action_pickup_save_batch',
        'trace_action_pickup_search',
        'trace_action_pickup_list',
        'trace_action_pickup_history',
        'trace_action_pickup_complete',
        'trace_action_pickup_delete',
    )

    def test_all_locales_define_pickup_trace_labels(self):
        for path in ('values/strings.xml', 'values-b+zh+Hans/strings.xml', 'values-b+zh+Hant/strings.xml'):
            text = res(path)
            for key in self.KEYS:
                self.assertIn('name="%s"' % key, text, '%s 缺少 %s' % (path, key))


if __name__ == '__main__':
    unittest.main()
