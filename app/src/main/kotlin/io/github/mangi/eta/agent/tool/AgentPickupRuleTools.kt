// `pickup_rule` 执行器：取码识别规则的读写口。
// 形态对齐 AgentPickupCodeTools（action 分发 + 统一 JSON 错误码 + runBlocking IO）。
// 写操作先保存快照、再走 repository 的串行读改写；文本规则落盘即替换运行时，
// 定位词保存后额外刷新两步引擎缓存。

package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.agent.pickup.PickupCodeExtractor
import io.github.mangi.eta.agent.pickup.rules.PickupRuleSnapshot
import io.github.mangi.eta.agent.pickup.rules.PickupRuleValidation
import io.github.mangi.eta.agent.pickup.rules.PickupWordRule
import io.github.mangi.eta.agent.pickup.rules.PickupWordRulePack
import io.github.mangi.eta.agent.pickup.rules.PickupWordRuleRepository
import io.github.mangi.eta.agent.pickup.rules.SimpleBrandRule
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleMatch
import io.github.mangi.eta.agent.pickup.rules.SimpleRulePack
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleRepository
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleRuntime
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleSource
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleTemplateCompiler
import io.github.mangi.eta.agent.pickup.rules.SimpleTemplateRule
import io.github.mangi.eta.agent.pickup.rules.WordType
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

internal class AgentPickupRuleTools(private val context: Context) {

    fun execute(args: JSONObject): String = runBlocking(Dispatchers.IO) {
        try {
            when (val action = args.optString("action").trim()) {
                "list" -> list()
                "get" -> get(args)
                "preview" -> preview(args)
                "brand_upsert" -> brandUpsert(args)
                "brand_delete" -> brandDelete(args)
                "template_upsert" -> templateUpsert(args)
                "template_delete" -> templateDelete(args)
                "set_enabled" -> setEnabled(args)
                "words_list" -> wordsList(args)
                "words_upsert" -> wordsUpsert(args)
                "words_delete" -> wordsDelete(args)
                "words_set_enabled" -> wordsSetEnabled(args)
                else -> error("INVALID_ARGUMENT", "action 取值无效：$action")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: RuleToolException) {
            error(failure.code, failure.message ?: "规则操作失败")
        } catch (invalid: IllegalArgumentException) {
            error("INVALID_ARGUMENT", invalid.message ?: "参数无效")
        } catch (failure: Throwable) {
            error("INTERNAL_ERROR", failure.message ?: "规则操作失败")
        }
    }

    // ─────────── 只读 ───────────

    private suspend fun list(): String {
        val text = textRepository().load()
        val words = wordRepository().load()
        return JSONObject()
            .put("ok", true)
            .put("action", "list")
            .put("brands", JSONArray().apply { text.brands.forEach { put(brandSummaryJson(it)) } })
            .put("words", wordsJson(words))
            .put("counts", countsJson(text, words))
            .toString()
    }

    private suspend fun get(args: JSONObject): String {
        val brandId = requireString(args, "brand_id")
        val brand = findBrand(textRepository().load(), brandId)
        return JSONObject()
            .put("ok", true)
            .put("action", "get")
            .put("brand", brandJson(brand))
            .toString()
    }

    private suspend fun preview(args: JSONObject): String {
        val rawText = requireString(args, "raw_text")
        val source = sourceOrFail(args.optString("source", SimpleRuleSource.TEXT.name))
        val pack = textRepository().load()
        val standaloneTemplate = args.stringOrNull("template")

        if (standaloneTemplate != null) {
            PickupRuleValidation.templateError(standaloneTemplate, args.optBoolean("code_digits_only", false))
                ?.let { fail("TEMPLATE_INVALID", it) }
            val regex = SimpleRuleTemplateCompiler.compile(
                standaloneTemplate,
                args.optBoolean("code_digits_only", false),
            )
            val normalized = normalizeText(rawText)
            val matches = SimpleRuleTemplateCompiler.findMatches(
                regex = regex,
                input = normalized,
                preferNestedMatch = SimpleRuleTemplateCompiler.countLocationPlaceholders(standaloneTemplate) == 0,
            )
            val codeGroup = SimpleRuleTemplateCompiler.codeGroupIndex(standaloneTemplate)
            val locationGroup = SimpleRuleTemplateCompiler.locationGroupIndex(standaloneTemplate)
            val payload = JSONArray().apply {
                matches.forEach { match ->
                    val code = match.groups[codeGroup]?.value
                        ?.trim()
                        ?.trim(',', '，', ':', '：')
                        ?.let(SimpleRuleTemplateCompiler::trimTrailingActionWords)
                        ?.takeIf(String::isNotBlank)
                        ?: return@forEach
                    put(
                        JSONObject()
                            .put("code", code)
                            .put("location", locationGroup?.let { match.groups[it]?.value?.trim() }),
                    )
                }
            }
            return JSONObject()
                .put("ok", true)
                .put("action", "preview")
                .put("hit", payload.length() > 0)
                .put("matches", payload)
                .put("draft_only", true)
                .toString()
        }

        val scopedPack = args.stringOrNull("brand_id")?.let { brandId ->
            val brand = findBrand(pack, brandId)
            pack.copy(brands = listOf(brand))
        } ?: pack
        val matches = SimpleRuleRuntime.recognizeWith(
            rulePack = scopedPack,
            rawText = rawText,
            source = source,
            sourcePackage = args.stringOrNull("source_package"),
            qrData = args.stringOrNull("qr_data"),
        )
        return JSONObject()
            .put("ok", true)
            .put("action", "preview")
            .put("hit", matches.isNotEmpty())
            .put("matches", matchesJson(matches))
            .put("draft_only", false)
            .toString()
    }

    // ─────────── 文本规则写操作 ───────────

    private suspend fun brandUpsert(args: JSONObject): String {
        val brandId = args.stringOrNull("brand_id")
        val warning = snapshotOrWarning()
        val saved: SimpleBrandRule
        if (brandId == null) {
            val category = categoryOrFail(args.optString("category"))
            val name = nameOrFail(args.optString("name"), "name")
            val keywords = normalizeOptional(args, "keywords")
            val packageNames = normalizeOptional(args, "package_names")
            val qrPatterns = qrPatternsOrFail(args)
            saved = SimpleBrandRule(
                id = "agent-${UUID.randomUUID()}",
                category = category,
                name = name,
                enabled = if (args.has("enabled")) args.optBoolean("enabled") else true,
                keywords = keywords,
                packageNames = packageNames,
                qrPatterns = qrPatterns,
            )
            textRepository().update { pack ->
                PickupRuleValidation.requireUniqueBrandId(pack, saved.id)
                pack.copy(brands = pack.brands + saved)
            }.getOrThrow()
        } else {
            var result: SimpleBrandRule? = null
            textRepository().update { pack ->
                val index = brandIndexOrFail(pack, brandId)
                val current = pack.brands[index]
                val updated = current.copy(
                    category = if (args.has("category")) categoryOrFail(args.optString("category")) else current.category,
                    name = if (args.has("name")) nameOrFail(args.optString("name"), "name") else current.name,
                    enabled = if (args.has("enabled")) args.optBoolean("enabled") else current.enabled,
                    keywords = if (args.has("keywords")) normalizeOptional(args, "keywords") else current.keywords,
                    packageNames = if (args.has("package_names")) normalizeOptional(args, "package_names") else current.packageNames,
                    qrPatterns = if (args.has("qr_patterns")) qrPatternsOrFail(args) else current.qrPatterns,
                )
                result = updated
                pack.copy(brands = pack.brands.toMutableList().also { it[index] = updated })
            }.getOrThrow()
            saved = result ?: fail("INTERNAL_ERROR", "品牌更新后未取得结果")
        }
        return success("brand_upsert", warning) {
            put("brand", brandJson(saved))
        }
    }

    private suspend fun brandDelete(args: JSONObject): String {
        val brandId = requireString(args, "brand_id")
        if (!brandId.startsWith(AGENT_BRAND_PREFIX)) {
            fail("NOT_ALLOWED", "只能删除 $AGENT_BRAND_PREFIX 前缀的模型品牌；其它品牌请用 set_enabled 停用")
        }
        val warning = snapshotOrWarning()
        textRepository().update { pack ->
            val index = brandIndexOrFail(pack, brandId)
            pack.copy(brands = pack.brands.filterIndexed { i, _ -> i != index })
        }.getOrThrow()
        return success("brand_delete", warning) { put("brand_id", brandId) }
    }

    private suspend fun templateUpsert(args: JSONObject): String {
        val brandId = requireString(args, "brand_id")
        val templateId = args.stringOrNull("template_id")
        val warning = snapshotOrWarning()
        var saved: SimpleTemplateRule? = null
        val resolvedSources = if (args.has("sources")) {
            PickupRuleValidation.sourcesStrict(args.jsonStringList("sources"))
        } else {
            null
        }
        textRepository().update { pack ->
            val brandIndex = brandIndexOrFail(pack, brandId)
            val brand = pack.brands[brandIndex]
            val current = templateId?.let {
                val index = templateIndexOrFail(brand, it)
                brand.templates[index]
            }
            val templateText = if (args.has("template")) {
                // 只取值，语法校验交给下面统一的 TEMPLATE_INVALID 分支。
                // 这里不能用 PickupRuleValidation.requireTemplate：它把校验失败包成
                // IllegalArgumentException，会被 execute() 的 IllegalArgumentException 兜底
                // catch 改写成 INVALID_ARGUMENT，让专门的 TEMPLATE_INVALID 分支永远走不到，
                // 模型就拿不到「模板本身有问题、直接改模板重试」的确定性信号。
                args.stringOrNull("template") ?: fail("INVALID_ARGUMENT", "template 不能为空")
            } else {
                current?.template ?: fail("INVALID_ARGUMENT", "新建模板需要 template")
            }
            val digitsOnly = if (args.has("code_digits_only")) {
                args.optBoolean("code_digits_only")
            } else {
                current?.codeDigitsOnly ?: false
            }
            // 只校验本次真正变化的模板：旧规则包里可能已有历史坏模板，
            // 仅改名字/启停时不应被它挡住。
            if (args.has("template") || args.has("code_digits_only")) {
                PickupRuleValidation.templateError(templateText, digitsOnly)
                    ?.let { fail("TEMPLATE_INVALID", it) }
            }
            val updated = SimpleTemplateRule(
                id = current?.id ?: UUID.randomUUID().toString(),
                name = if (args.has("name")) {
                    nameOrFail(args.optString("name"), "name")
                } else {
                    current?.name ?: "识别模板"
                },
                enabled = if (args.has("enabled")) args.optBoolean("enabled") else current?.enabled ?: true,
                template = templateText,
                codeDigitsOnly = digitsOnly,
                excludedWords = if (args.has("excluded_words")) {
                    PickupRuleValidation.normalizeList(args.jsonStringList("excluded_words"))
                } else {
                    current?.excludedWords.orEmpty()
                },
                sources = resolvedSources ?: current?.sources ?: DEFAULT_SOURCES,
            )
            saved = updated
            val templates = if (current == null) {
                brand.templates + updated
            } else {
                brand.templates.map { if (it.id == updated.id) updated else it }
            }
            pack.copy(
                brands = pack.brands.toMutableList().also { it[brandIndex] = brand.copy(templates = templates) },
            )
        }.getOrThrow()
        return success("template_upsert", warning) {
            put("brand_id", brandId)
            put("template", templateJson(saved ?: fail("INTERNAL_ERROR", "模板更新后未取得结果")))
        }
    }

    private suspend fun templateDelete(args: JSONObject): String {
        val brandId = requireString(args, "brand_id")
        val templateId = requireString(args, "template_id")
        val warning = snapshotOrWarning()
        textRepository().update { pack ->
            val brandIndex = brandIndexOrFail(pack, brandId)
            val brand = pack.brands[brandIndex]
            templateIndexOrFail(brand, templateId)
            pack.copy(
                brands = pack.brands.toMutableList().also {
                    it[brandIndex] = brand.copy(templates = brand.templates.filterNot { t -> t.id == templateId })
                },
            )
        }.getOrThrow()
        return success("template_delete", warning) {
            put("brand_id", brandId)
            put("template_id", templateId)
        }
    }

    private suspend fun setEnabled(args: JSONObject): String {
        val kind = args.optString("kind").trim()
        val enabled = if (args.has("enabled")) args.optBoolean("enabled") else fail("INVALID_ARGUMENT", "enabled 不能为空")
        val brandId = requireString(args, "brand_id")
        val warning = snapshotOrWarning()
        textRepository().update { pack ->
            val brandIndex = brandIndexOrFail(pack, brandId)
            val brand = pack.brands[brandIndex]
            when (kind) {
                "brand" -> pack.copy(
                    brands = pack.brands.toMutableList().also { it[brandIndex] = brand.copy(enabled = enabled) },
                )
                "template" -> {
                    val templateId = requireString(args, "template_id")
                    val templateIndex = templateIndexOrFail(brand, templateId)
                    val templates = brand.templates.toMutableList()
                        .also { it[templateIndex] = it[templateIndex].copy(enabled = enabled) }
                    pack.copy(
                        brands = pack.brands.toMutableList().also { it[brandIndex] = brand.copy(templates = templates) },
                    )
                }
                else -> fail("INVALID_ARGUMENT", "kind 只支持 brand / template")
            }
        }.getOrThrow()
        return success("set_enabled", warning) {
            put("kind", kind)
            put("brand_id", brandId)
            put("enabled", enabled)
        }
    }

    // ─────────── 定位词 ───────────

    private suspend fun wordsList(args: JSONObject): String {
        val pack = wordRepository().load()
        val only = args.stringOrNull("word_type")?.let(::wordTypeOrFail)
        val payload = JSONObject()
        WordType.entries.forEach { type ->
            if (only == null || only == type) {
                payload.put(type.name, wordsJson(PickupRuleValidation.wordsOf(pack, type)))
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "words_list")
            .put("words", payload)
            .toString()
    }

    private suspend fun wordsUpsert(args: JSONObject): String {
        val type = wordTypeOrFail(args.optString("word_type"))
        val wordId = args.stringOrNull("word_id")
        val word = wordOrFail(args.stringOrNull("word"))
        val warning = snapshotOrWarning()
        var saved: PickupWordRule? = null
        wordRepository().update(type) { words ->
            if (wordId == null) {
                if (words.any { it.word.equals(word, ignoreCase = true) }) {
                    fail("DUPLICATE_WORD", "定位词已存在：$word")
                }
                val created = PickupWordRule(
                    word = word,
                    enabled = if (args.has("enabled")) args.optBoolean("enabled") else true,
                )
                saved = created
                words + created
            } else {
                val index = words.indexOfFirst { it.id == wordId }
                if (index < 0) fail("NOT_FOUND", "找不到定位词：$wordId")
                if (words.any { it.id != wordId && it.word.equals(word, ignoreCase = true) }) {
                    fail("DUPLICATE_WORD", "定位词已存在：$word")
                }
                val updated = words[index].copy(
                    word = word,
                    enabled = if (args.has("enabled")) args.optBoolean("enabled") else words[index].enabled,
                )
                saved = updated
                words.toMutableList().also { it[index] = updated }
            }
        }
        PickupCodeExtractor.reloadWordRules()
        return success("words_upsert", warning) {
            put("word_type", type.name)
            put("word", wordJson(saved ?: fail("INTERNAL_ERROR", "定位词更新后未取得结果")))
        }
    }

    private suspend fun wordsDelete(args: JSONObject): String {
        val wordId = requireString(args, "word_id")
        val warning = snapshotOrWarning()
        val (type, _) = PickupRuleValidation.findWord(wordRepository().load(), wordId)
            ?: fail("NOT_FOUND", "找不到定位词：$wordId")
        wordRepository().update(type) { words -> words.filterNot { it.id == wordId } }
        PickupCodeExtractor.reloadWordRules()
        return success("words_delete", warning) {
            put("word_type", type.name)
            put("word_id", wordId)
        }
    }

    private suspend fun wordsSetEnabled(args: JSONObject): String {
        val wordId = requireString(args, "word_id")
        val enabled = if (args.has("enabled")) args.optBoolean("enabled") else fail("INVALID_ARGUMENT", "enabled 不能为空")
        val warning = snapshotOrWarning()
        val (type, _) = PickupRuleValidation.findWord(wordRepository().load(), wordId)
            ?: fail("NOT_FOUND", "找不到定位词：$wordId")
        wordRepository().update(type) { words ->
            words.map { if (it.id == wordId) it.copy(enabled = enabled) else it }
        }
        PickupCodeExtractor.reloadWordRules()
        return success("words_set_enabled", warning) {
            put("word_type", type.name)
            put("word_id", wordId)
            put("enabled", enabled)
        }
    }

    // ─────────── 通用 ───────────

    private suspend fun success(
        action: String,
        warning: String?,
        extra: JSONObject.() -> Unit,
    ): String {
        val text = textRepository().load()
        val words = wordRepository().load()
        val payload = JSONObject()
            .put("ok", true)
            .put("action", action)
            .put("applied_immediately", true)
            .put("counts", countsJson(text, words))
            .put("backup", PickupRuleSnapshot.file(context).name)
        warning?.let { payload.put("warnings", JSONArray().put(it)) }
        payload.extra()
        return payload.toString()
    }

    private suspend fun snapshotOrWarning(): String? {
        val written = PickupRuleSnapshot.write(
            context,
            textRepository().load(),
            wordRepository().load(),
        )
        return if (written) null else "规则快照写入失败，本次修改不可一键回滚"
    }

    private fun textRepository(): SimpleRuleRepository = SimpleRuleRepository(context)

    private fun wordRepository(): PickupWordRuleRepository = PickupWordRuleRepository(context)

    private fun countsJson(text: SimpleRulePack, words: PickupWordRulePack): JSONObject = JSONObject()
        .put("brands", text.brands.size)
        .put("templates", text.brands.sumOf { it.templates.size })
        .put("words", words.foodKeywords.size + words.expressKeywords.size + words.auxiliaryKeywords.size)

    private fun brandSummaryJson(brand: SimpleBrandRule): JSONObject = JSONObject()
        .put("id", brand.id)
        .put("name", brand.name)
        .put("category", brand.category.name)
        .put("category_label", brand.category.resultType)
        .put("enabled", brand.enabled)
        .put("keywords", JSONArray(brand.keywords))
        .put("template_count", brand.templates.size)

    private fun brandJson(brand: SimpleBrandRule): JSONObject = JSONObject()
        .put("id", brand.id)
        .put("name", brand.name)
        .put("category", brand.category.name)
        .put("category_label", brand.category.resultType)
        .put("enabled", brand.enabled)
        .put("keywords", JSONArray(brand.keywords))
        .put("package_names", JSONArray(brand.packageNames))
        .put("qr_patterns", JSONArray(brand.qrPatterns))
        .put("templates", JSONArray().apply { brand.templates.forEach { put(templateJson(it)) } })

    private fun templateJson(template: SimpleTemplateRule): JSONObject = JSONObject()
        .put("id", template.id)
        .put("name", template.name)
        .put("enabled", template.enabled)
        .put("template", template.template)
        .put("code_digits_only", template.codeDigitsOnly)
        .put("excluded_words", JSONArray(template.excludedWords))
        .put("sources", JSONArray(template.sources.map { it.name }))

    private fun wordsJson(words: PickupWordRulePack): JSONObject = JSONObject()
        .put(WordType.FOOD.name, wordsJson(words.foodKeywords))
        .put(WordType.EXPRESS.name, wordsJson(words.expressKeywords))
        .put(WordType.AUXILIARY.name, wordsJson(words.auxiliaryKeywords))

    private fun wordsJson(words: List<PickupWordRule>): JSONArray = JSONArray().apply {
        words.forEach { put(wordJson(it)) }
    }

    private fun wordJson(word: PickupWordRule): JSONObject = JSONObject()
        .put("id", word.id)
        .put("word", word.word)
        .put("enabled", word.enabled)

    private fun matchesJson(matches: List<SimpleRuleMatch>): JSONArray = JSONArray().apply {
        matches.forEach { match ->
            put(
                JSONObject()
                    .put("code", match.code)
                    .put("location", match.location)
                    .put("brand", match.brand)
                    .put("category", match.category.name)
                    .put("brand_rule_id", match.brandRuleId)
                    .put("template_rule_id", match.templateRuleId)
                    .put("template_name", match.templateRuleName),
            )
        }
    }

    private fun normalizeText(raw: String): String =
        raw.lineSequence().map(String::trim).filter(String::isNotBlank).joinToString(" ")

    private fun findBrand(pack: SimpleRulePack, brandId: String): SimpleBrandRule {
        val index = brandIndexOrFail(pack, brandId)
        return pack.brands[index]
    }

    private fun brandIndexOrFail(pack: SimpleRulePack, brandId: String): Int {
        val index = pack.brands.indexOfFirst { it.id == brandId }
        if (index < 0) fail("NOT_FOUND", "找不到品牌：$brandId")
        return index
    }

    private fun templateIndexOrFail(brand: SimpleBrandRule, templateId: String): Int {
        val index = brand.templates.indexOfFirst { it.id == templateId }
        if (index < 0) fail("NOT_FOUND", "找不到模板：$templateId")
        return index
    }

    private fun categoryOrFail(raw: String?): io.github.mangi.eta.agent.pickup.rules.SimpleRuleCategory =
        try {
            PickupRuleValidation.categoryStrict(raw)
        } catch (invalid: IllegalArgumentException) {
            fail("UNKNOWN_CATEGORY", invalid.message ?: "未知分类")
        }

    private fun sourceOrFail(raw: String?): SimpleRuleSource =
        try {
            PickupRuleValidation.sourceStrict(raw)
        } catch (invalid: IllegalArgumentException) {
            fail("UNKNOWN_SOURCE", invalid.message ?: "未知来源")
        }

    private fun wordTypeOrFail(raw: String?): WordType =
        try {
            PickupRuleValidation.wordTypeStrict(raw)
        } catch (invalid: IllegalArgumentException) {
            fail("UNKNOWN_WORD_TYPE", invalid.message ?: "未知定位词类型")
        }

    private fun nameOrFail(raw: String?, label: String): String =
        try {
            PickupRuleValidation.requireName(raw, label)
        } catch (invalid: IllegalArgumentException) {
            fail("INVALID_ARGUMENT", invalid.message ?: "$label 无效")
        }

    /** 定位词比品牌名更短：与 schema 的 maxLength 保持一致，避免「校验通过但超长」。 */
    private fun wordOrFail(raw: String?): String {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) fail("INVALID_ARGUMENT", "word 不能为空")
        if (value.length > PickupRuleValidation.MAX_WORD_CHARS) {
            fail("INVALID_ARGUMENT", "word 不能超过 ${PickupRuleValidation.MAX_WORD_CHARS} 个字符")
        }
        return value
    }

    private fun normalizeOptional(args: JSONObject, key: String): List<String> =
        PickupRuleValidation.normalizeList(args.jsonStringList(key))

    private fun qrPatternsOrFail(args: JSONObject): List<String> {
        val patterns = normalizeOptional(args, "qr_patterns")
        patterns.forEach { pattern ->
            runCatching { Regex(pattern) }.onFailure {
                fail("INVALID_ARGUMENT", "qr_patterns 不是合法正则：$pattern")
            }
        }
        return patterns
    }

    private fun requireString(args: JSONObject, key: String): String =
        args.stringOrNull(key) ?: fail("INVALID_ARGUMENT", "$key 不能为空")

    private fun error(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("message", message)
        .toString()

    private class RuleToolException(val code: String, message: String) : Exception(message)

    private fun fail(code: String, message: String): Nothing = throw RuleToolException(code, message)

    private companion object {
        const val AGENT_BRAND_PREFIX = "agent-"
        val DEFAULT_SOURCES = setOf(
            SimpleRuleSource.TEXT,
            SimpleRuleSource.SMS,
            SimpleRuleSource.NOTIFICATION,
        )
    }
}

/** JSON 数组字段；同时兼容「逗号/顿号分隔的字符串」，方便模型少写一层数组。 */
private fun JSONObject.jsonStringList(key: String): List<String> {
    if (!has(key) || isNull(key)) return emptyList()
    optJSONArray(key)?.let { array ->
        return (0 until array.length()).mapNotNull { index ->
            array.optString(index).trim().takeIf(String::isNotBlank)
        }
    }
    return optString(key).split(',', '，', '、').map(String::trim).filter(String::isNotEmpty)
}

private fun JSONObject.stringOrNull(key: String): String? =
    optString(key).trim().takeIf(String::isNotEmpty)