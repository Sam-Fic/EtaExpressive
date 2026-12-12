package io.github.mangi.eta.agent.model

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolCallConvergenceTest {

    @Test fun searchToolsStaySilentUntilTheLimit() {
        val guard = AgentToolCallConvergence(perToolLimit = 3)
        repeat(3) { assertNull(guard.note("search_messages")) }
        assertNotNull(guard.note("search_messages"))
    }

    @Test fun noticeStartsAtTheNextCallAfterTheLimit() {
        val guard = AgentToolCallConvergence(perToolLimit = 2)
        guard.note("search_messages")
        guard.note("search_messages")
        val notice = requireNotNull(guard.note("search_messages"))
        // 提示要能指导换策略，而不是只说「调用太多」。
        assertTrue(notice.contains("search_budget:"))
        assertTrue(notice.contains("recent_senders"))
    }

    @Test fun nonSearchToolsAreIgnored() {
        val guard = AgentToolCallConvergence(perToolLimit = 1)
        repeat(5) { assertNull(guard.note("pickup_code")) }
    }

    @Test fun countsArePerTool() {
        val guard = AgentToolCallConvergence(perToolLimit = 2)
        guard.note("search_messages")
        guard.note("search_messages")
        // 换一个检索工具重新计数，不被上一个工具的调用次数牵连。
        assertNull(guard.note("search_contacts"))
        assertNull(guard.note("search_contacts"))
        assertNotNull(guard.note("search_contacts"))
    }
}
