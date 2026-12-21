package io.github.mangi.eta.agent.model

import java.math.BigDecimal
import org.json.JSONArray
import org.json.JSONObject

/** 在工具执行前校验模型参数；这里只检查调用合同，不承担权限审批或安全策略。 */
internal class AgentToolCallValidator(
    tools: JSONArray,
    /**
     * 本次运行中被开关或入口收窄的组 id。
     *
     * 这些组的工具缺席原因是「不可用」，不是「尚未打开」：若仍按延迟组文案提示
     * `tools_use_group`，模型会反复尝试打开一个用户已经关闭的组（屏幕上表现为
     * 「关了 GUI 还在尝试点击/操作界面」）。这里给出确定原因并明确不可补救。
     */
    private val unavailableGroups: Set<String> = emptySet(),
) {
    private data class ToolSchema(
        val parameters: JSONObject,
        val root: JSONObject,
    )

    private val schemasByName: Map<String, ToolSchema> = buildMap {
        for (index in 0 until tools.length()) {
            val function = tools.optJSONObject(index)?.optJSONObject("function") ?: continue
            val name = function.optString("name").trim()
            val parameters = function.optJSONObject("parameters") ?: continue
            if (name.isNotBlank()) put(name, ToolSchema(parameters, parameters))
        }
    }

    fun declares(name: String): Boolean = name in schemasByName

    /**
     * 提取已声明工具的参数字段摘要（标注必填项），供历史占位拒绝提示直接给出可照填的参数名。
     */
    fun parameterHint(name: String): String? {
        val rawSchema = schemasByName[name]?.parameters ?: return null
        val schema = resolveSchemaObject(rawSchema, rawSchema)
        val properties = schema.optJSONObject("properties") ?: return null
        val requiredSet = buildSet {
            val req = schema.optJSONArray("required") ?: return@buildSet
            for (i in 0 until req.length()) {
                req.optString(i).takeIf(String::isNotBlank)?.let(::add)
            }
        }
        val ordered = buildList {
            requiredSet.forEach { if (properties.has(it)) add(it) }
            val keys = properties.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key !in requiredSet) add(key)
            }
        }.take(8)
        if (ordered.isEmpty()) return null
        return ordered.joinToString("、") { key ->
            if (key in requiredSet) "$key（必填）" else key
        }
    }

    /**
     * 模型偶尔把声明为 array/object 的参数序列化成 JSON 文本（实测 ask_user 的 options 整段
     * 被塞进一个字符串）。这类调用本身内容是对的，直接判类型错误会让模型反复重试同一份参数。
     * 这里只按 Schema 声明的类型把 JSON 文本就地还原，不补造、不改写字段内容；解析失败时
     * 保持原样，仍由 [validate] 报错。返回值必须用于执行与历史记录，避免校验与执行看到两份参数。
     */
    fun normalizeArguments(call: AgentModelClient.ToolCall): AgentModelClient.ToolCall {
        val schema = schemasByName[call.name]?.parameters ?: return call
        val arguments = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull() ?: return call
        val before = arguments.toString()
        decodeObjectFields(arguments, schema, schema, depth = 0)
        if (arguments.toString() == before) return call
        return call.copy(argumentsJson = arguments.toString())
    }

    private fun decodeObjectFields(value: JSONObject, schema: JSONObject, root: JSONObject, depth: Int) {
        if (depth > MAX_SCHEMA_DEPTH) return
        val properties = resolveSchemaObject(schema, root).optJSONObject("properties") ?: return
        for (key in value.keys()) {
            val childSchema = properties.optJSONObject(key) ?: continue
            val current = value.opt(key)
            val decoded = decodeValue(current, childSchema, root, depth + 1)
            if (decoded !== current) value.put(key, decoded)
        }
    }

    private fun decodeArrayItems(value: JSONArray, schema: JSONObject, root: JSONObject, depth: Int) {
        val items = resolveSchemaObject(schema, root).optJSONObject("items") ?: return
        for (index in 0 until value.length()) {
            val current = value.opt(index)
            val decoded = decodeValue(current, items, root, depth + 1)
            if (decoded !== current) value.put(index, decoded)
        }
    }

    private fun decodeValue(value: Any?, schema: JSONObject, root: JSONObject, depth: Int): Any? {
        if (depth > MAX_SCHEMA_DEPTH) return value
        val resolved = resolveSchemaObject(schema, root)
        return when {
            value is String -> {
                val decoded = when (resolved.optString("type")) {
                    "array" -> runCatching { JSONArray(value) }.getOrNull()
                    "object" -> runCatching { JSONObject(value) }.getOrNull()
                    else -> null
                } ?: return value
                decodeValue(decoded, resolved, root, depth + 1)
            }
            value is JSONObject -> {
                decodeObjectFields(value, resolved, root, depth)
                value
            }
            value is JSONArray -> {
                decodeArrayItems(value, resolved, root, depth)
                value
            }
            else -> value
        }
    }

    private fun resolveSchemaObject(schema: JSONObject, root: JSONObject): JSONObject {
        val reference = schema.optString("\$ref")
        if (reference.isBlank()) return schema
        return resolveReference(root, reference) as? JSONObject ?: schema
    }

    fun validate(call: AgentModelClient.ToolCall): String? {
        val toolSchema = schemasByName[call.name]
            ?: return undeclaredReason(call.name)
        val arguments = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return "参数不是有效的 JSON object" }
        return validateValue(
            value = arguments,
            schema = toolSchema.parameters,
            root = toolSchema.root,
            path = "arguments",
            depth = 0,
        )
    }

    /**
     * 缺席的工具要给出**可执行的补救**，不能只说「没声明」。
     *
     * 除基础交互外所有工具组默认延迟：模型可能照着组索引直接去调组内工具，
     * 而组还没打开、工具确实不在目录里。若只回一句「未声明」，模型多半原样重试
     * 同一个调用，三次之后纠错预算耗尽，整轮直接终止——用户看到的就是
     * 「第一次调用成功，后面全都调不了」。
     */
    private fun undeclaredReason(name: String): String {
        val base = "工具未在本次运行的能力目录中声明"
        val group = AgentToolGroups.groupOfTool(name.trim()) ?: return base
        if (group in unavailableGroups) {
            return "$base；${AgentToolGroups.label(group)}在本次运行中未启用" +
                "（用户在设置中关闭，或当前入口/子代理未授予），没有可打开它的工具组；" +
                "重试同一个调用不会生效，也不要用其它工具、终端命令或按键变相执行；" +
                "请向用户说明该能力不可用，并给出可手动完成的步骤。"
        }
        if (group == AgentToolGroups.BASIC_GROUP.id) return base
        return "$base；它属于延迟工具组 $group：" +
            "若该组尚未打开，先调用 tools_use_group(group=$group)，下一轮再调用它；" +
            "若组已打开，说明该能力在本设备上不可用，请换用其它方式，不要重试同一个调用。"
    }

    private fun validateValue(
        value: Any?,
        schema: JSONObject,
        root: JSONObject,
        path: String,
        depth: Int,
    ): String? {
        if (depth > MAX_SCHEMA_DEPTH) return "$path 的 Schema 引用层级过深"

        schema.optString("${'$'}ref").takeIf { it.isNotBlank() }?.let { reference ->
            val referenced = resolveReference(root, reference)
                ?: return "$path 的 Schema 引用无法解析：$reference"
            validateSchema(value, referenced, root, path, depth + 1)?.let { return it }
        }

        validateComposition(value, schema, root, path, depth)?.let { return it }

        if (schema.optBoolean("nullable", false) && isJsonNull(value)) return null
        val type = schema.opt("type")
        if (type != null && type != JSONObject.NULL && !matchesType(value, type)) {
            return "$path 类型应为 ${describeType(type)}（实际是 ${describeValue(value)}）"
        }

        if (schema.has("const") && !jsonEquals(schema.opt("const"), value)) {
            return "$path 必须等于 Schema 声明的固定值"
        }
        val enum = schema.optJSONArray("enum")
        if (enum != null && (0 until enum.length()).none { jsonEquals(enum.opt(it), value) }) {
            return "$path 不在允许值集合中"
        }

        return when (value) {
            is JSONObject -> validateObject(value, schema, root, path, depth)
            is JSONArray -> validateArray(value, schema, root, path, depth)
            is String -> validateString(value, schema, path)
            is Number -> validateNumber(value, schema, path)
            else -> null
        }
    }

    private fun validateComposition(
        value: Any?,
        schema: JSONObject,
        root: JSONObject,
        path: String,
        depth: Int,
    ): String? {
        schema.optJSONArray("allOf")?.let { branches ->
            for (index in 0 until branches.length()) {
                validateSchema(value, branches.opt(index), root, path, depth + 1)?.let { return it }
            }
        }
        schema.optJSONArray("anyOf")?.let { branches ->
            if (!matchesBranchCount(value, branches, root, path, depth, minimum = 1)) {
                return "$path 不符合 anyOf 中的任何 Schema"
            }
        }
        schema.optJSONArray("oneOf")?.let { branches ->
            if (!matchesBranchCount(value, branches, root, path, depth, minimum = 1, maximum = 1)) {
                return "$path 必须且只能符合 oneOf 中的一个 Schema"
            }
        }
        schema.opt("not").takeUnless { it == null || it == JSONObject.NULL }?.let { rejected ->
            if (validateSchema(value, rejected, root, path, depth + 1) == null) {
                return "$path 符合了 not 禁止的 Schema"
            }
        }
        schema.opt("if").takeUnless { it == null || it == JSONObject.NULL }?.let { condition ->
            val branch = if (validateSchema(value, condition, root, path, depth + 1) == null) {
                schema.opt("then")
            } else {
                schema.opt("else")
            }
            if (branch != null && branch != JSONObject.NULL) {
                validateSchema(value, branch, root, path, depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun matchesBranchCount(
        value: Any?,
        branches: JSONArray,
        root: JSONObject,
        path: String,
        depth: Int,
        minimum: Int,
        maximum: Int = Int.MAX_VALUE,
    ): Boolean {
        var matches = 0
        for (index in 0 until branches.length()) {
            if (validateSchema(value, branches.opt(index), root, path, depth + 1) == null) matches += 1
            if (matches > maximum) return false
        }
        return matches in minimum..maximum
    }

    private fun validateObject(
        value: JSONObject,
        schema: JSONObject,
        root: JSONObject,
        path: String,
        depth: Int,
    ): String? {
        val size = value.length()
        schema.optInteger("minProperties")?.let { if (size < it) return "$path 的字段数不能少于 $it" }
        schema.optInteger("maxProperties")?.let { if (size > it) return "$path 的字段数不能超过 $it" }

        schema.optJSONArray("required")?.let { required ->
            for (index in 0 until required.length()) {
                val key = required.optString(index)
                if (!value.has(key)) return "$path 缺少必填字段 $key"
            }
        }

        schema.optJSONObject("dependentRequired")?.let { dependencies ->
            for (key in dependencies.keys()) {
                if (!value.has(key)) continue
                val required = dependencies.optJSONArray(key) ?: continue
                for (index in 0 until required.length()) {
                    val dependent = required.optString(index)
                    if (!value.has(dependent)) return "$path.$key 要求同时提供字段 $dependent"
                }
            }
        }

        val properties = schema.optJSONObject("properties")
        val patternProperties = schema.optJSONObject("patternProperties")
        val additionalProperties = schema.opt("additionalProperties")
        for (key in value.keys()) {
            val childPath = "$path.$key"
            val childValue = value.opt(key)
            var matched = false
            properties?.opt(key)?.takeUnless { it == JSONObject.NULL }?.let { childSchema ->
                matched = true
                validateSchema(childValue, childSchema, root, childPath, depth + 1)?.let { return it }
            }
            if (patternProperties != null) {
                for (pattern in patternProperties.keys()) {
                    val regex = runCatching { Regex(pattern) }.getOrNull() ?: continue
                    if (!regex.containsMatchIn(key)) continue
                    matched = true
                    val childSchema = patternProperties.opt(pattern) ?: continue
                    validateSchema(childValue, childSchema, root, childPath, depth + 1)?.let { return it }
                }
            }
            if (!matched) {
                when (additionalProperties) {
                    false -> return "$path 不允许额外字段 $key"
                    is JSONObject, is Boolean ->
                        validateSchema(childValue, additionalProperties, root, childPath, depth + 1)?.let { return it }
                }
            }
        }

        schema.opt("propertyNames").takeUnless { it == null || it == JSONObject.NULL }?.let { nameSchema ->
            for (key in value.keys()) {
                validateSchema(key, nameSchema, root, "$path 的字段名 $key", depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun validateArray(
        value: JSONArray,
        schema: JSONObject,
        root: JSONObject,
        path: String,
        depth: Int,
    ): String? {
        schema.optInteger("minItems")?.let { if (value.length() < it) return "$path 项目数不能少于 $it" }
        schema.optInteger("maxItems")?.let { if (value.length() > it) return "$path 项目数不能超过 $it" }
        if (schema.optBoolean("uniqueItems", false)) {
            for (left in 0 until value.length()) {
                for (right in left + 1 until value.length()) {
                    if (jsonEquals(value.opt(left), value.opt(right))) return "$path 不允许重复项目"
                }
            }
        }

        val prefixItems = schema.optJSONArray("prefixItems")
        if (prefixItems != null) {
            for (index in 0 until minOf(prefixItems.length(), value.length())) {
                validateSchema(value.opt(index), prefixItems.opt(index), root, "$path[$index]", depth + 1)
                    ?.let { return it }
            }
        }
        when (val items = schema.opt("items")) {
            is JSONObject -> {
                val start = prefixItems?.length() ?: 0
                for (index in start until value.length()) {
                    validateValue(value.opt(index), items, root, "$path[$index]", depth + 1)?.let { return it }
                }
            }
            is JSONArray -> {
                for (index in 0 until minOf(items.length(), value.length())) {
                    validateSchema(value.opt(index), items.opt(index), root, "$path[$index]", depth + 1)
                        ?.let { return it }
                }
            }
            false -> if (value.length() > (prefixItems?.length() ?: 0)) return "$path 不允许更多项目"
        }

        schema.opt("contains").takeUnless { it == null || it == JSONObject.NULL }?.let { contains ->
            val matches = (0 until value.length()).count { index ->
                validateSchema(value.opt(index), contains, root, "$path[$index]", depth + 1) == null
            }
            val minimum = schema.optInteger("minContains") ?: 1
            val maximum = schema.optInteger("maxContains") ?: Int.MAX_VALUE
            if (matches !in minimum..maximum) return "$path 中符合 contains 的项目数必须在 $minimum..$maximum 之间"
        }
        return null
    }

    private fun validateString(value: String, schema: JSONObject, path: String): String? {
        schema.optInteger("minLength")?.let { if (value.codePointCount(0, value.length) < it) return "$path 长度不能少于 $it" }
        schema.optInteger("maxLength")?.let { if (value.codePointCount(0, value.length) > it) return "$path 长度不能超过 $it" }
        schema.optString("pattern").takeIf { it.isNotBlank() }?.let { pattern ->
            val regex = runCatching { Regex(pattern) }.getOrNull()
                ?: return "$path 的 Schema pattern 无效"
            if (!regex.containsMatchIn(value)) return "$path 不符合 pattern $pattern"
        }
        return null
    }

    private fun validateNumber(value: Number, schema: JSONObject, path: String): String? {
        val number = value.toBigDecimal() ?: return "$path 不是有效数字"
        schema.optBigDecimal("minimum")?.let { if (number < it) return "$path 不能小于 $it" }
        schema.optBigDecimal("maximum")?.let { if (number > it) return "$path 不能大于 $it" }
        schema.optBigDecimal("exclusiveMinimum")?.let { if (number <= it) return "$path 必须大于 $it" }
        schema.optBigDecimal("exclusiveMaximum")?.let { if (number >= it) return "$path 必须小于 $it" }
        schema.optBigDecimal("multipleOf")?.takeIf { it.signum() != 0 }?.let { divisor ->
            if (number.remainder(divisor).compareTo(BigDecimal.ZERO) != 0) return "$path 必须是 $divisor 的倍数"
        }
        return null
    }

    private fun matchesType(value: Any?, declared: Any): Boolean {
        if (declared is JSONArray) {
            return (0 until declared.length()).any { matchesType(value, declared.optString(it)) }
        }
        val type = declared as? String ?: return true
        return when (type) {
            "object" -> value is JSONObject
            "array" -> value is JSONArray
            "string" -> value is String
            "boolean" -> value is Boolean
            "number" -> value is Number
            "integer" -> value is Number && value.toBigDecimal()?.stripTrailingZeros()?.scale()?.let { it <= 0 } == true
            "null" -> isJsonNull(value)
            else -> true
        }
    }

    private fun validateSchema(
        value: Any?,
        schema: Any?,
        root: JSONObject,
        path: String,
        depth: Int,
    ): String? = when (schema) {
        true -> null
        false -> "$path 被 false Schema 拒绝"
        is JSONObject -> validateValue(value, schema, root, path, depth)
        else -> "$path 的 Schema 节点无效"
    }

    private fun resolveReference(root: JSONObject, reference: String): Any? {
        if (!reference.startsWith("#")) return null
        if (reference == "#") return root
        if (!reference.startsWith("#/")) return null
        var current: Any? = root
        for (rawToken in reference.removePrefix("#/").split('/')) {
            val token = rawToken.replace("~1", "/").replace("~0", "~")
            current = when (current) {
                is JSONObject -> if (current.has(token)) current.opt(token) else return null
                is JSONArray -> token.toIntOrNull()?.let { current.opt(it) } ?: return null
                else -> return null
            }
        }
        return current
    }

    private fun jsonEquals(left: Any?, right: Any?): Boolean = canonicalJson(left) == canonicalJson(right)

    private fun canonicalJson(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().sorted().associateWith { canonicalJson(value.opt(it)) }
        is JSONArray -> (0 until value.length()).map { canonicalJson(value.opt(it)) }
        is Number -> value.toBigDecimal()?.stripTrailingZeros()
        else -> value
    }

    private fun Number.toBigDecimal(): BigDecimal? = runCatching { BigDecimal(toString()) }.getOrNull()

    private fun JSONObject.optInteger(name: String): Int? =
        opt(name).takeIf { it is Number }?.let { (it as Number).toInt() }

    private fun JSONObject.optBigDecimal(name: String): BigDecimal? =
        (opt(name) as? Number)?.toBigDecimal()

    private fun describeType(type: Any): String = when (type) {
        is JSONArray -> (0 until type.length()).joinToString(" 或 ") { type.optString(it) }
        else -> type.toString()
    }

    /** 报错时给出实际收到的类型，模型才知道该把 JSON 文本改回真正的数组/对象。 */
    private fun describeValue(value: Any?): String = when (value) {
        is JSONObject -> "object"
        is JSONArray -> "array"
        is String -> "string"
        is Boolean -> "boolean"
        is Number -> "number"
        null, JSONObject.NULL -> "null"
        else -> "unknown"
    }

    private fun isJsonNull(value: Any?): Boolean = value == null || value == JSONObject.NULL

    private companion object {
        const val MAX_SCHEMA_DEPTH = 256
    }
}
