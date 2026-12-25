package io.github.mangi.eta.ui.screens.scheduled

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ProactiveCompanion
import io.github.mangi.eta.agent.scheduler.ScheduledTaskHealthChecker
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.adaptive.EtaClickableRow
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow
import io.github.mangi.eta.ui.components.PreferenceIcon
import io.github.mangi.eta.ui.haptics.TouchHaptics
import kotlinx.coroutines.launch

/**
 * DOT 主动日程规划与定时任务列表页（独立路由 `AppRoute.ScheduledTasks`）。
 *
 * 使用本仓 M3E 分段列与官方图标口径：
 * - 后台保障（通知、电池优化、精确闹钟、系统日历读写权限一键授权、个人数据工具总开关），
 *   并在从系统设置返回时自动刷新；
 * - 专属「日程伙伴」会话直达入口与三大内置预设一键总开关；
 * - 预设任务组（早间规划简报 / 晚间复盘预排 / 动态心跳跟进）；
 * - 自定义定时任务组（点击进详情，行尾开关即时启停）。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ScheduledTasksScreen(
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenEditor: (String?) -> Unit,
    onOpenCompanionConversation: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val tasks by ScheduledTaskRepository.tasks.collectAsState()
    val activeTaskIds by ScheduledTaskRunner.activeTaskIds.collectAsState()
    var health by remember { mutableStateOf(ScheduledTaskHealthChecker.inspect(context)) }

    val calendarPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        health = ScheduledTaskHealthChecker.inspect(context)
    }

    LaunchedEffect(Unit) {
        ScheduledTaskRepository.ensureProactivePresets(context)
        health = ScheduledTaskHealthChecker.inspect(context)
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                health = ScheduledTaskHealthChecker.inspect(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val presetTasks = remember(tasks) { tasks.filter { it.isProactivePreset } }
    val customTasks = remember(tasks) { tasks.filterNot { it.isProactivePreset } }
    val allPresetsEnabled = presetTasks.isNotEmpty() && presetTasks.all { it.enabled }
    val nowMs = System.currentTimeMillis()

    EtaScaffoldPage(
        title = stringResource(R.string.settings_scheduled_tasks_title),
        onBack = onBack,
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    TouchHaptics.click(view)
                    onOpenEditor(null)
                },
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = "新建定时任务",
                )
            }
        },
    ) {
        if (!health.allHealthy) {
            item(key = "health_banner") {
                EtaSegmentedColumn(
                    title = "后台保障",
                    modifier = Modifier.padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedGroupSpacing,
                    ),
                ) {
                    if (!health.personalToolsEnabled) {
                        item {
                            EtaClickableRow(
                                title = "「个人数据」工具开关未开启",
                                summary = "开启后 Agent 才能读取和写入系统日历与提醒",
                                leading = { PreferenceIcon(icon = Icons.Rounded.Tune) },
                                onClick = {
                                    Prefs.putBoolean(Prefs.Keys.AGENT_PERSONAL_TOOLS, true)
                                    health = ScheduledTaskHealthChecker.inspect(context)
                                },
                            )
                        }
                    }
                    if (!health.calendarReady) {
                        item {
                            EtaClickableRow(
                                title = "系统日历读写权限未开启",
                                summary = "点此直接授权，否则早晚简报与心跳读不到日程",
                                leading = { PreferenceIcon(icon = Icons.Rounded.CalendarMonth) },
                                onClick = {
                                    calendarPermissionLauncher.launch(
                                        arrayOf(
                                            Manifest.permission.READ_CALENDAR,
                                            Manifest.permission.WRITE_CALENDAR,
                                        ),
                                    )
                                },
                            )
                        }
                    }
                    if (!health.notificationsEnabled) {
                        item {
                            EtaClickableRow(
                                title = "通知权限未开启",
                                summary = "开启后才能收到主动简报与提醒",
                                leading = { PreferenceIcon(icon = Icons.Rounded.NotificationsOff) },
                                onClick = {
                                    runCatching {
                                        context.startActivity(ScheduledTaskHealthChecker.notificationSettingsIntent(context))
                                    }
                                },
                            )
                        }
                    }
                    if (!health.ignoringBatteryOptimizations) {
                        item {
                            EtaClickableRow(
                                title = "建议关闭电池优化",
                                summary = "避免后台休眠导致早晚简报延迟",
                                leading = { PreferenceIcon(icon = Icons.Rounded.HealthAndSafety) },
                                onClick = {
                                    runCatching {
                                        context.startActivity(ScheduledTaskHealthChecker.batteryOptimizationIntent(context))
                                    }
                                },
                            )
                        }
                    }
                    if (!health.exactAlarmsAllowed) {
                        item {
                            EtaClickableRow(
                                title = "精确闹钟权限未授予",
                                summary = "当前已自动降级为非精确唤醒",
                                leading = { PreferenceIcon(icon = Icons.Rounded.Alarm) },
                                onClick = {
                                    runCatching {
                                        context.startActivity(ScheduledTaskHealthChecker.exactAlarmSettingsIntent(context))
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        item(key = "companion_entry") {
            EtaSegmentedColumn(
                title = "日程伙伴",
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    bottom = EtaSegmentedGroupSpacing,
                ),
            ) {
                item {
                    EtaClickableRow(
                        title = "打开「${ProactiveCompanion.CONVERSATION_TITLE}」会话",
                        summary = "早晚简报与主动提醒都会汇总到这里",
                        leading = { PreferenceIcon(icon = Icons.Rounded.ChatBubble) },
                        onClick = {
                            scope.launch {
                                ProactiveCompanion.ensureConversationExists(context)
                                onOpenCompanionConversation(ProactiveCompanion.CONVERSATION_ID)
                            }
                        },
                    )
                }
                item {
                    EtaSwitchRow(
                        title = "启用全部主动规划预设",
                        summary = "早间简报、晚间复盘与动态心跳全部运行中",
                        summaryOff = "默认关闭，开启后按预设时间自动唤醒",
                        checked = allPresetsEnabled,
                        leading = { PreferenceIcon(icon = Icons.Rounded.NotificationsActive) },
                        onCheckedChange = { enabled ->
                            scope.launch {
                                ScheduledTaskRepository.setProactivePresetsEnabled(enabled, context)
                            }
                        },
                    )
                }
            }
        }

        if (presetTasks.isNotEmpty()) {
            item(key = "preset_tasks") {
                EtaSegmentedColumn(
                    title = "内置主动规划",
                    modifier = Modifier.padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedGroupSpacing,
                    ),
                ) {
                    presetTasks.forEach { task ->
                        item {
                            EtaClickableRow(
                                title = task.name,
                                summary = ScheduledTaskUiFormatting.taskRowSummary(
                                    task = task,
                                    running = task.id in activeTaskIds,
                                    nowMs = nowMs,
                                ),
                                leading = { PreferenceIcon(icon = Icons.Rounded.Schedule) },
                                endActions = {
                                    Switch(
                                        checked = task.enabled,
                                        onCheckedChange = { checked ->
                                            TouchHaptics.toggle(view, checked)
                                            scope.launch {
                                                ScheduledTaskRepository.setTaskEnabled(task.id, checked, context)
                                            }
                                        },
                                    )
                                },
                                onClick = { onOpenDetail(task.id) },
                            )
                        }
                    }
                }
            }
        }

        item(key = "custom_tasks") {
            EtaSegmentedColumn(
                title = "自定义定时任务",
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    bottom = EtaSegmentedGroupSpacing,
                ),
            ) {
                if (customTasks.isEmpty()) {
                    item {
                        EtaClickableRow(
                            title = "还没有自定义定时任务",
                            summary = "点右下角新建，或在聊天里直接让我帮你定提醒",
                            leading = { PreferenceIcon(icon = Icons.Rounded.Add) },
                            onClick = { onOpenEditor(null) },
                        )
                    }
                } else {
                    customTasks.forEach { task ->
                        item {
                            EtaClickableRow(
                                title = task.name,
                                summary = ScheduledTaskUiFormatting.taskRowSummary(
                                    task = task,
                                    running = task.id in activeTaskIds,
                                    nowMs = nowMs,
                                ),
                                leading = { PreferenceIcon(icon = Icons.Rounded.Schedule) },
                                endActions = {
                                    Switch(
                                        checked = task.enabled,
                                        onCheckedChange = { checked ->
                                            TouchHaptics.toggle(view, checked)
                                            scope.launch {
                                                ScheduledTaskRepository.setTaskEnabled(task.id, checked, context)
                                            }
                                        },
                                    )
                                },
                                onClick = { onOpenDetail(task.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}
