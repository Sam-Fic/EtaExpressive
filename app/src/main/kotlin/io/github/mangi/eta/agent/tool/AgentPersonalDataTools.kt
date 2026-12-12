package io.github.mangi.eta.agent.tool

import android.content.Context
import android.provider.CalendarContract
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.CalendarPermissions
import io.github.mangi.eta.agent.media.MAX_AGENT_IMAGE_BYTES
import io.github.mangi.eta.agent.model.AgentModelClient
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 个人数据读取只绑定已验证的系统或厂商 Provider，绝不向模型开放 URI、表名或 SQL。
 * Root 用于调用受签名权限保护的 Provider；查询条件始终由固定列和受控关键词组成。
 */
internal class AgentPersonalDataTools(
    private val context: Context,
    private val root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean = { true },
) {
    fun execute(name: String, args: JSONObject): AgentModelClient.ToolResult? =
        when (name) {
            "search_media" -> searchMedia(args)
            "search_audio" -> searchAudio(args, recordingsOnly = false)
            "search_recordings" -> searchAudio(args, recordingsOnly = true)
            "search_files" -> searchFiles(args)
            "search_calendar_events" -> searchCalendarEvents(args)
            "search_contacts" -> searchContacts(args)
            "search_call_history" -> searchCallHistory(args)
            "search_messages" -> searchMessages(args)
            "search_downloads" -> searchDownloads(args)
            "search_coloros_notes" -> searchColorOsNotes(args)
            "search_notes" -> searchColorOsNotes(args)
            "search_coloros_recordings" -> searchColorOsRecordings(args)
            "search_recording_summaries" -> searchRecordingSummaries(args)
            "search_qq_chat_images" -> searchQqChatImages(args)
            "search_wechat_chat_images" -> searchWechatChatImages(args)
            else -> null
        }

    private fun searchMedia(args: JSONObject): AgentModelClient.ToolResult = query(
        tool = "search_media",
        uri = "content://media/external/file",
        projection = listOf("_id", "_display_name", "mime_type", "relative_path", "datetaken", "date_modified", "_size"),
        sort = "date_modified DESC",
        searchableColumns = listOf("_display_name", "relative_path"),
        fixedWhere = "media_type=1",
        args = args,
        // 业务时间沿用 MediaStore 的 date_modified（秒）；datetaken 留在行里供模型判断拍摄时间。
        time = SearchTime("date_modified", EpochUnit.SECONDS),
    ) { row ->
        row.put("uri", "content://media/external/file/${row.optString("_id")}")
    }

    private fun searchAudio(args: JSONObject, recordingsOnly: Boolean): AgentModelClient.ToolResult = query(
        tool = if (recordingsOnly) "search_recordings" else "search_audio",
        uri = "content://media/external/audio/media",
        projection = listOf("_id", "title", "_display_name", "artist", "album", "relative_path", "duration", "date_modified", "_size"),
        sort = "date_modified DESC",
        searchableColumns = listOf("title", "_display_name", "artist", "relative_path"),
        fixedWhere = if (recordingsOnly) "relative_path LIKE '%Record%'" else null,
        args = args,
        // 媒体库的 date_modified 是秒；只给「录音」开时间窗，音乐按时间找不是常见任务。
        time = if (recordingsOnly) SearchTime("date_modified", EpochUnit.SECONDS) else null,
    ) { row ->
        row.put("uri", "content://media/external/audio/media/${row.optString("_id")}")
    }

    private fun searchFiles(args: JSONObject): AgentModelClient.ToolResult = query(
        tool = "search_files",
        uri = "content://media/external/file",
        projection = listOf("_id", "_display_name", "mime_type", "relative_path", "date_modified", "_size"),
        sort = "date_modified DESC",
        searchableColumns = listOf("_display_name", "relative_path"),
        fixedWhere = "media_type=0",
        args = args,
        time = SearchTime("date_modified", EpochUnit.SECONDS),
    ) { row ->
        row.put("uri", "content://media/external/file/${row.optString("_id")}")
    }

    private fun searchCalendarEvents(args: JSONObject): AgentModelClient.ToolResult {
        val result = if (!rootAvailable()) {
            searchCalendarEventsWithoutRoot(args)
        } else {
            query(
                tool = "search_calendar_events",
                uri = "content://com.android.calendar/events",
                projection = listOf(
                    "_id", "title", "description", "eventLocation", "dtstart", "dtend", "allDay",
                    "calendar_displayName", "rrule", "hasAlarm",
                ),
                sort = "dtstart DESC",
                searchableColumns = listOf("title", "description", "eventLocation"),
                fixedWhere = "deleted=0",
                args = args,
            ) { row -> decorateCalendarRow(row) }
        }
        return result.withCalendarEventIds()
    }

    /**
     * 给日程搜索结果补一份扁平的 `event_ids`。
     *
     * `items` 里的对象带标题与描述，敏感工具结果跨 run 脱敏后会整段消失；只保留
     * `event_ids` 这个标量数组，模型下一轮仍能直接定位要修改/删除的条目，不必
     * 凭标题重新搜索（真实会话里为找 10 条刚创建的日程搜索了 9 次）。
     */
    private fun AgentModelClient.ToolResult.withCalendarEventIds(): AgentModelClient.ToolResult {
        val payload = runCatching { JSONObject(content) }.getOrNull() ?: return this
        if (!payload.optBoolean("ok")) return this
        val items = payload.optJSONArray("items") ?: return this
        val ids = JSONArray()
        for (index in 0 until items.length()) {
            val row = items.optJSONObject(index) ?: continue
            val id = when (val raw = row.opt("_id")) {
                is Number -> raw.toLong()
                is String -> raw.toLongOrNull()
                else -> null
            } ?: continue
            if (id > 0L) ids.put(id)
        }
        if (ids.length() == 0) return this
        payload.put("event_ids", ids)
        return copy(content = payload.toString())
    }

    /** 无 Root 时使用应用自身日历权限读取 CalendarContract；未授权时由能力投影隐藏，这里是兜底。 */
    private fun searchCalendarEventsWithoutRoot(args: JSONObject): AgentModelClient.ToolResult {
        if (!CalendarPermissions.granted(context, write = false)) {
            return sensitive(error("CALENDAR_PERMISSION_REQUIRED", "未获得日历读取权限；请在权限页授予日历权限"))
        }
        val limit = args.optInt("limit", DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val keyword = args.optString("query").trim()
        val projection = listOf(
            "_id", "title", "description", "eventLocation", "dtstart", "dtend", "allDay", "rrule", "hasAlarm",
        )
        val where = combineWhere(
            "deleted=0",
            keyword.takeIf(String::isNotBlank)?.let {
                listOf("title", "description", "eventLocation").likeClause(it)
            },
        )
        val rows = runCatching {
            context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                projection.toTypedArray(),
                where,
                null,
                "dtstart DESC",
            )?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(
                            JSONObject().also { row ->
                                projection.forEachIndexed { index, column ->
                                    if (!cursor.isNull(index)) row.put(column, cursor.getString(index))
                                }
                            },
                        )
                    }
                }
            }
        }.getOrNull() ?: return sensitive(error("CALENDAR_PROVIDER_UNAVAILABLE", "系统日历暂时不可访问"))
        val items = rows.take(limit).onEach { row -> decorateCalendarRow(row) }
        return sensitive(
            JSONObject()
                .put("ok", true)
                .put("tool", "search_calendar_events")
                .put("items", JSONArray(items))
                .put("count", items.size)
                .put("truncated", items.size == limit)
                .toString(),
        )
    }

    /** 附带本地可读时间与 id，供 update_calendar_event / delete_calendar_event 直接定位。 */
    private fun decorateCalendarRow(row: JSONObject) {
        val start = row.optString("dtstart").trim().toLongOrNull()
        val end = row.optString("dtend").trim().toLongOrNull()
        val allDay = row.optString("allDay") == "1"
        start?.let {
            row.put("start_local", CalendarEventFormats.formatSchedule(it, allDay))
            row.put("start_epoch_ms", it)
        }
        end?.let { row.put("end_local", CalendarEventFormats.formatSchedule(it, allDay)) }
        row.optString("rrule").takeIf { it.isNotBlank() }?.let { row.put("repeat", CalendarEventFormats.repeatLabel(it)) }
    }

    private fun searchContacts(args: JSONObject): AgentModelClient.ToolResult = query(
        tool = "search_contacts",
        uri = "content://com.android.contacts/contacts",
        projection = listOf("_id", "display_name", "lookup", "has_phone_number", "contact_last_updated_timestamp"),
        sort = "display_name COLLATE LOCALIZED ASC",
        searchableColumns = listOf("display_name"),
        fixedWhere = null,
        args = args,
    ) { row ->
        row.put("uri", "content://com.android.contacts/contacts/${row.optString("_id")}")
    }

    private fun searchCallHistory(args: JSONObject): AgentModelClient.ToolResult = query(
        tool = "search_call_history",
        uri = "content://call_log/calls",
        projection = listOf("_id", "number", "name", "date", "duration", "type", "geocoded_location"),
        sort = "date DESC",
        searchableColumns = listOf("number", "name"),
        fixedWhere = null,
        args = args,
        time = CALL_TIME,
    )

    /**
     * 短信检索：时间窗 + 多关键词 + 可读时间。
     *
     * 三个能力都下沉到工具侧，是因为模型侧做这些事代价很高：真实会话里为了「最近一周」，
     * 模型逐条把 epoch 毫秒换算成日期（单轮 2.5k 推理 token），再逐个猜品牌关键词搜了 9 次。
     * 这里把边界计算交给 SQL、把并发关键词收进一次 OR、把零结果的下一步线索做成 facet。
     */
    private fun searchMessages(args: JSONObject): AgentModelClient.ToolResult {
        val limit = args.optInt("limit", DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val keywords = messageKeywords(args)
        val resolved: ResolvedTime
        try {
            // 「最近 N 天」优先用 days 简写：让工具算边界，模型不必做日期减法。
            resolved = resolveTime(args, SMS_TIME)
        } catch (invalid: IllegalArgumentException) {
            return sensitive(error("INVALID_ARGUMENT", invalid.message ?: "时间格式无效"))
        }
        val where = combineWhere(
            resolved.where,
            keywords.takeIf { it.isNotEmpty() }?.let { messageKeywordClause(it) },
        )
        val rows = querySmsRows(where)
            ?: return sensitive(error("PERSONAL_DATA_UNAVAILABLE", "个人数据源暂时不可访问"))
        val items = rows.take(limit).onEach { row -> decorateMessageRow(row) }
        val payload = JSONObject()
            .put("ok", true)
            .put("tool", "search_messages")
            .put("items", JSONArray(items))
            .put("count", items.size)
            .put("matched", rows.size)
            .put("truncated", rows.size > limit)
            .put("window", messageWindowJson(resolved.startMillis, resolved.endMillis, keywords))
        if (items.isEmpty()) {
            // 零结果时最贵的一步是「再猜一个词」。直接给出同窗口内的高频发件方，
            // 模型一轮就能换成按发件方检索，不必把品牌名逐个试一遍。
            payload.put("recent_senders", recentSenders(resolved.where))
            payload.put(
                "hint",
                "没有命中。recent_senders 是同一时间窗内短信最多的发件方；优先按发件方或更短的共同词再查一次，" +
                    "不要逐个猜品牌名。",
            )
        }
        return sensitive(payload.toString())
    }

    /** 取 `query` 与 `keywords` 的并集：单关键词调用保持兼容，多关键词一次说完。 */
    private fun messageKeywords(args: JSONObject): List<String> {
        val collected = mutableListOf<String>()
        args.optString("query").trim().takeIf { it.isNotEmpty() }?.let(collected::add)
        args.optJSONArray("keywords")?.let { array ->
            for (index in 0 until array.length()) {
                array.optString(index).trim().takeIf { it.isNotEmpty() }?.let(collected::add)
            }
        }
        return collected
            .map { it.take(MAX_KEYWORD_CHARS) }
            .distinct()
            .take(MAX_KEYWORDS)
    }

    /** 多个关键词之间是 OR：`((address LIKE a OR body LIKE a) OR (address LIKE b OR body LIKE b))`。 */
    private fun messageKeywordClause(keywords: List<String>): String =
        keywords.joinToString(" OR ", prefix = "(", postfix = ")") { keyword ->
            MESSAGE_SEARCH_COLUMNS.likeClause(keyword)
        }

    private fun messageWindowJson(start: Long?, end: Long?, keywords: List<String>): JSONObject =
        JSONObject()
            .put("keywords", JSONArray(keywords))
            .also { window ->
                start?.let { window.put("start_epoch_ms", it) }
                end?.let { window.put("end_epoch_ms", it) }
            }

    /**
     * 直接读 `content://sms`：`query()` 的那套投影/排序仍然复用，只是多一条时间条件。
     * 返回 null 表示数据源不可访问，由调用方转成统一错误码。
     */
    private fun querySmsRows(where: String?): List<JSONObject>? {
        val command = buildString {
            append("content query --uri ").append(shellQuote(SMS_URI))
            append(" --projection ").append(shellQuote(SMS_PROJECTION.joinToString(":")))
            where?.let { append(" --where ").append(shellQuote(it)) }
            append(" --sort ").append(shellQuote("date DESC"))
        }
        val result = root.execute(command, timeoutMillis = QUERY_TIMEOUT_MS, maxOutputBytes = MAX_OUTPUT_BYTES)
        if (!result.ok || PersonalDataContentParser.hasProviderFailure(result.stdout, result.stderr)) return null
        return PersonalDataContentParser.parseRows(result.stdout, SMS_PROJECTION)
    }

    /** 零结果 facet：同窗口内最近的若干条短信按发件方聚合，只回聚合计数，不回正文。 */
    private fun recentSenders(timeWhere: String?): JSONArray {
        val rows = querySmsRows(timeWhere) ?: return JSONArray()
        val counts = LinkedHashMap<String, Int>()
        rows.take(FACET_SAMPLE_SIZE).forEach { row ->
            val address = row.optString("address").trim()
            if (address.isNotEmpty()) counts[address] = (counts[address] ?: 0) + 1
        }
        return JSONArray().also { array ->
            counts.entries.sortedByDescending { it.value }.take(FACET_LIMIT).forEach { (address, count) ->
                array.put(JSONObject().put("address", address).put("count", count))
            }
        }
    }

    /** 补 `date_iso` / `age` / `type_label`：模型不必再自己换算 epoch，也不会把短信类型猜错。 */
    private fun decorateMessageRow(row: JSONObject) {
        val millis = row.optString("date").trim().toLongOrNull()
            ?: (row.opt("date") as? Number)?.toLong()
        if (millis != null) {
            row.put("date_epoch_ms", millis)
            row.put("date_iso", formatIsoLocal(millis))
            row.put("age", relativeAge(millis))
        }
        row.put("type_label", messageTypeLabel(row.optString("type")))
    }

    private fun formatIsoLocal(epochMillis: Long): String =
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault())
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun relativeAge(epochMillis: Long, now: Long = System.currentTimeMillis()): String {
        val delta = now - epochMillis
        return when {
            delta < MINUTE_MS -> "刚刚"
            delta < HOUR_MS -> "${delta / MINUTE_MS} 分钟前"
            delta < DAY_MS -> "${delta / HOUR_MS} 小时前"
            else -> "${delta / DAY_MS} 天前"
        }
    }

    private fun messageTypeLabel(raw: String): String = when (raw.trim()) {
        "1" -> "接收"
        "2" -> "发送"
        "3" -> "草稿"
        "4" -> "发件箱"
        "5" -> "发送失败"
        "6" -> "排队"
        else -> raw.trim().ifEmpty { "未知" }
    }

    /**
     * 只接受带时区的 ISO 8601（或纯日期，按本地零点）。
     *
     * 拒绝 `2026-12-04 00:00` 这类无偏移写法：它会被解释成哪个时区取决于手机设置，
     * 「最近一周」在跨时区场景下就会差一天。宁可直接报错让模型补时区。
     */
    private fun parseIsoMillisOrNull(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        return runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }
            .recoverCatching { Instant.parse(text).toEpochMilli() }
            .recoverCatching {
                LocalDate.parse(text).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }
            .getOrElse {
                throw IllegalArgumentException(
                    "时间格式无效：$text（需要 ISO 8601 且带时区偏移，例如 2026-12-04T00:00:00+08:00）",
                )
            }
    }

    private fun searchDownloads(args: JSONObject): AgentModelClient.ToolResult = query(
        tool = "search_downloads",
        uri = "content://downloads/my_downloads",
        projection = listOf("_id", "title", "description", "mime_type", "total_size", "lastmod", "status", "local_uri"),
        sort = "lastmod DESC",
        searchableColumns = listOf("title", "description"),
        fixedWhere = null,
        args = args,
    )

    private fun searchColorOsNotes(args: JSONObject): AgentModelClient.ToolResult = query(
        tool = "search_coloros_notes",
        uri = "content://com.nearme.note/rich_notes",
        projection = listOf("local_id", "raw_title", "raw_text", "update_time", "create_time", "folder_id", "deleted", "recycle_time"),
        sort = "update_time DESC",
        searchableColumns = listOf("raw_title", "raw_text"),
        fixedWhere = "deleted=0 AND recycle_time=0",
        args = args,
        time = SearchTime("update_time", EpochUnit.MILLIS),
    )

    private fun searchColorOsRecordings(args: JSONObject): AgentModelClient.ToolResult = query(
        tool = "search_coloros_recordings",
        uri = "content://com.coloros.soundrecorder.provider/records",
        projection = listOf("_id", "display_name", "_data", "duration", "date_modified", "record_type", "relative_path"),
        sort = "date_modified DESC",
        searchableColumns = listOf("display_name", "_data", "relative_path"),
        fixedWhere = "deleted=0 AND is_recycle=0",
        args = args,
        // ColorOS 录音机的 date_modified 是毫秒（与 MediaStore 的秒不同）。
        time = SearchTime("date_modified", EpochUnit.MILLIS),
    )

    private fun searchRecordingSummaries(args: JSONObject): AgentModelClient.ToolResult = query(
        tool = "search_recording_summaries",
        uri = "content://com.coloros.soundrecorder.provider/summary",
        projection = listOf("_id", "record_uuid", "record_type", "note_content", "note_state", "media_id", "media_path", "note_id"),
        sort = "_id DESC",
        searchableColumns = listOf("note_content", "media_path"),
        fixedWhere = null,
        args = args,
    )

    private fun searchQqChatImages(args: JSONObject): AgentModelClient.ToolResult = searchPrivateChatImages(
        tool = "search_qq_chat_images",
        directory = QQ_CHAT_IMAGES_DIRECTORY,
        pathFilter = "\\( -path '*/chatimg/*' -o -path '*/chatraw/*' -o -path '*/chatthumb/*' \\)",
        unavailableCode = "QQ_CHAT_IMAGES_UNAVAILABLE",
        unavailableMessage = "QQ 聊天图片缓存暂时不可访问",
        args = args,
        kind = ::qqImageKind,
    )

    private fun searchWechatChatImages(args: JSONObject): AgentModelClient.ToolResult = searchPrivateChatImages(
        tool = "search_wechat_chat_images",
        directory = WECHAT_CHAT_IMAGES_DIRECTORY,
        pathFilter = "-path '*/image/*'",
        unavailableCode = "WECHAT_CHAT_IMAGES_UNAVAILABLE",
        unavailableMessage = "微信聊天图片缓存暂时不可访问",
        args = args,
        kind = { "image" },
    )

    private fun searchPrivateChatImages(
        tool: String,
        directory: String,
        pathFilter: String,
        unavailableCode: String,
        unavailableMessage: String,
        args: JSONObject,
        kind: (String) -> String,
    ): AgentModelClient.ToolResult {
        val result = root.execute(
            "test -d $directory && " +
                "find $directory -type f $pathFilter -size -${CHAT_IMAGE_MAX_FILE_BYTES}c " +
                "-printf '%T@|%s|%p\\n' 2>/dev/null | sort -rn | head -n $CHAT_IMAGE_CANDIDATE_LIMIT",
            timeoutMillis = QUERY_TIMEOUT_MS,
            maxOutputBytes = MAX_OUTPUT_BYTES,
        )
        if (!result.ok) return sensitive(error(unavailableCode, unavailableMessage))

        val keyword = args.optString("query").trim().lowercase(Locale.ROOT)
        val limit = args.optInt("limit", DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val candidates = result.stdout.lineSequence()
            .mapNotNull { privateChatImageRow(it, directory, kind) }
            .toList()
        val items = candidates.asSequence()
            .filter { keyword.isBlank() || it.optString("path").lowercase(Locale.ROOT).contains(keyword) }
            .take(limit)
            .toList()
        return sensitive(
            JSONObject()
                .put("ok", true)
                .put("tool", tool)
                .put("items", JSONArray(items))
                .put("count", items.size)
                .put("truncated", result.truncated || candidates.size == CHAT_IMAGE_CANDIDATE_LIMIT || items.size == limit)
                .toString(),
        )
    }

    private fun query(
        tool: String,
        uri: String,
        projection: List<String>,
        sort: String,
        searchableColumns: List<String>,
        fixedWhere: String?,
        args: JSONObject,
        time: SearchTime? = null,
        transform: (JSONObject) -> Unit = {},
    ): AgentModelClient.ToolResult {
        val limit = args.optInt("limit", DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val keyword = args.optString("query").trim()
        // 时间条件与关键词条件在同一层拼：两者都可缺省，缺省时不写 where。
        val resolvedTime = time?.let { field ->
            try {
                resolveTime(args, field)
            } catch (invalid: IllegalArgumentException) {
                return sensitive(error("INVALID_ARGUMENT", invalid.message ?: "时间格式无效"))
            }
        }
        val where = combineWhere(
            combineWhere(
                fixedWhere,
                keyword.takeIf(String::isNotBlank)?.let { searchableColumns.likeClause(it) },
            ),
            resolvedTime?.where,
        )
        val command = buildString {
            append("content query --uri ").append(shellQuote(uri))
            append(" --projection ").append(shellQuote(projection.joinToString(":")))
            where?.let { append(" --where ").append(shellQuote(it)) }
            append(" --sort ").append(shellQuote(sort))
        }
        val result = root.execute(command, timeoutMillis = QUERY_TIMEOUT_MS, maxOutputBytes = MAX_OUTPUT_BYTES)
        if (!result.ok || PersonalDataContentParser.hasProviderFailure(result.stdout, result.stderr)) {
            return sensitive(error(rootErrorCode(result), "个人数据源暂时不可访问"))
        }
        val items = PersonalDataContentParser.parseRows(result.stdout, projection)
            .take(limit)
            .map { row -> row.also(transform).also { decorateSearchTime(it, time) } }
        return sensitive(
            JSONObject()
                .put("ok", true)
                .put("tool", tool)
                .put("items", JSONArray(items))
                .put("count", items.size)
                .put("truncated", result.truncated || items.size == limit)
                .toString(),
        )
    }

    /**
     * 把 `start_time` / `end_time` / `days` 解析成 SQL 条件。
     *
     * 短信与其余个人数据共用同一套语义：ISO 8601 必须带偏移，`days` 表示「截至现在的最近
     * N 天」，同时给 start 与 end 时 start 必须早于 end。校验放在这里，工具侧只关心列名。
     */
    private fun resolveTime(args: JSONObject, time: SearchTime): ResolvedTime {
        val startMillis = parseIsoMillisOrNull(args.optString("start_time"))
            ?: args.optInt("days", 0).takeIf { it > 0 }
                ?.let { System.currentTimeMillis() - it * DAY_MS }
        val endMillis = parseIsoMillisOrNull(args.optString("end_time"))
        if (startMillis != null && endMillis != null && startMillis >= endMillis) {
            throw IllegalArgumentException("start_time 必须早于 end_time")
        }
        val where = when {
            startMillis == null && endMillis == null -> null
            startMillis != null && endMillis != null ->
                "${time.column} >= ${providerEpoch(startMillis, time.unit)} AND " +
                    "${time.column} < ${providerEpoch(endMillis, time.unit)}"
            startMillis != null -> "${time.column} >= ${providerEpoch(startMillis, time.unit)}"
            else -> "${time.column} < ${providerEpoch(requireNotNull(endMillis), time.unit)}"
        }
        return ResolvedTime(where, startMillis, endMillis)
    }

    private fun providerEpoch(millis: Long, unit: EpochUnit): Long = when (unit) {
        EpochUnit.MILLIS -> millis
        EpochUnit.SECONDS -> millis / 1_000L
    }

    /** 命中行补 `time_iso` / `time_age`：模型不必再自己认列名、换单位。 */
    private fun decorateSearchTime(row: JSONObject, time: SearchTime?) {
        if (time == null) return
        val raw = row.optString(time.column).trim().toLongOrNull() ?: return
        val millis = when (time.unit) {
            EpochUnit.MILLIS -> raw
            EpochUnit.SECONDS -> raw * 1_000L
        }
        row.put("time_epoch_ms", millis)
        row.put("time_iso", formatIsoLocal(millis))
        row.put("time_age", relativeAge(millis))
    }

    private fun List<String>.likeClause(keyword: String): String {
        val escaped = keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("'", "''")
        val value = "'%$escaped%'"
        return joinToString(" OR ", prefix = "(", postfix = ")") { column ->
            "LOWER($column) LIKE LOWER($value) ESCAPE '\\'"
        }
    }

    private fun combineWhere(first: String?, second: String?): String? = when {
        first == null -> second
        second == null -> first
        else -> "($first) AND ($second)"
    }

    private fun privateChatImageRow(
        line: String,
        directory: String,
        kind: (String) -> String,
    ): JSONObject? {
        val fields = line.split('|', limit = 3)
        if (fields.size != 3) return null
        val modifiedAt = fields[0].toDoubleOrNull()?.toLong() ?: return null
        val size = fields[1].toLongOrNull() ?: return null
        val path = fields[2]
        if (!path.startsWith("$directory/")) return null
        return JSONObject()
            .put("path", path)
            .put("name", path.substringAfterLast('/'))
            .put("kind", kind(path))
            .put("modified_at_epoch_seconds", modifiedAt)
            .put("size_bytes", size)
    }

    private fun qqImageKind(path: String): String = when {
        "/chatraw/" in path -> "original"
        "/chatimg/" in path -> "image"
        "/chatthumb/" in path -> "thumbnail"
        else -> "other"
    }

    private fun rootErrorCode(result: BoundedRootCommandExecutor.Result): String = when {
        result.errorCode.isNotBlank() -> result.errorCode
        result.timedOut -> "PERSONAL_DATA_QUERY_TIMEOUT"
        else -> "PERSONAL_DATA_UNAVAILABLE"
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private fun sensitive(content: String) = AgentModelClient.ToolResult(content = content, sensitive = true)

    private companion object {
        const val DEFAULT_LIMIT = 10
        const val MAX_LIMIT = 30
        const val QUERY_TIMEOUT_MS = 15_000L
        const val MAX_OUTPUT_BYTES = 512 * 1024

        const val SMS_URI = "content://sms"
        val SMS_PROJECTION = listOf("_id", "thread_id", "address", "body", "date", "type", "read")
        val MESSAGE_SEARCH_COLUMNS = listOf("address", "body")
        val SMS_TIME = SearchTime("date", EpochUnit.MILLIS)
        val CALL_TIME = SearchTime("date", EpochUnit.MILLIS)

        /** 与 `AgentDeviceToolCatalog` 的 `keywords.maxItems` 保持一致。 */
        const val MAX_KEYWORDS = 8
        const val MAX_KEYWORD_CHARS = 200

        /** 零结果 facet 的采样与展示上限：只用于回答「这周都有谁在发短信」，不替代正常检索。 */
        const val FACET_SAMPLE_SIZE = 60
        const val FACET_LIMIT = 8

        const val MINUTE_MS = 60_000L
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 86_400_000L

        const val QQ_CHAT_IMAGES_DIRECTORY = "/storage/emulated/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic"
        const val WECHAT_CHAT_IMAGES_DIRECTORY = "/storage/emulated/0/Android/data/com.tencent.mm/MicroMsg"
        const val CHAT_IMAGE_CANDIDATE_LIMIT = 120
        const val CHAT_IMAGE_MAX_FILE_BYTES = MAX_AGENT_IMAGE_BYTES.toLong()
    }

}

/**
 * Provider 时间列的单位。
 *
 * 同一批个人数据里单位并不统一：MediaStore 的 `date_modified` 是秒；通话 `date`、
 * 短信 `date`、便签 `update_time`、ColorOS 录音 `date_modified` 都是毫秒。
 * 单位只在这里换算一次，避免每个工具各自把毫秒当秒用。
 */
private enum class EpochUnit { MILLIS, SECONDS }

/** 一条检索工具的时间列：列名进 SQL，单位决定入参与可读时间的换算。 */
private data class SearchTime(val column: String, val unit: EpochUnit)

private data class ResolvedTime(
    val where: String?,
    val startMillis: Long?,
    val endMillis: Long?,
)

internal object PersonalDataContentParser {
    fun hasProviderFailure(stdout: String, stderr: String): Boolean =
        sequenceOf(stdout, stderr).any { output ->
            output.contains("Error while accessing provider:") ||
                output.contains("java.lang.IllegalArgumentException:") ||
                output.contains("java.lang.SecurityException:")
        }

    fun parseRows(source: String, columns: List<String>): List<JSONObject> =
        source.lineSequence()
            .filter { it.startsWith("Row:") }
            .map { line ->
                JSONObject().also { row ->
                    columns.forEach { column -> value(line, column, columns)?.let { row.put(column, it) } }
                }
            }
            .toList()

    private fun value(line: String, column: String, columns: List<String>): String? {
        val following = columns.filterNot { it == column }.joinToString("|") { Regex.escape(it) }
        return Regex("(?:^|,\\s*|\\s)${Regex.escape(column)}=(.*?)(?=,\\s*(?:$following)=|$)")
            .find(line)
            ?.groupValues
            ?.get(1)
            ?.takeUnless { it == "null" }
    }
}
