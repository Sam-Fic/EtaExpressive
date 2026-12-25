package io.github.mangi.eta.ui.screens.scheduled

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ProactiveCompanion
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskMisfirePolicy
import io.github.mangi.eta.data.model.ScheduledTaskQuietHours
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedDropdownRow
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow
import io.github.mangi.eta.ui.components.TopBarIconButton
import io.github.mangi.eta.ui.haptics.TouchHaptics
import java.util.UUID
import kotlinx.coroutines.launch

/**
 * 定时任务新建/编辑页（独立路由 `AppRoute.ScheduledTaskEditor`）。
 *
 * 支持配置名称、指令、触发类型（每天/工作日/每周/间隔/Cron/一次性）、安静时段、
 * 交付方式、会话归属以及高自主日历/GUI 能力开关。
 *
 * 保存挂在顶栏动作位（`Icons.Rounded.Save` 图标按钮，与远程智能体编辑页、助手编辑页、
 * MCP 服务器编辑页、工具配方编辑页同款），取消由返回箭头代替，表单尾部不再放整宽按钮。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun ScheduledTaskEditorScreen(
    taskId: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current

    var existing by remember { mutableStateOf<ScheduledTask?>(null) }
    var name by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var enabled by remember { mutableStateOf(true) }
    var triggerKind by remember { mutableStateOf(ScheduledTaskTriggerKind.DAILY) }
    var hourText by remember { mutableStateOf("08") }
    var minuteText by remember { mutableStateOf("30") }
    var intervalText by remember { mutableStateOf("120") }
    var cronText by remember { mutableStateOf("0 9 * * 1-5") }
    var onceTimeText by remember { mutableStateOf("") }
    var daysOfWeek by remember { mutableStateOf(setOf(1, 2, 3, 4, 5)) }
    var deliveryMode by remember { mutableStateOf(ScheduledTaskDeliveryMode.ALWAYS) }
    var sessionMode by remember { mutableStateOf(ScheduledTaskSessionMode.DEDICATED) }
    var misfirePolicy by remember { mutableStateOf(ScheduledTaskMisfirePolicy.RUN_ONCE_WITHIN_WINDOW) }
    var quietEnabled by remember { mutableStateOf(false) }
    var quietStartHour by remember { mutableIntStateOf(23) }
    var quietEndHour by remember { mutableIntStateOf(7) }
    var allowDeviceAction by remember { mutableStateOf(true) }
    var allowGui by remember { mutableStateOf(false) }
    var showRunningNotification by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(taskId) {
        if (!taskId.isNullOrBlank()) {
            val loaded = ScheduledTaskRepository.getTask(taskId, context)
            existing = loaded
            if (loaded != null) {
                name = loaded.name
                prompt = loaded.prompt
                enabled = loaded.enabled
                triggerKind = loaded.schedule.kind
                hourText = loaded.schedule.hour.toString().padStart(2, '0')
                minuteText = loaded.schedule.minute.toString().padStart(2, '0')
                intervalText = loaded.schedule.intervalMinutes.toString()
                cronText = loaded.schedule.cronExpression.ifBlank { "0 9 * * 1-5" }
                daysOfWeek = loaded.schedule.daysOfWeek
                deliveryMode = loaded.deliveryMode
                sessionMode = loaded.sessionMode
                misfirePolicy = loaded.misfirePolicy
                quietEnabled = loaded.quietHours.enabled
                quietStartHour = loaded.quietHours.startHour
                quietEndHour = loaded.quietHours.endHour
                allowDeviceAction = loaded.capabilities.deviceActionTools
                allowGui = loaded.capabilities.guiTools
                showRunningNotification = loaded.showRunningNotification
            }
        }
    }

    val triggerKinds = ScheduledTaskTriggerKind.entries
    val deliveryModes = ScheduledTaskDeliveryMode.entries
    val sessionModes = ScheduledTaskSessionMode.entries
    val misfirePolicies = ScheduledTaskMisfirePolicy.entries

    // 顶栏保存（同远程智能体 / 助手 / MCP / 工具配方编辑页）：图标按钮与返回箭头左右对称，
    // 也不挤占大标题；取消即返回箭头，动作位不再另设「取消」。
    // 校验失败仍走页内错误行（errorMessage），与原先底部按钮同一条通路。
    val save: () -> Unit = {
        TouchHaptics.click(view)
        val trimmedName = name.trim()
        val trimmedPrompt = prompt.trim()
        when {
            trimmedName.isEmpty() -> errorMessage = "请输入任务名称"
            trimmedPrompt.isEmpty() -> errorMessage = "请输入执行指令"
            else -> {
                val now = System.currentTimeMillis()
                val onceEpoch = if (triggerKind == ScheduledTaskTriggerKind.ONCE) {
                    ScheduledTaskScheduleCalculator.parseIsoOrLocalDateTime(onceTimeText)
                } else {
                    existing?.schedule?.triggerAtEpochMs
                }
                val schedule = ScheduledTaskSchedule(
                    kind = triggerKind,
                    triggerAtEpochMs = onceEpoch,
                    hour = hourText.toIntOrNull() ?: -1,
                    minute = minuteText.toIntOrNull() ?: -1,
                    daysOfWeek = daysOfWeek,
                    intervalMinutes = intervalText.toIntOrNull() ?: 0,
                    cronExpression = cronText.trim(),
                )
                val validation = ScheduledTaskScheduleCalculator.validateSchedule(schedule, now)
                if (validation != null) {
                    errorMessage = validation
                } else {
                    val base = existing
                    val taskToSave = ScheduledTask(
                        id = base?.id ?: "task-${UUID.randomUUID()}",
                        name = trimmedName,
                        prompt = trimmedPrompt,
                        enabled = enabled,
                        schedule = schedule,
                        misfirePolicy = misfirePolicy,
                        misfireWindowMinutes = base?.misfireWindowMinutes ?: ScheduledTask.DEFAULT_MISFIRE_WINDOW_MINUTES,
                        quietHours = ScheduledTaskQuietHours(
                            enabled = quietEnabled,
                            startHour = quietStartHour,
                            startMinute = 0,
                            endHour = quietEndHour,
                            endMinute = 30,
                        ),
                        deliveryMode = deliveryMode,
                        showRunningNotification = showRunningNotification,
                        sessionMode = sessionMode,
                        dedicatedConversationKey = if (sessionMode == ScheduledTaskSessionMode.DEDICATED) {
                            base?.dedicatedConversationKey?.takeIf { it.isNotBlank() } ?: ProactiveCompanion.CONVERSATION_ID
                        } else null,
                        modelId = base?.modelId,
                        reasoningEffort = base?.reasoningEffort,
                        capabilities = (base?.capabilities ?: ScheduledTaskCapabilities()).copy(
                            deviceReadTools = true,
                            deviceActionTools = allowDeviceAction,
                            guiTools = allowGui,
                        ),
                        timeoutSeconds = base?.timeoutSeconds ?: ScheduledTask.DEFAULT_TIMEOUT_SECONDS,
                        memo = base?.memo.orEmpty(),
                        memoUpdatedAt = base?.memoUpdatedAt ?: 0L,
                        isProactivePreset = base?.isProactivePreset ?: false,
                        presetKind = base?.presetKind.orEmpty(),
                        createdAt = base?.createdAt ?: now,
                        updatedAt = now,
                    )
                    scope.launch {
                        ScheduledTaskRepository.upsertTask(taskToSave, context = context, nowMs = now)
                        onBack()
                    }
                }
            }
        }
    }

    EtaScaffoldPage(
        title = if (taskId.isNullOrBlank()) "新建定时任务" else "编辑定时任务",
        onBack = onBack,
        actions = {
            TopBarIconButton(
                icon = Icons.Rounded.Save,
                contentDescription = stringResource(R.string.action_save),
                onClick = save,
            )
        },
    ) {
        item(key = "basic_fields") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedGroupSpacing,
                    ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 第一节标题：与下方两个分组同用 titleSmallEmphasized + primary 组标题样式
                // （即 EtaSegmentedColumn 内建标题的同一规格），让三个章节在同一层级上齐平。
                // 名称/指令是裸输入框而非分段条目，故这里不套 EtaSegmentedColumn（会把条目切成
                // 分段形状），只借标题样式；控件形态本轮不动。
                Text(
                    text = "任务内容",
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; errorMessage = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("任务名称") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it; errorMessage = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("执行指令") },
                    minLines = 3,
                    maxLines = 8,
                )
            }
        }

        item(key = "schedule_group") {
            EtaSegmentedColumn(
                // 标题覆盖组内四项：触发频率在「什么时候跑」，通知方式/会话归属/漏跑策略
                // 在「怎么交付、错过怎么办」，故用「排期与通知」而不是只覆盖第一项的「触发排期」。
                title = "排期与通知",
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    bottom = EtaSegmentedGroupSpacing,
                ),
            ) {
                item {
                    EtaSegmentedDropdownRow(
                        title = "触发频率",
                        items = triggerKinds.map(ScheduledTaskUiFormatting::triggerKindLabel),
                        selectedIndex = triggerKinds.indexOf(triggerKind),
                        onItemSelected = { index ->
                            triggerKind = triggerKinds[index]
                            errorMessage = null
                        },
                    )
                }
                item {
                    EtaSegmentedDropdownRow(
                        title = "通知方式",
                        items = deliveryModes.map(ScheduledTaskUiFormatting::deliveryModeLabel),
                        itemSummaries = deliveryModes.map(ScheduledTaskUiFormatting::deliveryModeSummary),
                        selectedIndex = deliveryModes.indexOf(deliveryMode),
                        onItemSelected = { deliveryMode = deliveryModes[it] },
                    )
                }
                item {
                    EtaSegmentedDropdownRow(
                        title = "会话归属",
                        items = sessionModes.map(ScheduledTaskUiFormatting::sessionModeLabel),
                        itemSummaries = sessionModes.map(ScheduledTaskUiFormatting::sessionModeSummary),
                        selectedIndex = sessionModes.indexOf(sessionMode),
                        onItemSelected = { sessionMode = sessionModes[it] },
                    )
                }
                item {
                    EtaSegmentedDropdownRow(
                        title = "漏跑策略",
                        items = misfirePolicies.map(ScheduledTaskUiFormatting::misfirePolicyLabel),
                        itemSummaries = misfirePolicies.map(ScheduledTaskUiFormatting::misfirePolicySummary),
                        selectedIndex = misfirePolicies.indexOf(misfirePolicy),
                        onItemSelected = { misfirePolicy = misfirePolicies[it] },
                    )
                }
                // 免打扰时段放在排期组末尾：它约束的是触发时机（该时段内跳过周期触发），
                // 与上面四个下拉项同属「什么时候跑」，不再混进权限组。
                item {
                    EtaSwitchRow(
                        title = "启用免打扰时段",
                        summary = "${quietStartHour.toString().padStart(2, '0')}:00 至 ${quietEndHour.toString().padStart(2, '0')}:30 跳过周期触发",
                        checked = quietEnabled,
                        onCheckedChange = { quietEnabled = it },
                    )
                }
            }
        }

        item(key = "schedule_params") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedGroupSpacing,
                    ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (triggerKind) {
                    ScheduledTaskTriggerKind.DAILY,
                    ScheduledTaskTriggerKind.WEEKDAYS,
                    ScheduledTaskTriggerKind.WEEKLY,
                    -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(
                                value = hourText,
                                onValueChange = { hourText = it.filter(Char::isDigit).take(2) },
                                modifier = Modifier.weight(1f),
                                label = { Text("小时 (0-23)") },
                                singleLine = true,
                            )
                            OutlinedTextField(
                                value = minuteText,
                                onValueChange = { minuteText = it.filter(Char::isDigit).take(2) },
                                modifier = Modifier.weight(1f),
                                label = { Text("分钟 (0-59)") },
                                singleLine = true,
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("08" to "00", "08" to "30", "12" to "00", "21" to "30", "22" to "00").forEach { (h, m) ->
                                FilterChip(
                                    selected = hourText == h && minuteText == m,
                                    onClick = { hourText = h; minuteText = m },
                                    label = { Text("$h:$m") },
                                )
                            }
                        }
                        if (triggerKind == ScheduledTaskTriggerKind.WEEKLY) {
                            val labels = listOf(1 to "周一", 2 to "周二", 3 to "周三", 4 to "周四", 5 to "周五", 6 to "周六", 7 to "周日")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                labels.forEach { (day, label) ->
                                    FilterChip(
                                        selected = day in daysOfWeek,
                                        onClick = {
                                            daysOfWeek = if (day in daysOfWeek) daysOfWeek - day else daysOfWeek + day
                                        },
                                        label = { Text(label) },
                                    )
                                }
                            }
                        }
                    }
                    ScheduledTaskTriggerKind.INTERVAL -> {
                        OutlinedTextField(
                            value = intervalText,
                            onValueChange = { intervalText = it.filter(Char::isDigit).take(5) },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("间隔分钟数（最少 5）") },
                            singleLine = true,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(30 to "30 分钟", 60 to "1 小时", 120 to "2 小时", 240 to "4 小时", 360 to "6 小时").forEach { (mins, label) ->
                                FilterChip(
                                    selected = intervalText == mins.toString(),
                                    onClick = { intervalText = mins.toString() },
                                    label = { Text(label) },
                                )
                            }
                        }
                    }
                    ScheduledTaskTriggerKind.CRON -> {
                        OutlinedTextField(
                            value = cronText,
                            onValueChange = { cronText = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("5 段 Cron（分 时 日 月 周）") },
                            singleLine = true,
                        )
                    }
                    ScheduledTaskTriggerKind.ONCE -> {
                        OutlinedTextField(
                            value = onceTimeText,
                            onValueChange = { onceTimeText = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("触发时间（yyyy-MM-dd HH:mm）") },
                            singleLine = true,
                        )
                    }
                }
            }
        }

        item(key = "capabilities_group") {
            EtaSegmentedColumn(
                // 免打扰时段已上移至排期组（它决定哪些触发被跳过，属于排期语义），
                // 本组只剩权限与进度通知，标题相应收窄为「运行与权限」。
                title = "运行与权限",
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    bottom = EtaSegmentedGroupSpacing,
                ),
            ) {
                item {
                    EtaSwitchRow(
                        title = "允许自主增改系统日历",
                        summary = "改动结果会逐条列明在消息中",
                        checked = allowDeviceAction,
                        onCheckedChange = { allowDeviceAction = it },
                    )
                }
                item {
                    EtaSwitchRow(
                        title = "允许后台界面自动化（GUI）",
                        summary = "锁屏时会自动延期等待解锁",
                        checked = allowGui,
                        onCheckedChange = { allowGui = it },
                    )
                }
                item {
                    EtaSwitchRow(
                        title = "运行期间显示进度通知",
                        summary = "手动试跑始终显示；开启后后台自动运行也显示",
                        checked = showRunningNotification,
                        onCheckedChange = { showRunningNotification = it },
                    )
                }
            }
        }

        if (!errorMessage.isNullOrBlank()) {
            item(key = "error") {
                Text(
                    text = errorMessage.orEmpty(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(
                        horizontal = EtaGroupHorizontalPadding,
                        vertical = 8.dp,
                    ),
                )
            }
        }
    }
}
