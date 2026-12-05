package io.github.mangi.eta.ui.app

/** 一轮对话耗时的展示上限：设备时钟回拨或进程超长挂起时不产生荒谬数字。 */
internal const val MAX_TURN_DURATION_MS = 24L * 60L * 60L * 1000L

/**
 * 只用「完成墙钟 − 发送墙钟」计算本轮耗时。
 *
 * 任一端缺失、非正数或时钟倒流都返回 null（宁可不显示，也不伪造 0）；
 * 超过 [MAX_TURN_DURATION_MS] 按上限收敛。
 */
internal fun turnDurationMs(startedAtMillis: Long?, finishedAtMillis: Long?): Long? {
    if (startedAtMillis == null || startedAtMillis <= 0L) return null
    if (finishedAtMillis == null || finishedAtMillis <= 0L) return null
    if (finishedAtMillis < startedAtMillis) return null
    return (finishedAtMillis - startedAtMillis).coerceAtMost(MAX_TURN_DURATION_MS)
}