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
import kotlinx.serialization.json.buildJsonObject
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
        // 历史分页：HAPI 用游标 + epoch，语义与 pi 的 before 不同，留到 S2。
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

    /** 当前选中的 HAPI 会话 id。S2 之后用它决定读哪条会话流。 */
    @Volatile private var activeSessionId: String? = null

    private var sessionsRefreshJob: Job? = null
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
     * S1 只处理与会话元数据有关的那几种；消息内容（`message-received`）在 S2 接。
     * 未知类型一律静默丢弃：hub 加事件类型是常态，为它报错或白屏都不对。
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

            "session-added", "session-updated", "session-ended" -> scheduleSessionsRefresh()

            else -> AndroidAgentLogger.debug { "HAPI frame ignored: type=${envelope.type}" }
        }
    }

    /**
     * 会话变更后重拉列表，做 400 毫秒合并。
     *
     * 一次回合里 `session-updated` 会连着来好几帧（active / thinking / 预览各一次），
     * 逐帧拉整张列表会把局域网打满。S2 接上消息流之后，这里应改成「把补丁并进本地
     * 会话表」，届时这次重拉只剩兜底作用。
     */
    private fun scheduleSessionsRefresh() {
        sessionsRefreshJob?.cancel()
        sessionsRefreshJob = scope.launch {
            delay(SESSIONS_REFRESH_DEBOUNCE_MS)
            refreshSessions()
        }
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
        val sessions = page.sessions
            .sortedByDescending { it.updatedAt ?: it.createdAt ?: 0L }
            .map { it.toInfo() }
        onEvent(RemoteAgentEvent.SessionsUpdated(current = activeSessionId, sessions = sessions))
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
     * 返回 true 只代表 hub **收下了** 这条消息（HTTP 2xx），不代表 agent 已经开始跑。
     * 真正的落位靠服务端回的 `messages-consumed` 携带 `localId` 对账 —— 在这之前
     * 消息处于「已送达、结果未定」状态，界面不该把它当成已完成。
     */
    override suspend fun sendMessage(text: String, attachmentIds: List<String>): Boolean {
        val http = http ?: return false
        val auth = auth ?: return false
        val sessionId = activeSessionId ?: return false
        // 附件走 base64 单发（S5），现在明确拒绝而不是静默丢掉内容。
        if (attachmentIds.isNotEmpty()) return false

        val localId = "eta-${System.currentTimeMillis()}-${localIdSeq++}"
        val body = buildJsonObject {
            put("text", text)
            put("localId", localId)
        }.toString()
        return try {
            http.postJson(listOf("api", "sessions", sessionId, "messages"), auth, body)
            true
        } catch (e: HapiHttpException) {
            // 409 = 会话已休眠（agent 进程不在了）。恢复要 POST /resume，且可能返回
            // **不同的 sessionId**，必须迁移导航——留给 S3，这里只如实失败。
            AndroidAgentLogger.warn("HAPI send failed: HTTP ${e.code} ${e.body.take(120)}")
            false
        } catch (t: Throwable) {
            AndroidAgentLogger.warn("HAPI send failed: ${t.javaClass.simpleName}")
            false
        }
    }

    override suspend fun interrupt() {
        val http = http ?: return
        val auth = auth ?: return
        val sessionId = activeSessionId ?: return
        runCatching { http.postJson(listOf("api", "sessions", sessionId, "abort"), auth, "{}") }
            .onFailure { AndroidAgentLogger.warn("HAPI abort failed: ${it.javaClass.simpleName}") }
    }

    // ─── 会话管理 ───────────────────────────────────────────────────────────

    /**
     * 切换会话。
     *
     * S1 只负责记住选择并清空转录本：**消息读取在 S2**。这里宁可清空，也不要留着
     * 上一个会话的内容让人以为已经切过去了。
     */
    override suspend fun switchSession(path: String) {
        if (activeSessionId == path) return
        activeSessionId = path
        onEvent(RemoteAgentEvent.Reset)
        // 选中的会话可能已经被 hub 归档（active=false），此时发消息会 409；
        // 该不该自动 resume 涉及「可能换 id」的导航问题，S3 再定。
        refreshSessions()
    }

    override suspend fun listSessions() {
        refreshSessions()
    }

    override fun close() {
        connectJob.cancel()
        sessionsRefreshJob?.cancel()
        stream?.stop()
        stream = null
        _status.value = RemoteConnectionStatus.Disconnected
    }

    private companion object {
        const val HTTP_NOT_FOUND = 404
        const val MAX_HANDSHAKE_ATTEMPTS = 4
        const val HANDSHAKE_BACKOFF_MS = 1_500L
        const val SESSIONS_REFRESH_DEBOUNCE_MS = 400L
    }
}

/** 握手阶段我们自己判定的失败（HTTP 状态、版本不符），不需要再走异常分类。 */
private class HapiHandshakeException(
    val kind: RemoteFailure.Kind,
    val detail: String?,
) : Exception(detail ?: kind.name)
