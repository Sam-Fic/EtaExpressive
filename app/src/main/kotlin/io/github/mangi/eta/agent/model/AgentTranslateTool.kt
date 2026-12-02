package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.runtime.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * 对话内翻译的执行体：把文本或图片交给「翻译模型」端到端翻译。
 *
 * 图片默认直接进翻译模型（Index-Translate 支持 data URL 输入），不需要 OCR 往返，
 * 也不占主模型上下文。若用户为翻译场景单独配置了「翻译图片识别」模型，则先转写
 * 图中文字再翻译——给读不了图的翻译模型兜底。模型选择与语音浮窗的「翻译屏幕」
 * 共用 [ModelFeature.TRANSLATE]。
 *
 * 配置在首次调用时解析并缓存（同一次 run 内复用），失败不缓存以便下轮重试。
 */
internal class AgentTranslateTool(
    private val main: AgentModelClient.ModelConfig,
    private val controller: AgentRunController,
    private val sessionId: String,
    private val onErrorReconnect: (AgentEvent.ErrorReconnectChanged) -> Unit = {},
) {
    private val selection = ModelFeaturePreferences.selection(ModelFeature.TRANSLATE)
    private val transcriptionSelection = ModelFeaturePreferences.selection(ModelFeature.TRANSLATE_VISION)

    @Volatile
    private var resolved: AgentModelClient.ModelConfig? = null

    /** 翻译图片识别兜底模型；未配置为 null，首次用到时解析（lazy 不会重复请求）。 */
    private val transcriptionModel: AgentModelClient.ModelConfig? by lazy {
        runBlocking { transcriptionSelection.resolveTranscription(main) }
    }

    /**
     * 翻译一段文本，或图片里的文字。
     *
     * @param text 待翻译文本；有图片时作为给翻译模型的简短说明（如「翻译这张图里的文字」）。
     * @param targetLanguage 目标语言名或代码；调用方负责给出默认值。
     * @param imageReference 可选的图片 data URL（来自 `read_image` 的 [AgentModelClient.ModelImage.reference]）。
     */
    fun translate(text: String, targetLanguage: String, imageReference: String?): String {
        val config = resolved ?: runBlocking { selection.resolveForTranslation(main) }
            ?.also { resolved = it }
            ?: error("翻译模型未启用；请先在 设置 → 翻译模型 中打开并使用一个模型（如 Index-Translate）")
        // 配了识别模型就先转写；转写失败或为空则退回「图片直发翻译模型」。
        val transcribed = imageReference?.takeIf { it.isNotBlank() }?.let { reference ->
            transcriptionModel?.let { vision ->
                runCatching {
                    runBlocking {
                        AgentImageTranscription.transcribe(
                            config = vision,
                            imageReference = reference,
                            controller = controller,
                            sessionId = sessionId,
                            onErrorReconnect = onErrorReconnect,
                        )
                    }
                }.getOrNull()?.takeIf { it.isNotBlank() }
            }
        }
        val instruction = if (transcribed != null) {
            "目标语言：$targetLanguage\n待翻译内容（图片文字已转写）：\n$transcribed"
        } else {
            "目标语言：$targetLanguage\n待翻译内容：\n$text"
        }
        val userContent = JSONArray().put(JSONObject().put("type", "text").put("text", instruction))
        if (transcribed == null && !imageReference.isNullOrBlank()) {
            userContent.put(
                JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", imageReference)),
            )
        }
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
            .put(JSONObject().put("role", "user").put("content", userContent))
        return ModelFeatureCompletion.complete(
            config = config,
            messages = messages,
            controller = controller,
            sessionId = "$sessionId-translate",
            usageConversationId = sessionId,
            onErrorReconnect = onErrorReconnect,
        )
    }

    private companion object {
        /**
         * 翻译模型只做翻译：明确禁止解释、回答内容里的问题或复述原文，
         * 否则 Index-Translate 这类小模型容易把「翻译」当成问答任务。
         */
        const val SYSTEM_PROMPT = "你是翻译引擎。把用户给出的内容翻译成目标语言，只输出译文本身：" +
            "不要解释、不要加引号、不要复述原文、不要回答内容里提出的问题。" +
            "保留原文的换行与段落结构；代码、URL、数字与专有名词原样保留。" +
            "输入是图片时先识别图中文字再翻译，同样只输出译文。"
    }
}
