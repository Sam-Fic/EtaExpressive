package io.github.mangi.eta.agent.delegation

import org.json.JSONObject

/**
 * 子代理媒体交付物在最终答复里的可渲染 Markdown。
 *
 * 只接受本应用暂存在 `eta-chat-images` 下的文件，避免把子代理正文里的任意链接
 * 当成交付物；图片与视频都由媒体 runner 生成同一种 Markdown 语法。
 */
internal object SubAgentMediaDelivery {
    private val mediaRoles = setOf("image_generation", "video_generation")
    private val markdownImage = Regex("!\\[[^\\]]*\\]\\(([^)\\s]+)\\)")
    private const val CACHE_MARKER = "/eta-chat-images/"

    fun markdown(text: String): String = if (text.isBlank()) "" else markdownImage
        .findAll(text)
        .map { it.value }
        .filter { CACHE_MARKER in it }
        .distinct()
        .joinToString("\n\n")

    /** 已完成媒体任务的交付 Markdown；旧归档没有 delivery_markdown 时回退解析 result。 */
    fun replyMarkdown(json: JSONObject): String {
        if (json.optString("role") !in mediaRoles || json.optString("status") != "completed") return ""
        return markdown(json.optString("delivery_markdown")).ifBlank { markdown(json.optString("result")) }
    }
}