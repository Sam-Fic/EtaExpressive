package io.github.mangi.eta.agent.tool

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject

/** 工具卡片上一个可跳转的日程入口：[id] 为系统日历事件 `_id`，[title] 为日程名称（可能为空，UI 需给兜底文案）。 */
data class CalendarEventRef(
    val id: Long,
    val title: String = "",
)

/**
 * 日程工具卡片的「打开日历详情」支持：从工具结果提取事件 ID 与标题，并构造/启动系统日历详情页 Intent。
 *
 * 持久化与隐私边界：存于 TYPE_TOOL 消息原本空闲的 `tools_json`（不新增 Room 列），只保留事件 ID 与
 * 截断到 [MAX_TITLE_CHARS] 字的日程标题；不保存时间、地点、描述等其余字段。日程标题与助手最终回复正文里
 * 列出的标题同源（正文本来就会写入会话记录并落库），因此随卡片落库不扩大隐私暴露面；事件 ID 本身与
 * [io.github.mangi.eta.agent.model.AgentConversationCodec] 脱敏白名单放行口径一致。
 */
internal object CalendarEventLinks {
    private val ID_TOOLS = setOf(
        "create_calendar_event",
        "create_calendar_events",
        "update_calendar_event",
    )
    private val WHITESPACE = Regex("\\s+")
    private const val MAX_TITLE_CHARS = 60

    /**
     * 从工具结果 JSON 提取可跳转日程（按 ID 去重、仅保留正整数 ID、保持返回顺序）。
     * 标题优先取批量 `created[].title` 或单条顶层 `title`；批量部分失败（ok=false）时已创建部分同样返回。
     */
    fun extractEvents(toolName: String, resultContent: String?): List<CalendarEventRef> {
        if (toolName !in ID_TOOLS || resultContent.isNullOrBlank()) return emptyList()
        val payload = runCatching { JSONObject(resultContent) }.getOrNull() ?: return emptyList()
        val byId = linkedMapOf<Long, CalendarEventRef>()
        fun add(id: Long?, title: String) {
            if (id == null || id <= 0L) return
            val cleanTitle = sanitizeTitle(title)
            val existing = byId[id]
            if (existing == null || (existing.title.isEmpty() && cleanTitle.isNotEmpty())) {
                byId[id] = CalendarEventRef(id, cleanTitle)
            }
        }
        payload.optJSONArray("created")?.let { array ->
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                add(parsePositiveId(item.opt("event_id")), stringValue(item.opt("title")))
            }
        }
        payload.optJSONArray("event_ids")?.let { array ->
            for (index in 0 until array.length()) {
                add(parsePositiveId(array.opt(index)), "")
            }
        }
        add(parsePositiveId(payload.opt("event_id")), stringValue(payload.opt("title")))
        return byId.values.toList()
    }

    /** 编码为紧凑 JSON 对象数组文本（如 `[{"id":12,"title":"开题答辩"}]`）；空列表统一存 `"[]"`。 */
    fun encodeEvents(events: List<CalendarEventRef>): String {
        if (events.isEmpty()) return "[]"
        val array = JSONArray()
        val seen = mutableSetOf<Long>()
        for (event in events) {
            if (event.id <= 0L || !seen.add(event.id)) continue
            val item = JSONObject().put("id", event.id)
            sanitizeTitle(event.title).takeIf { it.isNotEmpty() }?.let { item.put("title", it) }
            array.put(item)
        }
        return array.toString()
    }

    /** 解析持久化数组；兼容纯 ID 数字/字符串元素（早期 `[12,15]` 格式）与对象元素。 */
    fun decodeEvents(raw: String?): List<CalendarEventRef> {
        if (raw.isNullOrBlank() || raw == "[]") return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val byId = linkedMapOf<Long, CalendarEventRef>()
        for (index in 0 until array.length()) {
            when (val item = array.opt(index)) {
                is JSONObject -> {
                    val id = parsePositiveId(item.opt("id")) ?: continue
                    val title = sanitizeTitle(stringValue(item.opt("title")))
                    val existing = byId[id]
                    if (existing == null || (existing.title.isEmpty() && title.isNotEmpty())) {
                        byId[id] = CalendarEventRef(id, title)
                    }
                }
                else -> {
                    val id = parsePositiveId(item) ?: continue
                    if (!byId.containsKey(id)) byId[id] = CalendarEventRef(id)
                }
            }
        }
        return byId.values.toList()
    }

    /**
     * 日历事件详情 Intent：`ACTION_VIEW` + `content://com.android.calendar/events/<id>`。
     * 依据 CalendarContract 标准契约，事件 URI 追加 `_id` 供系统日历打开对应事件详情。
     */
    fun eventDetailIntent(eventId: Long): Intent = Intent(
        Intent.ACTION_VIEW,
        ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
    )

    /**
     * 打开指定日程详情；部分厂商日历未注册按 ID 的 VIEW 详情时，退回打开日历应用主界面兜底。
     * 返回是否成功拉起任一界面，供 UI 决定是否提示失败。
     */
    fun openEventDetail(context: Context, eventId: Long): Boolean {
        val detail = eventDetailIntent(eventId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(detail); true }.getOrDefault(false)) return true
        val calendarHome = Intent(Intent.ACTION_VIEW, CalendarContract.Events.CONTENT_URI)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(calendarHome); true }.getOrDefault(false)
    }

    private fun stringValue(value: Any?): String = if (value is String) value else ""

    private fun sanitizeTitle(raw: String): String =
        raw.replace(WHITESPACE, " ").trim().take(MAX_TITLE_CHARS)

    private fun parsePositiveId(value: Any?): Long? = when (value) {
        is Number -> value.toLong().takeIf { it > 0L }
        is String -> value.trim().toLongOrNull()?.takeIf { it > 0L }
        else -> null
    }
}
