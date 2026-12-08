package io.github.mangi.eta.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AgentRepeatedToolFailureGuardTest {
    private fun failure(code: String = "INVALID_ARGUMENT") =
        AgentModelClient.ToolResult("{\"ok\":false,\"code\":\"$code\"}")

    private fun success() = AgentModelClient.ToolResult("{\"ok\":true}")

    @Test fun sameToolArgumentsAndCodeAreFusedAfterThreeFailures() {
        val guard = AgentRepeatedToolFailureGuard()
        repeat(3) { guard.observe("delete_calendar_event", "{\"event_id\":2027}", failure()) }
        val rejection = guard.rejectIfRepeated("delete_calendar_event", "{ \"event_id\": 2027 }")
        assertEquals(AgentRepeatedToolFailureGuard.REPEATED_FAILURE_CODE, rejection?.code)
        assertNotNull(guard.stopMessage)
    }

    @Test fun differentArgumentsDoNotShareTheFailureCount() {
        val guard = AgentRepeatedToolFailureGuard()
        repeat(3) { guard.observe("delete_calendar_event", "{\"event_id\":2027}", failure()) }
        assertNull(guard.rejectIfRepeated("delete_calendar_event", "{\"event_id\":2028}"))
    }

    @Test fun differentFailureCodesDoNotAccumulateTogether() {
        val guard = AgentRepeatedToolFailureGuard()
        repeat(3) { guard.observe("read_file", "{\"path\":\"/tmp/a\"}", failure("NOT_FOUND")) }
        // 最近一次失败码换了，熔断只看同一错误码的分桶。
        guard.observe("read_file", "{\"path\":\"/tmp/a\"}", failure("TIMEOUT"))
        assertNull(guard.rejectIfRepeated("read_file", "{\"path\":\"/tmp/a\"}"))
    }

    @Test fun successResetsTheSameSignature() {
        val guard = AgentRepeatedToolFailureGuard()
        repeat(3) { guard.observe("read_file", "{\"path\":\"/tmp/a\"}", failure()) }
        guard.observe("read_file", "{\"path\":\"/tmp/a\"}", success())
        assertNull(guard.rejectIfRepeated("read_file", "{\"path\":\"/tmp/a\"}"))
    }

    @Test fun plainTextOrSuccessfulResultsDoNotCount() {
        val guard = AgentRepeatedToolFailureGuard()
        repeat(3) { guard.observe("read_file", "{\"path\":\"/tmp/a\"}", AgentModelClient.ToolResult("plain text")) }
        assertNull(guard.rejectIfRepeated("read_file", "{\"path\":\"/tmp/a\"}"))
    }
}
