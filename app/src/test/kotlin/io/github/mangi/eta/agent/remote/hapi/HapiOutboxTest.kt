package io.github.mangi.eta.agent.remote.hapi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 乐观消息的账本与「乐观行 ↔ 真消息」的合成。
 *
 * 这里的每一条都对应一类真机上很难复现的界面事故：气泡在眼前消失、同一条消息出现两次、
 * 排队中的消息提前被抹掉。它们都不需要网络，纯对象逻辑，所以必须钉死。
 */
class HapiOutboxTest {

    private fun message(id: String, localId: String?, text: String, at: Long = 2_000L): HapiMessage =
        hapiJson.decodeFromString(
            HapiMessage.serializer(),
            """{"id":"$id","seq":1,"localId":${localId?.let { "\"$it\"" } ?: "null"},"invokedAt":$at,
               "content":{"role":"user","content":{"type":"text","text":"$text"}}}""",
        )

    // ─── 账本 ──────────────────────────────────────────────────────────────────

    @Test
    fun pendingKeepsSendOrder() {
        val outbox = HapiOutbox()
        outbox.record("a", "一", 1_000L)
        outbox.record("b", "二", 1_001L)
        outbox.record("c", "三", 1_002L)

        assertEquals(listOf("a", "b", "c"), outbox.pending(1_003L).map { it.localId })
    }

    @Test
    fun reconcilingWithALandedMessageDropsItFromTheLedger() {
        val outbox = HapiOutbox()
        outbox.record("eta-1", "你好", 1_000L)

        val removed = outbox.reconcileWith(listOf(message("m1", "eta-1", "你好")))

        assertEquals(1, removed)
        assertEquals(0, outbox.size)
    }

    @Test
    fun foreignMessagesDoNotTouchOurLedger() {
        val outbox = HapiOutbox()
        outbox.record("eta-1", "你好", 1_000L)

        // 别的客户端发来的消息（localId 为空）与别人带 localId 的消息都不该动我们的账。
        assertEquals(0, outbox.reconcileWith(listOf(message("m1", null, "别人的"))))
        assertEquals(0, outbox.reconcileWith(listOf(message("m2", "web-9", "别人的"))))
        assertEquals(1, outbox.size)
    }

    @Test
    fun repeatingTheSamePageDoesNotRemoveTwice() {
        val outbox = HapiOutbox()
        outbox.record("eta-1", "你好", 1_000L)
        val page = listOf(message("m1", "eta-1", "你好"))

        assertEquals(1, outbox.reconcileWith(page))
        assertEquals("重放同一页不该再勾一次", 0, outbox.reconcileWith(page))
    }

    @Test
    fun expiredEntriesAreDroppedInsteadOfHauntingTheScreen() {
        val outbox = HapiOutbox(ttlMs = 60_000L)
        outbox.record("old", "很久以前", 1_000L)
        outbox.record("fresh", "刚发的", 100_000L)

        // 消息可能永远不回来（agent 崩了、对端不填 local_id），过期就得收掉。
        assertEquals(listOf("fresh"), outbox.pending(120_000L).map { it.localId })
        assertEquals(1, outbox.size)
    }

    @Test
    fun capacityEvictsTheOldestSoGhostBubblesCannotPileUp() {
        val outbox = HapiOutbox(capacity = 3)
        listOf("a", "b", "c", "d").forEachIndexed { index, id ->
            outbox.record(id, id, 1_000L + index)
        }

        assertEquals(listOf("b", "c", "d"), outbox.pending(2_000L).map { it.localId })
    }

    @Test
    fun onlyOurOwnConsumedIdsRequestABackfill() {
        val outbox = HapiOutbox()
        outbox.record("eta-1", "你好", 1_000L)

        assertFalse("别人的排队消息被取走与我们无关", outbox.markConsumed(listOf("web-7")))
        assertTrue("我们的消息被取走：可能那帧正好落在断线空窗里，要补拉", outbox.markConsumed(listOf("eta-1")))
        assertTrue(outbox.isConsumed("eta-1"))
        // 被取走 ≠ 已经看到：账上留着，等真消息落位或过期。
        assertEquals(1, outbox.size)
    }

    @Test
    fun reconcileClearsTheConsumedMarkToo() {
        val outbox = HapiOutbox()
        outbox.record("eta-1", "你好", 1_000L)
        outbox.markConsumed(listOf("eta-1"))
        outbox.reconcile("eta-1")

        assertFalse(outbox.isConsumed("eta-1"))
        assertEquals(0, outbox.size)
    }

    // ─── 合成（快照里的乐观行） ────────────────────────────────────────────────

    @Test
    fun pendingTurnsLandAfterTheCommittedOnes() {
        val outbox = HapiOutbox()
        outbox.record("eta-1", "刚发的", 5_000L)
        val landed = listOf(message("m1", null, "之前的", at = 1_000L))

        val turns = HapiDecode.transcript(landed, outbox.pending(5_100L))

        assertEquals(listOf("之前的", "刚发的"), turns.map { it.text })
        assertEquals(HapiDecode.ROLE_USER, turns.last().role)
        assertEquals(5_000L, turns.last().ts)
    }

    @Test
    fun anAttachmentOnlyMessageStillShowsItsAttachmentWithoutAnEmptyTextBubble() {
        // 只发一张图时 text 是空串：留成 "" 会让界面画一个空气泡，抹成 null 才对。
        val outbox = HapiOutbox()
        val image = io.github.mangi.eta.agent.remote.RemoteAttachment(
            id = "/tmp/hapi-blobs/s1-x/1-abc-a.png",
            name = "a.png",
            kind = "image",
            mimeType = "image/png",
            size = 1024L,
            url = "/tmp/hapi-blobs/s1-x/1-abc-a.png",
        )
        outbox.record("eta-1", "", 5_000L, listOf(image))

        val turn = HapiDecode.transcript(emptyList(), outbox.pending(5_100L)).single()

        assertEquals(null, turn.text)
        assertEquals(listOf("a.png"), turn.attachments.map { it.name })
    }

    @Test
    fun reconcilingSwapsTheOptimisticTurnForTheRealOneWithoutDuplicatingIt() {
        val outbox = HapiOutbox()
        outbox.record("eta-1", "你好", 5_000L)
        val store = HapiMessageStore()

        // 此刻只有乐观行。
        assertEquals(listOf("你好"), HapiDecode.transcript(store.ordered(), outbox.pending(5_100L)).map { it.text })

        // 真消息到达：同一轮里先入表、再对账、再合成 —— 只能剩一条。
        store.upsert(message("m1", "eta-1", "你好", at = 5_050L))
        outbox.reconcileWith(store.ordered())
        val turns = HapiDecode.transcript(store.ordered(), outbox.pending(5_100L))

        assertEquals("对账前后都必须只有一条用户消息", 1, turns.count { it.role == HapiDecode.ROLE_USER })
        assertEquals(listOf("你好"), turns.map { it.text })
    }

    @Test
    fun aMissedFrameLeavesTheOptimisticRowUntilTheBackfillFindsIt() {
        val outbox = HapiOutbox(ttlMs = 10 * 60_000L)
        outbox.record("eta-1", "你好", 5_000L)

        // 实时帧丢了：账没勾、表里也没有。断线补拉把同一 localId 的那条带回来。
        val backfilled = listOf(message("m1", "eta-1", "你好", at = 5_050L))
        outbox.reconcileWith(backfilled)

        assertEquals(0, outbox.size)
        assertEquals(
            1,
            HapiDecode.transcript(backfilled, outbox.pending(5_100L)).count { it.role == HapiDecode.ROLE_USER },
        )
    }

    @Test
    fun discardingAFailedSendLeavesNoGhostBubble() {
        val outbox = HapiOutbox()
        outbox.record("eta-1", "发不出去", 5_000L)
        outbox.reconcile("eta-1")

        assertTrue(HapiDecode.transcript(emptyList(), outbox.pending(5_100L)).isEmpty())
    }
}
