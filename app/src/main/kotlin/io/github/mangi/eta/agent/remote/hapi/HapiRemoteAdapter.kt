package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemoteAgentEvent
import io.github.mangi.eta.agent.remote.RemoteAgentProtocolAdapter
import io.github.mangi.eta.agent.remote.RemoteCapabilities
import io.github.mangi.eta.agent.remote.RemoteConnectionStatus
import io.github.mangi.eta.agent.remote.RemoteConnectionSupervisor
import io.github.mangi.eta.agent.remote.RemoteFailure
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
        // 审批（S4）还没接：HAPI 的待审批项在 session.agentState.requests 里，
        // 不在消息流里，不能靠现有提问通道顶替。
        supportsPrompt = false,
        supportsSessions = true,
        // 模型切换要按 session 的 flavor 走不同的 model 列表，暂不支持。
        supportsModelSwitch = false,
        // 附件（S5）走 base64 单发，未接。
        supportsAttachments = false,
        supportsInterrupt = true,
        // 历史分页：`latest` 首页已接（S2），但往回翻页的**请求参数名**未实测——
        // `nextBeforeSeq`/`nextBeforeAt` 是响应里的游标，不能倒推查询参数。
        // 猜错的代价是「翻页静默无反应」，比不做更糟，等有样本再开。
        supportsHistoryPaging = false,
        // 新建会话要挑机器 + 目录 + agent（S5），手机上暂不支持。
        supportsNewSession = false,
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

    private var sessionsRefreshJob: Job? = null
    private var messagesRefreshJob: Job? = null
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
        if (changed) emitSnapshot()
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
                // 审批在 S4（`session.agentState.requests`），这里先不给。
                prompt = null,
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
        val current = ordered.firstOrNull { it.id == activeSessionId }
        if (current != null) {
            sessionActive = current.active
            sessionThinking = current.thinking
            current.model?.takeIf { it.isNotBlank() }?.let { sessionModelLabel = it }
        }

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
        // 附件走 base64 单发（S5），现在明确拒绝而不是静默丢掉内容。
        if (attachmentIds.isNotEmpty()) return false
        val http = http ?: return false
        val auth = auth ?: return false
        val sessionId = activeSessionId
        if (sessionId == null) {
            onEvent(RemoteAgentEvent.SystemNote("还没有选中的远程会话"))
            return false
        }

        // localId 只生成一次：休眠恢复之后要用**同一个**重发。万一第一次其实已经入表，
        // 同一个 localId 让服务端认出是同一条，不会写出两条一模一样的消息。
        val localId = "eta-${System.currentTimeMillis()}-${localIdSeq++}"
        outbox.record(localId, text, System.currentTimeMillis())
        aborted = false
        // 立刻把乐观行并进快照：不这么做，下一条别人的消息到达时整份重建会把它抹掉。
        emitSnapshot()

        return try {
            postMessage(http, auth, sessionId, text, localId)
            true
        } catch (e: HapiHttpException) {
            if (e.isSessionInactive() && resumeAndResend(http, auth, sessionId, text, localId)) {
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
    ) {
        val body = buildJsonObject {
            put("text", text)
            put("localId", localId)
        }.toString()
        http.postJson(listOf("api", "sessions", sessionId, "messages"), auth, body)
    }

    /** 发送失败：把乐观行撤掉，界面那句话已经由 state holder 说了。 */
    private fun discard(localId: String) {
        outbox.reconcile(localId)
        emitSnapshot()
    }

    /** 会话休眠 → resume 一次 → 用同一个 localId 重发一次。任一步失败即返回 false。 */
    private suspend fun resumeAndResend(
        http: HapiHttp,
        auth: HapiAuth,
        sessionId: String,
        text: String,
        localId: String,
    ): Boolean {
        val resumedId = resumeSession(http, auth, sessionId) ?: return false
        return try {
            postMessage(http, auth, resumedId, text, localId)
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
        activeSessionId = to
        messages.clear()
        sessionThinking = false
        onEvent(RemoteAgentEvent.Reset)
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
        activeSessionId = path
        messages.clear()
        // 没落位的乐观行属于上一个会话：留着会在新会话里凭空多出几个气泡。
        outbox.clear()
        aborted = false
        sessionActive = false
        sessionThinking = false
        sessionModelLabel = null
        onEvent(RemoteAgentEvent.Reset)
        loadLatestMessages()
        // 选中的会话可能已经被 hub 归档（active=false），此时发消息会 409；
        // 409 由 sendMessage 自动 resume，这里不必预先判断。
        refreshSessions()
    }

    override suspend fun listSessions() {
        refreshSessions()
    }

    override fun close() {
        connectJob.cancel()
        sessionsRefreshJob?.cancel()
        messagesRefreshJob?.cancel()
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
