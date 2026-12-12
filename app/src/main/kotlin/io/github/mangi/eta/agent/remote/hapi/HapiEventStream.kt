package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemoteConnectionSupervisor
import io.github.mangi.eta.agent.remote.RemoteFailure
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

/**
 * 一条 HAPI 事件流的生命周期监管器。
 *
 * 和 [RemoteConnectionSupervisor]（WebSocket）是同一层的兄弟，但**不能复用它**：
 * 两者恢复语义不同。WebSocket 那边断线就是断线；SSE 这边最危险的状态是
 * 「连接看着还在，其实早死了」——中间设备悄悄丢包、Bun 的 idleTimeout 到点、
 * 手机换网，OkHttp 都不会收到任何错误，读操作只是永远不再返回。
 *
 * 所以这里有三条与 WebSocket 不同的规则：
 *
 * 1. **空闲判死**：超过 [STALE_MS] 没有任何帧就主动断开重连。HAPI 每 30 秒发一次
 *    `heartbeat`（实测 30.00 秒，零误差），90 秒等于连丢三拍——那时再等没有意义。
 * 2. **`Last-Event-ID` 断点续传**：重连时把最后见过的事件 id 带回去，服务端从断点
 *    补帧。id 必须**粘性**保留：HAPI 的 `heartbeat` 帧不带 id，若按「空就清空」写，
 *    每次心跳都会把断点位置抹掉，重连退化成「从头再来」。
 * 3. **`id:` 在 `data:` 之后**。HAPI 的帧顺序是 `data:` … `id:`，自写解析器读到
 *    `data` 就 dispatch 会把 id 丢掉（这是最容易踩的一个坑）。交给 OkHttp 的 SSE
 *    解析器处理：它按「空行分帧」后再 dispatch，顺序无关。
 */
internal class HapiEventStream(
    private val scope: CoroutineScope,
    private val auth: HapiAuth,
    client: OkHttpClient,
    private val url: HttpUrl,
    private val listener: Listener,
) {
    /** 事件流的三类回调；状态聚合（连通/重连/失败）留给上层适配器决定。 */
    internal interface Listener {
        fun onStreamOpen()
        fun onStreamData(id: String?, data: String)

        /** 可恢复的失败，已经排进重连队列。 */
        fun onStreamRetrying(attempt: Int, kind: RemoteFailure.Kind?, detail: String?)

        /** 重试也救不回来，或者已经用尽尝试次数。 */
        fun onStreamFailed(kind: RemoteFailure.Kind, detail: String?)
    }

    private val factory = EventSources.createFactory(client)

    @Volatile private var source: EventSource? = null
    @Volatile private var stopped = true
    @Volatile private var attempt = 0
    @Volatile private var lastFrameAt = 0L

    /** 断点位置；只增不清（见类注释第 2 条）。 */
    @Volatile private var lastEventId: String? = null

    /** 本次连接所用的令牌，401 时用来判断「是不是我手里这个过期了」。 */
    @Volatile private var tokenInUse: String? = null

    /** 同一次连接内只允许为 401 换一次令牌，否则令牌真错时会打成死循环。 */
    @Volatile private var authRetriedForThisConnect = false

    @Volatile private var lastKind: RemoteFailure.Kind? = null
    @Volatile private var lastDetail: String? = null

    private var reconnectJob: Job? = null
    private var watchdogJob: Job? = null

    /** 开始连接。已启动时忽略，避免上层重复调用叠出两条流。 */
    fun start() {
        if (!stopped) return
        stopped = false
        attempt = 0
        connect()
    }

    /** 主动关闭：之后不再重连。 */
    fun stop() {
        stopped = true
        reconnectJob?.cancel()
        reconnectJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        cancelSource()
    }

    private fun connect() {
        if (stopped) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch { open() }
    }

    /**
     * 换令牌可能需要网络，所以这里要挂起；构造 EventSource 本身不阻塞。
     */
    private suspend fun open() {
        if (stopped) return
        val token = try {
            auth.token()
        } catch (e: HapiAuthException) {
            reportFailure(e.kind, e.detail, RemoteFailure.isTerminal(e.kind))
            return
        } catch (t: Throwable) {
            val failure = RemoteConnectionSupervisor.classify(t, url.toString())
            reportFailure(failure.kind, failure.detail, failure.terminal)
            return
        }
        if (stopped) return

        tokenInUse = token
        authRetriedForThisConnect = false
        lastFrameAt = System.currentTimeMillis()

        val request = Request.Builder()
            .url(url)
            .header("authorization", "Bearer $token")
            .header("accept", "text/event-stream")
            // 显式声明不压缩：SSE 逐帧刷出，gzip 缓冲会让帧延迟到缓冲区满才到，
            // 而 OkHttp 一旦看到没有 Accept-Encoding 就会自己加 gzip 并透明解压。
            .header("accept-encoding", "identity")
            .apply { lastEventId?.let { header("Last-Event-ID", it) } }
            .build()

        source = factory.newEventSource(request, eventListener)
    }

    private fun cancelSource() {
        val current = source
        source = null
        runCatching { current?.cancel() }
    }

    /**
     * 空闲判死。
     *
     * 只在连接存活期间跑；一旦触发就把当前连接掐掉并重连——「看起来连着但不来数据」
     * 比明确断开更糟，因为界面上会一直显示已连接，用户以为在等一个很快就来的回复。
     */
    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive && !stopped) {
                delay(STALE_CHECK_MS)
                val idle = System.currentTimeMillis() - lastFrameAt
                if (idle > STALE_MS) {
                    AndroidAgentLogger.warn("HAPI SSE idle ${idle}ms, reconnecting")
                    cancelSource()
                    scheduleReconnect(
                        kind = RemoteFailure.Kind.ReadTimeout,
                        detail = "${idle / 1000}s 无数据帧",
                        countAttempt = true,
                    )
                    return@launch
                }
            }
        }
    }

    private fun scheduleReconnect(
        kind: RemoteFailure.Kind?,
        detail: String?,
        countAttempt: Boolean = true,
        immediate: Boolean = false,
    ) {
        if (stopped) return
        if (kind != null) lastKind = kind
        if (detail != null) lastDetail = detail

        if (countAttempt) {
            attempt += 1
            if (attempt > MAX_ATTEMPTS) {
                reportFailure(
                    kind = lastKind ?: RemoteFailure.Kind.Unknown,
                    detail = lastDetail,
                    terminal = true,
                )
                return
            }
            post { listener.onStreamRetrying(attempt, lastKind, lastDetail) }
        }

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            if (!immediate) delay(backoffMs(attempt))
            open()
        }
    }

    private fun reportFailure(kind: RemoteFailure.Kind, detail: String?, terminal: Boolean) {
        if (stopped) return
        if (terminal) {
            stopped = true
            reconnectJob?.cancel()
            watchdogJob?.cancel()
            cancelSource()
            post { listener.onStreamFailed(kind, detail) }
        } else {
            scheduleReconnect(kind, detail)
        }
    }

    private fun post(block: () -> Unit) {
        scope.launch(Dispatchers.Main.immediate) { block() }
    }

    private val eventListener = object : EventSourceListener() {
        override fun onOpen(eventSource: EventSource, response: Response) {
            attempt = 0
            lastKind = null
            lastDetail = null
            lastFrameAt = System.currentTimeMillis()
            startWatchdog()
            post { listener.onStreamOpen() }
        }

        override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
            lastFrameAt = System.currentTimeMillis()
            // id 粘性：没有 id 的帧（如 heartbeat）不得清空断点。
            if (!id.isNullOrBlank()) lastEventId = id
            post { listener.onStreamData(id, data) }
        }

        override fun onClosed(eventSource: EventSource) {
            source = null
            watchdogJob?.cancel()
            if (stopped) return
            // 服务端正常关流也要重连：Bun 的 idleTimeout 就是这样断开空闲连接的。
            scheduleReconnect(kind = null, detail = null)
        }

        override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
            source = null
            watchdogJob?.cancel()
            if (stopped) return

            val code = response?.code
            if (code == HTTP_UNAUTHORIZED || code == HTTP_FORBIDDEN) {
                // 令牌被否掉不是网络问题：作废缓存、立刻换一次重连，不进退避队列
                // （退避只会让用户多等 1 秒、2 秒…，而问题一秒都没被解决）。
                tokenInUse?.let { auth.invalidate(it) }
                if (!authRetriedForThisConnect) {
                    authRetriedForThisConnect = true
                    scheduleReconnect(
                        kind = RemoteFailure.Kind.Unauthorized,
                        detail = code.toString(),
                        countAttempt = false,
                        immediate = true,
                    )
                    return
                }
                reportFailure(RemoteFailure.Kind.Unauthorized, code.toString(), terminal = true)
                return
            }

            if (code == HTTP_NOT_FOUND) {
                reportFailure(RemoteFailure.Kind.NotFound, code.toString(), terminal = true)
                return
            }

            val failure = if (t != null) {
                RemoteConnectionSupervisor.classify(t, url.toString())
            } else {
                RemoteConnectionSupervisor.Failure(
                    kind = RemoteFailure.Kind.Unknown,
                    detail = code?.let { "HTTP $it" },
                    terminal = false,
                )
            }
            AndroidAgentLogger.warn("HAPI SSE failure: ${failure.kind} (${failure.detail})")
            if (failure.kind == RemoteFailure.Kind.ConnectTimeout) {
                io.github.mangi.eta.agent.remote.RemoteHttpClient.preferWifiOnNextAttempt()
            }
            reportFailure(failure.kind, failure.detail, failure.terminal)
        }
    }

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404

        /** 心跳实测 30 秒一次；留三拍余量，连丢三拍才判死。 */
        const val STALE_MS = 90_000L
        const val STALE_CHECK_MS = 10_000L

        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L

        /** 到顶就报失败，把重连的决定权交回用户（点重试会重开整条连接）。 */
        const val MAX_ATTEMPTS = 8

        /** 指数退避，attempt 从 1 起。 */
        fun backoffMs(attempt: Int): Long {
            val shift = (attempt - 1).coerceIn(0, 5)
            return (MIN_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
        }
    }
}
