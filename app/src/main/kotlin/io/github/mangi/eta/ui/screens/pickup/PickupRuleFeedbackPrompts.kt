// 取码规则反馈的提示词素材。
// 这里只做纯字符串整理（截断原文、压缩规则摘要），具体提示词模板走 strings，
// 方便单测覆盖并且不影响三语本地化。

package io.github.mangi.eta.ui.screens.pickup

import io.github.mangi.eta.agent.pickup.rules.PickupWordRulePack
import io.github.mangi.eta.agent.pickup.rules.SimpleRulePack

object PickupRuleFeedbackPrompts {
    /** 用户粘贴的原文上限：保留足够上下文，又不把会话撑爆。 */
    const val MAX_RAW_TEXT = 2000

    fun truncateRaw(raw: String): String {
        val compact = raw.trim()
        return if (compact.length <= MAX_RAW_TEXT) compact else compact.take(MAX_RAW_TEXT) + "…"
    }

    /**
     * 现有文本规则的紧凑摘要：品牌 id / 类别 / 关键词 / 模板 id 与模板原文。
     * 模型即使不调用 list 也能看到当前规则；但提示词仍要求它先 list 确认最新状态。
     */
    fun packSummary(pack: SimpleRulePack): String = buildString {
        if (pack.brands.isEmpty()) {
            append("（当前没有文本规则）")
            return@buildString
        }
        pack.brands.forEach { brand ->
            append("- 品牌 ")
            append(brand.id)
            append(" · ")
            append(brand.name)
            append(" · ")
            append(brand.category.resultType)
            if (!brand.enabled) append(" · 已停用")
            if (brand.keywords.isNotEmpty()) {
                append(" · 关键词=")
                append(brand.keywords.joinToString("/"))
            }
            append('\n')
            brand.templates.forEach { template ->
                append("  - 模板 ")
                append(template.id)
                append("：")
                append(template.template)
                if (!template.enabled) append("（已停用）")
                if (template.sources.isNotEmpty()) {
                    append(" [")
                    append(template.sources.joinToString("/") { it.name })
                    append(']')
                }
                append('\n')
            }
        }
    }

    /** 定位词摘要：只给数量与词表，模型判断截图页类型时用。 */
    fun wordSummary(words: PickupWordRulePack): String = buildString {
        append("- 餐食定位词：")
        append(words.foodKeywords.filter { it.enabled }.joinToString("/") { it.word })
        append('\n')
        append("- 快递定位词：")
        append(words.expressKeywords.filter { it.enabled }.joinToString("/") { it.word })
        append('\n')
        append("- 辅助锚点词：")
        append(words.auxiliaryKeywords.filter { it.enabled }.joinToString("/") { it.word })
    }
}