package io.github.mangi.eta.agent.remote.hapi

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 消息表的幂等与排序。
 *
 * 这两条是 S2 的地基：同一条消息会从 `message-received` 帧与断线补拉的 `latest` 页
 * **两条路**进来，补拉页还可能与实时帧乱序交织。append 会把对话复制一遍，
 * 而在写侧排序会排出一堆看不见的错误。
 */
class HapiMessageStoreTest {

    private fun message(id: String, seq: Long, at: Long?, text: String = id): HapiMessage =
        hapiJson.decodeFromString(
            HapiMessage.serializer(),
            """{"id":"$id","seq":$seq,"invokedAt":${at ?: "null"},"createdAt":1,
               "content":{"role":"user","content":{"type":"text","text":"$text"}}}""",
        )

    @Test
    fun sameIdReplacesInPlaceInsteadOfAppending() {
        val store = HapiMessageStore()
        store.upsert(message("m1", 1, 100, text = "第一次"))
        store.upsert(message("m1", 1, 100, text = "第二次"))

        assertEquals("同 id 应该整条替换，不是新增一行", 1, store.size)
        assertEquals("第二次", store.ordered().single().content?.content?.text("text"))
    }

    @Test
    fun mergingSamePageTwiceIsIdempotent() {
        val store = HapiMessageStore()
        val page = listOf(message("m1", 1, 100), message("m2", 2, 200))
        store.mergePage(page)
        store.mergePage(page)

        assertEquals(2, store.size)
    }

    @Test
    fun mergeDoesNotDropMessagesThatArrivedWhileFetching() {
        val store = HapiMessageStore()
        // 补拉请求先发出、响应后到：期间实时帧已经落到表里了。
        store.upsert(message("live", 9, 900))
        store.mergePage(listOf(message("m1", 1, 100)))

        assertEquals("补拉不能把请求期间到达的消息抹掉", 2, store.size)
        assertEquals(listOf("m1", "live"), store.ordered().map { it.id })
    }

    @Test
    fun orderedSortsByTimestampNotInsertionOrder() {
        val store = HapiMessageStore()
        // 故意倒着写：seq 是入表顺序，invokedAt 才是发生顺序。
        store.upsert(message("c", 3, 300))
        store.upsert(message("a", 1, 100))
        store.upsert(message("b", 2, 200))

        assertEquals(listOf("a", "b", "c"), store.ordered().map { it.id })
    }

    @Test
    fun seqBreaksTiesOnIdenticalTimestamps() {
        val store = HapiMessageStore()
        store.upsert(message("second", 2, 100))
        store.upsert(message("first", 1, 100))

        assertEquals(listOf("first", "second"), store.ordered().map { it.id })
    }

    @Test
    fun messageWithoutInvokedAtFallsBackToCreatedAt() {
        val store = HapiMessageStore()
        store.upsert(message("noInvokedAt", 5, null))
        store.upsert(message("later", 1, 500))

        // 缺 invokedAt 时退回 createdAt（fixture 里给了 1），所以它排在最前。
        assertEquals(listOf("noInvokedAt", "later"), store.ordered().map { it.id })
    }

    @Test
    fun clearingDropsEverything() {
        val store = HapiMessageStore()
        store.upsert(message("m1", 1, 100))
        store.clear()

        assertEquals(0, store.size)
        assertEquals(emptyList<HapiMessage>(), store.ordered())
    }

    private fun kotlinx.serialization.json.JsonObject.text(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)
            ?.let { if (it is kotlinx.serialization.json.JsonNull) null else it.content }
}
