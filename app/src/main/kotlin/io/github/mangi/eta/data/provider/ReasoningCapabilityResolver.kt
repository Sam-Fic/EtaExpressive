package io.github.mangi.eta.data.provider

import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.ReasoningEffort

/**
 * If a model supports reasoning, expose every thinking level.
 * Catalog rules only decide whether reasoning is available, not which
 * individual levels to check.
 */
internal object ReasoningCapabilityResolver {
    private val allEffortTiers = listOf(
        ReasoningEffort.MINIMAL,
        ReasoningEffort.LOW,
        ReasoningEffort.MEDIUM,
        ReasoningEffort.HIGH,
        ReasoningEffort.XHIGH,
        ReasoningEffort.MAX,
    )

    fun resolve(
        sourceType: String,
        model: Model,
        inferExactCatalogModel: Boolean = false,
    ): ModelReasoningCapabilities? {
        if (model.effectiveReasoning == false) return null
        if (model.reasoningOverride == true) {
            val override = model.reasoningCapabilitiesOverride
            if (override != null && (hasUsableEffortTiers(override) || isToggleOnly(override))) {
                // 用户/供应商声明的 supportedEfforts 必须保留：以前这里用 allReasoningCapabilities()
                // 把档位表替换成全部档位，导致「声明只支持 medium/high」的模型也能选到极高，
                // 发过去被服务商拒绝，随后在同一轮里反复重连、重新思考。
                return override.copy(
                    canDisable = override.canDisable || !override.mandatory,
                    defaultEnabled = true,
                    defaultEffort = override.defaultEffort ?: ReasoningEffort.MEDIUM,
                )
            }
            // 「手动打开支持推理」不等于「丢掉模型声明的档位表」：
            // 没有手写覆盖表时，先用模型/供应商声明（再按 provider 规则收紧），
            // 然后才是官方目录与全档位。
            val declaredFallback = model.reasoningCapabilities
            if (declaredFallback != null && (hasUsableEffortTiers(declaredFallback) || isToggleOnly(declaredFallback) || declaredFallback.mandatory)) {
                return restrictByProvider(
                    declaredFallback.copy(
                        canDisable = declaredFallback.canDisable || !declaredFallback.mandatory,
                        defaultEnabled = true,
                        defaultEffort = declaredFallback.defaultEffort ?: ReasoningEffort.MEDIUM,
                    ),
                    sourceType, model.modelId,
                )
            }
            return restrictByProvider(
                catalogByModelId(model.modelId) ?: allReasoningCapabilities(),
                sourceType, model.modelId,
            )
        }

        val declared = model.reasoningCapabilities
        if (declared != null && (hasUsableEffortTiers(declared) || isToggleOnly(declared) || declared.mandatory)) {
            // 同上：以声明为准。声明里没有的档位不应出现在可选列表里。
            return restrictByProvider(
                declared.copy(
                    canDisable = declared.canDisable || !declared.mandatory,
                    defaultEnabled = true,
                    defaultEffort = declared.defaultEffort ?: ReasoningEffort.MEDIUM,
                ),
                sourceType, model.modelId,
            )
        }

        val catalog = catalogByModelId(model.modelId)
        if (catalog != null) return restrictByProvider(catalog, sourceType, model.modelId)

        if (model.effectiveReasoning == true) {
            return restrictByProvider(allReasoningCapabilities(), sourceType, model.modelId)
        }
        if (inferExactCatalogModel) return null
        return null
    }

    fun automaticCapabilities(
        model: Model,
        sourceType: String = ProviderSourceTypes.CUSTOM,
    ): ModelReasoningCapabilities? = resolve(
        sourceType = sourceType,
        model = model.copy(
            reasoningOverride = null,
            reasoningCapabilitiesOverride = null,
        ),
    )

    fun suggestedCapabilities(
        model: Model,
        sourceType: String = ProviderSourceTypes.CUSTOM,
    ): ModelReasoningCapabilities = automaticCapabilities(model, sourceType)
        ?: resolve(
            sourceType = sourceType,
            model = model.copy(
                reasoning = true,
                reasoningOverride = null,
                reasoningCapabilitiesOverride = null,
            ),
        )
        ?: allReasoningCapabilities()

    fun catalogCapabilities(
        sourceType: String,
        modelId: String,
    ): ModelReasoningCapabilities? = catalogByModelId(modelId)

    internal fun catalogByModelId(modelId: String): ModelReasoningCapabilities? {
        val id = normalizedId(modelId)
        if (id.isEmpty()) return null
        if (!isKnownReasoningModel(id)) return null
        return when {
            hasPrefix(id, "qwen3-7") -> allReasoningCapabilities(
                supportsBudget = true,
                maxBudgetTokens = 262_144,
                defaultEffort = ReasoningEffort.MAX,
            )
            hasPrefix(id, "kimi-k3") -> allReasoningCapabilities(
                canDisable = false,
                mandatory = true,
                defaultEffort = ReasoningEffort.MAX,
            )
            else -> allReasoningCapabilities()
        }
    }

    private fun isKnownReasoningModel(id: String): Boolean = when {
        hasPrefix(id, "gpt-5") || hasPrefix(id, "o1") || hasPrefix(id, "o3") || hasPrefix(id, "o4") -> true
        hasPrefix(id, "claude-") -> true
        hasPrefix(id, "deepseek") -> true
        hasPrefix(id, "kimi-") -> true
        hasPrefix(id, "qwen3-") -> true
        containsToken(id, "mimo") || containsToken(id, "agnes") -> true
        containsToken(id, "seed-") || containsToken(id, "bytedance-seed") -> true
        containsToken(id, "minimax") -> true
        hasPrefix(id, "step-") -> true
        containsToken(id, "grok") &&
            "non-reasoning" !in id &&
            !hasPrefix(id, "grok-build") &&
            !hasPrefix(id, "grok-stt") &&
            !hasPrefix(id, "grok-tts") -> true
        else -> false
    }

    /**
     * 自动模式下的「provider 规则」收紧：没有声明、也没命中官方目录时，
     * 按 ProviderReasoning 里实际会拒绝/夹取档位的规则给出可选档位。
     * 返回 null 表示不限制。
     */
    internal fun providerSupportedEfforts(
        sourceType: String,
        modelId: String,
    ): List<ReasoningEffort>? {
        val id = normalizedId(modelId)
        if (id.isEmpty()) return null
        val toggleOnly = sourceType == ProviderSourceTypes.MINIMAX ||
            hasPrefix(id, "kimi-k2-5") || hasPrefix(id, "kimi-k2-6") ||
            hasPrefix(id, "kimi-k2-7-code") ||
            containsToken(id, "minimax")
        if (toggleOnly) return emptyList()
        if (sourceType == ProviderSourceTypes.STEPFUN || containsToken(id, "stepfun")) {
            return listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH)
        }
        if (sourceType == ProviderSourceTypes.MIMO || hasPrefix(id, "mimo")) {
            return listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH)
        }
        val tiers = allEffortTiers.toMutableList()
        if (sourceType == ProviderSourceTypes.ANTHROPIC || containsToken(id, "claude")) {
            tiers.remove(ReasoningEffort.MINIMAL)
        }
        if (sourceType == ProviderSourceTypes.DEEPSEEK || containsToken(id, "deepseek")) {
            tiers.remove(ReasoningEffort.MINIMAL)
        }
        if (hasPrefix(id, "qwen3-7")) {
            tiers.remove(ReasoningEffort.MINIMAL)
        }
        return tiers
    }

    private fun restrictByProvider(
        capabilities: ModelReasoningCapabilities,
        sourceType: String,
        modelId: String,
    ): ModelReasoningCapabilities {
        val allowed = providerSupportedEfforts(sourceType, modelId) ?: return capabilities
        val current = capabilities.supportedEfforts.filter { it != ReasoningEffort.OFF && it != ReasoningEffort.DEFAULT }
        val filtered = if (allowed.isEmpty()) {
            emptyList()
        } else {
            // 显式声明/目录给出的档位与 provider 规则取交集，但不因交集为空就抹掉全部。
            current.filter { it in allowed }.ifEmpty { current }
        }
        if (filtered == current) return capabilities
        val default = capabilities.defaultEffort?.takeIf { it in filtered } ?: filtered.firstOrNull()
        return capabilities.copy(supportedEfforts = filtered, defaultEffort = default)
    }

    private fun allReasoningCapabilities(
        canDisable: Boolean = true,
        mandatory: Boolean = false,
        supportsBudget: Boolean = false,
        maxBudgetTokens: Int? = null,
        defaultEffort: ReasoningEffort? = ReasoningEffort.MEDIUM,
    ) = ModelReasoningCapabilities(
        supportedEfforts = allEffortTiers,
        defaultEffort = defaultEffort,
        defaultEnabled = true,
        mandatory = mandatory,
        canDisable = canDisable,
        supportsBudget = supportsBudget,
        maxBudgetTokens = maxBudgetTokens,
    )

    private fun hasUsableEffortTiers(capabilities: ModelReasoningCapabilities): Boolean =
        capabilities.supportedEfforts.any {
            it != ReasoningEffort.OFF && it != ReasoningEffort.DEFAULT
        } || capabilities.supportsBudget

    private fun isToggleOnly(capabilities: ModelReasoningCapabilities?): Boolean =
        capabilities != null &&
            !capabilities.mandatory &&
            capabilities.canDisable &&
            capabilities.supportedEfforts.isEmpty() &&
            !capabilities.supportsBudget

    internal fun modelIdMatchesPrefix(modelId: String, prefix: String): Boolean =
        hasPrefix(normalizedId(modelId), prefix)

    internal fun modelIdContains(modelId: String, token: String): Boolean =
        containsToken(normalizedId(modelId), token)

    private fun normalizedId(modelId: String): String =
        modelId.trim().lowercase()
            .substringAfterLast('/')
            .replace('.', '-')
            .trim()

    private fun hasPrefix(normalizedId: String, prefix: String): Boolean {
        val needle = prefix.lowercase().replace('.', '-')
        return normalizedId.startsWith(needle)
    }

    private fun containsToken(normalizedId: String, token: String): Boolean {
        val needle = token.lowercase().replace('.', '-')
        return normalizedId.contains(needle)
    }
}