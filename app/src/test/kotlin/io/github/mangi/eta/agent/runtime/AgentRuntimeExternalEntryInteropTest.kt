package io.github.mangi.eta.agent.runtime

import android.os.Bundle
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.data.model.ReasoningEffort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 外部入口按 3.4.4 契约发来的请求，逐字段钉住。
 *
 * 请求体照抄 MiAIPlus（超级小爱中转器）的 `EtaBridge.startRequest`：不带地址、密钥、模型名，
 * 不带 history 文件描述符（内联空数组），敏感工具用旧键 `device_sensitive_read_tools` 声明，
 * 归档载荷用 `external_archive` + `conversationKey = miaiplus:<runId>`。这份形状漂移的代价是
 * 接管方只看到一条没有原因的失败，所以在这里锁死；模型由本进程接手后的取值另见
 * [AgentRuntimeRequestConfigResolverTest]。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentRuntimeExternalEntryInteropTest {
    /** MiAIPlus 交给 Eta 的任务前缀：说明用户不在 Eta 界面、不能追问、不要做不可逆操作。 */
    private val brief = "[委派任务] 这是小爱助手经 MiAIPlus 转交的任务。" +
        "用户此刻不在 Eta 界面，无法回答追问，请直接自主完成。" +
        "缺少关键信息时不要替用户做高风险选择，在最终回答里说明缺什么。" +
        "除非任务明确要求，不要执行支付、转账、删除、卸载或对外发送消息等不可逆操作。" +
        "最终回答会由小爱转述给用户：先给结论，再列关键事实，尽量简短，不要使用表格。\n\n任务："

    private val task = "查一下明天从杭州到上海的早班高铁，把车次和时间告诉我，别买票。"

    /** 与 MiAIPlus `startRequest` 同形；`privileged` 即它传给 `run()` 的特权标记。 */
    private fun startRequest(runId: String, privileged: Boolean): Bundle = Bundle().apply {
        putString("run_id", runId)
        putString("prompt", brief + task)
        putString("operation", "chat")
        // 请求只能收紧用户在 Eta 里放行的能力；Eta 再与自身开关取交集。
        putBoolean("terminal_tools", privileged)
        putBoolean("device_sensitive_read_tools", privileged)
        putBoolean("device_sensitive_action_tools", privileged)
        putBoolean("browser_tools", true)
        putBoolean("device_direct_tools", true)
        putBoolean("subagent_tools", true)
        putBoolean("auto_compaction_enabled", true)
        putBoolean("supports_search_suggestions", false)
        putParcelableArrayList("history", ArrayList<Bundle>())
        putParcelableArrayList("images", ArrayList<Bundle>())
        putBundle(
            "handoff",
            Bundle().apply {
                putString("handoff_id", runId)
                putString("handoff_source", "eta_voice")
                // 每次委派一个独立会话，标题取用户任务的前 40 字（MiAIPlus 侧同样截断）。
                putString(
                    "handoff_payload",
                    AgentExternalArchivePayload(
                        userText = task,
                        conversationKey = "miaiplus:$runId",
                        title = task.take(40),
                    ).toJson(),
                )
                putBoolean("handoff_dismiss_entry_surface_on_foreground_operation", false)
            },
        )
    }

    @Test
    fun delegatedRequestDecodesWithoutModelCredentials() {
        val incoming = AgentRuntimeWire.incomingRunRequestFromBundle(startRequest("run-miaiplus", true))
        val request = incoming.request

        assertEquals("run-miaiplus", request.runId)
        assertEquals(brief + task, request.prompt)
        assertTrue(incoming.images.isEmpty())
        assertTrue(request.history.isEmpty())
        // 没有模型凭证：由本进程用自己的模型接手，而不是把空配置发出去换一个 401。
        assertEquals("", request.config.baseUrl)
        assertEquals("", request.config.model)
        assertTrue(AgentRuntimeRequestConfigResolver.requiresSavedRuntimeConfig(request))
        assertFalse(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request))
    }

    @Test
    fun delegatedRequestKeepsLegacyToolDeclaration() {
        val privileged = AgentRuntimeWire.runRequestFromBundle(startRequest("run-privileged", true)).config
        // 旧键 device_sensitive_read_tools 落到个人数据组，device_direct_tools 落到设备组。
        assertEquals(true, privileged.personalTools)
        assertEquals(true, privileged.deviceTools)
        assertEquals(true, privileged.terminalTools)

        val plain = AgentRuntimeWire.runRequestFromBundle(startRequest("run-plain", false)).config
        // 非特权委派只关掉这两个键；漏读旧键就会按用户默认值放行敏感读取。
        assertEquals(false, plain.personalTools)
        assertEquals(false, plain.terminalTools)
        // 直达工具 MiAIPlus 一律声明开启，与特权无关。
        assertEquals(true, plain.deviceTools)
    }

    @Test
    fun savedModelTakesOverWithoutWideningEntryTools() {
        val request = AgentRuntimeWire.runRequestFromBundle(startRequest("run-saved", false))
        val saved = AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "saved-key",
            model = "saved-model",
            systemPrompt = "Eta 自己的提示词",
            thinkingEnabled = true,
            reasoningEffort = ReasoningEffort.HIGH,
        )

        val resolved = AgentRuntimeRequestConfigResolver.applySavedRuntimeConfig(request, saved)

        assertEquals("saved-model", resolved.config.model)
        assertEquals("saved-key", resolved.config.apiKey)
        assertEquals("Eta 自己的提示词", resolved.config.systemPrompt)
        assertEquals(ReasoningEffort.HIGH, resolved.config.reasoningEffort)
        // 入口声明的组原样保留，随后与用户开关取交集：这条路径不可能放宽能力。
        assertEquals(false, resolved.config.personalTools)
        assertEquals(false, resolved.config.terminalTools)
    }

    @Test
    fun archiveIdentitySurvivesHeaderOnlyDrain() {
        val request = AgentRuntimeWire.runRequestFromBundle(startRequest("run-archive", false))
        val handoff = request.handoff!!
        assertEquals(AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE, handoff.source)

        val completed = AgentRuntimeWire.CompletedRun(
            handoff = handoff,
            result = AgentRuntimeWire.RunResult(
                runId = "run-archive",
                ok = true,
                content = "G7501 07:12 杭州东 → 上海虹桥 08:07",
                reasoningContent = "查车次",
            ),
            createdAt = 1L,
        )
        val page = AgentRuntimeWire.completedRunsToBundle(listOf(completed), headersOnly = true)
        val entry = page.getParcelableArrayList("results", Bundle::class.java)!!.single()
        val decoded = AgentRuntimeWire.completedRunFromBundle(entry)

        // MiAIPlus 靠 handoff_source + conversationKey 前缀认出哪条是自己的遗留结果。
        assertEquals("eta_voice", decoded.handoff.source)
        val payload = AgentExternalArchivePayload.from(decoded.handoff.payload)!!
        assertEquals("miaiplus:run-archive", payload.conversationKey)
        assertEquals("run-archive", decoded.result.runId)
        assertTrue(decoded.result.ok)
        assertEquals("", decoded.result.content)
    }
}
