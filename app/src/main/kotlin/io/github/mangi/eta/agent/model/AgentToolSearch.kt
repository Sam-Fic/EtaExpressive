package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 工具级关键词搜索（设计移植自 ZCode 的 ToolSearch 本地投影）：
 * 对未打开延迟组里的工具按名字/描述评分排序，让模型按需加载单个工具，
 * 而不是为了一两个工具打开整组 schema。
 *
 * 与 [AgentToolGroups] 的单一事实源约定一致：候选范围由调用方按
 * availability/决策收窄/单工具禁用集预先圈定，这里只做纯文本匹配，
 * 不感知任何开关与权限——搜索不等于解锁，解锁仍走 tools_use_group 的同一套闸门。
 *
 * 只返回目录里的名字，不执行目标工具；关键词不按正则解释，
 * `|`、`.*` 之类字符一律按字面处理。
 */
internal object AgentToolSearch {
    const val DEFAULT_RESULTS = 5
    // 装配名后缀是 SHA-256 前 4 字节（8 位十六进制）；兼容旧测试/历史里的 4 位写法。
    private val MCP_NAME = Regex("""^mcp_(.+?)_(.+?)_[0-9a-f]{4,}$""")
    private val SPLIT_CHARS = arrayOf(" ", "_", ".", "-")

    /** 一个可搜索的延迟工具：名字、描述与所属延迟组（用于命中后整组解锁）。 */
    data class Candidate(
        val name: String,
        val description: String?,
        /** 组索引摘要之外可参与匹配的补充关键词；null 表示没有。 */
        val searchHint: String?,
        val mcp: Boolean,
        val groupId: String,
        /** MCP 服务端声明的可读名（原始工具名、`server/tool`、标题），供 `select:` 使用。 */
        val aliases: List<String> = emptyList(),
    )

    data class Hit(
        val name: String,
        val groupId: String,
        val score: Int,
    )

    private class Tokenized(
        val coarse: List<String>,
        val parts: List<String>,
        val mcp: Boolean,
    )

    private fun tokenize(candidate: Candidate): Tokenized {
        val name = candidate.name
        val mcpMatch = if (candidate.mcp) MCP_NAME.find(name) else null
        return if (mcpMatch != null) {
            val (server, tool) = mcpMatch.destructured
            val coarse = listOf(server.lowercase(), tool.lowercase())
            val parts = coarse.flatMap { it.split(*SPLIT_CHARS).filter(String::isNotEmpty) }
            Tokenized(coarse, parts, mcp = true)
        } else {
            // camelCase 拆词 + snake/kebab 分隔符拆词，保证「发送文本」能命中 sendText。
            val parts = name
                .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
                .replace('_', ' ')
                .replace('-', ' ')
                .lowercase()
                .split(' ')
                .filter(String::isNotEmpty)
            Tokenized(listOf(name.lowercase()), parts, mcp = false)
        }
    }

    /**
     * 对 [candidates] 评分并返回最高分的若干命中，分数降序、同分按名字稳定排序。
     *
     * 查询语法（与 ZCode 对齐）：
     * - `select:name1,name2`：按名字（或组内别名）精确选择，不做模糊匹配；
     * - `+term`：term 必须命中（名字分词、描述或检索补充词），任何一趟都不放宽；
     * - 空格分隔关键词：先按「全部词都要命中」（AND）收窄；一个都收窄不出来时退回
     *   「任一词命中、按综合得分排序」，避免模型多写一个词就彻底搜不到。
     *
     * 关键词可以是小写英文，也可以是中文（工具名/描述是英文，中文靠 [STATIC_HINTS] 命中）。
     */
    fun search(
        query: String,
        candidates: List<Candidate>,
        maxResults: Int = DEFAULT_RESULTS,
    ): List<Hit> {
        if (candidates.isEmpty()) return emptyList()
        val select = Regex("""^select:(.+)$""", RegexOption.IGNORE_CASE).find(query.trim())
        if (select != null) {
            return select.groupValues[1].split(',')
                .flatMap { requested ->
                    val name = requested.trim().lowercase()
                    if (name.isEmpty()) return@flatMap emptyList()
                    // 顺序：装配名 → 服务端可读名；同一裸名命中多个 server 时全部返回，
                    // 由回执按组展示，不静默挑一个（静默挑错会让模型调用到错误的 server）。
                    val exact = candidates.filter { it.name.lowercase() == name }
                    if (exact.isNotEmpty()) return@flatMap exact
                    candidates.filter { candidate ->
                        candidate.aliases.any { it.lowercase() == name }
                    }
                }
                .distinctBy { it.name }
                .take(maxResults.coerceAtLeast(1))
                .map { Hit(it.name, it.groupId, Int.MAX_VALUE) }
        }
        val text = query.lowercase().trim()
        if (text.isEmpty()) return emptyList()
        // MCP 工具名前缀直达：模型看到组索引里的 mcp_ 名后常会直接抄前缀。
        if (text.startsWith("mcp_")) {
            val prefixHits = candidates
                .filter { it.name.lowercase().startsWith(text) }
                .take(maxResults.coerceAtLeast(1))
                .map { Hit(it.name, it.groupId, Int.MAX_VALUE) }
            if (prefixHits.isNotEmpty()) return prefixHits
        }
        val terms = text.split(' ').filter(String::isNotEmpty)
        val required = terms.filter { it.length > 1 && it.startsWith("+") }.map { it.drop(1) }
        val keywords = if (required.isEmpty()) terms else required + terms.filter { it.length <= 1 || !it.startsWith("+") }
        // 先按「全部词都要命中」收窄（与 schema 写给模型的语义一致）；一个都收窄不出来时
        // 退回「任一词命中、按得分排序」，避免模型多写一个词就彻底搜不到。
        // `+term` 是模型显式要求的必含词，两趟里都必须命中。
        val strict = rank(candidates, mustMatch = keywords, keywords = keywords, maxResults = maxResults)
        if (strict.isNotEmpty()) return strict
        return rank(candidates, mustMatch = required, keywords = keywords, maxResults = maxResults)
    }

    /**
     * 按必含词过滤 + 关键词打分；分数只用于排序（名字分词 > 粗粒度名 > 检索补充词 > 描述）。
     *
     * [mustMatch] 为空时退化成「任一词命中即得分」，得分仍为 0 的候选不会返回。
     */
    private fun rank(
        candidates: List<Candidate>,
        mustMatch: List<String>,
        keywords: List<String>,
        maxResults: Int,
    ): List<Hit> {
        if (candidates.isEmpty()) return emptyList()
        val matchers = (mustMatch + keywords).distinct().associateWith { term -> termMatcher(term) }
        return candidates.asSequence()
            .map { candidate -> candidate to tokenize(candidate) }
            .mapNotNull { (candidate, tokenized) ->
                val description = candidate.description?.lowercase().orEmpty()
                val hint = candidate.searchHint?.lowercase().orEmpty()
                // 必含词不满足直接淘汰：这是模型表达「必须是这类工具」的手段。
                val matched = mustMatch.all { term ->
                    val matcher = matchers.getValue(term)
                    tokenized.parts.any { part -> part.contains(term) } ||
                        tokenized.coarse.any { part -> part.contains(term) } ||
                        matcher(description) ||
                        matcher(hint)
                }
                if (!matched) return@mapNotNull null
                var score = 0
                for (term in keywords) {
                    val mcpBonus = if (tokenized.mcp) 2 else 0
                    when {
                        tokenized.parts.contains(term) -> score += 10 + mcpBonus
                        tokenized.parts.any { part -> part.contains(term) } -> score += 5 + mcpBonus
                    }
                    when {
                        tokenized.coarse.contains(term) -> score += 10 + mcpBonus
                        tokenized.coarse.any { part -> part.contains(term) } -> score += 3 + mcpBonus
                    }
                    val matcher = matchers.getValue(term)
                    if (hint.isNotEmpty() && matcher(hint)) score += 4
                    if (matcher(description)) score += 2
                }
                if (score <= 0) null else Hit(candidate.name, candidate.groupId, score)
            }
            .sortedWith(compareByDescending<Hit> { it.score }.thenBy(Hit::name))
            .take(maxResults.coerceAtLeast(1))
            .toList()
    }

    /**
     * 词匹配器：纯 ASCII 词用词边界，其余（中文、带符号的词）按子串匹配。
     *
     * `\b` 只认 `[a-zA-Z0-9_]`，中文串内部没有边界——`\b短信\b` 永远匹配不上，
     * 这正是中文关键词搜不到任何工具的原因。
     */
    private fun termMatcher(term: String): (String) -> Boolean =
        if (WORD_TERM.matches(term)) {
            val pattern = Regex("\\b${Regex.escape(term)}\\b")
            ({ text: String -> pattern.containsMatchIn(text) })
        } else {
            ({ text: String -> text.contains(term) })
        }

    /** 内置工具的中文检索词（[Candidate.searchHint] 的静态来源）。 */
    fun staticHint(name: String): String? = STATIC_HINTS[name]

    /**
     * 中文检索词表：只覆盖延迟组里的工具（基础交互组常驻，永远不会成为搜索对象）。
     *
     * 工具名与描述都是英文，模型按用户语言用中文关键词搜索时，纯文本匹配必然落空——
     * 这条通道等于没有。这里按工具补一份中文别名，只参与匹配与加分，不改变任何闸门
     * （搜索不等于解锁，解锁仍走 `tools_use_group` 的同一套闸门）。
     */
    private val STATIC_HINTS: Map<String, String> = mapOf(
        // 屏幕观察与 GUI 操作
        "observe_screen" to "屏幕 截图 画面 界面 看屏幕 观察",
        "tap" to "点击 点一下 触摸",
        "tap_area" to "点击区域 坐标点击",
        "tap_element" to "点击元素 控件",
        "long_press" to "长按",
        "long_press_element" to "长按元素 长按控件",
        "swipe" to "滑动 拖动 划屏",
        "scroll" to "滚动 翻页",
        "scroll_element" to "滚动元素 列表滚动",
        "type_text" to "输入 打字 键入",
        "input_text" to "输入文本 填写",
        "replace_text" to "替换文本 改写",
        "clear_text" to "清空文本 清除输入",
        "paste_text" to "粘贴",
        "press_key" to "按键 返回键 主页键 电源键",
        "wait" to "等待 停顿",
        "wait_for_text" to "等待文字 等待出现",
        "wait_for_package" to "等待应用 等待页面",
        "open_system_panel" to "系统面板 下拉栏 控制中心 快捷设置",
        "get_clipboard" to "剪贴板 读取剪贴板",
        "set_clipboard" to "剪贴板 写入剪贴板 复制",
        "start_virtual_session" to "虚拟屏 副屏 后台会话",
        "keep_virtual_result" to "虚拟屏 保留结果",
        "finish_virtual_session" to "虚拟屏 结束会话",
        // 网页
        "browser_use" to "浏览器 网页 打开网站 登录",
        "fetch_url" to "网页 抓取 链接 正文",
        "web_search" to "搜索 联网搜索 网页搜索",
        // 终端与文件
        "terminal" to "终端 命令行 shell",
        "run_command" to "命令 执行命令 shell 脚本",
        "read_file" to "文件 读取文件 读文件",
        "write_file" to "文件 写入文件 写文件 保存",
        "list_directory" to "目录 文件夹 列出",
        "stat_file" to "文件属性 文件信息",
        "edit_file" to "编辑文件 修改文件",
        "glob_files" to "通配 查找文件 匹配文件",
        "grep_files" to "搜索文件 查找内容 文本搜索",
        "read_image" to "图片 读图 视频帧",
        // 设备控制
        "inspect_app" to "应用信息 查看应用",
        "set_alarm" to "闹钟 新建闹钟",
        "set_timer" to "计时器 定时器 倒计时",
        "media_control" to "音乐 播放 暂停 媒体 下一首 上一首",
        "set_volume" to "音量 调音量",
        "set_ringer_mode" to "铃声 静音 震动 响铃",
        "set_sound_mode" to "声音模式 勿扰",
        "device_status" to "设备状态 电量 电池",
        "network_info" to "网络 网络信息 流量",
        "top_memory_apps" to "内存 占用排行",
        "top_storage_apps" to "存储 空间占用 占用排行",
        "app_state_control" to "应用状态 启动 停止 强杀",
        "appops_control" to "应用权限 操作权限",
        "connect_wifi" to "无线 网络 连接",
        "create_note" to "便签 新建便签 备忘录",
        "delete_note" to "便签 删除便签",
        "deep_launch" to "深度启动 打开页面",
        "delete_alarm" to "闹钟 删除闹钟",
        "display_control" to "显示 屏幕显示",
        "ime_control" to "输入法 键盘",
        "manage_app" to "应用管理 卸载 安装",
        "manage_file" to "文件管理 删除文件 移动文件",
        "package_control" to "应用包 安装 卸载 冻结",
        "power_control" to "电源 重启 关机",
        "screen_action" to "截屏 锁屏 屏幕操作",
        "set_alarm_enabled" to "闹钟 启用 关闭闹钟",
        "set_brightness" to "亮度 屏幕亮度",
        "set_device_state" to "设备状态 开关",
        "set_do_not_disturb" to "勿扰 免打扰",
        "set_flashlight" to "手电筒 闪光灯",
        "set_hotspot" to "热点 个人热点",
        "set_screen_timeout" to "息屏时间 屏幕超时",
        "set_setting" to "设置 修改设置",
        "set_timezone" to "时区",
        "system_property" to "系统属性",
        "update_alarm" to "闹钟 修改闹钟",
        "update_alarm_time" to "闹钟 改时间",
        "user_control" to "用户 多用户",
        // 日程
        "list_calendars" to "日历 日程 列表",
        "read_calendar_event" to "日程 日历 读取",
        "search_calendar_events" to "日程 日历 查询 搜索日程",
        "create_calendar_event" to "日程 日历 新建日程 添加日程",
        "create_calendar_events" to "日程 日历 批量新建",
        "update_calendar_event" to "日程 日历 修改日程",
        "delete_calendar_event" to "日程 日历 删除日程",
        // 个人数据
        "search_contacts" to "联系人 通讯录 电话簿",
        "search_messages" to "短信 短消息",
        "read_sms_code" to "验证码 短信验证码",
        "search_call_history" to "通话记录 通话 打电话",
        "search_notes" to "便签 备忘录",
        "read_note" to "便签 读便签",
        "search_recordings" to "录音 通话录音",
        "search_recording_summaries" to "录音 录音摘要",
        "search_audio" to "音频 录音 声音",
        "search_bills" to "账单 消费",
        "summarize_bills" to "账单 汇总",
        "search_todos" to "待办 任务",
        "search_calendar_todos" to "待办 日程待办",
        "search_daily_events" to "日常 日程 行程",
        "search_flights" to "航班 机票",
        "search_hotels" to "酒店 宾馆",
        "search_trains" to "火车 高铁 车票",
        "search_personal_orders" to "订单 购物",
        "search_saved_places" to "收藏 地点 收藏夹",
        "search_downloads" to "下载 下载文件",
        "search_files" to "文件 查找文件",
        "search_media" to "媒体 图片 视频 相册",
        "search_clipboard_history" to "剪贴板历史 复制记录",
        "search_notification_history" to "通知 通知历史 消息",
        "recent_notifications" to "通知 最近通知",
        "search_memory_collections" to "记忆 收藏 摘录",
        "search_coloros_memories" to "记忆 便签 厂商便签",
        "search_coloros_notes" to "便签 厂商便签",
        "search_coloros_recordings" to "录音 厂商录音",
        "search_qq_chat_images" to "聊天图片 QQ",
        "search_wechat_chat_images" to "聊天图片 微信",
        "read_personal_item" to "个人数据 读取",
        "get_health_summary" to "健康 运动 步数",
        "semantic_search_media" to "相册 照片 图片 语义搜索 找图",
        "pickup_code" to "取件码 快递 取餐码",
        "pickup_rule" to "取件码 识别规则 快递规则",
        // 设备状态读取
        "app_usage_summary" to "应用使用 使用时长",
        "dumpsys_diag" to "诊断 dumpsys 系统状态",
        "get_current_location" to "定位 位置 经纬度",
        "get_device_environment" to "设备环境 运行环境",
        "get_device_state" to "设备状态",
        "get_display_state" to "屏幕状态 显示状态",
        "get_flashlight" to "手电筒 闪光灯",
        "get_hotspot" to "热点",
        "get_logcat" to "日志 logcat",
        "get_setting" to "设置项 读取设置",
        "get_sound_state" to "声音 音量状态",
        "list_active_timers" to "计时器 倒计时",
        "list_alarms" to "闹钟 闹钟列表",
        "list_installed_apps" to "应用列表 已安装应用",
        "recent_app_activity" to "最近应用 使用记录",
        "search_settings" to "设置 搜索设置",
        "wifi_credentials" to "无线 密码 网络",
        // Eta 自身与扩展
        "eta_get_settings" to "设置 读取设置",
        "eta_set_settings" to "设置 修改设置",
        "eta_manage_models" to "模型 模型管理",
        "eta_manage_subagents" to "子代理 子智能体",
        "eta_manage_history" to "历史 会话记录",
        "eta_configure_mcp" to "MCP 服务器",
        "eta_author_tool" to "配方 自定义工具 新建工具",
        "eta_list_recipes" to "配方 自定义工具 列表",
        "skills_inspect_github" to "技能 GitHub 查看",
        "skills_install_from_github" to "技能 安装 GitHub",
        "skills_install_local" to "技能 安装 本地",
        "memory_write" to "记忆 记住 写入记忆",
    )

    private val WORD_TERM = Regex("^[a-z0-9_]+$")
}

/**
 * `tools_search` 的 schema 与回执；与 [AgentToolGroupCatalog] 同一文件族，
 * 供 [AgentToolCatalog] 常驻下发、[io.github.mangi.eta.agent.tool.AgentLocalTools] 执行。
 */
internal object AgentToolSearchCatalog {
    const val SEARCH = "tools_search"

    /**
     * 只在「渐进档且非预设运行」（[searchEnabled]）且存在「开关允许、尚未打开」的
     * 延迟组时下发：预设运行没有可搜索对象，出现这个工具只会诱导模型空搜。
     * 与 tools_use_group 的枚举共用同一份 openable 集合。
     */
    fun appendTo(tools: JSONArray, openableGroupIds: List<String>, searchEnabled: Boolean = true) {
        if (!searchEnabled || openableGroupIds.isEmpty()) return
        tools.put(
            AgentToolSchema.function(
                name = SEARCH,
                description = "Search deferred tools by keyword and load the ones you need without " +
                    "opening their whole group. Query forms: \"select:tool_name,another_one\" for exact " +
                    "names; space-separated keywords (all must match; if nothing matches all of them, " +
                    "tools matching any keyword are ranked instead); \"+term\" always requires term in the " +
                    "tool name, description or search hints. Keywords may be English or the user's " +
                    "language. Regular expressions are not supported. A match loads the group that owns " +
                    "the tool; the result's `available` field tells you whether the tools are callable " +
                    "right now or from the next round, and includes their parameters when they fit.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "query",
                                JSONObject()
                                    .put("type", "string")
                                    .put(
                                        "description",
                                        "Keywords, \"+term\" required terms, or \"select:name1,name2\". " +
                                            "Use the group index summaries and tool purposes as vocabulary.",
                                    ),
                            )
                            .put(
                                "max_results",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Maximum matches to return (default 5, max 20)."),
                            ),
                    )
                    .put("required", JSONArray().put("query"))
                    .put("additionalProperties", false),
            ),
        )
    }

    /**
     * 命中回执。列出命中的工具与其所属组，并说明解锁语义：与 tools_use_group 相同的
     * 解锁闸门，但省掉了单独的打开轮次。
     *
     * [unlockedGroups] 是本次真正打开的组（闸门允许且此前未打开）；
     * [unavailableGroups] 是命中但被决策收窄/用户开关挡住的组，明确告知模型别再尝试。
     * [docs] 是按预算挑出的参数文档：放得下就随回执一起给，模型不必再为每个工具多付一轮
     * `tools_use_group(tool=...)`；放不下的只留名字，列入 `docs_omitted`。
     */
    fun result(
        hits: List<AgentToolSearch.Hit>,
        labels: Map<String, String>,
        unlockedGroups: Set<String>,
        unavailableGroups: Map<String, String>,
        /** true = 这些工具不在 `tools` 里，必须经 [AgentToolGroupCatalog.CALL] 调用。 */
        requiresToolCall: Boolean = false,
        /** 随回执下发的参数文档；null = 这次不带（原生语义下 schema 本来就在 `tools` 里）。 */
        docs: AgentToolDocsBudget.Selection? = null,
    ): String {
        val byGroup = hits.groupBy { it.groupId }
        val lines = JSONArray()
        byGroup.forEach { (groupId, groupHits) ->
            lines.put(
                JSONObject()
                    .put("group", groupId)
                    .put("group_label", labels[groupId] ?: groupId)
                    .put("matched_tools", JSONArray(groupHits.map { it.name })),
            )
        }
        val payload = JSONObject()
            .put("ok", true)
            .put("matches", lines)
            .put("available", if (requiresToolCall) "now" else "next_turn")
        if (requiresToolCall) {
            payload.put("call_via", AgentToolGroupCatalog.CALL)
        }
        val included = docs?.docs
        val withDocs = included != null && included.length() > 0
        if (withDocs) {
            payload.put("tool_docs", included)
            docs?.omitted?.takeIf { it.isNotEmpty() }?.let { payload.put("docs_omitted", JSONArray(it)) }
        }
        if (unlockedGroups.isNotEmpty()) {
            payload.put(
                "message",
                when {
                    requiresToolCall && withDocs ->
                        "Matched tools listed above; their groups are now loaded. Parameters for the " +
                            "tools in tool_docs are included: call them with `${AgentToolGroupCatalog.CALL}` " +
                            "({name, arguments}) right now, filling every key in parameters.required. " +
                            "Tools listed in docs_omitted have no parameters here: read them with " +
                            "tools_use_group (same group plus `tool`, names comma-separated) before " +
                            "calling. Call only the listed names."
                    requiresToolCall ->
                        "Matched tools listed above; their groups are now loaded. Their parameters are not " +
                            "in this receipt: read the ones you need with tools_use_group (same group plus " +
                            "`tool`, names comma-separated), then call them with " +
                            "`${AgentToolGroupCatalog.CALL}` ({name, arguments}). Call only the listed names."
                    else ->
                        "Matched tools listed above. Their groups are now opened; the tools are available " +
                            "from the next round onward and are not part of the request you are answering " +
                            "right now. Call only these names."
                },
            )
        } else {
            payload.put(
                "message",
                "Matched tools listed above, but none of their groups can be opened in this run " +
                    "(closed in settings or narrowed by the decision model). Do not call them.",
            )
        }
        if (unavailableGroups.isNotEmpty()) {
            payload.put(
                "unavailable_groups",
                JSONObject(unavailableGroups.mapValues { it.value }),
            )
        }
        return payload.toString()
    }

    /**
     * 命中回执不含文档时的体积，供 [AgentToolDocsBudget.roomFor] 反推文档预算。
     *
     * 复用 [result] 是为了形状只有这一份真相。`max_results` 允许到 20 条命中，
     * 光 matches 数组就能占上千字符，只按文档自身预算计会连回执一起撞上历史上限被截断。
     */
    fun receiptCharsWithoutDocs(
        hits: List<AgentToolSearch.Hit>,
        labels: Map<String, String>,
        unlockedGroups: Set<String>,
        unavailableGroups: Map<String, String>,
        requiresToolCall: Boolean = false,
    ): Int = result(hits, labels, unlockedGroups, unavailableGroups, requiresToolCall).length

    fun noMatches(
        query: String,
        knownGroups: List<String>,
        /** 本轮不可用的 MCP server：server 名 → 原因。让模型知道“搜不到”不是关键词问题。 */
        unavailableServers: Map<String, String> = emptyMap(),
        /**
         * 组级兜底：按组摘要/组名/预开关键词匹配出来的组。
         *
         * 工具名与描述都是英文，中文关键词可能一个工具都命中不了；给出「可能相关的组」
         * 能让模型改用 tools_use_group 打开整组，而不是直接放弃。只给建议，不解锁任何组。
         */
        suggestedGroups: List<String> = emptyList(),
    ): String {
        val payload = JSONObject()
            .put("ok", false)
            .put("code", "NO_MATCHING_TOOLS")
            .put("query", query)
            .put("available_groups", JSONArray(knownGroups.sorted()))
            .put(
                "message",
                if (suggestedGroups.isEmpty()) {
                    "No matching deferred tools found. Tools already available in this round are not " +
                        "searchable here and need no loading. Check spelling, try broader keywords, or " +
                        "open a whole group with tools_use_group if you know which one you need."
                } else {
                    "No matching deferred tools found, but these groups look related to the query: " +
                        suggestedGroups.joinToString(", ") + ". Open one with tools_use_group if it fits, " +
                        "or retry with the English tool names from the group index."
                },
            )
        if (suggestedGroups.isNotEmpty()) {
            payload.put("suggested_groups", JSONArray(suggestedGroups))
        }
        if (unavailableServers.isNotEmpty()) {
            payload.put("unavailable_servers", JSONObject(unavailableServers))
        }
        return payload.toString()
    }

    fun invalidQuery(): String = JSONObject()
        .put("ok", false)
        .put("code", "INVALID_ARGUMENT")
        .put("message", "query must be a non-empty string.")
        .toString()
}
