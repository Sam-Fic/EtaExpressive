package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.data.model.ReasoningEffort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRuntimeRequestConfigResolverTest {
    @Test
    fun etaVoiceRequestKeepsEntryConfigForParityWithInAppChat() {
        val entryConfig = modelConfig("entry-key", ReasoningEffort.OFF)
        val request = request(
            source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
            config = entryConfig,
        )

        val resolved = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(
            request,
            modelConfig("runtime-key", ReasoningEffort.HIGH),
        )

        // 语音与应用内共用同一份由发起方组装的配置；这里再替换会抹掉工具开关与助手人格。
        assertFalse(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request))
        assertFalse(AgentRuntimeRequestConfigResolver.requiresSavedRuntimeConfig(request))
        assertSame(request, resolved)
        assertSame(entryConfig, resolved.config)
    }

    @Test
    fun externalRequestWithoutModelFallsBackToSavedConfig() {
        // MiAIPlus 只发任务：不带地址、密钥、模型名，由 Eta 用自己的模型与提示词执行。
        val request = request(
            source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
            config = modelConfig(apiKey = "", reasoningEffort = ReasoningEffort.OFF).copy(
                baseUrl = "",
                model = "",
                systemPrompt = "",
                terminalTools = true,
                browserTools = true,
                screenTools = true,
                deviceTools = true,
                personalTools = false,
            ),
        )

        assertTrue(AgentRuntimeRequestConfigResolver.requiresSavedRuntimeConfig(request))
        val saved = modelConfig("saved-key", ReasoningEffort.HIGH).copy(
            providerId = "provider-1",
            providerName = "内置服务商",
            model = "saved-model",
            systemPrompt = "Eta 自己的提示词",
            personalTools = true,
        )

        val resolved = AgentRuntimeRequestConfigResolver.applySavedRuntimeConfig(request, saved)

        assertEquals("saved-model", resolved.config.model)
        assertEquals("https://example.invalid/v1", resolved.config.baseUrl)
        assertEquals("saved-key", resolved.config.apiKey)
        assertEquals("Eta 自己的提示词", resolved.config.systemPrompt)
        assertEquals(ReasoningEffort.HIGH, resolved.config.reasoningEffort)
        // 入口声明的工具组原样保留：Runtime 再与用户开关取交集，入口只能收紧。
        assertEquals(true, resolved.config.terminalTools)
        assertEquals(false, resolved.config.personalTools)
        // 归档载荷记录实际生效的思考档位，运行记录与真实请求一致。
        val payload = AgentExternalArchivePayload.from(resolved.handoff!!.payload)!!
        assertEquals(true, payload.thinkingEnabled)
        assertEquals(ReasoningEffort.HIGH, payload.reasoningEffort)
    }

    @Test
    fun externalRequestWithModelKeepsEntryConfig() {
        val request = request(
            source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
            config = modelConfig("entry-key", ReasoningEffort.OFF),
        )

        assertFalse(AgentRuntimeRequestConfigResolver.requiresSavedRuntimeConfig(request))
    }

    @Test
    fun externalAssistantRequestKeepsEntryConfig() {
        val entryConfig = modelConfig("entry-key", ReasoningEffort.OFF)
        val request = request(source = "breeno", config = entryConfig)

        val resolved = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(
            request,
            modelConfig("runtime-key", ReasoningEffort.HIGH),
        )

        assertFalse(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request))
        assertSame(request, resolved)
        assertSame(entryConfig, resolved.config)
    }

    private fun request(
        source: String,
        config: AgentModelClient.ModelConfig,
    ): AgentRuntimeWire.RunRequest = AgentRuntimeWire.RunRequest(
        runId = "run-1",
        prompt = "测试",
        config = config,
        images = emptyList(),
        handoff = AgentRuntimeWire.EntryHandoff(
            id = "handoff-1",
            source = source,
            payload = AgentExternalArchivePayload(
                userText = "测试",
                conversationKey = "conversation-1",
                title = "测试",
            ).toJson(),
        ),
    )

    private fun modelConfig(
        apiKey: String,
        reasoningEffort: ReasoningEffort,
    ): AgentModelClient.ModelConfig = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = apiKey,
        model = "test-model",
        systemPrompt = "",
        thinkingEnabled = reasoningEffort.enablesReasoning,
        reasoningEffort = reasoningEffort,
    )
}
