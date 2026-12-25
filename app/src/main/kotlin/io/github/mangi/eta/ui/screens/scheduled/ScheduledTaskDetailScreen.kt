package io.github.mangi.eta.ui.screens.scheduled

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.StickyNote2
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.agent.scheduler.ProactiveCompanion
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.adaptive.EtaClickableRow
import io.github.mangi.eta.ui.adaptive.EtaDialog
import io.github.mangi.eta.ui.adaptive.EtaDialogActions
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow
import io.github.mangi.eta.ui.components.PreferenceIcon
import io.github.mangi.eta.ui.haptics.TouchHaptics
import kotlinx.coroutines.launch

/**
 * 定时任务详情控制中心（独立路由 `AppRoute.ScheduledTaskDetail`）。
 *
 * 展示排期摘要、启停、立即试跑/停止、打开专属会话、任务私有 Memo（支持清空）以及最近运行时间线。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ScheduledTaskDetailScreen(
    taskId: String,
    onBack: () -> Unit,
    onEdit: (String) -> Unit,
    onOpenConversation: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current

    val allTasks by ScheduledTaskRepository.tasks.collectAsState()
    val allRuns by ScheduledTaskRepository.runs.collectAsState()
    val activeTaskIds by ScheduledTaskRunner.activeTaskIds.collectAsState()

    val task = remember(allTasks, taskId) { allTasks.firstOrNull { it.id == taskId } }
    val runs = remember(allRuns, taskId) { allRuns.filter { it.taskId == taskId }.take(20) }
    val isRunning = taskId in activeTaskIds

    var showDeleteDialog by remember { mutableStateOf(false) }
    var showClearMemoDialog by remember { mutableStateOf(false) }
    var showMemoDetailDialog by remember { mutableStateOf(false) }

    LaunchedEffect(taskId) {
        ScheduledTaskRepository.ensureProactivePresets(context)
    }

    EtaScaffoldPage(
        title = task?.name ?: "定时任务详情",
        onBack = onBack,
        actions = {
            if (task != null) {
                IconButton(
                    shapes = IconButtonDefaults.shapes(),
                    onClick = {
                        TouchHaptics.click(view)
                        onEdit(task.id)
                    },
                ) {
                    Icon(imageVector = Icons.Rounded.Tune, contentDescription = "编辑")
                }
            }
        },
    ) {
        if (task == null) {
            item(key = "missing") {
                EtaSegmentedColumn(
                    modifier = Modifier.padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedGroupSpacing,
                    ),
                ) {
                    item {
                        EtaClickableRow(
                            title = "任务不存在或已删除",
                            showChevron = false,
                        )
                    }
                }
            }
            return@EtaScaffoldPage
        }

        item(key = "actions_bar") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedGroupSpacing,
                    ),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    shapes = ButtonDefaults.shapes(),
                    onClick = {
                        TouchHaptics.click(view)
                        if (isRunning) {
                            ScheduledTaskRunner.cancelRunningTask(context, task.id)
                        } else {
                            scope.launch { ScheduledTaskRunner.triggerManualRun(context, task.id) }
                        }
                    },
                ) {
                    Icon(
                        imageVector = if (isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                    )
                    Text(text = if (isRunning) " 停止运行" else " 立即试跑")
                }
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    shapes = ButtonDefaults.shapes(),
                    onClick = {
                        TouchHaptics.click(view)
                        val convId = task.dedicatedConversationKey
                            ?.takeIf { it.isNotBlank() }
                            ?: ProactiveCompanion.CONVERSATION_ID
                        scope.launch {
                            ProactiveCompanion.ensureConversationExists(context, convId)
                            onOpenConversation(convId)
                        }
                    },
                ) {
                    Icon(imageVector = Icons.Rounded.ChatBubble, contentDescription = null)
                    Text(text = " 打开会话")
                }
            }
        }

        item(key = "status_group") {
            EtaSegmentedColumn(
                title = "状态与排期",
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    bottom = EtaSegmentedGroupSpacing,
                ),
            ) {
                item {
                    EtaSwitchRow(
                        title = "启用任务",
                        summary = if (task.enabled) {
                            "下次 ${ScheduledTaskScheduleCalculator.formatNextRunLabel(task.nextRunAt, System.currentTimeMillis())}"
                        } else null,
                        summaryOff = task.autoDisabledReason ?: "已暂停自动调度",
                        checked = task.enabled,
                        leading = { PreferenceIcon(icon = Icons.Rounded.Schedule) },
                        onCheckedChange = { enabled ->
                            scope.launch {
                                ScheduledTaskRepository.setTaskEnabled(task.id, enabled, context)
                            }
                        },
                    )
                }
                item {
                    EtaClickableRow(
                        title = "排期规则",
                        summary = "${ScheduledTaskScheduleCalculator.describeSchedule(task.schedule)} · ${
                            ScheduledTaskUiFormatting.deliveryModeLabel(task.deliveryMode)
                        }",
                        leading = { PreferenceIcon(icon = Icons.Rounded.Tune) },
                        onClick = { onEdit(task.id) },
                    )
                }
            }
        }

        item(key = "memo_group") {
            EtaSegmentedColumn(
                title = "任务小记事本（Memo）",
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    bottom = EtaSegmentedGroupSpacing,
                ),
            ) {
                item {
                    EtaClickableRow(
                        title = if (task.memo.isBlank()) "暂无记录" else "已保存 ${task.memo.length} 字",
                        summary = if (task.memo.isBlank()) {
                            "用于记录上次提醒游标与已检查状态，避免重复打扰"
                        } else {
                            task.memo.replace('\n', ' ').trim().let { text ->
                                if (text.length > 140) "${text.take(140)}…" else text
                            }
                        },
                        leading = { PreferenceIcon(icon = Icons.AutoMirrored.Rounded.StickyNote2) },
                        showChevron = task.memo.isNotBlank(),
                        onClick = if (task.memo.isNotBlank()) { { showMemoDetailDialog = true } } else null,
                    )
                }
            }
        }

        item(key = "runs_group") {
            EtaSegmentedColumn(
                title = "最近运行记录",
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    bottom = EtaSegmentedGroupSpacing,
                ),
            ) {
                if (runs.isEmpty()) {
                    item {
                        EtaClickableRow(
                            title = "尚未执行过",
                            summary = "点击上方「立即试跑」可先验证一次效果",
                            leading = { PreferenceIcon(icon = Icons.Rounded.History) },
                            showChevron = false,
                        )
                    }
                } else {
                    runs.forEach { run ->
                        item {
                            EtaClickableRow(
                                title = "${ScheduledTaskUiFormatting.runStatusLabel(run.status)} · ${
                                    ScheduledTaskUiFormatting.formatTimestamp(run.startedAt)
                                }",
                                summary = buildString {
                                    append(ScheduledTaskUiFormatting.triggerSourceLabel(run.triggerSource))
                                    run.durationMs?.let { append(" · ").append(ScheduledTaskUiFormatting.formatDuration(it)) }
                                    if (run.summary.isNotBlank()) append(" · ").append(run.summary)
                                },
                                leading = { PreferenceIcon(icon = Icons.Rounded.History) },
                                showChevron = false,
                            )
                        }
                    }
                }
            }
        }

        if (!task.isProactivePreset) {
            item(key = "danger_group") {
                EtaSegmentedColumn(
                    modifier = Modifier.padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedGroupSpacing,
                    ),
                ) {
                    item {
                        EtaClickableRow(
                            title = "删除任务",
                            leading = { PreferenceIcon(icon = Icons.Rounded.Delete, destructive = true) },
                            destructive = true,
                            showChevron = false,
                            onClick = { showDeleteDialog = true },
                        )
                    }
                }
            }
        }
    }

    EtaDialog(
        show = showMemoDetailDialog,
        title = "任务小记事本（Memo）",
        onDismissRequest = { showMemoDetailDialog = false },
        actions = {
            EtaDialogActions(
                confirmText = "清空",
                cancelText = "关闭",
                destructive = true,
                onCancel = { showMemoDetailDialog = false },
                onConfirm = {
                    showMemoDetailDialog = false
                    showClearMemoDialog = true
                },
            )
        },
        content = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(text = task?.memo.orEmpty())
            }
        },
    )

    EtaDialog(
        show = showClearMemoDialog,
        title = "清空任务小记事本",
        summary = "清空后下次动态心跳可能会重新提醒已播报过的事项。",
        onDismissRequest = { showClearMemoDialog = false },
        actions = {
            EtaDialogActions(
                confirmText = "清空",
                cancelText = "取消",
                destructive = true,
                onCancel = { showClearMemoDialog = false },
                onConfirm = {
                    showClearMemoDialog = false
                    scope.launch {
                        ScheduledTaskRepository.updateMemo(taskId, "", context)
                    }
                },
            )
        },
    )

    EtaDialog(
        show = showDeleteDialog,
        title = "删除「${task?.name.orEmpty()}」",
        summary = "删除后该任务的排期和历史记录将一并移除，不可恢复。",
        onDismissRequest = { showDeleteDialog = false },
        actions = {
            EtaDialogActions(
                confirmText = "删除",
                cancelText = "取消",
                destructive = true,
                onCancel = { showDeleteDialog = false },
                onConfirm = {
                    showDeleteDialog = false
                    scope.launch {
                        ScheduledTaskRepository.deleteTask(taskId, context)
                        onBack()
                    }
                },
            )
        },
    )
}
