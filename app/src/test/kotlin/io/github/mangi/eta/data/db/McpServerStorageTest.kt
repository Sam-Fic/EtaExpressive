package io.github.mangi.eta.data.db

import android.content.Context
import androidx.room.Room
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpServerStorageTest {
    private val context = RuntimeEnvironment.getApplication() as Context
    private lateinit var database: EtaDatabase
    private lateinit var dao: McpServerDao

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(context, EtaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.mcpServerDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun largeCatalogRoundTripsThroughChunksWithoutSplittingSurrogatePairs() = runBlocking(Dispatchers.IO) {
        val description = buildString { repeat(50_000) { append("中😀") } }
        val plaintext = server("large", description).toEntity().toolsJson
        assertTrue(plaintext.length > MCP_INLINE_TOOLS_LIMIT_CHARS)

        dao.insert(server("large", description).toEntity())

        assertEquals(CHUNKED_TOOLS_JSON, rawCell("SELECT tools_json FROM mcp_servers WHERE id = 'large'"))
        val chunks = dao.toolChunks("large")
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.content.length <= MCP_TOOL_CHUNK_CHARS })
        chunks.forEach { chunk -> assertBalancedSurrogates(chunk.content) }
        assertEquals(plaintext, chunks.joinToString("") { it.content })
        val restored = requireNotNull(dao.serverById("large"))
        assertEquals(plaintext, restored.toolsJson)
        assertEquals(description, restored.toDomain().tools.single().description)

        val changedDescription = "已更新😀" + description
        val changed = server("large", changedDescription).toEntity()
        assertEquals(1, dao.update(changed))
        assertEquals(CHUNKED_TOOLS_JSON, rawCell("SELECT tools_json FROM mcp_servers WHERE id = 'large'"))
        assertEquals(changed.toolsJson, dao.toolChunks("large").joinToString("") { it.content })
        assertEquals(changed.toolsJson, dao.serverById("large")!!.toolsJson)

        val small = server("large", "small").toEntity()
        assertEquals(1, dao.update(small))
        assertEquals(small.toolsJson, rawCell("SELECT tools_json FROM mcp_servers WHERE id = 'large'"))
        assertTrue(dao.toolChunks("large").isEmpty())
    }

    @Test
    fun failedChunkWriteRollsBackTheMainRowAndDoesNotEmitPartialState() = runBlocking(Dispatchers.IO) {
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_second_chunk BEFORE INSERT ON mcp_server_tool_chunks " +
                "WHEN NEW.chunk_index = 1 BEGIN SELECT RAISE(ABORT, 'test failure'); END",
        )
        val emissions = CopyOnWriteArrayList<String>()
        val collector = launch {
            dao.serversFlow().map { servers -> servers.singleOrNull()?.toolsJson.orEmpty() }
                .take(1).toList(emissions)
        }

        val result = runCatching { dao.insert(server("large", largeDescription()).toEntity()) }
        assertTrue(result.isFailure)
        assertEquals(null, dao.serverById("large"))
        assertTrue(dao.toolChunks("large").isEmpty())
        withTimeout(2_000) { collector.join() }
        assertEquals(listOf(""), emissions)
    }

    @Test
    fun flowHydratesChunkedCatalogsAfterAtomicUpdates() = runBlocking(Dispatchers.IO) {
        val large = server("flow", largeDescription()).toEntity()
        val small = server("flow", "small").toEntity()
        dao.insert(large)
        val emissions = CopyOnWriteArrayList<String>()
        val collector = launch {
            dao.serversFlow().map { servers -> servers.single().toolsJson }.take(2).toList(emissions)
        }
        withTimeout(2_000) { while (emissions.isEmpty()) delay(10) }

        assertEquals(1, dao.update(small))
        withTimeout(2_000) { collector.join() }

        assertEquals(listOf(large.toolsJson, small.toolsJson), emissions)
    }

    @Test
    fun replaceAllRechunksPlaintextAndDeleteCascadesChunks() = runBlocking(Dispatchers.IO) {
        dao.insert(server("old", largeDescription()).toEntity())
        assertTrue(dao.toolChunks("old").isNotEmpty())

        val legacyPlaintext = server("legacy", largeDescription()).toEntity()
        dao.replaceAll(listOf(legacyPlaintext, server("inline", "small").toEntity()))

        assertEquals(setOf("legacy", "inline"), dao.servers().map { it.id }.toSet())
        assertTrue(dao.toolChunks("old").isEmpty())
        assertTrue(dao.toolChunks("legacy").size > 1)
        assertEquals(legacyPlaintext.toolsJson, dao.serverById("legacy")!!.toolsJson)
        assertEquals(1, dao.delete("legacy"))
        assertTrue(dao.toolChunks("legacy").isEmpty())
        assertEquals(listOf("inline"), dao.servers().map { it.id })
    }

    private fun server(id: String, description: String) = McpServerSetting(
        id = id,
        name = id,
        url = "https://example.com/mcp",
        tools = listOf(
            McpToolDefinition(
                name = "search",
                description = description,
                inputSchemaJson = """{"type":"object","description":"$description"}""",
            ),
        ),
        createdAt = 1,
        sortOrder = 0,
    )

    private fun largeDescription(): String = buildString { repeat(50_000) { append("中😀") } }

    private fun rawCell(query: String): String? =
        database.openHelper.readableDatabase.query(query).use { cursor ->
            if (cursor.moveToFirst()) {
                if (cursor.isNull(0)) null else cursor.getString(0)
            } else {
                null
            }
        }

    private fun assertBalancedSurrogates(value: String) {
        value.indices.forEach { index ->
            val code = value[index]
            if (Character.isHighSurrogate(code)) {
                assertTrue("高代理位位于块尾", index + 1 < value.length)
                assertTrue(Character.isLowSurrogate(value[index + 1]))
            }
            if (Character.isLowSurrogate(code)) {
                assertTrue("低代理位位于块首", index > 0)
                assertTrue(Character.isHighSurrogate(value[index - 1]))
            }
        }
    }
}
