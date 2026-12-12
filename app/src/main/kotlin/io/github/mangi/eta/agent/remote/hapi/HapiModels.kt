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
