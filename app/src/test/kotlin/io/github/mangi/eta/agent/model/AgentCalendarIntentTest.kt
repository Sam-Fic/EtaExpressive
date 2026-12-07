package io.github.mangi.eta.agent.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日程预设的跨源排除：日历意图仍然命中，但只要请求明确指向课表 MCP、文件或网页等
 * 外部数据源，就不能启用只含日程读写工具的快速路径，否则模型看不到其它工具组。
 */
class AgentCalendarIntentTest {
    @Test
    fun courseTablePromptStillNeedsExternalTools() {
        val prompt = "根据我的课程表，添加日程"
        assertTrue(AgentCalendarIntent.matches(prompt))
        assertTrue(AgentCalendarIntent.writeIntent(prompt))
        assertTrue(AgentCalendarIntent.requiresExternalTools(prompt))
    }

    @Test
    fun pureCalendarPromptStaysInsideTheCalendarGroup() {
        val prompt = "把明天下午三点的会议加进日程"
        assertTrue(AgentCalendarIntent.matches(prompt))
        assertTrue(AgentCalendarIntent.writeIntent(prompt))
        assertFalse(AgentCalendarIntent.requiresExternalTools(prompt))
    }

    @Test
    fun fileWebAndMcpSourcesAllSkipThePreset() {
        listOf(
            "把附件里的安排加到日程",
            "从网页上的活动列表添加日程",
            "用 MCP 里的课表添加日程",
            "把 Excel 表格里的会议加到日程",
        ).forEach { prompt ->
            assertTrue(prompt, AgentCalendarIntent.matches(prompt))
            assertTrue(prompt, AgentCalendarIntent.requiresExternalTools(prompt))
        }
    }
}
