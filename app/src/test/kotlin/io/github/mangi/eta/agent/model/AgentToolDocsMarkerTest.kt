package io.github.mangi.eta.agent.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 压缩后的工具文档标记：只抽取一次、跳过保留尾已有文档、超长参数宁可不给 schema。
 */
class AgentToolDocsMarkerTest {
    private fun toolResult(vararg docs: Pair<String, JSONObject>): AgentModelClient.ConversationMessage {
        val array = docs.joinToString(",") { (name, payload) ->
            JSONObject()
                .put("name", name)
                .put("description", "doc for $name")
                .put("parameters", payload)
                .toString()
        }
        return AgentModelClient.ConversationMessage(
            role = "tool",
            content = """{"ok":true,"tool_docs":[$array]}""",
        )
    }

    private fun payload(extra: String = ""): JSONObject =
        JSONObject().put("type", "object").put("description", extra)

    @Test
    fun extractsDocsAndRoundTripsNames() {
        val marker = AgentToolDocsMarker.marker(
            listOf(toolResult("create_task" to payload(), "list_tasks" to payload())),
        )!!
        assertTrue(marker.startsWith(AgentToolDocsMarker.PREFIX))
        assertEquals(
            setOf("create_task", "list_tasks"),
            AgentToolDocsMarker.documentedNames(listOf(marker)),
        )
        assertTrue(marker.contains("\"description\""))
    }

    @Test
    fun skipsAlreadyDocumentedAndOversizedParameters() {
        val oversized = payload("x".repeat(900))
        val marker = AgentToolDocsMarker.marker(
            listOf(toolResult("keep" to payload(), "already" to payload(), "huge" to oversized)),
            alreadyDocumented = setOf("already"),
        )!!
        assertEquals(setOf("keep"), AgentToolDocsMarker.documentedNames(listOf(marker)))
        assertFalse("超长参数不能写入截断的 schema", marker.contains("\"name\":\"huge\""))
        assertTrue("超长参数应提示重新加载", marker.contains("\"needs_refresh\":[\"huge\"]"))
    }

    @Test
    fun returnsNullWhenNothingToPreserve() {
        assertNull(AgentToolDocsMarker.marker(emptyList()))
        assertNull(
            AgentToolDocsMarker.marker(
                listOf(toolResult("already" to payload())),
                alreadyDocumented = setOf("already"),
            ),
        )
        assertNull(AgentToolDocsMarker.marker(listOf(AgentModelClient.ConversationMessage(role = "tool", content = "not json"))))
    }

    @Test
    fun capsDocumentCount() {
        val docs = (1..13).map { "tool_$it" to payload() }.toTypedArray()
        val marker = AgentToolDocsMarker.marker(listOf(toolResult(*docs)))!!
        assertEquals(12, AgentToolDocsMarker.documentedNames(listOf(marker)).size)
        assertTrue(marker.contains("\"truncated\":true"))
    }

    @Test
    fun carriesForwardExistingDocsMarker() {
        // 连续压缩：第一次写下的文档标记落在前缀里，第二次压缩必须继续携带。
        val first = AgentToolDocsMarker.marker(listOf(toolResult("create_task" to payload())))!!
        val second = AgentToolDocsMarker.marker(
            listOf(AgentModelClient.ConversationMessage(role = "system", content = first)),
        )!!
        assertEquals(setOf("create_task"), AgentToolDocsMarker.documentedNames(listOf(second)))
    }

    @Test
    fun carriesForwardNeedsRefreshNames() {
        val oversized = payload("x".repeat(900))
        val first = AgentToolDocsMarker.marker(listOf(toolResult("huge" to oversized)))!!
        val second = AgentToolDocsMarker.marker(
            listOf(AgentModelClient.ConversationMessage(role = "system", content = first)),
        )!!
        assertTrue(second.contains("\"needs_refresh\":[\"huge\"]"))
    }

    @Test
    fun groupMarkerReaderIgnoresDocsMarker() {
        val docs = AgentToolDocsMarker.marker(listOf(toolResult("task" to payload())))!!
        assertTrue(AgentToolGroups.openedGroupsFromMarkers(listOf(docs)).isEmpty())
    }
}
