package io.github.mangi.eta.data.model

import androidx.annotation.StringRes
import io.github.mangi.eta.R
import kotlinx.serialization.SerialName
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

@Serializable(with = ReasoningEffortSerializer::class)
enum class ReasoningEffort(
    val wireValue: String,
    @StringRes val labelRes: Int,
    internal val rank: Int,
) {
    @SerialName("off")
    OFF("off", R.string.effort_off, 0),

    @SerialName("default")
    DEFAULT("default", R.string.effort_auto, 1),

    @SerialName("minimal")
    MINIMAL("minimal", R.string.effort_minimal, 2),

    @SerialName("low")
    LOW("low", R.string.effort_low, 3),

    @SerialName("medium")
    MEDIUM("medium", R.string.effort_medium, 4),

    @SerialName("high")
    HIGH("high", R.string.effort_high, 5),

    @SerialName("xhigh")
    XHIGH("xhigh", R.string.effort_xhigh, 6),

    @SerialName("max")
    MAX("max", R.string.effort_max, 7),
    ;

    val enablesReasoning: Boolean
        get() = this != OFF

    companion object {
        fun fromWireValue(value: String?): ReasoningEffort? {
            val normalized = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == normalized }
                ?: when (normalized) {
                    "none" -> OFF
                    "x-high", "extra_high", "extra-high" -> XHIGH
                    else -> null
                }
        }

        fun fromLegacy(thinkingEnabled: Boolean): ReasoningEffort =
            if (thinkingEnabled) DEFAULT else OFF
    }
}

object ReasoningEffortSerializer : KSerializer<ReasoningEffort> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("ReasoningEffort", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: ReasoningEffort) {
        encoder.encodeString(value.wireValue)
    }

    override fun deserialize(decoder: Decoder): ReasoningEffort =
        ReasoningEffort.fromWireValue(decoder.decodeString()) ?: ReasoningEffort.DEFAULT
}

@Serializable
data class ModelReasoningCapabilities(
    val supportedEfforts: List<ReasoningEffort> = emptyList(),
    val defaultEffort: ReasoningEffort? = null,
    val defaultEnabled: Boolean? = null,
    val mandatory: Boolean = false,
    val canDisable: Boolean = false,
    val supportsBudget: Boolean = false,
    val maxBudgetTokens: Int? = null,
    val supportsMaxTokens: Boolean? = null,
) {
    val selectableEfforts: List<ReasoningEffort>
        get() = buildList {
            if (canDisable && !mandatory) add(ReasoningEffort.OFF)
            // 「自动」= 不指定档位，由服务商自己决定。
            // 只要模型带了能力表就提供（哪怕 supportedEfforts 为空）：
            // 自定义 provider（能力表为空）也需要这一档，否则用户看不到「自动」。
            // 之前担心 normalize(OFF) 落到 DEFAULT，已由下方 OFF 分支显式排除 DEFAULT 解决。
            add(ReasoningEffort.DEFAULT)
            supportedEfforts
                .asSequence()
                .filter { it != ReasoningEffort.OFF && it != ReasoningEffort.DEFAULT }
                .distinct()
                .sortedBy(ReasoningEffort::rank)
                .forEach(::add)
        }

    fun normalize(requested: ReasoningEffort): ReasoningEffort {
        // DEFAULT 表示沿用提供商默认档位，不能被“允许关闭”误归一化成 OFF。
        if (requested == ReasoningEffort.DEFAULT) return ReasoningEffort.DEFAULT
        val selectable = selectableEfforts
        if (requested in selectable) return requested
        // 自动档单独处理：它是「不指定档位」，不是「关闭推理」，不能落到 OFF。
        // 但若该模型压根不支持推理（selectable 里没有 DEFAULT），回到上游语义。
        if (requested == ReasoningEffort.DEFAULT) {
            val providerDefault = defaultEffort?.takeIf { it in selectable }
            if (providerDefault != null) return providerDefault
            if (ReasoningEffort.DEFAULT in selectable) return ReasoningEffort.DEFAULT
            return if (mandatory) ReasoningEffort.DEFAULT else ReasoningEffort.OFF
        }
        if (requested == ReasoningEffort.OFF) {
            return when {
                canDisable && !mandatory -> ReasoningEffort.OFF
                supportedEfforts.isEmpty() && mandatory -> ReasoningEffort.DEFAULT
                // 不能关闭时回落到「最低档」，而不是新加的自动档：保持与上游一致的收敛语义。
                else -> selectable.firstOrNull { it != ReasoningEffort.OFF && it != ReasoningEffort.DEFAULT }
                    ?: ReasoningEffort.DEFAULT
            }
        }
        return selectable
            .filter { it != ReasoningEffort.OFF && it.rank <= requested.rank }
            .maxByOrNull(ReasoningEffort::rank)
            ?: selectable.firstOrNull { it != ReasoningEffort.OFF }
            ?: if (mandatory) ReasoningEffort.DEFAULT else ReasoningEffort.OFF
    }
}
