package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.delegation.SubAgentRunner
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runtime request assertions complement (but are not replaced by) the Python wiring contracts. */
class AgentInteractiveModePromptTest {
    @Test
    fun switchChangesOnlyExistingBaseSystemMessageAndKeepsQuestionDiscipline() {
        for (persona in listOf("", "Custom persona")) {
            for (terminal in listOf(false, true)) {
                for (browser in listOf(false, true)) {
                    for (delegation in listOf(false, true)) {
                        val config = config().copy(systemPrompt = persona, terminalTools = terminal, browserTools = browser)
                        // 断言的是提示内容与条数，与分层加载无关：所有组视为已打开，
                        // 否则 terminal/browser 的指引块根本不会出现，下面的条数公式会全部落空。
                        fun systems(enabled: Boolean) = AgentPromptBuilder.buildSystemMessages(
                            config, SkillContext.EMPTY, AgentMemoryContext.DISABLED, rootAvailable = false,
                            delegationAvailable = delegation, interactiveModeEnabled = enabled,
                            openedToolGroups = AgentToolGroups.allIds,
                        )
                        val off = systems(false)
                        val on = systems(true)
                        val defaults = AgentPromptBuilder.buildSystemMessages(
                            config, SkillContext.EMPTY, AgentMemoryContext.DISABLED, rootAvailable = false,
                            delegationAvailable = delegation,
                            openedToolGroups = AgentToolGroups.allIds,
                        )
                        assertEquals(off.toString(), defaults.toString())
                        // 基线条数随内置工具族增长（例如网页搜索/正文读取），
                        // 用关掉所有可选族时的条数当基线，测试只关心「交互模式开关不改条数」。
                        val baseline = AgentPromptBuilder.buildSystemMessages(
                            config.copy(systemPrompt = "", terminalTools = false, browserTools = false),
                            SkillContext.EMPTY, AgentMemoryContext.DISABLED, rootAvailable = false,
                            delegationAvailable = false,
                            openedToolGroups = AgentToolGroups.allIds,
                        ).length()
                        // browserTools 现在贡献两段提示（fetch_url/web_search 一段 + browser_use 一段）。
                        val expectedCount = baseline + (if (persona.isNotBlank()) 1 else 0) +
                            (if (delegation) 1 else 0) + (if (terminal) 1 else 0) + (if (browser) 2 else 0)
                        assertEquals(expectedCount, off.length())
                        assertEquals(off.length(), on.length())
                        val offContents = (0 until off.length()).map { off.getJSONObject(it).getString("content") }
                        val onContents = (0 until on.length()).map { on.getJSONObject(it).getString("content") }
                        // 提示已拆成逐段 system 消息：开关只应改写承载交互模式条款的那一条。
                        val changed = offContents.indices.filter { offContents[it] != onContents[it] }
                        assertEquals("开关只应改写交互模式所在消息", 1, changed.size)
                        val offGuidance = offContents[changed.single()]
                        val onGuidance = onContents[changed.single()]
                        assertTrue(onGuidance.contains("交互模式已开启"))
                        assertTrue(onGuidance.contains("无法从上下文可靠推断的关键歧义"))
                        assertTrue(onGuidance.contains("2-8 个互不重叠且可执行的选项"))
                        assertTrue(onGuidance.contains("不为交互而多问"))
                        assertTrue(offGuidance.contains("交互模式已关闭"))
                        assertTrue(offGuidance.contains("仍须用 ask_user 澄清"))
                        for (guidance in listOf(offGuidance, onGuidance)) {
                            assertTrue(guidance.contains("不改变任何工具权限"))
                            assertTrue(guidance.contains("前台、后台、每次询问（ASK）执行偏好"))
                            assertTrue(guidance.contains("不要用 ask_user 询问执行位置"))
                        }
                        val offDiscipline = offContents.single { it.contains("立即调用工具") }
                        val onDiscipline = onContents.single { it.contains("立即调用工具") }
                        assertEquals(offDiscipline, onDiscipline)
                        assertQuestionDiscipline(offDiscipline)
                    }
                }
            }
        }
    }

    @Test
    fun initialMessagesForwardSwitchWithoutMovingHistoryOrCurrentInput() {
        val history = listOf(
            AgentModelClient.ConversationMessage("user", "old question"),
            AgentModelClient.ConversationMessage("assistant", "old answer"),
        )
        fun initial(enabled: Boolean) = AgentPromptBuilder.buildInitialMessages(
            config = config(), prompt = "current question", images = emptyList(), history = history,
            skillContext = SkillContext.EMPTY, interactiveModeEnabled = enabled,
        )
        val off = initial(false)
        val on = initial(true)
        // 系统消息逐段下发（核心策略、报告策略、记忆、技能、组索引等），条数由实际前缀决定。
        val systemCount = on.length() - 3
        assertEquals(
            List(systemCount) { "system" } + listOf("user", "assistant", "user"),
            (0 until on.length()).map { on.getJSONObject(it).getString("role") },
        )
        assertEquals(off.length(), on.length())
        val onGuidance = on.systemContents().single { it.contains("交互模式已开启") }
        val offGuidance = off.systemContents().single { it.contains("交互模式已关闭") }
        assertTrue(onGuidance.contains("无法从上下文可靠推断的关键歧义"))
        assertTrue(offGuidance.contains("仍须用 ask_user 澄清"))
        for (index in 0 until off.length()) {
            val offMessage = off.getJSONObject(index)
            val onMessage = on.getJSONObject(index)
            if (index < systemCount && offMessage.getString("content").contains("交互模式已")) continue
            assertEquals(offMessage.toString(), onMessage.toString())
        }
        assertEquals("old question", on.getJSONObject(systemCount).getString("content"))
        assertEquals("old answer", on.getJSONObject(systemCount + 1).getString("content"))
        assertEquals("current question", on.getJSONObject(systemCount + 2).getString("content"))
    }

    @Test
    fun completeKeepsFrozenPolicyAcrossRealRoundsAndDoesNotFilterQuestionTool() {
        val catalogs = mutableMapOf<Boolean, List<String>>()
        for (enabled in listOf(false, true)) {
            var selectedMode = enabled
            var rootAvailable = true
            var captures = 0
            val provider = CapturingProvider()
            val executed = mutableListOf<String>()
            val result = AgentModelClient.complete(
                // Root 那条指引现在跟着终端组走：没有 shell/文件工具在场时它无从执行，
                // 因此不会进前缀。这里要观察「提示随能力快照每轮重建」，就得让终端组真的打开。
                config = config().copy(terminalTools = true), prompt = "complete task", provider = provider,
                interactiveModeEnabled = selectedMode,
                openedToolGroupsProvider = { setOf(AgentToolGroups.TERMINAL_GROUP.id) },
                capabilitiesProvider = {
                    captures++
                    AgentToolCapabilities(rootAvailable = rootAvailable)
                },
                toolExecutor = AgentModelClient.ToolExecutor { call ->
                    executed += call.name
                    // Simulate the owner changing its selection while tools execute; this run stays frozen.
                    selectedMode = !selectedMode
                    rootAvailable = !rootAvailable
                    AgentModelClient.ToolResult("{\"ok\":true}")
                },
            )
            assertEquals("done", result.content)
            assertEquals(listOf("get_current_context", "ask_user"), executed)
            assertEquals(3, provider.messages.size)
            // 首轮复用发送前捕获的初始快照（未执行任何工具，能力不可能变），之后每轮各取一次：
            // 3 轮 = 1 次初始 + 第 2/3 轮各 1 次。
            assertEquals(3, captures)
            provider.messages.forEachIndexed { round, messages ->
                val systemContents = messages.systemContents()
                val guidance = systemContents.single { it.contains("交互模式已") }
                val discipline = systemContents.single { it.contains("立即调用工具") }
                assertTrue(guidance.contains(if (enabled) "交互模式已开启" else "交互模式已关闭"))
                assertFalse(guidance.contains(if (enabled) "交互模式已关闭" else "交互模式已开启"))
                assertQuestionDiscipline(discipline)
                assertEquals(round != 1, discipline.contains("相关应用私有文件与数据库"))
                // 基础策略 / 报告策略（含交互模式条款）/ 终端指引 / 记忆 / Skills / 延迟组索引各一条。
                assertEquals(6, systemContents.size)
            }
            provider.tools.forEach { assertTrue(it.toolNames().contains("ask_user")) }
            catalogs[enabled] = provider.tools.map { it.toString() }
        }
        // The exact same capability snapshots yield the exact same schemas in either mode.
        assertEquals(catalogs[false], catalogs[true])
    }

    @Test
    fun defaultModelCallRemainsOffAndActualChildRunnerReceivesNoInteractivePolicy() {
        val parent = CapturingProvider(textOnly = true)
        AgentModelClient.complete(
            config = config(), prompt = "parent", provider = parent, interactiveModeEnabled = true,
            toolExecutor = AgentModelClient.ToolExecutor { error("no tools expected") },
        )
        assertTrue(parent.messages.single().toString().contains("交互模式已开启"))

        val defaultCall = CapturingProvider(textOnly = true)
        AgentModelClient.complete(
            config = config(), prompt = "other caller", provider = defaultCall,
            toolExecutor = AgentModelClient.ToolExecutor { error("no tools expected") },
        )
        assertTrue(defaultCall.messages.single().toString().contains("交互模式已关闭"))
        assertFalse(defaultCall.messages.single().toString().contains("交互模式已开启"))

        val child = CapturingProvider(textOnly = true)
        assertEquals("done", SubAgentRunner.run(
            config = config(), prompt = "child task",
            tools = AgentToolCatalog.build(terminalTools = false, browserTools = false),
            executor = AgentModelClient.ToolExecutor { error("no tools expected") },
            controller = AgentRunController(), provider = child, compactPolicy = AgentLoop.CompactPolicy.Disabled,
        ))
        assertFalse(child.messages.single().toString().contains("交互模式"))
        assertFalse(child.tools.single().toolNames().contains("ask_user"))
        assertEquals(1, child.messages.single().systemContents().size)
    }

    @Test
    fun overheadAndProtocolPreviewCountTheSamePromptPolicyAndUnfilteredSchemas() {
        val config = config()
        val caps = AgentToolCapabilities(rootAvailable = false)
        val catalog = AgentToolCatalog.build(
            // 能力族必须与 estimate 内部按 config 推导的一致：延迟组索引里的 tools_use_group
            // 会枚举「开关允许但还没打开」的组，少一个开关就少一个枚举项，token 也就对不上。
            terminalTools = config.terminalTools, browserTools = config.browserTools,
            screenTools = config.screenTools, deviceTools = config.deviceTools,
            personalTools = config.personalTools,
            skillGitHubDiscovery = true, skillGitHubInstall = true, capabilities = caps,
        )
        val overheads = mutableListOf<Int>()
        val promptTokens = mutableListOf<Int>()
        for (enabled in listOf(false, true)) {
            val systems = AgentPromptBuilder.buildSystemMessages(
                config, SkillContext.EMPTY, AgentMemoryContext.DISABLED, rootAvailable = false,
                interactiveModeEnabled = enabled,
                // estimate 内部按同一份用户开关生成「已关闭能力」说明；这里必须同源，
                // 否则两边的系统提示差一条，token 就不可能相等。
                disabledCapabilities = AgentModelClient.ToolCapabilitySwitches.capture().toDisabledState(),
            )
            val systemTokens = systems.systemContents().sumOf { content ->
                AgentContextBudget.countMessage(AgentModelClient.ConversationMessage("system", content))
            }
            var preview = -1
            val overhead = AgentRequestOverhead.estimate(
                config = config, capabilities = caps, interactiveModeEnabled = enabled,
                onProtocolPreview = { preview = it },
            )
            assertEquals(systemTokens + AgentContextBudget.countTokens(catalog.toString()), overhead)
            assertEquals(AgentWireRequestEstimate.measure(
                AgentWireRequestEstimate.previewBody(config, systems, catalog),
                AgentWireRequestEstimate.endpoint(config),
            ).tokens, preview)
            overheads += overhead
            promptTokens += systemTokens
        }
        assertNotEquals(promptTokens[0], promptTokens[1])
        assertEquals(promptTokens[1] - promptTokens[0], overheads[1] - overheads[0])
    }

    private fun assertQuestionDiscipline(guidance: String) {
        for (clause in listOf(
            "立即调用工具", "不要先输出计划、解释或中间进度",
            "缺少会影响执行结果的关键信息时，再简短询问，不猜测关键参数",
            "需要用户补充时只用 ask_user 提一个关键问题，并单独成批调用、不和其它工具混在同一批",
            "能由上下文合理推断的细节直接处理，不为此追问",
            "把推荐项只当参考，不自动替用户选择",
            "用户说“你看着办”只授权当前这一个具体问题，不等于扩大设备权限或同意其它操作",
            "子代理不能直接向你提问",
        )) assertTrue("Missing existing question discipline: $clause", guidance.contains(clause))
    }

    private class CapturingProvider(private val textOnly: Boolean = false) : AgentProviderClient {
        override val id = "interactive-mode-test"
        override val capabilities = ProviderCapabilities(
            EndpointKind.CHAT_COMPLETIONS, true, true, false, false, false, false,
        )
        val messages = mutableListOf<JSONArray>()
        val tools = mutableListOf<JSONArray>()
        override fun complete(
            request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            messages += JSONArray(request.messages.toString())
            tools += JSONArray(request.tools.toString())
            val round = messages.size
            if (textOnly || round == 3) return ProviderResponse(
                JSONObject().put("role", "assistant").put("content", "done").put("finish_reason", "stop"),
            )
            check(round <= 2) { "Unexpected extra model round" }
            val name = if (round == 1) "get_current_context" else "ask_user"
            val arguments = if (round == 1) "{}" else JSONObject()
                .put("title", "Choose target").put("question", "Which target should be used?")
                .put("options", JSONArray()
                    .put(JSONObject().put("id", "a").put("label", "Target A"))
                    .put(JSONObject().put("id", "b").put("label", "Target B"))).toString()
            val call = JSONObject().put("id", "call-$round").put("type", "function")
                .put("function", JSONObject().put("name", name).put("arguments", arguments))
            return ProviderResponse(JSONObject().put("role", "assistant").put("content", "")
                .put("tool_calls", JSONArray().put(call)).put("finish_reason", "tool_calls"))
        }
    }

    private fun config() = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1", apiKey = "test-key", model = "test-model",
        systemPrompt = "", terminalTools = false, browserTools = false, supportsVision = true,
    )

    private fun JSONArray.systemContents(): List<String> = (0 until length())
        .map { getJSONObject(it) }.filter { it.optString("role") == "system" }.map { it.getString("content") }

    private fun JSONArray.toolNames(): Set<String> = (0 until length())
        .map { getJSONObject(it).getJSONObject("function").getString("name") }.toSet()
}
