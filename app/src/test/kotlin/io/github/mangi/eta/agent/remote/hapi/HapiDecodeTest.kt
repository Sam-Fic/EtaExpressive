package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemotePart
import io.github.mangi.eta.agent.remote.RemoteTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解码树对**真实抓包**的行为断言（fixture 来自 hub 0.37.3，已脱敏）。
 *
 * 断言的重点不是「能解析」，而是三条最容易写错、写错之后界面上还看不出来的规则：
 *
 * 1. 排序必须按 `(invokedAt, seq)` —— fixture 里 `seq` 是 1,3,2,5,…，数组顺序也不是时序，
 *    照数组顺序渲染会把用户那句话排到两条通知前面。
 * 2. `token_count` 不产生气泡 —— 它是账单条目，当成消息渲染会每回合多出几个空气泡。
 * 3. `tool-call-result` 不单独成行 —— 它要折叠进同名 `callId` 的工具卡片。
 */
class HapiDecodeTest {

    private fun messages(): List<HapiMessage> {
        val url = checkNotNull(javaClass.classLoader!!.getResource("hapi/messages.json")) {
            "缺少 fixture: hapi/messages.json"
        }
        val page = hapiJson.decodeFromString(HapiMessagePage.serializer(), url.readText())
        return HapiDecode.ordered(page.messages)
    }

    private fun turns(): List<RemoteTurn> = HapiDecode.turns(messages())

    @Test
    fun pageDecodesNineteenMessages() {
        assertEquals(19, messages().size)
    }

    @Test
    fun orderFollowsInvokedAtNotArrayOrder() {
        val ordered = messages()
        val seqs = ordered.map { it.seq }
        // 时间戳顺序把 seq 3 排到了 seq 2 前面：这两条的 invokedAt 差 5 毫秒，
        // 而 seq 是「入表顺序」。照 seq 排会得到 1,2,3…
        assertEquals(listOf(1L, 3L, 2L, 5L), seqs.take(4))
    }

    @Test
    fun turnsSplitAtUserMessageAndEvents() {
        val roles = turns().map { it.role }
        // 两条 event（会话启动通知）→ 用户输入 → 一整段 agent 回合
        assertEquals(
            listOf(HapiDecode.ROLE_SYSTEM, HapiDecode.ROLE_SYSTEM, HapiDecode.ROLE_USER, HapiDecode.ROLE_ASSISTANT),
            roles,
        )
    }

    @Test
    fun eventFamilyBecomesSystemNote() {
        val note = turns().first()
        assertEquals(HapiDecode.ROLE_SYSTEM, note.role)
        assertTrue("event 的 message 字段应被取出来：${note.text}", note.text.orEmpty().startsWith("[Pi info]"))
    }

    @Test
    fun userTextIsVerbatim() {
        val user = turns().first { it.role == HapiDecode.ROLE_USER }
        assertEquals("运行 ls，然后用一句话说明这是什么项目", user.text)
    }

    @Test
    fun agentTurnFoldsTokenCountsAndToolResults() {
        val parts = turns().last().parts
        // 16 条 agent 消息里：4 条 reasoning + 4 条 tool-call 成名，
        // 4 条 tool-call-result 折叠、4 条 token_count 过滤。
        assertEquals(8, parts.size)
        assertEquals(4, parts.count { it is RemotePart.Thinking })
        assertEquals(4, parts.count { it is RemotePart.Tool })
        assertTrue(
            "token_count 与 tool-call-result 都不该单独成段",
            parts.none { it is RemotePart.Text },
        )
    }

    @Test
    fun toolResultIsFoldedIntoItsCall() {
        val tools = turns().last().parts.filterIsInstance<RemotePart.Tool>()

        val titleTool = tools.first()
        assertEquals("hapi_change_title", titleTool.toolName)
        assertEquals("call_5238edccba764d938b3da70d", titleTool.toolCallId)
        assertTrue("有结果的工具必须标完成", titleTool.done)
        assertTrue(
            "结果应回填到同一个工具卡片：${titleTool.resultJson}",
            titleTool.resultJson.orEmpty().startsWith("Title update requested"),
        )
        assertFalse(titleTool.isError)
        // 参数原样保留成 JSON 文本，界面层再美化。
        assertTrue(titleTool.argsJson.orEmpty().contains("识别 Claw 项目"))

        val blockedTool = tools[1]
        assertEquals("bash", blockedTool.toolName)
        assertTrue("被 hook 拦下来的工具要显示成失败", blockedTool.isError)
        assertTrue(blockedTool.resultJson.orEmpty().startsWith("Run the command with ctx_execute"))
    }

    @Test
    fun contextUsageComesFromLastTokenCount() {
        val usage = HapiDecode.contextUsage(messages())
        assertNotNull("token_count 是唯一的上下文信号，不能丢", usage)
        assertEquals(14_611, usage!!.tokens)
        assertEquals(1_048_576, usage.contextWindow)
        assertNotNull(usage.percent)
    }

    @Test
    fun finishedFixtureHasNoUnfinishedTool() {
        assertFalse(HapiDecode.hasUnfinishedTool(messages()))
    }

    @Test
    fun toolCallWithoutResultCountsAsRunning() {
        val call = hapiJson.decodeFromString(
            HapiMessage.serializer(),
            """{"id":"m1","seq":1,"invokedAt":1000,"content":{"role":"agent","content":{
               "type":"codex","data":{"type":"tool-call","name":"bash","callId":"c1","input":{}}}}}""",
        )
        val ordered = HapiDecode.ordered(listOf(call))
        assertTrue(HapiDecode.hasUnfinishedTool(ordered))
        assertEquals(
            "没有结果时不能画成已完成",
            false,
            (HapiDecode.turns(ordered).single().parts.single() as RemotePart.Tool).done,
        )
    }

    @Test
    fun unknownContentTypeIsStringifiedNotThrown() {
        val message = hapiJson.decodeFromString(
            HapiMessage.serializer(),
            """{"id":"m2","seq":1,"createdAt":1000,"content":{"role":"agent","content":{
               "type":"brand_new_family","payload":{"answer":42}}}}""",
        )
        val turn = HapiDecode.turns(HapiDecode.ordered(listOf(message))).single()
        // 未知内容族不能静默吞掉：那一条可能就是 agent 的正式回答。
        assertEquals(HapiDecode.ROLE_SYSTEM, turn.role)
        assertTrue(turn.text.orEmpty().contains("brand_new_family"))
        assertTrue(turn.text.orEmpty().contains("42"))
    }

    @Test
    fun unknownCodexSubtypeBecomesText() {
        val message = hapiJson.decodeFromString(
            HapiMessage.serializer(),
            """{"id":"m3","seq":1,"createdAt":1000,"content":{"role":"agent","content":{
               "type":"codex","data":{"type":"some_future_kind","detail":"x"}}}}""",
        )
        val part = HapiDecode.turns(HapiDecode.ordered(listOf(message))).single().parts.single()
        assertTrue(part is RemotePart.Text)
        assertTrue((part as RemotePart.Text).text.contains("some_future_kind"))
    }

    @Test
    fun messageWithoutIdIsIgnoredByStore() {
        val store = HapiMessageStore()
        store.upsert(HapiMessage(id = "", seq = 1))
        assertEquals(0, store.size)
    }

    @Test
    fun emptySessionDecodesToNothing() {
        assertTrue(HapiDecode.turns(emptyList()).isEmpty())
        assertNull(HapiDecode.contextUsage(emptyList()))
        assertFalse(HapiDecode.hasUnfinishedTool(emptyList()))
    }
}
