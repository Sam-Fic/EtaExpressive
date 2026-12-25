package io.github.mangi.eta.agent.scheduler

import android.content.Context
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskMisfirePolicy
import io.github.mangi.eta.data.model.ScheduledTaskQuietHours
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext

/**
 * DOT 主动伴侣层：固定专属会话管理与三大内置主动规划预设。
 *
 * 所有早晚规划简报与动态跟进提醒默认统一落在 [CONVERSATION_ID]（「日程伙伴」）同一条连续会话中，
 * 直接复用既有 Room `conversations` / `conversation_messages` 表，零 schema 改动。
 */
internal object ProactiveCompanion {
    const val CONVERSATION_ID = "companion_proactive_dot"
    const val CONVERSATION_TITLE = "日程伙伴"

    const val PRESET_ID_MORNING = "preset_dot_morning_brief"
    const val PRESET_ID_EVENING = "preset_dot_evening_review"
    const val PRESET_ID_HEARTBEAT = "preset_dot_heartbeat"

    const val KIND_MORNING = "morning_brief"
    const val KIND_EVENING = "evening_review"
    const val KIND_HEARTBEAT = "dynamic_heartbeat"

    /**
     * 后台写入专属会话（如早晚简报/动态心跳）后发送会话 ID，
     * 通知主界面 [io.github.mangi.eta.ui.app.AgentAppState] 从 Room 热刷新，避免内存缓存覆盖。
     */
    private val _conversationUpdates = MutableSharedFlow<String>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val conversationUpdates: SharedFlow<String> = _conversationUpdates.asSharedFlow()

    private const val MAX_HISTORY_MESSAGES = 16
    private const val MAX_HISTORY_CHARS = 8_000

    /** 高自主模式默认能力：允许读取与操作个人数据/日历，关闭锁屏高风险 GUI。 */
    private val AUTONOMOUS_CAPABILITIES = ScheduledTaskCapabilities(
        browserTools = true,
        deviceReadTools = true,
        deviceActionTools = true,
        terminalTools = false,
        mcpTools = true,
        guiTools = false,
    )

    /** 3 个内置 DOT 主动规划预设，默认关闭以防安装后未经确认偷跑后台额度。 */
    fun defaultPresets(nowMs: Long): List<ScheduledTask> = listOf(
        ScheduledTask(
            id = PRESET_ID_MORNING,
            name = "早间日程规划简报",
            prompt = "你是用户的专属日程伙伴。请先查询今天和明天的系统日历事件，并结合核心记忆与最近对话：" +
                "1) 梳理今天的时间线、空档与可能冲突；" +
                "2) 如有遗漏的关键待办、准备时间或冲突需要微调，直接调用日历工具创建/调整事件与提醒；" +
                "3) 给出简洁清晰的早间规划（今日 3 项重点 + 关键提醒），逐条列明任何实际改动过的日历事件。" +
                "最后调用 scheduled_task_report(outcome=\"deliver\", summary=\"...\") 提供 1 句早报摘要。",
            enabled = false,
            schedule = ScheduledTaskSchedule(
                kind = ScheduledTaskTriggerKind.DAILY,
                hour = 8,
                minute = 30,
            ),
            misfirePolicy = ScheduledTaskMisfirePolicy.RUN_ONCE_WITHIN_WINDOW,
            misfireWindowMinutes = 180,
            quietHours = ScheduledTaskQuietHours(enabled = false),
            deliveryMode = ScheduledTaskDeliveryMode.ALWAYS,
            sessionMode = ScheduledTaskSessionMode.DEDICATED,
            dedicatedConversationKey = CONVERSATION_ID,
            capabilities = AUTONOMOUS_CAPABILITIES,
            isProactivePreset = true,
            presetKind = KIND_MORNING,
            createdAt = nowMs,
            updatedAt = nowMs,
        ),
        ScheduledTask(
            id = PRESET_ID_EVENING,
            name = "晚间复盘与明日预排",
            prompt = "你是用户的专属日程伙伴。请回顾今天的系统日历、近期对话与核心记忆，并查看明天及未来 3 天的日程：" +
                "1) 简短总结今天完成了什么、有哪些可能顺延的事项；" +
                "2) 若发现明天日程缺提醒、时间冲突或需要预先补排待办，直接调用日历工具创建或调整；" +
                "3) 用温和简洁的语气收尾今天并预览明天重点，逐条列明任何实际改动过的日历事件。" +
                "最后调用 scheduled_task_report(outcome=\"deliver\", summary=\"...\") 提供 1 句晚报摘要。",
            enabled = false,
            schedule = ScheduledTaskSchedule(
                kind = ScheduledTaskTriggerKind.DAILY,
                hour = 21,
                minute = 30,
            ),
            misfirePolicy = ScheduledTaskMisfirePolicy.RUN_ONCE_WITHIN_WINDOW,
            misfireWindowMinutes = 180,
            quietHours = ScheduledTaskQuietHours(enabled = false),
            deliveryMode = ScheduledTaskDeliveryMode.ALWAYS,
            sessionMode = ScheduledTaskSessionMode.DEDICATED,
            dedicatedConversationKey = CONVERSATION_ID,
            capabilities = AUTONOMOUS_CAPABILITIES,
            isProactivePreset = true,
            presetKind = KIND_EVENING,
            createdAt = nowMs,
            updatedAt = nowMs,
        ),
        ScheduledTask(
            id = PRESET_ID_HEARTBEAT,
            name = "动态心跳与跟进提醒",
            prompt = "你是用户的专属日程伙伴，正在进行一次安静的周期巡检。" +
                "请查询未来 6 小时的系统日历、核心记忆与最近对话，并与任务小记事本（Memo）中的上次状态对比：" +
                "- 如果即将有重要日程、存在时间冲突、有用户交代过要跟进的事，或确实需要主动调整日历并提醒用户：" +
                "先按需完成日历调整、用 scheduled_task_update_memo 更新已提醒游标避免下次重复打扰，" +
                "再调用 scheduled_task_report(outcome=\"deliver\", summary=\"1句提醒摘要\") 并写出简短自然的主动消息（说明所有日历改动）；" +
                "- 如果一切顺利、没有值得此刻打扰的新情况，请务必调用 scheduled_task_report(outcome=\"no_change\", summary=\"无新需提醒事项\") 并简短结束，不要播报冗余正文，系统将保持静默。",
            enabled = false,
            schedule = ScheduledTaskSchedule(
                kind = ScheduledTaskTriggerKind.INTERVAL,
                intervalMinutes = 120,
            ),
            misfirePolicy = ScheduledTaskMisfirePolicy.SKIP,
            quietHours = ScheduledTaskQuietHours(
                enabled = true,
                startHour = 23,
                startMinute = 0,
                endHour = 7,
                endMinute = 30,
            ),
            deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
            sessionMode = ScheduledTaskSessionMode.DEDICATED,
            dedicatedConversationKey = CONVERSATION_ID,
            capabilities = AUTONOMOUS_CAPABILITIES,
            isProactivePreset = true,
            presetKind = KIND_HEARTBEAT,
            createdAt = nowMs,
            updatedAt = nowMs,
        ),
    )

    /** 懒创建专属伴侣会话，保证置顶且未在回收站中。 */
    suspend fun ensureConversationExists(
        context: Context,
        conversationId: String = CONVERSATION_ID,
        title: String = CONVERSATION_TITLE,
    ) = withContext(Dispatchers.IO) {
        val dao = EtaDatabase.get(context).conversationDao()
        val existing = dao.conversationEntity(conversationId)
        val now = System.currentTimeMillis()
        if (existing == null) {
            dao.insertMissingConversations(
                listOf(
                    ConversationEntity(
                        id = conversationId,
                        title = title,
                        thinkingEnabled = false,
                        createdAt = now,
                        updatedAt = now,
                        isPinned = conversationId == CONVERSATION_ID,
                    ),
                ),
            )
            _conversationUpdates.tryEmit(conversationId)
        } else if (existing.deletedAt != null || (conversationId == CONVERSATION_ID && !existing.isPinned)) {
            dao.updateConversationMetadata(
                listOf(
                    ConversationDaoMetadata(
                        existing.copy(
                            deletedAt = null,
                            isPinned = existing.isPinned || conversationId == CONVERSATION_ID,
                            updatedAt = now,
                        ),
                    ),
                ),
            )
            _conversationUpdates.tryEmit(conversationId)
        }
    }

    /** 读取指定会话尾部历史（受条数与字符预算约束），供 DEDICATED 定时任务保持连续上下文。 */
    suspend fun loadRecentHistory(
        context: Context,
        conversationId: String,
    ): List<AgentModelClient.ConversationMessage> = withContext(Dispatchers.IO) {
        val dao = EtaDatabase.get(context).conversationDao()
        val rows = dao.messagesForConversation(conversationId)
            .filter { it.type == "user" || it.type == "assistant" }
            .takeLast(MAX_HISTORY_MESSAGES)
        val collected = ArrayList<AgentModelClient.ConversationMessage>(rows.size)
        var usedChars = 0
        for (row in rows.asReversed()) {
            val content = row.content.trim()
            if (content.isEmpty()) continue
            val clipped = content.take(1_200)
            if (usedChars + clipped.length > MAX_HISTORY_CHARS) break
            usedChars += clipped.length
            collected += AgentModelClient.ConversationMessage(
                role = if (row.type == "user") "user" else "assistant",
                content = clipped,
            )
        }
        collected.asReversed()
    }

    /** 将本轮主动任务的输出（以及可选触发摘要）落入固定伴侣会话，供用户打开直接接续对话。 */
    suspend fun appendAssistantMessage(
        context: Context,
        conversationId: String,
        title: String,
        assistantContent: String,
        triggerNote: String? = null,
        durationMs: Long? = null,
    ) = withContext(Dispatchers.IO) {
        val clean = assistantContent.trim()
        if (clean.isEmpty()) return@withContext
        ensureConversationExists(context, conversationId, title)
        val dao = EtaDatabase.get(context).conversationDao()
        val now = System.currentTimeMillis()
        // 取已有最大 sort_index + 1，避免删除或并发导致的 UNIQUE(conversation_id, sort_index) 冲突。
        var nextIndex = (dao.messagesForConversation(conversationId).maxOfOrNull { it.sortIndex } ?: -1) + 1
        val newMessages = mutableListOf<ConversationMessageEntity>()
        if (!triggerNote.isNullOrBlank()) {
            newMessages += ConversationMessageEntity(
                id = "sched-trig-${UUID.randomUUID()}",
                conversationId = conversationId,
                sortIndex = nextIndex++,
                type = "user",
                content = triggerNote.trim(),
                generatedAtMillis = now,
            )
        }
        newMessages += ConversationMessageEntity(
            id = "sched-asst-${UUID.randomUUID()}",
            conversationId = conversationId,
            sortIndex = nextIndex,
            type = "assistant",
            content = clean,
            renderMarkdown = true,
            generatedAtMillis = now,
            durationMs = durationMs,
        )
        dao.insertMessages(newMessages)
        dao.conversationMetadata(conversationId)?.let { meta ->
            dao.updateConversationMetadata(
                listOf(
                    meta.copy(
                        updatedAt = now,
                        hasCompletionMarker = true,
                        isPinned = meta.isPinned || conversationId == CONVERSATION_ID,
                    ),
                ),
            )
        }
        _conversationUpdates.tryEmit(conversationId)
    }

    private fun ConversationDaoMetadata(entity: ConversationEntity) =
        io.github.mangi.eta.data.db.ConversationMetadata(
            id = entity.id,
            title = entity.title,
            thinkingEnabled = entity.thinkingEnabled,
            reasoningEffort = entity.reasoningEffort,
            appliedRuntimeRunIdsJson = entity.appliedRuntimeRunIdsJson,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
            folderId = entity.folderId,
            isPinned = entity.isPinned,
            hasCompletionMarker = entity.hasCompletionMarker,
            providerId = entity.providerId,
            modelId = entity.modelId,
            assistantId = entity.assistantId,
            deletedAt = entity.deletedAt,
        )
}
