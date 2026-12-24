package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemotePrompt
import io.github.mangi.eta.agent.remote.RemotePromptAction
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * HAPI 审批：`agentState.requests` ⇄ 界面上的确认卡。
 *
 * 三件事都收在这里，因为它们互相咬合，拆开就没人对得上：
 *
 * 1. **挑哪一条**。HAPI 允许一次积压多条待审批（并行工具、多客户端），而 ETA 的界面
 *    只有一张卡。按 hub 自己的口径取最早的那条（`createdAt` 升序、同刻按 id），
 *    这样两边看到的「第一条」永远是同一条。
 * 2. **给哪些按钮**。回复体的形状由 **flavor** 决定：Claude 系认 `allowTools`（工具
 *    白名单，可带参数，如 `Bash(ls -la)`），Codex 系认 `decision`（`approved` /
 *    `approved_for_session`），其余 flavor 只认「允许 / 拒绝」。给一个实际不生效的
 *    「始终允许」比不给更坏——用户会以为点过了。
 * 3. **提交什么**。`id` 必须是 `agentState.requests` 的**键**（requestId），不是工具卡上的
 *    `toolCallId`——hub 拿前者查表，拿后者一定 404。
 */
internal object HapiApproval {

    /** 三个动作的稳定值。界面按 [RemotePromptAction.value] 回传，不解析标签。 */
    const val ALLOW = "allow"
    const val ALWAYS = "always"
    const val DENY = "deny"

    /**
     * 需要**用户填答案**的工具。HAPI 用 `answers` 回它们（键是问题文本），
     * 而线上结构里没有选项与字段名的权威来源，手机端不猜：只提醒去电脑上回答。
     *
     * 注意这里**不含**计划模式三兄弟：`ExitPlanMode` / `CursorCreatePlan` 虽然是
     * input 类（通知口径），回复仍是 approve/deny，可以正常上按钮。
     */
    private val QUESTION_TOOLS = setOf(
        "request_user_input",
        "AskUserQuestion",
        "ask_user_question",
        "CursorAskQuestion",
        "cursor_ask_question",
    )

    private val PLAN_TOOLS = setOf("CursorCreatePlan", "ExitPlanMode", "exit_plan_mode")

    private const val STYLE_ALLOW_TOOLS = "allowTools"
    private const val STYLE_DECISION = "decision"
    private const val STYLE_GENERIC = "generic"

    /** hub 里 `permissionReplyStyle` 为 `decision` 的 flavor（其余算 generic）。 */
    private val DECISION_FLAVORS = setOf(
        "codex",
        "copilot",
        "cursor",
        "gemini",
        "grok",
        "grok build",
        "kimi",
        "opencode",
    )

    /** 挑字段时优先看的键：不同工具真正值得让人看一眼的东西就这几个。 */
    private val DETAIL_KEYS = listOf(
        "command", "cmd", "file_path", "path", "notebook_path", "url", "pattern",
        "query", "description", "prompt", "title", "name",
    )

    // ─── 投影：requests → 一张卡 ─────────────────────────────────────────────

    /**
     * 把待审批请求投影成确认卡。
     *
     * 返回 null 的两种情况不同：没有待审批，或者只有**要填答案**的请求（那种卡我们
     * 画不出来，交给 [questionNote] 用提示语说明）。
     */
    fun prompt(flavor: String?, requests: Map<String, HapiPermissionRequest>): RemotePrompt? {
        val (id, request) = firstPending(requests) ?: return null
        if (isQuestion(request.tool)) return null
        return RemotePrompt(
            id = id,
            question = question(id, request),
            actions = actionsFor(flavor, request.tool),
        )
    }

    /**
     * 「这条需要你回答，去电脑上」——只对 [QUESTION_TOOLS] 非空。
     *
     * 用提示语而不是确认卡：卡上会给输入框（`allowOther`），而 `answers` 的键名没有
     * 权威来源，让用户在里面打字只会产生一个静默失效的答案。
     */
    fun questionNote(requests: Map<String, HapiPermissionRequest>): HapiQuestionNote? {
        val (id, request) = firstPending(requests) ?: return null
        if (!isQuestion(request.tool)) return null
        return HapiQuestionNote(
            requestId = id,
            text = "${bareTool(request.tool)} 在等你回答，请在电脑上处理",
        )
    }

    /**
     * 最早的那条。
     *
     * `createdAt` 缺失时排到最后（hub 用「当前时间」兜底，效果一样）：缺时间戳的多是
     * 老版本 agent，把它们顶到最前面会让真正新来的确认排在后面。
     */
    private fun firstPending(
        requests: Map<String, HapiPermissionRequest>,
    ): Pair<String, HapiPermissionRequest>? = requests.entries
        .sortedWith(
            compareBy<Map.Entry<String, HapiPermissionRequest>> { it.value.createdAt ?: Long.MAX_VALUE }
                .thenBy { it.key },
        )
        .firstOrNull()
        ?.let { it.key to it.value }

    private fun actionsFor(flavor: String?, tool: String): List<RemotePromptAction> {
        val allow = RemotePromptAction("允许", ALLOW)
        val deny = RemotePromptAction("拒绝", DENY)
        // 计划模式下没有「始终」这回事：退出计划是一次性的决定，不是一条工具策略。
        if (isPlan(tool) || styleOf(flavor, tool) == STYLE_GENERIC) return listOf(allow, deny)
        val always = when (styleOf(flavor, tool)) {
            STYLE_ALLOW_TOOLS -> RemotePromptAction("始终允许该工具", ALWAYS)
            else -> RemotePromptAction("本会话始终允许", ALWAYS)
        }
        return listOf(allow, always, deny)
    }

    // ─── 回复：value → 请求体 ────────────────────────────────────────────────

    /**
     * 一个动作 → 该发到哪个端点、带什么体。
     *
     * 返回 null 表示「这个值在这张卡上不成立」：界面只可能回传我们给过的值，
     * 出现别的就是状态过期（比如卡片还停在旧会话上），此时宁可不发也不要猜一个动作。
     */
    fun reply(
        flavor: String?,
        tool: String,
        arguments: JsonElement?,
        value: String?,
    ): HapiPermissionReply? = when (value) {
        // 「允许一次」就是空体：hub 的默认语义，也是它自家界面主按钮的做法。
        ALLOW -> HapiPermissionReply(approve = true, body = JsonObject(emptyMap()))
        DENY -> HapiPermissionReply(approve = false, body = JsonObject(emptyMap()))
        ALWAYS ->
            if (isPlan(tool) || styleOf(flavor, tool) == STYLE_GENERIC) null
            else HapiPermissionReply(approve = true, body = alwaysBody(flavor, tool, arguments))
        else -> null
    }

    private fun alwaysBody(flavor: String?, tool: String, arguments: JsonElement?): JsonObject =
        when (styleOf(flavor, tool)) {
            // Claude 系：「始终」是**工具级白名单**，带上参数才能精确到这一条命令。
            STYLE_ALLOW_TOOLS -> buildJsonObject {
                putJsonArray("allowTools") {
                    add(JsonPrimitive(toolPattern(tool, arguments)))
                }
            }
            // Codex 系：`approved_for_session` 是它自己的会话级决定。
            else -> buildJsonObject { put("decision", JsonPrimitive(APPROVED_FOR_SESSION)) }
        }

    /**
     * Claude 的白名单条目：Bash 精确到命令（`Bash(ls -la)`），其余就是工具名。
     *
     * 这条规则抄自 hub 自己的界面，不是我们发明的：它也是这么拼的。
     */
    private fun toolPattern(tool: String, arguments: JsonElement?): String {
        val bare = bareTool(tool)
        if (!bare.equals("Bash", ignoreCase = true)) return bare
        val command = (arguments as? JsonObject)
            ?.let { it.scalar("command") ?: it.scalar("cmd") }
            ?.takeIf { it.isNotBlank() }
            ?: return bare
        return "Bash($command)"
    }

    // ─── 文案 ────────────────────────────────────────────────────────────────

    private fun question(id: String, request: HapiPermissionRequest): String {
        val tool = bareTool(request.tool).ifBlank { id.take(8) }
        if (isPlan(request.tool)) return "$tool 请求退出计划模式并开始执行"
        val detail = detailOf(tool, request.arguments)
        return if (detail == null) "$tool 请求执行" else "$tool 请求执行：$detail"
    }

    /**
     * 一句能让人判断「要不要点允许」的摘要。
     *
     * 按工具挑字段（Bash 看命令、编辑类看路径、抓取看 URL），挑不到就把入参里几个短
     * 标量拼出来；都不行就退回整段 JSON 的截断。**永远不返回空串**——一个只剩工具名
     * 的确认卡等于让人闭着眼睛点允许。
     */
    private fun detailOf(tool: String, arguments: JsonElement?): String? {
        if (arguments == null || arguments is JsonNull) return null
        val obj = arguments as? JsonObject
            ?: return truncate(arguments.toString(), DETAIL_MAX_CHARS)
        // 空入参（某些工具确实没有）不如什么都不说：`{}` 出现在确认卡上只是噪音。
        if (obj.isEmpty()) return null
        val preferred = when (tool.lowercase()) {
            "bash", "shell", "run_command" -> listOf("command", "cmd")
            "edit", "multiedit", "write", "notebookedit", "read" -> listOf("file_path", "path", "notebook_path")
            "webfetch", "fetch", "web_search" -> listOf("url", "query")
            "glob", "grep", "search" -> listOf("pattern", "query")
            else -> emptyList()
        }
        (preferred + DETAIL_KEYS).forEach { key ->
            obj.scalar(key)?.takeIf { it.isNotBlank() }?.let { return truncate(it, DETAIL_MAX_CHARS) }
        }
        // 没有命中任何已知键：拼几个短标量，比整段 JSON 好读，也不会把 base64 搬上来。
        val summary = obj.entries
            .mapNotNull { (key, value) ->
                val text = (value as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                if (text.isBlank() || text.length > DETAIL_FIELD_MAX_CHARS) null else "$key: $text"
            }
            .joinToString("、")
        if (summary.isNotBlank()) return truncate(summary, DETAIL_MAX_CHARS)
        return truncate(obj.toString(), DETAIL_MAX_CHARS)
    }

    // ─── 小工具 ──────────────────────────────────────────────────────────────

    private fun styleOf(flavor: String?, tool: String): String {
        val bare = bareTool(tool)
        // hub 的 `decisionToolNamePrefix`：Codex 的工具不管会话是什么 flavor 都按 decision 回。
        if (bare.startsWith("Codex")) return STYLE_DECISION
        val key = flavor?.trim()?.lowercase().orEmpty()
        return when {
            key == "claude" -> STYLE_ALLOW_TOOLS
            key in DECISION_FLAVORS -> STYLE_DECISION
            else -> STYLE_GENERIC
        }
    }

    fun isQuestion(tool: String): Boolean = bareTool(tool) in QUESTION_TOOLS

    fun isPlan(tool: String): Boolean = bareTool(tool) in PLAN_TOOLS

    /** 去掉 `functions.` 前缀：Claude 的某些工具在线上带命名空间，按裸名判定。 */
    private fun bareTool(tool: String): String =
        tool.removePrefix("functions.").trim()

    private fun JsonObject.scalar(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun truncate(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max - 1).trimEnd() + "…"

    private const val APPROVED_FOR_SESSION = "approved_for_session"
    private const val DETAIL_MAX_CHARS = 240
    private const val DETAIL_FIELD_MAX_CHARS = 60
}

/**
 * 一次审批回复：发到 `approve` 还是 `deny`，以及请求体。
 *
 * [body] 用 [JsonObject] 而不是字符串：调用方直接 `toString()` 发出去，
 * 测试也能断言结构，不用比字符串顺序。
 */
internal data class HapiPermissionReply(
    val approve: Boolean,
    val body: JsonObject,
)

/** 一条「去电脑上回答」的提醒；[requestId] 用来做一次性去重。 */
internal data class HapiQuestionNote(
    val requestId: String,
    val text: String,
)
