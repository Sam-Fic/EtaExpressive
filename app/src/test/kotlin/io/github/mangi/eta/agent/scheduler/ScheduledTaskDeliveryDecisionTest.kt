package io.github.mangi.eta.agent.scheduler

import io.github.mangi.eta.agent.runtime.AgentConversationIdentity
import io.github.mangi.eta.agent.runtime.AgentRuntimeWire
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 定时任务交付静默判定与伴侣会话标识解析单测。
 */
class ScheduledTaskDeliveryDecisionTest {
    @Test
    fun resolveNoChangeDecisionRespectsExplicitReportAndFallback() {
        assertTrue(
            ScheduledTaskRunner.resolveNoChangeDecision(
                deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
                report = ScheduledTaskRunReportRegistry.Report("no_change", "无变化"),
                content = "即使模型写了一句收尾正文也不应通知",
            ),
        )
        assertFalse(
            ScheduledTaskRunner.resolveNoChangeDecision(
                deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
                report = ScheduledTaskRunReportRegistry.Report("deliver", "15:00 有会议"),
                content = "15:00 有会议",
            ),
        )
        // 模型漏调 scheduled_task_report 但明确输出无新变化 -> 兜底保持静默
        assertTrue(
            ScheduledTaskRunner.resolveNoChangeDecision(
                deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
                report = null,
                content = "已检查未来 6 小时日程，目前无新需提醒事项。",
            ),
        )
        // 更新了小记事本（Memo）但不应误判为日历改动而打破静默
        assertTrue(
            ScheduledTaskRunner.resolveNoChangeDecision(
                deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
                report = null,
                content = "已更新任务小记事本（Memo），当前无新需提醒事项。",
            ),
        )
        // 超过 180 字但明确表示无新变化的简短巡检总结 -> 仍应静默
        val longNoChange = "本次巡检已检查未来 6 小时的系统日历、核心记忆与最近对话记录，并与任务小记事本中的上次检查状态逐项对比。" +
            "当前时间段内没有任何待办临期、没有发现时间冲突，也没有需要调整的日历事件。" +
            "已将本次检查时间戳记录到小记事本中，整体日程安排平稳有序。" +
            "此外，最近对话中未出现新的临时约定或需跟进事项，因此目前无需提醒，本次巡检保持静默。" +
            "如后续有临近会议或日程变动需要同步，会在下次巡检时结合当前策略统一判断是否需要通知。"
        assertTrue(longNoChange.length > 180)
        assertTrue(
            ScheduledTaskRunner.resolveNoChangeDecision(
                deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
                report = null,
                content = longNoChange,
            ),
        )
        // 常见自然无变化表述 -> 静默
        assertTrue(
            ScheduledTaskRunner.resolveNoChangeDecision(
                deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
                report = null,
                content = "未来 6 小时日程为空，没有冲突，一切正常。",
            ),
        )
        assertTrue(
            ScheduledTaskRunner.resolveNoChangeDecision(
                deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
                report = null,
                content = "   ",
            ),
        )
        // 含真实日历改动时绝不误判为静默
        assertFalse(
            ScheduledTaskRunner.resolveNoChangeDecision(
                deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
                report = null,
                content = "已为你创建今天 15:00 同步日程，无新需提醒事项。",
            ),
        )
        assertFalse(
            ScheduledTaskRunner.resolveNoChangeDecision(
                deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
                report = null,
                content = "已更新日历：将下午同步会顺延 30 分钟，一切正常。",
            ),
        )
        // ALWAYS 模式即使上报 no_change 也不静默
        assertFalse(
            ScheduledTaskRunner.resolveNoChangeDecision(
                deliveryMode = ScheduledTaskDeliveryMode.ALWAYS,
                report = ScheduledTaskRunReportRegistry.Report("no_change", "无变化"),
                content = "无新需提醒事项",
            ),
        )
    }

    @Test
    fun reportToolSchemaAllowsOmittingSummary() {
        val array = org.json.JSONArray()
        ScheduledTaskToolCatalog.appendSelfRunTools(array)
        val reportFn = (0 until array.length())
            .map { array.getJSONObject(it).getJSONObject("function") }
            .single { it.getString("name") == ScheduledTaskToolCatalog.TOOL_REPORT }
        val required = reportFn.getJSONObject("parameters").getJSONArray("required")
        val requiredKeys = (0 until required.length()).map { required.getString(it) }
        assertEquals(listOf("outcome"), requiredKeys)
    }

    @Test
    fun conversationIdentityExtractsDedicatedCompanionForScheduledHandoff() {
        val dedicatedCtx = ScheduledTaskRunContext(
            taskId = "preset_heartbeat",
            taskName = "动态心跳与跟进提醒",
            runId = "sched-1",
            triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
            deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
            showRunningNotification = true,
            sessionMode = ScheduledTaskSessionMode.DEDICATED,
            dedicatedConversationKey = ProactiveCompanion.CONVERSATION_ID,
            capabilities = ScheduledTaskCapabilities(),
            memo = "",
            scheduledForAt = null,
            startedAt = 1_700_000_000_000L,
        )
        val dedicatedIdentity = AgentConversationIdentity.fromHandoff(
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "sched-1",
                source = AgentRuntimeWire.ETA_SCHEDULED_HANDOFF_SOURCE,
                payload = dedicatedCtx.toPayloadJson().toString(),
            ),
            fallbackRunId = "sched-1",
        )
        assertEquals(ProactiveCompanion.CONVERSATION_ID, dedicatedIdentity)

        val isolatedCtx = dedicatedCtx.copy(sessionMode = ScheduledTaskSessionMode.ISOLATED)
        val isolatedIdentity = AgentConversationIdentity.fromHandoff(
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "sched-2",
                source = AgentRuntimeWire.ETA_SCHEDULED_HANDOFF_SOURCE,
                payload = isolatedCtx.toPayloadJson().toString(),
            ),
            fallbackRunId = "sched-2",
        )
        assertEquals("run:sched-2", isolatedIdentity)
    }
}
