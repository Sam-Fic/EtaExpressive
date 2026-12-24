package io.github.mangi.eta.agent.tool

import org.junit.Assert.assertEquals
import org.junit.Test

/** [CalendarEventLinks] 的日程引用（ID + 标题）提取与持久化编解码测试（纯 JVM，不触碰 Android Intent）。 */
class CalendarEventLinksTest {

    @Test
    fun `单条创建提取顶层 event_id 与标题并清洗换行和空白`() {
        assertEquals(
            listOf(CalendarEventRef(123L, "开题 答辩")),
            CalendarEventLinks.extractEvents(
                "create_calendar_event",
                """{"ok":true,"tool":"create_calendar_event","event_id":123,"title":"  开题  答辩\n "}""",
            ),
        )
        assertEquals(
            listOf(CalendarEventRef(45L, "")),
            CalendarEventLinks.extractEvents("create_calendar_event", """{"ok":true,"event_id":"45"}"""),
        )
    }

    @Test
    fun `批量创建从 created 数组按序提取标题并去重过滤非正数`() {
        val json = """
            {
              "ok": true,
              "created": [
                {"index":0,"event_id":11,"title":"查重第一次","start_local":"4/1"},
                {"index":1,"event_id":12,"title":"查重第二次"},
                {"index":2,"event_id":0,"title":"无效ID"}
              ],
              "event_ids": [11, 12, 13, 11]
            }
        """.trimIndent()
        assertEquals(
            listOf(
                CalendarEventRef(11L, "查重第一次"),
                CalendarEventRef(12L, "查重第二次"),
                CalendarEventRef(13L, ""),
            ),
            CalendarEventLinks.extractEvents("create_calendar_events", json),
        )
    }

    @Test
    fun `批量部分失败时仍返回已创建日程及其标题`() {
        val json = """
            {
              "ok": false,
              "created": [{"index":0,"event_id":21,"title":"已写入的一条"}],
              "event_ids": [21],
              "failed": {"index":1,"title":"未写入"}
            }
        """.trimIndent()
        assertEquals(
            listOf(CalendarEventRef(21L, "已写入的一条")),
            CalendarEventLinks.extractEvents("create_calendar_events", json),
        )
    }

    @Test
    fun `超长标题截断到60字且只保留空白压缩后的文本`() {
        val longTitle = "题" + "答".repeat(80)
        val refs = CalendarEventLinks.extractEvents(
            "update_calendar_event",
            """{"ok":true,"event_id":77,"title":"$longTitle"}""",
        )
        assertEquals(77L, refs.single().id)
        assertEquals(60, refs.single().title.length)
    }

    @Test
    fun `非日历写入工具或非法 JSON 返回空列表`() {
        assertEquals(
            emptyList<CalendarEventRef>(),
            CalendarEventLinks.extractEvents("delete_calendar_event", """{"ok":true,"event_id":9,"title":"x"}"""),
        )
        assertEquals(emptyList<CalendarEventRef>(), CalendarEventLinks.extractEvents("create_calendar_event", null))
        assertEquals(
            emptyList<CalendarEventRef>(),
            CalendarEventLinks.extractEvents("create_calendar_event", "结构化字段：不是JSON"),
        )
    }

    @Test
    fun `encode decode 往返保留标题并兼容早期纯 ID 数组格式`() {
        val events = listOf(CalendarEventRef(12L, "开题答辩"), CalendarEventRef(15L, ""))
        val encoded = CalendarEventLinks.encodeEvents(events)
        assertEquals(events, CalendarEventLinks.decodeEvents(encoded))
        assertEquals("[{\"id\":12,\"title\":\"开题答辩\"},{\"id\":15}]", encoded)
        assertEquals("[]", CalendarEventLinks.encodeEvents(emptyList()))

        // 兼容上一版的纯数字/数字字符串数组格式，解码后标题为空走 UI 兜底文案
        assertEquals(
            listOf(CalendarEventRef(12L), CalendarEventRef(15L)),
            CalendarEventLinks.decodeEvents("""[12,"15"]"""),
        )
        assertEquals(emptyList<CalendarEventRef>(), CalendarEventLinks.decodeEvents(null))
        assertEquals(emptyList<CalendarEventRef>(), CalendarEventLinks.decodeEvents("not-json"))
    }
}
