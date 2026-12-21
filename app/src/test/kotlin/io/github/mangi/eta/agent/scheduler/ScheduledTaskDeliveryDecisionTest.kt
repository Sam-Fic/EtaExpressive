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
