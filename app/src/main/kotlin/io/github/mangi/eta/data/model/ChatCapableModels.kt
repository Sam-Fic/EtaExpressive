package io.github.mangi.eta.data.model

/**
 * 识别能参与 Agent 文本对话循环的模型。
 *
 * OpenAI 兼容平台的 /models 会混入语音识别、语音合成、图像/视频生成、
 * embedding、rerank 等非对话模型（例如阿里百炼一次返回数百个）。这些模型
 * 无法参与文本工具调用循环，按输出模态与 id 命名特征判定。
 *
 * 供应商模型列表本身不做这层过滤，只在对话/文本类场景的选择器里用，
 * 与 [Model.isSceneSelectable] 一起构成「目录全量、场景筛选」的边界。
 */
internal object ChatCapableModels {
    fun matches(model: Model): Boolean {
        if (model.outputModalities.isNotEmpty() &&
            model.outputModalities.none { it.equals(Model.TEXT_MODALITY, ignoreCase = true) }
        ) {
            return false
        }
        val id = model.modelId.lowercase()
        return ID_MARKERS.none { it in id }
    }

    private val ID_MARKERS = listOf(
        // 语音识别
        "asr", "whisper", "paraformer", "sensevoice", "gummy",
        // 语音合成与声音模型
        "tts", "speech", "voice", "cosyvoice", "sambert",
        // 向量与排序
        "embedding", "rerank",
        // 图像生成与理解外的图像专用模型
        "image", "dall-e", "flux", "stable-diffusion", "wanx", "hidream",
        // 视频生成
        "video", "veo-",
        // 其他非对话专用模型
        "ocr", "music", "moderation",
    )
}