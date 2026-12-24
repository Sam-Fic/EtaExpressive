package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemoteAgentEvent
import io.github.mangi.eta.agent.remote.RemoteAgentProtocolAdapter
import io.github.mangi.eta.agent.remote.RemoteAttachment
import io.github.mangi.eta.agent.remote.RemoteCapabilities
import io.github.mangi.eta.agent.remote.RemoteConnectionStatus
import io.github.mangi.eta.agent.remote.RemoteConnectionSupervisor
import io.github.mangi.eta.agent.remote.RemoteDirectoryEntry
import io.github.mangi.eta.agent.remote.RemoteFailure
import io.github.mangi.eta.agent.remote.RemoteHost
import io.github.mangi.eta.agent.remote.RemoteHttpClient
import io.github.mangi.eta.agent.remote.RemoteServerAddress
import io.github.mangi.eta.agent.remote.RemoteServerConfig
import io.github.mangi.eta.agent.remote.RemoteSession
import io.github.mangi.eta.agent.remote.RemoteSessionInfo
import io.github.mangi.eta.core.AndroidAgentLogger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl

/**
 * HAPI 协议适配器。
 *
 * HAPI 是「桌面 agent 的遥控栈」：hub 跑在电脑上，包住 pi / Claude Code / Codex 等
 * 原生 agent，客户端通过 **REST + SSE** 接管同一个会话。ETA 在这里只是它的又一个
 * 客户端，不需要桌面侧做任何改动。
 *
 * 实现要点（均为实测结论，见 `docs/HAPI_REMOTE_PLAN.md` §10）：
 *
 * - **鉴权是两层**：用户填的 access token 只用于 `POST /api/auth` 换 JWT，之后所有请求
 *   都带 JWT。见 [HapiAuth]。
 * - **只有明文 HTTP**。hub 本地端点就是 `http://ip:3006`，没有 TLS；ETA 的
 *   `network_security_config` 已允许 cleartext，所以这里直接 http，不做 scheme 猜测。
 * - **长连接必须自己管**。Bun 的 `idleTimeout` 约 30 秒、心跳也正好 30 秒，
 *   重连是常态路径而不是异常处理。见 [HapiEventStream]。
 */
internal class HapiRemoteAdapter : RemoteAgentProtocolAdapter {
    override val protocolId: String = PROTOCOL_ID

    override val capabilities: RemoteCapabilities = RemoteCapabilities(
        // 待审批（`session.agentState.requests`）在 S4 接上了：它不在消息流里，
        // 但确实是「有东西等你点」的一条提问，和远端问句走同一张卡。
        supportsPrompt = true,
        supportsSessions = true,
        // 模型切换要按 session 的 flavor 走不同的 model 列表，暂不支持。
        supportsModelSwitch = false,
        // 附件（S5）：`POST /sessions/:id/upload` 收 base64，回落盘 path；发消息时
        // `attachments[]` 带的就是这串 path，hub 自己去读文件。
        supportsAttachments = true,
        supportsInterrupt = true,
        // 历史分页：`latest` 首页已接（S2），但往回翻页的**请求参数名**未实测——
        // `nextBeforeSeq`/`nextBeforeAt` 是响应里的游标，不能倒推查询参数。
        // 猜错的代价是「翻页静默无反应」，比不做更糟，等有样本再开。
        supportsHistoryPaging = false,
        // 新建会话（S5-B）：`GET /machines` → `POST /machines/:id/list-directory` →
        // `POST /machines/:id/spawn`。三跳都是 REST，hub 侧不需要任何配合。
        supportsNewSession = true,
        // 同一个「+」，这里要先挑机器 + 目录 + agent，pi 那边是「照旧再来一个」。
        newSessionNeedsTarget = true,
    )

    override fun open(
        config: RemoteServerConfig,
        scope: CoroutineScope,
        onEvent: (RemoteAgentEvent) -> Unit,
    ): RemoteSession = HapiRemoteSession(config, scope, onEvent)

    companion object {
        const val PROTOCOL_ID = "hapi"

        /** hub 默认端口（`hapi hub` 的默认监听端口）。 */
        const val DEFAULT_PORT = 3006

        /** 本项目实现所对应的 hub 协议版本，取自 `GET /health` 的 `protocolVersion`。 */
        const val SUPPORTED_PROTOCOL_VERSION = 1
    }
}

/**
 * 一条连到 hub 的实时会话。
 *
 * 连接顺序是**固定的三步**，每一步失败的原因和处置都不同，所以不能合成「连不上」一句话：
 *
 * 1. `GET /health` — 免鉴权。失败 = 地址不对/不是 hub；`protocolVersion` 不符 = 版本不兼容。
 * 2. `POST /api/auth` — 令牌错在这一步就说清楚，不要等 SSE 回 401。
 * 3. `GET /api/events?all=true` — 事件流。到这里之后的重连由 [HapiEventStream] 自己管。
 */
private class HapiRemoteSession(
    private val config: RemoteServerConfig,
    private val scope: CoroutineScope,
    private val onEvent: (RemoteAgentEvent) -> Unit,
) : RemoteSession {

    /**
     * 目标 origin。
     *
     * 主机名不合法时这里会是 null 而不是抛异常：`open()` 由协调器在收集协程里调用，
     * 一个构造期异常会顺着协程把整条远程链路打死，界面上只剩永远不动的「连接中」。
     */
    private val origin: HttpUrl? = runCatching {
        HttpUrl.Builder()
            .scheme("http")
            .host(RemoteServerAddress.bareHost(config.host.trim()))
            .port(config.port)
            .build()
    }.getOrNull()

    private val _status = MutableStateFlow<RemoteConnectionStatus>(RemoteConnectionStatus.Disconnected)
    override val status: StateFlow<RemoteConnectionStatus> = _status.asStateFlow()

    private var http: HapiHttp? = null
    private var auth: HapiAuth? = null
    private var stream: HapiEventStream? = null

    /** 当前选中的 HAPI 会话 id。决定读哪条会话的消息。 */
    @Volatile private var activeSessionId: String? = null

    /** 当前会话的消息表。切会话整体换掉，实时帧与补拉页都往这里幂等合并。 */
    private val messages = HapiMessageStore()

    /**
     * 已发出、还没落位的消息。快照每次重算都会把它并到末尾，所以乐观行不会
     * 因为「下一条别人的消息到达」而消失——S3 之前它正是这么消失的。
     */
    private val outbox = HapiOutbox()

    /**
     * 本端刚 abort 过。
     *
     * 只用于**压掉**「有 tool-call 没等到 result」那条转圈判据：abort 掉的那个工具
     * 永远不会再回结果，不压的话界面会对着一个已经停下的回合一直转圈。等到下一次
     * 发送（或服务端说 thinking=true）就复位——那时是新的一轮了。
     */
    @Volatile private var aborted = false

    /**
     * 会话运行态，来自 `session-updated` 的字段级补丁与 `GET /api/sessions`。
     *
     * [sessionActive] 是「agent 进程还活着」，[sessionThinking] 是「模型正在推理」。
     * 两者都不是「这一轮还没完」的充分条件（工具执行期间 `thinking` 可能为假），
     * 所以界面的转圈状态由 [snapshot] 里三者取或。
     */
    @Volatile private var sessionActive = false
    @Volatile private var sessionThinking = false
    @Volatile private var sessionModelLabel: String? = null

    /**
     * 当前会话的 flavor（`claude` / `codex` / `pi`…）。
     *
     * 审批回复的**请求体形状**由它决定（见 [HapiApproval]）：Claude 系认 `allowTools`、
     * Codex 系认 `decision`。用错形状不会报错，只会「点了没反应」，所以必须留着。
     */
    @Volatile private var sessionFlavor: String? = null

    /**
     * 待审批请求：`requestId → 请求`。
     *
     * 来自 `session.agentState.requests`，**不在消息流里**。这是唯一权威来源——提交审批时
     * hub 也拿它查表（不在表里就 404），所以工具卡上的 `toolCallId` 不能当请求 id 用。
     *
     * 整块替换而不是字段级合并：它代表「此刻有哪些确认等着」，合并会让已经答完的请求
     * 永远留在卡片上。用不可变 Map 整体换掉，读侧无需加锁。
     */
    @Volatile private var pendingRequests: Map<String, HapiPermissionRequest> = emptyMap()

    /** `agentState` 的版本号闸门：补丁乱序到达时挡住旧的，免得已答的确认弹回来。 */
    @Volatile private var agentStateVersion: Long = 0L

    /** 已经提醒过「去电脑上回答」的请求 id，避免每次重算都再弹一次。 */
    private val notedQuestions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 上传过的附件：`path → 原始文件名 / mime / 大小`。
     *
     * key 是**服务端回落盘路径**，也就是 `uploadAttachment` 返回给界面的 id。发消息时
     * 要用它拼 `attachments[]`（hub 的 schema 要求 `{id, filename, mimeType, size, path}`
     * 全在），而 path 里那个文件名已经被服务端改写成 `<ts>-<uuid>-<原名>`，
     * 反推不回原始名字。
     *
     * 只活在这条连接里：上传落点（`/tmp/hapi-blobs/…`）本身也会被系统 tmp 清理，
     * 不是长期存储。找不到就说明这条附件过期了，宁可让用户重选，也不要发一个
     * 服务端读不到的路径过去。
     */
    private val uploads = LinkedHashMap<String, HapiUploadedFile>()

    private var sessionsRefreshJob: Job? = null
    private var messagesRefreshJob: Job? = null
    private var stateRefreshJob: Job? = null
    private var localIdSeq = 0L

    private val connectJob: Job = scope.launch { connect() }

    // ─── 连接 ───────────────────────────────────────────────────────────────

    private suspend fun connect() {
        val origin = origin
        if (origin == null) {
            _status.value = RemoteConnectionStatus.Failed(
                RemoteFailure.Kind.MalformedAddress,
                config.host,
            )
            return
        }
        _status.value = RemoteConnectionStatus.Connecting

        val http = HapiHttp(origin)
        val auth = HapiAuth(origin, config.authToken.trim(), http.client)
        this.http = http
        this.auth = auth

        // 前两步带有限重试：hub 刚重启、Wi-Fi 刚切过来时它们会短暂失败，
        // 而这属于「再试一次就好」的范畴，不该让用户手动点重试。
        var attempt = 0
        while (true) {
            val failure = runCatching { handshake(http, auth) }
                .exceptionOrNull()
                ?.let { it.toFailureOrNull(origin) }
                ?: break
            if (failure.terminal) {
                _status.value = RemoteConnectionStatus.Failed(failure.kind, failure.detail)
                return
            }
            attempt += 1
            if (attempt > MAX_HANDSHAKE_ATTEMPTS) {
                _status.value = RemoteConnectionStatus.Failed(failure.kind, failure.detail)
                return
            }
            AndroidAgentLogger.warn("HAPI handshake retry $attempt: ${failure.kind} (${failure.detail})")
            if (failure.kind == RemoteFailure.Kind.ConnectTimeout) {
                RemoteHttpClient.preferWifiOnNextAttempt()
            }
            _status.value = RemoteConnectionStatus.Reconnecting(attempt, failure.kind, failure.detail)
            delay(HANDSHAKE_BACKOFF_MS * attempt)
        }

        stream = HapiEventStream(
            scope = scope,
            auth = auth,
            client = http.sseClient,
            url = eventsUrl(origin),
            listener = streamListener,
        ).also { it.start() }
    }

    /**
     * 健康检查 + 换令牌。失败以异常抛出，由 [connect] 统一翻译成失败性质。
     */
    private suspend fun handshake(http: HapiHttp, auth: HapiAuth) {
        val health = try {
            http.health()
        } catch (e: HapiHttpException) {
            throw HapiHandshakeException(
                if (e.code == HTTP_NOT_FOUND) RemoteFailure.Kind.NotFound else RemoteFailure.Kind.Unknown,
                "HTTP ${e.code}",
            )
        }
        if (health.protocolVersion != HapiRemoteAdapter.SUPPORTED_PROTOCOL_VERSION) {
            throw HapiHandshakeException(
                RemoteFailure.Kind.ProtocolMismatch,
                "protocolVersion=${health.protocolVersion}",
            )
        }
        // 只是为了让令牌错在这一步暴露，令牌本身由 auth 自己缓存。
        auth.token()
    }

    /** 异常 → 失败性质；不是我们能识别的异常就返回 null（继续重试）。 */
    private fun Throwable.toFailureOrNull(origin: HttpUrl): RemoteConnectionSupervisor.Failure? = when (this) {
        is HapiHandshakeException -> RemoteConnectionSupervisor.Failure(
            kind = kind,
            detail = detail,
            terminal = RemoteFailure.isTerminal(kind),
        )
        is HapiAuthException -> RemoteConnectionSupervisor.Failure(
            kind = kind,
            detail = detail,
            terminal = RemoteFailure.isTerminal(kind),
        )
        else -> RemoteConnectionSupervisor.classify(this, origin.toString())
    }

    private fun eventsUrl(origin: HttpUrl): HttpUrl = origin.newBuilder()
        .addPathSegment("api")
        .addPathSegment("events")
        .addQueryParameter("all", "true")
        .build()

    // ─── 事件流 ─────────────────────────────────────────────────────────────

    private val streamListener = object : HapiEventStream.Listener {
        override fun onStreamOpen() {
            _status.value = RemoteConnectionStatus.Connected
            // 连上（含每次重连）都对齐一次会话列表：断线期间别的客户端可能建了/删了会话。
            scope.launch { refreshSessions() }
            // 断线期间的消息帧是永久丢失的（锁屏被掐、切 Wi-Fi、hub 重启），
            // `Last-Event-ID` 只能补 hub 保留窗口内的那一段。这里无条件补拉一次尾巴：
            // 合并按 id 幂等，补重了也不会多出气泡，补漏了才是真的丢。
            scheduleMessagesRefresh()
            // 待审批同理：断线期间弹出来的确认没有任何补发机制，只能重新读一次会话详情。
            scheduleSessionStateRefresh()
        }

        override fun onStreamData(id: String?, data: String) {
            handleFrame(data)
        }

        override fun onStreamRetrying(attempt: Int, kind: RemoteFailure.Kind?, detail: String?) {
            _status.value = RemoteConnectionStatus.Reconnecting(attempt, kind, detail)
        }

        override fun onStreamFailed(kind: RemoteFailure.Kind, detail: String?) {
            _status.value = RemoteConnectionStatus.Failed(kind, detail)
        }
    }

    /**
     * 一帧事件 → 归一化事件。
     *
     * 未知类型一律静默丢弃：hub 加事件类型是常态，为它报错或白屏都不对。
     *
     * payload 位置**不统一**，这是最容易踩的一处（§10.3）：
     * `session-*` 的补丁在 `data` 下，`message-received` 的消息体在顶层 `message`，
     * `messages-consumed` 的 `localIds` 也在顶层。所以下面按类型各自取，不套统一结构。
     */
    private fun handleFrame(raw: String) {
        val envelope = parseHapiEnvelope(raw)
        if (envelope == null) {
            AndroidAgentLogger.warn("HAPI frame undecodable: chars=${raw.length}")
            return
        }
        when (envelope.type) {
            // 心跳是**普通 data 事件**（不是 `:` 注释），只用来证明连接还活着。
            // 存活判断在 HapiEventStream 里做，这里不需要额外动作。
            "heartbeat" -> Unit

            "message-received" -> handleMessageFrame(envelope)

            "session-added", "session-updated" -> {
                applySessionPatch(envelope)
                scheduleSessionsRefresh()
            }

            "session-ended" -> {
                if (envelope.sessionId != null && envelope.sessionId == activeSessionId) {
                    sessionActive = false
                    sessionThinking = false
                    // 会话被 hub 结束（agent 进程退出 / 归档）。如实说一句，别让用户
                    // 对着一个永远不动的转圈等下去。
                    onEvent(RemoteAgentEvent.SystemNote("远程会话已结束，输入会被拒绝"))
                    emitSnapshot()
                }
                scheduleSessionsRefresh()
            }

            // 有缺口：断线期间的事件已经丢了，等流自己接上是不够的，必须补拉。
            "connection-changed" -> {
                if ((envelope.body["data"] as? JsonObject)?.text("resume") == "gap") {
                    scheduleMessagesRefresh()
                    // 缺口里也可能丢掉了一整条待审批请求，它没有任何补发机制。
                    scheduleSessionStateRefresh()
                }
            }

            // 排队消息被 agent 消费。`localIds` 在顶层，没有 messageId。
            // 被取走意味着真实消息已经入表，但那一帧可能正好落在断线的空窗里，
            // 所以只对「其中有我们自己的」补拉一次尾巴，别人的消息不惊动。
            "messages-consumed" -> {
                if (envelope.sessionId == activeSessionId && outbox.markConsumed(localIdsOf(envelope))) {
                    scheduleMessagesRefresh()
                }
            }

            else -> AndroidAgentLogger.debug { "HAPI frame ignored: type=${envelope.type}" }
        }
    }

    /** 一条新消息：幂等 upsert 后整批重算一次转录本。 */
    private fun handleMessageFrame(envelope: HapiEnvelope) {
        val sessionId = activeSessionId ?: return
        if (envelope.sessionId != null && envelope.sessionId != sessionId) return
        val element = envelope.body["message"] ?: return
        val message = runCatching {
            hapiJson.decodeFromJsonElement(HapiMessage.serializer(), element)
        }.getOrNull()
        if (message == null || message.id.isBlank()) {
            AndroidAgentLogger.warn("HAPI message-received undecodable")
            return
        }
        messages.upsert(message)
        // 落位了就勾掉账上那条：同一次重算里气泡从「乐观」变成「真消息」，
        // 不会一瞬出现两个，也不会中途消失。
        outbox.reconcileWith(listOf(message))
        emitSnapshot()
    }

    /**
     * `session-updated` 是**字段级补丁**，不是整条会话。
     *
     * 实测 30 帧覆盖 28 个字段，每帧只带变了的几个（`{active,activeAt,thinking}`、
     * `{agentState,updatedAt}`、`{metadata,updatedAt}`…）。所以这里只挑用得上、且
     * **存在于本帧**的字段覆盖，缺的字段保持原值——把补丁当整条对象去替换，
     * 会让 active 在每一帧里随机变回 false。
     */
    private fun applySessionPatch(envelope: HapiEnvelope) {
        val sessionId = activeSessionId ?: return
        if (envelope.sessionId != sessionId) return
        val data = envelope.body["data"] as? JsonObject ?: return
        var changed = false
        data["active"]?.boolOrNull()?.let { if (it != sessionActive) { sessionActive = it; changed = true } }
        data["thinking"]?.boolOrNull()?.let {
            if (it != sessionThinking) {
                sessionThinking = it
                // 新的一轮开始了，上一次 abort 的压制解除。
                if (it) aborted = false
                changed = true
            }
        }
        data["model"]?.textOrNull()?.let { if (it != sessionModelLabel) { sessionModelLabel = it; changed = true } }
        // agentState 是**整块替换**，且只在版本前进时采纳：补丁可能乱序到达
        // （重连补发、并发客户端），拿旧版本覆盖会把已经答过的确认重新弹出来。
        val agentVersion = data["agentStateVersion"]?.longOrNull()
        val agentState = data["agentState"]
        if (
            agentState != null && agentState !is JsonNull &&
            (agentVersion == null || agentVersion > agentStateVersion)
        ) {
            val decoded = runCatching {
                hapiJson.decodeFromJsonElement(HapiAgentState.serializer(), agentState)
            }.getOrNull()
            if (decoded != null) {
                if (agentVersion != null) agentStateVersion = agentVersion
                if (replacePendingRequests(decoded.requests.orEmpty())) changed = true
            }
        }
        if (changed) syncApprovals()
    }

    /**
     * 换掉待审批表；返回是否真的变了。
     *
     * 比较内容而不是引用：`session-updated` 一次回合里会连着来好几帧都带同一个
     * `agentState`，每帧都重画一次会让确认卡上的选择反复重置。
     */
    private fun replacePendingRequests(next: Map<String, HapiPermissionRequest>): Boolean {
        if (next == pendingRequests) return false
        pendingRequests = next
        return true
    }

    /**
     * 待审批变化后重算一次：提醒缺答案的提问，再投影成快照上的那张卡。
     *
     * 提醒走 `Notify` 而不是 `SystemNote`：HAPI 每次重算都是**整份替换转录本**，
     * 塞进转录本的通知活不过下一条消息；snackbar 恰好出现在需要它的那一刻。
     */
    private fun syncApprovals() {
        HapiApproval.questionNote(pendingRequests)?.let { note ->
            if (notedQuestions.add(note.requestId)) {
                onEvent(RemoteAgentEvent.Notify("warning", note.text))
            }
        }
        emitSnapshot()
    }

    /**
     * 把本地消息表投影成一次全量快照。
     *
     * 用 `Snapshot` 而不是增量：[RemoteSessionStateHolder] 对快照是整份重建，
     * 对增量是逐帧折叠。HAPI 没有 token 流、每条消息整条到达，增量折叠在这里
     * 只能凭空造出「部分」的概念——而快照天然幂等，重连、补拉、切会话共用一条路径。
     */
    private fun emitSnapshot() {
        val ordered = messages.ordered()
        onEvent(
            RemoteAgentEvent.Snapshot(
                // 已落位的消息 + 还没落位的乐观行。后者必须在这里补上：
                // 界面收到快照是整份重建，否则刚发出去的气泡会被别人的一条消息抹掉。
                turns = HapiDecode.transcript(
                    ordered,
                    outbox.pending(System.currentTimeMillis()),
                ),
                // 没有半开的话轮：HAPI 不流式吐字，最后一条到达即完整。
                live = null,
                // abort 之后那条工具永远等不到结果，`aborted` 用来压掉这一项。
                running = sessionThinking ||
                    (sessionActive && !aborted && HapiDecode.hasUnfinishedTool(ordered)),
                // 待审批的确认卡。和消息一样走「整批重算」：请求表变了就重投影一次，
                // 不维护「已弹出/已消除」的状态机——那种状态机在重连补发时必然错位。
                prompt = HapiApproval.prompt(sessionFlavor, pendingRequests),
                contextUsage = HapiDecode.contextUsage(ordered),
                modelLabel = sessionModelLabel,
                held = emptyList(),
                heldRunActive = false,
                taskWidget = null,
            ),
        )
    }

    /**
     * 会话变更后重拉列表，做 400 毫秒合并。
     *
     * 一次回合里 `session-updated` 会连着来好几帧（active / thinking / 预览各一次），
     * 逐帧拉整张列表会把局域网打满。运行态已经从补丁里就地更新了，这次重拉只剩
     * 「别的地方改了标题/归档」的兜底作用。
     */
    private fun scheduleSessionsRefresh() {
        sessionsRefreshJob?.cancel()
        sessionsRefreshJob = scope.launch {
            delay(SESSIONS_REFRESH_DEBOUNCE_MS)
            refreshSessions()
        }
    }

    /**
     * 补拉当前页尾巴，做 300 毫秒合并。
     *
     * 触发点有三处：连上/重连、`connection-changed` 报 `resume: "gap"`、切换会话。
     * 合并的意义不止省流量——重连时 `onStreamOpen` 与 `connection-changed` 往往
     * 前后脚到，两次并发补拉会互相覆盖结果（后到的那份可能更旧）。
     */
    private fun scheduleMessagesRefresh() {
        if (activeSessionId == null) return
        messagesRefreshJob?.cancel()
        messagesRefreshJob = scope.launch {
            delay(MESSAGES_REFRESH_DEBOUNCE_MS)
            loadLatestMessages()
        }
    }

    /**
     * 拉一次 `latest` 首页并幂等并入。
     *
     * 只有 `latest` 一个方向：往回翻页的请求参数名未实测（`nextBeforeSeq`/`nextBeforeAt`
     * 是**响应**里的游标，不能倒推查询参数），所以 `supportsHistoryPaging` 仍是 false。
     * 猜错的代价是「翻页静默无反应」，比不做更糟。
     */
    private suspend fun loadLatestMessages() {
        val http = http ?: return
        val auth = auth ?: return
        val sessionId = activeSessionId ?: return
        val text = try {
            http.getText(
                listOf("api", "sessions", sessionId, "messages"),
                auth,
                mapOf("limit" to MESSAGES_PAGE_LIMIT.toString()),
            )
        } catch (e: HapiHttpException) {
            AndroidAgentLogger.warn("HAPI messages failed: HTTP ${e.code}")
            return
        } catch (t: Throwable) {
            AndroidAgentLogger.warn("HAPI messages failed: ${t.javaClass.simpleName}")
            return
        }
        val page = runCatching {
            hapiJson.decodeFromString(HapiMessagePage.serializer(), text)
        }.getOrNull() ?: return
        // 请求期间可能已经切走了：拿旧会话的消息填新会话的表会把两段对话混在一起。
        if (activeSessionId != sessionId) return
        messages.mergePage(page.messages)
        // 断线期间发出去的消息可能就靠这一页落位——补拉的整页也要参与对账。
        outbox.reconcileWith(page.messages)
        emitSnapshot()
    }

    /**
     * 补拉一次当前会话的**完整**会话对象。
     *
     * 只有这一个端点带 `agentState`：列表接口不返回它，`session-updated` 补丁又只在
     * 「变化时」发——切会话、断线重连这两条路上，待审批请求不会自己送上门。
     */
    private fun scheduleSessionStateRefresh() {
        if (activeSessionId == null) return
        stateRefreshJob?.cancel()
        stateRefreshJob = scope.launch {
            delay(MESSAGES_REFRESH_DEBOUNCE_MS)
            loadSessionState()
        }
    }

    private suspend fun loadSessionState() {
        val http = http ?: return
        val auth = auth ?: return
        val sessionId = activeSessionId ?: return
        val text = try {
            http.getText(listOf("api", "sessions", sessionId), auth)
        } catch (e: HapiHttpException) {
            // 会话可能已经被归档删掉：这不是「连接坏了」，如实记一笔就够。
            AndroidAgentLogger.warn("HAPI session state failed: HTTP ${e.code}")
            return
        } catch (t: Throwable) {
            AndroidAgentLogger.warn("HAPI session state failed: ${t.javaClass.simpleName}")
            return
        }
        val session = runCatching {
            hapiJson.decodeFromString(HapiSessionResponse.serializer(), text)
        }.getOrNull()?.session ?: return
        // 请求期间切走了：拿旧会话的待审批填新会话，会让人对着别的会话的确认点按钮。
        if (activeSessionId != sessionId) return
        adoptSession(session, authoritative = true)
        syncApprovals()
    }

    /**
     * 用一条会话对象对齐运行态。
     *
     * [authoritative] 为真表示「这就是全部事实」——`agentState` 缺失即没有待审批；
     * 为假（列表项）时缺 `agentState` 不代表没有，不能顺手清空。
     */
    private fun adoptSession(session: HapiSession, authoritative: Boolean) {
        sessionActive = session.active
        sessionThinking = session.thinking
        session.metadata?.flavor?.takeIf { it.isNotBlank() }?.let { sessionFlavor = it }
        session.model?.takeIf { it.isNotBlank() }?.let { sessionModelLabel = it }

        val state = session.agentState
        if (state == null && !authoritative) return
        // 版本闸门：列表/详情可能比补丁更旧，别把刚答完的确认又装回来。
        val version = session.agentStateVersion
        if (version != null && version < agentStateVersion) return
        if (version != null) agentStateVersion = version
        replacePendingRequests(state?.requests.orEmpty())
    }

    private suspend fun refreshSessions() {
        val http = http ?: return
        val auth = auth ?: return
        val text = try {
            http.getText(listOf("api", "sessions"), auth)
        } catch (e: HapiHttpException) {
            AndroidAgentLogger.warn("HAPI sessions failed: HTTP ${e.code}")
            return
        } catch (t: Throwable) {
            AndroidAgentLogger.warn("HAPI sessions failed: ${t.javaClass.simpleName}")
            return
        }
        val page = runCatching {
            hapiJson.decodeFromString(HapiSessionPage.serializer(), text)
        }.getOrNull() ?: return
        // 上游数组顺序不保证按时间：按最近活动排，比信返回顺序稳。
        val ordered = page.sessions.sortedByDescending { it.updatedAt ?: it.createdAt ?: 0L }

        // 列表里的会话对象是**完整**的，比补丁可靠：用它把运行态对齐一次。
        // 注意列表**不含** `agentState`，所以这里不能当「没有待审批」用。
        ordered.firstOrNull { it.id == activeSessionId }?.let { adoptSession(it, authoritative = false) }

        onEvent(
            RemoteAgentEvent.SessionsUpdated(
                current = activeSessionId,
                sessions = ordered.map { it.toInfo() },
            ),
        )

        // HAPI 没有「服务端当前会话」这个概念（pi/opencode 有，所以那边不用自动选）。
        // 一个都不选的话首屏永远是空的，而用户其实刚连上就想看最近的对话：
        // 默认落到最近活动的那个。用户之后显式点过别的会话，[activeSessionId] 就不再是 null，
        // 这里不会再改他的选择。
        if (activeSessionId == null) {
            ordered.firstOrNull()?.let { switchSession(it.id) }
        }
    }

    private fun HapiSession.toInfo(): RemoteSessionInfo = RemoteSessionInfo(
        // HAPI 的会话键就是 id；path 这个名字沿用 pi 的语义（「切到哪个会话」）。
        path = id,
        name = displayName(),
        firstMessage = "",
        modified = formatTime(updatedAt ?: createdAt),
        messageCount = 0,
        unsaved = false,
    )

    /**
     * 列表标题。
     *
     * 只显示工作目录名不行：同一台机器上往往所有会话都在同一个目录里，标题会一模一样。
     * 加上 flavor（pi / opencode / claude…）才能区分「同一个目录下的两个不同 agent」。
     */
    private fun HapiSession.displayName(): String {
        val flavor = metadata?.flavor.orEmpty()
        val base = metadata?.path.orEmpty().trimEnd('/').substringAfterLast('/')
        return when {
            flavor.isNotBlank() && base.isNotBlank() -> "$flavor · $base"
            flavor.isNotBlank() -> flavor
            base.isNotBlank() -> base
            else -> id.take(8)
        }
    }

    private fun formatTime(epochMs: Long?): String {
        if (epochMs == null || epochMs <= 0L) return ""
        return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
    }

    // ─── 发送 ───────────────────────────────────────────────────────────────

    /**
     * 发一条消息。
     *
     * 返回 true 只代表 hub **收下了**这条消息（HTTP 2xx），不代表 agent 已经开始跑：
     * 这个接口只回 `{"ok":true}`，没有任何回执 id。消息在服务端入表后会作为一条普通
     * 消息被推回来（带着我们给的 `localId`），在那之前它只是 [HapiOutbox] 里的乐观行。
     *
     * 会话休眠（`409 session_inactive`）**自动恢复一次**：那是「agent 进程不在了」，
     * 不是内容错误，用户刚打完字却要自己去别处点一下恢复说不过去。恢复可能换会话 id，
     * 所以必须搬导航（见 [migrateActiveSession]）。
     */
    override suspend fun sendMessage(text: String, attachmentIds: List<String>): Boolean {
        val http = http ?: return false
        val auth = auth ?: return false
        val sessionId = activeSessionId
        if (sessionId == null) {
            onEvent(RemoteAgentEvent.SystemNote("还没有选中的远程会话"))
            return false
        }

        // 附件 id 就是上传返回的 path。表里缺一条就不发：hub 只认本会话上传目录里的
        // 路径，发一个它读不到的过去，用户看到的是消息发出去了、图却没到。
        val files = attachmentIds.mapNotNull { uploads[it] }
        if (files.size != attachmentIds.size) {
            onEvent(RemoteAgentEvent.SystemNote("附件已失效，请重新选择后再发"))
            return false
        }
        if (text.isBlank() && files.isEmpty()) return false

        // localId 只生成一次：休眠恢复之后要用**同一个**重发。万一第一次其实已经入表，
        // 同一个 localId 让服务端认出是同一条，不会写出两条一模一样的消息。
        val localId = "eta-${System.currentTimeMillis()}-${localIdSeq++}"
        outbox.record(localId, text, System.currentTimeMillis(), files.map { it.toRemoteAttachment() })
        aborted = false
        // 立刻把乐观行并进快照：不这么做，下一条别人的消息到达时整份重建会把它抹掉。
        emitSnapshot()

        return try {
            postMessage(http, auth, sessionId, text, localId, files)
            true
        } catch (e: HapiHttpException) {
            if (e.isSessionInactive() && resumeAndResend(http, auth, sessionId, text, localId, files)) {
                true
            } else {
                if (e.isSessionInactive()) {
                    // 自动恢复没成：这条会进转录本，比界面那句通用的「发送失败」说得清。
                    onEvent(RemoteAgentEvent.SystemNote("远程会话已休眠，自动恢复失败；请确认电脑上的 hub 仍在运行"))
                } else {
                    AndroidAgentLogger.warn("HAPI send failed: HTTP ${e.code} ${e.body.take(120)}")
                }
                discard(localId)
                false
            }
        } catch (t: Throwable) {
            AndroidAgentLogger.warn("HAPI send failed: ${t.javaClass.simpleName}")
            discard(localId)
            false
        }
    }

    private suspend fun postMessage(
        http: HapiHttp,
        auth: HapiAuth,
        sessionId: String,
        text: String,
        localId: String,
        attachments: List<HapiUploadedFile> = emptyList(),
    ) {
        http.postJson(
            listOf("api", "sessions", sessionId, "messages"),
            auth,
            HapiAttachments.messageBody(text, localId, attachments),
        )
    }

    /** 发送失败：把乐观行撤掉，界面那句话已经由 state holder 说了。 */
    private fun discard(localId: String) {
        outbox.reconcile(localId)
        emitSnapshot()
    }

    // ─── 附件 ───────────────────────────────────────────────────────────────

    /**
     * 上传一个附件，返回它的**落盘路径**——这串路径同时就是之后发消息时用的 id。
     *
     * 三点和别的协议不同，都是实测出来的：
     *
     * 1. **体是 base64 一个字段**，不是 multipart；`filename`/`mimeType` 都必填且非空
     *    （空 mime 直接 `400 Invalid body`）。
     * 2. **返回里只有 path**，没有 id、没有 size，落盘名还被服务端改写成
     *    `<ts>-<uuid>-<原名>`。所以原始文件名必须由我们自己留着（[uploads]），
     *    否则界面只能显示一串乱码名。
     * 3. **上限 50 MiB**，而且这同一份预算在发消息时被整条 prompt 的所有附件共享。
     *    在本地先拦一次，比让服务端回一句 `File too large (max 50MB)` 更好定位。
     *
     * 失败一律抛：调用方（`RemoteCoordinator.attachImage`）用 `runCatching` 包着，
     * 拿到 null 会走「附件读取失败」那条提示。
     */
    override suspend fun uploadAttachment(name: String, mime: String, bytes: ByteArray): String {
        val http = http ?: error("尚未连接 hub")
        val auth = auth ?: error("尚未连接 hub")
        val sessionId = activeSessionId ?: error("还没有选中的远程会话")
        if (bytes.size > HapiAttachments.MAX_BYTES) {
            onEvent(RemoteAgentEvent.Notify("error", "附件超过 50 MB，hub 不接受"))
            error("attachment too large: ${bytes.size}")
        }
        val raw = http.postJson(
            listOf("api", "sessions", sessionId, "upload"),
            auth,
            HapiAttachments.uploadBody(name, mime, bytes),
        )
        val path = HapiAttachments.uploadedPath(raw)
            ?: error("upload rejected: ${HapiAttachments.errorMessage(raw)}")
        uploads[path] = HapiUploadedFile(
            filename = HapiAttachments.fileName(name),
            mimeType = HapiAttachments.mimeType(mime),
            size = bytes.size.toLong(),
            path = path,
        )
        return path
    }

    /**
     * 不实现下载。
     *
     * 上传落点在 `/tmp/hapi-blobs/…`，落在会话工作目录**之外**——而唯一能读文件的
     * `GET /api/sessions/:id/file?path=` 会拒掉工作目录外的路径（实测
     * `Access denied: … is outside the working directory`）。所以没有一条合法通路
     * 能把这些字节取回来；装作能读只会在界面上留一堆破图。
     *
     * 之所以要显式覆盖：默认实现抛的是「这协议不支持附件」，而这里附件是支持的，
     * 差的只是「回读」这一半，说清楚才不会让人以为附件根本没接。
     */
    override suspend fun fetchAttachment(id: String): ByteArray =
        throw UnsupportedOperationException("HAPI 的上传目录在会话工作目录之外，没有回读通路")

    /** 附件在界面侧的形态：`kind=image` 才会被画成图，其余是文件条。 */
    private fun HapiUploadedFile.toRemoteAttachment(): RemoteAttachment = RemoteAttachment(
        id = path,
        name = filename,
        kind = if (mimeType.startsWith("image/")) "image" else "file",
        mimeType = mimeType,
        size = size,
        url = path,
    )

    /**
     * 回答一条待审批。
     *
     * `id` 是 `agentState.requests` 的**键**（requestId），界面从 [HapiApproval.prompt] 拿到
     * 的就是它——不是工具卡上的 `toolCallId`，用后者 hub 一定回 404。
     *
     * 成功后**不本地清卡**：hub 会用 `session-updated` 把这条从 `requests` 里删掉，那条补丁
     * 顺带重画界面。抢着本地清会让「其实没答上」也看起来像成功了。
     */
    override suspend fun answerPrompt(id: String, value: String?) {
        val http = http ?: return
        val auth = auth ?: return
        val sessionId = activeSessionId ?: return
        val request = pendingRequests[id]
        if (request == null) {
            // 已经答过，或别的客户端（电脑 / 另一个手机）处理掉了。
            forgetRequest(id)
            onEvent(RemoteAgentEvent.Notify("warning", "这条确认已经处理过了"))
            return
        }
        val reply = HapiApproval.reply(sessionFlavor, request.tool, request.arguments, value)
        if (reply == null) {
            // 只可能是状态过期（卡片还停在旧会话上）或界面回了我们没给过的值。
            onEvent(RemoteAgentEvent.Notify("warning", "该确认只接受按钮选择"))
            return
        }
        val path = if (reply.approve) "approve" else "deny"
        try {
            http.postJson(
                listOf("api", "sessions", sessionId, "permissions", id, path),
                auth,
                reply.body.toString(),
            )
        } catch (e: HapiHttpException) {
            when {
                e.code == HTTP_NOT_FOUND -> {
                    forgetRequest(id)
                    onEvent(RemoteAgentEvent.Notify("warning", "该确认已失效（可能已在别处处理）"))
                }
                // 会话休眠：审批请求绑在那个 agent 进程上，进程没了就答不成了。
                e.isSessionInactive() ->
                    onEvent(RemoteAgentEvent.Notify("warning", "远程会话已休眠，无法提交确认"))
                else -> onEvent(RemoteAgentEvent.Notify("error", "确认提交失败：HTTP ${e.code}"))
            }
        } catch (t: Throwable) {
            AndroidAgentLogger.warn("HAPI approval failed: ${t.javaClass.simpleName}")
            onEvent(RemoteAgentEvent.Notify("error", "确认提交失败，请检查连接"))
        }
    }

    /** 从本地待审批表里摘掉一条（服务端已经没有了），并重画界面。 */
    private fun forgetRequest(id: String) {
        if (pendingRequests[id] == null) return
        pendingRequests = pendingRequests - id
        emitSnapshot()
    }

    /** 会话休眠 → resume 一次 → 用同一个 localId 重发一次。任一步失败即返回 false。 */
    private suspend fun resumeAndResend(
        http: HapiHttp,
        auth: HapiAuth,
        sessionId: String,
        text: String,
        localId: String,
        attachments: List<HapiUploadedFile> = emptyList(),
    ): Boolean {
        val resumedId = resumeSession(http, auth, sessionId) ?: return false
        return try {
            postMessage(http, auth, resumedId, text, localId, attachments)
            true
        } catch (e: HapiHttpException) {
            AndroidAgentLogger.warn("HAPI resend failed: HTTP ${e.code} ${e.body.take(120)}")
            false
        } catch (t: Throwable) {
            AndroidAgentLogger.warn("HAPI resend failed: ${t.javaClass.simpleName}")
            false
        }
    }

    /**
     * `POST /api/sessions/:id/resume`，返回之后该用哪个会话 id。
     *
     * 响应里的 `sessionId` **可能不是请求的那个**：resume 拉起的是一个新 agent 进程，
     * hub 会为它记一条新会话。拿旧 id 继续发只会再吃一次 409，所以这里必须把返回值
     * 带出来。字段缺失时退回原 id（有些版本只回 `{"ok":true}`），重发失败也无所谓——
     * 反正只重试一次就如实失败。
     */
    private suspend fun resumeSession(http: HapiHttp, auth: HapiAuth, sessionId: String): String? {
        val text = try {
            http.postJson(listOf("api", "sessions", sessionId, "resume"), auth, "{}")
        } catch (e: HapiHttpException) {
            AndroidAgentLogger.warn("HAPI resume failed: HTTP ${e.code} ${e.body.take(120)}")
            return null
        } catch (t: Throwable) {
            AndroidAgentLogger.warn("HAPI resume failed: ${t.javaClass.simpleName}")
            return null
        }
        val response = runCatching {
            hapiJson.decodeFromString(HapiResumeResponse.serializer(), text)
        }.getOrNull()
        val resumedId = response?.sessionId?.takeIf { it.isNotBlank() } ?: sessionId
        if (resumedId != sessionId) migrateActiveSession(sessionId, resumedId)
        return resumedId
    }

    /**
     * 会话 id 变了，把适配器与界面一起搬过去。
     *
     * 三个动作缺一不可：
     * 1. 换 [activeSessionId]，之后所有读写都指向新记录；
     * 2. 清消息表并 `Reset`——新记录是另一段数据，混着旧转录本会让人以为对话还在；
     * 3. `refreshSessions()` 把 `current` 报成新 id，界面据此迁移导航
     *    （`RemoteCoordinator` 看到「不是自己请求的 current 变化」就跟随）。
     *
     * 期间用户已经自己切走的话直接放弃：他选了别处，就别把他拽回来。
     */
    private suspend fun migrateActiveSession(from: String, to: String) {
        if (activeSessionId != from) return
        // 换了 sessionId 就是另一条会话记录：待审批绑在旧的 agent 进程上，一并作废。
        resetSessionScopedState()
        activeSessionId = to
        messages.clear()
        onEvent(RemoteAgentEvent.Reset)
        loadSessionState()
        loadLatestMessages()
        refreshSessions()
    }

    override suspend fun interrupt() {
        val http = http ?: return
        val auth = auth ?: return
        val sessionId = activeSessionId ?: return
        val result = runCatching {
            http.postJson(listOf("api", "sessions", sessionId, "abort"), auth, "{}")
        }
        if (result.isFailure) {
            AndroidAgentLogger.warn("HAPI abort failed: ${result.exceptionOrNull()?.javaClass?.simpleName}")
            return
        }
        // 立刻收掉转圈：abort 掉的那个工具永远不会再回结果，只靠消息判断会把圈一直转下去。
        aborted = true
        sessionThinking = false
        emitSnapshot()
    }

    // ─── 会话管理 ───────────────────────────────────────────────────────────

    /**
     * 切换会话。
     *
     * 换会话**必须先把消息表整体清掉**：两条会话的 `seq` 各自从 1 开始、消息 id 也不同，
     * 混在一张表里没法分开，而留着上一个会话的内容会让人以为已经切过去了——
     * 那是比空白更坏的状态。
     */
    override suspend fun switchSession(path: String) {
        if (activeSessionId == path) {
            // 同一个会话重复点：只有本地还空着时才值得再拉一次。
            if (messages.size == 0) loadLatestMessages()
            return
        }
        // 进入任何一次重算之前先清干净：待审批表、版本闸门、提醒去重都属于旧会话，
        // 留着会让新会话的界面挂着一张别人会话的确认卡。
        resetSessionScopedState()
        activeSessionId = path
        messages.clear()
        // 没落位的乐观行属于上一个会话：留着会在新会话里凭空多出几个气泡。
        outbox.clear()
        onEvent(RemoteAgentEvent.Reset)
        // 先对齐运行态再拉消息：快照里 running 与卡片都依赖 flavor / agentState，
        // 反过来（先消息后状态）会让首屏的卡片晚一拍出现。
        loadSessionState()
        loadLatestMessages()
        // 选中的会话可能已经被 hub 归档（active=false），此时发消息会 409；
        // 409 由 sendMessage 自动 resume，这里不必预先判断。
        refreshSessions()
    }

    /** 会话级缓存：切走就是另一段对话了，任何一项残留都会串味。 */
    private fun resetSessionScopedState() {
        sessionActive = false
        sessionThinking = false
        sessionModelLabel = null
        sessionFlavor = null
        pendingRequests = emptyMap()
        agentStateVersion = 0L
        notedQuestions.clear()
        // 附件是按会话目录存的（上传落点由服务端按 session 分），切会话就不该再认。
        uploads.clear()
        aborted = false
    }

    override suspend fun listSessions() {
        refreshSessions()
    }

    // ─── 新建会话（S5-B）─────────────────────────────────────────────────────
    //
    // 三跳：机器 → 目录 → spawn。判定与拼装全在 `HapiSpawn` 里，这里只发请求。
    // 三个方法都**不吞异常**：读不到机器清单和「没有机器」是两件事，界面要能分开说。

    private fun requireHttp(): Pair<HapiHttp, HapiAuth> {
        val http = http ?: throw IllegalStateException("尚未连接 hub")
        val auth = auth ?: throw IllegalStateException("尚未连接 hub")
        return http to auth
    }

    /**
     * 把非 2xx 的响应体提成可读消息再抛。
     *
     * `HapiHttpException.message` 只有 `HTTP 400`，而 hub 在 body 里给的是一句话
     * （`{"error":"AGY only supports remote mode"}`）——那才是用户要看的。只包这三跳，
     * 其余路径的异常处置早已定型，不去动。
     */
    private suspend fun <T> readable(block: suspend () -> T): T = try {
        block()
    } catch (e: HapiHttpException) {
        throw IllegalStateException(HapiSpawn.failureMessage(e.body) ?: e.message.orEmpty(), e)
    }

    override suspend fun newSessionHosts(): List<RemoteHost> = readable {
        val (http, auth) = requireHttp()
        HapiSpawn.hosts(http.getText(listOf("api", "machines"), auth))
    }

    override suspend fun listHostDirectory(hostId: String, path: String): List<RemoteDirectoryEntry> = readable {
        val (http, auth) = requireHttp()
        val raw = http.postJson(
            listOf("api", "machines", hostId, "list-directory"),
            auth,
            HapiSpawn.listDirectoryBody(path),
        )
        HapiSpawn.entries(raw, path)
    }

    /**
     * 建一个空会话，返回新会话 id。
     *
     * **不切过去**：切换由协调器走 [switchSession]，那里还要把「本端请求过切换」记上，
     * 否则 `current` 一变就会被当成「服务端自己迁移了」再落位一次。
     */
    override suspend fun spawnSession(hostId: String, directory: String, agent: String): String = readable {
        val (http, auth) = requireHttp()
        val raw = http.postJson(
            listOf("api", "machines", hostId, "spawn"),
            auth,
            HapiSpawn.spawnBody(directory, agent),
        )
        HapiSpawn.spawnedSessionId(raw)
    }

    override fun close() {
        connectJob.cancel()
        sessionsRefreshJob?.cancel()
        messagesRefreshJob?.cancel()
        stateRefreshJob?.cancel()
        stream?.stop()
        stream = null
        _status.value = RemoteConnectionStatus.Disconnected
    }

    private companion object {
        const val HTTP_NOT_FOUND = 404
        const val MAX_HANDSHAKE_ATTEMPTS = 4
        const val HANDSHAKE_BACKOFF_MS = 1_500L
        const val SESSIONS_REFRESH_DEBOUNCE_MS = 400L
        const val MESSAGES_REFRESH_DEBOUNCE_MS = 300L

        /**
         * `latest` 首页的条数。
         *
         * 一条工具调用在 HAPI 里要占 2–3 条消息（tool-call / result / token_count），
         * 所以 60 条大约是一屏半到两屏的真实对话——够回溯，又不至于让一次补拉
         * 在局域网上拖出几百 KB。
         */
        const val MESSAGES_PAGE_LIMIT = 60
    }
}

/** 取一个非空字符串字段；缺失、`null`、空串一律当没有，免得把 `""` 当成有效值。 */
private fun JsonObject.text(key: String): String? =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun kotlinx.serialization.json.JsonElement.textOrNull(): String? =
    (this as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun kotlinx.serialization.json.JsonElement.boolOrNull(): Boolean? =
    (this as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull

private fun kotlinx.serialization.json.JsonElement.longOrNull(): Long? =
    (this as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull

/** `messages-consumed` 顶层的 `localIds`；不是数组或元素不是字符串时返回空。 */
private fun localIdsOf(envelope: HapiEnvelope): List<String> =
    (envelope.body["localIds"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
        ?: emptyList()

/** 握手阶段我们自己判定的失败（HTTP 状态、版本不符），不需要再走异常分类。 */
private class HapiHandshakeException(
    val kind: RemoteFailure.Kind,
    val detail: String?,
) : Exception(detail ?: kind.name)
