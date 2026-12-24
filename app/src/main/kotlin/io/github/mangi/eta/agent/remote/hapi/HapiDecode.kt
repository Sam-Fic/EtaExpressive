package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemoteContextUsage
import io.github.mangi.eta.agent.remote.RemotePart
import io.github.mangi.eta.agent.remote.RemoteTurn
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * HAPI 消息流 → 归一化转录本。
 *
 * ## 为什么是「整批重算」而不是增量折叠
 *
 * HAPI **没有逐字 token 流**：实测 33 条消息 = 33 帧，每条消息只推一次、整条覆盖
 * （见 `docs/HAPI_REMOTE_PLAN.md` §10.6）。所以这里不做前缀 diff、也不维护
 * 「live turn」，每次拿到新消息就按 [HapiMessage] 全序重算一遍 [turns]。
 * 一次性重算的代价是一轮对话几十条消息的纯对象映射，远低于一处增量状态机写错
 * 之后要调的 bug 量；而「重算」天然幂等，断线补拉与实时帧走同一条路径。
 *
 * ## 分派规则
 *
 * | 消息 | 归一化 |
 * |---|---|
 * | `role=user` + `type=text` | `RemoteTurn(role=user)` |
 * | `type=event`（`[Pi info] …` 这类 agent 侧系统提示） | `RemoteTurn(role=system)`，走通知气泡 |
 * | `codex` / `type=reasoning` | `RemotePart.Thinking(done=true)` |
 * | `codex` / `type=tool-call` | `RemotePart.Tool`，结果由同 `callId` 的 `tool-call-result` 回填 |
 * | `codex` / `type=tool-call-result` | **不单独成行**，只作为上面那个工具的结果 |
 * | `codex` / `type=token_count` | **不是对话内容**，只取来算上下文占用，不产生气泡 |
 * | 其它（含未知新类型） | 字符串化兜底，不抛异常 |
 *
 * 最后一条是硬要求：上游加一个 `data.type` 就抛异常的话，人家升级那天 ETA 的
 * 远程页会直接白屏，而用户在手机上完全无从判断。
 */
internal object HapiDecode {

    // ─── 两套 role 词汇，不能混用 ───────────────────────────────────────────
    //
    // 线上是 HAPI 的 `user` / `agent`；归一化输出必须是界面词汇表的
    // `user` / `assistant` / `system`。这两套里 `agent` ≠ `assistant`，
    // 混用的后果是**助手回复整段不显示**：`RemoteMessageMapper` 的 `when (role)`
    // 只认后面那三个，`"agent"` 会落进 `else -> Unit` 被静默丢掉。

    /** HAPI 线上 role。 */
    const val WIRE_ROLE_USER = "user"
    const val WIRE_ROLE_AGENT = "agent"

    /** 归一化输出 role：界面词汇表（`RemoteMessageMapper` 只认这三个）。 */
    const val ROLE_USER = "user"
    const val ROLE_ASSISTANT = "assistant"

    /**
     * 归一化后的通知行。HAPI 没有这个 role——它对应 `event` 内容族
     * （agent 侧系统提示），映射到 UI 侧的通知气泡。
     */
    const val ROLE_SYSTEM = "system"

    private const val TYPE_TEXT = "text"
    private const val TYPE_EVENT = "event"
    private const val TYPE_CODEX = "codex"

    /**
     * 全序：`(invokedAt ?? createdAt, seq, id)`。
     *
     * **不能信数组返回顺序**：实测 `seq` 会跳号（1,3,2,5,6,7,8,10,…），数组顺序也不等于
     * `seq` 顺序。`seq` 是「入表顺序」，`invokedAt` 才是「实际发生顺序」，排队消息与
     * `scheduledAt` 提前入表时两者会打架，所以时间戳优先、`seq` 只在同一时刻内定序，
     * 最后用 `id` 兜底成全序——没有全序的 `sortedWith` 在重连重排时会让气泡跳位。
     */
    val ORDER: Comparator<HapiMessage> =
        compareBy<HapiMessage>({ it.sortAt }, { it.seq }, { it.id })

    fun ordered(messages: Collection<HapiMessage>): List<HapiMessage> = messages.sortedWith(ORDER)

    /**
     * 整批重算转录本。[ordered] 必须是 [ordered] 的输出（或任何已按 [ORDER] 排好的序列）。
     *
     * 连续的 `agent` 消息合并成**同一个** assistant 回合：HAPI 把一次回答拆成
     * reasoning / tool-call / tool-call-result 若干条独立消息，界面要看到的是一个
     * 回合。用户消息与 `event` 通知都会切断分组。
     */
    fun turns(ordered: List<HapiMessage>): List<RemoteTurn> {
        val results = collectToolResults(ordered)
        val turns = ArrayList<RemoteTurn>()
        var parts = ArrayList<RemotePart>()
        var partsAt: Long? = null

        fun flush() {
            if (parts.isEmpty()) return
            turns += RemoteTurn(role = ROLE_ASSISTANT, parts = parts, ts = partsAt)
            parts = ArrayList()
            partsAt = null
        }

        for (message in ordered) {
            val envelope = message.content ?: continue
            val payload = envelope.content ?: continue
            val type = payload.str("type") ?: continue
            val at = message.sortAt.takeIf { it > 0L }

            when (envelope.role) {
                WIRE_ROLE_USER -> {
                    flush()
                    turns += if (type == TYPE_TEXT) {
                        RemoteTurn(role = ROLE_USER, text = payload.str("text").orEmpty(), ts = at)
                    } else {
                        // 用户侧也出现了没见过的载荷：当成通知说出来，别静默丢掉。
                        note(at, stringify(payload))
                    }
                }

                WIRE_ROLE_AGENT -> when (type) {
                    TYPE_EVENT -> {
                        flush()
                        turns += note(at, payload.eventText())
                    }

                    TYPE_CODEX -> {
                        val part = payload.codexPart(at, results) ?: continue
                        if (partsAt == null) partsAt = at
                        parts += part
                    }

                    TYPE_TEXT -> {
                        if (partsAt == null) partsAt = at
                        parts += RemotePart.Text(payload.str("text").orEmpty())
                    }

                    // 未知内容族：这一条可能是 agent 的正式回答，宁可显示成通知也不能吞。
                    else -> {
                        flush()
                        turns += note(at, stringify(payload))
                    }
                }

                else -> {
                    flush()
                    turns += note(at, stringify(payload))
                }
            }
        }
        flush()
        return turns
    }

    /**
     * 快照要用的完整转录本：已落位的消息 + 还没落位的乐观行。
     *
     * 合成一个函数而不是在适配器里拼字符串，是为了让「对账前后不会多一个气泡」
     * 这件事能被单测直接钉住（见 `HapiOutboxTest`）。
     */
    fun transcript(
        ordered: List<HapiMessage>,
        pending: List<HapiOutbox.Entry>,
    ): List<RemoteTurn> = turns(ordered) + pendingTurns(pending)

    /**
     * 已发出、还没在消息流里落位的用户消息 → 转录本末尾的乐观行。
     *
     * 必须并进**快照**而不是单独发一条增量：界面收到快照是整份重建，
     * 只发一次 `UserMessageEcho` 的话，下一条别人的消息到达时那个气泡就没了。
     */
    fun pendingTurns(pending: List<HapiOutbox.Entry>): List<RemoteTurn> =
        pending.map { entry ->
            RemoteTurn(
                role = ROLE_USER,
                // 只有附件没有文字时 text 是空串：界面按「图片气泡」画，不按空气泡。
                text = entry.text.takeIf { it.isNotBlank() },
                attachments = entry.attachments,
                ts = entry.at.takeIf { it > 0L },
            )
        }

    /**
     * 最近一条 `token_count` 的上下文占用。
     *
     * `token_count` 不接受为对话内容（否则每回合多出好几个空气泡），但它是唯一可靠的
     * 上下文信号：`contextTokens` 是当前上下文长度，`modelContextWindow` 是窗口大小。
     * 取**最后一条**——它代表最近一次推理之后的真实占用。
     */
    fun contextUsage(ordered: List<HapiMessage>): RemoteContextUsage? {
        for (index in ordered.indices.reversed()) {
            val data = ordered[index].codexData() ?: continue
            if (data.str("type") != "token_count") continue
            val info = data.obj("info") ?: continue
            val tokens = info["contextTokens"]?.jsonPrimitive?.intOrNull ?: continue
            val window = info["modelContextWindow"]?.jsonPrimitive?.intOrNull
            return RemoteContextUsage(
                tokens = tokens,
                contextWindow = window,
                percent = if (window != null && window > 0) tokens * 100.0 / window else null,
            )
        }
        return null
    }

    /**
     * 是否还有工具在飞。
     *
     * HAPI 的 `session.thinking` 只在模型推理期为真，工具执行期间可能为假；只看它会让
     * 工具跑着的几秒里转圈消失。这里补一个「有 tool-call 没等到 tool-call-result」的判断，
     * 两者取或才是「这一轮还没完」。
     */
    fun hasUnfinishedTool(ordered: List<HapiMessage>): Boolean {
        val results = collectToolResults(ordered)
        return ordered.any { message ->
            val data = message.codexData() ?: return@any false
            if (data.str("type") != "tool-call") return@any false
            data.str("callId") !in results
        }
    }

    // ─── 内容族 ────────────────────────────────────────────────────────────────

    /**
     * `codex` 族的一条 → 一个 part。返回 null 表示这条消息不该出现在界面上
     * （`tool-call-result` 已被折叠进对应工具，`token_count` 不是内容）。
     */
    private fun JsonObject.codexPart(
        at: Long?,
        results: Map<String, ToolResult>,
    ): RemotePart? {
        val data = obj("data") ?: return RemotePart.Text(stringify(this))
        return when (data.str("type")) {
            "reasoning" -> RemotePart.Thinking(
                text = data.str("message") ?: data.str("text") ?: stringify(data),
                // 没有 token 流，reasoning 到达时就已经是完整一条。
                done = true,
            )

            "tool-call" -> {
                val callId = data.str("callId").orEmpty()
                val result = results[callId]
                RemotePart.Tool(
                    toolCallId = callId,
                    toolName = data.str("name").orEmpty(),
                    argsJson = data["input"]?.let(::stringify),
                    resultJson = result?.output,
                    isError = result?.isError ?: false,
                    // `status` 缺失时不能当成已完成：宁可多转一会儿圈，也不要把在飞的
                    // 工具画成已结束——后者会让人以为结果就是空。
                    done = result != null ||
                        data.str("status").let { it != null && it != "in_progress" },
                    elapsedMs = elapsedBetween(at, result?.at),
                )
            }

            // 结果已回填到对应 tool-call；单独一行会是重复的气泡。
            "tool-call-result" -> null
            // 账单，不是内容。
            "token_count" -> null

            // 有的 agent（claude / codex）把正文也放在 codex 族里。
            TYPE_TEXT, "message" -> RemotePart.Text(data.str("text") ?: data.str("message").orEmpty())

            // 未知子类型（含上游新增的）与缺失 type：字符串化兜底。
            else -> RemotePart.Text(stringify(data))
        }
    }

    /**
     * `event` 族：agent 侧系统提示。
     *
     * 实测形状是 `data: { type: "message", message: "[Pi warning] …" }`。这类内容对
     * 排查很有用（比如「node 版本不对，hook 起不来」），所以显示成通知行而不是丢掉。
     */
    private fun JsonObject.eventText(): String {
        val data = obj("data")
        val text = data?.str("message") ?: data?.str("text")
        if (text != null) return text
        val kind = data?.str("type")
        return if (kind != null) "[$kind] ${stringify(data)}" else stringify(this)
    }

    /** 一次工具的结果，按 `callId` 索引。 */
    private class ToolResult(
        val output: String?,
        val isError: Boolean,
        val at: Long?,
    )

    private fun collectToolResults(ordered: List<HapiMessage>): Map<String, ToolResult> {
        val out = HashMap<String, ToolResult>()
        for (message in ordered) {
            val data = message.codexData() ?: continue
            if (data.str("type") != "tool-call-result") continue
            val callId = data.str("callId") ?: continue
            out[callId] = ToolResult(
                // 实测 output 是字符串；换成对象也算字符串化，不丢内容。
                output = data["output"]?.let(::stringify),
                isError = data.bool("is_error") == true,
                at = message.sortAt.takeIf { it > 0L },
            )
        }
        return out
    }

    // ─── 小工具 ────────────────────────────────────────────────────────────────

    private fun HapiMessage.codexData(): JsonObject? {
        val payload = content?.content ?: return null
        if (payload.str("type") != TYPE_CODEX) return null
        return payload.obj("data")
    }

    private fun note(at: Long?, text: String): RemoteTurn =
        RemoteTurn(role = ROLE_SYSTEM, text = text, ts = at)

    private fun elapsedBetween(from: Long?, to: Long?): Long? {
        if (from == null || to == null) return null
        return (to - from).coerceAtLeast(0L)
    }

    /** JSON → 文本。字符串原样返回（去掉引号），对象/数组给紧凑 JSON。 */
    private fun stringify(element: JsonElement): String = when (element) {
        is JsonNull -> ""
        is JsonPrimitive -> element.contentOrNull ?: element.content
        else -> element.toString()
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
}
