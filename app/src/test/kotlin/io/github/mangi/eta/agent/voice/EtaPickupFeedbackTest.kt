package io.github.mangi.eta.agent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaPickupFeedbackTest {

    @Test
    fun `多码结果逐行列出`() {
        assertEquals(
            "- D2-2-2295 · 快递 · 近邻宝\n- A-1-1234 · 快递",
            formatPickupFeedbackResults(
                listOf("D2-2-2295 · 快递 · 近邻宝", "A-1-1234 · 快递"),
                noneLabel = "未识别到取码",
            ),
        )
    }

    @Test
    fun `没有识别结果时用占位`() {
        assertEquals(
            "未识别到取码",
            formatPickupFeedbackResults(emptyList(), noneLabel = "未识别到取码"),
        )
    }

    @Test
    fun `原文为空时给出截图占位`() {
        assertEquals(
            "未保留（请查看附带的截图）",
            pickupFeedbackRawText(null, noneLabel = "未保留（请查看附带的截图）"),
        )
        assertEquals(
            "未保留（请查看附带的截图）",
            pickupFeedbackRawText("   ", noneLabel = "未保留（请查看附带的截图）"),
        )
    }

    @Test
    fun `超长原文截断并加省略号`() {
        val raw = "取".repeat(PICKUP_FEEDBACK_MAX_RAW_TEXT + 20)
        val text = pickupFeedbackRawText(raw, noneLabel = "无")
        assertEquals(PICKUP_FEEDBACK_MAX_RAW_TEXT + 1, text.length)
        assertTrue(text.endsWith("…"))
    }
}