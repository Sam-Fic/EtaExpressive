package io.github.mangi.eta.agent.runtime

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.agent.question.AgentQuestionAnswer
import io.github.mangi.eta.agent.question.AgentQuestionCodec
import io.github.mangi.eta.agent.question.AgentQuestionReceipt
import io.github.mangi.eta.agent.question.AgentQuestionStatus
import android.os.Parcel
import android.os.ParcelFileDescriptor
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.AgentContextCompactor
import io.github.mangi.eta.data.model.CustomBody
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.GptSpeedMode
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ReasoningEffort
import java.io.Closeable
import java.util.ArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * AgentRuntime 跨进程通信协议。
 *
 * 入口进程通过 bind + Messenger 与模块自身进程的 [AgentRuntimeService] 通信：
 * 发送一次运行请求，接收事件流和最终结果。
 *
 * 不引入 AIDL：结构化字段使用 [Bundle]，图片正文、会话历史与结果 transcript 均使用 [ParcelFileDescriptor]，避免占用 Binder 事务缓冲区。
 */
internal object AgentRuntimeWire {
    const val AGENT_UI_HANDOFF_SOURCE = "agent_ui"
    const val ETA_VOICE_HANDOFF_SOURCE = "eta_voice"

    /** 调度台派发：handoff.payload 携带 [io.github.mangi.eta.agent.dispatch.AgentDispatchPayload]。 */
    const val ETA_DISPATCH_HANDOFF_SOURCE = "eta_dispatch"

    /** 定时任务与 DOT 主动规划：handoff.payload 携带 ScheduledTaskRunContext JSON。 */
    const val ETA_SCHEDULED_HANDOFF_SOURCE = "eta_scheduled"

    internal class PayloadTooLargeException(sizeBytes: Int) : IllegalArgumentException(
        "Agent Runtime 请求元数据过大（$sizeBytes bytes）；请缩短输入或会话历史后重试"
    )

    /** bind 获取服务端 Messenger 的 Intent action。 */
    const val ACTION_BIND = "io.github.mangi.eta.agent.runtime.BIND"

    // Messenger.what
    /** client -> service：开始一次 Agent 运行，[Message.replyTo] 携带 client Messenger。 */
    const val MSG_START_RUN = 1

    /** service -> client：推送一个 [AgentEvent]。 */
    const val MSG_EVENT = 2

    /** service -> client：最终结果。 */
    const val MSG_RESULT = 3

    /** client -> service：取消当前运行。 */
    const val MSG_CANCEL = 4

    /** client -> service：确认一个最终结果已经被入口层成功展示。 */
    const val MSG_ACK_RESULT = 5

    /** client -> service：拉取尚未被入口层确认展示的最终结果。 */
    const val MSG_DRAIN_RESULTS = 6

    /** service -> client：返回一组尚未确认展示的最终结果。 */
    const val MSG_DRAIN_RESULTS_RESPONSE = 7

    /** service -> client：请求图片已经摄取，入口进程可以关闭文件描述符并删除临时文件。 */
    const val MSG_REQUEST_INGESTED = 8

    /** client -> service：查询当前仍在执行或提交终态的 run。 */
    const val MSG_QUERY_ACTIVE_RUN = 9

    /** service -> client：返回当前 active runId；空字符串表示没有。 */
    const val MSG_QUERY_ACTIVE_RUN_RESPONSE = 10

    /** client -> service：重新订阅指定 run 的安全事件重放、实时事件和最终结果。 */
    const val MSG_ATTACH_RUN = 11

    /** service -> client：返回是否成功重新订阅指定 run。 */
    const val MSG_ATTACH_RUN_RESPONSE = 12

    /** client -> service：向当前 run 追加补充指令。 */
    const val MSG_STEER_RUN = 13

    // 14/15 曾是跨进程暂停/恢复（MSG_PAUSE_RUN/MSG_RESUME_RUN）；用户可见的暂停已移除，
    // 暂停只剩运行时内部闸门（预算闸门、虚拟屏接管），不再走 IPC。编号保留不复用。

    /** client -> service：在当前 run 内压缩，不另开 run。 */
    const val MSG_COMPACT_RUN = 16

    /** Stop only the parent; independently owned child groups remain available. */
    const val MSG_STOP_MAIN_RUN = 17

    /** A structured answer is separate from steering and must receive a runtime ACK. */
    const val MSG_QUESTION_ANSWER = 18
    const val MSG_QUESTION_ANSWER_RESPONSE = 19
    const val MSG_QUERY_QUESTION = 20
    const val MSG_QUERY_QUESTION_RESPONSE = 21

    // Read-only request boundary snapshot. Never attach, pause or consume a run result.
    const val MSG_QUERY_HISTORY = 22
    const val MSG_QUERY_HISTORY_RESPONSE = 23
    const val MSG_RELEASE_HISTORY = 24
    /** Cancel every run whose UI handoff still belongs to one conversation. */
    const val MSG_CANCEL_CONVERSATION = 25

    /** service -> client：请求入口进程代执行一个已声明的工具。 */
    const val MSG_ENTRY_TOOL_REQUEST = 26

    /** client -> 单次回调 Messenger：返回入口工具结果。 */
    const val MSG_ENTRY_TOOL_RESULT = 27

    /** service -> XiaoAi client：请求在超级小爱进程内执行一项白名单 ToolsBridge 工具。 */
    const val MSG_XIAOMI_TOOLS_BRIDGE_CALL = 28

    /** XiaoAi client -> service：返回一项 ToolsBridge 工具的终态结果。 */
    const val MSG_XIAOMI_TOOLS_BRIDGE_RESULT = 29

    /** service -> injected host：执行一个仅宿主 UID 可用的工具调用。 */
    const val MSG_HOST_CALL = 30

    /** injected host -> service：宿主工具的流式事件。 */
    const val MSG_HOST_EVENT = 31

    /** injected host -> service：宿主工具的唯一终态。 */
    const val MSG_HOST_RESULT = 32

    data class QuestionAnswerSubmission(
        val conversationId: String,
        val runId: String,
        val questionId: String,
        val toolCallId: String,
        val answer: AgentQuestionAnswer,
    )

    fun questionAnswerBundle(conversationId: String, runId: String, questionId: String,
        toolCallId: String, answer: AgentQuestionAnswer): Bundle = Bundle().apply {
        require(listOf(conversationId, runId, questionId, toolCallId).all { it.isNotBlank() && it.length <= 1024 })
        putString("conversation_id", conversationId)
        putString(KEY_RUN_ID, runId)
        putString("question_id", questionId)
        putString(KEY_TOOL_CALL_ID, toolCallId)
        val encoded = AgentQuestionCodec.answerToJson(answer).toString()
        require(encoded.toByteArray(Charsets.UTF_8).size <= 24 * 1024)
        putString("question_answer_json", encoded)
    }

    fun questionAnswerFromBundle(bundle: Bundle): QuestionAnswerSubmission {
        fun id(key: String): String = bundle.getString(key).orEmpty().also {
            require(it.isNotBlank() && it.length <= 1024) { "Invalid question ownership" }
        }
        val raw = bundle.getString("question_answer_json").orEmpty()
        require(raw.toByteArray(Charsets.UTF_8).size <= 24 * 1024)
        return QuestionAnswerSubmission(id("conversation_id"), id(KEY_RUN_ID), id("question_id"),
            id(KEY_TOOL_CALL_ID), AgentQuestionCodec.answerFromJson(org.json.JSONObject(raw)))
    }

    fun questionReceiptBundle(questionId: String, receipt: AgentQuestionReceipt): Bundle = Bundle().apply {
        putString("question_id", questionId)
        putBoolean("question_accepted", receipt.accepted)
        putString("question_code", receipt.code)
        putString("question_message", receipt.message)
    }

    fun questionReceiptFromBundle(bundle: Bundle): AgentQuestionReceipt = AgentQuestionReceipt(
        bundle.getBoolean("question_accepted", false),
        bundle.getString("question_code") ?: "QUESTION_ACK_INVALID",
        bundle.getString("question_message").orEmpty(),
    )

    fun questionQueryBundle(conversationId: String, runId: String, questionId: String, toolCallId: String): Bundle = Bundle().apply {
        require(listOf(conversationId, runId, questionId, toolCallId).all { it.isNotBlank() && it.length <= 1024 })
        putString("conversation_id", conversationId); putString(KEY_RUN_ID, runId)
        putString("question_id", questionId); putString(KEY_TOOL_CALL_ID, toolCallId)
    }

    fun questionSnapshotBundle(query: Bundle, snapshot: io.github.mangi.eta.agent.question.AgentQuestionSnapshot?): Bundle = Bundle(query).apply {
        putBoolean("question_known", snapshot != null)
        snapshot?.let {
            putString("question_status", it.status.name)
            it.answer?.let { a -> putString("question_answer_json", AgentQuestionCodec.answerToJson(a).toString()) }
        }
    }

    fun questionSnapshotFromBundle(bundle: Bundle): io.github.mangi.eta.agent.question.AgentQuestionSnapshot? {
        if (!bundle.getBoolean("question_known", false)) return null
        return runCatching {
            fun id(key: String) = bundle.getString(key).orEmpty().also { require(it.isNotBlank() && it.length <= 1024) }
            val status = AgentQuestionStatus.valueOf(bundle.getString("question_status").orEmpty())
            val answer = bundle.getString("question_answer_json")?.let {
                require(it.toByteArray(Charsets.UTF_8).size <= 24 * 1024)
                AgentQuestionCodec.answerFromJson(org.json.JSONObject(it))
            }
            require((status == AgentQuestionStatus.Answered) == (answer != null))
            io.github.mangi.eta.agent.question.AgentQuestionSnapshot(id("conversation_id"), id(KEY_RUN_ID),
                id("question_id"), id(KEY_TOOL_CALL_ID), status, answer)
        }.getOrNull()
    }

    // 「我自己这个已安装应用」的身份绑 applicationId，不是 namespace：
    // ComponentName 的包名段必须等于安装包名，否则会绑到同 namespace 的其它安装（如旧包）。
    private const val MODULE_PACKAGE = BuildConfig.APPLICATION_ID
    private const val SERVICE_CLASS = "io.github.mangi.eta.agent.runtime.AgentRuntimeService"

    private const val KEY_TYPE = "type"
    private const val KEY_RUN_ID = "run_id"
    private const val KEY_RUN_IDS = "run_ids"
    private const val KEY_PROMPT = "prompt"
    private const val KEY_STEER_TEXT = "steer_text"
    private const val KEY_COMPACT_KEEP_RECENT = "compact_keep_recent"
    private const val KEY_MODEL_SESSION_ID = "model_session_id"
    private const val KEY_PROVIDER_ID = "provider_id"
    private const val KEY_PROVIDER_NAME = "provider_name"
    private const val KEY_PROVIDER_TYPE = "provider_type"
    private const val KEY_PROVIDER_SOURCE_TYPE = "provider_source_type"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_AUTH_MODE = "auth_mode"
    private const val KEY_MODEL = "model"
    private const val KEY_MODEL_DISPLAY_NAME = "model_display_name"
    private const val KEY_CONTEXT_WINDOW = "context_window"
    private const val KEY_SYSTEM_PROMPT = "system_prompt"
    private const val KEY_ANTHROPIC_VERSION = "anthropic_version"
    private const val KEY_OPENAI_ENDPOINT_MODE = "openai_endpoint_mode"
    private const val KEY_RESPONSES_STRIP_REASONING_STATUS = "responses_strip_reasoning_status"
    private const val KEY_HOSTED_WEB_SEARCH_ENABLED = "hosted_web_search_enabled"
    private const val KEY_TERMINAL_TOOLS = "terminal_tools"
    private const val KEY_BROWSER_TOOLS = "browser_tools"
    private const val KEY_SCREEN_TOOLS = "screen_tools"
    private const val KEY_DEVICE_TOOLS = "device_tools"
    private const val KEY_PERSONAL_TOOLS = "personal_tools"
    /**
     * 3.4.x 时代的设备工具键名，只在现代键缺失时兜底读取。
     *
     * 外部集成（MiAIPlus 的超级小爱中转器）仍按这份旧契约发请求：`device_direct_tools`
     * 对应设备组（直达+写操作），`device_sensitive_read_tools` 对应个人数据组
     * （短信、联系人、通话记录、日志等敏感读取）。漏读会让入口声明的「关」静默失效，
     * 即入口以为自己没开敏感工具，运行时却按用户默认值放行。
     */
    private const val LEGACY_DEVICE_DIRECT_TOOLS = "device_direct_tools"
    private const val LEGACY_DEVICE_SENSITIVE_READ_TOOLS = "device_sensitive_read_tools"
    // 旧契约另有 device_sensitive_action_tools（敏感写操作）。本模块把直达与写操作合并在同一个
    // 设备组里，无法按粒度拆分；入口若只开写操作、关直达，就按「关」处理——这条路径只会收紧。
    /** 入口只要结果头（run_id／终态），不要回答正文、推理与 transcript。 */
    private const val KEY_COMPLETE_RESULT_REFS = "complete_result_refs"
    private const val KEY_THINKING_ENABLED = "thinking_enabled"
    private const val KEY_SUPPORTS_VISION = "supports_vision"
    private const val KEY_SUPPORTS_VIDEO = "supports_video"
    private const val KEY_REASONING_EFFORT = "reasoning_effort"
    private const val KEY_GPT_SPEED_MODE = "gpt_speed_mode"
    private const val KEY_REASONING_CAPABILITIES_JSON = "reasoning_capabilities_json"
    private const val KEY_EXTRA_BODY_JSON = "extra_body_json"
    private const val KEY_CUSTOM_HEADERS_JSON = "custom_headers_json"
    private const val KEY_CUSTOM_BODY_JSON = "custom_body_json"
    private const val KEY_SESSION_MODEL_PATTERN = "session_model_pattern"
    private const val KEY_SESSION_PATH_PATTERN = "session_path_pattern"
    private const val KEY_SESSION_KEY_FIELD = "session_key_field"
    private const val KEY_IMAGES = "images"
    internal const val KEY_HISTORY = "history"
    internal const val KEY_HISTORY_FD = "history_fd"
    internal const val KEY_CONTENT_JSON = "content_json"
    internal const val KEY_TOOL_CALL_ID = "tool_call_id"
    internal const val KEY_TOOL_CALLS_JSON = "tool_calls_json"
    internal const val KEY_ROLE = "role"
    private const val KEY_DATA_URL = "data_url"
    private const val KEY_IMAGE_URL = "image_url"
    private const val KEY_IMAGE_FD = "image_fd"
    private const val KEY_MIME_TYPE = "mime_type"
    private const val KEY_BYTES = "bytes"
    private const val KEY_WIDTH = "width"
    private const val KEY_HEIGHT = "height"
    private const val KEY_SOURCE = "source"
    private const val KEY_OK = "ok"
    internal const val KEY_CONTENT = "content"
    internal const val KEY_REASONING_CONTENT = "reasoning_content"
    private const val KEY_ERROR = "error"
    private const val KEY_RESULT = "result"
    internal const val KEY_TRANSCRIPT_JSON = "transcript_json"
    internal const val KEY_TRANSCRIPT_FD = "transcript_fd"
    private const val KEY_HANDOFF = "handoff"
    private const val KEY_HANDOFF_ID = "handoff_id"
    private const val KEY_HANDOFF_SOURCE = "handoff_source"
    private const val KEY_HANDOFF_PAYLOAD = "handoff_payload"
    private const val KEY_HANDOFF_DISMISS_ENTRY_SURFACE_ON_FOREGROUND_OPERATION =
        "handoff_dismiss_entry_surface_on_foreground_operation"
    private const val KEY_XIAOMI_TOOLS_BRIDGE_CATALOG_JSON =
        "xiaomi_tools_bridge_catalog_json"
    private const val LEGACY_BREENO_HANDOFF_SOURCE = "breeno"
    private const val KEY_HISTORY_ALREADY_COMPACTED = "history_already_compacted"
    private const val KEY_CALIBRATED_INPUT_TOKENS = "calibrated_input_tokens"
    private const val KEY_ALLOW_UNMEASURED_CONTEXT_SEND = "allow_unmeasured_context_send"
    private const val KEY_ENTRY_TOOLS = "entry_tools"
    private const val KEY_TOOL_PRESET = "tool_preset"
    /** 会话级「纯对话模式」：true 时 Runtime 不下发任何工具、系统提示只留人格与纯对话约束。 */
    private const val KEY_PURE_CHAT = "pure_chat"
    /** 唤醒时已采集、但前置判断未加进消息的屏幕截图（本地缓存文件路径）。 */
    private const val KEY_ENTRY_SCREEN_IMAGE_PATH = "entry_screen_image_path"
    private const val KEY_CREATED_AT = "created_at"
    private const val KEY_RESULTS = "results"
    private const val KEY_ENTRY_TOOL_CALL_ID = "entry_tool_call_id"
    private const val KEY_ENTRY_TOOL_NAME = "entry_tool_name"
    private const val KEY_ENTRY_TOOL_ARGUMENTS = "entry_tool_arguments"
    private const val KEY_ENTRY_TOOL_RESULT = "entry_tool_result"
    private const val KEY_ENTRY_TOOL_SENSITIVE = "entry_tool_sensitive"
    private const val KEY_HOST_CAPABILITIES = "host_capabilities"
    private const val KEY_CALL_ID = "call_id"
    private const val KEY_TOOL_NAME = "tool_name"
    private const val KEY_ARGUMENTS_JSON = "arguments_json"
    private const val KEY_ATTACHMENTS = "attachments"
    private const val KEY_NAME = "name"
    private const val KEY_URI = "uri"
    private const val KEY_FILE_DESCRIPTOR = "file_descriptor"
    private const val KEY_SESSION_ID = "session_id"
    private const val KEY_PAYLOAD = "payload"
    private const val KEY_ERROR_CODE = "error_code"
    private const val KEY_ERROR_MESSAGE = "error_message"
    private const val KEY_RETRYABLE = "retryable"
    private const val KEY_VIRTUAL_DELIVERY_COMPLETED = "virtual_delivery_completed"
    private const val MAX_RESULT_CONTENT_CHARS = 64_000
    private const val MAX_RESULT_REASONING_CHARS = 32_000
    private const val MAX_DRAIN_CONTENT_CHARS = 16_000
    private const val MAX_DRAIN_REASONING_CHARS = 4_000
    private const val TRUNCATED_SUFFIX = "\n\n[跨进程结果过长，已截断]"
    private const val MAX_START_REQUEST_PARCEL_BYTES = 768 * 1024
    private const val MAX_ENTRY_TOOLS = 32
    private const val MAX_ENTRY_TOOL_NAME_CHARS = 80
    private const val MAX_ENTRY_TOOL_CALL_ID_CHARS = 128
    private const val MAX_ENTRY_TOOL_ARGUMENT_BYTES = 64 * 1024
    private const val MAX_ENTRY_TOOL_RESULT_BYTES = 128 * 1024
    private const val MAX_XIAOMI_TOOLS_BRIDGE_CATALOG_CHARS = 256_000
    private const val MAX_HOST_PAYLOAD_CHARS = 256_000

    data class RunRequest(
        val runId: String,
        val prompt: String,
        val config: AgentModelClient.ModelConfig,
        val images: List<AgentModelClient.ModelImage>,
        val history: List<AgentModelClient.ConversationMessage> = emptyList(),
        val handoff: EntryHandoff? = null,
        val historyAlreadyCompacted: Boolean = false,
        val modelSessionId: String = "",
        val assistantId: String = config.assistantId,
        val turnId: String = "",
        /**
         * 会话上一次云端实测折算到这次请求的输入量（实测 + 之后本地增量）。只在 UI 手里有
         * 同一段历史的可信回执时才给；Runtime 用它作为新 run 的第一个锚点，避免在收到本轮
         * 第一张回执之前用本地字符估算决定自动压缩。
         */
        val calibratedInputTokens: Int? = null,
        /** Caller permission for an unknown context, not a trusted usage receipt or seed. */
        val allowUnmeasuredContextSend: Boolean = false,
        /**
         * 入口进程探测到的小米 UIAgent 工具名；只在带 replyTo 回信通道的 run 里生效，
         * Runtime 侧据此决定是否把工具 schema 下发给模型。
         */
        val entryTools: List<String> = emptyList(),
        /** 超级小爱 ToolsBridge 白名单能力目录（协议 v1 JSON）；空 = 该入口未提供。 */
        val xiaomiToolsBridgeCatalogJson: String = "",
        /** 注入宿主（小爱进程内桥）声明的能力集；空 = 无宿主能力。 */
        val hostCapabilities: Set<String> = emptySet(),
        /**
         * 语音浮窗屏幕快捷功能的预设 id；空 = 普通对话。
         *
         * Runtime 据此选择目录构建策略（预设工具直发、跳过渐进加载与判断模型），
         * 不靠解析 prompt 文案判断运行类型。
         */
        val toolPreset: String = "",
        /**
         * 唤醒时已采集、但前置判断没有加进用户消息的屏幕截图（入口进程缓存文件路径）。
         *
         * Runtime 只把它交给按需调用的 `view_entry_screenshot` 工具，不并入 [images]：
         * 前置判断漏掉时，模型仍能取回这张「已经备好」的截图，而不必重新截屏。
         */
        val entryScreenImagePath: String = "",
        /**
         * 会话级「纯对话模式」：该会话只对话，不下发任何工具。
         *
         * 只由主页面的会话开关置位；语音浮窗、超级小爱、调度台等入口不置位，
         * 因此它们的语义与行为完全不变。
         */
        val pureChat: Boolean = false,
    ) {
        val effectiveTurnId: String get() = turnId.ifBlank { runId }
        // 旧入口沿用会话 handoff；无持久会话的入口以首个 run 为会话起点。
        val effectiveModelSessionId: String
            get() = modelSessionId.ifBlank {
                handoff?.takeIf { it.source == AGENT_UI_HANDOFF_SOURCE }
                    ?.let { AgentUiHandoffPayload.from(it.payload).conversationId }
                    ?.takeIf { it.isNotBlank() } ?: runId
            }
    }

    /** 一次入口工具回调的跨进程载荷。 */
    data class EntryToolCall(
        val callId: String,
        val name: String,
        val argumentsJson: String,
    )

    /**
     * 单张图片在 IPC 层的表示。远程 URL 可直接放入 Bundle，本地或内联图片只传只读文件描述符。
     */
    data class WireImage(
        val remoteUrl: String? = null,
        val fileDescriptor: ParcelFileDescriptor? = null,
        val mimeType: String,
        val bytes: Int,
        val width: Int? = null,
        val height: Int? = null,
        val source: String = "unknown",
    )

    /** 接收端在后台完成图片物化前持有文件描述符；关闭后不可再次使用。 */
    class IncomingRunRequest internal constructor(
        val request: RunRequest,
        val images: List<WireImage>,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            images.forEach { image -> runCatching { image.fileDescriptor?.close() } }
        }
    }

    data class RunResult(
        val runId: String,
        val ok: Boolean,
        val content: String,
        val error: String? = null,
        val reasoningContent: String = "",
        val transcript: List<AgentModelClient.ConversationMessage> = emptyList(),
        val virtualDeliveryCompleted: Boolean = false,
    )

    data class EntryHandoff(
        val id: String,
        val source: String,
        val payload: String,
        val dismissEntrySurfaceOnForegroundOperation: Boolean = false
    )

    data class CompletedRun(
        val handoff: EntryHandoff,
        val result: RunResult,
        val createdAt: Long
    )

    fun serviceIntent(): Intent =
        Intent(ACTION_BIND).setComponent(ComponentName(MODULE_PACKAGE, SERVICE_CLASS))

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun toBundle(request: RunRequest, images: List<WireImage>, historyDescriptor: ParcelFileDescriptor): Bundle {
        require(images.size == request.images.size) { "图片传输项与请求图片数量不一致" }
        val imageBundles = images.map { image ->
            require((image.remoteUrl == null) xor (image.fileDescriptor == null)) {
                "图片传输项必须且只能包含远程 URL 或文件描述符"
            }
            Bundle().apply {
                image.remoteUrl?.let { putString(KEY_IMAGE_URL, it) }
                image.fileDescriptor?.let { putParcelable(KEY_IMAGE_FD, it) }
                putString(KEY_MIME_TYPE, image.mimeType)
                putInt(KEY_BYTES, image.bytes)
                image.width?.let { putInt(KEY_WIDTH, it) }
                image.height?.let { putInt(KEY_HEIGHT, it) }
                putString(KEY_SOURCE, image.source)
            }
        }
        return requestBundle(request, imageBundles, historyDescriptor)
    }

    /** 兼容旧客户端与协议测试；history 仍走文件描述符，图片旧 data URL 方式仅用于回退。 */
    fun toLegacyBundle(request: RunRequest, historyDescriptor: ParcelFileDescriptor): Bundle = requestBundle(
        request = request,
        historyDescriptor = historyDescriptor,
        imageBundles = request.images.map { image ->
            Bundle().apply {
                putString(KEY_DATA_URL, image.reference)
                putString(KEY_MIME_TYPE, image.mimeType)
                putInt(KEY_BYTES, image.bytes)
                image.width?.let { putInt(KEY_WIDTH, it) }
                image.height?.let { putInt(KEY_HEIGHT, it) }
                putString(KEY_SOURCE, image.source)
            }
        },
    )

    private fun requestBundle(
        request: RunRequest,
        imageBundles: List<Bundle>,
        historyDescriptor: ParcelFileDescriptor,
    ): Bundle = Bundle().apply {
        putString(KEY_RUN_ID, request.runId)
        putString("logical_turn_id", request.turnId)
        putString("assistant_id", request.assistantId)
        putString(KEY_PROMPT, request.prompt)
        putString(KEY_MODEL_SESSION_ID, request.modelSessionId)
        putString(KEY_PROVIDER_ID, request.config.providerId)
        putString(KEY_PROVIDER_NAME, request.config.providerName)
        putString(KEY_PROVIDER_TYPE, request.config.providerType)
        putString(KEY_PROVIDER_SOURCE_TYPE, request.config.providerSourceType)
        putString(KEY_BASE_URL, request.config.baseUrl)
        putString(KEY_AUTH_MODE, request.config.authMode)
        putString(
            KEY_API_KEY,
            request.config.apiKey.takeIf { request.config.authMode == ProviderAuthModes.API_KEY }.orEmpty(),
        )
        putString(KEY_MODEL, request.config.model)
        putString(KEY_MODEL_DISPLAY_NAME, request.config.modelDisplayName)
        putString("error_reconnect_policy", request.config.errorReconnectPolicy)
        request.config.contextWindow?.let { putInt(KEY_CONTEXT_WINDOW, it) }
        putString(KEY_SYSTEM_PROMPT, request.config.systemPrompt)
        putString(KEY_ANTHROPIC_VERSION, request.config.anthropicVersion)
        putString(KEY_OPENAI_ENDPOINT_MODE, request.config.openAiEndpointMode)
        putBoolean(KEY_RESPONSES_STRIP_REASONING_STATUS, request.config.responsesStripReasoningStatus)
        putBoolean(KEY_HOSTED_WEB_SEARCH_ENABLED, request.config.hostedWebSearchEnabled)
        putBoolean(KEY_TERMINAL_TOOLS, request.config.terminalTools)
        putBoolean(KEY_BROWSER_TOOLS, request.config.browserTools)
        putBoolean(KEY_SCREEN_TOOLS, request.config.screenTools)
        putBoolean(KEY_DEVICE_TOOLS, request.config.deviceTools)
        putBoolean(KEY_PERSONAL_TOOLS, request.config.personalTools)
        putBoolean(KEY_THINKING_ENABLED, request.config.effectiveReasoningEffort.enablesReasoning)
        putBoolean(KEY_SUPPORTS_VISION, request.config.supportsVision)
        putBoolean(KEY_SUPPORTS_VIDEO, request.config.supportsVideo)
        putString(KEY_REASONING_EFFORT, request.config.effectiveReasoningEffort.wireValue)
        request.config.gptSpeedMode?.let { putString(KEY_GPT_SPEED_MODE, it.name) }
        request.config.reasoningCapabilities?.let {
            putString(KEY_REASONING_CAPABILITIES_JSON, json.encodeToString(it))
        }
        putString(KEY_EXTRA_BODY_JSON, request.config.extraBodyJson)
        putString(KEY_CUSTOM_HEADERS_JSON, json.encodeToString(request.config.customHeaders))
        putString(KEY_CUSTOM_BODY_JSON, json.encodeToString(request.config.customBody))
        putString(KEY_SESSION_MODEL_PATTERN, request.config.sessionModelPattern)
        putString(KEY_SESSION_PATH_PATTERN, request.config.sessionPathPattern)
        putString(KEY_SESSION_KEY_FIELD, request.config.sessionKeyField)
        putBoolean(KEY_HISTORY_ALREADY_COMPACTED, request.historyAlreadyCompacted)
        request.calibratedInputTokens?.takeIf { it > 0 }?.let { putInt(KEY_CALIBRATED_INPUT_TOKENS, it) }
        putBoolean(KEY_ALLOW_UNMEASURED_CONTEXT_SEND, request.allowUnmeasuredContextSend)
        putString(KEY_TOOL_PRESET, request.toolPreset.trim())
        putBoolean(KEY_PURE_CHAT, request.pureChat)
        putString(KEY_ENTRY_SCREEN_IMAGE_PATH, request.entryScreenImagePath.trim())
        putStringArrayList(
            KEY_ENTRY_TOOLS,
            ArrayList(
                request.entryTools
                    .asSequence()
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    .filter { it.length <= MAX_ENTRY_TOOL_NAME_CHARS }
                    .distinct()
                    .take(MAX_ENTRY_TOOLS)
                    .toList()
            ),
        )
        if (request.xiaomiToolsBridgeCatalogJson.isNotBlank()) {
            require(
                request.xiaomiToolsBridgeCatalogJson.length <=
                    MAX_XIAOMI_TOOLS_BRIDGE_CATALOG_CHARS,
            ) { "超级小爱 ToolsBridge 能力目录过大" }
            putString(
                KEY_XIAOMI_TOOLS_BRIDGE_CATALOG_JSON,
                request.xiaomiToolsBridgeCatalogJson,
            )
        }
        putStringArrayList(KEY_HOST_CAPABILITIES, ArrayList(request.hostCapabilities.sorted()))
        request.handoff?.let { putBundle(KEY_HANDOFF, toBundle(it)) }
        putParcelable(KEY_HISTORY_FD, historyDescriptor)
        putParcelableArrayList(
            KEY_IMAGES,
            ArrayList(imageBundles)
        )
    }.also(::requireStartRequestWithinBinderBudget)

    fun incomingRunRequestFromBundle(bundle: Bundle): IncomingRunRequest {
        val images = mutableListOf<WireImage>()
        try {
            bundle.getParcelableArrayList(KEY_IMAGES, Bundle::class.java).orEmpty().forEach { image ->
                val descriptor = image.getParcelable(KEY_IMAGE_FD, ParcelFileDescriptor::class.java)
                val reference = image.getString(KEY_IMAGE_URL)
                    ?: image.getString(KEY_DATA_URL) // 兼容升级前仍内联 data URL 的入口进程。
                require((reference == null) xor (descriptor == null)) {
                    "图片传输项必须且只能包含引用或文件描述符"
                }
                images += WireImage(
                    remoteUrl = reference,
                    fileDescriptor = descriptor,
                    mimeType = image.getString(KEY_MIME_TYPE).orEmpty(),
                    bytes = image.getInt(KEY_BYTES),
                    width = image.optionalInt(KEY_WIDTH),
                    height = image.optionalInt(KEY_HEIGHT),
                    source = image.getString(KEY_SOURCE).orEmpty(),
                )
            }
            return IncomingRunRequest(
                request = requestFromBundle(bundle, images = emptyList()),
                images = images,
            )
        } catch (throwable: Throwable) {
            closeImageDescriptors(bundle)
            throw throwable
        }
    }

    /** 拒绝或解析失败的请求不会进入 [IncomingRunRequest]，需显式释放其中的描述符。 */
    fun closeImageDescriptors(bundle: Bundle?) {
        runCatching {
            bundle?.getParcelableArrayList(KEY_IMAGES, Bundle::class.java).orEmpty().forEach { image ->
                image.getParcelable(KEY_IMAGE_FD, ParcelFileDescriptor::class.java)?.close()
            }
        }
    }

    /** 只用于无文件描述符的旧协议读取。 */
    fun runRequestFromBundle(bundle: Bundle): RunRequest =
        incomingRunRequestFromBundle(bundle).use { incoming ->
            require(incoming.images.none { it.fileDescriptor != null }) {
                "包含文件描述符的请求必须先在 Runtime 后台物化"
            }
            incoming.request.copy(
                images = incoming.images.map { image ->
                    AgentModelClient.ModelImage(
                        reference = image.remoteUrl.orEmpty(),
                        mimeType = image.mimeType,
                        bytes = image.bytes,
                        width = image.width,
                        height = image.height,
                        source = image.source,
                    )
                },
            )
        }

    private fun requestFromBundle(
        bundle: Bundle,
        images: List<AgentModelClient.ModelImage>,
    ): RunRequest = RunRequest(
            runId = bundle.getString(KEY_RUN_ID).orEmpty(),
            turnId = bundle.getString("logical_turn_id").orEmpty(),
            assistantId = bundle.getString("assistant_id").orEmpty(),
            prompt = bundle.getString(KEY_PROMPT).orEmpty(),
            modelSessionId = bundle.getString(KEY_MODEL_SESSION_ID).orEmpty(),
            config = AgentModelClient.ModelConfig(
                assistantId = bundle.getString("assistant_id").orEmpty(),
                providerId = bundle.getString(KEY_PROVIDER_ID).orEmpty(),
                providerName = bundle.getString(KEY_PROVIDER_NAME).orEmpty(),
                providerType = bundle.getString(KEY_PROVIDER_TYPE).orEmpty()
                    .ifBlank { io.github.mangi.eta.data.model.ProviderTypes.OPENAI_COMPATIBLE },
                providerSourceType = bundle.getString(KEY_PROVIDER_SOURCE_TYPE).orEmpty(),
                baseUrl = bundle.getString(KEY_BASE_URL).orEmpty(),
                apiKey = bundle.getString(KEY_API_KEY).orEmpty().takeIf {
                    bundle.getString(KEY_AUTH_MODE, ProviderAuthModes.API_KEY) == ProviderAuthModes.API_KEY
                }.orEmpty(),
                authMode = bundle.getString(KEY_AUTH_MODE) ?: ProviderAuthModes.API_KEY,
                model = bundle.getString(KEY_MODEL).orEmpty(),
                modelDisplayName = bundle.getString(KEY_MODEL_DISPLAY_NAME).orEmpty(),
                errorReconnectPolicy = bundle.getString("error_reconnect_policy") ?: "none",
                contextWindow = bundle.optionalInt(KEY_CONTEXT_WINDOW),
                systemPrompt = bundle.getString(KEY_SYSTEM_PROMPT).orEmpty(),
                anthropicVersion = bundle.getString(KEY_ANTHROPIC_VERSION).orEmpty()
                    .ifBlank { io.github.mangi.eta.data.model.AnthropicProviderSetting.DEFAULT_ANTHROPIC_VERSION },
                openAiEndpointMode = bundle.getString(KEY_OPENAI_ENDPOINT_MODE).orEmpty()
                    .ifBlank { io.github.mangi.eta.data.model.OpenAiEndpointMode.CHAT_COMPLETIONS },
                responsesStripReasoningStatus = bundle.getBoolean(KEY_RESPONSES_STRIP_REASONING_STATUS, false),
                hostedWebSearchEnabled = bundle.getBoolean(KEY_HOSTED_WEB_SEARCH_ENABLED, false),
                sessionModelPattern = bundle.getString(KEY_SESSION_MODEL_PATTERN).orEmpty().ifBlank { "^gpt-.*$" },
                sessionPathPattern = bundle.getString(KEY_SESSION_PATH_PATTERN).orEmpty().ifBlank { "/v1/responses" },
                sessionKeyField = bundle.getString(KEY_SESSION_KEY_FIELD).orEmpty().ifBlank { "prompt_cache_key" },
                terminalTools = bundle.getBoolean(KEY_TERMINAL_TOOLS),
                browserTools = if (bundle.containsKey(KEY_BROWSER_TOOLS)) {
                    bundle.getBoolean(KEY_BROWSER_TOOLS)
                } else {
                    true
                },
                screenTools = if (bundle.containsKey(KEY_SCREEN_TOOLS)) {
                    bundle.getBoolean(KEY_SCREEN_TOOLS)
                } else {
                    true
                },
                deviceTools = bundle.booleanFlag(
                    KEY_DEVICE_TOOLS,
                    LEGACY_DEVICE_DIRECT_TOOLS,
                    default = true,
                ),
                personalTools = bundle.booleanFlag(
                    KEY_PERSONAL_TOOLS,
                    LEGACY_DEVICE_SENSITIVE_READ_TOOLS,
                    default = false,
                ),
                thinkingEnabled = bundle.getBoolean(KEY_THINKING_ENABLED),
                supportsVision = bundle.getBoolean(KEY_SUPPORTS_VISION, false),
                supportsVideo = bundle.getBoolean(KEY_SUPPORTS_VIDEO, false),
                reasoningEffort = if (bundle.containsKey(KEY_REASONING_EFFORT)) {
                    ReasoningEffort.fromWireValue(bundle.getString(KEY_REASONING_EFFORT))
                        ?: ReasoningEffort.DEFAULT
                } else {
                    ReasoningEffort.fromLegacy(bundle.getBoolean(KEY_THINKING_ENABLED))
                },
                reasoningCapabilities = decodeReasoningCapabilities(
                    bundle.getString(KEY_REASONING_CAPABILITIES_JSON)
                ),
                extraBodyJson = bundle.getString(KEY_EXTRA_BODY_JSON).orEmpty(),
                customHeaders = decodeCustomHeaders(bundle.getString(KEY_CUSTOM_HEADERS_JSON)),
                customBody = decodeCustomBody(bundle.getString(KEY_CUSTOM_BODY_JSON)),
                gptSpeedMode = bundle.getString(KEY_GPT_SPEED_MODE)?.let { name ->
                    GptSpeedMode.entries.firstOrNull { it.name == name }
                },
            ),
            history = AgentRuntimeHistoryTransfer.readFromBundle(bundle),
            images = images,
            handoff = bundle.getBundle(KEY_HANDOFF)?.let(::entryHandoffFromBundle),
            historyAlreadyCompacted = if (bundle.containsKey(KEY_HISTORY_ALREADY_COMPACTED)) {
                bundle.getBoolean(KEY_HISTORY_ALREADY_COMPACTED)
            } else {
                false
            },
            calibratedInputTokens = bundle.optionalInt(KEY_CALIBRATED_INPUT_TOKENS)?.takeIf { it > 0 },
            allowUnmeasuredContextSend = bundle.getBoolean(KEY_ALLOW_UNMEASURED_CONTEXT_SEND, false),
            entryTools = bundle.getStringArrayList(KEY_ENTRY_TOOLS)
                .orEmpty()
                .asSequence()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .filter { it.length <= MAX_ENTRY_TOOL_NAME_CHARS }
                .distinct()
                .take(MAX_ENTRY_TOOLS)
                .toList(),
            xiaomiToolsBridgeCatalogJson = validatedXiaomiToolsBridgeCatalog(
                bundle.getString(KEY_XIAOMI_TOOLS_BRIDGE_CATALOG_JSON),
            ),
            hostCapabilities = bundle.getStringArrayList(KEY_HOST_CAPABILITIES).orEmpty().toSet(),
            toolPreset = bundle.getString(KEY_TOOL_PRESET).orEmpty().trim(),
            pureChat = bundle.getBoolean(KEY_PURE_CHAT, false),
            entryScreenImagePath = bundle.getString(KEY_ENTRY_SCREEN_IMAGE_PATH).orEmpty().trim(),
        )

    fun entryToolCallToBundle(call: EntryToolCall): Bundle {
        require(call.callId.isNotBlank() && call.callId.length <= MAX_ENTRY_TOOL_CALL_ID_CHARS) {
            "入口工具调用 ID 无效"
        }
        require(call.name.isNotBlank() && call.name.length <= MAX_ENTRY_TOOL_NAME_CHARS) {
            "入口工具名称无效"
        }
        require(call.argumentsJson.toByteArray(Charsets.UTF_8).size <= MAX_ENTRY_TOOL_ARGUMENT_BYTES) {
            "入口工具参数过大"
        }
        return Bundle().apply {
            putString(KEY_ENTRY_TOOL_CALL_ID, call.callId)
            putString(KEY_ENTRY_TOOL_NAME, call.name)
            putString(KEY_ENTRY_TOOL_ARGUMENTS, call.argumentsJson)
        }
    }

    fun entryToolCallFromBundle(bundle: Bundle): EntryToolCall {
        val call = EntryToolCall(
            callId = bundle.getString(KEY_ENTRY_TOOL_CALL_ID).orEmpty(),
            name = bundle.getString(KEY_ENTRY_TOOL_NAME).orEmpty(),
            argumentsJson = bundle.getString(KEY_ENTRY_TOOL_ARGUMENTS).orEmpty().ifBlank { "{}" },
        )
        require(call.callId.isNotBlank() && call.callId.length <= MAX_ENTRY_TOOL_CALL_ID_CHARS) {
            "入口工具调用 ID 无效"
        }
        require(call.name.isNotBlank() && call.name.length <= MAX_ENTRY_TOOL_NAME_CHARS) {
            "入口工具名称无效"
        }
        require(call.argumentsJson.toByteArray(Charsets.UTF_8).size <= MAX_ENTRY_TOOL_ARGUMENT_BYTES) {
            "入口工具参数过大"
        }
        return call
    }

    fun entryToolResultToBundle(
        callId: String,
        result: AgentModelClient.ToolResult,
    ): Bundle {
        val bounded = if (
            result.content.toByteArray(Charsets.UTF_8).size <= MAX_ENTRY_TOOL_RESULT_BYTES
        ) {
            result
        } else {
            AgentModelClient.ToolResult(
                content = "{\"ok\":false,\"code\":\"ENTRY_TOOL_RESULT_TOO_LARGE\"," +
                    "\"message\":\"入口工具结果超过 128 KiB，已拒绝跨进程传输\"}",
                sensitive = result.sensitive,
            )
        }
        return Bundle().apply {
            putString(KEY_ENTRY_TOOL_CALL_ID, callId.take(MAX_ENTRY_TOOL_CALL_ID_CHARS))
            putString(KEY_ENTRY_TOOL_RESULT, bounded.content)
            putBoolean(KEY_ENTRY_TOOL_SENSITIVE, bounded.sensitive)
        }
    }

    fun entryToolResultFromBundle(
        bundle: Bundle,
    ): Pair<String, AgentModelClient.ToolResult> {
        val callId = bundle.getString(KEY_ENTRY_TOOL_CALL_ID).orEmpty()
        require(callId.isNotBlank() && callId.length <= MAX_ENTRY_TOOL_CALL_ID_CHARS) {
            "入口工具结果 ID 无效"
        }
        val content = bundle.getString(KEY_ENTRY_TOOL_RESULT).orEmpty()
        require(content.toByteArray(Charsets.UTF_8).size <= MAX_ENTRY_TOOL_RESULT_BYTES) {
            "入口工具结果过大"
        }
        return callId to AgentModelClient.ToolResult(
            content = content,
            sensitive = bundle.getBoolean(KEY_ENTRY_TOOL_SENSITIVE, false),
        )
    }

    fun toBundle(handoff: EntryHandoff): Bundle = Bundle().apply {
        putString(KEY_HANDOFF_ID, handoff.id)
        putString(KEY_HANDOFF_SOURCE, handoff.source)
        putString(KEY_HANDOFF_PAYLOAD, handoff.payload)
        putBoolean(
            KEY_HANDOFF_DISMISS_ENTRY_SURFACE_ON_FOREGROUND_OPERATION,
            handoff.dismissEntrySurfaceOnForegroundOperation
        )
    }

    fun entryHandoffFromBundle(bundle: Bundle): EntryHandoff {
        val source = bundle.getString(KEY_HANDOFF_SOURCE).orEmpty()
        return EntryHandoff(
            id = bundle.getString(KEY_HANDOFF_ID).orEmpty(),
            source = source,
            payload = bundle.getString(KEY_HANDOFF_PAYLOAD).orEmpty(),
            dismissEntrySurfaceOnForegroundOperation = if (
                bundle.containsKey(KEY_HANDOFF_DISMISS_ENTRY_SURFACE_ON_FOREGROUND_OPERATION)
            ) {
                bundle.getBoolean(KEY_HANDOFF_DISMISS_ENTRY_SURFACE_ON_FOREGROUND_OPERATION)
            } else {
                source == LEGACY_BREENO_HANDOFF_SOURCE
            }
        )
    }

    fun toBundle(
        result: RunResult,
        transcriptDescriptor: ParcelFileDescriptor? = null,
    ): Bundle = result.toBundle(
        compactForDrain = false,
        transcriptDescriptor = transcriptDescriptor,
    )

    private fun RunResult.toBundle(
        compactForDrain: Boolean,
        transcriptDescriptor: ParcelFileDescriptor? = null,
        headersOnly: Boolean = false,
    ): Bundle = Bundle().apply {
        putString(KEY_RUN_ID, runId)
        putBoolean(KEY_OK, ok)
        putBoolean(KEY_VIRTUAL_DELIVERY_COMPLETED, virtualDeliveryCompleted)
        // 只要结果头的调用方（遗留结果清理）不读正文：省掉正文、推理与 transcript，
        // 让一页 8 条结果稳住 Binder 事务预算，长会话也不会把清理请求顶爆。
        if (headersOnly) return@apply
        putString(
            KEY_CONTENT,
            content.boundedText(
                if (compactForDrain) MAX_DRAIN_CONTENT_CHARS else MAX_RESULT_CONTENT_CHARS
            ),
        )
        putString(
            KEY_REASONING_CONTENT,
            reasoningContent.boundedText(
                if (compactForDrain) MAX_DRAIN_REASONING_CHARS else MAX_RESULT_REASONING_CHARS
            ),
        )
        putString(KEY_ERROR, error?.boundedText(MAX_DRAIN_CONTENT_CHARS))
        if (compactForDrain) {
            putString(KEY_TRANSCRIPT_JSON, AgentConversationCodec.encodeTranscriptForDrain(transcript))
        } else if (transcriptDescriptor != null) {
            putParcelable(KEY_TRANSCRIPT_FD, transcriptDescriptor)
        } else {
            putString(KEY_TRANSCRIPT_JSON, AgentConversationCodec.encodeTranscriptForIpc(transcript))
        }
    }

    fun runResultFromBundle(bundle: Bundle): RunResult =
        RunResult(
            runId = bundle.getString(KEY_RUN_ID).orEmpty(),
            ok = bundle.getBoolean(KEY_OK),
            content = bundle.getString(KEY_CONTENT).orEmpty(),
            error = bundle.getString(KEY_ERROR),
            reasoningContent = bundle.getString(KEY_REASONING_CONTENT).orEmpty(),
            transcript = AgentRuntimeTranscriptTransfer.readFromBundle(bundle),
            virtualDeliveryCompleted = bundle.getBoolean(KEY_VIRTUAL_DELIVERY_COMPLETED, false),
        )

    fun toBundle(completedRun: CompletedRun): Bundle = completedRun.toBundle(compactForDrain = false)

    private fun CompletedRun.toBundle(
        compactForDrain: Boolean,
        headersOnly: Boolean = false,
    ): Bundle = Bundle().apply {
        putBundle(KEY_HANDOFF, toBundle(handoff))
        putBundle(KEY_RESULT, result.toBundle(compactForDrain, headersOnly = headersOnly))
        putLong(KEY_CREATED_AT, createdAt)
    }

    fun completedRunFromBundle(bundle: Bundle): CompletedRun =
        CompletedRun(
            handoff = entryHandoffFromBundle(bundle.getBundle(KEY_HANDOFF) ?: Bundle()),
            result = runResultFromBundle(bundle.getBundle(KEY_RESULT) ?: Bundle()),
            createdAt = bundle.getLong(KEY_CREATED_AT)
        )

    /**
     * 未确认结果的一页。
     *
     * [headersOnly] 来自请求里的 `complete_result_refs`：外部入口（MiAIPlus）只用 run_id
     * 与 handoff 判断哪条是自己的遗留结果并确认，不读正文，因此不必为它编码正文。
     */
    fun completedRunsToBundle(
        results: List<CompletedRun>,
        headersOnly: Boolean = false,
    ): Bundle = Bundle().apply {
        putParcelableArrayList(
            KEY_RESULTS,
            ArrayList(results.map { it.toBundle(compactForDrain = true, headersOnly = headersOnly) }),
        )
    }

    fun completedRunsFromBundle(bundle: Bundle): List<CompletedRun> =
        bundle.getParcelableArrayList(KEY_RESULTS, Bundle::class.java)
            .orEmpty()
            .map(::completedRunFromBundle)
    fun completeResultRefsFromBundle(bundle: Bundle?): Boolean =
        bundle?.getBoolean(KEY_COMPLETE_RESULT_REFS, false) == true


    fun ackBundle(runId: String): Bundle = Bundle().apply {
        putString(KEY_RUN_ID, runId)
    }

    fun activeRunsBundle(runIds: Collection<String>): Bundle = Bundle().apply {
        val ids = runIds.map { it.trim() }.filter { it.isNotEmpty() }
        putString(KEY_RUN_ID, ids.firstOrNull().orEmpty())
        putStringArrayList(KEY_RUN_IDS, ArrayList(ids))
    }

    fun runIdsFromBundle(bundle: Bundle): Set<String> {
        val listed = bundle.getStringArrayList(KEY_RUN_IDS)
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        if (listed.isNotEmpty()) return listed.toSet()
        return bundle.getString(KEY_RUN_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { setOf(it) }
            .orEmpty()
    }

    fun steerBundle(runId: String, text: String, requestId: String = "", imagesJson: String = "[]"): Bundle = Bundle().apply {
        putString(KEY_RUN_ID, runId)
        putString(KEY_STEER_TEXT, text)
        putString("request_id", requestId)
        putString("images_json", imagesJson)
    }

    fun steerTextFromBundle(bundle: Bundle): String =
        bundle.getString(KEY_STEER_TEXT).orEmpty()

    fun compactBundle(
        runId: String,
        keepRecent: Int? = null,
        compressModelConfig: AgentModelClient.ModelConfig? = null,
        childTaskId: String? = null,
    ): Bundle = Bundle().apply {
        putString(KEY_RUN_ID, runId)
        childTaskId?.let { putString("compact_child_task_id", it) }
        keepRecent?.let { putInt("compact_keep_recent", it) }
        compressModelConfig?.let { putString("compact_model_config", json.encodeToString(it)) }
    }

    fun compactChildTaskFromBundle(bundle: Bundle): String? = bundle.getString("compact_child_task_id")

    fun compactModelConfigFromBundle(bundle: Bundle): AgentModelClient.ModelConfig? =
        bundle.getString("compact_model_config")?.let { json.decodeFromString<AgentModelClient.ModelConfig>(it) }

    fun compactKeepRecentFromBundle(bundle: Bundle): Int =
        bundle.getInt(KEY_COMPACT_KEEP_RECENT, AgentContextCompactor.DEFAULT_KEEP_RECENT)


    fun attachRunResponseBundle(runId: String, attached: Boolean): Bundle = Bundle().apply {
        putString(KEY_RUN_ID, runId)
        putBoolean(KEY_OK, attached)
    }

    fun attachRunSucceeded(bundle: Bundle): Boolean = bundle.getBoolean(KEY_OK)

    fun runIdFromBundle(bundle: Bundle): String =
        bundle.getString(KEY_RUN_ID).orEmpty()

    fun hostCallToBundle(call: AgentHostCall): Bundle = Bundle().apply {
        putString(KEY_CALL_ID, call.callId)
        putString(KEY_TOOL_NAME, call.toolName)
        putString(KEY_ARGUMENTS_JSON, call.argumentsJson)
        putParcelableArrayList(KEY_ATTACHMENTS, ArrayList(call.attachments.map(::hostAttachmentToBundle)))
    }

    fun hostCallFromBundle(bundle: Bundle): AgentHostCall = AgentHostCall(
        callId = bundle.getString(KEY_CALL_ID).orEmpty(),
        toolName = bundle.getString(KEY_TOOL_NAME).orEmpty(),
        argumentsJson = bundle.getString(KEY_ARGUMENTS_JSON).orEmpty(),
        attachments = hostAttachmentsFromBundle(bundle),
    )

    fun hostEventToBundle(event: AgentHostEvent): Bundle = Bundle().apply {
        putString(KEY_CALL_ID, event.callId)
        putString(KEY_TYPE, event.type)
        putString(KEY_SESSION_ID, event.sessionId)
        putString(KEY_PAYLOAD, event.payload.boundedText(MAX_HOST_PAYLOAD_CHARS))
    }

    fun hostEventFromBundle(bundle: Bundle): AgentHostEvent = AgentHostEvent(
        callId = bundle.getString(KEY_CALL_ID).orEmpty(),
        type = bundle.getString(KEY_TYPE).orEmpty(),
        sessionId = bundle.getString(KEY_SESSION_ID).orEmpty(),
        payload = bundle.getString(KEY_PAYLOAD).orEmpty(),
    )

    fun hostResultToBundle(result: AgentHostResult): Bundle = Bundle().apply {
        putString(KEY_CALL_ID, result.callId)
        putBoolean(KEY_OK, result.ok)
        putString(KEY_PAYLOAD, result.payload.boundedText(MAX_HOST_PAYLOAD_CHARS))
        putString(KEY_ERROR_CODE, result.errorCode)
        putString(KEY_ERROR_MESSAGE, result.errorMessage?.boundedText(MAX_DRAIN_CONTENT_CHARS))
        putBoolean(KEY_RETRYABLE, result.retryable)
        putParcelableArrayList(
            KEY_ATTACHMENTS,
            ArrayList(result.attachments.map(::hostAttachmentToBundle)),
        )
    }

    fun hostResultFromBundle(bundle: Bundle): AgentHostResult = AgentHostResult(
        callId = bundle.getString(KEY_CALL_ID).orEmpty(),
        ok = bundle.getBoolean(KEY_OK),
        payload = bundle.getString(KEY_PAYLOAD).orEmpty(),
        errorCode = bundle.getString(KEY_ERROR_CODE),
        errorMessage = bundle.getString(KEY_ERROR_MESSAGE),
        retryable = bundle.getBoolean(KEY_RETRYABLE),
        attachments = hostAttachmentsFromBundle(bundle),
    )

    fun closeHostAttachments(bundle: Bundle?) {
        runCatching {
            bundle?.getParcelableArrayList(KEY_ATTACHMENTS, Bundle::class.java).orEmpty()
                .forEach { attachment ->
                    attachment.getParcelable(
                        KEY_FILE_DESCRIPTOR,
                        ParcelFileDescriptor::class.java,
                    )?.close()
                }
        }
    }

    private fun hostAttachmentToBundle(attachment: AgentHostAttachment): Bundle = Bundle().apply {
        putString(KEY_NAME, attachment.name)
        putString(KEY_MIME_TYPE, attachment.mimeType)
        putString(KEY_URI, attachment.uri)
        attachment.fileDescriptor?.let { putParcelable(KEY_FILE_DESCRIPTOR, it) }
    }

    private fun hostAttachmentsFromBundle(bundle: Bundle): List<AgentHostAttachment> =
        bundle.getParcelableArrayList(KEY_ATTACHMENTS, Bundle::class.java).orEmpty().map { item ->
            AgentHostAttachment(
                name = item.getString(KEY_NAME).orEmpty(),
                mimeType = item.getString(KEY_MIME_TYPE).orEmpty(),
                uri = item.getString(KEY_URI),
                fileDescriptor = item.getParcelable(
                    KEY_FILE_DESCRIPTOR,
                    ParcelFileDescriptor::class.java,
                ),
            )
        }

    private fun String.boundedText(maxChars: Int): String =
        if (length <= maxChars) this else take((maxChars - TRUNCATED_SUFFIX.length).coerceAtLeast(0)) + TRUNCATED_SUFFIX

    private fun requireStartRequestWithinBinderBudget(bundle: Bundle) {
        val parcel = Parcel.obtain()
        val sizeBytes = try {
            parcel.writeBundle(bundle)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
        if (sizeBytes > MAX_START_REQUEST_PARCEL_BYTES) {
            throw PayloadTooLargeException(sizeBytes)
        }
    }

    /** 将 [AgentEvent] 打包为可跨进程传递的 [Bundle]。 */
    fun eventToBundle(event: AgentEvent, historyDescriptor: ParcelFileDescriptor? = null): Bundle = Bundle().apply {
        when (event) {
            is AgentEvent.GuiControlChanged -> {
                putString(KEY_TYPE, "gui_control_changed")
                putString("status", event.status.wireValue)
            }

            is AgentEvent.DecisionFallback -> {
                putString(KEY_TYPE, "decision_fallback")
                putString("policy", event.policy)
                putString("reason", event.reason)
            }

            is AgentEvent.RunStarted -> {
                putString(KEY_TYPE, "run_started")
                putInt("initial_images", event.initialImages)
                putInt("initial_image_bytes", event.initialImageBytes)
                putInt("tool_count", event.toolCount)
                putBoolean("terminal_tools", event.terminalTools)
            }

            is AgentEvent.DispatchCreated -> {
                putString(KEY_TYPE, "dispatch_created")
                putString("conversation_id", event.conversationId)
                putString("title", event.title)
                putString("dispatch_parent_id", event.dispatchParentId)
                putString("dispatch_id", event.dispatchId)
                putString("run_id", event.runId)
                putString("brief", event.brief)
            }

            is AgentEvent.RoundStarted -> {
                putString(KEY_TYPE, "round_started")
                putInt("round", event.round)
                putInt("message_count", event.messageCount)
                putString("history_snapshot_id", event.historySnapshotId)
            }

            is AgentEvent.ModelRetryScheduled -> {
                putString(KEY_TYPE, "model_retry_scheduled")
                putInt("round", event.round)
                putInt("attempt", event.attempt)
                putInt("max_attempts", event.maxAttempts)
                putInt("delay_ms", event.delayMs)
                putString("reason_code", event.reasonCode)
                putString("reason_detail", event.reasonDetail)
                putBoolean("permanent", event.permanent)
            }

            is AgentEvent.ErrorReconnectChanged -> {
                putString(KEY_TYPE, "error_reconnect_changed")
                putInt("round", event.round)
                putString("reconnect_id", event.reconnectId)
                putString("status", event.status)
                putLong("elapsed_ms", event.elapsedMs)
                putString("reason_code", event.reasonCode)
                putString("reason_detail", event.reasonDetail)
            }

            is AgentEvent.ProviderRequestStarted -> {
                putString(KEY_TYPE, "provider_request_started")
                putInt("round", event.round)
            }

            is AgentEvent.ProviderResponseStarted -> {
                putString(KEY_TYPE, "provider_response_started")
                putInt("round", event.round)
                putInt("http_code", event.httpCode)
            }

            is AgentEvent.AssistantBlockStart -> {
                putString(KEY_TYPE, "assistant_block_start")
                putInt("round", event.round)
                putString("kind", event.kind.name)
                putInt("index", event.index)
                event.blockId?.let { putString("block_id", it) }
                event.name?.let { putString("name", it) }
            }

            is AgentEvent.AssistantBlockDelta -> {
                putString(KEY_TYPE, "assistant_block_delta")
                putInt("round", event.round)
                putString("kind", event.kind.name)
                putInt("index", event.index)
                putInt("delta_chars", event.deltaChars)
                putString("delta", event.delta)
            }

            is AgentEvent.AssistantBlockEnd -> {
                putString(KEY_TYPE, "assistant_block_end")
                putInt("round", event.round)
                putString("kind", event.kind.name)
                putInt("index", event.index)
                event.blockId?.let { putString("block_id", it) }
                event.name?.let { putString("name", it) }
                putInt("content_chars", event.contentChars)
                event.replacementContent?.let { putString("replacement_content", it) }
            }

            is AgentEvent.AssistantReceived -> {
                putString(KEY_TYPE, "assistant_received")
                putInt("round", event.round)
                putInt("content_chars", event.contentChars)
                putString("reasoning_content", event.reasoningContent)
                putStringArrayList("tool_names", ArrayList(event.toolNames))
            }

            is AgentEvent.ChildContextUpdated -> {
                putString(KEY_TYPE, "child_context_updated")
                putString("child_context_json", event.stats.toJson().toString())
            }

            is AgentEvent.UsageReceived -> {
                putString(KEY_TYPE, "usage_received")
                putInt("round", event.round)
                putBoolean("projected", event.projected)
                event.requestHistoryTokens?.let { putInt("request_history_tokens", it) }
                event.requestOverheadTokens?.let { putInt("request_overhead_tokens", it) }
                event.requestPrefixState?.let { putString("request_prefix_state", it) }
                event.requestToolsState?.let { putString("request_tools_state", it) }
                event.requestSystemState?.let { putString("request_system_state", it) }
                event.requestHistoryState?.let { putString("request_history_state", it) }
                event.cacheKeyState?.let { putString("cache_key_state", it) }
                putTokenUsage(event.usage)
            }

            is AgentEvent.UserSupplementReceived -> {
                putString(KEY_TYPE, "user_supplement_received")
                putInt("index", event.index)
                putString("text", event.text)
                putString("request_id", event.requestId)
                putString("images_json", event.imagesJson)
            }

            is AgentEvent.QuestionRequested -> {
                putString(KEY_TYPE, "question_requested")
                putString("question_request_json", AgentQuestionCodec.requestToJson(event.request).toString())
            }

            is AgentEvent.QuestionResolved -> {
                putString(KEY_TYPE, "question_resolved")
                putString("question_id", event.questionId)
                putString(KEY_RUN_ID, event.runId)
                putString("question_status", event.status.name)
                event.answer?.let { putString("question_answer_json", AgentQuestionCodec.answerToJson(it).toString()) }
            }

            is AgentEvent.ToolStarted -> {
                putString(KEY_TYPE, "tool_started")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("name", event.name)
                putString("args_preview", event.argsPreview)
                event.command?.let { putString("command", it) }
                event.argumentsDetail?.let { putString("arguments_detail", it) }
            }

            is AgentEvent.ToolFinished -> {
                putString(KEY_TYPE, "tool_finished")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("name", event.name)
                putString("result_summary", event.resultSummary)
                putInt("image_count", event.imageCount)
                putInt("image_bytes", event.imageBytes)
                event.success?.let { putBoolean("success", it) }
                event.resultDetail?.let { putString("result_detail", it) }
                if (event.mediaPreviewsJson != "[]") putString("media_previews_json", event.mediaPreviewsJson)
            }

            is AgentEvent.HostedToolStarted -> {
                putString(KEY_TYPE, "hosted_tool_started")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("name", event.name)
            }

            is AgentEvent.HostedToolFinished -> {
                putString(KEY_TYPE, "hosted_tool_finished")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("name", event.name)
                putBoolean("success", event.success)
            }

            is AgentEvent.ToolImagesAttached -> {
                putString(KEY_TYPE, "tool_images_attached")
                putInt("round", event.round)
                putString("tool_name", event.toolName)
                putInt("image_count", event.imageCount)
                putInt("image_bytes", event.imageBytes)
            }

            is AgentEvent.AutoCompactWaiting -> {
                putString(KEY_TYPE, "auto_compact_waiting")
                putInt("round", event.round)
            }

            is AgentEvent.ContextCompactionStarted -> {
                putString(KEY_TYPE, "context_compaction_started")
                putString("model_name", event.modelName)
                putInt("round", event.round)
            }

            is AgentEvent.ContextCompacted -> {
                putString(KEY_TYPE, "context_compacted")
                putInt("round", event.round)
                putBoolean("applied", event.applied)
                putInt("original_count", event.originalCount)
                putInt("compacted_count", event.compactedCount)
                putString("compressor_label", event.compressorLabel)
                putBoolean("pruning_only", event.pruningOnly)
                putBoolean("context_blocked", event.blocked)
                putString("context_reason", event.reason)
                if (historyDescriptor == null) putString("history_json", encodeConversationHistory(event.history))
                else putParcelable(KEY_TRANSCRIPT_FD, historyDescriptor)
            }

            is AgentEvent.RunFinished -> {
                putString(KEY_TYPE, "run_finished")
                putInt("round", event.round)
                putInt("content_chars", event.contentChars)
                event.generatedAtMillis?.let { putLong("generated_at_millis", it) }
            }

            is AgentEvent.RunFailed -> {
                putString(KEY_TYPE, "run_failed")
                putString("reason", event.reason)
            }
        }
    }

    /** 将 [Bundle] 还原为 [AgentEvent]，无法识别时返回 null。 */
    fun eventFromBundle(bundle: Bundle): AgentEvent? = when (bundle.getString(KEY_TYPE)) {
        "gui_control_changed" -> GuiControlStatus.fromWireValue(bundle.getString("status").orEmpty())
            ?.let { AgentEvent.GuiControlChanged(it) }

        "decision_fallback" -> AgentEvent.DecisionFallback(
            policy = bundle.getString("policy").orEmpty(),
            reason = bundle.getString("reason").orEmpty(),
        )

        "run_started" -> AgentEvent.RunStarted(
            initialImages = bundle.getInt("initial_images"),
            initialImageBytes = bundle.getInt("initial_image_bytes"),
            toolCount = bundle.getInt("tool_count"),
            terminalTools = bundle.getBoolean("terminal_tools"),
        )

        "dispatch_created" -> AgentEvent.DispatchCreated(
            conversationId = bundle.getString("conversation_id").orEmpty(),
            title = bundle.getString("title").orEmpty(),
            dispatchParentId = bundle.getString("dispatch_parent_id").orEmpty(),
            dispatchId = bundle.getString("dispatch_id").orEmpty(),
            runId = bundle.getString("run_id").orEmpty(),
            brief = bundle.getString("brief").orEmpty(),
        )

        "round_started" -> AgentEvent.RoundStarted(
            round = bundle.getInt("round"),
            messageCount = bundle.getInt("message_count"),
            historySnapshotId = bundle.getString("history_snapshot_id").orEmpty(),
        )

        "model_retry_scheduled" -> AgentEvent.ModelRetryScheduled(
            round = bundle.getInt("round"),
            attempt = bundle.getInt("attempt", 1),
            maxAttempts = bundle.getInt("max_attempts", 3),
            delayMs = bundle.getInt("delay_ms", 2_000),
            reasonCode = bundle.getString("reason_code").orEmpty(),
            reasonDetail = bundle.getString("reason_detail").orEmpty(),
            permanent = bundle.getBoolean("permanent", false),
        )

        "error_reconnect_changed" -> AgentEvent.ErrorReconnectChanged(
            round = bundle.getInt("round"),
            reconnectId = bundle.getString("reconnect_id").orEmpty(),
            status = bundle.getString("status").orEmpty(),
            elapsedMs = bundle.getLong("elapsed_ms"),
            reasonCode = bundle.getString("reason_code").orEmpty(),
            reasonDetail = bundle.getString("reason_detail").orEmpty(),
        )

        "provider_request_started" -> AgentEvent.ProviderRequestStarted(
            round = bundle.getInt("round"),
        )

        "provider_response_started" -> AgentEvent.ProviderResponseStarted(
            round = bundle.getInt("round"),
            httpCode = bundle.getInt("http_code"),
        )

        "assistant_block_start" -> AgentEvent.AssistantBlockStart(
            round = bundle.getInt("round"),
            kind = AgentEvent.AssistantBlockKind.valueOf(
                bundle.getString("kind").orEmpty()
            ),
            index = bundle.getInt("index"),
            blockId = bundle.getString("block_id"),
            name = bundle.getString("name"),
        )

        "assistant_block_delta" -> AgentEvent.AssistantBlockDelta(
            round = bundle.getInt("round"),
            kind = AgentEvent.AssistantBlockKind.valueOf(
                bundle.getString("kind").orEmpty()
            ),
            index = bundle.getInt("index"),
            deltaChars = bundle.getInt("delta_chars"),
            delta = bundle.getString("delta").orEmpty(),
        )

        "assistant_block_end" -> AgentEvent.AssistantBlockEnd(
            round = bundle.getInt("round"),
            kind = AgentEvent.AssistantBlockKind.valueOf(
                bundle.getString("kind").orEmpty()
            ),
            index = bundle.getInt("index"),
            blockId = bundle.getString("block_id"),
            name = bundle.getString("name"),
            contentChars = bundle.getInt("content_chars"),
            replacementContent = bundle.getString("replacement_content"),
        )

        "assistant_received" -> AgentEvent.AssistantReceived(
            round = bundle.getInt("round"),
            contentChars = bundle.getInt("content_chars"),
            reasoningContent = bundle.getString("reasoning_content").orEmpty(),
            toolNames = bundle.getStringArrayList("tool_names").orEmpty(),
        )

        "child_context_updated" -> AgentEvent.ChildContextUpdated(
            io.github.mangi.eta.agent.delegation.SubAgentContextStats.fromJson(org.json.JSONObject(bundle.getString("child_context_json").orEmpty())))
        "usage_received" -> AgentEvent.UsageReceived(
            round = bundle.getInt("round"),
            usage = bundle.getTokenUsage(),
            projected = bundle.getBoolean("projected", false),
            requestHistoryTokens = bundle.optionalInt("request_history_tokens"),
            requestOverheadTokens = bundle.optionalInt("request_overhead_tokens"),
            requestPrefixState = bundle.getString("request_prefix_state"),
            requestToolsState = bundle.getString("request_tools_state"),
            requestSystemState = bundle.getString("request_system_state"),
            requestHistoryState = bundle.getString("request_history_state"),
            cacheKeyState = bundle.getString("cache_key_state"),
        )

        "user_supplement_received" -> AgentEvent.UserSupplementReceived(
            index = bundle.getInt("index"),
            text = bundle.getString("text").orEmpty(),
            requestId = bundle.getString("request_id").orEmpty(),
            imagesJson = bundle.getString("images_json") ?: "[]",
        )

        "question_requested" -> runCatching {
            AgentEvent.QuestionRequested(AgentQuestionCodec.requestFromJson(
                org.json.JSONObject(bundle.getString("question_request_json").orEmpty())))
        }.getOrNull()

        "question_resolved" -> runCatching {
            val status = AgentQuestionStatus.valueOf(bundle.getString("question_status").orEmpty())
            require(status != AgentQuestionStatus.Waiting)
            val answer = bundle.getString("question_answer_json")?.let {
                AgentQuestionCodec.answerFromJson(org.json.JSONObject(it))
            }
            require((status == AgentQuestionStatus.Answered) == (answer != null))
            AgentEvent.QuestionResolved(bundle.getString("question_id").orEmpty(),
                bundle.getString(KEY_RUN_ID).orEmpty(), status, answer)
        }.getOrNull()

        "tool_started" -> AgentEvent.ToolStarted(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            name = bundle.getString("name").orEmpty(),
            argsPreview = bundle.getString("args_preview").orEmpty(),
            command = bundle.getString("command"),
            argumentsDetail = bundle.getString("arguments_detail"),
        )

        "tool_finished" -> AgentEvent.ToolFinished(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            name = bundle.getString("name").orEmpty(),
            resultSummary = bundle.getString("result_summary").orEmpty(),
            imageCount = bundle.getInt("image_count"),
            imageBytes = bundle.getInt("image_bytes"),
            success = if (bundle.containsKey("success")) bundle.getBoolean("success") else null,
            resultDetail = bundle.getString("result_detail"),
            mediaPreviewsJson = bundle.getString("media_previews_json") ?: "[]",
        )

        "hosted_tool_started" -> AgentEvent.HostedToolStarted(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            name = bundle.getString("name").orEmpty(),
        )

        "hosted_tool_finished" -> AgentEvent.HostedToolFinished(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            name = bundle.getString("name").orEmpty(),
            success = bundle.getBoolean("success"),
        )

        "tool_images_attached" -> AgentEvent.ToolImagesAttached(
            round = bundle.getInt("round"),
            toolName = bundle.getString("tool_name").orEmpty(),
            imageCount = bundle.getInt("image_count"),
            imageBytes = bundle.getInt("image_bytes"),
        )

        "auto_compact_waiting" -> AgentEvent.AutoCompactWaiting(round = bundle.getInt("round"))

        "context_compaction_started" -> AgentEvent.ContextCompactionStarted(
            round = bundle.getInt("round"),
            modelName = bundle.getString("model_name").orEmpty(),
        )

        "context_compacted" -> AgentEvent.ContextCompacted(
            round = bundle.getInt("round"),
            applied = bundle.getBoolean("applied"),
            originalCount = bundle.getInt("original_count"),
            compactedCount = bundle.getInt("compacted_count"),
            history = if (bundle.containsKey(KEY_TRANSCRIPT_FD)) AgentRuntimeTranscriptTransfer.readFromBundle(bundle)
                else decodeConversationHistory(bundle.getString("history_json")),
            compressorLabel = bundle.getString("compressor_label").orEmpty(),
            blocked = bundle.getBoolean("context_blocked", false),
            reason = bundle.getString("context_reason").orEmpty(),
            pruningOnly = bundle.getBoolean("pruning_only",
                bundle.getString("compressor_label") == AgentEvent.PRUNING_ONLY_COMPRESSOR_LABEL),
        )

        "run_finished" -> AgentEvent.RunFinished(
            round = bundle.getInt("round"),
            contentChars = bundle.getInt("content_chars"),
            generatedAtMillis = bundle.getLong("generated_at_millis", 0L).takeIf { it > 0L },
        )

        "run_failed" -> AgentEvent.RunFailed(
            reason = bundle.getString("reason").orEmpty(),
        )

        else -> null
    }

    private fun encodeConversationHistory(
        history: List<AgentModelClient.ConversationMessage>,
    ): String {
        val array = org.json.JSONArray()
        history.forEach { message ->
            array.put(io.github.mangi.eta.agent.model.AgentConversationCodec.toJsonObject(message))
        }
        return array.toString()
    }

    private fun decodeConversationHistory(raw: String?): List<AgentModelClient.ConversationMessage> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = org.json.JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    add(io.github.mangi.eta.agent.model.AgentConversationCodec.fromJsonObject(item))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun Bundle.putTokenUsage(usage: AgentTokenUsage) {
        usage.contextTokens?.let { putInt("usage_context_tokens", it) }
        usage.inputTokens?.let { putInt("usage_input_tokens", it) }
        usage.outputTokens?.let { putInt("usage_output_tokens", it) }
        usage.reasoningTokens?.let { putInt("usage_reasoning_tokens", it) }
        usage.cachedTokens?.let { putInt("usage_cached_tokens", it) }
        usage.cacheCreationTokens?.let { putInt("usage_cache_creation_tokens", it) }
    }

    private fun Bundle.getTokenUsage(): AgentTokenUsage = AgentTokenUsage(
        contextTokens = if (containsKey("usage_context_tokens")) getInt("usage_context_tokens") else null,
        inputTokens = if (containsKey("usage_input_tokens")) getInt("usage_input_tokens") else null,
        outputTokens = if (containsKey("usage_output_tokens")) getInt("usage_output_tokens") else null,
        reasoningTokens = if (containsKey("usage_reasoning_tokens")) getInt("usage_reasoning_tokens") else null,
        cachedTokens = if (containsKey("usage_cached_tokens")) getInt("usage_cached_tokens") else null,
        cacheCreationTokens = if (containsKey("usage_cache_creation_tokens")) getInt("usage_cache_creation_tokens") else null,
    )

    private fun decodeReasoningCapabilities(raw: String?): ModelReasoningCapabilities? =
        runCatching {
            raw?.let { json.decodeFromString<ModelReasoningCapabilities>(it) }
        }.getOrNull()

    private fun decodeCustomHeaders(raw: String?): List<CustomHeader> =
        runCatching {
            raw?.let { json.decodeFromString<List<CustomHeader>>(it) } ?: emptyList()
        }.getOrDefault(emptyList())

    private fun decodeCustomBody(raw: String?): List<CustomBody> =
        runCatching {
            raw?.let { json.decodeFromString<List<CustomBody>>(it) } ?: emptyList()
        }.getOrDefault(emptyList())

    private fun Bundle.optionalInt(key: String): Int? =
        if (containsKey(key)) getInt(key) else null

    /** 现代键优先；只发过 3.4.x 旧键的入口按旧键取值，两键都缺席时才落到默认值。 */
    private fun Bundle.booleanFlag(modernKey: String, legacyKey: String, default: Boolean): Boolean =
        when {
            containsKey(modernKey) -> getBoolean(modernKey)
            containsKey(legacyKey) -> getBoolean(legacyKey)
            else -> default
        }

    private fun validatedXiaomiToolsBridgeCatalog(raw: String?): String {
        val value = raw.orEmpty()
        require(value.length <= MAX_XIAOMI_TOOLS_BRIDGE_CATALOG_CHARS) {
            "超级小爱 ToolsBridge 能力目录过大"
        }
        return value
    }
}
