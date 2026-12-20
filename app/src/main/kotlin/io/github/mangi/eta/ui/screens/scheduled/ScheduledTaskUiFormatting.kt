package io.github.mangi.eta.ui.screens.scheduled

import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskMisfirePolicy
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 定时任务与 DOT 主动规划 UI 文案格式化纯函数。 */
internal object ScheduledTaskUiFormatting {
    private val dateTimeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    fun triggerKindLabel(kind: ScheduledTaskTriggerKind): String = when (kind) {
        ScheduledTaskTriggerKind.ONCE -> "一次性"
        ScheduledTaskTriggerKind.DAILY -> "每天"
        ScheduledTaskTriggerKind.WEEKDAYS -> "工作日"
        ScheduledTaskTriggerKind.WEEKLY -> "每周指定日"
        ScheduledTaskTriggerKind.INTERVAL -> "固定间隔"
        ScheduledTaskTriggerKind.CRON -> "Cron 表达式"
    }

    fun deliveryModeLabel(mode: ScheduledTaskDeliveryMode): String = when (mode) {
        ScheduledTaskDeliveryMode.ALWAYS -> "每次完成后通知"
        ScheduledTaskDeliveryMode.ON_CHANGE -> "仅发现变化时通知"
        ScheduledTaskDeliveryMode.SILENT -> "静默归档"
    }

    fun deliveryModeSummary(mode: ScheduledTaskDeliveryMode): String = when (mode) {
        ScheduledTaskDeliveryMode.ALWAYS -> "适合早报、晚报与定时提醒"
        ScheduledTaskDeliveryMode.ON_CHANGE -> "适合动态心跳与巡检，无变化不打扰"
        ScheduledTaskDeliveryMode.SILENT -> "仅后台执行记录，失败仍会告警"
    }

    fun sessionModeLabel(mode: ScheduledTaskSessionMode): String = when (mode) {
        ScheduledTaskSessionMode.DEDICATED -> "固定「日程伙伴」会话"
        ScheduledTaskSessionMode.ISOLATED -> "每次独立执行"
    }

    fun sessionModeSummary(mode: ScheduledTaskSessionMode): String = when (mode) {
        ScheduledTaskSessionMode.DEDICATED -> "写入同一条连续对话，点开可接续聊"
        ScheduledTaskSessionMode.ISOLATED -> "不写入固定伴侣会话，仅保留运行记录"
    }

    fun misfirePolicyLabel(policy: ScheduledTaskMisfirePolicy): String = when (policy) {
        ScheduledTaskMisfirePolicy.RUN_ONCE_WITHIN_WINDOW -> "窗口内补跑一次"
        ScheduledTaskMisfirePolicy.SKIP -> "错过即跳过"
    }

    fun misfirePolicySummary(policy: ScheduledTaskMisfirePolicy): String = when (policy) {
        ScheduledTaskMisfirePolicy.RUN_ONCE_WITHIN_WINDOW -> "设备休眠错过后，在补跑窗口内最多补发一次"
        ScheduledTaskMisfirePolicy.SKIP -> "错过预定时间后直接等待下一轮"
    }

    fun runStatusLabel(status: ScheduledTaskRunStatus?): String = when (status) {
        ScheduledTaskRunStatus.RUNNING -> "运行中"
        ScheduledTaskRunStatus.DELIVERED -> "已送达"
        ScheduledTaskRunStatus.NO_CHANGE -> "无变化（静默）"
        ScheduledTaskRunStatus.SKIPPED -> "已跳过"
        ScheduledTaskRunStatus.FAILED -> "失败"
        ScheduledTaskRunStatus.TIMEOUT -> "超时"
        ScheduledTaskRunStatus.CANCELLED -> "已停止"
        null -> "尚未运行"
    }

    fun triggerSourceLabel(source: ScheduledTaskTriggerSource): String = when (source) {
        ScheduledTaskTriggerSource.SCHEDULE -> "准点触发"
        ScheduledTaskTriggerSource.MANUAL -> "手动试跑"
        ScheduledTaskTriggerSource.MISFIRE_CATCHUP -> "延迟补跑"
    }

    fun formatTimestamp(epochMs: Long?): String {
        if (epochMs == null || epochMs <= 0L) return "—"
        return synchronized(dateTimeFormat) { dateTimeFormat.format(Date(epochMs)) }
    }

    fun formatDuration(durationMs: Long?): String {
        if (durationMs == null) return "—"
        val seconds = durationMs / 1000L
        return if (seconds < 60L) "${seconds}秒" else "${seconds / 60L}分${seconds % 60L}秒"
    }

    fun taskRowSummary(task: ScheduledTask, running: Boolean, nowMs: Long): String {
        val schedule = ScheduledTaskScheduleCalculator.describeSchedule(task.schedule)
        if (running) return "$schedule · 运行中"
        if (!task.enabled) {
            return task.autoDisabledReason?.takeIf { it.isNotBlank() } ?: "$schedule · 已停用"
        }
        val next = ScheduledTaskScheduleCalculator.formatNextRunLabel(task.nextRunAt, nowMs)
        return "$schedule · 下次 $next"
    }
}
