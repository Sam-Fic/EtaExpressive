package io.github.mangi.eta.agent.remote.hapi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审批投影与回复体。
 *
 * 这一层的错都不会报错，只会「点了没反应」——所以每条规则都用纯对象钉死：
 * 选哪一条、给哪些按钮、提交什么体。线上形状取自 hub 自己的 zod schema
 * （`{tool, toolCallId?, arguments, createdAt?}`，`requests` 是 `requestId → 请求`）。
 */
class HapiApprovalTest {

    private fun request(
        tool: String,
        args: String = "{}",
        at: Long? = 1_000L,
    ): HapiPermissionRequest = HapiPermissionRequest(
        tool = tool,
        toolCallId = "call_ignored",
        arguments = hapiJson.parseToJsonElement(args),
        createdAt = at,
    )

    // ─── 选哪一条 ─────────────────────────────────────────────────────────────

    @Test
    fun promptPicksOldestRequest() {
        // 后端允许并行工具各弹一条；界面只有一张卡，取最早的那条。
        val requests = linkedMapOf(
            "req-new" to request("Bash", """{"command":"ls"}""", at = 2_000L),
            "req-old" to request("Bash", """{"command":"pwd"}""", at = 1_000L),
        )
        assertEquals("req-old", HapiApproval.prompt("claude", requests)?.id)
    }

    @Test
    fun missingCreatedAtSortsLast() {
        // 没有时间戳的多是老版本 agent：顶到最前面会让真正新来的确认排在后面。
        val requests = linkedMapOf(
            "req-null" to request("Bash", """{"command":"rm -rf /"}""", at = null),
            "req-timed" to request("Bash", """{"command":"ls"}""", at = 5_000L),
        )
        assertEquals("req-timed", HapiApproval.prompt("claude", requests)?.id)
    }

    @Test
    fun sameTimestampBreaksTieById() {
        val requests = linkedMapOf(
            "b" to request("Bash", at = 1_000L),
            "a" to request("Bash", at = 1_000L),
        )
        assertEquals("a", HapiApproval.prompt("claude", requests)?.id)
    }

    @Test
    fun promptIdIsRequestIdNotToolCallId() {
        // 提交时 hub 拿 requestId 查表；用 toolCallId 一定 404。
        val requests = mapOf("req-1" to request("Bash"))
        assertEquals("req-1", HapiApproval.prompt("claude", requests)?.id)
    }

    @Test
    fun emptyRequestsProducesNoCard() {
        assertNull(HapiApproval.prompt("claude", emptyMap()))
    }

    // ─── 文案 ────────────────────────────────────────────────────────────────

    @Test
    fun questionCarriesToolAndItsMostMeaningfulField() {
        val prompt = HapiApproval.prompt("claude", mapOf("r" to request("Bash", """{"command":"ls -la"}""")))
        val text = prompt?.question.orEmpty()
        assertTrue(text, text.contains("Bash"))
        assertTrue(text, text.contains("ls -la"))
    }

    @Test
    fun editRequestsShowPath() {
        val prompt = HapiApproval.prompt(
            "claude",
            mapOf("r" to request("Edit", """{"file_path":"app/Main.kt","old_string":"a","new_string":"b"}""")),
        )
        assertTrue(prompt?.question.orEmpty().contains("app/Main.kt"))
    }

    @Test
    fun longArgumentsAreTruncated() {
        val long = "x".repeat(2_000)
        val prompt = HapiApproval.prompt("claude", mapOf("r" to request("Bash", """{"command":"$long"}""")))
        val text = prompt?.question.orEmpty()
        assertTrue("长度 ${text.length}", text.length < 300)
        assertTrue(text.endsWith("…"))
    }

    @Test
    fun unknownArgumentShapeStillSaysSomething() {
        // 没有命令、没有已知键：至少要让人看见几个标量，而不是一个只剩工具名的空卡。
        val prompt = HapiApproval.prompt("claude", mapOf("r" to request("Mystery", """{"alpha":"1","beta":"2"}""")))
        val text = prompt?.question.orEmpty()
        assertTrue(text, text.contains("alpha"))
        assertTrue(text, text.contains("beta"))
    }

    @Test
    fun planToolSaysItIsAboutPlanMode() {
        val prompt = HapiApproval.prompt("claude", mapOf("r" to request("ExitPlanMode")))
        assertTrue(prompt?.question.orEmpty().contains("计划"))
    }

    // ─── 动作集 ───────────────────────────────────────────────────────────────

    @Test
    fun claudeGetsAlwaysButton() {
        val values = HapiApproval.prompt("claude", mapOf("r" to request("Bash")))!!.actions.map { it.value }
        assertEquals(listOf(HapiApproval.ALLOW, HapiApproval.ALWAYS, HapiApproval.DENY), values)
    }

    @Test
    fun codexGetsAlwaysButton() {
        val values = HapiApproval.prompt("codex", mapOf("r" to request("Bash")))!!.actions.map { it.value }
        assertEquals(listOf(HapiApproval.ALLOW, HapiApproval.ALWAYS, HapiApproval.DENY), values)
    }

    @Test
    fun unknownFlavorDoesNotPromiseAlways() {
        // flavor 不认识时回复体只能发空体，「始终允许」实际等于「允许一次」——那就不给。
        val values = HapiApproval.prompt("pi", mapOf("r" to request("Bash")))!!.actions.map { it.value }
        assertEquals(listOf(HapiApproval.ALLOW, HapiApproval.DENY), values)
    }

    @Test
    fun planModeNeverOffersAlways() {
        // 退出计划是一次性的决定，不是一条可以记住的工具策略。
        val values = HapiApproval.prompt("claude", mapOf("r" to request("ExitPlanMode")))!!.actions.map { it.value }
        assertEquals(listOf(HapiApproval.ALLOW, HapiApproval.DENY), values)
    }

    @Test
    fun functionsPrefixIsStrippedForMatching() {
        val values = HapiApproval.prompt("pi", mapOf("r" to request("functions.ExitPlanMode")))!!.actions.map { it.value }
        assertFalse(values.contains(HapiApproval.ALWAYS))
    }

    // ─── 回复体 ───────────────────────────────────────────────────────────────

    @Test
    fun allowIsAnEmptyBody() {
        // hub 的默认语义就是「允许一次」，它自家界面的主按钮也发空体。
        val reply = HapiApproval.reply("claude", "Bash", request("Bash").arguments, HapiApproval.ALLOW)!!
        assertTrue(reply.approve)
        assertEquals("{}", reply.body.toString())
    }

    @Test
    fun denyIsAnEmptyBody() {
        val reply = HapiApproval.reply("claude", "Bash", request("Bash").arguments, HapiApproval.DENY)!!
        assertFalse(reply.approve)
        assertEquals("{}", reply.body.toString())
    }

    @Test
    fun alwaysOnClaudeIsAToolWhitelistWithTheCommand() {
        val reply = HapiApproval.reply(
            "claude",
            "Bash",
            hapiJson.parseToJsonElement("""{"command":"ls -la"}"""),
            HapiApproval.ALWAYS,
        )!!
        assertTrue(reply.approve)
        assertEquals("""{"allowTools":["Bash(ls -la)"]}""", reply.body.toString())
    }

    @Test
    fun alwaysOnClaudeForNonBashIsBareToolName() {
        val reply = HapiApproval.reply(
            "claude",
            "Edit",
            hapiJson.parseToJsonElement("""{"file_path":"a.kt"}"""),
            HapiApproval.ALWAYS,
        )!!
        assertEquals("""{"allowTools":["Edit"]}""", reply.body.toString())
    }

    @Test
    fun alwaysOnCodexIsASessionDecision() {
        val reply = HapiApproval.reply("codex", "Bash", null, HapiApproval.ALWAYS)!!
        assertTrue(reply.approve)
        assertEquals("""{"decision":"approved_for_session"}""", reply.body.toString())
    }

    @Test
    fun codexPrefixedToolUsesDecisionWhateverTheFlavorIs() {
        // hub 的 `decisionToolNamePrefix`：Codex 工具不看会话 flavor。
        val reply = HapiApproval.reply("pi", "CodexCommand", null, HapiApproval.ALWAYS)!!
        assertEquals("""{"decision":"approved_for_session"}""", reply.body.toString())
    }

    @Test
    fun alwaysIsRefusedWhenNotOffered() {
        assertNull(HapiApproval.reply("pi", "Bash", null, HapiApproval.ALWAYS))
        assertNull(HapiApproval.reply("claude", "ExitPlanMode", null, HapiApproval.ALWAYS))
    }

    @Test
    fun unknownValueIsRefused() {
        // 界面只可能回传我们给过的值；别的值说明状态过期了，宁可不发也不要猜一个动作。
        assertNull(HapiApproval.reply("claude", "Bash", null, null))
        assertNull(HapiApproval.reply("claude", "Bash", null, "maybe"))
    }

    // ─── 需要填答案的工具 ─────────────────────────────────────────────────────

    @Test
    fun askUserQuestionIsNotProjectedAsACard() {
        // `answers` 的键名没有权威来源：给个输入框只会产生一个静默失效的答案。
        assertNull(HapiApproval.prompt("claude", mapOf("r" to request("AskUserQuestion"))))
    }

    @Test
    fun askUserQuestionProducesANotice() {
        val note = HapiApproval.questionNote(mapOf("r" to request("AskUserQuestion")))
        assertNotNull(note)
        assertEquals("r", note!!.requestId)
        assertTrue(note.text.contains("AskUserQuestion"))
    }

    @Test
    fun permissionRequestsProduceNoNotice() {
        assertNull(HapiApproval.questionNote(mapOf("r" to request("Bash"))))
    }

    @Test
    fun isQuestionIgnoresNamespacePrefix() {
        assertTrue(HapiApproval.isQuestion("functions.ask_user_question"))
        assertFalse(HapiApproval.isQuestion("functions.ExitPlanMode"))
    }
}
