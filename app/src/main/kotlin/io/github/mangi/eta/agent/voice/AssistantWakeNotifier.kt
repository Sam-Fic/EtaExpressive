package io.github.mangi.eta.agent.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import io.github.mangi.eta.R

/**
 * 助手唤醒失败的可见反馈。
 *
 * 长按电源键 / 系统助手入口由系统代发 `startService`，此时应用通常在后台：
 * Android 12+ 的后台 Activity 启动限制让“直接跳权限页”不可靠，普通 Toast 也可能
 * 被系统拦掉。持久通知是唯一稳定的反馈渠道，点按直接落到悬浮窗权限页。
 *
 * 通知被用户关闭时退回 Toast——至少前台触发（如设置页自检）能看到提示。
 */
internal object AssistantWakeNotifier {
    private const val CHANNEL = "assistant_wake"
    private const val NOTIFICATION_ID = 0x45544157 // "ETAW"
    private const val OVERLAY_SETTINGS_REQUEST = 0x455442

    /** 浮窗权限缺失：系统助手会话已经起来了，但浮窗无法绘制。 */
    fun notifyOverlayPermissionMissing(context: Context) {
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(NotificationManager::class.java)
        if (manager == null || !manager.areNotificationsEnabled()) {
            runCatching {
                Toast.makeText(
                    appContext,
                    R.string.assistant_wake_overlay_missing_summary,
                    Toast.LENGTH_LONG,
                ).show()
            }
            return
        }
        ensureChannel(appContext, manager)
        val text = appContext.getString(R.string.assistant_wake_overlay_missing_summary)
        val contentIntent = PendingIntent.getActivity(
            appContext,
            OVERLAY_SETTINGS_REQUEST,
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${appContext.packageName}"),
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(appContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(appContext.getString(R.string.assistant_wake_overlay_missing_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setCategory(Notification.CATEGORY_ERROR)
            .setAutoCancel(true)
            // 同一权限问题反复长按时不重复提示，用户处理完点开即消失。
            .setOnlyAlertOnce(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun ensureChannel(context: Context, manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.assistant_wake_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }
}
