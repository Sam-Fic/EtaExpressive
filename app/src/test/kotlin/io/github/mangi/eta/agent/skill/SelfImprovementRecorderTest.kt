package io.github.mangi.eta.agent.skill

import io.github.mangi.eta.agent.model.AgentModelClient
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 自进化记录器的行为契约：只记失败现象、不记参数、不重复、不影响工具结果。
 */
class SelfImprovementRecorderTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun runView(): File {
        val view = temporaryFolder.newFolder()
        val skills = File(view, "skills").apply { mkdirs() }
        File(view, "skill-data/${SelfImprovementRecorder.SKILL_ID}").mkdirs()
        return skills
    }

    private fun recorder(runSkillsRoot: File): SelfImprovementRecorder =
        requireNotNull(SelfImprovementRecorder.forRun(runSkillsRoot, setOf(SelfImprovementRecorder.SKILL_ID)))

    private fun logFile(runSkillsRoot: File): File =
        File(runSkillsRoot.parentFile, "skill-data/${SelfImprovementRecorder.SKILL_ID}/ERRORS.md")

    private fun entryCount(runSkillsRoot: File): Int =
        logFile(runSkillsRoot).readLines().count { it.startsWith("## ") }

    private fun call(name: String = "terminal", argumentsJson: String = "{\"command\":\"secret-value\"}") =
        AgentModelClient.ToolCall(id = "call-1", name = name, argumentsJson = argumentsJson)

    private fun executor(result: AgentModelClient.ToolResult) = AgentModelClient.ToolExecutor { result }

    private fun failure(code: String, message: String) =
        AgentModelClient.ToolResult("{\"ok\":false,\"code\":\"$code\",\"message\":\"$message\"}")

    @Test
    fun recorderOnlyExistsWhenTheSkillIsEnabledAndItsDataDirectoryIsPresent() {
        val view = temporaryFolder.newFolder()
        val skills = File(view, "skills").apply { mkdirs() }

        assertNull(SelfImprovementRecorder.forRun(skills, setOf("skill-creator")))
        assertNull(SelfImprovementRecorder.forRun(null, setOf(SelfImprovementRecorder.SKILL_ID)))
        // 技能开着但 run 视图里没有 skill-data 目录：按「不记录」处理，而不是硬写一个野目录。
        assertNull(SelfImprovementRecorder.forRun(skills, setOf(SelfImprovementRecorder.SKILL_ID)))
    }

    @Test
    fun failureReceiptIsLoggedWithoutArgumentsAndKeepsOkAndCode() {
        val skills = runView()
        val recorder = recorder(skills)

        val decorated = recorder.decorate(executor(failure("TOOL_ERROR", "boom"))).execute(call())

        val text = logFile(skills).readText()
        assertTrue(text.contains("terminal（TOOL_ERROR）"))
        assertTrue(text.contains("- 症状：boom"))
        assertTrue(text.contains("- 纠正：待补充"))
        assertFalse("工具参数不能落盘", text.contains("secret-value"))
        val receipt = JSONObject(decorated.content)
        assertFalse(receipt.optBoolean("ok", true))
        assertEquals("TOOL_ERROR", receipt.optString("code"))
        assertTrue(receipt.has("self_improvement"))
    }

    @Test
    fun successfulAndNonJsonReceiptsArePassedThroughUntouched() {
        val skills = runView()
        val recorder = recorder(skills)
        val ok = AgentModelClient.ToolResult("{\"ok\":true,\"stdout\":\"fine\"}")
        val plain = AgentModelClient.ToolResult("纯文本回执")

        assertEquals(ok.content, recorder.decorate(executor(ok)).execute(call()).content)
        assertEquals(plain.content, recorder.decorate(executor(plain)).execute(call()).content)
        assertFalse(logFile(skills).exists())
    }

    @Test
    fun sensitiveReceiptsAndSelfReferentialToolsAreNotLogged() {
        val skills = runView()
        val recorder = recorder(skills)

        recorder.decorate(executor(failure("X", "m").copy(sensitive = true))).execute(call())
        recorder.decorate(executor(failure("X", "m"))).execute(call(name = "skills_read"))
        recorder.decorate(executor(failure("X", "m"))).execute(call(name = "memory_write"))

        assertFalse(logFile(skills).exists())
    }

    @Test
    fun identicalFailureIsLoggedOncePerRunAndNotRepeatedAcrossRuns() {
        val skills = runView()
        val failing = executor(failure("NOT_FOUND", "missing"))
        val first = recorder(skills)

        first.decorate(failing).execute(call())
        first.decorate(failing).execute(call())
        assertEquals(1, entryCount(skills))

        // 新 run（新记录器）遇到同一条现象：日志里已有，不重复追加。
        recorder(skills).decorate(failing).execute(call())
        assertEquals(1, entryCount(skills))
    }

    @Test
    fun hintIsAttachedOnlyToNewRecordsAndCappedPerRun() {
        val skills = runView()
        val recorder = recorder(skills)

        val decorated = (1..5).map { index ->
            recorder.decorate(executor(failure("E$index", "m$index"))).execute(call())
        }
        val repeated = recorder.decorate(executor(failure("E1", "m1"))).execute(call())

        assertEquals(3, decorated.count { it.content.contains("self_improvement") })
        assertEquals(5, entryCount(skills))
        assertFalse(repeated.content.contains("self_improvement"))
    }

    @Test
    fun credentialsInErrorMessagesAreRedacted() {
        val skills = runView()
        val recorder = recorder(skills)

        recorder.decorate(executor(failure("AUTH", "token=abcdefghijklmnop failed")))
            .execute(call())
        recorder.decorate(executor(failure("AUTH", "failed with AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")))
            .execute(call())

        val text = logFile(skills).readText()
        assertTrue(text.contains("token=***"))
        assertFalse(text.contains("abcdefghijklmnop"))
        assertFalse(text.contains("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))
    }

    @Test
    fun excerptKeepsTheNewestEntriesWithinBudget() {
        val skills = runView()
        val recorder = recorder(skills)
        (1..6).forEach { index ->
            recorder.decorate(executor(failure("C$index", "message-$index"))).execute(call())
        }

        // 单条记录约 100 字符：预算 150 只够放最新一条，多一条就超预算被截断。
        val bounded = recorder.learningsExcerpt(maxChars = 150)
        assertTrue(bounded.contains("message-6"))
        assertFalse(bounded.contains("message-5"))
        assertTrue(bounded.length <= 150)

        val full = recorder.learningsExcerpt()
        assertTrue(full.contains("message-1"))
        assertTrue(full.contains("message-6"))
    }

    @Test
    fun oversizedLogIsTrimmedKeepingTheNewestEntry() {
        val skills = runView()
        val file = logFile(skills)
        file.parentFile?.mkdirs()
        file.writeText(
            buildString {
                repeat(4_000) { index ->
                    append("## 2026-01-01 00:00 terminal（OLD）\n")
                    append("- 触发：terminal（运行时自动记录，未保存参数）\n")
                    append("- 症状：old failure $index\n")
                    append("- 纠正：待补充\n- 类型：error\n\n")
                }
            }
        )
        assertTrue(file.length() > 256L * 1024L)

        recorder(skills).decorate(executor(failure("NEW", "fresh"))).execute(call())

        assertTrue(file.length() <= 256L * 1024L)
        assertTrue(file.readText().contains("fresh"))
    }
}
