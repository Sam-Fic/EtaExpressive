package io.github.mangi.eta.agent.scheduler

import android.content.Context
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * 定时任务模型工具执行器（移植自上游 `Mangi-11/Eta`，适配本仓原子 JSON 仓库与 DOT 预设）。
 *
 * 处理常规对话中的 `scheduled_tasks` 管理调用，以及定时任务执行期的
 * `scheduled_task_update_memo` / `scheduled_task_report` 自作用域调用。
 */
internal class ScheduledTaskToolExecutor(
    context: Context,
    private val activeRunContext: ScheduledTaskRunContext? = null,
) {
    private val appContext = context.applicationContext

    fun execute(call: AgentModelClient.ToolCall): AgentModelClient.ToolResult = when (call.name) {
        ScheduledTaskToolCatalog.TOOL_MANAGE -> executeManage(call)
        ScheduledTaskToolCatalog.TOOL_UPDATE_MEMO,
        ScheduledTaskToolCatalog.TOOL_REPORT,
        -> executeSelfRun(call)
        else -> errorJson("UNKNOWN_TOOL", "未知的定时任务工具：${call.name}")
    }

    fun executeManage(call: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        if (activeRunContext != null) {
            return errorJson("FORBIDDEN_IN_SCHEDULED_RUN", "定时任务执行期间不允许创建或修改其他定时任务")
        }
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrElse {
            return errorJson("INVALID_ARGUMENTS", "工具参数不是合法的 JSON 对象")
        }
        val action = args.optString("action").trim().lowercase()
        return runBlocking {
            ScheduledTaskRepository.ensureProactivePresets(appContext)
            when (action) {
                "list" -> handleList()
                "create" -> handleCreate(args)
                "update" -> handleUpdate(args)
                "delete" -> handleDelete(args)
                "run_now" -> handleRunNow(args)
                else -> errorJson("INVALID_ACTION", "不支持的 action：$action")
            }
        }
    }

    fun executeSelfRun(call: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        val ctx = activeRunContext
            ?: return errorJson("NOT_IN_SCHEDULED_RUN", "当前不在定时任务执行上下文中")
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrElse {
            return errorJson("INVALID_ARGUMENTS", "工具参数不是合法的 JSON 对象")
        }
        return when (call.name) {
            ScheduledTaskToolCatalog.TOOL_UPDATE_MEMO -> {
                val content = args.optString("content", "")
                val saved = runBlocking {
                    ScheduledTaskRepository.updateMemo(
                        taskId = ctx.taskId,
                        content = content,
                        context = appContext,
                    )
                }
                if (!saved) {
                    errorJson("TASK_NOT_FOUND", "当前定时任务已不存在")
                } else {
                    okJson(
                        JSONObject()
                            .put("saved_chars", content.take(ScheduledTask.MAX_MEMO_CHARS).length)
                            .put("message", "任务小记事本已更新"),
                    )
                }
            }
            ScheduledTaskToolCatalog.TOOL_REPORT -> {
                val outcomeRaw = args.optString("outcome")
                    .trim()
                    .lowercase()
                    .replace("-", "_")
                    .replace(" ", "_")
                if (outcomeRaw != "deliver" && outcomeRaw != "no_change") {
                    return errorJson("INVALID_OUTCOME", "outcome 仅支持 deliver 或 no_change")
                }
                val summary = args.optString("summary")
                    .trim()
                    .take(300)
                    .ifBlank {
                        if (outcomeRaw == "no_change") "无新需提醒事项" else "已完成"
                    }
                ScheduledTaskRunReportRegistry.record(
                    runId = ctx.runId,
                    outcome = outcomeRaw,
                    summary = summary,
                )
                okJson(
                    JSONObject()
                        .put("outcome", outcomeRaw)
                        .put("summary", summary),
                )
            }
            else -> errorJson("UNKNOWN_TOOL", "未知的定时任务工具：${call.name}")
        }
    }

    private suspend fun handleList(): AgentModelClient.ToolResult {
        val nowMs = System.currentTimeMillis()
        val tasks = ScheduledTaskRepository.allTasks(appContext)
        val health = ScheduledTaskHealthChecker.inspect(appContext)
        val array = JSONArray()
        tasks.forEach { task -> array.put(taskToSummaryJson(task, nowMs)) }
        return okJson(
            JSONObject()
                .put("count", tasks.size)
                .put("tasks", array)
                .put(
                    "background_health",
                    JSONObject()
                        .put("exact_alarm_granted", health.exactAlarmsAllowed)
                        .put("battery_unrestricted", health.ignoringBatteryOptimizations)
                        .put("notifications_enabled", health.notificationsEnabled),
                ),
        )
    }

    private suspend fun handleCreate(args: JSONObject): AgentModelClient.ToolResult {
        val nowMs = System.currentTimeMillis()
        val name = args.optString("name").trim()
        val prompt = args.optString("prompt").trim()
        if (name.isEmpty()) return errorJson("MISSING_NAME", "请提供任务名称 name")
        if (prompt.isEmpty()) return errorJson("MISSING_PROMPT", "请提供任务指令 prompt")

        val schedule = parseScheduleFromArgs(args, base = ScheduledTaskSchedule(), nowMs = nowMs)
            ?: return errorJson("INVALID_SCHEDULE", "排期参数无效，请检查触发类型与时间字段")
        val validationError = ScheduledTaskScheduleCalculator.validateSchedule(schedule, nowMs)
        if (validationError != null) {
            return errorJson("INVALID_SCHEDULE", validationError)
        }

        val deliveryMode = if (args.has("delivery_mode")) {
            ScheduledTaskDeliveryMode.fromWireValue(args.optString("delivery_mode"))
        } else {
            ScheduledTaskDeliveryMode.ALWAYS
        }
        val sessionMode = if (args.has("session_mode")) {
            ScheduledTaskSessionMode.fromWireValue(args.optString("session_mode"))
        } else {
            ScheduledTaskSessionMode.DEDICATED
        }
        val allowDeviceAction = args.optBoolean("allow_device_action", true)
        val allowGui = args.optBoolean("allow_gui", false)
        val showRunningNotification = args.optBoolean("show_running_notification", false)
        val enabled = args.optBoolean("enabled", true)
        val timeoutSeconds = args.optInt("timeout_seconds", ScheduledTask.DEFAULT_TIMEOUT_SECONDS)

        val saved = ScheduledTaskRepository.upsertTask(
            task = ScheduledTask(
                id = "task-${UUID.randomUUID()}",
                name = name,
                prompt = prompt,
                enabled = enabled,
                schedule = schedule,
                deliveryMode = deliveryMode,
                showRunningNotification = showRunningNotification,
                sessionMode = sessionMode,
                dedicatedConversationKey = if (sessionMode == ScheduledTaskSessionMode.DEDICATED) {
                    ProactiveCompanion.CONVERSATION_ID
                } else null,
                capabilities = ScheduledTaskCapabilities(
                    browserTools = true,
                    deviceReadTools = true,
                    deviceActionTools = allowDeviceAction,
                    terminalTools = false,
                    mcpTools = true,
                    guiTools = allowGui,
                ),
                timeoutSeconds = timeoutSeconds,
                createdAt = nowMs,
                updatedAt = nowMs,
            ),
            context = appContext,
            nowMs = nowMs,
        )
        return okJson(
            JSONObject()
                .put("message", "已创建定时任务")
                .put("task", taskToSummaryJson(saved, nowMs)),
        )
    }

    private suspend fun handleUpdate(args: JSONObject): AgentModelClient.ToolResult {
        val nowMs = System.currentTimeMillis()
        val taskId = args.optString("task_id").trim()
        if (taskId.isEmpty()) return errorJson("MISSING_TASK_ID", "请提供 task_id")
        val existing = ScheduledTaskRepository.getTask(taskId, appContext)
            ?: return errorJson("TASK_NOT_FOUND", "未找到任务：$taskId")

        val schedule = if (hasAnyScheduleArg(args)) {
            val parsed = parseScheduleFromArgs(args, base = existing.schedule, nowMs = nowMs)
                ?: return errorJson("INVALID_SCHEDULE", "排期参数无效")
            val validationError = ScheduledTaskScheduleCalculator.validateSchedule(parsed, nowMs)
            if (validationError != null) return errorJson("INVALID_SCHEDULE", validationError)
            parsed
        } else {
            existing.schedule
        }

        val updatedSessionMode = if (args.has("session_mode")) {
            ScheduledTaskSessionMode.fromWireValue(args.optString("session_mode"))
        } else {
            existing.sessionMode
        }
        val updated = existing.copy(
            name = if (args.has("name")) args.optString("name").trim().ifBlank { existing.name } else existing.name,
            prompt = if (args.has("prompt")) args.optString("prompt").trim().ifBlank { existing.prompt } else existing.prompt,
            enabled = if (args.has("enabled")) args.optBoolean("enabled", existing.enabled) else existing.enabled,
            schedule = schedule,
            deliveryMode = if (args.has("delivery_mode")) {
                ScheduledTaskDeliveryMode.fromWireValue(args.optString("delivery_mode"))
            } else {
                existing.deliveryMode
            },
            showRunningNotification = if (args.has("show_running_notification")) {
                args.optBoolean("show_running_notification", existing.showRunningNotification)
            } else {
                existing.showRunningNotification
            },
            sessionMode = updatedSessionMode,
            dedicatedConversationKey = if (updatedSessionMode == ScheduledTaskSessionMode.DEDICATED) {
                existing.dedicatedConversationKey?.takeIf { it.isNotBlank() } ?: ProactiveCompanion.CONVERSATION_ID
            } else {
                null
            },
            capabilities = existing.capabilities.copy(
                deviceActionTools = if (args.has("allow_device_action")) {
                    args.optBoolean("allow_device_action", existing.capabilities.deviceActionTools)
                } else {
                    existing.capabilities.deviceActionTools
                },
                guiTools = if (args.has("allow_gui")) {
                    args.optBoolean("allow_gui", existing.capabilities.guiTools)
                } else {
                    existing.capabilities.guiTools
                },
            ),
            timeoutSeconds = if (args.has("timeout_seconds")) {
                args.optInt("timeout_seconds", existing.timeoutSeconds)
            } else {
                existing.timeoutSeconds
            },
            updatedAt = nowMs,
        )
        val saved = ScheduledTaskRepository.upsertTask(updated, context = appContext, nowMs = nowMs)
        return okJson(
            JSONObject()
                .put("message", "已更新定时任务")
                .put("task", taskToSummaryJson(saved, nowMs)),
        )
    }

    private suspend fun handleDelete(args: JSONObject): AgentModelClient.ToolResult {
        val taskId = args.optString("task_id").trim()
        if (taskId.isEmpty()) return errorJson("MISSING_TASK_ID", "请提供 task_id")
        val deleted = ScheduledTaskRepository.deleteTask(taskId, appContext)
        return if (deleted) {
            okJson(JSONObject().put("deleted", true).put("task_id", taskId))
        } else {
            errorJson("TASK_NOT_FOUND", "未找到任务：$taskId")
        }
    }

    private suspend fun handleRunNow(args: JSONObject): AgentModelClient.ToolResult {
        val taskId = args.optString("task_id").trim()
        if (taskId.isEmpty()) return errorJson("MISSING_TASK_ID", "请提供 task_id")
        return when (ScheduledTaskRunner.triggerManualRun(appContext, taskId)) {
            ScheduledTaskRunner.ManualTriggerResult.Started ->
                okJson(JSONObject().put("started", true).put("task_id", taskId))
            ScheduledTaskRunner.ManualTriggerResult.AlreadyRunning ->
                errorJson("ALREADY_RUNNING", "该任务正在运行中")
            ScheduledTaskRunner.ManualTriggerResult.NotFound ->
                errorJson("TASK_NOT_FOUND", "未找到任务：$taskId")
        }
    }

    private fun hasAnyScheduleArg(args: JSONObject): Boolean =
        listOf("trigger_kind", "hour", "minute", "days_of_week", "interval_minutes", "delay_minutes", "trigger_at", "cron")
            .any { args.has(it) }

    private fun parseScheduleFromArgs(
        args: JSONObject,
        base: ScheduledTaskSchedule,
        nowMs: Long,
    ): ScheduledTaskSchedule? {
        val kind = if (args.has("trigger_kind")) {
            ScheduledTaskTriggerKind.fromWireValue(args.optString("trigger_kind"))
        } else {
            base.kind
        }
        val triggerAt = when {
            args.has("delay_minutes") -> {
                val delay = args.optInt("delay_minutes", 0)
                if (delay <= 0) return null
                nowMs + delay * 60_000L
            }
            args.has("trigger_at") -> {
                ScheduledTaskScheduleCalculator.parseIsoOrLocalDateTime(args.optString("trigger_at"))
                    ?: return null
            }
            else -> base.triggerAtEpochMs
        }
        val daysOfWeek = if (args.has("days_of_week")) {
            val arr = args.optJSONArray("days_of_week") ?: return null
            val parsed = linkedSetOf<Int>()
            for (i in 0 until arr.length()) {
                val v = arr.optInt(i, -1)
                if (v in 1..7) parsed += v
            }
            parsed
        } else {
            base.daysOfWeek
        }
        return ScheduledTaskSchedule(
            kind = kind,
            triggerAtEpochMs = triggerAt,
            hour = if (args.has("hour")) args.optInt("hour", base.hour) else base.hour,
            minute = if (args.has("minute")) args.optInt("minute", base.minute) else base.minute,
            daysOfWeek = daysOfWeek,
            intervalMinutes = if (args.has("interval_minutes")) {
                args.optInt("interval_minutes", base.intervalMinutes)
            } else {
                base.intervalMinutes
            },
            cronExpression = if (args.has("cron")) args.optString("cron").trim() else base.cronExpression,
            timezoneId = base.timezoneId,
        )
    }

    private fun taskToSummaryJson(task: ScheduledTask, nowMs: Long): JSONObject =
        JSONObject()
            .put("id", task.id)
            .put("name", task.name)
            .put("enabled", task.enabled)
            .put("is_proactive_preset", task.isProactivePreset)
            .put("preset_kind", task.presetKind)
            .put("schedule_text", ScheduledTaskScheduleCalculator.describeSchedule(task.schedule))
            .put("next_run_text", ScheduledTaskScheduleCalculator.formatNextRunLabel(task.nextRunAt, nowMs))
            .put("delivery_mode", task.deliveryMode.wireValue)
            .put("session_mode", task.sessionMode.wireValue)
            .put("last_status", task.lastStatus?.wireValue ?: "")
            .put("last_summary", task.lastSummary)
            .put("auto_disabled_reason", task.autoDisabledReason ?: "")

    private fun okJson(body: JSONObject): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(content = JSONObject().put("ok", true).put("data", body).toString())

    private fun errorJson(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("error_code", code)
                .put("message", message)
                .toString(),
        )
}
