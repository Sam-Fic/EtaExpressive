package io.github.mangi.eta.agent.remote.hapi

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * HAPI 的线上结构。
 *
 * 全部字段给默认值、解码时 `ignoreUnknownKeys`：上游是活跃项目，加字段是常态。
 * 少一个字段就抛异常的解码器，会在人家升级那天把整个远程页变白屏——而这类失败
 * 用户在手机上完全无从判断。
 */
internal val hapiJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    explicitNulls = false
}

/** `GET /health`：**免鉴权**，用来区分「服务不在」与「版本不对」。 */
@Serializable
internal data class HapiHealth(
    val status: String = "",
    val protocolVersion: Int = 0,
    val hubId: String? = null,
)

/** `POST /api/auth` 的请求体。字段名是 `accessToken`，写成 `token` 会 400 `Invalid body`（实测）。 */
@Serializable
internal data class HapiAuthRequest(val accessToken: String)

/**
 * `POST /api/auth` 的响应。
 *
 * 令牌放在 [token] 里而不是 `jwt`：实测响应只有 `token` + `user` 两个字段，
 * 文档里的字段名与实现不一致时，以实现为准。
 */
@Serializable
internal data class HapiAuthResponse(
    val token: String = "",
    val user: HapiUser? = null,
)

@Serializable
internal data class HapiUser(
    val id: String = "",
    val firstName: String? = null,
)

/** `GET /api/sessions`：`{ sessions: [...], serverTime }`，不是裸数组。 */
@Serializable
internal data class HapiSessionPage(
    val sessions: List<HapiSession> = emptyList(),
    val serverTime: Long? = null,
)

/**
 * 一个 HAPI 会话。
 *
 * 只取 ETA 现在用得上的字段。[pendingRequestsCount] 是待审批数，直接当徽标用——
 * 这是「有东西等你点」的唯一信号，比读消息流便宜得多。
 */
@Serializable
internal data class HapiSession(
    val id: String = "",
    val active: Boolean = false,
    val thinking: Boolean = false,
    val activeAt: Long? = null,
    val updatedAt: Long? = null,
    val createdAt: Long? = null,
    val hasConversationContent: Boolean = false,
    val pendingRequestsCount: Int = 0,
    val metadata: HapiSessionMetadata? = null,
    val model: String? = null,
)

@Serializable
internal data class HapiSessionMetadata(
    val path: String = "",
    val machineId: String = "",
    val flavor: String = "",
    val lifecycleState: String = "",
)

/**
 * SSE 一帧的通用外壳。
 *
 * 这里刻意只用 `JsonObject` 而不为每种类型建 DTO：HAPI 的 `data` 字段**不统一**
 * （`session-updated` 的补丁在 `data`，`message-received` 的消息体在顶层 `message`，
 * `messages-consumed` 的 `localIds` 也在顶层）。按 `type` 各自取，比硬套一层
 * 统一结构更接近实际报文，也不会在某个类型上解错位置。
 */
internal data class HapiEnvelope(
    val type: String,
    val body: JsonObject,
) {
    /** 事件所属会话；`heartbeat`/`machine-updated` 这类全局事件为空。 */
    val sessionId: String?
        get() = body["sessionId"]?.jsonPrimitive?.contentOrNull
}

/** 解析一帧；不是合法 JSON 或缺 `type` 时返回 null（调用方记日志后丢弃，不抛）。 */
internal fun parseHapiEnvelope(raw: String): HapiEnvelope? = runCatching {
    val obj = hapiJson.parseToJsonElement(raw).jsonObject
    val type = obj["type"]?.jsonPrimitive?.contentOrNull
    if (type.isNullOrBlank()) null else HapiEnvelope(type, obj)
}.getOrNull()

// ─── 消息流 ────────────────────────────────────────────────────────────────────

/**
 * `GET /api/sessions/:id/messages` 的一页。
 *
 * 与 `message-received` 帧的 `message` 字段同构，所以同一个 [HapiMessage] 既吃分页
 * 又能吃增量，不需要两套 DTO。
 */
@Serializable
internal data class HapiMessagePage(
    val messages: List<HapiMessage> = emptyList(),
    val page: HapiPageInfo? = null,
)

/**
 * 分页游标。
 *
 * [nextBeforeSeq] / [nextBeforeAt] 是**往回翻**的游标（成对出现，拆开用无效）；
 * [snapshotHeadSeq] / [snapshotHeadAt] 标出这一页对应的快照头，用来判断「我手里的尾巴
 * 还是不是最新的」。S2 只读首页：回溯翻页的**请求参数名未实测**，不猜。
 */
@Serializable
internal data class HapiPageInfo(
    val direction: String? = null,
    val limit: Int? = null,
    val epoch: Long? = null,
    val reset: Boolean = false,
    val nextBeforeSeq: Long? = null,
    val nextBeforeAt: Long? = null,
    val nextAfterSeq: Long? = null,
    val nextAfterAt: Long? = null,
    val snapshotHeadSeq: Long? = null,
    val snapshotHeadAt: Long? = null,
    val hasMore: Boolean = false,
    val readThroughRevision: Long? = null,
)

/**
 * 一条消息。
 *
 * 实测结构（见 `docs/HAPI_REMOTE_PLAN.md` §10.2）：
 * ```
 * { id, seq, localId, content: { role, content: {...}, meta: {...} }, createdAt, invokedAt, scheduledAt }
 * ```
 * [content] 里那层 `content` 用 [JsonObject] 而非多态 DTO：它的形状由 `type` 前缀分派
 * （`text` / `event` / `codex`），投递方是外部进程，多一个类型就多一次白屏风险。
 * 分派逻辑全部集中在 `HapiDecode`。
 */
@Serializable
internal data class HapiMessage(
    val id: String = "",
    val seq: Long = 0,
    val localId: String? = null,
    val content: HapiMessageContent? = null,
    val createdAt: Long? = null,
    val invokedAt: Long? = null,
    val scheduledAt: Long? = null,
) {
    /**
     * 排序用的时间戳。
     *
     * `invokedAt` 是「实际发生顺序」，`createdAt` 是「入表顺序」——排队消息与
     * `scheduledAt` 提前入表时两者会打架，**必须优先信 `invokedAt`**。
     */
    val sortAt: Long
        get() = invokedAt ?: createdAt ?: 0L
}

@Serializable
internal data class HapiMessageContent(
    val role: String = "",
    /** 载荷本体；`type` 决定形状，交给 `HapiDecode` 分派。 */
    val content: JsonObject? = null,
    val meta: HapiMessageMeta? = null,
)

/** 投递来源。[sentFrom] 是服务端打的戳（`webapp` / `cli`），不是客户端能声明的字段。 */
@Serializable
internal data class HapiMessageMeta(
    val sentFrom: String? = null,
    val deliveryMode: String? = null,
)

// ─── 发送 ──────────────────────────────────────────────────────────────────────

/**
 * `POST /api/sessions/:id/resume` 的响应：`{ "type": "success", "sessionId": "…" }`。
 *
 * [sessionId] **可能与请求里的 id 不同**：resume 拉起的是一个新 agent 进程，hub 会给它
 * 一条新的会话记录。调用方必须按返回的 id 继续发消息，并把导航搬过去——拿旧 id 重试
 * 只会再拿一次 409。
 */
@Serializable
internal data class HapiResumeResponse(
    val type: String = "",
    val sessionId: String = "",
)
