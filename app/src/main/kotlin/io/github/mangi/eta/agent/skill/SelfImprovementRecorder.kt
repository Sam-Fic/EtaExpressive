package io.github.mangi.eta.agent.skill

import io.github.mangi.eta.agent.model.AgentModelClient
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * self-improving-agent 的运行时底座。
 *
 * 只补「记现象」这一半：工具回执失败时自动往技能数据目录的 `ERRORS.md` 追加一条，
 * 并在每轮系统提示里附上最近若干条摘录。纠正规则、可复用做法与记忆晋升仍由模型按
 * SKILL.md 自己完成——本类不替模型下结论。
 *
 * 去重：同一 run 内按「工具 + 错误码 + 报错」去重，跨 run 再对日志里已有的同一条现象去重，
 * 避免反复出现的同一个失败把其它记录挤出去。
 *
 * 安全边界：只记工具名、错误码与报错首行，**不记工具参数**（参数可能带密钥）；
 * 标记为敏感的回执整条跳过；报错文本先做一次常见凭据脱敏再落盘。
 */
internal class SelfImprovementRecorder private constructor(
    private val logFile: File,
) {
    private val lock = Any()
    /** 本 run 已记过的「工具 + 错误码 + 报错」组合，重复失败不重复写。 */
    private val recorded = mutableSetOf<String>()
    private var hintsDelivered = 0

    /**
     * 装饰真实执行器：结果原样透传，只有失败回执会被追加记录并（有限次）挂上提示。
     * 取消与异常语义完全沿用内层执行器；记录器只是旁路，自身任何意外都不允许改变结果或让调用失败。
     */
    fun decorate(inner: AgentModelClient.ToolExecutor): AgentModelClient.ToolExecutor =
        AgentModelClient.ToolExecutor { call ->
            val result = inner.execute(call)
            runCatching { observe(call, result) }.getOrDefault(result)
        }

    /** 最近若干条记录的摘录；没有日志或读失败时返回空串，调用方按「无历史」处理。 */
    fun learningsExcerpt(maxChars: Int = MAX_EXCERPT_CHARS): String {
        val text = synchronized(lock) { readBounded() } ?: return ""
        val entries = splitEntries(text).filter { it.startsWith(ENTRY_PREFIX) }
        if (entries.isEmpty()) return ""
        val kept = ArrayList<String>()
        var size = 0
        for (entry in entries.asReversed()) {
            if (kept.isNotEmpty() && size + entry.length > maxChars) break
            kept += entry.trimEnd()
            size += entry.length
        }
        return kept.asReversed().joinToString("\n")
    }

    private fun observe(
        call: AgentModelClient.ToolCall,
        result: AgentModelClient.ToolResult,
    ): AgentModelClient.ToolResult {
        if (result.sensitive) return result
        if (SKIPPED_TOOL_PREFIXES.any { call.name.startsWith(it) }) return result
        val failure = failureOf(result.content) ?: return result
        val recordedNow = record(call.name, failure)
        if (!recordedNow) return result
        val hint = synchronized(lock) {
            if (hintsDelivered >= MAX_HINTS) null else { hintsDelivered++; HINT_TEXT }
        } ?: return result
        val merged = runCatching { JSONObject(result.content).put(HINT_KEY, hint).toString() }
            .getOrNull() ?: return result
        return result.copy(content = merged)
    }

    /** 只认显式 `{"ok": false}` 回执；解析不出的纯文本结果一律不判失败，避免误记。 */
    private fun failureOf(content: String): Failure? {
        val json = runCatching { JSONObject(content) }.getOrNull() ?: return null
        if (!json.has("ok") || json.optBoolean("ok", true)) return null
        val code = json.optString("code").trim()
        val message = json.optString("message").ifBlank { json.optString("error") }
        return Failure(code, sanitize(message))
    }

    private fun record(toolName: String, failure: Failure): Boolean {
        val key = "$toolName|${failure.code}|${failure.message}"
        return synchronized(lock) {
            when {
                recorded.size >= MAX_ENTRIES_PER_RUN -> false
                !recorded.add(key) -> false
                // 跨 run 去重：日志里已经有同一条现象就不再追加，免得同一失败把旧记录挤出去。
                alreadyLogged(toolName, failure) -> false
                else -> runCatching {
                    ensureHeader()
                    FileOutputStream(logFile, true).use { output ->
                        output.write(entryOf(toolName, failure).toByteArray(StandardCharsets.UTF_8))
                    }
                    trimToBudget()
                }.isSuccess
            }
        }
    }

    /** 只认运行时自己写的条目：触发行与症状行同时命中才算同一条，模型手写条目不会被误判。 */
    private fun alreadyLogged(toolName: String, failure: Failure): Boolean {
        val text = readBounded() ?: return false
        val title = if (failure.code.isNotBlank()) "$toolName（${failure.code}）" else toolName
        return splitEntries(text).any { entry ->
            entry.startsWith(ENTRY_PREFIX) &&
                entry.contains(title) &&
                entry.contains(triggerLine(toolName)) &&
                entry.contains(symptomLine(failure))
        }
    }

    private fun triggerLine(toolName: String): String =
        "- 触发：$toolName（运行时自动记录，未保存参数）"

    private fun symptomLine(failure: Failure): String =
        "- 症状：${failure.message.ifBlank { NO_MESSAGE }}"

    private fun entryOf(toolName: String, failure: Failure): String = buildString {
        append(ENTRY_PREFIX).append(TIMESTAMP.format(LocalDateTime.now())).append(' ').append(toolName)
        if (failure.code.isNotBlank()) append("（").append(failure.code).append("）")
        append('\n')
        append(triggerLine(toolName)).append('\n')
        append(symptomLine(failure)).append('\n')
        append("- 纠正：待补充\n")
        append("- 类型：error\n\n")
    }

    private fun ensureHeader() {
        if (logFile.isFile && logFile.length() > 0L) return
        logFile.parentFile?.mkdirs()
        FileOutputStream(logFile, false).use { output ->
            output.write(HEADER.toByteArray(StandardCharsets.UTF_8))
        }
    }

    /** 超出预算时丢掉最旧的条目，整体原子重写；保留量按预算的一半收敛，避免每次失败都重写。 */
    private fun trimToBudget() {
        if (logFile.length() <= MAX_LOG_BYTES) return
        val entries = splitEntries(readBounded().orEmpty()).filter { it.startsWith(ENTRY_PREFIX) }
        val kept = ArrayList<String>()
        var size = 0
        for (entry in entries.asReversed()) {
            if (kept.isNotEmpty() && size + entry.length > MAX_LOG_BYTES / 2) break
            kept += entry
            size += entry.length
        }
        val body = HEADER + kept.asReversed().joinToString("")
        val directory = logFile.parentFile ?: return
        val temporary = Files.createTempFile(directory.toPath(), ".errors-", ".tmp")
        try {
            Files.write(temporary, body.toByteArray(StandardCharsets.UTF_8))
            Files.move(temporary, logFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    /** 读取有界文本：超限时只取尾部并对齐到第一条完整条目，避免把半条记录喂给模型。 */
    private fun readBounded(): String? {
        if (!logFile.isFile) return null
        val length = logFile.length()
        if (length == 0L) return null
        return runCatching {
            if (length <= MAX_READ_BYTES) {
                String(logFile.readBytes(), StandardCharsets.UTF_8)
            } else {
                RandomAccessFile(logFile, "r").use { input ->
                    input.seek(length - MAX_READ_BYTES)
                    val bytes = ByteArray(MAX_READ_BYTES)
                    input.readFully(bytes)
                    val text = String(bytes, StandardCharsets.UTF_8)
                    val boundary = text.indexOf("\n$ENTRY_PREFIX")
                    if (boundary >= 0) text.substring(boundary + 1) else text
                }
            }
        }.getOrNull()
    }

    private fun splitEntries(text: String): List<String> {
        val entries = mutableListOf<String>()
        val current = StringBuilder()
        text.lineSequence().forEach { line ->
            if (line.startsWith(ENTRY_PREFIX) && current.isNotEmpty()) {
                entries += current.toString()
                current.setLength(0)
            }
            current.append(line).append('\n')
        }
        if (current.isNotEmpty()) entries += current.toString()
        return entries
    }

    /** 压成单行、去控制字符、脱敏常见凭据，再截断——日志是纯文本，不能带换行与密钥。 */
    private fun sanitize(raw: String): String {
        val singleLine = raw.map { if (it.isISOControl()) ' ' else it }.joinToString("").replace(Regex("\\s+"), " ").trim()
        val redacted = singleLine
            .replace(CREDENTIAL_PATTERN) { "${it.groupValues[1]}=***" }
            .replace(OPAQUE_TOKEN_PATTERN, "***")
        return if (redacted.length <= MAX_MESSAGE_CHARS) redacted else redacted.take(MAX_MESSAGE_CHARS) + "…"
    }

    private data class Failure(val code: String, val message: String)

    companion object {
        const val SKILL_ID = "self-improving-agent"
        private const val LOG_FILE_NAME = "ERRORS.md"
        private const val ENTRY_PREFIX = "## "
        private const val NO_MESSAGE = "（回执未给出错误信息）"
        private const val HINT_KEY = "self_improvement"
        private const val HINT_TEXT =
            "本次失败已由运行时记入 self-improving-agent 的 data/ERRORS.md；" +
                "需要补充「纠正」规则时再调用 skills_read 按该技能流程处理。"
        private const val HEADER =
            "# self-improving-agent 错误日志\n\n" +
                "运行时自动记录工具失败（只含工具名、错误码与报错首行，不含参数）；纠正规则由模型按 SKILL.md 补充。\n\n"
        private const val MAX_ENTRIES_PER_RUN = 20
        private const val MAX_HINTS = 3
        private const val MAX_MESSAGE_CHARS = 200
        private const val MAX_EXCERPT_CHARS = 1_200
        private const val MAX_LOG_BYTES = 256L * 1024L
        private const val MAX_READ_BYTES = 512 * 1024
        private val SKIPPED_TOOL_PREFIXES = listOf("skills_", "memory_")
        private val TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        private val CREDENTIAL_PATTERN =
            Regex("(?i)(token|key|secret|password|passwd|authorization|bearer)\\s*[:=]\\s*\\S+")
        // 不含 `/`：绝对路径往往超过 32 字符，而路径恰恰是报错里最有用的上下文，不能一起抹掉。
        private val OPAQUE_TOKEN_PATTERN = Regex("[A-Za-z0-9_\\-+=]{32,}")

        /**
         * run 视图里的技能数据目录：`<run>/skill-data/<id>`，与终端挂载点
         * `/var/minis/skills/<id>/data` 和 `skills_read_resource` 读的是同一份。
         * 技能未在本 run 启用或数据目录不存在时返回 null，调用方按「不记录」处理。
         */
        fun forRun(runSkillsRoot: File?, enabledSkillIds: Set<String>): SelfImprovementRecorder? {
            if (runSkillsRoot == null || SKILL_ID !in enabledSkillIds) return null
            val parent = runSkillsRoot.parentFile ?: return null
            // 走 canonicalFile 穿过 skill-data 符号链接，落到 .assistant/<id>/.data/<skill>，
            // 这样 run 视图回收后已写内容仍在，路径也不再依赖即将删除的快照目录。
            val dataDirectory = File(parent, "skill-data/$SKILL_ID").canonicalFile
            if (!dataDirectory.isDirectory) return null
            return SelfImprovementRecorder(File(dataDirectory, LOG_FILE_NAME))
        }
    }
}
