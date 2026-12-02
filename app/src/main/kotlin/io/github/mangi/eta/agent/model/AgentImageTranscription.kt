package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.runtime.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject

/**
 * 翻译图片识别兜底：把图片里的文字逐字转写出来。
 *
 * 翻译模型不一定能直接读图（Index-Translate 的 `/v1/models` 也把 vision 标成 false），
 * 用户可以为翻译场景单独指定一个视觉模型：先转写原文，再让翻译模型只处理文本。
 *
 * 与 [AuxiliaryVision] 的区别是输出必须是原文，不能像观察器那样改写、省略或补充
 * 图片里没有的内容——翻译失真多半就丢在这一步。
 */
internal object AgentImageTranscription {

    private const val SYSTEM_PROMPT = "你是图片文字转写器。逐字转写图片中的全部文字，" +
        "保持原有换行与段落顺序；不要翻译、不要解释、不要总结、不要补充图片里没有的内容。" +
        "代码、URL、数字与专有名词原样保留；图片里没有可识别文字时只输出空字符串。"

    suspend fun transcribe(
        config: AgentModelClient.ModelConfig,
        imageReference: String,
        controller: AgentRunController,
        sessionId: String,
        onErrorReconnect: (AgentEvent.ErrorReconnectChanged) -> Unit = {},
    ): String {
        val userContent = JSONArray()
            .put(JSONObject().put("type", "text").put("text", "转写这张图片里的文字。"))
            .put(
                JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", imageReference)),
            )
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
            .put(JSONObject().put("role", "user").put("content", userContent))
        return ModelFeatureCompletion.complete(
            config = config.copy(supportsVision = true),
            messages = messages,
            controller = controller,
            sessionId = "$sessionId-transcribe",
            usageConversationId = sessionId,
            onErrorReconnect = onErrorReconnect,
        )
    }
}
