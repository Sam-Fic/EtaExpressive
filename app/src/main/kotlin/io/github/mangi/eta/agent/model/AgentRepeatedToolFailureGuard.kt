package io.github.mangi.eta.agent.model

import java.security.MessageDigest
import org.json.JSONObject

/**
 * 运行期「同一工具 + 同一参数 + 同一错误码」重复失败的熔断器。
 *
 * 与 [AgentInvalidToolArgumentsGuard] 分工：
 * - 参数守卫处理**没有通过 schema、一次都没执行**的调用；
 * - 这里处理**已通过 schema 并真正执行、但持续返回同一失败码**的调用。典型场景是模型把
 *   运行期的 INVALID_ARGUMENT / NOT_FOUND 误判成「参数丢失」，用完全相同的参数原地重试，
 *   直到用户手动停止（真实会话里同一个删除调用重试了 11 次）。
 *
 * 参数只保存 SHA-256 摘要，不保留原文：日程标题、便签正文等敏感内容不会因为这份状态
 * 进入日志或内存快照。
 *
 * 达到 [maxFailures] 次后，下一次完全相同的调用在执行前被拒绝，并通过 [stopMessage]
 * 交给循环按既有错误重连策略收口；成功调用会清掉同一工具 + 同一参数下的失败计数。
 */
internal class AgentRepeatedToolFailureGuard(
    private val maxFailures: Int = MAX_FAILURES,
) {
    private data class FailureKey(
        val toolName: String,
        val argumentsDigest: String,
        val code: String,
    )

    /** 以「工具 + 参数摘要」为索引记录最近一次失败码，执行前据此找到要熔断的分桶。 */
    private val lastFailureCode = HashMap<Pair<String, String>, String>()

    /** 已执行的失败次数；键里带错误码，错误码变化时独立计数。 */
    private val failures = HashMap<FailureKey, Int>()

    /** 本轮已触发熔断时写给模型的收口文案；由循环读取并在批次结束后处理。 */
    @Volatile
    var stopMessage: String? = null
        private set

    data class Rejection(val code: String, val message: String)

    /**
     * 执行前检查：同一工具、同一参数、同一错误码的失败次数达到上限时拒绝本次调用。
     *
     * 返回 null 表示可以正常执行。拒绝不会执行工具，也不增加失败计数，避免熔断本身
     * 被当成新的失败继续累加。
     */
    @Synchronized
    fun rejectIfRepeated(toolName: String, argumentsJson: String): Rejection? {
        val digest = digestOf(argumentsJson)
        val code = lastFailureCode[toolName to digest] ?: return null
        val count = failures[FailureKey(toolName, digest, code)] ?: return null
        if (count < maxFailures) return null
        val message = "工具 $toolName 在相同参数上已连续失败 $count 次（code=$code）；" +
            "本次调用未执行。不要再用同样的参数重试：先读取或搜索确认目标，换一条路径，" +
            "或直接向用户说明当前限制。"
        if (stopMessage == null) {
            stopMessage = "工具 $toolName 的参数没有变化却连续失败 $count 次（code=$code），已停止重试；" +
                "请改用其它方式，或向用户说明无法完成的原因。"
        }
        return Rejection(REPEATED_FAILURE_CODE, message)
    }

    /**
     * 记录一次真正执行过的结果。
     *
     * 成功会清掉同一工具 + 同一参数下的所有失败计数；失败按错误码分别累加。
     * 无法解析出 `ok=false` 的结果（例如纯文本回执）不参与熔断。
     */
    @Synchronized
    fun observe(toolName: String, argumentsJson: String, result: AgentModelClient.ToolResult) {
        val digest = digestOf(argumentsJson)
        val code = failureCode(result)
        if (code == null) {
            failures.keys.removeAll { it.toolName == toolName && it.argumentsDigest == digest }
            lastFailureCode.remove(toolName to digest)
            return
        }
        val key = FailureKey(toolName, digest, code)
        failures[key] = ((failures[key] ?: 0) + 1).coerceAtMost(MAX_COUNT)
        lastFailureCode[toolName to digest] = code
    }

    /** 错误重连成功后清掉熔断状态，让新连接重新获得正常的重试预算。 */
    @Synchronized
    fun reset() {
        failures.clear()
        lastFailureCode.clear()
        stopMessage = null
    }

    private fun failureCode(result: AgentModelClient.ToolResult): String? {
        val json = runCatching { JSONObject(result.content) }.getOrNull() ?: return null
        if (json.optBoolean("ok", true)) return null
        return json.optString("code").ifBlank { UNKNOWN_FAILURE_CODE }
    }

    private fun digestOf(argumentsJson: String): String {
        // 先解析再序列化，抹平空白差异；解析失败时退回原文，仍然只保存摘要。
        val normalized = runCatching {
            JSONObject(argumentsJson.ifBlank { "{}" }).toString()
        }.getOrDefault(argumentsJson)
        return MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** 同一调用执行失败到第 3 次后，第 4 次相同调用直接熔断。 */
        const val MAX_FAILURES = 3
        const val UNKNOWN_FAILURE_CODE = "TOOL_FAILED"
        const val REPEATED_FAILURE_CODE = "TOOL_CALL_REPEATED_FAILURE"
        private const val MAX_COUNT = 99
    }
}
