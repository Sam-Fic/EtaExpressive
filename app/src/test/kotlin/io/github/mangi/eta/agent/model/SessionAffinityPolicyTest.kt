package io.github.mangi.eta.agent.model

import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionAffinityPolicyTest {

    private fun config(
        providerType: String = ProviderTypes.OPENAI_COMPATIBLE,
        baseUrl: String = "https://gateway.example.com/v1",
        model: String = "gpt-4o",
        authMode: String = ProviderAuthModes.API_KEY,
        sessionPathPattern: String = "/v1/chat/completions",
        endpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
    ) = AgentModelClient.ModelConfig(
        providerType = providerType,
        baseUrl = baseUrl,
        apiKey = "",
        model = model,
        systemPrompt = "",
        authMode = authMode,
        sessionPathPattern = sessionPathPattern,
        openAiEndpointMode = endpointMode,
    )

    @Test fun officialEndpointAlwaysWritesTheSessionKey() {
        assertEquals("official", SessionAffinityPolicy.describe(config(baseUrl = "https://api.openai.com"), "s-1"))
    }

    @Test fun chatGptAuthModeCountsAsOfficial() {
        val describe = SessionAffinityPolicy.describe(
            config(authMode = ProviderAuthModes.OPENAI_CHATGPT),
            "s-1",
        )
        assertEquals("official", describe)
    }

    @Test fun gatewayRuleWritesTheConfiguredField() {
        assertEquals("rule", SessionAffinityPolicy.describe(config(), "s-1"))
        assertEquals(
            "prompt_cache_key",
            SessionAffinityPolicy.fieldName(
                config(),
                SessionAffinityPolicy.keyFor(config(), "https://gateway.example.com/v1/chat/completions", "s-1"),
            ),
        )
    }

    @Test fun nonMatchingRuleLeavesTheRequestWithoutAffinity() {
        // 模型不匹配默认的 ^gpt-.*$，网关可能按请求随机分片。
        assertEquals("none", SessionAffinityPolicy.describe(config(model = "claude-sonnet"), "s-1"))
    }

    @Test fun blankSessionIdNeverWritesAKey() {
        assertEquals("none", SessionAffinityPolicy.describe(config(), ""))
    }

    @Test fun anthropicHasNoAffinitySemantics() {
        // Anthropic 走显式 cache_control；记成 none 会把「没有命中」误归因成「没配粘滞」。
        assertNull(
            SessionAffinityPolicy.describe(
                config(providerType = ProviderTypes.ANTHROPIC, baseUrl = "https://api.anthropic.com"),
                "s-1",
            ),
        )
    }

    @Test fun responsesRequestWritesAffinityKeyForOfficialApiKeyEndpoint() {
        // 官方 OpenAI 的普通 API Key 在 Chat Completions 会写 prompt_cache_key；
        // Responses 必须复用同一判定，否则同一供应商换端点就丢缓存粘滞。
        val request = ResponsesRequestBuilder.build(
            config(
                baseUrl = "https://api.openai.com",
                authMode = ProviderAuthModes.API_KEY,
                endpointMode = OpenAiEndpointMode.RESPONSES,
                sessionPathPattern = "/v1/responses",
            ),
            org.json.JSONArray(),
            org.json.JSONArray(),
            sessionId = "s-1",
        )
        assertEquals("s-1", request.getString("prompt_cache_key"))
    }
}
