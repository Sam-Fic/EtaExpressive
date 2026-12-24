package io.github.mangi.eta.data.model

/**
 * 识别决策（System One）类型模型。
 *
 * 「判断模型」走 `/v1/systemone` 单次前向的结构化决策协议，不吃 OpenAI Chat
 * Completions，输出也不是自由文本。因此它**不能**沿用对话模型的判定
 * （[ChatCapableModels] 要求 `output_modalities` 含 text），否则远端把输出声明成
 * 结构化结果的决策模型会在选择器里被整批挡掉。
 *
 * 与 [ImageGenerationModels] / [VideoGenerationModels] 同构：只做类型识别，
 * 不做目录过滤——供应商模型列表始终展示远端全量，筛选交给各场景选择器。
 */
internal object DecisionModels {
    fun matches(model: Model): Boolean {
        if (model.supportsImageGeneration || model.supportsVideoGeneration) return false
        if (model.supportsSpeechSynthesis) return false
        val id = model.modelId.lowercase()
        return ID_MARKERS.any { it in id }
    }

    /**
     * 决策模型的 id 标记。
     *
     * `lingdt-decision` 覆盖 4B / 27B / Fast-1.0 全系；`systemone` 覆盖私有部署按
     * 协议名命名的条目。
     */
    private val ID_MARKERS = listOf("lingdt-decision", "systemone")
}
