package io.github.mangi.eta.ui.model

import io.github.mangi.eta.data.model.UsageDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTokenUsageTest {
    @Test
    fun sumsAssistantUsageAndIgnoresOtherMessages() {
        val usage = conversationTokenUsage(
            listOf(
                UserMessageUi(id = "u1", content = "hello"),
                AgentMessageUi(
                    id = "a1",
                    content = "hi",
                    usage = TokenUsageUi(inputTokens = 100, outputTokens = 20, cachedTokens = 40),
                ),
                ThinkingMessageUi(id = "t1", content = "think", isStreaming = false),
                AgentMessageUi(
                    id = "a2",
                    content = "again",
                    usage = TokenUsageUi(inputTokens = 50, outputTokens = 10, cachedTokens = 10),
                ),
            ),
        )
        assertEquals(150L, usage.inputTokens)
        assertEquals(30L, usage.outputTokens)
        assertEquals(50L, usage.cachedTokens)
        assertEquals(180L, usage.totalTokens)
        assertEquals(50.0 / 150.0 * 100.0, usage.cachePercent!!, 0.0001)
        assertTrue(usage.hasUsage)
    }

    @Test
    fun emptyConversationHasNoUsageOrCacheRate() {
        val usage = conversationTokenUsage(emptyList())
        assertFalse(usage.hasUsage)
        assertNull(usage.cachePercent)
        assertEquals(0L, usage.totalTokens)
    }

    @Test
    fun inflatedCacheReadIsDroppedAndFlagged() {
        // 归一化后 cached 是 input 的子集；超过输入只可能是网关回报错误。
        val usage = conversationTokenUsage(
            listOf(
                AgentMessageUi(
                    id = "a1",
                    content = "x",
                    usage = TokenUsageUi(inputTokens = 100, cachedTokens = 150),
                ),
            ),
        )
        assertEquals(0L, usage.cachedTokens)
        assertFalse(usage.cachedReported)
        assertTrue(usage.cacheAnomaly)
        // 异常命中量被剔除后，整段输入都算未命中前缀。
        assertEquals(100L, usage.freshInputTokens)
    }

    @Test
    fun latestAffinityStateWinsAcrossRounds() {
        val usage = conversationTokenUsage(
            listOf(
                AgentMessageUi(
                    id = "a1",
                    content = "x",
                    usage = TokenUsageUi(inputTokens = 100, cachedTokens = 0),
                    usageDiagnostics = UsageDiagnostics(cacheKeyState = "rule"),
                ),
                AgentMessageUi(
                    id = "a2",
                    content = "y",
                    usage = TokenUsageUi(inputTokens = 100, cachedTokens = 0),
                    usageDiagnostics = UsageDiagnostics(cacheKeyState = "none"),
                ),
            ),
        )
        assertEquals("none", usage.cacheKeyState)
        assertTrue(usage.cachedReported)
        assertFalse(usage.cacheAnomaly)
    }

    @Test
    fun stablePrefixZeroHitRoundsWithNoAffinityFlagGatewaySharding() {
        fun missed(id: String, state: String = "none") = AgentMessageUi(
            id = id,
            content = "x",
            usage = TokenUsageUi(inputTokens = 1000, cachedTokens = 0),
            usageDiagnostics = UsageDiagnostics(prefixState = "same", cacheKeyState = state),
        )
        val suspected = conversationTokenUsage(listOf(missed("a1"), missed("a2")))
        assertTrue(suspected.cacheShardSuspected)
        // 已配置粘滞，或只有首轮未命中，都不应误报为分片。
        assertFalse(conversationTokenUsage(listOf(missed("a1", "rule"), missed("a2", "rule"))).cacheShardSuspected)
        assertFalse(conversationTokenUsage(listOf(missed("a1"))).cacheShardSuspected)
    }

    @Test
    fun includesPreservedUsageFromCompactedMarker() {
        val usage = conversationTokenUsage(
            listOf(
                ContextCompactedMessageUi(
                    id = "c1",
                    compactedCount = 8,
                    summary = "旧对话",
                    preservedUsage = ConversationTokenUsageUi(
                        inputTokens = 1200,
                        outputTokens = 80,
                        cachedTokens = 400,
                    ),
                ),
                AgentMessageUi(
                    id = "a1",
                    content = "新答复",
                    usage = TokenUsageUi(inputTokens = 50, outputTokens = 10, cachedTokens = 5),
                ),
            ),
        )
        assertEquals(1250L, usage.inputTokens)
        assertEquals(90L, usage.outputTokens)
        assertEquals(405L, usage.cachedTokens)
        assertTrue(usage.hasUsage)
    }
}
