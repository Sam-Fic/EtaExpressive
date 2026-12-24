package io.github.mangi.eta.agent.model

import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.SessionGatewayRule
import java.net.URI

/**
 * 会话粘滞（prompt cache affinity）的统一判定。
 *
 * 前缀缓存是分片 / 节点本地的：同一会话的请求只要落不到同一份缓存上，`cached=0`
 * 就与「前缀有没有变」无关。这里把「本轮到底有没有写粘滞键」收敛成一处，供请求构建
 * 与缓存归因诊断共用，避免两边各自判断导致口径漂移。
 *
 * 只做纯计算，不发请求、不读全局状态；`describe` 的返回值会进诊断，因此只允许
 * official / rule / none 三个稳定值，非 OpenAI 兼容协议返回 null（Anthropic 走显式
 * `cache_control`，不适用会话粘滞，记成 none 会误导归因）。
 */
internal object SessionAffinityPolicy {
    /** 本轮请求写入的粘滞键来源。 */
    enum class Key { OFFICIAL, RULE, NONE }

    const val OFFICIAL_FIELD = "prompt_cache_key"

    fun isOfficialOpenAi(config: AgentModelClient.ModelConfig): Boolean {
        if (config.authMode == ProviderAuthModes.OPENAI_CHATGPT) return true
        val host = runCatching { URI(config.baseUrl).host }.getOrNull() ?: return false
        return host.equals("api.openai.com", ignoreCase = true)
    }

    fun rule(config: AgentModelClient.ModelConfig): SessionGatewayRule = SessionGatewayRule(
        modelPattern = config.sessionModelPattern,
        pathPattern = config.sessionPathPattern,
        keyField = config.sessionKeyField,
    )

    /** 本轮请求应使用的粘滞键；NONE 表示不写（网关可能按请求随机分片）。 */
    fun keyFor(config: AgentModelClient.ModelConfig, url: String, sessionId: String): Key {
        if (sessionId.isBlank()) return Key.NONE
        if (isOfficialOpenAi(config)) return Key.OFFICIAL
        return if (rule(config).matches(config.model, url)) Key.RULE else Key.NONE
    }

    /** 写进请求体的字段名；NONE 返回 null。 */
    fun fieldName(config: AgentModelClient.ModelConfig, key: Key): String? = when (key) {
        Key.OFFICIAL -> OFFICIAL_FIELD
        Key.RULE -> rule(config).safeKeyField()
        Key.NONE -> null
    }

    /** 诊断口径：official / rule / none；非 OpenAI 兼容协议返回 null。 */
    fun describe(config: AgentModelClient.ModelConfig, sessionId: String): String? {
        if (config.providerType != ProviderTypes.OPENAI_COMPATIBLE) return null
        val url = when (config.openAiEndpointMode) {
            OpenAiEndpointMode.RESPONSES -> ProviderUrls.openAiResponsesUrl(config.baseUrl)
            else -> ProviderUrls.openAiChatCompletionsUrl(config.baseUrl)
        }
        return when (keyFor(config, url, sessionId)) {
            Key.OFFICIAL -> "official"
            Key.RULE -> "rule"
            Key.NONE -> "none"
        }
    }
}
