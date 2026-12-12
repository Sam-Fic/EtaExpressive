package io.github.mangi.eta.agent.remote.hapi

import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
}
