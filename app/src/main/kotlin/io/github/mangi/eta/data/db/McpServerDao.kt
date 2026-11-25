package io.github.mangi.eta.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Dao
internal interface McpServerDao {
    @Transaction
    @Query("SELECT * FROM mcp_servers ORDER BY sort_order ASC")
    fun serversWithChunksFlow(): Flow<List<McpServerWithChunks>>

    @Transaction
    @Query("SELECT * FROM mcp_servers ORDER BY sort_order ASC")
    suspend fun serversWithChunks(): List<McpServerWithChunks>

    @Transaction
    @Query("SELECT * FROM mcp_servers WHERE id = :id")
    suspend fun serverWithChunksById(id: String): McpServerWithChunks?

    fun serversFlow(): Flow<List<McpServerEntity>> =
        serversWithChunksFlow().map { rows -> rows.map(McpServerWithChunks::toEntity) }

    suspend fun servers(): List<McpServerEntity> =
        serversWithChunks().map(McpServerWithChunks::toEntity)

    suspend fun serverById(id: String): McpServerEntity? =
        serverWithChunksById(id)?.toEntity()

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRow(server: McpServerEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRowReplacing(server: McpServerEntity)

    @Transaction
    suspend fun insert(server: McpServerEntity) {
        val stored = server.toStoredEntity()
        insertRow(stored)
        replaceToolChunks(server.id, server.toolsJson)
    }

    @Update
    suspend fun updateRow(server: McpServerEntity): Int

    @Transaction
    suspend fun update(server: McpServerEntity): Int {
        val stored = server.toStoredEntity()
        val updated = updateRow(stored)
        if (updated == 1) replaceToolChunks(server.id, server.toolsJson)
        return updated
    }

    @Query("DELETE FROM mcp_servers WHERE id = :id")
    suspend fun delete(id: String): Int

    @Query("DELETE FROM mcp_servers")
    suspend fun deleteAll()

    @Transaction
    suspend fun insertAll(servers: List<McpServerEntity>) {
        servers.forEach { server ->
            val stored = server.toStoredEntity()
            insertRowReplacing(stored)
            replaceToolChunks(server.id, server.toolsJson)
        }
    }

    @Transaction
    suspend fun replaceAll(servers: List<McpServerEntity>) {
        deleteAll()
        insertAll(servers)
    }

    @Query("DELETE FROM mcp_server_tool_chunks WHERE server_id = :serverId")
    suspend fun deleteToolChunks(serverId: String)

    @Insert
    suspend fun insertToolChunks(chunks: List<McpServerToolChunkEntity>)

    @Query("SELECT * FROM mcp_server_tool_chunks WHERE server_id = :serverId ORDER BY chunk_index ASC")
    suspend fun toolChunks(serverId: String): List<McpServerToolChunkEntity>

    private suspend fun replaceToolChunks(serverId: String, toolsJson: String) {
        deleteToolChunks(serverId)
        if (toolsJson.length <= MCP_INLINE_TOOLS_LIMIT_CHARS) return
        insertToolChunks(
            chunkMcpToolsJson(toolsJson).mapIndexed { index, content ->
                McpServerToolChunkEntity(serverId, index, content)
            },
        )
    }
}
