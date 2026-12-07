package io.github.mangi.eta.agent.model

import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.data.repository.ProviderRepository

internal enum class ModelFeature(val key: String) {
    VISION("agent_auxiliary_vision"),
    TITLE("agent_title_model"),

    /** 翻译专用模型：屏幕翻译与对话内 translate 工具共用（Index-Translate 端到端图片翻译）。 */
    TRANSLATE("agent_translate_model"),

    /** 翻译图片识别：翻译模型读不了图时，先把图中文字逐字转写，再交给翻译模型。 */
    TRANSLATE_VISION("agent_translate_vision_model"),
}

/** Store references only; credentials remain in the provider repository. */
internal data class ModelFeatureSelection(val custom: Boolean, val providerId: String, val modelId: String) {
    suspend fun resolve(generationRole: String? = null): AgentModelClient.ModelConfig? {
        if (providerId.isBlank() || modelId.isBlank()) return null
        val provider = ProviderRepository.providerById(providerId)?.takeIf { it.isEnabled } ?: return null
        val model = provider.models.firstOrNull { it.id == modelId && it.isEnabled } ?: return null
        if (model.supportsSpeechSynthesis) return null
        val compatible = when (generationRole) {
            "image_generation" -> model.supportsImageGeneration
            "video_generation" -> model.supportsVideoGeneration
            // 辅助功能都走文本对话；目录全量后必须排除 ASR / embedding 等条目。
            null -> model.supportsChatTurn
            else -> false
        }
        if (!compatible) return null
        return RuntimeConfigRepository.configForProviderAndModel(providerId, modelId, assistant = null)
    }

    /**
     * 解析功能模型，并把重连策略对齐主会话。
     *
     * 辅助请求（视觉、翻译）不该改变用户在主会话里选的重连策略；视觉与翻译两处
     * 原本各写一遍 `copy(errorReconnectPolicy = …)`，统一收敛到这里。
     */
    suspend fun resolveFollowing(main: AgentModelClient.ModelConfig): AgentModelClient.ModelConfig? =
        resolve()?.copy(errorReconnectPolicy = main.errorReconnectPolicy)

    /**
     * 解析翻译模型，并按「支持视觉」处理；页内开关关闭时返回 null（回退主模型）。
     *
     * 端到端翻译必须收到原图，但 Index-Translate 的 `/v1/models` 把 vision 标成 false
     * （实测图片输入可用）。若沿用该值：主链路会按纯文本剥离截图，或把截图交给
     * 辅助视觉转述成文字，翻译模型就拿不到原文。视觉与翻译两个入口共用这一处修正。
     */
    suspend fun resolveForTranslation(main: AgentModelClient.ModelConfig): AgentModelClient.ModelConfig? =
        if (!custom) null else resolveFollowing(main)?.copy(supportsVision = true)

    /**
     * 解析「翻译图片识别」兜底模型；开关关闭或未配置时返回 null（图片直接发给翻译模型）。
     *
     * 与 [resolveForTranslation] 一样按支持视觉处理：这个模型唯一的工作就是读图，
     * 是否被 `/v1/models` 正确标注不应影响它能否被用起来。
     */
    suspend fun resolveTranscription(main: AgentModelClient.ModelConfig): AgentModelClient.ModelConfig? =
        if (!custom) null else resolveFollowing(main)?.copy(supportsVision = true)
}

internal object ModelFeaturePreferences {
    /** 标题是否随每轮对话刷新。与 "_custom" 同风格用字符串存：Prefs.isEnabled 对新 key 默认 true，会误开。 */
    private const val TITLE_FOLLOW_KEY = "agent_title_model_follow"

    /** 手动改过标题的会话 id（换行分隔）。持久化后，重启也不会被自动标题覆盖。 */
    private const val MANUAL_TITLE_CONVERSATIONS_KEY = "agent_title_manual_conversations"
    private const val MANUAL_TITLE_LIMIT = 500

    fun selection(feature: ModelFeature) = ModelFeatureSelection(
        Prefs.getString("${feature.key}_custom") == "true",
        Prefs.getString("${feature.key}_provider"),
        Prefs.getString("${feature.key}_model"),
    )
    fun save(feature: ModelFeature, selection: ModelFeatureSelection) {
        Prefs.putString("${feature.key}_provider", selection.providerId)
        Prefs.putString("${feature.key}_model", selection.modelId)
        Prefs.putString("${feature.key}_custom", selection.custom.toString())
    }
    fun visionEnabled() = selection(ModelFeature.VISION).custom

    fun titleFollowsConversation(): Boolean = Prefs.getString(TITLE_FOLLOW_KEY) == "true"

    fun saveTitleFollowsConversation(enabled: Boolean) {
        Prefs.putString(TITLE_FOLLOW_KEY, enabled.toString())
    }

    fun manuallyRenamedConversations(): Set<String> =
        Prefs.getString(MANUAL_TITLE_CONVERSATIONS_KEY)
            .split('\n')
            .filter { it.isNotBlank() }
            .toSet()

    fun markManuallyRenamed(conversationId: String) {
        if (conversationId.isBlank()) return
        // 已存在时保持原顺序，只追加，避免每次改名重写整串。
        val current = manuallyRenamedConversations()
        if (conversationId in current) return
        val next = (current + conversationId).toList().takeLast(MANUAL_TITLE_LIMIT)
        Prefs.putString(MANUAL_TITLE_CONVERSATIONS_KEY, next.joinToString("\n"))
    }

    fun forgetManuallyRenamed(conversationId: String) {
        val current = manuallyRenamedConversations()
        if (conversationId !in current) return
        Prefs.putString(MANUAL_TITLE_CONVERSATIONS_KEY, (current - conversationId).joinToString("\n"))
    }
}
