package io.github.mangi.eta.data.repository

import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.ReasoningEffort
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeConfigRepositoryTest {
    @Test(expected = IllegalArgumentException::class)
    fun removedOAuthBackupCannotBecomeAnOrdinaryApiKeyConfig() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "retired", name = "Old provider", baseUrl = "https://proxy.example/v1",
            authMode = "oauth_antigravity",
        )
        RuntimeConfigRepository.buildRuntimeConfig(provider, Model(id = "m", modelId = "old-model", displayName = "Old"))
    }

    @Test
    fun buildsStructuredRuntimeConfigFromProviderAndModel() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "p1",
            name = "Provider",
            baseUrl = "https://api.example.com/v1",
            apiKey = "key",
            sourceType = ProviderSourceTypes.OPENAI,
            customHeaders = listOf(CustomHeader("x-provider", "1"))
        )
        val model = Model(
            id = "m1",
            modelId = "gpt-5.5",
            displayName = "GPT-5.5",
            contextWindow = 1_000_000,
            contextWindowOverride = 256_000,
            reasoning = true,
            reasoningOverride = true,
            reasoningCapabilitiesOverride = ModelReasoningCapabilities(
                supportedEfforts = listOf(ReasoningEffort.MINIMAL),
                canDisable = true,
            ),
            customHeaders = listOf(CustomHeader("x-model", "2"))
        )

        val config = RuntimeConfigRepository.buildRuntimeConfig(provider, model)
        val raw = RuntimeConfigRepository.runtimeConfigJson(config)
        val root = Json.parseToJsonElement(raw).jsonObject

        assertEquals(ProviderTypes.OPENAI_COMPATIBLE, root.getValue("providerType").jsonPrimitive.content)
        assertEquals("gpt-5.5", root.getValue("model").jsonPrimitive.content)
        assertEquals(256_000, config.contextWindow)
        assertEquals(listOf("x-provider", "x-model"), config.customHeaders.map { it.name })
        assertEquals(ReasoningEffort.OFF, config.reasoningEffort)
        assertEquals(false, config.thinkingEnabled)
        assertEquals(true, config.reasoningCapabilities?.canDisable)
        assertTrue(config.reasoningCapabilities?.selectableEfforts?.contains(ReasoningEffort.OFF) == true)
        assertTrue(config.reasoningCapabilities?.selectableEfforts?.contains(ReasoningEffort.MINIMAL) == true)
        assertEquals(config, Json.decodeFromString<AgentModelClient.ModelConfig>(raw))
    }

    @Test
    fun defaultEffortKeepsProviderDefaultEvenWhenReasoningCanBeDisabled() {
        val capabilities = ModelReasoningCapabilities(
            supportedEfforts = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH),
            canDisable = true,
        )

        assertEquals(ReasoningEffort.DEFAULT, capabilities.normalize(ReasoningEffort.DEFAULT))
        assertEquals(ReasoningEffort.OFF, capabilities.normalize(ReasoningEffort.OFF))
    }

    @Test
    fun buildRuntimeConfigUsesModelPreferredReasoningEffort() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "p1",
            name = "Provider",
            baseUrl = "https://api.example.com/v1",
            apiKey = "key",
            sourceType = ProviderSourceTypes.OPENAI,
        )
        val model = Model(
            id = "m1",
            modelId = "gpt-5.5",
            displayName = "GPT-5.5",
            reasoning = true,
            reasoningOverride = true,
            preferredReasoningEffort = ReasoningEffort.HIGH,
        )

        val config = RuntimeConfigRepository.buildRuntimeConfig(provider, model)
        assertEquals(ReasoningEffort.HIGH, config.reasoningEffort)
        assertEquals(true, config.thinkingEnabled)
    }
}
