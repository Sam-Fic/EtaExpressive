package io.github.mangi.eta.agent.scheduler

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.live.AgentCompletionNotifier
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.ui.MainActivity

/**
 * 定时任务结果与告警通知管理（移植自上游 `Mangi-11/Eta`，并接入本仓超级岛）。
 *
 * - 常规结果优先尝试 [AgentCompletionNotifier.notifyIslandTerminal]（超级岛优先），
 *   不可用或被开关跳过时落到独立渠道 `eta_scheduled_results` 横幅通知；
 * - 两者点击均携带 [AgentCompletionNotifier.EXTRA_CONVERSATION_ID] 直达对应会话（`DEDICATED` 即「日程伙伴」）；
 * - 失败与连续失败熔断走高优先级告警渠道 `eta_scheduled_alerts`。
 */
internal object ScheduledTaskNotificationManager {
    private const val CHANNEL_RESULTS = "eta_scheduled_results"
    private const val CHANNEL_ALERTS = "eta_scheduled_alerts"
    private const val BRAND_COLOR = 0xFF4285F4.toInt()
    private const val ID_RESULT_BASE = 41000
    private const val ID_ALERT_BASE = 45000
    private const val ID_GUI_BASE = 47000
    private const val ID_RANGE = 2000

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_RESULTS,
                "主动日程与定时提醒",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "早晚规划简报、动态跟进提醒与定时任务结果通知"
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALERTS,
                "定时任务异常告警",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "定时任务执行失败、连续失败自动停用或待解锁提醒"
            },
        )
    }

    fun notifyResult(
        context: Context,
        task: ScheduledTask,
        run: ScheduledTaskRun,
        summaryText: String,
    ): Boolean {
        val cleanSummary = summaryText.trim().ifBlank { "定时任务已完成" }
        val conversationId = run.archiveConversationKey
            ?.takeIf { it.isNotBlank() }
            ?: task.dedicatedConversationKey
            ?: ProactiveCompanion.CONVERSATION_ID

        // 优先走本仓超级岛终态提示（内部会判是否正看着该会话、岛是否可用）。
        val islandSummary = if (task.name.isNotBlank()) "${task.name}：$cleanSummary" else cleanSummary
        val sentIsland = runCatching {
            AgentCompletionNotifier.notifyIslandTerminal(
                context = context,
                kind = AgentCompletionNotifier.TerminalKind.COMPLETED,
                conversationId = conversationId,
                summary = islandSummary,
            )
        }.getOrDefault(false)
        if (sentIsland) return true

        ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false

        val contentIntent = buildOpenConversationIntent(context, conversationId, notificationIdFor(task.id, run.id))
        val notification = Notification.Builder(context, CHANNEL_RESULTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(BRAND_COLOR)
            .setContentTitle(task.name.ifBlank { ProactiveCompanion.CONVERSATION_TITLE })
            .setContentText(cleanSummary)
            .setStyle(Notification.BigTextStyle().bigText(cleanSummary.take(600)))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()

        return runCatching {
            manager.notify(notificationIdFor(task.id, run.id), notification)
            true
        }.getOrElse { failure ->
            AndroidAgentLogger.warn("Scheduled result notify failed: type=${failure.safeLogType()}")
            false
        }
    }

    fun notifyFailureOrAutoDisabled(
        context: Context,
        task: ScheduledTask,
        reason: String,
        autoDisabled: Boolean,
    ): Boolean {
        ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false

        val title = if (autoDisabled) {
            "「${task.name}」连续失败已自动停用"
        } else {
            "「${task.name}」执行失败"
        }
        val body = reason.trim().ifBlank { "后台执行未完成，请打开应用查看详情" }
        val targetConversationId = task.dedicatedConversationKey ?: ProactiveCompanion.CONVERSATION_ID
        val notifyId = alertNotificationIdFor(task.id)
        val notification = Notification.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(BRAND_COLOR)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body.take(400)))
            .setContentIntent(buildOpenConversationIntent(context, targetConversationId, notifyId))
            .setAutoCancel(true)
            .build()

        return runCatching {
            manager.notify(notifyId, notification)
            true
        }.getOrElse { failure ->
            AndroidAgentLogger.warn("Scheduled alert notify failed: type=${failure.safeLogType()}")
            false
        }
    }

    fun notifyGuiReadyForUser(
        context: Context,
        task: ScheduledTask,
        reason: String,
    ): Boolean {
        ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false

        val runNowIntent = PendingIntent.getBroadcast(
            context,
            guiNotificationIdFor(task.id),
            Intent(context, ScheduledTaskAlarmReceiver::class.java).apply {
                action = ScheduledTaskAlarmReceiver.ACTION_RUN_TASK_NOW
                putExtra(ScheduledTaskAlarmReceiver.EXTRA_TASK_ID, task.id)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = buildOpenConversationIntent(
            context = context,
            conversationId = task.dedicatedConversationKey ?: ProactiveCompanion.CONVERSATION_ID,
            requestCode = guiNotificationIdFor(task.id),
        )
        val notification = Notification.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(BRAND_COLOR)
            .setContentTitle("「${task.name}」等待解锁执行")
            .setContentText(reason)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    R.drawable.ic_notification,
                    "立即执行",
                    runNowIntent,
                ).build(),
            )
            .setAutoCancel(true)
            .build()

        return runCatching {
            manager.notify(guiNotificationIdFor(task.id), notification)
            true
        }.getOrElse { failure ->
            AndroidAgentLogger.warn("Scheduled GUI prompt notify failed: type=${failure.safeLogType()}")
            false
        }
    }

    private fun buildOpenConversationIntent(
        context: Context,
        conversationId: String,
        requestCode: Int,
    ): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(AgentCompletionNotifier.EXTRA_CONVERSATION_ID, conversationId)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notificationIdFor(taskId: String, runId: String): Int =
        ID_RESULT_BASE + (((taskId + ":" + runId).hashCode() and Int.MAX_VALUE) % ID_RANGE)

    private fun alertNotificationIdFor(taskId: String): Int =
        ID_ALERT_BASE + ((taskId.hashCode() and Int.MAX_VALUE) % ID_RANGE)

    private fun guiNotificationIdFor(taskId: String): Int =
        ID_GUI_BASE + ((taskId.hashCode() and Int.MAX_VALUE) % ID_RANGE)
}
