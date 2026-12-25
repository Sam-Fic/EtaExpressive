package io.github.mangi.eta.agent.scheduler

import java.util.concurrent.ConcurrentHashMap

/**
 * 定时任务运行期结构化汇报登记表（移植自上游 `Mangi-11/Eta`）。
 *
 * 模型在 `on_change` 等模式下调用 `scheduled_task_report` 时将结论写入此处，
 * [ScheduledTaskRunner] 在终态收口时按 [runId] 读取并清理。
 */
internal object ScheduledTaskRunReportRegistry {
    data class Report(
        val outcome: String,
        val summary: String,
    ) {
        val isNoChange: Boolean get() = outcome.equals("no_change", ignoreCase = true)
    }

    private val reports = ConcurrentHashMap<String, Report>()

    fun record(runId: String, outcome: String, summary: String) {
        if (runId.isBlank()) return
        reports[runId] = Report(outcome = outcome.trim().lowercase(), summary = summary.trim().take(300))
    }

    fun get(runId: String): Report? = reports[runId]

    fun clear(runId: String) {
        reports.remove(runId)
    }
}
