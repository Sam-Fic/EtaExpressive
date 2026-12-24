package io.github.mangi.eta.agent.remote.hapi

import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用**真实抓包**落成的 fixture 验证解码。
 *
 * 这些文件来自本机 hub 0.37.3 的实际响应（已脱敏，见 `app/src/test/resources/hapi/`）。
 * 照文档手写的模型和照真实报文写的模型，差别通常就在「`data` 在哪一层」这种地方——
 * 所以这里断言的是位置，不只是"能解析"。
 */
class HapiFixtureDecodeTest {

    private fun fixture(name: String): String {
        val url = checkNotNull(javaClass.classLoader!!.getResource("hapi/$name")) {
            "缺少 fixture: hapi/$name"
        }
        return url.readText()
    }

    @Test
    fun decodesSessionPage() {
        val page = hapiJson.decodeFromString(HapiSessionPage.serializer(), fixture("sessions.json"))

        assertEquals(2, page.sessions.size)
        assertTrue("会话应带 metadata.path", page.sessions.all { it.metadata?.path?.isNotBlank() == true })
        assertTrue("会话应带 flavor", page.sessions.all { it.metadata?.flavor?.isNotBlank() == true })
        assertTrue(
            "服务端时间是毫秒 epoch，缺失时不该被当成 0",
            (page.serverTime ?: 0L) > 0L,
        )
    }

    @Test
    fun decodesAuthResponse() {
        val response = hapiJson.decodeFromString(HapiAuthResponse.serializer(), fixture("auth_response.json"))

        assertEquals("<jwt>", response.token)
        assertNotNull("user 是可选的，但真实响应里带着它", response.user)
    }

    @Test
    fun decodesHealth() {
        val health = hapiJson.decodeFromString(
            HapiHealth.serializer(),
            """{"status":"ok","protocolVersion":1,"hubId":"x","capabilities":{"workGraph":true}}""",
        )

        assertEquals("ok", health.status)
        assertEquals(1, health.protocolVersion)
    }

    @Test
    fun parsesEverySampleFrame() {
        val payloads = fixture("events_sample.sse")
            .lineSequence()
            .filter { it.startsWith("data: ") }
            .map { it.removePrefix("data: ") }
            .toList()

        assertTrue("样例里应有 8 类帧，实际 ${payloads.size}", payloads.size >= 8)

        val envelopes = payloads.map { parseHapiEnvelope(it) }
        assertTrue("每一帧都应能解析", envelopes.all { it != null })

        val types = envelopes.mapNotNull { it?.type }.toSet()
        assertTrue(
            "缺少实测到的帧类型：$types",
            types.containsAll(
                listOf(
                    "connection-changed",
                    "machine-updated",
                    "session-added",
                    "session-updated",
                    "message-received",
                    "heartbeat",
                    "messages-consumed",
                    "session-ended",
                ),
            ),
        )
    }

    @Test
    fun payloadLocationDiffersPerType() {
        val envelopes = fixture("events_sample.sse")
            .lineSequence()
            .filter { it.startsWith("data: ") }
            .mapNotNull { parseHapiEnvelope(it.removePrefix("data: ")) }
            .associateBy { it.type }

        // 最容易写错的一处：会话补丁在 data 里，消息体却在**顶层** message。
        // 按「所有类型都在 data 下」实现，消息会全部解成空。
        assertNotNull(
            "session-updated 的补丁应在 data 下",
            envelopes.getValue("session-updated").body["data"],
        )
        assertNotNull(
            "message-received 的消息体在顶层 message，不在 data 下",
            envelopes.getValue("message-received").body["message"],
        )
        assertNotNull(
            "messages-consumed 的 localIds 在顶层",
            envelopes.getValue("messages-consumed").body["localIds"],
        )
        // 心跳不带 sessionId：把它当成会话事件会把状态机带偏。
        assertNull(envelopes.getValue("heartbeat").sessionId)
    }

    @Test
    fun undecodableFrameIsDroppedNotThrown() {
        assertNull(parseHapiEnvelope("不是 JSON"))
        assertNull(parseHapiEnvelope("""{"data":{"a":1}}"""))
        assertEquals("heartbeat", parseHapiEnvelope("""{"type":"heartbeat"}""")?.type)
    }

    // ─── 审批（S4）─────────────────────────────────────────────────────────────
    //
    // 这组没有抓包样本：手头那个 hub 会话没触发过确认。形状取自 hub 自己的 zod
    // schema（`requests` 是 `requestId → {tool, toolCallId?, arguments, createdAt?}`），
    // 真机跑到之后应该补一份真报文替换掉这几条。

    @Test
    fun decodesAgentStateFromSessionPatch() {
        // `session-updated` 的补丁对象是会话的子集：按整条会话解，字段名对不上会立刻暴露。
        val frame = """
            {"type":"session-updated","sessionId":"s1","data":{
              "agentStateVersion":7,
              "agentState":{"requests":{"req-1":{
                "tool":"Bash","toolCallId":"call_1","arguments":{"command":"ls -la"},
                "createdAt":1797100157678}}},
              "updatedAt":1797100157706}}
        """.trimIndent()
        val data = checkNotNull(checkNotNull(parseHapiEnvelope(frame)).body["data"]).jsonObject
        val patch = hapiJson.decodeFromJsonElement(HapiSession.serializer(), data)

        assertEquals(7L, patch.agentStateVersion)
        val request = checkNotNull(patch.agentState?.requests?.get("req-1"))
        assertEquals("Bash", request.tool)
        assertEquals("call_1", request.toolCallId)
        assertEquals(1797100157678L, request.createdAt)
        assertEquals("ls -la", request.arguments?.jsonObject?.get("command")?.jsonPrimitive?.content)
    }

    @Test
    fun decodesSingleSessionResponse() {
        val session = hapiJson
            .decodeFromString(
                HapiSessionResponse.serializer(),
                """{"session":{"id":"s1","active":true,"agentStateVersion":3,"agentState":{"requests":{}}}}""",
            )
            .session

        assertEquals("s1", session?.id)
        assertEquals(true, session?.active)
        assertEquals(emptyMap<String, HapiPermissionRequest>(), session?.agentState?.requests)
    }

    @Test
    fun completedRequestsWithUnknownFieldsDoNotBreakDecoding() {
        // 已答的请求会带 `status` / `decision`，我们不解它们——但上游多给字段绝不能抛，
        // 一抛就是整条补丁作废，卡片永远消不掉。
        val session = hapiJson
            .decodeFromString(
                HapiSessionResponse.serializer(),
                """
                {"session":{"id":"s1","agentState":{
                  "requests":{},
                  "completedRequests":{"r":{"tool":"Bash","status":"approved",
                    "decision":"approved_for_session","completedAt":1797100157678}}}}}""".trimIndent(),
            )
            .session

        assertTrue(session?.agentState?.requests?.isEmpty() == true)
        assertEquals("Bash", session?.agentState?.completedRequests?.get("r")?.tool)
    }

    // ─── 附件 / 文件 / 机器（S5）───────────────────────────────────────────────
    //
    // 这一组全是**真 hub 抓包**（0.37.3，本机 127.0.0.1:3006），脱敏后落在
    // `resources/hapi/`。与 S4 那三条手写帧不同，这些字段名不该再靠猜。

    @Test
    fun decodesUploadResponseIntoAPath() {
        val raw = fixture("upload_response.json")
        val path = checkNotNull(HapiAttachments.uploadedPath(raw)) { "真实上传响应里应有 path" }

        assertTrue("落盘路径在 hub 的上传目录下：$path", path.startsWith("/tmp/hapi-blobs/"))
        // 服务端会把落盘名改写成 `<ts>-<uuid>-<原名>`，所以原始文件名必须我们自己留——
        // 从 path 反推只会得到一个带时间戳的名字。
        assertTrue("落盘名带服务端前缀：$path", path.substringAfterLast('/').contains("-eta-probe.txt"))
        assertTrue(path.substringAfterLast('/').substringBefore("-eta-probe.txt").isNotBlank())
    }

    @Test
    fun filesListingCarriesBothTheNameAndTheDirectoryPart() {
        val obj = hapiJson.parseToJsonElement(fixture("files_response.json")).jsonObject
        assertEquals(true, obj["success"]?.jsonPrimitive?.content?.toBoolean())
        val files = checkNotNull(obj["files"]).jsonArray
        assertTrue(files.isNotEmpty())

        // `fileName` 是最后一段、`filePath` 是目录段：两者拆开给，界面不用自己 split。
        val nested = files.map { it.jsonObject }.first { it["filePath"]?.jsonPrimitive?.content?.isNotEmpty() == true }
        val name = nested.getValue("fileName").jsonPrimitive.content
        val dir = nested.getValue("filePath").jsonPrimitive.content
        assertEquals("$dir/$name", nested.getValue("fullPath").jsonPrimitive.content)
    }

    @Test
    fun singleFileContentIsBase64WithItsSize() {
        val obj = hapiJson.parseToJsonElement(fixture("file_response.json")).jsonObject
        assertEquals(true, obj["success"]?.jsonPrimitive?.content?.toBoolean())
        val decoded = java.util.Base64.getDecoder().decode(obj.getValue("content").jsonPrimitive.content)
        assertEquals("# readme\n", String(decoded))
        assertEquals(decoded.size.toLong(), obj.getValue("size").jsonPrimitive.longOrNull)
        assertNotNull(obj["modified"])
    }

    @Test
    fun directoryListingPutsDirectoriesFirst() {
        val entries = hapiJson.parseToJsonElement(fixture("directory_response.json"))
            .jsonObject.getValue("entries").jsonArray.map { it.jsonObject }
        assertTrue("真实目录里有子目录与文件各一", entries.size >= 2)
        val firstFile = entries.indexOfFirst { it["type"]?.jsonPrimitive?.content == "file" }
        val lastDir = entries.indexOfLast { it["type"]?.jsonPrimitive?.content == "directory" }
        assertTrue("真实样本里应同时有目录与文件", firstFile >= 0 && lastDir >= 0)
        assertTrue("目录应排在文件之前", lastDir < firstFile)
    }

    @Test
    fun gitStatusFailureStillCarriesTheRawCommandOutput() {
        // hub 不做解析：成功给 git 原文，失败给 exitCode + stderr。
        // 拿 `success` 一个字段判断会丢掉「为什么失败」，而那正是界面上唯一能说清的部分。
        val obj = hapiJson.parseToJsonElement(fixture("git_status_error.json")).jsonObject
        assertEquals(false, obj["success"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(128L, obj["exitCode"]?.jsonPrimitive?.longOrNull)
        assertTrue(obj.getValue("stderr").jsonPrimitive.content.contains("not a git repository"))
        assertTrue(obj.getValue("error").jsonPrimitive.content.contains("git status --porcelain=v2"))
    }

    @Test
    fun machineListCarriesWorkspaceRootsAndAgentFlavors() {
        val machine = hapiJson.parseToJsonElement(fixture("machines.json"))
            .jsonObject.getValue("machines").jsonArray.first().jsonObject
        val metadata = machine.getValue("metadata").jsonObject

        assertTrue("新建会话只允许在 workspaceRoots 下选目录", metadata.getValue("workspaceRoots").jsonArray.isNotEmpty())
        assertEquals(true, machine["active"]?.jsonPrimitive?.content?.toBoolean())

        // agent 列表来自该 runner 自报，不能写死：换台机器这份表就不同。
        val flavors = machine.getValue("runnerState").jsonObject
            .getValue("capabilities").jsonObject
            .getValue("agentConfigs").jsonArray
            .map { it.jsonObject.getValue("flavor").jsonPrimitive.content }
        assertTrue("真实 runner 应报出 claude 与 codex：$flavors", flavors.containsAll(listOf("claude", "codex")))
    }

    @Test
    fun machineDirectoryListingMarksGitRepos() {
        // 会话级 `directory` 没有 `isGitRepo`，机器级多了这一位——建会话选目录全靠它打标。
        val entries = hapiJson.parseToJsonElement(fixture("list_directory_response.json"))
            .jsonObject.getValue("entries").jsonArray.map { it.jsonObject }
        assertTrue(entries.isNotEmpty())
        assertTrue("每个条目都应带 isGitRepo", entries.all { it.containsKey("isGitRepo") })
    }

    @Test
    fun realMachineListDecodesIntoASpawnableHost() {
        // 不只是「能解析」：这条要求它经 HapiSpawn 之后确实是一台**现在就能建会话**的机器。
        // 真实 runner 报了 agent-availability，缺这一条 hub 会直接拒绝 spawn。
        val hosts = HapiSpawn.hosts(fixture("machines.json"))

        assertEquals(1, hosts.size)
        val host = hosts.single()
        assertNull("真实样本应能直接建会话：${host.blocker}", host.blocker)
        assertTrue("起始目录来自 workspaceRoots", host.roots.isNotEmpty())
        assertTrue("agent 清单不能为空", host.agents.isNotEmpty())
        assertTrue(
            "真实 runner 应报出 claude 与 codex：${host.agents.map { it.id }}",
            host.agents.map { it.id }.containsAll(listOf("claude", "codex")),
        )
    }

    @Test
    fun realMachineDirectoryListingDecodesIntoAbsolutePaths() {
        val root = "/workspace"
        val entries = HapiSpawn.entries(fixture("list_directory_response.json"), root)

        assertTrue(entries.isNotEmpty())
        // 服务端只回名字，路径是客户端拼的；拼错的话下一次列举会 404。
        assertTrue(entries.all { it.path.startsWith("$root/") })
        assertTrue(entries.all { it.isDirectory })
        // 目录优先：真实样本全是目录，取反断言「文件不该跑到目录前面」。
        assertEquals(entries.sortedBy { it.name.lowercase() }, entries)
    }
}
