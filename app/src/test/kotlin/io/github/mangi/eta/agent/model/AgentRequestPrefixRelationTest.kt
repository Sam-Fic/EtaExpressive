package io.github.mangi.eta.agent.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRequestPrefixRelationTest {

    @Test fun appendOnlyKeepsThePrefixCacheable() {
        val previous = listOf("system", "user", "assistant", "tool")
        val current = previous + listOf("assistant", "tool")
        assertTrue(AgentRequestPrefixRelation.isPrefix(previous, current))
    }

    @Test fun identicalSequenceIsAPrefix() {
        val messages = listOf("system", "user")
        assertTrue(AgentRequestPrefixRelation.isPrefix(messages, messages))
    }

    @Test fun rewritingAMiddleMessageBreaksThePrefix() {
        val previous = listOf("system", "user", "tool-result")
        // 敏感结果被占位替换、上下文压缩都会落在中段。
        val current = listOf("system", "user", "placeholder", "assistant")
        assertFalse(AgentRequestPrefixRelation.isPrefix(previous, current))
    }

    @Test fun shorterCurrentSequenceBreaksThePrefix() {
        val previous = listOf("system", "user", "tool")
        val current = listOf("system", "user")
        assertFalse(AgentRequestPrefixRelation.isPrefix(previous, current))
    }

    @Test fun emptyPreviousIsAlwaysAPrefix() {
        assertTrue(AgentRequestPrefixRelation.isPrefix(emptyList(), listOf("system")))
    }
}
