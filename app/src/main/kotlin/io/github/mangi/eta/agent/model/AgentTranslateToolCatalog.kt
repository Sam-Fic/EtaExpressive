package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 对话内翻译工具：把文本或图片交给「翻译模型」（Index-Translate 等）端到端翻译。
 *
 * 与 `read_image` + 主模型自行翻译的区别：翻译模型直接读图里的文字并输出译文，
 * 不需要 OCR，也不占主模型的上下文。模型选择复用 [ModelFeature.TRANSLATE]，
 * 与语音浮窗的「翻译屏幕」共用同一份配置。
 *
 * 这是常驻工具（[AgentToolGroups.BASIC_GROUP]），schema 每轮都要付 token，
 * 因此描述压到最短：参数语义靠名字与必填项自明，细节留给执行侧的错误提示。
 */
internal object AgentTranslateToolCatalog {
    const val NAME = "translate"

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = NAME,
                description = "Translate text or text in an image/screenshot with the translation model. " +
                    "Returns the translation only.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("text", JSONObject().put("type", "string").put("description", "Text to translate."))
                            .put(
                                "path",
                                JSONObject().put("type", "string")
                                    .put("description", "Optional image path or content URI to translate."),
                            )
                            .put(
                                "target_language",
                                JSONObject().put("type", "string")
                                    .put("description", "Target language, e.g. Chinese, English, ja."),
                            ),
                    )
                    .put("required", JSONArray().put("text")),
            ),
        )
    }
}
