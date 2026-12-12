package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

@Serializable
data class Model(
    val id: String,
    val modelId: String,
    val displayName: String,
    val ownedBy: String? = null,
    val isEnabled: Boolean = true,
    val isBuiltIn: Boolean = false,
    val sortOrder: Int = 0,
    val contextWindow: Int? = null,
    val contextWindowOverride: Int? = null,
    val inputModalities: List<String> = listOf(TEXT_MODALITY),
    val outputModalities: List<String> = listOf(TEXT_MODALITY),
    val attachment: Boolean? = null,
    /** User override, independent of provider metadata. */
    val visionOverride: Boolean? = null,
    val toolCall: Boolean? = null,
    val reasoning: Boolean? = null,
    val reasoningCapabilities: ModelReasoningCapabilities? = null,
    val reasoningOverride: Boolean? = null,
    val reasoningCapabilitiesOverride: ModelReasoningCapabilities? = null,
    val preferredReasoningEffort: ReasoningEffort? = null,
    val structuredOutput: Boolean? = null,
    val supportsTemperature: Boolean? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
    val source: ModelSource = ModelSource.MANUAL,
    val createdAt: Long = System.currentTimeMillis()
) {
    val effectiveContextWindow: Int?
        get() = contextWindowOverride ?: contextWindow

    val effectiveReasoning: Boolean?
        get() = reasoningOverride ?: reasoning

    val effectiveReasoningCapabilities: ModelReasoningCapabilities?
        get() = when (reasoningOverride) {
            false -> null
            true -> reasoningCapabilitiesOverride ?: ModelReasoningCapabilities()
            null -> reasoningCapabilities
        }

    val supportsVision: Boolean
        get() = visionOverride ?: attachment ?: VisionChatModels.matches(this)

    val supportsVideo: Boolean
        get() = inputModalities.any { it.equals(VIDEO_MODALITY, ignoreCase = true) }

    val supportsImageGeneration: Boolean
        get() = ImageGenerationModels.matches(this)

    val supportsVideoGeneration: Boolean
        get() = VideoGenerationModels.matches(this)

    val supportsSpeechSynthesis: Boolean
        get() = SpeechSynthesisModels.matches(this)

    val supportsTools: Boolean
        get() = toolCall == true

    /** 可参与 Agent 文本对话循环：排除 ASR / TTS / embedding 以及生图、生视频专用模型。 */
    val supportsChatTurn: Boolean
        get() = ChatCapableModels.matches(this) &&
            !supportsImageGeneration &&
            !supportsVideoGeneration &&
            !supportsSpeechSynthesis

    /** 主聊天发送路径可用：文本对话、生图、生视频。语音合成走朗读设置，不算。 */
    val isComposerUsable: Boolean
        get() = supportsChatTurn || supportsImageGeneration || supportsVideoGeneration

    /**
     * 任一场景可选中：对话、生图、生视频、语音合成。
     *
     * 供应商模型列表展示远端全量条目，各场景选择器用本属性过滤；
     * ASR、embedding、rerank 等没有发送路径的条目只留在供应商目录里。
     */
    val isSceneSelectable: Boolean
        get() = isComposerUsable || supportsSpeechSynthesis

    /**
     * 自动导入的条目在当前远端目录里已经不存在。
     *
     * 远端目录收缩时不再删除本地行（用户可能仍在使用），只把来源改成
     * [ModelSource.REMOTE_STALE] 并在管理页标注；远端重新返回时由同步恢复成
     * [ModelSource.REMOTE]。
     */
    val isRemoteMissing: Boolean
        get() = source == ModelSource.REMOTE_STALE

    /** 决策（System One）类型模型：判断模型选择器的候选来源。 */
    val isDecisionModel: Boolean
        get() = DecisionModels.matches(this)

    val supportsReasoning: Boolean
        get() = effectiveReasoning == true

    companion object {
        const val TEXT_MODALITY = "text"
        const val IMAGE_MODALITY = "image"
        const val VIDEO_MODALITY = "video"
        const val AUDIO_MODALITY = "audio"
    }
}

@Serializable
enum class ModelSource {
    MANUAL,
    REMOTE,

    /**
     * 曾由远端目录自动导入，但当前远端目录不再返回它。
     *
     * 复用 `source` 列表达「远端缺失」是为了不新增 Room 列：`source` 已是 TEXT，
     * `ProviderModelEntity.toDomain()` 用 `valueOf` + `runCatching` 解析，加枚举值
     * 零迁移；新列则要升 schema 版本、补迁移与 schema json。
     */
    REMOTE_STALE,
    CATALOG,
}
