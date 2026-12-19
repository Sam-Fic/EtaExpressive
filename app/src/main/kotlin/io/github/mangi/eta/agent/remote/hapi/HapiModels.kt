package io.github.mangi.eta.agent.remote.hapi

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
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
    /**
     * 待审批状态的版本号。补丁可能乱序到达（重连补发、并发客户端），
     * 用它挡住旧版本——拿旧版本覆盖会把已经答过的确认重新弹回卡片上。
     */
    val agentStateVersion: Long? = null,
    /** 待审批请求。**只出现在单会话详情里**，列表接口不返回这一块。 */
    val agentState: HapiAgentState? = null,
)

@Serializable
internal data class HapiSessionMetadata(
    val path: String = "",
    val machineId: String = "",
    val flavor: String = "",
    val lifecycleState: String = "",
)

/**
 * `session.agentState`：待审批请求的**唯一权威来源**。
 *
 * 提交审批时 hub 也拿它校验（`agentState.requests[requestId]` 不在里面就 404），
 * 所以客户端必须读它，而不是从消息流里的工具卡猜。
 */
@Serializable
internal data class HapiAgentState(
    /** `requestId → 请求`。整块替换，不做字段级合并。 */
    val requests: Map<String, HapiPermissionRequest>? = null,
    val completedRequests: Map<String, HapiPermissionRequest>? = null,
    val steeringActive: Boolean? = null,
    val controlledByUser: Boolean? = null,
)

/**
 * 一条待审批请求。
 *
 * 线上只有 `{tool, toolCallId, arguments, createdAt}` 四个字段——**没有** `id`（id 是
 * 外层 Map 的键）、没有提示语、没有选项。所以「这张卡要问什么」只能由 [tool] 与
 * [arguments] 现场拼出来，见 `HapiApproval`。
 */
@Serializable
internal data class HapiPermissionRequest(
    val tool: String = "",
    val toolCallId: String? = null,
    /** 工具入参原样；不同工具形状完全不同，交给 `HapiApproval` 挑字段。 */
    val arguments: JsonElement? = null,
    val createdAt: Long? = null,
)

/** `GET /api/sessions/:id`：`{ "session": {...} }`，比列表项多出 `agentState`。 */
@Serializable
internal data class HapiSessionResponse(
    val session: HapiSession? = null,
)

/**
 * `POST /api/sessions/:id/upload` 的响应。
 *
 * 成功只有 `{"success":true,"path":"/tmp/hapi-blobs/<sid>-<rand>/<ts>-<uuid>-<name>"}`——
 * **没有 id、没有 size、没有原始文件名**，落盘名是服务端改写的。失败是
 * `{"success":false,"error":"…"}`，且 [HapiHttp] 已经把非 2xx 变成异常，所以这里
 * 只可能遇到「2xx 但 success=false」。
 */
@Serializable
internal data class HapiUploadResponse(
    val success: Boolean = false,
    val path: String? = null,
    val error: String? = null,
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

// ─── 新建会话（S5-B）────────────────────────────────────────────────────────
//
// 三跳：`GET /api/machines` → `POST /api/machines/:id/list-directory` →
// `POST /api/machines/:id/spawn`。字段全部按实测报文取（见 `docs/HAPI_REMOTE_PLAN.md` §14.1）。

/** `GET /api/machines`：`{ machines: [...] }`，不是裸数组。 */
@Serializable
internal data class HapiMachinePage(
    val machines: List<HapiMachine> = emptyList(),
)

/**
 * 一台机器。
 *
 * [active] 是「runner 还连着 hub」，[runnerState.status] 是「runner 进程在跑」。
 * 两者都不是 spawn 能否成功的充分条件（真正的前置是 `metadata.capabilities` 里有
 * `agent-availability`，hub 会先查这一条），所以只用来打「离线」标，不做拦截。
 */
@Serializable
internal data class HapiMachine(
    val id: String = "",
    val active: Boolean = false,
    val activeAt: Long? = null,
    val metadata: HapiMachineMetadata? = null,
    val runnerState: HapiRunnerState? = null,
)

@Serializable
internal data class HapiMachineMetadata(
    val host: String? = null,
    val platform: String? = null,
    val homeDir: String? = null,
    /** 允许建会话的目录白名单；**空表在 hub 侧等于不限制**。 */
    val workspaceRoots: List<String> = emptyList(),
    /** runner 自报的能力清单，`agent-availability` 是能 spawn 的前置。 */
    val capabilities: List<String> = emptyList(),
)

@Serializable
internal data class HapiRunnerState(
    val status: String = "",
    val capabilities: HapiRunnerCapabilities? = null,
)

/**
 * runner 的能力面。
 *
 * [agentConfigs] 是**可选 agent 的唯一来源**：不同机器、不同 hub 版本给出的清单不同
 * （本机实测 11 个），写死一份会在别人机器上直接选不到。每个元素的 `fields` 描述该
 * agent 的模型/权限等表单，ETA 暂时只用 `flavor`，其余字段靠 `ignoreUnknownKeys` 忽略。
 */
@Serializable
internal data class HapiRunnerCapabilities(
    val agentConfigs: List<HapiAgentConfig> = emptyList(),
)

@Serializable
internal data class HapiAgentConfig(
    val flavor: String = "",
)

/**
 * `POST /api/machines/:id/list-directory` 的响应。
 *
 * 与**会话级**的 `/sessions/:id/directory` 差一个 [HapiDirectoryEntry.isGitRepo]：
 * 机器级多这一个字段，而「这个目录是不是 git 仓库」正是选目录时唯一想看的标记。
 */
@Serializable
internal data class HapiDirectoryResponse(
    val success: Boolean = false,
    val entries: List<HapiDirectoryEntry> = emptyList(),
    val error: String? = null,
)

@Serializable
internal data class HapiDirectoryEntry(
    val name: String = "",
    /** `directory` / `file` / `other`。 */
    val type: String = "",
    val size: Long? = null,
    val modified: Long? = null,
    /** 只有机器级列举才有；会话级恒为 null。 */
    val isGitRepo: Boolean? = null,
)

/**
 * `POST /api/machines/:id/spawn` 的响应。
 *
 * **失败也是 HTTP 200**，所以不能靠状态码判断，必须读 [type]：成功是
 * `{"type":"success","sessionId":"…"}`，失败是 `{"type":"error","message":"…","code":"…"}`。
 * [code] 实测有 `agent_unavailable` / `outside_workspace_roots` /
 * `runner_upgrade_required` / `spawn_remit_not_supported`。
 */
@Serializable
internal data class HapiSpawnResponse(
    val type: String = "",
    val sessionId: String? = null,
    val message: String? = null,
    val code: String? = null,
)
