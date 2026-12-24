package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.AgentSensitiveToolPolicy
import io.github.mangi.eta.agent.model.AgentToolGroup
import io.github.mangi.eta.agent.model.AgentToolGroupCatalog
import io.github.mangi.eta.agent.model.AgentToolDocsBudget
import io.github.mangi.eta.agent.model.AgentToolGroups
import io.github.mangi.eta.agent.model.AgentToolSearchCatalog
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 缓存优先档的转发入口 `tool_call`。
 *
 * 它只多一层「真实名解析 + 组加载校验 + 真实 schema 校验」，随后必须交回 [AgentLocalTools.execute]：
 * 危险操作确认、准入闸门、Root 判定都按**内层真实名**再跑一遍。壳名字一旦漏进这些闸门，
 * `tool_call` 就成了脱敏与确认的旁路——这是本档唯一不能回退的安全项。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentLocalToolsGroupCallTest {
    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    @Before fun resetPreferences() {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        // 执行侧的组闸门与单工具禁用集都读 Prefs；同 sandbox 的其它测试类可能留下旧值。
        Prefs.localAgentPreferences()?.edit()?.clear()?.commit()
        Prefs.initLocal(context)
    }

    private fun tools(
        terminal: Boolean = true,
        device: Boolean = true,
        dynamicGroups: List<AgentToolGroup> = emptyList(),
        confirm: (String, String) -> ToolExecutionDecision? = { _, _ -> null },
        admission: (String) -> ToolExecutionDecision = { ToolExecutionDecision.Allow },
        mcpSchemas: (String) -> JSONArray = { JSONArray() },
        mcpExecutor: ((AgentModelClient.ToolCall) -> AgentModelClient.ToolResult)? = null,
        mcpAlwaysLoad: Set<String> = emptySet(),
        mcpUnavailable: Map<String, String> = emptyMap(),
        searchDescriptions: Map<String, String> = emptyMap(),
        openedGroups: Set<String> = emptySet(),
        nativeGroups: Set<String> = emptySet(),
    ): AgentLocalTools = AgentLocalTools(
        context = RuntimeEnvironment.getApplication() as Context,
        logger = NoOpLogger,
        browserRunId = "group-call-run",
        terminalToolsEnabled = { terminal },
        deviceToolsEnabled = { device },
        dynamicToolGroups = { dynamicGroups },
        groupToolsViaCall = true,
        confirmDangerousOperation = confirm,
        beforeToolExecution = admission,
        mcpToolSchemas = mcpSchemas,
        mcpToolExecutor = mcpExecutor,
        mcpAlwaysLoadNames = { mcpAlwaysLoad },
        mcpUnavailableServers = { mcpUnavailable },
        toolSearchDescriptions = { searchDescriptions },
        initiallyOpenedToolGroups = openedGroups,
        nativeGroupsProvider = { nativeGroups },
    )

    private fun mcpServer(): AgentToolGroup = AgentToolGroup(
        id = AgentToolGroups.mcpGroupId("demo"),
        summary = "demo server",
        toolNames = setOf("demo_tool"),
        label = "demo",
    )

    /** MCP 快照按单组渲染出的真实 schema：q 必填，转发入口靠它校验 arguments。 */
    private fun mcpDemoSchemas(): JSONArray =
        JSONArray().put(
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", "demo_tool")
                        .put("description", "demo server 提供的工具")
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put("properties", JSONObject().put("q", JSONObject().put("type", "string")))
                                .put("required", JSONArray().put("q")),
                        ),
                ),
        )

    private fun open(tools: AgentLocalTools, groupId: String): JSONObject =
        JSONObject(
            tools.execute(
                AgentModelClient.ToolCall(
                    "open-$groupId",
                    AgentToolGroupCatalog.USE_GROUP,
                    JSONObject().put("group", groupId).toString(),
                ),
            ).content,
        )

    /** 组加载后按工具取参数文档：回执只带该工具一条，避免整组 schema 撞上工具结果上限。 */
    private fun doc(tools: AgentLocalTools, groupId: String, tool: String): JSONObject =
        JSONObject(
            tools.execute(
                AgentModelClient.ToolCall(
                    "doc-$tool",
                    AgentToolGroupCatalog.USE_GROUP,
                    JSONObject().put("group", groupId).put("tool", tool).toString(),
                ),
            ).content,
        )

    private fun forward(tools: AgentLocalTools, name: String, arguments: JSONObject): JSONObject =
        JSONObject(
            tools.execute(
                AgentModelClient.ToolCall(
                    "forward-1",
                    AgentToolGroupCatalog.CALL,
                    JSONObject().put("name", name).put("arguments", arguments).toString(),
                ),
            ).content,
        )

    @Test fun unloadedGroupTellsTheModelHowToRecover() {
        val tools = tools()
        try {
            val result = forward(tools, "stat_file", JSONObject().put("path", "/sdcard"))
            assertEquals("TOOL_GROUP_NOT_LOADED", result.getString("code"))
            assertTrue(
                "错误必须给出可自救的下一步",
                result.getString("message").contains("tools_use_group(group=terminal)"),
            )
        } finally {
            tools.close()
        }
    }

    @Test fun aGroupRecoveredFromHistoryIsCallableWithoutOpeningItAgain() {
        // 跨 run 恢复：目录侧按历史回执把组算作已打开，执行侧种子必须同步，
        // 否则模型按目录直接 tool_call 会撞上 TOOL_GROUP_NOT_LOADED 又白开一轮。
        val executed = mutableListOf<String>()
        val server = mcpServer()
        val tools = tools(
            dynamicGroups = listOf(server),
            openedGroups = setOf(server.id),
            mcpSchemas = { mcpDemoSchemas() },
            mcpExecutor = { call ->
                executed += call.name
                AgentModelClient.ToolResult("""{"ok":true}""")
            },
        )
        try {
            val result = forward(tools, "demo_tool", JSONObject().put("q", "x"))
            assertTrue(result.getBoolean("ok"))
            assertEquals(listOf("demo_tool"), executed)
        } finally {
            tools.close()
        }
    }

    @Test fun selfRecursionIsRefused() {
        val tools = tools()
        try {
            val result = forward(tools, AgentToolGroupCatalog.CALL, JSONObject())
            assertEquals("INVALID_ARGUMENT", result.getString("code"))
            assertTrue(result.getString("message").contains("不能调用自身"))
        } finally {
            tools.close()
        }
    }

    @Test fun blankAndUnknownNamesAreRefused() {
        val tools = tools()
        try {
            assertEquals("INVALID_ARGUMENT", forward(tools, "  ", JSONObject()).getString("code"))
            assertEquals("UNKNOWN_TOOL", forward(tools, "no_such_tool", JSONObject()).getString("code"))
        } finally {
            tools.close()
        }
    }

    @Test fun argumentsAreValidatedAgainstTheRealGroupSchema() {
        val tools = tools()
        try {
            assertTrue(open(tools, AgentToolGroups.TERMINAL_GROUP.id).getBoolean("ok"))
            // 工具不在 tools 里，主校验器看不到它；转发入口必须自己按组内真实 schema 校验。
            val result = forward(tools, "stat_file", JSONObject())
            assertEquals("INVALID_ARGUMENT", result.getString("code"))
            assertTrue(
                "应原样转达校验器的措辞",
                result.getString("message").contains("缺少必填字段 path"),
            )
        } finally {
            tools.close()
        }
    }

    @Test fun groupLoadReceiptCarriesDocsWithinBudgetAndFetchesTheRestOnDemand() {
        val tools = tools()
        try {
            val receipt = open(tools, AgentToolGroups.TERMINAL_GROUP.id)
            assertTrue(receipt.getBoolean("ok"))
            assertEquals("now", receipt.getString("available"))
            assertEquals(AgentToolGroupCatalog.CALL, receipt.getString("call_via"))
            assertEquals(
                AgentToolGroups.groupUsage(AgentToolGroups.TERMINAL_GROUP.id),
                receipt.getString("usage"),
            )
            val usable = (0 until receipt.getJSONArray("tools").length())
                .map { receipt.getJSONArray("tools").getString(it) }
            assertTrue("stat_file 应可经转发调用", "stat_file" in usable)

            // 组加载只有组名、没有相关性信号，所以是全有或全无：整组装得下就带全部文档，
            // 装不下就整段不附（只列名字），由模型按真正要用的工具名批量取。
            val receiptDocs = receipt.optJSONArray("tool_docs")
            val documented = receiptDocs?.let { array ->
                (0 until array.length()).map { array.getJSONObject(it).getString("name") }
            }.orEmpty()
            val omitted = receipt.optJSONArray("docs_omitted")?.let { array ->
                (0 until array.length()).map { array.getString(it) }
            }.orEmpty()
            assertTrue("组加载不能只附部分文档再把剩下的塞进 docs_omitted", omitted.isEmpty())
            assertTrue(
                "要么整组文档都给，要么一条都不给",
                receiptDocs == null || usable.all { it in documented },
            )
            if (receiptDocs != null) {
                assertTrue(
                    "随回执下发的文档不得超预算",
                    receiptDocs.toString().length <= AgentToolDocsBudget.MAX_CHARS,
                )
            }

            // 按工具取到的必须是真实 schema，且只含这一条，转发入口靠它校验 arguments。
            val docReceipt = doc(tools, AgentToolGroups.TERMINAL_GROUP.id, "stat_file")
            assertTrue(docReceipt.getBoolean("ok"))
            val docs = docReceipt.getJSONArray("tool_docs")
            assertEquals(1, docs.length())
            val statFile = docs.getJSONObject(0)
            assertEquals("stat_file", statFile.getString("name"))
            assertTrue(statFile.getString("description").isNotEmpty())
            val required = statFile.getJSONObject("parameters").getJSONArray("required")
            assertTrue((0 until required.length()).any { required.getString(it) == "path" })
        } finally {
            tools.close()
        }
    }

    /**
     * 真实组的加载回执按原文计长：超过工具结果入历史上限会被头尾截断，
     * schema 拦腰断裂比不附文档更糟（模型会照残缺参数发必然失败的调用）。
     * 组加载只有组名，所以要么整组装下、要么整段不附——不能出现半份名单带半份文档。
     */
    @Test fun everyOpenableGroupReceiptStaysWithinHistoryCap() {
        val tools = tools()
        try {
            var opened = 0
            AgentToolGroups.deferredGroups.forEach { group ->
                val content = tools.execute(
                    AgentModelClient.ToolCall(
                        "cap-${group.id}",
                        AgentToolGroupCatalog.USE_GROUP,
                        JSONObject().put("group", group.id).toString(),
                    ),
                ).content
                val receipt = JSONObject(content)
                if (!receipt.optBoolean("ok")) return@forEach
                opened += 1
                assertTrue(
                    "${group.id} 组回执 ${content.length} 超过历史上限",
                    content.length <= AgentToolDocsBudget.HISTORY_CAP,
                )
                assertFalse(
                    "${group.id} 组只附了部分文档：要么全给，要么整段不给",
                    receipt.has("docs_omitted"),
                )
            }
            assertTrue("测试环境至少要能打开一个延迟组，否则本用例空跑", opened > 0)
        } finally {
            tools.close()
        }
    }

    @Test fun severalToolsCanBeDocumentedInOneCall() {
        // `tool` 支持逗号分隔：一次往返取多个工具的参数，省掉逐个取文档的轮次。
        val tools = tools()
        try {
            assertTrue(open(tools, AgentToolGroups.TERMINAL_GROUP.id).getBoolean("ok"))
            val receipt = JSONObject(
                tools.execute(
                    AgentModelClient.ToolCall(
                        "doc-many",
                        AgentToolGroupCatalog.USE_GROUP,
                        JSONObject()
                            .put("group", AgentToolGroups.TERMINAL_GROUP.id)
                            .put("tool", "stat_file,read_file")
                            .toString(),
                    ),
                ).content,
            )
            assertTrue(receipt.getBoolean("ok"))
            val names = (0 until receipt.getJSONArray("tool_docs").length())
                .map { receipt.getJSONArray("tool_docs").getJSONObject(it).getString("name") }
            assertEquals(listOf("stat_file", "read_file"), names)
        } finally {
            tools.close()
        }
    }

    @Test fun unknownToolDocRequestListsAvailableNames() {
        val tools = tools()
        try {
            assertTrue(open(tools, AgentToolGroups.TERMINAL_GROUP.id).getBoolean("ok"))
            val result = doc(tools, AgentToolGroups.TERMINAL_GROUP.id, "no_such_tool")
            assertEquals("UNKNOWN_TOOL", result.getString("code"))
            assertTrue(
                (0 until result.getJSONArray("available_tools").length())
                    .any { result.getJSONArray("available_tools").getString(it) == "stat_file" },
            )
        } finally {
            tools.close()
        }
    }

    @Test fun dangerousConfirmationSeesTheInnerToolName() {
        val seen = mutableListOf<Pair<String, String>>()
        val tools = tools(confirm = { name, arguments ->
            seen += name to arguments
            // 确认闸门对每个工具都会跑一遍（含 tools_use_group 与 tool_call 壳本身），
            // 只有内层真实名才该被判为危险。
            if (name == "manage_file") {
                ToolExecutionDecision.Reject(AgentDangerousOperationPolicy.CONFIRM_CODE, "先取得用户同意")
            } else {
                null
            }
        })
        try {
            // 删除是致命风险；闸门拒绝后不会真的执行，路径只是判定用的样本。
            val inner = JSONObject().put("action", "delete").put("path", "/sdcard/eta-group-call-sample")
            val outer = JSONObject().put("name", "manage_file").put("arguments", inner)
            assertFalse(
                "壳名字看不出破坏性——这正是不能拿它做判定的原因",
                AgentRiskPolicy.assess(AgentToolGroupCatalog.CALL, outer.toString()).requiresConfirmation,
            )
            assertTrue(AgentRiskPolicy.assess("manage_file", inner.toString()).requiresConfirmation)

            assertTrue(open(tools, AgentToolGroups.DEVICE_GROUP.id).getBoolean("ok"))
            val result = forward(tools, "manage_file", inner)
            // 只有 manage_file 会被拒：拿到这个码就证明闸门看到的是内层真实名。
            assertEquals(AgentDangerousOperationPolicy.CONFIRM_CODE, result.getString("code"))
            assertEquals("manage_file", seen.last().first)
            assertEquals("delete", JSONObject(seen.last().second).getString("action"))
        } finally {
            tools.close()
        }
    }

    @Test fun admissionGateSeesTheInnerToolName() {
        val seen = mutableListOf<String>()
        val tools = tools(admission = { name ->
            seen += name
            if (name == "stat_file") {
                ToolExecutionDecision.Reject("TEST_ADMISSION_DENIED", "本次未执行")
            } else {
                ToolExecutionDecision.Allow
            }
        })
        try {
            assertTrue(open(tools, AgentToolGroups.TERMINAL_GROUP.id).getBoolean("ok"))
            val result = forward(tools, "stat_file", JSONObject().put("path", "/sdcard"))
            assertEquals("TEST_ADMISSION_DENIED", result.getString("code"))
            assertEquals("stat_file", seen.last())
        } finally {
            tools.close()
        }
    }

    @Test fun mcpGroupWithoutAnExecutorKeepsNativeNextTurnSemantics() {
        // 没注入 MCP 执行器时不能改道：转发过去够不到执行器，
        // 反而会把可调用的 server 工具说成「不在此轮」。
        val server = mcpServer()
        val tools = tools(dynamicGroups = listOf(server))
        try {
            val receipt = open(tools, server.id)
            assertTrue(receipt.getBoolean("ok"))
            assertEquals("next_turn", receipt.getString("available"))
            assertEquals("direct", receipt.getString("call_via"))
            assertFalse(receipt.has("tool_docs"))
        } finally {
            tools.close()
        }
    }

    @Test fun mcpGroupJoinsSuffixWhenTheExecutorIsInjected() {
        val server = mcpServer()
        val seen = mutableListOf<String>()
        val tools = tools(
            dynamicGroups = listOf(server),
            mcpSchemas = { groupId ->
                assertEquals("应按组 id 向快照取 schema", server.id, groupId)
                mcpDemoSchemas()
            },
            mcpExecutor = { call ->
                seen += call.name
                AgentModelClient.ToolResult("""{"ok":true}""")
            },
        )
        try {
            val receipt = open(tools, server.id)
            assertTrue(receipt.getBoolean("ok"))
            assertEquals("打开 server 不再改写前缀，本轮即可调用", "now", receipt.getString("available"))
            assertEquals(AgentToolGroupCatalog.CALL, receipt.getString("call_via"))
            // 单工具的小组放得下预算：参数随组回执一次给全，省掉再取一次文档的往返。
            val inlineDocs = receipt.getJSONArray("tool_docs")
            assertEquals(1, inlineDocs.length())
            assertEquals("demo_tool", inlineDocs.getJSONObject(0).getString("name"))
            assertTrue("随回执下发的必须带参数说明", inlineDocs.getJSONObject(0).has("parameters"))
            val docs = doc(tools, server.id, "demo_tool").getJSONArray("tool_docs")
            assertEquals(1, docs.length())
            assertEquals("demo_tool", docs.getJSONObject(0).getString("name"))
            assertTrue("按工具取到的必须带参数说明", docs.getJSONObject(0).has("parameters"))

            // 工具不在 tools 里，主校验器看不到它；转发入口按快照 schema 自行校验。
            assertEquals("INVALID_ARGUMENT", forward(tools, "demo_tool", JSONObject()).getString("code"))
            assertTrue("校验不过就不该执行", seen.isEmpty())

            assertTrue(forward(tools, "demo_tool", JSONObject().put("q", "x")).getBoolean("ok"))
            // 必须交给 MCP 执行器且用内层真实名：交回 AgentLocalTools.execute 会判 UNKNOWN_TOOL。
            assertEquals(listOf("demo_tool"), seen)
        } finally {
            tools.close()
        }
    }

    @Test fun alwaysLoadToolTellsModelToCallDirectly() {
        // 常驻工具已在 tools 里；经 tool_call 转发会绕过主校验器，必须拒绝并指回直接调用。
        val server = mcpServer()
        val seen = mutableListOf<String>()
        val tools = tools(
            dynamicGroups = listOf(server),
            mcpSchemas = { mcpDemoSchemas() },
            mcpExecutor = { call ->
                seen += call.name
                AgentModelClient.ToolResult("""{"ok":true}""")
            },
            mcpAlwaysLoad = setOf("demo_tool"),
        )
        try {
            val result = forward(tools, "demo_tool", JSONObject().put("q", "x"))
            assertEquals("TOOL_ALREADY_AVAILABLE", result.getString("code"))
            assertTrue(result.getString("message").contains("直接调用"))
            assertTrue("常驻工具不能经转发执行", seen.isEmpty())
            // 已常驻的工具不应再出现在搜索结果里，避免模型反复“加载已加载的工具”。
            val searched = JSONObject(
                tools.execute(
                    AgentModelClient.ToolCall(
                        "search-1",
                        AgentToolSearchCatalog.SEARCH,
                        JSONObject().put("query", "select:demo_tool").toString(),
                    ),
                ).content,
            )
            assertEquals("NO_MATCHING_TOOLS", searched.getString("code"))
        } finally {
            tools.close()
        }
    }

    @Test fun nativeGroupToolIsNeitherSearchableNorForwardable() {
        // 会话级原生组的 schema 已在 tools 里：目录的组索引与枚举都不宣传它，
        // 执行侧必须读同一份快照——否则模型会搜到一批本就能直接调用的工具，
        // 或被 TOOL_GROUP_NOT_LOADED 指示去开一个目录根本没宣传的组。
        val tools = tools(nativeGroups = setOf(AgentToolGroups.TERMINAL_GROUP.id))
        try {
            assertEquals(
                "原生组不该再被当延迟组打开",
                "TOOL_ALREADY_AVAILABLE",
                open(tools, AgentToolGroups.TERMINAL_GROUP.id).getString("code"),
            )
            val forwarded = forward(tools, "stat_file", JSONObject().put("path", "/sdcard"))
            assertEquals("TOOL_ALREADY_AVAILABLE", forwarded.getString("code"))
            assertTrue(forwarded.getString("message").contains("直接调用"))

            val searched = JSONObject(
                tools.execute(
                    AgentModelClient.ToolCall(
                        "search-1",
                        AgentToolSearchCatalog.SEARCH,
                        JSONObject().put("query", "select:stat_file").toString(),
                    ),
                ).content,
            )
            assertEquals("已常驻的工具不该出现在搜索结果里", "NO_MATCHING_TOOLS", searched.getString("code"))
        } finally {
            tools.close()
        }
    }

    @Test fun deferredGroupStaysSearchableAndForwardableWhenNothingIsNative() {
        // 反向护栏：没进原生集合时行为与既有完全一致——搜索仍能解锁组，转发仍按组内真实 schema 校验。
        val tools = tools()
        try {
            val searched = JSONObject(
                tools.execute(
                    AgentModelClient.ToolCall(
                        "search-1",
                        AgentToolSearchCatalog.SEARCH,
                        JSONObject().put("query", "select:stat_file").toString(),
                    ),
                ).content,
            )
            assertTrue(searched.getBoolean("ok"))
            assertEquals(
                AgentToolGroups.TERMINAL_GROUP.id,
                searched.getJSONArray("matches").getJSONObject(0).getString("group"),
            )
            // 命中即解锁：缺 path 的调用现在该走到参数校验，而不是「组还没加载」。
            assertEquals(
                "INVALID_ARGUMENT",
                forward(tools, "stat_file", JSONObject()).getString("code"),
            )
        } finally {
            tools.close()
        }
    }

    @Test fun searchMissListsUnavailableMcpServers() {
        val server = mcpServer()
        val tools = tools(
            dynamicGroups = listOf(server),
            searchDescriptions = mapOf("demo_tool" to "demo server tool"),
            mcpUnavailable = mapOf("demo" to "needs_auth"),
        )
        try {
            val payload = JSONObject(
                tools.execute(
                    AgentModelClient.ToolCall(
                        "search-1",
                        AgentToolSearchCatalog.SEARCH,
                        JSONObject().put("query", "quantum").toString(),
                    ),
                ).content,
            )
            assertEquals("NO_MATCHING_TOOLS", payload.getString("code"))
            assertEquals("needs_auth", payload.getJSONObject("unavailable_servers").getString("demo"))
        } finally {
            tools.close()
        }
    }

    @Test fun theMcpForwardingShellIsNotASensitivityBypass() {
        // MCP 结果本来就不入持久会话；套上 tool_call 壳后仍必须判为敏感。
        val outer = JSONObject().put("name", "mcp_demo_tool").put("arguments", JSONObject()).toString()
        assertTrue(AgentSensitiveToolPolicy.isSensitive(AgentToolGroupCatalog.CALL, outer))
        assertEquals("mcp_demo_tool", AgentSensitiveToolPolicy.resolveName(AgentToolGroupCatalog.CALL, outer))
    }

    @Test fun mcpForwardingResultIsMarkedSensitiveAtTheShell() {
        // MCP 分支直接 `return mcp(inner)`，不经过内层 execute 的敏感标记包装——
        // 外壳层必须按参数里的内层真实名补标（双参 isSensitive），不能依赖内层自带。
        // 这里让假执行器返回不带 sensitive 的结果，外层补标就是本测试钉住的防线。
        val server = AgentToolGroup(
            id = AgentToolGroups.mcpGroupId("demo"),
            summary = "demo server",
            toolNames = setOf("mcp_demo_tool"),
            label = "demo",
        )
        val tools = tools(
            dynamicGroups = listOf(server),
            mcpSchemas = { groupId ->
                assertEquals(server.id, groupId)
                JSONArray().put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "mcp_demo_tool")
                                .put("description", "demo server 提供的工具")
                                .put(
                                    "parameters",
                                    JSONObject().put("type", "object").put("properties", JSONObject()),
                                ),
                        ),
                )
            },
            mcpExecutor = { AgentModelClient.ToolResult("""{"ok":true}""") },
        )
        try {
            assertTrue(open(tools, server.id).getBoolean("ok"))
            val shell = AgentModelClient.ToolCall(
                "forward-1",
                AgentToolGroupCatalog.CALL,
                JSONObject().put("name", "mcp_demo_tool").put("arguments", JSONObject()).toString(),
            )
            assertTrue("MCP 转发结果必须在外壳层标记敏感", tools.execute(shell).sensitive)
        } finally {
            tools.close()
        }
    }
}