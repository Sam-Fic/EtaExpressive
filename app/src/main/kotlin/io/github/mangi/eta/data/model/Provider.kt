package io.github.mangi.eta.data.model

import io.github.mangi.eta.data.model.BalanceOption
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

internal object ProviderTypes {
    const val OPENAI_COMPATIBLE = "openai_compatible"
    const val ANTHROPIC = "anthropic"
    const val CUSTOM = "custom"
}

internal object OpenAiEndpointMode {
    const val CHAT_COMPLETIONS = "chat_completions"
    const val RESPONSES = "responses"
}

internal object ProviderSourceTypes {
    const val CUSTOM = "custom"
    const val OPENAI = "openai"
    const val XAI = "xai"
    const val ANTHROPIC = "anthropic"
    const val BAILIAN = "bailian"
    const val DEEPSEEK = "deepseek"
    const val MOONSHOT = "moonshot"
    const val MIMO = "mimo"
    const val MINIMAX = "minimax"
    const val STEPFUN = "stepfun"
    const val SILICONFLOW = "siliconflow"
    const val OPENROUTER = "openrouter"
    /** B 站 Index-Translate 公共翻译服务：OpenAI 兼容，但不支持 function calling。 */
    const val INDEX_TRANSLATE = "index_translate"
    const val DOUBAO_SPEECH = "doubao_speech"
    const val COMPATIBLE_SPEECH = "compatible_speech"
}

@Serializable
sealed interface ProviderSetting {
    val id: String
    val name: String
    val baseUrl: String
    val sourceType: String
    val apiKey: String
    val isEnabled: Boolean
    val isBuiltIn: Boolean
    val sortOrder: Int
    val systemPrompt: String?
    val models: List<Model>
    val customHeaders: List<CustomHeader>
    val customBody: List<CustomBody>
    val createdAt: Long
    val authMode: String
    val responsesStripReasoningStatus: Boolean
        get() = false
    val hostedWebSearchEnabled: Boolean
        get() = false
    val balanceOption: BalanceOption
        get() = BalanceOption()
    val sessionGatewayJson: String
        get() = ""
}

internal fun ProviderSetting.canQueryBalance(): Boolean {
    val option = balanceOption.resolved()
    return option.enabled &&
        option.apiPath.isNotBlank() &&
        option.resultPath.isNotBlank()
}

@Serializable
@SerialName(ProviderTypes.OPENAI_COMPATIBLE)
data class OpenAiCompatibleProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val sourceType: String = ProviderSourceTypes.CUSTOM,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    override val authMode: String = ProviderAuthModes.API_KEY,
    val endpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
    override val responsesStripReasoningStatus: Boolean = false,
    override val hostedWebSearchEnabled: Boolean = false,
    override val balanceOption: BalanceOption = BalanceOption(),
    override val sessionGatewayJson: String = "",
) : ProviderSetting

@Serializable
@SerialName(ProviderTypes.ANTHROPIC)
data class AnthropicProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val sourceType: String = ProviderSourceTypes.CUSTOM,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    override val authMode: String = ProviderAuthModes.API_KEY,
    val anthropicVersion: String = DEFAULT_ANTHROPIC_VERSION,
    override val balanceOption: BalanceOption = BalanceOption(),
    override val sessionGatewayJson: String = "",
) : ProviderSetting {
    companion object {
        const val DEFAULT_ANTHROPIC_VERSION = "2023-06-01"
    }
}

@Serializable
@SerialName(ProviderTypes.CUSTOM)
data class CustomProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val sourceType: String = ProviderSourceTypes.CUSTOM,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    override val authMode: String = ProviderAuthModes.API_KEY,
    val endpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
    override val responsesStripReasoningStatus: Boolean = false,
    override val hostedWebSearchEnabled: Boolean = false,
    override val balanceOption: BalanceOption = BalanceOption(),
    override val sessionGatewayJson: String = "",
) : ProviderSetting

internal val ProviderSetting.runtimeProviderType: String
    get() = when (this) {
        is AnthropicProviderSetting -> ProviderTypes.ANTHROPIC
        is OpenAiCompatibleProviderSetting,
        is CustomProviderSetting -> ProviderTypes.OPENAI_COMPATIBLE
    }

internal val ProviderSetting.typeLabel: String
    get() = when (this) {
        is AnthropicProviderSetting -> "Anthropic Messages"
        is OpenAiCompatibleProviderSetting -> "OpenAI-compatible"
        is CustomProviderSetting -> "Custom OpenAI-compatible"
    }

internal val ProviderSetting.displayApiKeySummary: String
    get() = when {
        apiKey.isBlank() -> "未填写"
        apiKey.length <= 8 -> "*".repeat(apiKey.length)
        else -> "${apiKey.take(4)}${"*".repeat(apiKey.length - 8)}${apiKey.takeLast(4)}"
    }

internal fun ProviderSetting.withModels(models: List<Model>): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(models = models)
        is AnthropicProviderSetting -> copy(models = models)
        is CustomProviderSetting -> copy(models = models)
    }

internal fun ProviderSetting.withSortOrder(sortOrder: Int): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(sortOrder = sortOrder)
        is AnthropicProviderSetting -> copy(sortOrder = sortOrder)
        is CustomProviderSetting -> copy(sortOrder = sortOrder)
    }

internal fun ProviderSetting.withId(id: String): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(id = id)
        is AnthropicProviderSetting -> copy(id = id)
        is CustomProviderSetting -> copy(id = id)
    }

internal fun ProviderSetting.withApiKey(apiKey: String): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(apiKey = apiKey)
        is AnthropicProviderSetting -> copy(apiKey = apiKey)
        is CustomProviderSetting -> copy(apiKey = apiKey)
    }

/**
 * 记住的模型优先；否则优先选能参与对话的模型，再退到任一场景可用的模型，最后按排序取第一个。
 * 目录保持远端全量后，第一条可能是 ASR / embedding，不能直接拿它当默认模型。
 */
internal fun ProviderSetting.selectedOrFirstModel(modelId: String?): Model? {
    val enabled = models.filter { it.isEnabled }
    return enabled.firstOrNull { it.id == modelId }
        ?: enabled.filter { it.supportsChatTurn }.minByOrNull { it.sortOrder }
        ?: enabled.filter { it.isSceneSelectable }.minByOrNull { it.sortOrder }
        ?: enabled.minByOrNull { it.sortOrder }
}