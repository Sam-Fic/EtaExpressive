package io.github.mangi.eta.agent.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.data.model.McpDiscoveryTruncation
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpProtocolValidationTest {
    @Test
    fun modernDiscoveryUsesStatelessEnvelopeAndRoutingHeaders() {
        val requestBody = AtomicReference<String>()
        val methodHeader = AtomicReference<String>()
        val server = localServer { exchange ->
            requestBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
            methodHeader.set(exchange.requestHeaders.getFirst("Mcp-Method"))
            exchange.respond(
                200,
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","ttlMs":30000,"tools":[{"name":"search","inputSchema":{"type":"object"}}]}}""",
            )
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals(McpProtocolMode.LATEST, discovery.protocolVersion)
            assertEquals(30_000L, discovery.cacheTtlMs)
            assertEquals(listOf("search"), discovery.tools.map { it.name })
            assertNull(discovery.truncation)
            assertEquals("tools/list", methodHeader.get())
            val body = JSONObject(requestBody.get())
            assertEquals("tools/list", body.getString("method"))
            assertEquals(
                McpProtocolMode.LATEST,
                body.getJSONObject("params").getJSONObject("_meta")
                    .getString("io.modelcontextprotocol/protocolVersion"),
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun toolMetaCarriesAlwaysLoadAndSearchHint() {
        val server = localServer { exchange ->
            exchange.respond(
                200,
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","tools":[
                    {"name":"search","inputSchema":{"type":"object"},
                     "_meta":{"anthropic/alwaysLoad":true,"anthropic/searchHint":"find files"}}
                ]}}""",
            )
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            val tool = discovery.tools.single()
            assertTrue(tool.alwaysLoad)
            assertEquals("find files", tool.searchHint)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun autoModeFallsBackToLegacySessionHandshake() {
        val requestIndex = AtomicInteger()
        val requestBodies = CopyOnWriteArrayList<String>()
        val deleteReceived = CountDownLatch(1)
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                deleteReceived.countDown()
                exchange.respond(200, "")
                return@localServer
            }
            requestBodies += exchange.requestBody.bufferedReader().use { it.readText() }
            when (requestIndex.getAndIncrement()) {
                0 -> exchange.respond(400, "bad protocol")
                1 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":2,"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                    mapOf("Mcp-Session-Id" to "session-1"),
                )
                2 -> exchange.respond(202, "")
                3 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"legacy","inputSchema":{"type":"object"}}]}}""",
                )
                else -> exchange.respond(200, "")
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals(McpProtocolMode.LEGACY, discovery.protocolVersion)
            assertEquals(listOf("legacy"), discovery.tools.map { it.name })
            assertEquals(null, discovery.cacheTtlMs)
            assertNull(discovery.truncation)
            assertEquals(4, requestIndex.get())
            assertNull(JSONObject(requestBodies[1]).getJSONObject("params").optJSONObject("_meta"))
            assertNull(JSONObject(requestBodies[3]).getJSONObject("params").optJSONObject("_meta"))
            check(deleteReceived.await(2, TimeUnit.SECONDS)) { "legacy session was not released" }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun autoModeFallsBackWhenModernToolListReturnsLegacyResultShape() {
        val requestIndex = AtomicInteger()
        val methods = CopyOnWriteArrayList<String>()
        val versions = CopyOnWriteArrayList<String>()
        val server = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            methods += body.getString("method")
            versions += exchange.requestHeaders.getFirst("MCP-Protocol-Version")
            when (requestIndex.getAndIncrement()) {
                0 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"ignored-modern","inputSchema":{"type":"object"}}]}}""",
                )
                1 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":2,"result":{"protocolVersion":"2024-11-05","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                )
                2 -> exchange.respond(202, "")
                3 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"legacy","inputSchema":{"type":"object"}}]}}""",
                )
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals("2024-11-05", discovery.protocolVersion)
            assertEquals(listOf("legacy"), discovery.tools.map { it.name })
            assertEquals(
                listOf("tools/list", "initialize", "notifications/initialized", "tools/list"),
                methods,
            )
            assertEquals(
                listOf(
                    McpProtocolMode.LATEST,
                    McpProtocolMode.LEGACY,
                    "2024-11-05",
                    "2024-11-05",
                ),
                versions,
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun legacyHandshakeUsesOlderVersionSelectedByServer() {
        val requestIndex = AtomicInteger()
        val subsequentVersions = CopyOnWriteArrayList<String>()
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            when (requestIndex.getAndIncrement()) {
                0 -> exchange.respond(400, "legacy")
                1 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"protocolVersion":"2024-11-05","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                    mapOf("Mcp-Session-Id" to "session-1"),
                )
                2 -> {
                    subsequentVersions += exchange.requestHeaders.getFirst("MCP-Protocol-Version")
                    exchange.respond(202, "")
                }
                3 -> {
                    subsequentVersions += exchange.requestHeaders.getFirst("MCP-Protocol-Version")
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"tools":[{"name":"legacy","inputSchema":{"type":"object"}}]}}""",
                    )
                }
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals("2024-11-05", discovery.protocolVersion)
            assertEquals(listOf("2024-11-05", "2024-11-05"), subsequentVersions)
            assertEquals(listOf("legacy"), discovery.tools.map { it.name })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun modernJsonRpcHeaderErrorDoesNotFallBackToLegacy() {
        val requestCount = AtomicInteger()
        val server = localServer { exchange ->
            requestCount.incrementAndGet()
            exchange.respond(
                400,
                """{"jsonrpc":"2.0","id":1,"error":{"code":-32020,"message":"Header mismatch"}}""",
            )
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val failure = runCatching {
                McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            }.exceptionOrNull()

            assertNotNull(failure)
            assertEquals(1, requestCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun sseParserCombinesDataLinesAndReturnsAtFinalEvent() {
        val eventSent = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val server = localServer { exchange ->
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { output ->
                output.write(
                    """data: {"jsonrpc":"2.0",
data: "id":1,"result":{"resultType":"complete","ttlMs":1000,"tools":[]}}

""".toByteArray()
                )
                output.flush()
                eventSent.countDown()
                releaseServer.await(5, TimeUnit.SECONDS)
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val result = executor.submit<McpHttpClient.Discovery> {
                McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            }
            check(eventSent.await(2, TimeUnit.SECONDS)) { "SSE event was not sent" }
            val discovery = result.get(2, TimeUnit.SECONDS)

            assertEquals(emptyList<String>(), discovery.tools.map { it.name })
        } finally {
            releaseServer.countDown()
            executor.shutdownNow()
            server.stop(0)
        }
    }

    @Test
    fun legacyToolCallReinitializesOnceAfterSession404() {
        val initializeCount = AtomicInteger()
        val toolCallCount = AtomicInteger()
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            when (body.getString("method")) {
                "tools/list" -> if (exchange.requestHeaders.getFirst("MCP-Protocol-Version") == McpProtocolMode.LATEST) {
                    exchange.respond(400, "legacy")
                } else {
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"legacy","inputSchema":{"type":"object"}}]}}""",
                    )
                }
                "initialize" -> {
                    val index = initializeCount.incrementAndGet()
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${if (index == 1) 2 else 5},"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                        mapOf("Mcp-Session-Id" to "session-$index"),
                    )
                }
                "notifications/initialized" -> exchange.respond(202, "")
                "tools/call" -> if (toolCallCount.incrementAndGet() == 1) {
                    exchange.respond(404, "expired")
                } else {
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":6,"result":{"content":[{"type":"text","text":"ok"}]}}""",
                    )
                }
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            McpHttpClient(configured, bearerToken = null).use { client ->
                val tool = client.discoverTools().tools.single()
                val result = client.callTool(tool, JSONObject())

                assertEquals("ok", result.getJSONArray("content").getJSONObject(0).getString("text"))
            }
            assertEquals(2, initializeCount.get())
            assertEquals(2, toolCallCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun legacyToolListReinitializesOnceAfterSession404() {
        val initializeCount = AtomicInteger()
        val legacyListCount = AtomicInteger()
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            when (body.getString("method")) {
                "tools/list" -> if (exchange.requestHeaders.getFirst("MCP-Protocol-Version") == McpProtocolMode.LATEST) {
                    exchange.respond(400, "legacy")
                } else if (legacyListCount.incrementAndGet() == 1) {
                    exchange.respond(404, "expired")
                } else {
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"tools":[{"name":"legacy","inputSchema":{"type":"object"}}]}}""",
                    )
                }
                "initialize" -> {
                    val index = initializeCount.incrementAndGet()
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                        mapOf("Mcp-Session-Id" to "session-$index"),
                    )
                }
                "notifications/initialized" -> exchange.respond(202, "")
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals(listOf("legacy"), discovery.tools.map { it.name })
            assertEquals(2, initializeCount.get())
            assertEquals(2, legacyListCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun closeCancelsActiveRequestWithoutWaitingForNetworkTimeout() {
        val requestStarted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val server = localServer { exchange ->
            requestStarted.countDown()
            releaseServer.await(5, TimeUnit.SECONDS)
            runCatching { exchange.respond(200, "{}") }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val client = McpHttpClient(configured, bearerToken = null)
            val result = executor.submit<Throwable?> {
                runCatching { client.discoverTools() }.exceptionOrNull()
            }
            check(requestStarted.await(2, TimeUnit.SECONDS)) { "request did not start" }

            val startedAt = System.nanoTime()
            client.close()
            val closeElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            releaseServer.countDown()

            assertNotNull(result.get(2, TimeUnit.SECONDS))
            check(closeElapsedMs < 500L) { "close blocked for ${closeElapsedMs}ms" }
        } finally {
            releaseServer.countDown()
            executor.shutdownNow()
            server.stop(0)
        }
    }

    @Test
    fun endpointAcceptsPrivateHttpAndRejectsCredentialsLinkLocalAndPublicPlaintext() {
        assertEquals("https", validateMcpEndpoint("https://example.com/mcp").scheme)
        assertEquals("http", validateMcpEndpoint("http://127.0.0.1:8080/mcp").scheme)
        assertEquals("http", validateMcpEndpoint("http://192.168.1.2:8080/mcp").scheme)
        // URL 内嵌凭据、链路本地/云元数据地址、公网明文一律拒绝。
        assertNotNull(runCatching { validateMcpEndpoint("https://user@example.com/mcp") }.exceptionOrNull())
        assertNotNull(runCatching { validateMcpEndpoint("http://example.com/mcp") }.exceptionOrNull())
        assertNotNull(runCatching { validateMcpEndpoint("http://169.254.169.254/mcp") }.exceptionOrNull())
        assertNotNull(runCatching { validateMcpEndpoint("not a url") }.exceptionOrNull())
    }

    @Test
    fun modernDiscoveryKeepsSchemaKeywordsWithoutAvailabilityGate() {
        val schema = JSONObject(
            """{"type":"object","anyOf":[{"required":["query"]},{"required":["filter"]}],"properties":{"query":{"${'$'}ref":"#/${'$'}defs/query"}},"${'$'}defs":{"query":{"type":"string"}}}"""
        )
        val server = localServer { exchange ->
            exchange.respond(
                200,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", 1)
                    .put(
                        "result",
                        JSONObject()
                            .put("resultType", "complete")
                            .put("ttlMs", 1_000)
                            .put(
                                "tools",
                                org.json.JSONArray().put(
                                    JSONObject()
                                        .put("name", "search notes / advanced")
                                        .put("inputSchema", schema)
                                )
                            )
                    )
                    .toString(),
            )
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val tool = McpHttpClient(configured, bearerToken = null).use {
                it.discoverTools().tools.single()
            }

            assertEquals("search notes / advanced", tool.name)
            assertEquals(schema.toString(), tool.inputSchemaJson)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun modernToolCallMirrorsAnnotatedParameters() {
        val nameHeader = AtomicReference<String>()
        val regionHeader = AtomicReference<String>()
        val pageHeader = AtomicReference<String>()
        val server = localServer { exchange ->
            nameHeader.set(exchange.requestHeaders.getFirst("Mcp-Name"))
            regionHeader.set(exchange.requestHeaders.getFirst("Mcp-Param-Region"))
            pageHeader.set(exchange.requestHeaders.getFirst("Mcp-Param-Page"))
            exchange.respond(
                200,
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[]}}""",
            )
        }
        try {
            val configured = McpServerSetting(
                id = "test",
                name = "Test",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
            )
            val tool = McpToolDefinition(
                name = "执行任务",
                inputSchemaJson = """{"type":"object","properties":{"region":{"type":"string","x-mcp-header":"Region"},"page":{"type":"integer","x-mcp-header":"Page"}}}""",
            )

            McpHttpClient(configured, bearerToken = null).use { client ->
                client.callTool(
                    tool,
                    JSONObject().put("region", "华东").put("page", 42),
                )
            }

            assertEquals(encodeMcpHeaderValue("执行任务"), nameHeader.get())
            assertEquals(encodeMcpHeaderValue("华东"), regionHeader.get())
            assertEquals("42", pageHeader.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun discoveryPaginatesThroughEmptyCursorAndStopsAtJsonNull() {
        val pageCalls = AtomicInteger()
        val seenCursors = CopyOnWriteArrayList<String?>()
        val server = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            val params = body.getJSONObject("params")
            seenCursors += if (params.has("cursor")) params.getString("cursor") else null
            val pageIndex = pageCalls.getAndIncrement()
            val result = JSONObject()
                .put("resultType", "complete")
                .put("ttlMs", listOf(60_000L, 30_000L, 10_000L)[pageIndex])
                .put("tools", toolsArray(start = pageIndex, count = 1))
            when (pageIndex) {
                0 -> {
                    result.put("nextCursor", "")
                    result.getJSONArray("tools").getJSONObject(0).put(
                        "_meta",
                        JSONObject()
                            .put("anthropic/alwaysLoad", true)
                            .put("anthropic/searchHint", "paged lookup"),
                    )
                }
                1 -> result.put("nextCursor", "last")
                else -> result.put("nextCursor", JSONObject.NULL)
            }
            exchange.respondTools(body, result)
        }
        try {
            val configured = McpServerSetting(id = "paged", name = "Paged", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals(listOf("tool_0", "tool_1", "tool_2"), discovery.tools.map { it.name })
            assertEquals(10_000L, discovery.cacheTtlMs)
            assertNull(discovery.truncation)
            assertEquals(listOf(null, "", "last"), seenCursors)
            assertTrue(discovery.tools.first().alwaysLoad)
            assertEquals("paged lookup", discovery.tools.first().searchHint)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun discoveryStopsOnDuplicateCursorAndManagerPersistsReason() {
        val listCalls = AtomicInteger()
        val server = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            listCalls.incrementAndGet()
            exchange.respondTools(
                body,
                JSONObject()
                    .put("resultType", "complete")
                    .put("ttlMs", 10_000L)
                    .put("tools", toolsArray(start = (listCalls.get() - 1) * 2, count = 2))
                    .put("nextCursor", "same-cursor"),
            )
        }
        try {
            val configured = McpServerSetting(
                id = "loop",
                name = "Loop",
                url = server.url(),
                enabledToolNames = setOf("tool_0", "missing"),
            )
            val refreshed = McpServerManager.discover(configured, bearerToken = null)

            assertEquals(2, listCalls.get())
            assertEquals(4, refreshed.tools.size)
            assertEquals(setOf("tool_0"), refreshed.enabledToolNames)
            assertEquals(McpDiscoveryTruncation.CURSOR_LOOP, refreshed.toolsTruncationReason)
            assertEquals(10_000L, refreshed.toolsExpireAt!! - refreshed.lastRefreshedAt!!)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun discoveryReportsPageLimitAfterSixtyFourPages() {
        val pageCalls = AtomicInteger()
        val server = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            val current = pageCalls.getAndIncrement()
            exchange.respondTools(
                body,
                JSONObject()
                    .put("resultType", "complete")
                    .put("ttlMs", 10_000L)
                    .put("tools", toolsArray(start = current, count = 1))
                    .put("nextCursor", "cursor-$current"),
            )
        }
        try {
            val configured = McpServerSetting(id = "pages", name = "Pages", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals(McpHttpClient.MAX_LIST_PAGES, pageCalls.get())
            assertEquals(McpHttpClient.MAX_LIST_PAGES, discovery.tools.size)
            assertEquals(McpDiscoveryTruncation.PAGE_LIMIT, discovery.truncation)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun discoveryReportsToolLimitOnlyWhenMoreToolsOrCursorRemain() {
        val exactServer = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            exchange.respondTools(
                body,
                JSONObject()
                    .put("resultType", "complete")
                    .put("tools", toolsArray(start = 0, count = McpHttpClient.MAX_DISCOVERED_TOOLS)),
            )
        }
        try {
            val configured = McpServerSetting(id = "exact", name = "Exact", url = exactServer.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            assertEquals(McpHttpClient.MAX_DISCOVERED_TOOLS, discovery.tools.size)
            assertNull(discovery.truncation)
        } finally {
            exactServer.stop(0)
        }

        val overflowServer = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            exchange.respondTools(
                body,
                JSONObject()
                    .put("resultType", "complete")
                    .put("tools", toolsArray(start = 0, count = McpHttpClient.MAX_DISCOVERED_TOOLS + 1)),
            )
        }
        try {
            val configured = McpServerSetting(id = "overflow", name = "Overflow", url = overflowServer.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            assertEquals(McpHttpClient.MAX_DISCOVERED_TOOLS, discovery.tools.size)
            assertEquals(McpDiscoveryTruncation.TOOL_LIMIT, discovery.truncation)
        } finally {
            overflowServer.stop(0)
        }
    }

    @Test
    fun discoveryReportsSizeLimitBeforeToolLimitWithSubMegabytePages() {
        val toolCount = 80
        val pageSize = 16
        val schemaChars = 32_768
        val pageCalls = AtomicInteger()
        val server = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            val start = body.getJSONObject("params").optString("cursor", "0").toInt()
            val end = minOf(start + pageSize, toolCount)
            pageCalls.incrementAndGet()
            val result = JSONObject()
                .put("resultType", "complete")
                .put("tools", toolsArray(start = start, count = end - start, schemaChars = schemaChars))
            if (end < toolCount) result.put("nextCursor", end.toString())
            assertTrue(result.toString().toByteArray().size <= McpHttpClient.MAX_RESPONSE_BYTES)
            exchange.respondTools(body, result)
        }
        try {
            val configured = McpServerSetting(id = "size", name = "Size", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals(McpDiscoveryTruncation.SIZE_LIMIT, discovery.truncation)
            assertTrue(discovery.tools.size in 1 until toolCount)
            assertTrue(discovery.tools.all { it.inputSchemaJson.length > schemaChars })
            assertTrue(pageCalls.get() > 1)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun legacyDiscoveryCarriesCursorAndTruncationWithoutTtl() {
        val seenCursors = CopyOnWriteArrayList<String?>()
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            when (body.getString("method")) {
                "initialize" -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                    mapOf("Mcp-Session-Id" to "legacy-session"),
                )
                "notifications/initialized" -> exchange.respond(202, "")
                "tools/list" -> {
                    val params = body.getJSONObject("params")
                    seenCursors += if (params.has("cursor")) params.getString("cursor") else null
                    val current = seenCursors.size
                    exchange.respondTools(
                        body,
                        JSONObject()
                            .put("tools", toolsArray(start = current - 1, count = 1))
                            .put("nextCursor", if (current == 1) "" else "legacy-cursor"),
                    )
                }
            }
        }
        try {
            val configured = McpServerSetting(
                id = "legacy-pages",
                name = "Legacy pages",
                url = server.url(),
                protocolMode = McpProtocolMode.LEGACY,
            )
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals(listOf(null, "", "legacy-cursor"), seenCursors)
            assertEquals(3, discovery.tools.size)
            assertEquals(null, discovery.cacheTtlMs)
            assertEquals(McpDiscoveryTruncation.CURSOR_LOOP, discovery.truncation)
        } finally {
            server.stop(0)
        }
    }

    private fun toolsArray(start: Int, count: Int, schemaChars: Int = 0): JSONArray = JSONArray().apply {
        repeat(count) { offset ->
            val schema = JSONObject().put("type", "object")
            if (schemaChars > 0) schema.put("description", "x".repeat(schemaChars))
            put(
                JSONObject()
                    .put("name", "tool_${start + offset}")
                    .put("inputSchema", schema),
            )
        }
    }

    private fun HttpExchange.respondTools(body: JSONObject, result: JSONObject) {
        respond(
            200,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", body.getLong("id"))
                .put("result", result)
                .toString(),
        )
    }

    private fun localServer(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp", handler)
            start()
        }

    private fun HttpServer.url(): String = "http://127.0.0.1:${address.port}/mcp"

    private fun HttpExchange.respond(
        status: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ) {
        headers.forEach(responseHeaders::set)
        if (body.isNotEmpty()) responseHeaders.set("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
