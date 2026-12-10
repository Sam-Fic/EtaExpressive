package io.github.mangi.eta.agent.pickup

import io.github.mangi.eta.agent.pickup.rules.PickupRuleValidation
import io.github.mangi.eta.agent.pickup.rules.SimpleBrandRule
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleCategory
import io.github.mangi.eta.agent.pickup.rules.SimpleRulePack
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleSource
import io.github.mangi.eta.agent.pickup.rules.SimpleTemplateRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PickupRuleValidationTest {

    @Test
    fun `category 严格解析中英文且未知值报错`() {
        assertEquals(SimpleRuleCategory.FOOD, PickupRuleValidation.categoryStrict("FOOD"))
        assertEquals(SimpleRuleCategory.DRINK, PickupRuleValidation.categoryStrict("饮品"))
        assertEquals(SimpleRuleCategory.EXPRESS, PickupRuleValidation.categoryStrict("快递"))
        val error = runCatching { PickupRuleValidation.categoryStrict("parcel") }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message.orEmpty().contains("FOOD"))
    }

    @Test
    fun `source 未知值不会被静默丢弃`() {
        assertEquals(
            setOf(SimpleRuleSource.TEXT, SimpleRuleSource.SMS),
            PickupRuleValidation.sourcesStrict(listOf("TEXT", "短信")),
        )
        val error = runCatching { PickupRuleValidation.sourcesStrict(listOf("PUSH")) }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message.orEmpty().contains("PUSH"))
    }

    @Test
    fun `模板必须恰好包含一个 code 占位符`() {
        assertNull(PickupRuleValidation.templateError("取件码{{code:alnum:4-40}}"))
        assertTrue(PickupRuleValidation.templateError("取件码")!!.contains("{{code}}"))
        assertTrue(PickupRuleValidation.templateError("{{code}}{{code}}")!!.contains("只能"))
        assertTrue(
            PickupRuleValidation.templateError("取件码{{code:number}}")!!.contains("digits"),
        )
    }

    @Test
    fun `关键词归一化去空去重`() {
        assertEquals(
            listOf("取件", "快递"),
            PickupRuleValidation.normalizeList(listOf(" 取件 ", "", "快递", "取件")),
        )
    }

    @Test
    fun `按 id 精确查找定位词`() {
        val pack = io.github.mangi.eta.agent.pickup.rules.PickupWordRulePack.empty()
        val hit = PickupRuleValidation.findWord(pack, pack.expressKeywords.first().id)
        assertNotNull(hit)
        assertEquals(io.github.mangi.eta.agent.pickup.rules.WordType.EXPRESS, hit!!.first)
    }

    @Test
    fun `模板 id 唯一校验`() {
        val brand = SimpleBrandRule(
            id = "agent-brand",
            category = SimpleRuleCategory.EXPRESS,
            name = "快递",
            templates = listOf(SimpleTemplateRule(id = "t1", template = "取件码{{code}}")),
        )
        assertNotNull(
            runCatching {
                PickupRuleValidation.requireUniqueTemplateId(brand, "t1")
            }.exceptionOrNull(),
        )
        assertNull(
            runCatching {
                PickupRuleValidation.requireUniqueTemplateId(brand, "t2")
            }.exceptionOrNull(),
        )
    }

    @Test
    fun `品牌查找失败给出明确消息`() {
        val pack = SimpleRulePack.empty()
        val error = runCatching { PickupRuleValidation.brandIndex(pack, "missing") }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message.orEmpty().contains("missing"))
    }
}