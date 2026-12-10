// 取码规则工具与设置页共用的严格校验。
// 与 SimpleRulePack.fromJson 的宽容解析分开：那边为了兼容旧数据会静默回退
// （未知 category → 餐食、未知 source 被丢弃后空集=全部来源），模型直接写规则时
// 这些“看起来保存成功、语义却变了”的行为必须变成明确报错。

package io.github.mangi.eta.agent.pickup.rules

/**
 * 严格解析与增量校验的纯函数集合，不触达 Android API，可直接在 JVM 单测覆盖。
 *
 * 只校验本次新增/修改的品牌或模板，不整包校验历史规则：旧版本允许保存有坏模板的
 * 规则包，若每次保存都整包 validate，用户会永远无法修正其它规则。
 */
object PickupRuleValidation {

    const val MAX_NAME_CHARS = 64
    const val MAX_TEMPLATE_CHARS = 300
    const val MAX_WORD_CHARS = 32
    const val MAX_LIST_ITEMS = 20

    /** 严格解析分类：只接受枚举名与对应中文，未知值明确报错。 */
    fun categoryStrict(raw: String?): SimpleRuleCategory {
        val value = raw?.trim().orEmpty()
        require(value.isNotEmpty()) { "category 不能为空，取值 FOOD / DRINK / EXPRESS" }
        return SimpleRuleCategory.entries.firstOrNull { category ->
            category.name.equals(value, ignoreCase = true) ||
                category.resultType == value ||
                category.displayName == value
        } ?: throw IllegalArgumentException(
            "未知 category：$value（只支持 FOOD / DRINK / EXPRESS 或 餐食 / 饮品 / 快递）",
        )
    }

    /** 严格解析识别来源：只接受枚举名与对应中文。 */
    fun sourceStrict(raw: String?): SimpleRuleSource {
        val value = raw?.trim().orEmpty()
        require(value.isNotEmpty()) { "source 不能为空" }
        return SimpleRuleSource.entries.firstOrNull { source ->
            source.name.equals(value, ignoreCase = true) || source.displayName == value
        } ?: throw IllegalArgumentException(
            "未知 source：$value（只支持 IMAGE / TEXT / SMS / NOTIFICATION 或 图片 / 文本 / 短信 / 通知）",
        )
    }

    fun sourcesStrict(raw: List<String>?): Set<SimpleRuleSource> =
        raw.orEmpty().map(::sourceStrict).toSet()

    /** 定位词类型严格解析。 */
    fun wordTypeStrict(raw: String?): WordType {
        val value = raw?.trim().orEmpty()
        require(value.isNotEmpty()) { "word_type 不能为空，取值 FOOD / EXPRESS / AUXILIARY" }
        return WordType.entries.firstOrNull { type ->
            type.name.equals(value, ignoreCase = true) || type.displayName == value
        } ?: throw IllegalArgumentException(
            "未知 word_type：$value（只支持 FOOD / EXPRESS / AUXILIARY 或 餐食定位词 / 快递定位词 / 辅助锚点词）",
        )
    }

    /** 关键词/包名/排除词归一化：去空、去重、限长限数。 */
    fun normalizeList(values: List<String>?, maxChars: Int = MAX_NAME_CHARS): List<String> =
        values.orEmpty()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { it.take(maxChars) }
            .distinct()
            .take(MAX_LIST_ITEMS)

    fun requireName(raw: String?, label: String): String {
        val value = raw?.trim().orEmpty()
        require(value.isNotEmpty()) { "$label 不能为空" }
        require(value.length <= MAX_NAME_CHARS) { "$label 不能超过 $MAX_NAME_CHARS 个字符" }
        return value
    }

    /**
     * 校验模板语法，返回可直接回给模型的错误；通过时返回 null。
     *
     * 依赖 [SimpleRuleTemplateCompiler.compile]，错误文案原样透出（例如参数只支持
     * digits/alnum、长度范围、必须包含一个 {{code}}）。
     */
    fun templateError(template: String?, codeDigitsOnly: Boolean = false): String? {
        val value = template?.trim().orEmpty()
        if (value.isEmpty()) return "template 不能为空"
        if (value.length > MAX_TEMPLATE_CHARS) return "template 不能超过 $MAX_TEMPLATE_CHARS 个字符"
        val count = SimpleRuleTemplateCompiler.countCodePlaceholders(value)
        if (count != 1) {
            return "template 必须且只能包含一个 {{code}}（当前 $count 个）"
        }
        return runCatching { SimpleRuleTemplateCompiler.compile(value, codeDigitsOnly) }
            .exceptionOrNull()
            ?.message
    }

    fun requireTemplate(template: String?, codeDigitsOnly: Boolean = false): String {
        val value = template?.trim().orEmpty()
        templateError(value, codeDigitsOnly)?.let { throw IllegalArgumentException(it) }
        return value
    }

    fun brandIndex(pack: SimpleRulePack, brandId: String): Int {
        val index = pack.brands.indexOfFirst { it.id == brandId }
        require(index >= 0) { "找不到品牌：$brandId" }
        return index
    }

    fun templateIndex(brand: SimpleBrandRule, templateId: String): Int {
        val index = brand.templates.indexOfFirst { it.id == templateId }
        require(index >= 0) { "找不到模板：$templateId" }
        return index
    }

    /** 新增品牌/模板时检查 id 唯一，避免模型复制 id 覆盖别的规则。 */
    fun requireUniqueBrandId(pack: SimpleRulePack, brandId: String) {
        require(pack.brands.none { it.id == brandId }) { "品牌 id 重复：$brandId" }
    }

    fun requireUniqueTemplateId(brand: SimpleBrandRule, templateId: String, exceptId: String? = null) {
        require(brand.templates.none { it.id == templateId && it.id != exceptId }) {
            "模板 id 重复：$templateId"
        }
    }

    /** 按 id 在三组定位词里查找，返回类型与词条。 */
    fun findWord(pack: PickupWordRulePack, wordId: String): Pair<WordType, PickupWordRule>? {
        WordType.entries.forEach { type ->
            val hit = wordsOf(pack, type).firstOrNull { it.id == wordId }
            if (hit != null) return type to hit
        }
        return null
    }

    fun wordsOf(pack: PickupWordRulePack, type: WordType): List<PickupWordRule> = when (type) {
        WordType.FOOD -> pack.foodKeywords
        WordType.EXPRESS -> pack.expressKeywords
        WordType.AUXILIARY -> pack.auxiliaryKeywords
    }

    fun withWords(
        pack: PickupWordRulePack,
        type: WordType,
        words: List<PickupWordRule>,
    ): PickupWordRulePack = when (type) {
        WordType.FOOD -> pack.copy(foodKeywords = words)
        WordType.EXPRESS -> pack.copy(expressKeywords = words)
        WordType.AUXILIARY -> pack.copy(auxiliaryKeywords = words)
    }
}