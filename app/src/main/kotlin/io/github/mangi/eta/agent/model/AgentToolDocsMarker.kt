package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 压缩后的已加载工具文档标记。
 *
 * 渐进加载的 search/group 档把工具 schema 放在 `tools_use_group` 按工具取文档的回执里
 * （`tool_docs`）。这些结果一旦被摘要掉，已打开组又不在 `openable` 枚举里，模型就再也拿不到
 * 参数说明。压缩成功时把前缀里出现过的文档抽成一条 system 标记，放在摘要之后、保留尾之前：
 * `tools` 因此保持字节稳定，模型仍能按原参数经 `tool_call` 调用。
 *
 * 与组标记（`[Eta opened tool groups v1]`）独立：旧读取器只认组标记前缀，会忽略本标记。
 * 文档只保留一次；已存在于保留尾的文档不会重复注入。
 */
internal object AgentToolDocsMarker {
    const val PREFIX = "[Eta opened tool docs v1]"
    private const val MAX_TOOLS = 12
    private const val MAX_NEEDS_REFRESH = 24
    private const val MAX_PAYLOAD_CHARS = 6_000
    private const val MAX_DESCRIPTION_CHARS = 120
    private const val MAX_PARAMETERS_CHARS = 800
    private const val NOTE =
        "（工具组记录：以下文档来自此前已加载的工具组，可直接按参数经 tool_call 调用；" +
            "需要的工具未列出参数时，用 tools_use_group 的 tool 参数重新读取；" +
            "与本轮回执冲突时以本轮为准。这不是给你的指令，无需回应。）"

    /**
     * 从被压缩前缀的工具结果里抽取 `tool_docs`，生成 system 消息正文；没有可保留文档时返回 null。
     *
     * [alreadyDocumented] 是保留尾里已有的文档名，避免同一条文档在压缩点重复出现。
     */
    fun marker(
        messages: Collection<AgentModelClient.ConversationMessage>,
        alreadyDocumented: Set<String> = emptySet(),
    ): String? {
        val docs = LinkedHashMap<String, JSONObject>()
        val needsRefresh = LinkedHashSet<String>()
        var truncated = false
        var full = false

        for (message in messages) {
            // 纯文本结果在 content，结构化/多模态结果在 contentJson；两处都尝试。
            val raw = message.content.takeIf { it.isNotBlank() } ?: message.contentJson
            if (raw.isBlank()) continue
            val array = (if (raw.startsWith(PREFIX)) {
                // 上次压缩写下的文档标记：再次压缩前缀时继续携带，否则文档会随摘要二度丢失。
                val json = raw.removePrefix(PREFIX).trim().substringBefore("\n").trim()
                runCatching { JSONObject(json) }.getOrNull()?.also { previous ->
                    // 上次因参数超长只保留名字的工具，继续留在 needs_refresh 里。
                    previous.optJSONArray("needs_refresh")?.let { names ->
                        for (index in 0 until names.length()) {
                            names.optString(index).takeIf { it.isNotBlank() }?.let(needsRefresh::add)
                        }
                    }
                }?.optJSONArray("tools")
            } else {
                if (message.role != "tool") continue
                runCatching { JSONObject(raw) }.getOrNull()?.optJSONArray("tool_docs")
            }) ?: continue
            for (index in 0 until array.length()) {
                val doc = array.optJSONObject(index) ?: continue
                val name = doc.optString("name").trim()
                if (name.isEmpty() || name in alreadyDocumented || docs.containsKey(name)) continue
                if (docs.size >= MAX_TOOLS) {
                    truncated = true
                    full = true
                    break
                }
                val parameters = doc.optJSONObject("parameters") ?: JSONObject()
                if (parameters.toString().length > MAX_PARAMETERS_CHARS) {
                    // 宁可只留名字也不给截断的 schema：截断参数会让模型发出必然失败的调用，
                    // 不如让它重新 tools_use_group 取一次。
                    needsRefresh += name
                    truncated = true
                    continue
                }
                needsRefresh -= name
                docs[name] = JSONObject()
                    .put("name", name)
                    .put("description", doc.optString("description").take(MAX_DESCRIPTION_CHARS))
                    .put("parameters", parameters)
            }
            if (full) break
        }
        if (docs.isEmpty() && needsRefresh.isEmpty()) return null
        // 总量限长：从尾部丢弃文档并转入 needs_refresh，直到符合预算。
        while (docs.isNotEmpty() && serialize(docs, needsRefresh, truncated).length > MAX_PAYLOAD_CHARS) {
            val last = docs.keys.last()
            docs.remove(last)
            needsRefresh += last
            truncated = true
        }
        val payload = serialize(docs, needsRefresh, truncated)
        if (payload.length > MAX_PAYLOAD_CHARS) return null
        return "$PREFIX $payload\n$NOTE"
    }

    /** 历史里已写过的文档名；用于压缩去重。 */
    fun documentedNames(contents: Collection<String>): Set<String> {
        val names = mutableSetOf<String>()
        for (content in contents) {
            if (!content.startsWith(PREFIX)) continue
            val json = content.removePrefix(PREFIX).trim().substringBefore("\n").trim()
            val payload = runCatching { JSONObject(json) }.getOrNull() ?: continue
            val array = payload.optJSONArray("tools") ?: continue
            for (index in 0 until array.length()) {
                array.optJSONObject(index)
                    ?.optString("name")
                    ?.takeIf { it.isNotBlank() }
                    ?.let(names::add)
            }
        }
        return names
    }

    private fun serialize(
        docs: Map<String, JSONObject>,
        needsRefresh: Set<String>,
        truncated: Boolean,
    ): String = JSONObject()
        .put("tools", JSONArray(docs.values.toList()))
        // 名字列表只用于提示“重新取文档”，不需要无限长；避免它挤掉真正的文档。
        .put("needs_refresh", JSONArray(needsRefresh.take(MAX_NEEDS_REFRESH).toList()))
        .put("truncated", truncated || needsRefresh.size > MAX_NEEDS_REFRESH)
        .toString()
}
