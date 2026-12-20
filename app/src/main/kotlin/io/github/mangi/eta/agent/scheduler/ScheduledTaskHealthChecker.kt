package io.github.mangi.eta.agent.scheduler

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * 定时任务后台运行健康自检（移植自上游 `Mangi-11/Eta`）。
 *
 * 检查通知权限、电池优化豁免与精确闹钟权限，供管理页展示可操作提示。
 */
internal object ScheduledTaskHealthChecker {
    data class HealthSnapshot(
        val notificationsEnabled: Boolean,
        val ignoringBatteryOptimizations: Boolean,
        val exactAlarmsAllowed: Boolean,
    ) {
        val allHealthy: Boolean
            get() = notificationsEnabled && ignoringBatteryOptimizations && exactAlarmsAllowed
    }

    fun inspect(context: Context): HealthSnapshot {
        val app = context.applicationContext
        val notificationManager = app.getSystemService(NotificationManager::class.java)
        val powerManager = app.getSystemService(PowerManager::class.java)
        val alarmManager = app.getSystemService(AlarmManager::class.java)
        return HealthSnapshot(
            notificationsEnabled = notificationManager?.areNotificationsEnabled() ?: false,
            ignoringBatteryOptimizations = powerManager?.isIgnoringBatteryOptimizations(app.packageName) ?: false,
            exactAlarmsAllowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { alarmManager?.canScheduleExactAlarms() == true }.getOrDefault(false)
            } else {
                true
            },
        )
    }

    fun batteryOptimizationIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun exactAlarmSettingsIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun notificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
