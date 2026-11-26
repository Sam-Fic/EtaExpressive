package io.github.mangi.eta.agent.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.AgentToolGroups
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpRunContextTest {
    @Test
    fun enabledToolIsActiveRegardlessOfSchemaKeywords() {
        val definition = McpToolDefinition(
            name = "create_task",
            inputSchemaJson = """{"type":"object","anyOf":[]}""",
        )
        val server = McpServerSetting(
            id = "server",
            name = "Server",
            url = "https://example.com/mcp",
            tools = listOf(definition),
            enabledToolNames = setOf(definition.name),
        )

        assertEquals(listOf(definition), server.activeTools)
    }

    @Test
    fun snapshotUsesFrozenTokenAndReportsTruncatedOrUnsupportedContent() {
        val authorization = AtomicReference<String>()
        val server = localServer { exchange ->
            authorization.set(exchange.requestHeaders.getFirst("Authorization"))
            exchange.respond(
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[{"type":"resource_link","name":"Docs","uri":"https://example.com/docs"},{"type":"audio","mimeType":"audio/wav","data":"AA=="},{"type":"text","text":"${"x".repeat(70_000)}"}]}}""",
            )
        }
        try {
            val definition = McpToolDefinition(
                name = "search",
                inputSchemaJson = """{"type":"object"}""",
            )
            val setting = McpServerSetting(
                id = "server",
                name = "Server",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
                tools = listOf(definition),
                enabledToolNames = setOf(definition.name),
            )
            val executor = McpToolExecutor(
                McpRunSnapshot(
                    listOf(McpRunTool("mcp_server_search", setting, definition, "run-token"))
                )
            )

            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_search", "{}")
            )
            executor.close()
            val payload = JSONObject(result.content)

            assertEquals("Bearer run-token", authorization.get())
            assertTrue(result.sensitive)
            assertTrue(payload.getBoolean("truncated"))
            assertEquals(1, payload.getInt("omitted_items"))
            assertTrue(payload.getJSONArray("content").getString(0).contains("https://example.com/docs"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun closedExecutorDoesNotStartFirstRemoteCall() {
        val requests = AtomicInteger()
        val server = localServer { exchange ->
            requests.incrementAndGet()
            exchange.respond("""{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[]}}""")
        }
        try {
            val definition = McpToolDefinition("search", inputSchemaJson = """{"type":"object"}""")
            val setting = McpServerSetting(
                id = "server",
                name = "Server",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
            )
            val executor = McpToolExecutor(
                McpRunSnapshot(
                    listOf(McpRunTool("mcp_server_search", setting, definition, null))
                )
            )
            executor.close()

            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_search", "{}")
            )

            assertEquals("MCP_EXECUTOR_CLOSED", JSONObject(result.content).getString("code"))
            assertEquals(0, requests.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun serverAlwaysLoadSkipsDeferredGroupAndRendersTools() {
        val tool = McpToolDefinition(
            name = "create_task",
            inputSchemaJson = """{"type":"object"}""",
            alwaysLoad = true,
        )
        val server = McpServerSetting(
            id = "server",
            name = "Server",
            url = "https://example.com/mcp",
            alwaysLoad = true,
            tools = listOf(tool),
            enabledToolNames = setOf(tool.name),
        )
        val snapshot = McpRunSnapshot(
            listOf(McpRunTool("mcp_server_create_task_ab12", server, tool, null)),
        )

        assertTrue("服务器级常驻不再折叠成延迟组", snapshot.deferredGroups().isEmpty())
        val always = JSONArray().also(snapshot::appendAlwaysTools)
        assertEquals(
            "mcp_server_create_task_ab12",
            always.getJSONObject(0).getJSONObject("function").getString("name"),
        )
    }

    @Test
    fun toolAlwaysLoadKeepsGroupAndExposesHintAndAliases() {
        val resident = McpToolDefinition(
            name = "create_task",
            inputSchemaJson = """{"type":"object"}""",
            alwaysLoad = true,
            searchHint = "quick add task",
        )
        val other = McpToolDefinition(name = "list_tasks", inputSchemaJson = """{"type":"object"}""")
        val server = McpServerSetting(
            id = "server",
            name = "Tasks",
            url = "https://example.com/mcp",
            tools = listOf(resident, other),
            enabledToolNames = setOf(resident.name, other.name),
        )
        val snapshot = McpRunSnapshot(
            listOf(
                McpRunTool("mcp_server_create_task_ab12", server, resident, null),
                McpRunTool("mcp_server_list_tasks_cd34", server, other, null),
            ),
        )

        assertEquals(1, snapshot.deferredGroups().size)
        assertEquals(
            "常驻工具不属于延迟组，避免历史直接调用把组误标为已打开",
            setOf("mcp_server_list_tasks_cd34"),
            snapshot.deferredGroups().single().toolNames,
        )
        assertEquals(listOf("mcp_server_create_task_ab12"), snapshot.alwaysLoadTools.map { it.modelName })
        assertEquals("quick add task", snapshot.toolSearchHints()["mcp_server_create_task_ab12"])
        assertTrue(
            "select: 必须支持服务端原始工具名",
            snapshot.toolAliases()["mcp_server_list_tasks_cd34"]?.contains("list_tasks") == true,
        )
        assertTrue(snapshot.toolAliases()["mcp_server_list_tasks_cd34"]?.contains("Tasks/list_tasks") == true)
        // 直接调用常驻工具不等于打开了组，否则组内其余工具会从搜索/枚举里消失。
        assertTrue(
            snapshot.openedGroupIdsFrom(listOf("mcp_server_create_task_ab12")).isEmpty(),
        )
        assertEquals(
            setOf(AgentToolGroups.mcpGroupId("server")),
            snapshot.openedGroupIdsFrom(listOf("mcp_server_list_tasks_cd34")),
        )
    }

    @Test
    fun unavailableServersExposeReasons() {
        val snapshot = McpRunSnapshot(
            emptyList(),
            mapOf("server" to McpUnavailableServer("Demo", "needs_auth")),
        )
        assertEquals("needs_auth", snapshot.unavailableServers()["Demo"])
    }

    @Test
    fun runBudgetReservesLaterAlwaysLoadToolsWithoutReorderingSurvivors() {
        val items = (0 until 64).toMutableList().apply { add(64) }
        val selected = prioritizeAlwaysLoadWithinBudget(items, alwaysLoad = { it == 64 })

        assertEquals(64, selected.size)
        assertEquals((0 until 63).toList() + 64, selected)
        assertEquals(0, prioritizeAlwaysLoadWithinBudget(items, maxItems = 0, alwaysLoad = { true }).size)
    }

    @Test
    fun cachedCatalogAlsoKeepsLaterServerAlwaysLoadTool() {
        val firstTools = (0 until 64).map { index ->
            McpToolDefinition(name = "tool_$index", inputSchemaJson = """{"type":"object"}""")
        }
        val resident = McpToolDefinition(
            name = "resident",
            inputSchemaJson = """{"type":"object"}""",
            alwaysLoad = true,
        )
        val servers = listOf(
            McpServerSetting(
                id = "first",
                name = "First",
                url = "https://example.com/first",
                tools = firstTools,
                enabledToolNames = firstTools.map { it.name }.toSet(),
            ),
            McpServerSetting(
                id = "second",
                name = "Second",
                url = "https://example.com/second",
                tools = listOf(resident),
                enabledToolNames = setOf(resident.name),
            ),
        )
        val tools = JSONArray()
        McpRunSnapshot.appendCachedModelTools(tools, servers)
        val names = (0 until tools.length()).map {
            tools.getJSONObject(it).getJSONObject("function").getString("name")
        }

        assertEquals(64, names.size)
        assertTrue(names.any { it.contains("resident") })
    }

    private fun localServer(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp", handler)
            start()
        }

    private fun HttpServer.url(): String = "http://127.0.0.1:${address.port}/mcp"

    private fun HttpExchange.respond(body: String) {
        responseHeaders.set("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
