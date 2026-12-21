package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.dispatch.AgentDispatchPayload
import io.github.mangi.eta.agent.scheduler.ProactiveCompanion
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunContext
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import java.security.MessageDigest

/** 入口、归档与浏览器共同使用的会话身份；外部归档标识保持已发布算法不变。 */
internal object AgentConversationIdentity {
    const val EXTERNAL_ARCHIVE_PREFIX = "archive-"

    fun fromHandoff(handoff: AgentRuntimeWire.EntryHandoff?, fallbackRunId: String): String {
        if (handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
            AgentUiHandoffPayload.from(handoff.payload).conversationId.takeIf(String::isNotBlank)?.let { return it }
        } else if (handoff?.source == AgentRuntimeWire.ETA_DISPATCH_HANDOFF_SOURCE) {
            AgentDispatchPayload.from(handoff.payload)?.let { payload ->
                payload.conversationId.takeIf(String::isNotBlank)?.let { return it }
            }
        } else if (handoff?.source == AgentRuntimeWire.ETA_SCHEDULED_HANDOFF_SOURCE) {
            ScheduledTaskRunContext.fromPayloadString(handoff.payload)?.let { ctx ->
                if (ctx.sessionMode == ScheduledTaskSessionMode.DEDICATED) {
                    return ctx.dedicatedConversationKey.ifBlank { ProactiveCompanion.CONVERSATION_ID }
                }
            }
        } else if (handoff != null) {
            AgentExternalArchivePayload.from(handoff.payload)?.let { payload ->
                return archiveConversationId(handoff.source, payload.conversationKey)
            }
        }
        return "run:$fallbackRunId"
    }

    fun archiveConversationId(source: String, conversationKey: String): String {
        val prefix = if (source == AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE) "assistant-" else EXTERNAL_ARCHIVE_PREFIX
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$source:$conversationKey".toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString(separator = "") { byte -> "%02x".format(byte) }
        return prefix + digest
    }
}
