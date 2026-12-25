package io.github.mangi.eta.agent.scheduler

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentExecutionService
import io.github.mangi.eta.agent.runtime.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeWire
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import io.github.mangi.eta.data.repository.AssistantRepository
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 定时任务执行协调器（移植自上游 `Mangi-11/Eta`，接入本仓 `ProactiveCompanion` 与超级岛通知）。
 *
 * - 统一承接单一主闹钟到期触发与 UI/工具触发的「立即试跑」；
 * - 严格复用 [AgentRuntimeClient] / [AgentRuntimeService]，共享工具、权限、MCP、记忆与日历能力；
 * - `DEDICATED` 模式自动加载并追加固定伴侣会话（默认 `companion_proactive_dot`），实现 DOT 式连续对话；
 * - 内置单任务防重入、Doze 临时豁免内的 FGS 与有界 WakeLock 接管、锁屏 GUI 守门、硬超时守护与连续失败熔断。
 */
internal object ScheduledTaskRunner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class ActiveExecution(
        val taskId: String,
        val runId: String,
        val job: Job,
        val timedOut: AtomicBoolean = AtomicBoolean(false),
        val userCancelled: AtomicBoolean = AtomicBoolean(false),
    )

    private val activeByTaskId = ConcurrentHashMap<String, ActiveExecution>()
    private val _activeTaskIds = MutableStateFlow<Set<String>>(emptySet())
    val activeTaskIds: StateFlow<Set<String>> = _activeTaskIds.asStateFlow()

    fun isTaskRunning(taskId: String): Boolean = activeByTaskId.containsKey(taskId)

    /** 取消某个正在运行的定时任务，并通知运行时停止模型流与工具资源。 */
    fun cancelRunningTask(context: Context, taskId: String): Boolean {
        val active = activeByTaskId[taskId] ?: return false
        active.userCancelled.set(true)
        val appContext = context.applicationContext
        scope.launch {
            runCatching {
                AgentRuntimeClient(appContext, AndroidAgentLogger).cancelRun(active.runId)
            }
            active.job.cancel()
        }
        return true
    }

    /** 系统闹钟触发入口：扫描全部到期任务并按漏跑/安静时段策略调度，再立刻同步下一次闹钟。 */
    suspend fun onAlarmFired(context: Context) {
        val appContext = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val dueTasks = ScheduledTaskRepository.dueTasks(nowMs, appContext)
        for (task in dueTasks) {
            val scheduledFor = task.nextRunAt ?: nowMs
            when (val decision = ScheduledTaskScheduleCalculator.evaluateMisfire(task, scheduledFor, nowMs)) {
                is ScheduledTaskScheduleCalculator.MisfireDecision.Skip -> {
                    recordSkippedAndAdvance(
                        context = appContext,
                        task = task,
                        triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                        scheduledForAt = scheduledFor,
                        reason = decision.reason,
                    )
                }
                ScheduledTaskScheduleCalculator.MisfireDecision.RunNow -> {
                    launchExecution(
                        context = appContext,
                        task = task,
                        triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                        scheduledForAt = scheduledFor,
                        advanceSchedule = true,
                    )
                }
                ScheduledTaskScheduleCalculator.MisfireDecision.RunCatchUp -> {
                    launchExecution(
                        context = appContext,
                        task = task,
                        triggerSource = ScheduledTaskTriggerSource.MISFIRE_CATCHUP,
                        scheduledForAt = scheduledFor,
                        advanceSchedule = true,
                    )
                }
            }
        }
        ScheduledTaskAlarmScheduler.syncNextAlarm(appContext)
    }

    /** 立即试跑（不修改原计划排期，也不受安静时段限制）。 */
    suspend fun triggerManualRun(context: Context, taskId: String): ManualTriggerResult {
        val appContext = context.applicationContext
        val task = ScheduledTaskRepository.getTask(taskId, appContext)
            ?: return ManualTriggerResult.NotFound
        if (isTaskRunning(taskId)) {
            return ManualTriggerResult.AlreadyRunning
        }
        val launched = launchExecution(
            context = appContext,
            task = task,
            triggerSource = ScheduledTaskTriggerSource.MANUAL,
            scheduledForAt = null,
            advanceSchedule = false,
        )
        return if (launched) ManualTriggerResult.Started else ManualTriggerResult.AlreadyRunning
    }

    sealed interface ManualTriggerResult {
        data object Started : ManualTriggerResult
        data object AlreadyRunning : ManualTriggerResult
        data object NotFound : ManualTriggerResult
    }

    private suspend fun launchExecution(
        context: Context,
        task: ScheduledTask,
        triggerSource: ScheduledTaskTriggerSource,
        scheduledForAt: Long?,
        advanceSchedule: Boolean,
    ): Boolean {
        val startedAt = System.currentTimeMillis()
        val runId = "sched-${UUID.randomUUID()}"

        if (activeByTaskId.containsKey(task.id)) {
            if (advanceSchedule) {
                recordSkippedAndAdvance(
                    context = context,
                    task = task,
                    triggerSource = triggerSource,
                    scheduledForAt = scheduledForAt,
                    reason = "上一次执行尚未结束，已跳过本次触发",
                )
            }
            return false
        }

        // 锁屏状态下保护主屏 GUI 任务：非手动触发、开启 GUI 且设备锁屏时不硬闯。
        if (triggerSource != ScheduledTaskTriggerSource.MANUAL &&
            task.capabilities.guiTools &&
            isDeviceLocked(context)
        ) {
            val reason = "设备处于锁屏状态，已延期等待解锁执行"
            recordSkippedAndAdvance(
                context = context,
                task = task,
                triggerSource = triggerSource,
                scheduledForAt = scheduledForAt,
                reason = reason,
            )
            ScheduledTaskNotificationManager.notifyGuiReadyForUser(context, task, reason)
            return false
        }

        val leaseId = "scheduled:$runId"
        val allowBoundFallback = RootAccess.isGranted
        val needForegroundLease = task.showRunningNotification ||
            triggerSource == ScheduledTaskTriggerSource.MANUAL ||
            !canRunWithoutForegroundService(context)
        if (needForegroundLease) {
            val acquired = AgentExecutionService.acquire(
                context = context,
                id = leaseId,
                allowBoundFallback = allowBoundFallback,
                onStop = { cancelRunningTask(context, task.id) },
            )
            if (!acquired && !allowBoundFallback) {
                recordSkippedAndAdvance(
                    context = context,
                    task = task,
                    triggerSource = triggerSource,
                    scheduledForAt = scheduledForAt,
                    reason = "系统拒绝启动后台前台服务，已跳过本次触发",
                )
                return false
            }
        }

        val timeoutMs = task.timeoutSeconds.coerceIn(
            ScheduledTask.MIN_TIMEOUT_SECONDS,
            ScheduledTask.MAX_TIMEOUT_SECONDS,
        ) * 1000L
        val wakeLock = acquireBoundedWakeLock(context, timeoutMs + 30_000L)
        val executionHolder = arrayOfNulls<ActiveExecution>(1)

        val job = scope.launch {
            try {
                executeInternal(
                    context = context,
                    task = task,
                    runId = runId,
                    triggerSource = triggerSource,
                    scheduledForAt = scheduledForAt,
                    startedAt = startedAt,
                    advanceSchedule = advanceSchedule,
                    timeoutMs = timeoutMs,
                    executionHolder = executionHolder,
                )
            } catch (cancelled: CancellationException) {
                val active = executionHolder[0]
                if (active?.userCancelled?.get() == true) {
                    finishRun(
                        context = context,
                        task = task,
                        runId = runId,
                        triggerSource = triggerSource,
                        scheduledForAt = scheduledForAt,
                        startedAt = startedAt,
                        advanceSchedule = advanceSchedule,
                        status = ScheduledTaskRunStatus.CANCELLED,
                        summary = "已手动停止本次执行",
                        archiveConversationKey = targetConversationId(task, runId),
                        modelLabel = "",
                        shouldNotifyResult = false,
                    )
                }
                throw cancelled
            } catch (failure: Throwable) {
                AndroidAgentLogger.warn("Scheduled task execution crashed: type=${failure.safeLogType()}")
                val reason = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
                finishRun(
                    context = context,
                    task = task,
                    runId = runId,
                    triggerSource = triggerSource,
                    scheduledForAt = scheduledForAt,
                    startedAt = startedAt,
                    advanceSchedule = advanceSchedule,
                    status = ScheduledTaskRunStatus.FAILED,
                    summary = reason.take(300),
                    archiveConversationKey = targetConversationId(task, runId),
                    modelLabel = "",
                    shouldNotifyResult = false,
                )
            } finally {
                ScheduledTaskRunReportRegistry.clear(runId)
                activeByTaskId.remove(task.id)
                publishActiveTasks()
                if (needForegroundLease) AgentExecutionService.release(leaseId)
                releaseWakeLockSafely(wakeLock)
            }
        }

        val active = ActiveExecution(taskId = task.id, runId = runId, job = job)
        executionHolder[0] = active
        if (activeByTaskId.putIfAbsent(task.id, active) != null) {
            job.cancel()
            if (needForegroundLease) AgentExecutionService.release(leaseId)
            releaseWakeLockSafely(wakeLock)
            return false
        }
        publishActiveTasks()
        return true
    }

    private suspend fun executeInternal(
        context: Context,
        task: ScheduledTask,
        runId: String,
        triggerSource: ScheduledTaskTriggerSource,
        scheduledForAt: Long?,
        startedAt: Long,
        advanceSchedule: Boolean,
        timeoutMs: Long,
        executionHolder: Array<ActiveExecution?>,
    ) {
        val conversationKey = targetConversationId(task, runId)
        val baseConfig = resolveTaskModelConfig(context, task)
        if (baseConfig == null) {
            finishRun(
                context = context,
                task = task,
                runId = runId,
                triggerSource = triggerSource,
                scheduledForAt = scheduledForAt,
                startedAt = startedAt,
                advanceSchedule = advanceSchedule,
                status = ScheduledTaskRunStatus.FAILED,
                summary = "未配置可用模型，请先在设置中配置并启用模型",
                archiveConversationKey = conversationKey,
                modelLabel = "",
                shouldNotifyResult = false,
            )
            return
        }

        val effortOverride: ReasoningEffort? = task.resolvedReasoningEffort
        val modelConfig = if (effortOverride != null) {
            baseConfig.copy(
                reasoningEffort = effortOverride,
                thinkingEnabled = effortOverride != ReasoningEffort.OFF,
            )
        } else {
            baseConfig
        }

        // 先落 RUNNING 记录，确保详情页时间线立即可见。
        ScheduledTaskRepository.recordRunStarted(
            ScheduledTaskRun(
                id = runId,
                taskId = task.id,
                triggerSource = triggerSource,
                scheduledForAt = scheduledForAt,
                startedAt = startedAt,
                status = ScheduledTaskRunStatus.RUNNING,
                archiveConversationKey = conversationKey,
                modelLabel = modelConfig.model,
            ),
            context = context,
        )

        val history = if (task.sessionMode == ScheduledTaskSessionMode.DEDICATED) {
            ProactiveCompanion.ensureConversationExists(context, conversationKey)
            ProactiveCompanion.loadRecentHistory(context, conversationKey)
        } else {
            emptyList()
        }

        val runContext = ScheduledTaskRunContext(
            taskId = task.id,
            taskName = task.name,
            runId = runId,
            triggerSource = triggerSource,
            deliveryMode = task.deliveryMode,
            showRunningNotification = task.showRunningNotification,
            sessionMode = task.sessionMode,
            dedicatedConversationKey = conversationKey,
            capabilities = task.capabilities,
            memo = task.memo,
            scheduledForAt = scheduledForAt,
            startedAt = startedAt,
            isProactivePreset = task.isProactivePreset,
            presetKind = task.presetKind,
        )

        val request = AgentRuntimeWire.RunRequest(
            runId = runId,
            prompt = task.prompt,
            config = modelConfig,
            images = emptyList(),
            history = history,
            handoff = AgentRuntimeWire.EntryHandoff(
                id = runId,
                source = AgentRuntimeWire.ETA_SCHEDULED_HANDOFF_SOURCE,
                payload = runContext.toPayloadJson().toString(),
            ),
            modelSessionId = conversationKey,
            allowUnmeasuredContextSend = true,
        )

        val client = AgentRuntimeClient(context, AndroidAgentLogger)
        val result = withTimeoutOrNull(timeoutMs) {
            client.run(
                request = request,
                onEvent = {},
                isStopRequested = {
                    val active = executionHolder[0]
                    active?.userCancelled?.get() == true || active?.timedOut?.get() == true
                },
            )
        }

        if (result == null) {
            executionHolder[0]?.timedOut?.set(true)
            runCatching { client.cancelRun(runId) }
            finishRun(
                context = context,
                task = task,
                runId = runId,
                triggerSource = triggerSource,
                scheduledForAt = scheduledForAt,
                startedAt = startedAt,
                advanceSchedule = advanceSchedule,
                status = ScheduledTaskRunStatus.TIMEOUT,
                summary = "执行超过 ${timeoutMs / 1000L} 秒已中止",
                archiveConversationKey = conversationKey,
                modelLabel = modelConfig.model,
                shouldNotifyResult = false,
            )
            return
        }

        val report = ScheduledTaskRunReportRegistry.get(runId)
        val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        if (!result.ok) {
            val errorText = result.error?.takeIf { it.isNotBlank() } ?: "执行失败"
            finishRun(
                context = context,
                task = task,
                runId = runId,
                triggerSource = triggerSource,
                scheduledForAt = scheduledForAt,
                startedAt = startedAt,
                advanceSchedule = advanceSchedule,
                status = ScheduledTaskRunStatus.FAILED,
                summary = errorText.take(300),
                archiveConversationKey = conversationKey,
                modelLabel = modelConfig.model,
                shouldNotifyResult = false,
            )
            return
        }

        val isNoChange = resolveNoChangeDecision(
            deliveryMode = task.deliveryMode,
            report = report,
            content = result.content,
        )
        val finalStatus = if (isNoChange) ScheduledTaskRunStatus.NO_CHANGE else ScheduledTaskRunStatus.DELIVERED
        val summaryText = report?.summary?.takeIf { it.isNotBlank() }
            ?: result.content.trim().lineSequence().firstOrNull { it.isNotBlank() }?.take(140)
            ?: if (isNoChange) "未发现需要提醒的新变化" else "已完成"
        val shouldNotify = when (task.deliveryMode) {
            ScheduledTaskDeliveryMode.ALWAYS -> true
            ScheduledTaskDeliveryMode.ON_CHANGE -> !isNoChange
            ScheduledTaskDeliveryMode.SILENT -> false
        }
        AndroidAgentLogger.info(
            "Scheduled task finish: task=${task.id} mode=${task.deliveryMode.wireValue} " +
                "report=${report?.outcome ?: "none"} noChange=$isNoChange notify=$shouldNotify " +
                "contentChars=${result.content.length}",
        )

        // DEDICATED 且有实质输出时写入固定伴侣会话（no_change 保持静默不刷屏）。
        if (task.sessionMode == ScheduledTaskSessionMode.DEDICATED && !isNoChange && result.content.isNotBlank()) {
            ProactiveCompanion.appendAssistantMessage(
                context = context,
                conversationId = conversationKey,
                title = ProactiveCompanion.CONVERSATION_TITLE,
                assistantContent = result.content,
                durationMs = durationMs,
            )
        }
        finishRun(
            context = context,
            task = task,
            runId = runId,
            triggerSource = triggerSource,
            scheduledForAt = scheduledForAt,
            startedAt = startedAt,
            advanceSchedule = advanceSchedule,
            status = finalStatus,
            summary = summaryText,
            archiveConversationKey = conversationKey,
            modelLabel = modelConfig.model,
            shouldNotifyResult = shouldNotify,
        )
    }

    private suspend fun finishRun(
        context: Context,
        task: ScheduledTask,
        runId: String,
        triggerSource: ScheduledTaskTriggerSource,
        scheduledForAt: Long?,
        startedAt: Long,
        advanceSchedule: Boolean,
        status: ScheduledTaskRunStatus,
        summary: String,
        archiveConversationKey: String,
        modelLabel: String,
        shouldNotifyResult: Boolean,
    ) {
        val finishedAt = System.currentTimeMillis()
        val provisionalRun = ScheduledTaskRun(
            id = runId,
            taskId = task.id,
            triggerSource = triggerSource,
            scheduledForAt = scheduledForAt,
            startedAt = startedAt,
            finishedAt = finishedAt,
            status = status,
            summary = summary.take(300),
            notified = false,
            archiveConversationKey = archiveConversationKey,
            modelLabel = modelLabel,
        )
        val notified = when {
            shouldNotifyResult && status == ScheduledTaskRunStatus.DELIVERED -> {
                ScheduledTaskNotificationManager.notifyResult(context, task, provisionalRun, summary)
            }
            else -> false
        }
        val commit = ScheduledTaskRepository.recordRunFinished(
            run = provisionalRun.copy(notified = notified),
            advanceSchedule = advanceSchedule,
            nowMs = finishedAt,
            context = context,
        )
        if (status.countsAsFailure && commit != null) {
            ScheduledTaskNotificationManager.notifyFailureOrAutoDisabled(
                context = context,
                task = commit.task,
                reason = commit.task.autoDisabledReason ?: summary,
                autoDisabled = commit.autoDisabledNow,
            )
        }
        ScheduledTaskAlarmScheduler.syncNextAlarm(context, finishedAt)
    }

    private suspend fun recordSkippedAndAdvance(
        context: Context,
        task: ScheduledTask,
        triggerSource: ScheduledTaskTriggerSource,
        scheduledForAt: Long?,
        reason: String,
    ) {
        val now = System.currentTimeMillis()
        ScheduledTaskRepository.recordRunFinished(
            run = ScheduledTaskRun(
                id = "sched-skip-${UUID.randomUUID()}",
                taskId = task.id,
                triggerSource = triggerSource,
                scheduledForAt = scheduledForAt,
                startedAt = now,
                finishedAt = now,
                status = ScheduledTaskRunStatus.SKIPPED,
                summary = reason.take(300),
                notified = false,
                archiveConversationKey = targetConversationId(task, ""),
            ),
            advanceSchedule = true,
            nowMs = now,
            context = context,
        )
    }

    private fun targetConversationId(task: ScheduledTask, runId: String): String =
        when (task.sessionMode) {
            ScheduledTaskSessionMode.DEDICATED ->
                task.dedicatedConversationKey?.takeIf { it.isNotBlank() } ?: ProactiveCompanion.CONVERSATION_ID
            ScheduledTaskSessionMode.ISOLATED -> runId.ifBlank { ProactiveCompanion.CONVERSATION_ID }
        }

    private suspend fun resolveTaskModelConfig(
        context: Context,
        task: ScheduledTask,
    ): AgentModelClient.ModelConfig? {
        Prefs.initLocal(context.applicationContext)
        val customModelId = task.modelId?.takeIf { it.isNotBlank() }
        val resolved = if (customModelId != null) {
            val provider = ProviderRepository.providerByModelId(customModelId)?.takeIf { it.isEnabled }
            val model = provider?.models?.firstOrNull { it.id == customModelId && it.isEnabled }
            if (provider != null && model != null) {
                RuntimeConfigRepository.buildRuntimeConfig(provider, model, AssistantRepository.active())
            } else {
                RuntimeConfigRepository.currentRuntimeConfig()
            }
        } else {
            RuntimeConfigRepository.currentRuntimeConfig()
        } ?: return null
        // RuntimeConfigRepository.buildRuntimeConfig 不读取工具总开关，ModelConfig.personalTools 与
        // terminalTools 默认均为 false；这里必须对齐主界面（AgentAppState.kt）从本地 Prefs 显式灌入。
        return resolved.copy(
            errorReconnectPolicy = SettingsDataStore.settings().errorReconnectPolicy.persistedValue,
            terminalTools = Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS),
            browserTools = Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS),
            screenTools = Prefs.isEnabled(Prefs.Keys.AGENT_SCREEN_TOOLS),
            deviceTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_TOOLS),
            personalTools = Prefs.isEnabled(Prefs.Keys.AGENT_PERSONAL_TOOLS),
        )
    }

    private fun isDeviceLocked(context: Context): Boolean =
        runCatching {
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        }.getOrDefault(false)

    private fun canRunWithoutForegroundService(context: Context): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        return power?.isIgnoringBatteryOptimizations(context.packageName) == true || RootAccess.isGranted
    }

    private fun acquireBoundedWakeLock(context: Context, timeoutMs: Long): PowerManager.WakeLock? =
        runCatching {
            val power = context.getSystemService(PowerManager::class.java) ?: return null
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "eta:scheduled_task").apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        }.getOrNull()

    private fun releaseWakeLockSafely(wakeLock: PowerManager.WakeLock?) {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock.release()
        }
    }

    private fun publishActiveTasks() {
        _activeTaskIds.value = activeByTaskId.keys.toSet()
    }

    /**
     * 判定 `ON_CHANGE` 模式本次是否保持静默：
     * - 优先信任模型显式上报的 [ScheduledTaskRunReportRegistry.Report]；
     * - 若模型在无变化收尾时遗漏调用 `scheduled_task_report`，则对空白或简短明确的
     *   「无变化/无需提醒」结语（且不含日历改动或待提醒冲突关键词）兜底判为静默。
     */
    internal fun resolveNoChangeDecision(
        deliveryMode: ScheduledTaskDeliveryMode,
        report: ScheduledTaskRunReportRegistry.Report?,
        content: String,
    ): Boolean {
        if (deliveryMode != ScheduledTaskDeliveryMode.ON_CHANGE) return false
        if (report != null) return report.isNoChange
        val clean = content.trim()
        if (clean.isBlank()) return true
        if (clean.length > 600) return false
        // 先剔除「时间冲突」的否定表述（如没有/没有发现/未发现时间冲突），避免命中子串而误判为非静默。
        val withoutNegatedConflict = clean.replace(NEGATED_CONFLICT_REGEX, "")
        val hasActionOrAlert = EXPLICIT_ALERT_MARKERS.any { withoutNegatedConflict.contains(it, ignoreCase = true) }
        if (hasActionOrAlert) return false
        return EXPLICIT_NO_CHANGE_MARKERS.any { clean.contains(it, ignoreCase = true) }
    }

    private val EXPLICIT_NO_CHANGE_MARKERS = listOf(
        "无新需提醒",
        "没有需要提醒",
        "未发现需要提醒",
        "暂无需要提醒",
        "无需要提醒",
        "无需提醒",
        "暂无需提醒",
        "不需要提醒",
        "无需打扰",
        "无需推送",
        "无需操作",
        "未发现新变化",
        "没有新变化",
        "暂无新变化",
        "没有新的变化",
        "无明显变化",
        "无变化",
        "无新增",
        "没有冲突",
        "无冲突",
        "未发现冲突",
        "未发现异常",
        "日程为空",
        "暂无日程",
        "没有日程",
        "暂无安排",
        "没有安排",
        "一切正常",
        "保持静默",
        "no_change",
        "no changes",
        "no new changes",
        "nothing new",
        "nothing to report",
    )

    /** 「时间冲突」前的常见否定词与可选修饰词（没有/没有发现/未发现/无任何等）。 */
    private val NEGATED_CONFLICT_REGEX = Regex("(?:没有|未发现|无|并无|不存在)(?:发现|任何|其他)?时间冲突")

    private val EXPLICIT_ALERT_MARKERS = listOf(
        "已创建",
        "已为你创建",
        "已新增",
        "已修改",
        "已更新日历",
        "已更新日程",
        "已更新事件",
        "已更新提醒",
        "已删除",
        "已添加",
        "已安排",
        "已设置",
        "时间冲突",
        "即将开始",
    )
}
