package io.github.mangi.eta.agent.tool

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.mangi.eta.agent.pickup.rules.PickupRuleSnapshot
import io.github.mangi.eta.agent.pickup.rules.SimpleBrandRule
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleCategory
import io.github.mangi.eta.agent.pickup.rules.SimpleRulePack
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleRepository
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleRuntime
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentPickupRuleToolsTest {

    private lateinit var context: Context
    private lateinit var tools: AgentPickupRuleTools

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "rules").deleteRecursively()
        SimpleRuleRuntime.replace(SimpleRulePack.empty())
        tools = AgentPickupRuleTools(context)
    }

    @After
    fun tearDown() {
        SimpleRuleRuntime.replace(SimpleRulePack.empty())
        File(context.filesDir, "rules").deleteRecursively()
    }

    private fun execute(action: String, block: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject(tools.execute(JSONObject().put("action", action).apply(block)))

    private fun createBrand(): String {
        val created = execute("brand_upsert") {
            put("category", "EXPRESS")
            put("name", "近邻宝")
            put("keywords", JSONArray().put("近邻宝").put("取件"))
        }
        assertTrue(created.getBoolean("ok"))
        return created.getJSONObject("brand").getString("id")
    }

    @Test
    fun `新建品牌与模板后用引号原文试跑命中`() {
        val brandId = createBrand()
        assertTrue(brandId.startsWith("agent-"))

        val template = execute("template_upsert") {
            put("brand_id", brandId)
            put("name", "凭引号码到站")
            put("template", "凭{{code:alnum:4-40}}到")
        }
        assertTrue(template.getBoolean("ok"))

        val preview = execute("preview") {
            put("raw_text", "【近邻宝】凭「D2-2-2295」到一期综合楼服务点顺丰旁取件。")
            put("source", "NOTIFICATION")
        }
        assertTrue(preview.getBoolean("hit"))
        assertEquals(
            "D2-2-2295",
            preview.getJSONArray("matches").getJSONObject(0).getString("code"),
        )
        assertTrue(PickupRuleSnapshot.exists(context))
    }

    @Test
    fun `坏模板返回 TEMPLATE_INVALID`() {
        val brandId = createBrand()
        val result = execute("template_upsert") {
            put("brand_id", brandId)
            put("name", "缺占位符")
            put("template", "取件码")
        }
        assertEquals(false, result.getBoolean("ok"))
        assertEquals("TEMPLATE_INVALID", result.getString("code"))
    }

    @Test
    fun `未知分类返回 UNKNOWN_CATEGORY`() {
        val result = execute("brand_upsert") {
            put("category", "PARCEL")
            put("name", "未知")
        }
        assertEquals("UNKNOWN_CATEGORY", result.getString("code"))
    }

    @Test
    fun `非 agent 前缀品牌不允许工具删除`() {
        runBlocking {
            SimpleRuleRepository(context).save(
                SimpleRulePack(
                    brands = listOf(
                        SimpleBrandRule(
                            id = "builtin-express",
                            category = SimpleRuleCategory.EXPRESS,
                            name = "快递",
                        ),
                    ),
                ),
            )
        }
        val result = execute("brand_delete") { put("brand_id", "builtin-express") }
        assertEquals("NOT_ALLOWED", result.getString("code"))
    }

    @Test
    fun `定位词新增与停用写入同一份词表`() {
        val added = execute("words_upsert") {
            put("word_type", "EXPRESS")
            put("word", "近邻宝")
        }
        assertTrue(added.getBoolean("ok"))
        val wordId = added.getJSONObject("word").getString("id")

        val disabled = execute("words_set_enabled") {
            put("word_id", wordId)
            put("enabled", false)
        }
        assertTrue(disabled.getBoolean("ok"))

        val list = execute("words_list") { put("word_type", "EXPRESS") }
        val express = list.getJSONObject("words").getJSONArray("EXPRESS")
        val target = (0 until express.length())
            .map { express.getJSONObject(it) }
            .first { it.getString("id") == wordId }
        assertEquals(false, target.getBoolean("enabled"))
    }

    @Test
    fun `preview 的草稿模板不落盘`() {
        val preview = execute("preview") {
            put("raw_text", "取件码D2-2-2295")
            put("template", "取件码{{code:alnum:4-40}}")
        }
        assertTrue(preview.getBoolean("hit"))
        val list = execute("list")
        assertEquals(0, list.getJSONArray("brands").length())
    }
}