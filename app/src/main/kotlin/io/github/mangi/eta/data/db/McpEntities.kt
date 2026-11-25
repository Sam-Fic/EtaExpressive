package io.github.mangi.eta.data.db

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import io.github.mangi.eta.data.model.McpDiscoveryTruncation
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
@Entity(tableName = "mcp_servers")
internal data class McpServerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean,
    @ColumnInfo(name = "protocol_mode") val protocolMode: String,
    @ColumnInfo(name = "authorization_type") val authorizationType: String,
    @ColumnInfo(name = "tools_json") val toolsJson: String,
    @ColumnInfo(name = "enabled_tool_names_json") val enabledToolNamesJson: String,
    /** 服务器级常驻加载；旧库由迁移补列并按 0 处理。 */
    @ColumnInfo(name = "always_load") val alwaysLoad: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    @ColumnInfo(name = "last_refreshed_at") val lastRefreshedAt: Long?,
    @ColumnInfo(name = "last_protocol_version") val lastProtocolVersion: String?,
    @ColumnInfo(name = "tools_expire_at") val toolsExpireAt: Long?,
    @ColumnInfo(name = "tools_truncation_reason") val toolsTruncationReason: String? = null,
)

@Entity(
    tableName = "mcp_server_tool_chunks",
    primaryKeys = ["server_id", "chunk_index"],
    foreignKeys = [
        ForeignKey(
            entity = McpServerEntity::class,
            parentColumns = ["id"],
            childColumns = ["server_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["server_id"])],
)
internal data class McpServerToolChunkEntity(
    @ColumnInfo(name = "server_id") val serverId: String,
    @ColumnInfo(name = "chunk_index") val chunkIndex: Int,
    val content: String,
)

internal data class McpServerWithChunks(
    @Embedded val server: McpServerEntity,
    @Relation(parentColumn = "id", entityColumn = "server_id")
    val toolChunks: List<McpServerToolChunkEntity>,
) {
    fun toEntity(): McpServerEntity {
        if (server.toolsJson != CHUNKED_TOOLS_JSON) return server
        val chunks = toolChunks.sortedBy(McpServerToolChunkEntity::chunkIndex)
        chunks.forEachIndexed { index, chunk ->
            check(chunk.chunkIndex == index) { "MCP 工具目录分块不连续：serverId=${server.id}" }
        }
        return server.copy(toolsJson = chunks.joinToString(separator = "") { it.content })
    }
}

internal const val CHUNKED_TOOLS_JSON = "eta:mcp-tools-chunks:v1"
internal const val MCP_INLINE_TOOLS_LIMIT_CHARS = 128 * 1024
internal const val MCP_TOOL_CHUNK_CHARS = 16 * 1024

internal fun McpServerEntity.toStoredEntity(): McpServerEntity =
    if (toolsJson.length > MCP_INLINE_TOOLS_LIMIT_CHARS) copy(toolsJson = CHUNKED_TOOLS_JSON) else this

internal fun chunkMcpToolsJson(toolsJson: String): List<String> {
    if (toolsJson.isEmpty()) return emptyList()
    val chunks = mutableListOf<String>()
    var start = 0
    while (start < toolsJson.length) {
        var end = minOf(start + MCP_TOOL_CHUNK_CHARS, toolsJson.length)
        if (end < toolsJson.length && Character.isHighSurrogate(toolsJson[end - 1]) &&
            Character.isLowSurrogate(toolsJson[end])
        ) {
            end--
        }
        check(end > start) { "MCP 工具目录分块长度无效" }
        chunks += toolsJson.substring(start, end)
        start = end
    }
    return chunks
}

private val mcpJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun McpServerSetting.toEntity(): McpServerEntity = McpServerEntity(
    id = id,
    name = name,
    url = url,
    enabled = enabled,
    protocolMode = protocolMode,
    authorizationType = authorizationType,
    toolsJson = mcpJson.encodeToString(ListSerializer(McpToolDefinition.serializer()), tools),
    enabledToolNamesJson = mcpJson.encodeToString(SetSerializer(String.serializer()), enabledToolNames),
    alwaysLoad = alwaysLoad,
    createdAt = createdAt,
    sortOrder = sortOrder,
    lastRefreshedAt = lastRefreshedAt,
    lastProtocolVersion = lastProtocolVersion,
    toolsExpireAt = toolsExpireAt,
    toolsTruncationReason = toolsTruncationReason?.wireValue,
)

internal fun McpServerEntity.toDomain(): McpServerSetting = McpServerSetting(
    id = id,
    name = name,
    url = url,
    enabled = enabled,
    protocolMode = protocolMode,
    authorizationType = authorizationType,
    tools = runCatching {
        mcpJson.decodeFromString(ListSerializer(McpToolDefinition.serializer()), toolsJson)
    }.getOrDefault(emptyList()),
    enabledToolNames = runCatching {
        mcpJson.decodeFromString(SetSerializer(String.serializer()), enabledToolNamesJson)
    }.getOrDefault(emptySet()),
    alwaysLoad = alwaysLoad,
    createdAt = createdAt,
    sortOrder = sortOrder,
    lastRefreshedAt = lastRefreshedAt,
    lastProtocolVersion = lastProtocolVersion,
    toolsExpireAt = toolsExpireAt,
    toolsTruncationReason = McpDiscoveryTruncation.fromWireValue(toolsTruncationReason),
)
