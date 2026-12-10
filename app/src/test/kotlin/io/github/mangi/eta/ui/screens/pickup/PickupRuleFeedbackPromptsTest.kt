package io.github.mangi.eta.ui.screens.pickup

import io.github.mangi.eta.agent.pickup.rules.PickupWordRulePack
import io.github.mangi.eta.agent.pickup.rules.SimpleBrandRule
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleCategory
import io.github.mangi.eta.agent.pickup.rules.SimpleRulePack
import io.github.mangi.eta.agent.pickup.rules.SimpleTemplateRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PickupRuleFeedbackPromptsTest {

    @Test
    fun `超长原文被截断`() {
        val raw = "取".repeat(PickupRuleFeedbackPrompts.MAX_RAW_TEXT + 20)
        val truncated = PickupRuleFeedbackPrompts.truncateRaw(raw)
        assertEquals(PickupRuleFeedbackPrompts.MAX_RAW_TEXT + 1, truncated.length)
        assertTrue(truncated.endsWith("…"))
    }

    @Test
    fun `规则摘要包含品牌、模板与来源`() {
        val pack = SimpleRulePack(
            brands = listOf(
                SimpleBrandRule(
                    id = "agent-express",
                    category = SimpleRuleCategory.EXPRESS,
                    name = "快递",
                    keywords = listOf("取件"),
                    templates = listOf(
                        SimpleTemplateRule(
                            id = "t1",
                            name = "取件码",
                            template = "取件码{{code:alnum:1-40}}",
                            sources = setOf(io.github.mangi.eta.agent.pickup.rules.SimpleRuleSource.NOTIFICATION),
                        ),
                    ),
                ),
            ),
        )
        val summary = PickupRuleFeedbackPrompts.packSummary(pack)
        assertTrue(summary.contains("agent-express"))
        assertTrue(summary.contains("取件码{{code:alnum:1-40}}"))
        assertTrue(summary.contains("NOTIFICATION"))
    }

    @Test
    fun `空规则包给出明确摘要`() {
        assertTrue(PickupRuleFeedbackPrompts.packSummary(SimpleRulePack.empty()).contains("没有文本规则"))
    }

    @Test
    fun `定位词摘要只列出启用项`() {
        val pack = PickupWordRulePack.empty().copy(
            expressKeywords = listOf(
                io.github.mangi.eta.agent.pickup.rules.PickupWordRule(word = "取件", enabled = true),
                io.github.mangi.eta.agent.pickup.rules.PickupWordRule(word = "停用词", enabled = false),
            ),
        )
        val summary = PickupRuleFeedbackPrompts.wordSummary(pack)
        assertTrue(summary.contains("取件"))
        assertTrue(!summary.contains("停用词"))
    }
}