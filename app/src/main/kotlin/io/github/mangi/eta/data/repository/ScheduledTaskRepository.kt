package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.agent.scheduler.ProactiveCompanion
import io.github.mangi.eta.agent.scheduler.ScheduledTaskAlarmScheduler
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 定时任务与运行历史仓库。
 *
 * 为避免改动本仓 Room v45 schema（`exportSchema = true`），采用 `filesDir/scheduled_tasks/`
 * 下的原子 JSON 文件存储（写临时文件后 `renameTo` 覆盖），同时对外保持与上游
 * `Mangi-11/Eta` `ScheduledTaskRepository` 一致的语义与状态流。
 */
internal object ScheduledTaskRepository {
    private const val DIR_NAME = "scheduled_tasks"
    private const val TASKS_FILE = "tasks.json"
    private const val RUNS_FILE = "runs.json"
    private const val MAX_RUNS_TOTAL = 500
    private const val MAX_RUNS_PER_TASK = 80

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val _tasks = MutableStateFlow<List<ScheduledTask>>(emptyList())
    val tasks: StateFlow<List<ScheduledTask>> = _tasks.asStateFlow()

    private val _runs = MutableStateFlow<List<ScheduledTaskRun>>(emptyList())
    val runs: StateFlow<List<ScheduledTaskRun>> = _runs.asStateFlow()

    @Volatile
    private var loaded = false

    data class CommitResult(
        val task: ScheduledTask,
        val autoDisabledNow: Boolean,
    )

    private fun storeDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply {
            if (!exists()) mkdirs()
        }

    private fun ensureLoadedLocked(context: Context) {
        if (loaded) return
        val dir = storeDir(context)
        val loadedTasks = readListLocked<ScheduledTask>(File(dir, TASKS_FILE))
        val loadedRuns = readListLocked<ScheduledTaskRun>(File(dir, RUNS_FILE))
        _tasks.value = sortTasks(loadedTasks)
        _runs.value = loadedRuns.sortedByDescending { it.startedAt }
        loaded = true
    }

    private inline fun <reified T> readListLocked(file: File): List<T> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) emptyList() else json.decodeFromString<List<T>>(raw)
        }.getOrElse { failure ->
            AndroidAgentLogger.warn("Scheduled store read failed (${file.name}): type=${failure.safeLogType()}")
            emptyList()
        }
    }

    private inline fun <reified T> writeListAtomicallyLocked(file: File, items: List<T>) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        val content = json.encodeToString(items)
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun sortTasks(list: List<ScheduledTask>): List<ScheduledTask> =
        list.sortedWith(
            compareByDescending<ScheduledTask> { it.isProactivePreset }
                .thenByDescending { it.enabled }
                .thenBy { it.nextRunAt ?: Long.MAX_VALUE }
                .thenByDescending { it.updatedAt },
        )

    private fun saveTasksLocked(context: Context, list: List<ScheduledTask>) {
        val sorted = sortTasks(list)
        writeListAtomicallyLocked(File(storeDir(context), TASKS_FILE), sorted)
        _tasks.value = sorted
    }

    private fun saveRunsLocked(context: Context, list: List<ScheduledTaskRun>) {
        val trimmed = list.sortedByDescending { it.startedAt }.take(MAX_RUNS_TOTAL)
        writeListAtomicallyLocked(File(storeDir(context), RUNS_FILE), trimmed)
        _runs.value = trimmed
    }

    /** 幂等加载并补齐 3 个 DOT 内置主动规划预设（默认关闭，需用户显式开启）。 */
    suspend fun ensureProactivePresets(context: Context): List<ScheduledTask> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            synchronized(lock) {
                ensureLoadedLocked(context)
                val current = _tasks.value.toMutableList()
                val existingIds = current.map { it.id }.toSet()
                var changed = false
                for (preset in ProactiveCompanion.defaultPresets(now)) {
                    if (preset.id !in existingIds) {
                        current += preset
                        changed = true
                    }
                }
                if (changed) saveTasksLocked(context, current)
                _tasks.value
            }
        }

    suspend fun allTasks(context: Context): List<ScheduledTask> =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                _tasks.value
            }
        }

    suspend fun getTask(id: String, context: Context): ScheduledTask? =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                _tasks.value.firstOrNull { it.id == id }
            }
        }

    suspend fun runsForTask(taskId: String, context: Context, limit: Int = 40): List<ScheduledTaskRun> =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                _runs.value.asSequence()
                    .filter { it.taskId == taskId }
                    .take(limit)
                    .toList()
            }
        }

    suspend fun dueTasks(nowMs: Long, context: Context): List<ScheduledTask> =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                _tasks.value.filter { it.enabled && it.nextRunAt != null && it.nextRunAt <= nowMs }
                    .sortedBy { it.nextRunAt }
            }
        }

    suspend fun nextEnabledTask(context: Context): ScheduledTask? =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                _tasks.value
                    .filter { it.enabled && it.nextRunAt != null }
                    .minByOrNull { it.nextRunAt ?: Long.MAX_VALUE }
            }
        }

    /** 新建或更新任务，并自动重算 `nextRunAt` 与同步主闹钟。 */
    suspend fun upsertTask(
        task: ScheduledTask,
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        rescheduleAlarm: Boolean = true,
    ): ScheduledTask {
        val saved = withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                val normalizedId = task.id.ifBlank { "task-${UUID.randomUUID()}" }
                val nextRun = if (task.enabled) {
                    ScheduledTaskScheduleCalculator.computeNextRunAt(
                        schedule = task.schedule,
                        afterMs = nowMs,
                        quietHours = task.quietHours,
                    )
                } else {
                    null
                }
                val existing = _tasks.value.firstOrNull { it.id == normalizedId }
                val updated = task.copy(
                    id = normalizedId,
                    name = task.name.trim(),
                    prompt = task.prompt.trim(),
                    timeoutSeconds = task.timeoutSeconds.coerceIn(
                        ScheduledTask.MIN_TIMEOUT_SECONDS,
                        ScheduledTask.MAX_TIMEOUT_SECONDS,
                    ),
                    memo = task.memo.take(ScheduledTask.MAX_MEMO_CHARS),
                    nextRunAt = nextRun,
                    autoDisabledReason = if (task.enabled) null else task.autoDisabledReason,
                    consecutiveFailures = if (task.enabled && existing?.enabled == false) 0 else task.consecutiveFailures,
                    createdAt = existing?.createdAt?.takeIf { it > 0L } ?: nowMs,
                    updatedAt = nowMs,
                )
                val list = _tasks.value.filterNot { it.id == normalizedId } + updated
                saveTasksLocked(context, list)
                updated
            }
        }
        if (rescheduleAlarm) {
            ScheduledTaskAlarmScheduler.syncNextAlarm(context, nowMs)
        }
        return saved
    }

    suspend fun setTaskEnabled(
        id: String,
        enabled: Boolean,
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): ScheduledTask? {
        val updated = withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                val target = _tasks.value.firstOrNull { it.id == id } ?: return@synchronized null
                val nextRun = if (enabled) {
                    ScheduledTaskScheduleCalculator.computeNextRunAt(
                        schedule = target.schedule,
                        afterMs = nowMs,
                        quietHours = target.quietHours,
                    )
                } else {
                    null
                }
                val copy = target.copy(
                    enabled = enabled,
                    nextRunAt = nextRun,
                    consecutiveFailures = if (enabled) 0 else target.consecutiveFailures,
                    autoDisabledReason = if (enabled) null else target.autoDisabledReason,
                    updatedAt = nowMs,
                )
                saveTasksLocked(context, _tasks.value.filterNot { it.id == id } + copy)
                copy
            }
        }
        ScheduledTaskAlarmScheduler.syncNextAlarm(context, nowMs)
        return updated
    }

    /** 批量启停 3 个 DOT 内置预设。 */
    suspend fun setProactivePresetsEnabled(
        enabled: Boolean,
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): List<ScheduledTask> {
        ensureProactivePresets(context)
        val result = withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                val updated = _tasks.value.map { task ->
                    if (!task.isProactivePreset) {
                        task
                    } else {
                        val nextRun = if (enabled) {
                            ScheduledTaskScheduleCalculator.computeNextRunAt(
                                schedule = task.schedule,
                                afterMs = nowMs,
                                quietHours = task.quietHours,
                            )
                        } else {
                            null
                        }
                        task.copy(
                            enabled = enabled,
                            nextRunAt = nextRun,
                            consecutiveFailures = if (enabled) 0 else task.consecutiveFailures,
                            autoDisabledReason = if (enabled) null else task.autoDisabledReason,
                            updatedAt = nowMs,
                        )
                    }
                }
                saveTasksLocked(context, updated)
                _tasks.value
            }
        }
        ScheduledTaskAlarmScheduler.syncNextAlarm(context, nowMs)
        return result
    }

    suspend fun deleteTask(id: String, context: Context): Boolean {
        val deleted = withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                val exists = _tasks.value.any { it.id == id }
                if (!exists) return@synchronized false
                saveTasksLocked(context, _tasks.value.filterNot { it.id == id })
                saveRunsLocked(context, _runs.value.filterNot { it.taskId == id })
                true
            }
        }
        if (deleted) {
            ScheduledTaskAlarmScheduler.syncNextAlarm(context)
        }
        return deleted
    }

    suspend fun updateMemo(
        taskId: String,
        content: String,
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) {
            ensureLoadedLocked(context)
            val target = _tasks.value.firstOrNull { it.id == taskId } ?: return@synchronized false
            val copy = target.copy(
                memo = content.take(ScheduledTask.MAX_MEMO_CHARS),
                memoUpdatedAt = nowMs,
                updatedAt = nowMs,
            )
            saveTasksLocked(context, _tasks.value.filterNot { it.id == taskId } + copy)
            true
        }
    }

    suspend fun recordRunStarted(run: ScheduledTaskRun, context: Context) {
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                val withoutSame = _runs.value.filterNot { it.id == run.id }
                val perTask = withoutSame.filter { it.taskId == run.taskId }.take(MAX_RUNS_PER_TASK - 1)
                val others = withoutSame.filterNot { it.taskId == run.taskId }
                saveRunsLocked(context, listOf(run) + perTask + others)
            }
        }
    }

    /** 结算一次运行记录：更新任务状态、连续失败熔断与下次触发时间。 */
    suspend fun recordRunFinished(
        run: ScheduledTaskRun,
        advanceSchedule: Boolean,
        nowMs: Long,
        context: Context,
    ): CommitResult? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            ensureLoadedLocked(context)
            val task = _tasks.value.firstOrNull { it.id == run.taskId } ?: return@synchronized null
            val runs = _runs.value.filterNot { it.id == run.id }
            val perTask = runs.filter { it.taskId == run.taskId }.take(MAX_RUNS_PER_TASK - 1)
            val others = runs.filterNot { it.taskId == run.taskId }
            saveRunsLocked(context, listOf(run) + perTask + others)

            val newFailures = when {
                run.status.isSuccess -> 0
                run.status.countsAsFailure -> task.consecutiveFailures + 1
                else -> task.consecutiveFailures
            }
            val autoDisabledNow = task.enabled &&
                run.status.countsAsFailure &&
                newFailures >= ScheduledTask.MAX_CONSECUTIVE_FAILURES
            val isOnceDone = advanceSchedule &&
                task.schedule.kind == ScheduledTaskTriggerKind.ONCE &&
                run.status != ScheduledTaskRunStatus.SKIPPED
            val shouldKeepEnabled = when {
                autoDisabledNow -> false
                isOnceDone -> false
                else -> task.enabled
            }
            val nextRunAt = when {
                !shouldKeepEnabled -> null
                advanceSchedule -> ScheduledTaskScheduleCalculator.computeNextRunAt(
                    schedule = task.schedule,
                    afterMs = nowMs,
                    quietHours = task.quietHours,
                )
                else -> task.nextRunAt
            }
            val disableReason = when {
                autoDisabledNow -> "连续失败 $newFailures 次已自动停用：${run.summary.take(120)}"
                else -> task.autoDisabledReason
            }
            val updated = task.copy(
                enabled = shouldKeepEnabled,
                nextRunAt = nextRunAt,
                lastRunAt = run.finishedAt ?: nowMs,
                lastStatus = run.status,
                lastSummary = run.summary.take(300),
                consecutiveFailures = newFailures,
                autoDisabledReason = disableReason,
                updatedAt = nowMs,
            )
            saveTasksLocked(context, _tasks.value.filterNot { it.id == task.id } + updated)
            CommitResult(task = updated, autoDisabledNow = autoDisabledNow)
        }
    }

    /** 进程重启 / 开机 / 修改系统时间或时区后对账残留状态并重排主闹钟。 */
    suspend fun reconcileAfterRestartOrClockChange(
        recomputeAllSchedules: Boolean,
        rescheduleAlarm: Boolean,
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                ensureLoadedLocked(context)
                // 把遗留的 RUNNING 记录收口为取消，防止界面长期卡在「运行中」。
                var runsChanged = false
                val cleanedRuns = _runs.value.map { run ->
                    if (run.status == ScheduledTaskRunStatus.RUNNING) {
                        runsChanged = true
                        run.copy(
                            status = ScheduledTaskRunStatus.CANCELLED,
                            finishedAt = nowMs,
                            summary = run.summary.ifBlank { "进程重启，本次执行已中断" },
                        )
                    } else {
                        run
                    }
                }
                if (runsChanged) saveRunsLocked(context, cleanedRuns)

                var tasksChanged = false
                val reconciled = _tasks.value.map { task ->
                    if (!task.enabled) {
                        if (task.nextRunAt != null) {
                            tasksChanged = true
                            task.copy(nextRunAt = null, updatedAt = nowMs)
                        } else {
                            task
                        }
                    } else if (recomputeAllSchedules || task.nextRunAt == null) {
                        val next = ScheduledTaskScheduleCalculator.computeNextRunAt(
                            schedule = task.schedule,
                            afterMs = nowMs,
                            quietHours = task.quietHours,
                        )
                        tasksChanged = true
                        task.copy(nextRunAt = next, updatedAt = nowMs)
                    } else {
                        task
                    }
                }
                if (tasksChanged) saveTasksLocked(context, reconciled)
            }
        }
        if (rescheduleAlarm) {
            ScheduledTaskAlarmScheduler.syncNextAlarm(context, nowMs)
        }
    }
}
