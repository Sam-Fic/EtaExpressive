package io.github.mangi.eta.agent.runtime

import android.graphics.Bitmap
import android.os.Parcel
import android.util.Base64
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ReasoningEffort
import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
// 轨迹摘要文案已资源化，断言按简中资源钉住，避免 CI 英文 locale 下解析成英文。
@Config(sdk = [36], qualifiers = "zh-rCN")
class AgentRuntimeWireTest {
    private fun emptyHistoryDescriptor(): android.os.ParcelFileDescriptor {
        val pipe = android.os.ParcelFileDescriptor.createPipe()
        java.io.FileOutputStream(pipe[1].fileDescriptor).use { output ->
            output.write("[]".toByteArray(Charsets.UTF_8))
            output.flush()
        }
        return pipe[0]
    }

    @Test fun childContextAndCompactingModelSurviveIpcAndReplay() {
        val stats = io.github.mangi.eta.agent.delegation.SubAgentContextStats(
            "child-task", 4, "implementation", "model-id", "Model name", "Provider", 128000,
            contextTokens = 64000, isCompacting = true)
        listOf(AgentEvent.ChildContextUpdated(stats), AgentEvent.ContextCompactionStarted(2, "Main model")).forEach { event ->
            assertEquals(event, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(event)))
            assertEquals(event, AgentEventJsonCodec.decode(AgentEventJsonCodec.encode(event)))
        }
    }

    @Test
    fun completionTimestampSurvivesWireAndDurableEventReplay() {
        val event = AgentEvent.RunFinished(3, 100, 1_800_000_000_000L)
        assertEquals(event, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(event)))
        assertEquals(event, AgentEventJsonCodec.decode(AgentEventJsonCodec.encode(event)))
        val legacy = AgentEvent.RunFinished(1, 20)
        assertEquals(legacy, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(legacy)))
    }

    @Test fun assistantIdentityTravelsWithConfigAndMissingIdentityDoesNotUseActiveAssistant() {
        val config = AgentModelClient.ModelConfig(baseUrl = "https://example.invalid", apiKey = "test",
            model = "test", systemPrompt = "A", assistantId = "assistant-a")
        val request = AgentRuntimeWire.RunRequest(runId = "identity", prompt = "test", config = config, images = emptyList())
        val bundle = AgentRuntimeWire.toLegacyBundle(request, emptyHistoryDescriptor())
        bundle.remove(AgentRuntimeWire.KEY_HISTORY_FD)
        bundle.putParcelableArrayList(AgentRuntimeWire.KEY_HISTORY, java.util.ArrayList())
        val restored = AgentRuntimeWire.runRequestFromBundle(bundle)
        assertEquals("assistant-a", restored.assistantId)
        assertEquals("assistant-a", restored.config.assistantId)
        bundle.remove("assistant_id")
        assertEquals("", AgentRuntimeWire.runRequestFromBundle(bundle).assistantId)
    }

    @Test
    fun visionCapabilitySurvivesIpcAndMissingKeyStaysClosed() {
        val config = AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid",
            apiKey = "test",
            model = "grok-4.6",
            systemPrompt = "",
            supportsVision = true,
            supportsVideo = true,
        )
        val request = AgentRuntimeWire.RunRequest(
            runId = "vision",
            prompt = "看图",
            config = config,
            images = emptyList(),
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(request, emptyHistoryDescriptor())
        bundle.remove(AgentRuntimeWire.KEY_HISTORY_FD)
        bundle.putParcelableArrayList(AgentRuntimeWire.KEY_HISTORY, java.util.ArrayList())
        val restored = AgentRuntimeWire.runRequestFromBundle(bundle)
        assertTrue(restored.config.supportsVision)
        assertTrue(restored.config.supportsVideo)
        bundle.remove("supports_vision")
        bundle.remove("supports_video")
        val missing = AgentRuntimeWire.runRequestFromBundle(bundle)
        assertFalse(missing.config.supportsVision)
        assertFalse(missing.config.supportsVideo)
    }

    @Test
    fun modelSessionSurvivesIpcAndLegacyRequestsUseConversationIdentity() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-session", prompt = "测试",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1", apiKey = "test-key",
                model = "test-model", systemPrompt = "", reasoningEffort = ReasoningEffort.OFF,
            ),
            images = emptyList(),
            modelSessionId = "stable-session",
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "handoff", source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                payload = AgentUiHandoffPayload("conversation-1").toJson(),
            ),
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(request, emptyHistoryDescriptor())
        bundle.remove(AgentRuntimeWire.KEY_HISTORY_FD)
        bundle.putParcelableArrayList(AgentRuntimeWire.KEY_HISTORY, java.util.ArrayList())
        assertEquals(request, AgentRuntimeWire.runRequestFromBundle(bundle))
        bundle.remove("model_session_id")
        assertEquals("conversation-1", AgentRuntimeWire.runRequestFromBundle(bundle).effectiveModelSessionId)
        bundle.remove("handoff")
        assertEquals("run-session", AgentRuntimeWire.runRequestFromBundle(bundle).effectiveModelSessionId)
    }

    @Test
    fun pureChatSurvivesIpcAndLegacyRequestsStayInAgentMode() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-pure", prompt = "聊两句",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1", apiKey = "test-key",
                model = "test-model", systemPrompt = "", reasoningEffort = ReasoningEffort.OFF,
            ),
            images = emptyList(),
            pureChat = true,
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(request, emptyHistoryDescriptor())
        bundle.remove(AgentRuntimeWire.KEY_HISTORY_FD)
        bundle.putParcelableArrayList(AgentRuntimeWire.KEY_HISTORY, java.util.ArrayList())
        assertTrue(AgentRuntimeWire.runRequestFromBundle(bundle).pureChat)
        // 老版本发布的请求没有这个键：必须读成 Agent 模式，不能因为缺键把工具全关掉。
        bundle.remove("pure_chat")
        assertFalse(AgentRuntimeWire.runRequestFromBundle(bundle).pureChat)
    }

    @Test fun reconnectPolicyAndEventsSurviveWireAndDurableReplay() {
        val config = AgentModelClient.ModelConfig(baseUrl = "https://example.invalid", apiKey = "test",
            model = "test", systemPrompt = "", errorReconnectPolicy = "continuous")
        val request = AgentRuntimeWire.RunRequest(runId = "reconnect", prompt = "test", config = config, images = emptyList())
        val bundle = AgentRuntimeWire.toLegacyBundle(request, emptyHistoryDescriptor())
        bundle.remove(AgentRuntimeWire.KEY_HISTORY_FD)
        bundle.putParcelableArrayList(AgentRuntimeWire.KEY_HISTORY, java.util.ArrayList())
        assertEquals("continuous", AgentRuntimeWire.runRequestFromBundle(bundle).config.errorReconnectPolicy)
        bundle.remove("error_reconnect_policy")
        assertEquals("none", AgentRuntimeWire.runRequestFromBundle(bundle).config.errorReconnectPolicy)
        assertEquals(config, AgentRuntimeWire.compactModelConfigFromBundle(
            AgentRuntimeWire.compactBundle("reconnect", compressModelConfig = config)))
        for (status in listOf("running", "succeeded", "failed", "stopped")) {
            val event = AgentEvent.ErrorReconnectChanged(7, "same-disconnect", status, 5_000_000_000L, "HTTP_401", "safe detail")
            assertEquals(event, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(event)))
            assertEquals(event, AgentEventJsonCodec.decode(AgentEventJsonCodec.encode(event)))
            assertEquals(event, event.recoveryProjection())
        }
    }

    @Test
    fun retryEventSurvivesIpcAndArchiveJson() {
        val event = AgentEvent.ModelRetryScheduled(7, 2, 3, 4_000, "HTTP_429", "服务端：Model busy；Retry-After：45")
        assertEquals(event, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(event)))
        assertEquals(event, AgentEventJsonCodec.decode(AgentEventJsonCodec.encode(event)))
    }

    @Test
    fun oldRetryEventWithoutReasonDetailRemainsReadable() {
        val old = AgentEvent.ModelRetryScheduled(1, 1, 3, 2000, "HTTP_429")
        val bundle = AgentRuntimeWire.eventToBundle(old)
        bundle.remove("reason_detail")
        assertEquals(old, AgentRuntimeWire.eventFromBundle(bundle))
        assertTrue(!old.displayMessage.contains("原因："))
        assertTrue(old.copy(reasonDetail = "Model busy").displayMessage.contains("原因：Model busy"))
    }

    @Test
    fun attachResponsePreservesRunIdentityAndDecision() {
        val accepted = AgentRuntimeWire.attachRunResponseBundle("run-1", attached = true)
        val rejected = AgentRuntimeWire.attachRunResponseBundle("run-2", attached = false)

        assertEquals("run-1", AgentRuntimeWire.runIdFromBundle(accepted))
        assertTrue(AgentRuntimeWire.attachRunSucceeded(accepted))
        assertEquals("run-2", AgentRuntimeWire.runIdFromBundle(rejected))
        assertFalse(AgentRuntimeWire.attachRunSucceeded(rejected))
    }

    @Test
    fun oversizedLegacyInlineImageRequestIsRejectedBeforeMessengerSend() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-large-image",
            prompt = "分析图片",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
                systemPrompt = "",
                reasoningEffort = ReasoningEffort.OFF,
            ),
            images = listOf(
                AgentModelClient.ModelImage(
                    reference = "data:image/png;base64,${"A".repeat(500_000)}",
                    mimeType = "image/png",
                    bytes = 375_000,
                )
            ),
        )

        assertThrows(AgentRuntimeWire.PayloadTooLargeException::class.java) {
            AgentRuntimeWire.toLegacyBundle(request, emptyHistoryDescriptor())
        }
    }

    @Test
    fun largeImageBodyUsesFileDescriptorAndStaysOutOfBinderBundle() {
        val imageBytes = ByteArray(600_000) { index -> (index % 251).toByte() }
        val dataUrl = "data:image/png;base64,${Base64.encodeToString(imageBytes, Base64.NO_WRAP)}"
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-large-image",
            prompt = "分析图片",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
                systemPrompt = "",
                reasoningEffort = ReasoningEffort.OFF,
            ),
            images = listOf(
                AgentModelClient.ModelImage(
                    reference = dataUrl,
                    mimeType = "image/png",
                    bytes = imageBytes.size,
                    source = "test",
                )
            ),
        )

        AgentRuntimeImageTransfer.prepare(
            RuntimeEnvironment.getApplication(),
            request.images,
        ).use { prepared ->
            val bundle = AgentRuntimeWire.toBundle(request, prepared.images, emptyHistoryDescriptor())
            val parcel = Parcel.obtain()
            try {
                parcel.writeBundle(bundle)
                assertTrue(parcel.dataSize() < 64_000)
            } finally {
                parcel.recycle()
            }

            val materialized = AgentRuntimeImageTransfer.materialize(
                AgentRuntimeWire.incomingRunRequestFromBundle(bundle)
            )
            assertEquals(request.copy(images = emptyList()), materialized.copy(images = emptyList()))
            assertEquals(request.images.single().reference, materialized.images.single().reference)
            assertEquals(request.images.single().mimeType, materialized.images.single().mimeType)
            assertEquals(request.images.single().bytes, materialized.images.single().bytes)
            assertEquals(request.images.single().source, materialized.images.single().source)
        }
    }

    @Test
    fun localImageReferenceIsNotBase64EncodedUntilRuntimeIngestsIt() {
        val context = RuntimeEnvironment.getApplication()
        val sourceFile = File(context.cacheDir, "runtime-wire-source-${System.nanoTime()}.png")
        FileOutputStream(sourceFile).use { output ->
            Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(
                Bitmap.CompressFormat.PNG,
                100,
                output,
            )
        }
        try {
            val image = AgentImageCodec.fromTransferReference(
                context = context,
                value = sourceFile.absolutePath,
                source = "test_local",
            ) ?: error("测试图片解析失败")
            assertEquals(sourceFile.absolutePath, image.reference)
            val request = AgentRuntimeWire.RunRequest(
                runId = "run-local-image",
                prompt = "分析本地图片",
                config = AgentModelClient.ModelConfig(
                    baseUrl = "https://example.invalid/v1",
                    apiKey = "test-key",
                    model = "test-model",
                    systemPrompt = "",
                ),
                images = listOf(image),
            )

            AgentRuntimeImageTransfer.prepare(context, request.images).use { prepared ->
                assertNull(prepared.images.single().remoteUrl)
                assertTrue(prepared.images.single().fileDescriptor != null)
                val materialized = AgentRuntimeImageTransfer.materialize(
                    AgentRuntimeWire.incomingRunRequestFromBundle(
                        AgentRuntimeWire.toBundle(request, prepared.images, emptyHistoryDescriptor())
                    )
                )
                assertTrue(materialized.images.single().reference.startsWith("data:image/"))
                assertTrue(materialized.images.single().reference.contains(";base64,"))
                assertEquals(sourceFile.length().toInt(), materialized.images.single().bytes)
            }
        } finally {
            sourceFile.delete()
        }
    }

    @Test
    fun completedRunDrainStaysUnderBinderTransactionBudget() {
        val runs = List(8) { index ->
            AgentRuntimeWire.CompletedRun(
                handoff = AgentRuntimeWire.EntryHandoff(
                    id = "run-$index",
                    source = "agent_ui",
                    payload = "conversation-$index",
                ),
                result = AgentRuntimeWire.RunResult(
                    runId = "run-$index",
                    ok = true,
                    content = "c".repeat(80_000),
                    reasoningContent = "r".repeat(40_000),
                    transcript = listOf(
                        AgentModelClient.ConversationMessage(
                            role = "assistant",
                            content = "t".repeat(80_000),
                        )
                    ),
                ),
                createdAt = index.toLong(),
            )
        }
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(AgentRuntimeWire.completedRunsToBundle(runs))
            assertTrue(parcel.dataSize() < 900_000)
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun legacyModelConfigJsonDefaultsBrowserToolsToEnabled() {
        val config = Json.decodeFromString<AgentModelClient.ModelConfig>(
            """{"baseUrl":"https://api.openai.com/v1","apiKey":"test-key","model":"gpt-test","systemPrompt":"你是手机 Agent"}"""
        )

        assertEquals(true, config.browserTools)
        assertEquals(true, config.deviceTools)
        assertEquals(false, config.personalTools)
    }

    @Test
    fun unknownReasoningEffortJsonFallsBackToDefault() {
        val config = Json.decodeFromString<AgentModelClient.ModelConfig>(
            """
            {
              "baseUrl":"https://api.openai.com/v1",
              "apiKey":"test-key",
              "model":"gpt-test",
              "systemPrompt":"system",
              "reasoningEffort":"future"
            }
            """.trimIndent()
        )

        assertEquals(ReasoningEffort.DEFAULT, config.reasoningEffort)
    }

    @Test
    fun runRequestBundleRoundTripPreservesConfigHistoryAndImages() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-1",
            turnId = "original-user-turn",
            prompt = "继续分析",
            config = AgentModelClient.ModelConfig(
                providerSourceType = "bailian",
                baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                apiKey = "test-key",
                model = "qwen3-max",
                contextWindow = 262_144,
                systemPrompt = "你是手机 Agent",
                terminalTools = true,
                browserTools = true,
                deviceTools = true,
                personalTools = true,
                thinkingEnabled = true,
                reasoningEffort = ReasoningEffort.HIGH,
                reasoningCapabilities = ModelReasoningCapabilities(
                    supportedEfforts = listOf(ReasoningEffort.HIGH),
                    canDisable = true,
                ),
                extraBodyJson = """{"thinking_budget":256}""",
            ),
            images = listOf(
                AgentModelClient.ModelImage(
                    reference = "data:image/png;base64,abc",
                    mimeType = "image/png",
                    bytes = 123,
                    width = 1080,
                    height = 2400,
                    source = "screenshot",
                )
            ),
            history = listOf(
                AgentModelClient.ConversationMessage(
                    role = "user",
                    content = "上一轮问题",
                ),
                AgentModelClient.ConversationMessage(
                    role = "assistant",
                    content = "上一轮回答",
                ),
            ),
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "handoff-1",
                source = "overlay",
                payload = """{"package":"com.tencent.mm"}""",
            ),
        )

        val prepared = AgentRuntimeHistoryTransfer.prepare(
            RuntimeEnvironment.getApplication(),
            request.history,
        )
        val roundTripped = try {
            val bundle = AgentRuntimeWire.toLegacyBundle(request, prepared.descriptor)
            assertEquals(true, bundle.containsKey("browser_tools"))
            assertEquals(true, bundle.getBoolean("browser_tools"))
            AgentRuntimeWire.runRequestFromBundle(bundle)
        } finally {
            prepared.close()
        }

        assertEquals("original-user-turn", roundTripped.effectiveTurnId)
        assertEquals("run-1", request.copy(turnId = "").effectiveTurnId)
        assertEquals(request, roundTripped)
        assertEquals(262_144, roundTripped.config.contextWindow)
        assertEquals(ReasoningEffort.HIGH, roundTripped.config.reasoningEffort)
    }

    @Test
    fun legacyRunRequestBundleDefaultsBrowserToolsToEnabled() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-legacy",
            prompt = "读取网页",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "test-key",
                model = "gpt-test",
                systemPrompt = "你是手机 Agent",
                browserTools = false,
            ),
            images = emptyList(),
        )
        val legacyBundle = AgentRuntimeWire.toLegacyBundle(request, emptyHistoryDescriptor()).apply {
            remove("browser_tools")
            remove("context_window")
            remove("reasoning_effort")
            putBoolean("thinking_enabled", true)
        }

        val roundTripped = AgentRuntimeWire.runRequestFromBundle(legacyBundle)

        assertEquals(true, roundTripped.config.browserTools)
        assertNull(roundTripped.config.contextWindow)
        assertEquals(ReasoningEffort.DEFAULT, roundTripped.config.reasoningEffort)
    }

    @Test
    fun legacyRunRequestUsesSafeDeviceToolDefaults() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-legacy-device-tools",
            prompt = "查看设备状态",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "test-key",
                model = "gpt-test",
                systemPrompt = "你是手机 Agent",
                deviceTools = false,
                personalTools = true,
            ),
            images = emptyList(),
        )
        val legacyBundle = AgentRuntimeWire.toLegacyBundle(request, emptyHistoryDescriptor()).apply {
            remove("device_tools")
            remove("personal_tools")
        }

        val config = AgentRuntimeWire.runRequestFromBundle(legacyBundle).config

        assertEquals(true, config.deviceTools)
        assertEquals(false, config.personalTools)
    }

    @Test
    fun legacyDeviceDirectToolFlagStillNarrowsDeviceAndPersonalGroups() {
        // MiAIPlus（超级小爱中转器）仍按 3.4.x 的键名发请求，且默认「终端和敏感工具」为关：
        // 漏读这份旧契约会让它声明的「关」静默失效，运行时按用户默认值放行敏感工具。
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-miaiplus",
            prompt = "整理今天的日程",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "test-key",
                model = "gpt-test",
                systemPrompt = "你是手机 Agent",
            ),
            images = emptyList(),
        )
        val legacyBundle = AgentRuntimeWire.toLegacyBundle(request, emptyHistoryDescriptor()).apply {
            remove("device_tools")
            remove("personal_tools")
            putBoolean("device_direct_tools", true)
            putBoolean("device_sensitive_read_tools", false)
            putBoolean("device_sensitive_action_tools", false)
            putBoolean("subagent_tools", true)
            putBoolean("auto_compaction_enabled", true)
        }

        val config = AgentRuntimeWire.runRequestFromBundle(legacyBundle).config

        assertEquals(true, config.deviceTools)
        assertEquals(false, config.personalTools)
    }

    @Test
    fun modernDeviceKeysWinOverLegacyOnes() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-modern",
            prompt = "查看设备状态",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "test-key",
                model = "gpt-test",
                systemPrompt = "你是手机 Agent",
                deviceTools = false,
                personalTools = true,
            ),
            images = emptyList(),
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(request, emptyHistoryDescriptor()).apply {
            putBoolean("device_direct_tools", true)
            putBoolean("device_sensitive_read_tools", false)
        }

        val config = AgentRuntimeWire.runRequestFromBundle(bundle).config

        assertEquals(false, config.deviceTools)
        assertEquals(true, config.personalTools)
    }

    @Test
    fun headerOnlyDrainKeepsRunIdentityAndDropsResultBodies() {
        val completed = AgentRuntimeWire.CompletedRun(
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "run-miaiplus",
                source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                payload = """{"type":"external_archive","version":1,"userText":"任务","conversationKey":"miaiplus:run-miaiplus","title":"任务"}""",
            ),
            result = AgentRuntimeWire.RunResult(
                runId = "run-miaiplus",
                ok = true,
                content = "很长的回答正文",
                reasoningContent = "推理",
                transcript = listOf(
                    AgentModelClient.ConversationMessage(role = "assistant", content = "很长的回答正文"),
                ),
            ),
            createdAt = 1L,
        )

        val headers = AgentRuntimeWire.completedRunsToBundle(listOf(completed), headersOnly = true)
        val entry = headers.getParcelableArrayList("results", android.os.Bundle::class.java)!!.single()
        val result = entry.getBundle("result")!!

        assertEquals("run-miaiplus", result.getString("run_id"))
        assertEquals(true, result.getBoolean("ok"))
        assertFalse(result.containsKey("content"))
        assertFalse(result.containsKey("reasoning_content"))
        assertFalse(result.containsKey("transcript_json"))
        // 遗留清理靠 handoff 判归属，handoff 必须完整保留。
        assertEquals(
            "miaiplus:run-miaiplus",
            AgentRuntimeWire.completedRunFromBundle(entry).let { decoded ->
                AgentExternalArchivePayload.from(decoded.handoff.payload)!!.conversationKey
            },
        )

        val full = AgentRuntimeWire.completedRunsToBundle(listOf(completed)).let { bundle ->
            AgentRuntimeWire.completedRunFromBundle(
                bundle.getParcelableArrayList("results", android.os.Bundle::class.java)!!.single(),
            )
        }
        assertEquals("很长的回答正文", full.result.content)
    }

    @Test
    fun completeResultRefsFlagIsReadFromDrainRequest() {
        assertTrue(
            AgentRuntimeWire.completeResultRefsFromBundle(
                android.os.Bundle().apply { putBoolean("complete_result_refs", true) },
            ),
        )
        assertFalse(AgentRuntimeWire.completeResultRefsFromBundle(android.os.Bundle()))
        assertFalse(AgentRuntimeWire.completeResultRefsFromBundle(null))
    }

    @Test
    fun browserToolArgumentsSummaryOmitsSensitiveInputAndUrlParts() {
        val summary = AgentModelClient.summarizeBrowserToolArguments(
            """{"action":"type","url":"https://user:password@example.com/private?q=token#fragment","text":"secret input"}"""
        )

        assertEquals("输入内容 · example.com", summary)
    }

    @Test
    fun browserToolResultSummaryKeepsSafeMetadataAndFailureState() {
        val content = """{"ok":%s,"action":"get_readable","url":"https://user:password@example.com/private?q=token#fragment","title":"Example","text":"secret body","elements":[{},{}],"truncated":true}"""

        val failure = AgentModelClient.summarizeToolResult(
            toolName = "browser_use",
            result = AgentModelClient.ToolResult(content = content.format("false")),
        )
        assertEquals("失败", failure)

        val success = AgentModelClient.summarizeToolResult(
            toolName = "browser_use",
            result = AgentModelClient.ToolResult(content = content.format("true")),
        )
        assertEquals("已提取正文 · example.com · 《Example》 · 约 11 字 · 2 个元素 · 已截断", success)

        listOf("user:password", "secret body", "private", "token", "ok=").forEach { leaked ->
            assertTrue("$leaked leaked: $success", !success.contains(leaked))
            assertTrue("$leaked leaked: $failure", !failure.contains(leaked))
        }
    }

    @Test
    fun openUriArgumentsSummaryOmitsPathCredentialsAndQuery() {
        val summary = AgentModelClient.summarizeOpenUriArguments(
            """{"uri":"https://user:password@example.com/private/access_token/value?q=secret#fragment"}"""
        )

        assertEquals("交给外部应用 · https · example.com", summary)
    }

    @Test
    fun eventBundleRoundTripPreservesReasoningAndUsage() {
        val events = listOf(
            AgentEvent.AssistantBlockStart(
                round = 2,
                kind = AgentEvent.AssistantBlockKind.THINKING,
                index = 0,
            ),
            AgentEvent.AssistantBlockDelta(
                round = 2,
                kind = AgentEvent.AssistantBlockKind.THINKING,
                index = 0,
                deltaChars = 4,
                delta = "思考",
            ),
            AgentEvent.AssistantBlockEnd(
                round = 2,
                kind = AgentEvent.AssistantBlockKind.THINKING,
                index = 0,
                contentChars = 4,
                replacementContent = "思考",
            ),
            AgentEvent.AssistantReceived(
                round = 2,
                contentChars = 12,
                reasoningContent = "完整思考内容",
                toolNames = listOf("observe_screen", "input_text"),
            ),
            AgentEvent.UsageReceived(
                round = 2,
                usage = AgentTokenUsage(
                    contextTokens = 4096,
                    inputTokens = 1200,
                    outputTokens = 320,
                    reasoningTokens = 80,
                    cachedTokens = 900,
                ),
            ),
            AgentEvent.ToolStarted(
                round = 2,
                toolCallId = "call_abc",
                name = "run_command",
                argsPreview = "执行命令 · Android · root",
                command = "pm list packages | head",
            ),
            AgentEvent.ToolFinished(
                round = 2,
                toolCallId = "call_abc",
                name = "observe_screen",
                resultSummary = "ok=true, chars=120",
                imageCount = 1,
                imageBytes = 2048,
                success = true,
            ),
            // 旧版本 Runtime 不发送 success 字段，缺省事件也必须完整往返
            AgentEvent.ToolFinished(
                round = 2,
                toolCallId = "call_legacy",
                name = "tap",
                resultSummary = "ok=false, chars=24",
                imageCount = 0,
                imageBytes = 0,
            ),
            AgentEvent.ContextCompactionStarted(round = 2),
            AgentEvent.ContextCompacted(
                round = 2,
                applied = true,
                originalCount = 12,
                compactedCount = 5,
                history = listOf(
                    AgentModelClient.ConversationMessage(
                        role = "system",
                        content = "[对话摘要]\n旧上下文",
                    ),
                    AgentModelClient.ConversationMessage(role = "user", content = "继续"),
                ),
                compressorLabel = "魚 · grok",
            ),
        )

        events.forEach { event ->
            assertEquals(event, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(event)))
        }
    }

    @Test
    fun runResultBundleRoundTripPreservesReasoningContent() {
        val result = AgentRuntimeWire.RunResult(
            runId = "run-1",
            ok = true,
            content = "最终回答",
            reasoningContent = "先分析问题，再调用工具，最后总结。",
            transcript = listOf(
                AgentModelClient.ConversationMessage(
                    role = "assistant",
                    content = "最终回答",
                    reasoningContent = "先分析问题，再调用工具，最后总结。",
                )
            ),
        )

        val roundTripped = AgentRuntimeWire.runResultFromBundle(AgentRuntimeWire.toBundle(result))

        assertEquals(result, roundTripped)
    }

    @Test
    fun entryHandoffBundleRoundTripPreservesEntrySurfacePolicy() {
        val handoff = AgentRuntimeWire.EntryHandoff(
            id = "handoff-1",
            source = "breeno",
            payload = """{"userText":"打开微信"}""",
            dismissEntrySurfaceOnForegroundOperation = true,
        )

        val roundTripped = AgentRuntimeWire.entryHandoffFromBundle(AgentRuntimeWire.toBundle(handoff))

        assertEquals(handoff, roundTripped)
    }

    @Test
    fun entryHandoffDefaultsToKeepingEntrySurfaceVisible() {
        val handoff = AgentRuntimeWire.entryHandoffFromBundle(
            AgentRuntimeWire.toBundle(
                AgentRuntimeWire.EntryHandoff(
                    id = "handoff-1",
                    source = "app",
                    payload = "{}",
                )
            )
        )

        assertEquals(false, handoff.dismissEntrySurfaceOnForegroundOperation)
    }

    @Test
    fun legacyBreenoHandoffDefaultsToDismissingEntrySurface() {
        val bundle = AgentRuntimeWire.toBundle(
            AgentRuntimeWire.EntryHandoff(
                id = "handoff-1",
                source = "breeno",
                payload = "{}",
            )
        ).apply {
            remove("handoff_dismiss_entry_surface_on_foreground_operation")
        }

        val handoff = AgentRuntimeWire.entryHandoffFromBundle(bundle)

        assertEquals(true, handoff.dismissEntrySurfaceOnForegroundOperation)
    }

    @Test
    fun legacyNonBreenoHandoffDefaultsToKeepingEntrySurfaceVisible() {
        val bundle = AgentRuntimeWire.toBundle(
            AgentRuntimeWire.EntryHandoff(
                id = "handoff-1",
                source = "app",
                payload = "{}",
            )
        ).apply {
            remove("handoff_dismiss_entry_surface_on_foreground_operation")
        }

        val handoff = AgentRuntimeWire.entryHandoffFromBundle(bundle)

        assertEquals(false, handoff.dismissEntrySurfaceOnForegroundOperation)
    }

    @Test
    fun runRequestBundleRoundTripPreservesHistoryAlreadyCompacted() {
        val config = AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "test-key",
            model = "test-model",
            systemPrompt = "",
            reasoningEffort = ReasoningEffort.OFF,
        )
        val compacted = AgentRuntimeWire.RunRequest(
            runId = "run-compacted",
            prompt = "hello",
            config = config,
            images = emptyList(),
            historyAlreadyCompacted = true,
        )
        val compactedRoundTrip = AgentRuntimeWire.runRequestFromBundle(
            AgentRuntimeWire.toLegacyBundle(compacted, emptyHistoryDescriptor()),
        )
        assertTrue(compactedRoundTrip.historyAlreadyCompacted)
        assertEquals(null, compactedRoundTrip.calibratedInputTokens)
        val seeded = AgentRuntimeWire.runRequestFromBundle(
            AgentRuntimeWire.toLegacyBundle(compacted.copy(calibratedInputTokens = 284_260), emptyHistoryDescriptor()),
        )
        assertEquals(284_260, seeded.calibratedInputTokens)

        val missingKey = AgentRuntimeWire.toLegacyBundle(
            compacted.copy(runId = "run-legacy"),
            emptyHistoryDescriptor(),
        ).apply {
            remove("history_already_compacted")
        }
        val legacyRoundTrip = AgentRuntimeWire.runRequestFromBundle(missingKey)
        assertFalse(legacyRoundTrip.historyAlreadyCompacted)
    }

    @Test
    fun unknownContextSendPermissionRoundTripsAndOldBundleDefaultsFalse() {
        val config = AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid/v1", apiKey = "test", model = "test", systemPrompt = "",
        )
        val request = AgentRuntimeWire.RunRequest(
            runId = "unknown-context", prompt = "hello", config = config, images = emptyList(),
        )
        assertFalse(request.allowUnmeasuredContextSend)
        for (allowed in listOf(false, true)) {
            // Both encoders share requestBundle; verify the current and legacy entry points.
            val restored = AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toBundle(
                request.copy(allowUnmeasuredContextSend = allowed), emptyList(), emptyHistoryDescriptor(),
            ))
            assertEquals(allowed, restored.allowUnmeasuredContextSend)
            assertNull(restored.calibratedInputTokens) // Permission must never become trusted usage.
            val seeded = AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toLegacyBundle(
                request.copy(allowUnmeasuredContextSend = allowed, calibratedInputTokens = 100_000),
                emptyHistoryDescriptor(),
            ))
            assertEquals(allowed, seeded.allowUnmeasuredContextSend)
            assertEquals(100_000, seeded.calibratedInputTokens)
        }
        val oldBundle = AgentRuntimeWire.toLegacyBundle(
            request.copy(allowUnmeasuredContextSend = true), emptyHistoryDescriptor(),
        ).apply { remove("allow_unmeasured_context_send") }
        assertFalse(AgentRuntimeWire.runRequestFromBundle(oldBundle).allowUnmeasuredContextSend)
    }

    @Test
    fun largeResultTranscriptUsesFileDescriptorAndStaysOutOfBinderBundle() {
        val transcript = List(20) { index ->
            AgentModelClient.ConversationMessage(
                role = "assistant",
                content = "answer-$index-${"x".repeat(20_000)}",
            )
        }
        val result = AgentRuntimeWire.RunResult(
            runId = "run-large-transcript",
            ok = true,
            content = "final-answer",
            transcript = transcript,
        )

        AgentRuntimeTranscriptTransfer.prepare(
            RuntimeEnvironment.getApplication(),
            transcript,
        ).use { prepared ->
            val bundle = AgentRuntimeWire.toBundle(result, prepared.descriptor)
            val parcel = Parcel.obtain()
            try {
                parcel.writeBundle(bundle)
                assertTrue(parcel.dataSize() < 64_000)
            } finally {
                parcel.recycle()
            }

            assertNull(bundle.getString(AgentRuntimeWire.KEY_TRANSCRIPT_JSON))
            val roundTripped = AgentRuntimeWire.runResultFromBundle(bundle)
            assertEquals(result.runId, roundTripped.runId)
            assertEquals(result.ok, roundTripped.ok)
            assertEquals(result.content, roundTripped.content)
            assertEquals(transcript.size, roundTripped.transcript.size)
            assertEquals(transcript.first().content, roundTripped.transcript.first().content)
            assertEquals(transcript.last().content, roundTripped.transcript.last().content)
        }
    }

    @Test
    fun entryToolCallAndResultBundlesRoundTripWithoutImages() {
        val call = AgentRuntimeWire.EntryToolCall(
            callId = "entry-1",
            name = "read_memory",
            argumentsJson = """{"keywords":"地址"}""",
        )
        val roundTrippedCall = AgentRuntimeWire.entryToolCallFromBundle(
            AgentRuntimeWire.entryToolCallToBundle(call)
        )
        assertEquals(call, roundTrippedCall)

        val result = AgentModelClient.ToolResult(
            content = """{"ok":true,"items":[]}""",
            sensitive = true,
        )
        val (callId, roundTrippedResult) = AgentRuntimeWire.entryToolResultFromBundle(
            AgentRuntimeWire.entryToolResultToBundle(call.callId, result)
        )
        assertEquals(call.callId, callId)
        assertEquals(result, roundTrippedResult)
    }

    @Test
    fun hostCapabilitiesAndHostMessagesRoundTrip() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "host-run",
            prompt = "打开同声传译",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
                systemPrompt = "",
            ),
            images = emptyList(),
            hostCapabilities = setOf(
                AgentHostCapabilities.AIASST_VISION_APP_FUNCTIONS,
                AgentHostCapabilities.EXTERNAL_AGENT,
            ),
        )
        val decoded = AgentRuntimeWire.incomingRunRequestFromBundle(
            AgentRuntimeWire.toBundle(request, emptyList(), emptyHistoryDescriptor()),
        ).request
        assertEquals(request.hostCapabilities, decoded.hostCapabilities)

        val call = AgentHostCall("call-1", "xiaomi_external_agent", "{\"action\":\"probe\"}")
        assertEquals(call, AgentRuntimeWire.hostCallFromBundle(AgentRuntimeWire.hostCallToBundle(call)))
        val event = AgentHostEvent("call-1", "text_delta", "session-1", "你好")
        assertEquals(event, AgentRuntimeWire.hostEventFromBundle(AgentRuntimeWire.hostEventToBundle(event)))
        val result = AgentHostResult(
            callId = "call-1",
            ok = false,
            payload = "{}",
            errorCode = "TEST",
            errorMessage = "failed",
            retryable = true,
        )
        assertEquals(result, AgentRuntimeWire.hostResultFromBundle(AgentRuntimeWire.hostResultToBundle(result)))
    }

}
