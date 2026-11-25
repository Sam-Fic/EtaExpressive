package io.github.mangi.eta.data.db

import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpDiscoveryTruncation
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class McpEntitiesTest {
    @Test
    fun legacyUnavailableReasonIsIgnoredWhenLoadingCachedTools() {
        val entity = McpServerEntity(
            id = "server",
            name = "Server",
            url = "https://example.com/mcp",
            enabled = true,
            protocolMode = McpProtocolMode.AUTO,
            authorizationType = McpAuthorizationType.NONE,
            toolsJson = """[{"name":"create_task","inputSchemaJson":"{\"type\":\"object\",\"anyOf\":[]}","unavailableReason":"暂不支持 schema 关键字 anyOf"}]""",
            enabledToolNamesJson = """["create_task"]""",
            createdAt = 1L,
            sortOrder = 0,
            lastRefreshedAt = null,
            lastProtocolVersion = null,
            toolsExpireAt = null,
        )

        val server = entity.toDomain()

        assertEquals(listOf("create_task"), server.tools.map { it.name })
        assertEquals(listOf("create_task"), server.activeTools.map { it.name })
        // 旧行缺列时按 false 解出，不改变既有渐进加载行为。
        assertEquals(false, server.alwaysLoad)
        assertNull(server.toolsTruncationReason)
    }

    @Test
    fun alwaysLoadRoundTripsThroughEntity() {
        val domain = io.github.mangi.eta.data.model.McpServerSetting(
            id = "server",
            name = "Server",
            url = "https://example.com/mcp",
            alwaysLoad = true,
            enabledToolNames = setOf("create_task"),
            tools = listOf(
                io.github.mangi.eta.data.model.McpToolDefinition(
                    name = "create_task",
                    inputSchemaJson = """{"type":"object"}""",
                    alwaysLoad = true,
                    searchHint = "quick task",
                ),
            ),
        )
        val restored = domain.toEntity().toDomain()
        assertEquals(true, restored.alwaysLoad)
        assertEquals(true, restored.tools.single().alwaysLoad)
        assertEquals("quick task", restored.tools.single().searchHint)
    }

    @Test
    fun truncationReasonsRoundTripAndUnknownValuesAreIgnored() {
        for (reason in McpDiscoveryTruncation.entries) {
            val domain = McpServerSetting(
                id = "server-${reason.wireValue}",
                name = "Server",
                url = "https://example.com/mcp",
                toolsTruncationReason = reason,
            )
            val entity = domain.toEntity()
            assertEquals(reason.wireValue, entity.toolsTruncationReason)
            assertEquals(reason, entity.toDomain().toolsTruncationReason)
        }
        val entity = McpServerSetting(id = "server", name = "Server", url = "https://example.com/mcp")
            .toEntity()
            .copy(toolsTruncationReason = "future_reason")
        assertNull(entity.toDomain().toolsTruncationReason)
        assertNull(McpDiscoveryTruncation.fromWireValue(null))
    }

    @Test
    fun backupJsonWithoutTruncationFieldKeepsCachedTools() {
        val json = Json { encodeDefaults = true }
        val domain = McpServerSetting(
            id = "server",
            name = "Server",
            url = "https://example.com/mcp",
            tools = listOf(McpToolDefinition(name = "search", inputSchemaJson = """{"type":"object"}""")),
            enabledToolNames = setOf("search"),
            toolsTruncationReason = McpDiscoveryTruncation.PAGE_LIMIT,
        )
        val encoded = json.encodeToString(McpServerEntity.serializer(), domain.toEntity())
        val legacyFields = json.parseToJsonElement(encoded).jsonObject.toMutableMap()
        legacyFields.remove("toolsTruncationReason")
        val restored = json.decodeFromString(
            McpServerEntity.serializer(),
            JsonObject(legacyFields).toString(),
        ).toDomain()

        assertNull(restored.toolsTruncationReason)
        assertEquals(listOf("search"), restored.tools.map { it.name })
        assertEquals(setOf("search"), restored.enabledToolNames)
    }
}
