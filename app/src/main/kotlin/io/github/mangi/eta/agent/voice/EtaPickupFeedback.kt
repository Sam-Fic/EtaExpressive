// 屏幕取码反馈的素材整理：纯本地识别收尾时采集，点「识别有误」时一次性消费。
// 只保留在内存，不写盘；提示词模板仍走 strings（三语同步）。

package io.github.mangi.eta.agent.voice

/** 一次屏幕取码结果的反馈素材；截图是入口 data URL，用完即释放。 */
internal data class EtaPickupFeedback(
    val cardId: String,
    val recognizedLines: List<String>,
    val rawText: String?,
    val screenshotReference: String?,
)

/** 与设置页反馈同一口径的原文上限，避免把浮窗会话撑爆。 */
internal const val PICKUP_FEEDBACK_MAX_RAW_TEXT = 2000

/** 每条识别结果一行；没有结果时用本地化的「未识别到取码」占位。 */
internal fun formatPickupFeedbackResults(lines: List<String>, noneLabel: String): String =
    if (lines.isEmpty()) noneLabel else lines.joinToString("\n") { "- $it" }

/** OCR 原文：空则给出占位（未识别时只能看截图），超长截断。 */
internal fun pickupFeedbackRawText(raw: String?, noneLabel: String): String {
    val compact = raw?.trim().orEmpty()
    if (compact.isEmpty()) return noneLabel
    return if (compact.length <= PICKUP_FEEDBACK_MAX_RAW_TEXT) {
        compact
    } else {
        compact.take(PICKUP_FEEDBACK_MAX_RAW_TEXT) + "…"
    }
}