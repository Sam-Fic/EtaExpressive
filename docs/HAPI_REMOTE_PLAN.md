# HAPI 远程协议接入方案（同局域网）

> 状态：待评审 · 范围：**仅同局域网**，不做公网中继
> 上游项目：https://github.com/tiann/hapi （AGPL-3.0）

## 1. 结论

在 ETA 现有远程协议扩展点里新增第三个适配器（继 pi、opencode 之后），把 HAPI hub 当作一个局域网内的 agent 服务端接入。**不新写一个壳，不 fork HAPI，不搬运其 Kotlin 代码。**

范围收窄到局域网后，工作量比公网方案下降约 40%：不碰 relay、不碰 tunnel、不碰证书、不碰推送。

## 2. 已核实的技术事实

以下均来自上游文档与源码，不是推测。

| 事项 | 事实 | 来源 |
|---|---|---|
| 默认监听 | `127.0.0.1:3006`，`HAPI_LISTEN_HOST` 默认 `127.0.0.1` | `docs/guide/configuration.md` |
| 局域网访问 | 必须 `HAPI_LISTEN_HOST=0.0.0.0 hapi hub`，然后访问 `http://<局域网IP>:3006` | `docs/guide/deployment.md` |
| 传输层 | 本地端点就是**明文 HTTP**，hub 无 TLS、无 301 跳 HTTPS、无 HSTS | `hub/src/web/server.ts`（`Bun.serve` 未传 `tls`） |
| 探测锚点 | `GET /health` 免鉴权，返回 `{ status, protocolVersion, hubId?, capabilities }` | `hub/src/web/server.ts` |
| 鉴权 | access token（`cliApiToken`）→ `POST /api/auth` 换 JWT（HS256，4 小时）→ `Authorization: Bearer` | `docs/guide/authentication.md` |
| 鉴权边界 | `/api/auth/*`、`/api/bind/*`、`/cli/*` 挂在 JWT 中间件**之前**；其余 `/api/*` 需 JWT | `hub/src/web/server.ts` |
| CORS | 仅 `hono/cors` 浏览器侧中间件，覆盖 `/health`、`/api/*`、`/cli/*`；**不是访问控制**，无 Origin 的请求照常处理 | 同上 |
| Host 头校验 | **不存在**。无 DNS rebinding 防护、无 trusted proxy 逻辑 | 同上 |
| 空闲超时 | `Bun.serve({ idleTimeout: Math.max(30, ...) })` —— 秒级，即**空闲约 30 秒会断流** | 同上 |
| SSE 压缩 | `/api/events` 排除在 `hono/compress` 之外，改由 `compressSseResponse` 逐帧 flush；仍会回 `Vary: Accept-Encoding` | 同上 |
| 官方 App 限制 | Android 客户端**拒绝一切明文 URL**（手动输入、二维码、deeplink、已存状态，含 debug 包） | `docs/guide/native-apps.md` |

最后一条对 ETA **不适用**：ETA 自己写客户端，且 `app/src/main/res/xml/network_security_config.xml` 已 `cleartextTrafficPermitted="true"`。所以「局域网 http 直连」这条路 ETA 能走，官方 App 不能。

## 3. 上轮判断的修正

上一轮按公网 HTTPS 假设给了两条硬结论，收到局域网约束后**两条都要撤回**：

1. ~~「`RemoteHttpClient` 不能复用，必须新建公网 OkHttp 实例」~~
   → 局域网下 `Proxy.NO_PROXY` 恰好是对的（避免 VPN/系统代理把内网流量劫走）。仍不能**直接**复用，但原因变了：只剩**读超时必须改成 0**（30 秒会掐断 SSE），以及要发 `Accept-Encoding: identity`。改动量约 20 行，不是新建一套。
2. ~~「`RemoteConnectionProbe` 全是局域网思路，必须绕开」~~
   → 局域网下这套 777 行探测**正好是对味的**，而且是 ETA 相对官方 App 的现成优势。它已经按协议分支（`probeHttp` / `probeStream` / `probeSse` / `probeWebSocket` 都吃 `protocolId` 参数），HAPI 只要加一个分支，不用新写。

同时砍掉的整块工作量：relay、Cloudflare Tunnel、Tailscale、自签证书信任、`HAPI_PUBLIC_URL` HTTPS 规范化、passkey（及其 `HAPI_PASSKEY_NATIVE_ORIGINS`）、**全部推送**（FCM/APNs/加密信封/push relay）。

## 4. 接入点

改动集中在四处，其余地方一律走既有 `adapterFor()`，不新增协议判断：

| 位置 | 改动 |
|---|---|
| `agent/remote/hapi/`（新建包） | `HapiRemoteAdapter` 实现 `RemoteAgentProtocolAdapter`；`HapiAuth`（token↔JWT 单飞刷新）；`HapiHttp`；`HapiEventStream`（双 SSE supervisor）；`HapiDecode`（内容解码树） |
| `RemoteProtocols.kt` | `descriptors` 加一行 `RemoteProtocolDescriptor(id = "hapi", displayName = "HAPI")` |
| `RemoteConnectionProbe.kt` | `probeHttp` 加 hapi 分支（打 `/health`，比较 `protocolVersion`）；`probeStream` 复用现有 `probeSse`，目标 `/api/events` |
| `RemoteAgentEditorScreen.kt` | 协议下拉自动带出（走 `descriptors`，无需改）；**需要新增一段局域网引导文案**，见 §6 |

`RemoteSessionStateHolder` 不用改：它同时吃 `Snapshot` 全量重建与 delta 增量，两种都能喂。

## 5. 阶段计划

### S0 · 取证（必须先做，0.5–1 天）

在**一台真实运行的 hub** 上抓原始响应。没有这一步，解码树只能照文档猜，写出来必然返工。清单见 §8。

### S1 · 协议内核（2–3 天）

- 地址归一化：接受 `192.168.1.20`、`192.168.1.20:3006`、`http://192.168.1.20:3006`，统一成 origin；**拒绝 https 自签**（不引入 CA 信任逻辑），也**不静默升 https**。
- 鉴权：`POST /api/auth` 换 JWT；到期前 10 分钟主动换；401 走单飞刷新（并发只刷一次）。
- HTTP：复用 `RemoteHttpClient` 的拦截器思路，`readTimeout = 0`、`Accept-Encoding: identity`、`Proxy.NO_PROXY`。
- SSE：全局 `/api/events?all=true` + 会话级两条；心跳 30 秒；**90 秒无帧判陈旧**；退避 1s→30s；无 `id` 的帧不重置游标（粘性）；`Last-Event-ID` 断点续传。
- 注册进 `RemoteProtocols`。

> 注意 §2 的 `idleTimeout≈30s`。**长连不可假设常驻**：手机锁屏十几分钟回来，连接必然已断。恢复路径必须是「`Last-Event-ID` 补齐 + `latest`/tail-sync 兜底」，而不是等流自己接着发。

### S2 · 会话列表与消息读取（4–6 天，主要工作量）

- `/api/sessions` → `SessionsUpdated`；`pendingRequestsCount` 作徽标。
- `latest` 首页 → tail-sync → `message-received` 增量 → `RemoteTurn` / `RemotePart`。
- 解码树：优先覆盖 `codex` 与 `output`（Claude transcript 透传）两族；**未知内容一律字符串化兜底**，不允许抛异常（上游文档明确要求，否则新版本一加字段就白屏）。
- **按 `id` 幂等 upsert，不 append**。实测（§10）pi 的 33 条消息每条只推一帧，**没有逐字 token 流**，所以早期设想的前缀 diff 可以砍掉 —— 但仍必须 upsert：同 id 再次到达要整条替换原位，不能新增一行。
- `seq` 会跳号（实测 1,3,2,5,6,7,8,10…），排序键是 `(invokedAt ?? createdAt, seq)`，**不能信数组返回顺序**。

### S3 · 发送与中断（2–3 天）

- 乐观行 + `localId` 对账；`messages-consumed` 重排；排队态**如实显示**，不能假装已发出。
- 中断走 `/abort`。
- `409 session_inactive` → 引导 `resume`；`resume`/`reopen` 可能返回**不同 sessionId**，必须迁移导航。

### S4 · 审批（2–3 天）

- 审批不在消息流里，在 `session.agentState.requests` → 映射成 `RemotePrompt`，三个动作（批准 / 本会话批准 / 拒绝）。
- 提交一律用 `requestId`。`toolCallId` 只能用于关联展示，**不能用来提交** —— 这是上游文档点名的常见错误。

### S5 · 可选迭代（不阻塞首版）

附件（base64，注意 `Bun.serve` 请求体上限 68 MB，比声明的 512 MiB 更早撞墙）、新建会话（需加能力位 + 带参 spawn，只做加法——pi/OpenCode 各补一行能力位即可，落地方案见 §15）、文件与 Git 只读（全新界面，成本高于协议层任何一段）。

**首版建议交付 S0–S4**：能连、能看、能发、能批，这才是可用闭环。

## 6. 局域网特有的坑（产品层面，非代码）

1. **默认只听 127.0.0.1。** 用户不改 `HAPI_LISTEN_HOST=0.0.0.0` 就永远连不上，而报错是「连接超时」——他一定会认为是 ETA 的 bug。配对页必须给出可直接复制的启动命令，并且在探测失败时明确说「hub 可能只监听了本地回环」。
2. **明文传 token。** 同一 Wi-Fi 下可嗅探。不在代码里拦（拦了就不可用），但在配对页写清一次。不要用弹窗反复骚扰。
3. **IP 会变。** DHCP 续租后配置里的 host 失效。现有探针的网段判断可以用来提示「你的 hub 可能换了地址」，但别做自动改写配置。
4. **不用做 mDNS**，除非 S0 实测发现 hub 已广播（未核实，不作为前提）。

## 7. 红线

- 不搬 AGPL 源码（`android/core:protocol` 是照 web 管道移植的），按文档独立实现。ETA 是 GPL-3.0，掺进 AGPL 会把「网络交互也需提供源码」的解释引进来。
- 不搬它的 golden fixture。
- 不依赖 OkHttp 内置自动重连（不遵守退避、后台推迟、连接超时）。
- 不为迁就 HAPI 改 pi/opencode 的既有语义，一律新增能力位。
- 不把「排队 / 结果未定」抹成「已发送」。

## 8. S0 取证清单

前提：一台机器跑 `HAPI_LISTEN_HOST=0.0.0.0 hapi hub`，且有至少一个能跑起来的 Claude Code / Codex 会话。

```bash
HUB=http://192.168.1.20:3006      # 换成实际局域网 IP
TOKEN=$(grep -o '"cliApiToken":"[^"]*"' ~/.hapi/settings.json | cut -d'"' -f4)

# 1. 免鉴权探测 + protocolVersion
curl -s $HUB/health | tee health.json

# 2. token -> JWT。字段名必须是 accessToken，写 token 会 400 Invalid body
curl -s -X POST $HUB/api/auth -H 'content-type: application/json' \
  -d "{\"accessToken\":\"$TOKEN\"}" | tee auth.json

# 3. 会话列表（记录 pendingRequestsCount 等字段）
curl -s $HUB/api/sessions -H "authorization: Bearer $JWT" | tee sessions.json

# 4. 消息分页 + 游标格式
curl -s "$HUB/api/sessions/$SID/messages?limit=5" -H "authorization: Bearer $JWT" | tee messages.json

# 5. SSE 原始帧（重点：事件名、id 格式、心跳帧形态、是否被压缩）
curl -sN "$HUB/api/events?all=true" -H "authorization: Bearer $JWT" \
  -H 'accept-encoding: identity' | head -c 20000 | tee events.txt

# 6. 空闲断流实测（关键：多久断、断时是什么现象）
timeout 120 curl -sN "$HUB/api/events?all=true" -H "authorization: Bearer $JWT" | ts | tail -20
```

必须记录并落成 fixture（`app/src/test/resources/hapi/`）的：

- `/health` 的 `protocolVersion` 具体值（ETA 要做版本兼容判断）
- JWT 响应里过期字段的名字与单位
- 消息 `content` 里 `codex` / `output` / `event` 三族的实际 JSON 形状，各取一条完整样本
- 审批请求在 `agentState.requests` 里的字段名（`requestId` vs `toolCallId`）
- 分页游标的实际编码（是否 base64、是否含 epoch）
- **空闲多少秒断流**，以及断流是 FIN 还是超时静默

## 9. 待决策

1. ~~S0 环境~~ 已解决：本机 hub + pi 会话已跑通，实测结果见 §10。
2. S5 是否纳入首版。倾向**不纳入**：S0–S4 已经是可用闭环，S5 的「文件浏览」成本比整个协议层还高。
3. 是否支持 `claude` / `codex` 的 `output` 内容族。本机只有 `pi` 与 `opencode` 可用，`output` 族没有真实样本 —— 建议先只实现 `codex` + `event` + `text`，`output` 留兜底字符串化，等有样本再补。

## 10. S0 实测结果（已完成）

环境：hub `0.37.3`，`0.0.0.0:3006`，明文 HTTP；会话 `flavor: pi`，workspace `/home/sam/WorkBuddy/Claw`。
fixture 落在 `app/src/test/resources/hapi/`（已脱敏：路径、IP、host、sessionId、token 全部替换）。

### 10.1 端点

| 端点 | 实测 |
|---|---|
| `GET /health` | `{"status":"ok","protocolVersion":1,"hubId":"…","capabilities":{"workGraph":true,"titleSuggestion":false}}` |
| `POST /api/auth` | body **必须是** `{"accessToken":"…"}`。写 `token` 直接 `400 {"error":"Invalid body"}` |
| ↑ 响应 | `{"token":"<jwt>","user":{"id":693267431,"firstName":"Web User"}}` —— **没有** `expiresAt`、**没有** `namespace` |
| JWT payload | `{"uid":…,"ns":"default","iat":…,"exp":…}`，TTL 精确 **4.0 小时**。过期只能解码 payload 自己算 |
| `GET /api/sessions` | `{"sessions":[…]}`，单条 27 个字段，含 `pendingRequestsCount` / `pendingRequestKinds` / `pendingRequests` / `agentStateVersion` / `metadataVersion` |
| `GET /api/sessions/:id/messages?limit=20` | `{"messages":[…],"page":{direction,limit,epoch,reset,nextBeforeSeq,nextBeforeAt,nextAfterSeq,nextAfterAt,snapshotHeadSeq,snapshotHeadAt,hasMore,readThroughRevision}}` |
| `POST /api/sessions/:id/messages` | `{"text","localId"}` → `{"ok":true}`，**不回消息体** |
| `POST /api/machines/:id/spawn` | `{"directory","agent"}` → `{"type":"success","sessionId":"…"}`。**失败也是 HTTP 200**，必须读 `type` |

### 10.2 消息模型

```
{ id, seq, localId, content, createdAt, invokedAt, scheduledAt }
content = { role: "user"|"agent", content: {...}, meta?: { sentFrom, deliveryMode } }
```

`content.content.type` 实测只出现三种：

| type | 形状 | 说明 |
|---|---|---|
| `text` | `{type,text}` | 用户输入 |
| `event` | `{type,data:{type:"message",message:"[Pi info] …"}}` | agent 侧系统提示，**不是聊天内容**，要单独处理或折叠 |
| `codex` | `{type,data:{type: …}}` | pi 也走这一族，`data.type` ∈ `reasoning` / `tool-call` / `tool-call-result` / `token_count` |

- `tool-call` 带 `name` / `callId` / `input` / `status:"in_progress"`；`tool-call-result` 带 `callId` / `output` / `is_error`。
- `token_count` 是**独立消息条目**，不代表任何对话内容 —— ETA 必须过滤掉，否则每条回合会多出好几个空气泡。
- `meta.sentFrom`：客户端发的是 `webapp`，agent 产出的是 `cli`（服务端打戳，请求体里没有这个字段）。
- `localId` 服务端会原样保留并回传 —— 乐观对账不用猜，直接按 `localId` 匹配。
- **`seq` 会跳号**（实测 1,3,2,5,6,7,8,10,11,…），且数组顺序不等于 seq 顺序。排序键必须是 `(invokedAt ?? createdAt, seq)`。

### 10.3 SSE 帧

```
data: {"type":"…", …}
id: 10d883db:39:938e76aa
                       ← 空行结束
```

- **`id:` 在 `data:` 之后**。按 SSE 规范同块内合法，但任何自写解析器若"读到 data 就 dispatch、忽略后续 id"会丢掉游标。用 OkHttp `okhttp-sse` 则不受影响。
- 帧类型实测 8 种：`connection-changed`、`session-added`、`session-updated`、`session-ended`、`machine-updated`、`message-received`、`messages-consumed`、`heartbeat`。
- **payload 位置不统一**，这是最容易踩的一处：
  - `session-updated` / `session-added` / `machine-updated` / `connection-changed` → 数据在 `data`
  - `message-received` → 消息体在**顶层** `message`
  - `messages-consumed` → **顶层** `localIds`
- `session-updated` 是**字段级 patch**（30 帧覆盖 28 个不同字段，如 `{active,activeAt,thinking}`、`{agentState,updatedAt}`、`{metadata,updatedAt}`），必须 merge 而非替换；`agentStateVersion` / `metadataVersion` 用于丢弃乱序旧帧。
- `session-ended` 的 `data` 是 `null`。
- `messages-consumed` 只有 `localIds` + `invokedAt`，没有 `messageId`。
- `connection-changed` 形如 `{status:"connected",subscriptionId:"…",resume:"gap"}` —— `resume:"gap"` 表示有缺口，必须补拉，不能等流自己接上。

### 10.4 心跳与连接寿命

- `heartbeat` 是**正常 data 事件**，不是 `:` 注释行。实测间隔 **精确 30.00 秒**（120 秒内 4 次，误差 0）。
- 120 秒内最长静默 **20 秒**（machine health 帧填补）。
- `Bun.serve` 的 `idleTimeout` 是 30 秒 —— 心跳正好卡在边界。**一个心跳丢包就可能被服务端掐断**，所以客户端不能把"重连"当异常，重连路径必须是常态路径。
- `Accept-Encoding: identity` 生效：响应 `Transfer-Encoding: chunked`、无 gzip。客户端固定发这个头最省事。

### 10.5 状态机坑

- 会话 `lifecycleState: archived` 时发送消息返回 `409 {"error":"Session is inactive","code":"session_inactive"}`。
- `POST /api/sessions/:id/resume` 即使返回 `{"type":"success"}`，若底层 agent 进程起不来，会话**仍然是 inactive** —— 不能只看 resume 的返回值，要回读 `active` / `lifecycleState`。
- 本机实测：`pi` 需要 `node`，而 `node` 只在 WorkBuddy 内置路径下，不在 PATH → pi 进程 `code=127` 直接退出、会话被归档。修复方式是按 pi 自己的约定补 `~/.local/share/pi-node/current`（pi 脚本第 35 行就会读它）。

### 10.6 由实测推翻/修正的设计

| 原计划 | 实测结论 | 处置 |
|---|---|---|
| 覆盖式整条消息做前缀 diff 生成 `TextDelta` | 33 条消息 = 33 帧，每条只推一次，无逐字流 | **砍掉 diff**，改为按 `id` 幂等 upsert |
| 心跳按 90 秒无帧判陈旧 | hub 每 30 秒必有 `heartbeat` 事件 | 阈值改为「75 秒无任何帧」，且 `heartbeat` 要参与计时 |
| 把 `heartbeat` 当未知类型忽略 | 它是唯一可靠的活性信号 | 必须显式识别 |
| `token_count` 视作普通消息 | 它是独立条目，无对话语义 | 解码阶段过滤 |

## 11. S2 实现落地（已完成）

代码：`agent/remote/hapi/HapiDecode.kt`、`HapiMessageStore.kt`，接线在 `HapiRemoteAdapter.kt`。

### 11.1 为什么用「整批重算 + 全量快照」

HAPI 没有逐字流，每条消息整条到达、只推一次。所以：

- 不做前缀 diff，不维护 live turn —— 增量的「部分」概念在这里是凭空捏造的。
- 每条 `message-received` 都按 `(invokedAt ?? createdAt, seq, id)` 全序**整批重算**一次
  `RemoteTurn`，再发 `RemoteAgentEvent.Snapshot`。
- `RemoteSessionStateHolder` 对快照是整份重建，因此重连补拉、实时帧、切会话三条路
  共用同一条幂等路径，不存在「补拉和增量打架」这一类 bug。

代价是一轮对话几十条消息的纯对象映射（远低于一处状态机写错要调的 bug 量）。

### 11.2 分派表

| 线上 | 归一化 |
|---|---|
| `role=user` + `type=text` | `RemoteTurn(role=user)` |
| `type=event`（`[Pi info] …`） | `RemoteTurn(role=system)` → 通知气泡 |
| `codex` / `reasoning` | `RemotePart.Thinking(done=true)` |
| `codex` / `tool-call` | `RemotePart.Tool`，结果按 `callId` 回填 |
| `codex` / `tool-call-result` | 折叠进工具卡片，不单独成行 |
| `codex` / `token_count` | 不作内容；取最后一条算 `RemoteContextUsage` |
| 未知 | 字符串化兜底，绝不抛异常 |

### 11.3 三处刻意的保守

1. **补拉不清空**。`latest` 请求可能比某些实时帧更早发出、更晚返回，「先清再填」会把
   那期间到达的消息抹掉，而它不会再来第二次。切会话才显式 `clear()`。
2. **不猜翻页参数**。`nextBeforeSeq`/`nextBeforeAt` 是**响应**里的游标，不能倒推查询参数名，
   所以 `supportsHistoryPaging` 仍是 `false`。猜错的代价是「翻页静默无反应」，比不做更糟。
3. **运行态三取或**。`session.thinking` 只在模型推理期为真，工具执行期间常为假；
   再补一条「有 `tool-call` 没等到 `tool-call-result`」的判断，两者与 `active` 取或，
   才是「这一轮还没完」。

### 11.4 待真机确认

- 自动选中「最近活动会话」是否符合预期（HAPI 没有服务端 `current` 概念）。
- `thinking` 在工具执行期间的真实取值，决定 §11.3 第 3 条要不要简化。
- `latest` 首页 `limit=60` 的实际体量与一屏信息量是否匹配。

## 12. S3 实现落地（已完成）

代码：`agent/remote/hapi/HapiOutbox.kt`，接线在 `HapiRemoteAdapter.kt` 与 `RemoteCoordinator.kt`。

### 12.1 乐观行为什么必须进快照

S2 的快照是**整份重建**（`RemoteSessionStateHolder.applySnapshot` 直接换掉 committed）。
`sendMessage` 发出的气泡如果只靠一次 `UserMessageEcho`，下一条别人的消息到达时就会被抹掉——
这就是「消息在眼前消失」。

所以账本记在 `HapiOutbox`，快照每次重算都把它并到末尾（`HapiDecode.transcript`）。
对账是**唯一入口**：实时帧、断线补拉页、`messages-consumed` 之后的兜底刷新，三条路都
`reconcileWith(messages)`，只要表里出现带同 `localId` 的消息就勾掉。重放、重复补拉、
乱序到达都不会多出一个气泡。

### 12.2 localId 只生成一次

会话休眠恢复之后要**用同一个 `localId`** 重发：万一第一次其实已经入表，服务端认出是同一条，
不会写出两条一模一样的消息。

### 12.3 409 自动恢复一次

`409 session_inactive` 是「agent 进程不在了」，不是内容错误：用户刚打完字却要自己去别处点
恢复说不过去。所以 `POST /resume` → 用同一个 `localId` 重发一次，失败即如实返回 false。

`resume` 响应里的 `sessionId` **可能不是请求的那个**（拉起的是新进程，hub 会记一条新会话）。
一旦变了，适配器做三件事：换 `activeSessionId`、清消息表并发 `Reset`、`refreshSessions()`
把 `current` 报成新 id。`RemoteCoordinator` 里加了一条窄规则 `resolveSessionMigration`：
**不是本端请求的 `current` 变化**就跟随，界面据此迁移 `ChatTarget.Remote.path`。
三条排除——本端请求过切换、正在新建会话、首次连上自动选中——之外，「current 变了」
只剩服务端迁移一种解释。

### 12.4 abort 要主动压掉转圈

abort 掉的那个工具永远不会再回 `tool-call-result`，只靠「有 tool-call 没等到 result」判断
会让界面一直转圈。所以 `/abort` 成功后置 `aborted`，压掉那一项；下一次发送或服务端
`thinking=true` 时复位。

### 12.5 待真机确认 / 已知缺口

- **重连后不会重新对齐 UI 选中的会话**。HAPI 没有服务端 `current`，连接重建（改配置、
  切协议、判死后重试）时适配器会重新自动落到「最近活动会话」；如果界面此刻正停在另一个
  会话上，看到的就是别的会话的转录本。修它要让协调器知道 UI 的选中目标（跨层契约），
  不在 S3 范围内，先记在这里。
- `messages-consumed` 的 `localIds` 是否覆盖「另一个客户端发的消息」未验证；目前只对
  自己账上的 id 做补拉。
- `resume` 之后新会话是否重放旧转录本：不重放的话界面会从空白开始（当前按不重放处理）。

## 13. S4 实现落地（已完成）

代码：`agent/remote/hapi/HapiApproval.kt`（投影与回复体，纯逻辑），接线在 `HapiRemoteAdapter.kt`；
`RemoteSessionStateHolder.setPrompt` 加了一条「同 id 重投不重置草稿」。

### 13.1 权威来源只有一处

待审批在 **`session.agentState.requests`**，不在消息流里。这不是选择题：hub 的
`POST /permissions/:requestId/approve` 会拿 `agentState.requests[requestId]` 查表，不在表里
直接 404。所以：

- **id 必须是 requestId**（外层 Map 的键），不是工具卡上的 `toolCallId`——用后者一定 404，
  而且失败在界面上看起来只是「点了没反应」。
- 列表接口 `GET /api/sessions` **不返回** `agentState`，只有单会话详情 `GET /api/sessions/:id` 带。
  所以切会话、断线重连这两条路要专门补拉一次详情，否则确认卡永远不出现。

### 13.2 回复体形状由 flavor 决定

`permissionReplyStyle` 是 hub 自己的概念，抄过来用：

| flavor | 「始终允许」发什么 |
|---|---|
| `claude` | `{"allowTools":["Bash(ls -la)"]}`（Bash 精确到命令，其余是工具名） |
| `codex` / `cursor` / `gemini` / `grok` / `kimi` / `copilot` / `opencode` | `{"decision":"approved_for_session"}` |
| 其他（`pi` / `agy` / `dsh` / 未知） | **不给这个按钮** |

未知 flavor 不发 `approved_for_session`：那个字段对它的 agent 可能毫无意义，发了等于
「始终允许」实际退化成「允许一次」，而用户以为已经记住策略了。宁可少一个按钮。

「允许一次」与「拒绝」都发**空体** `{}`：hub 的默认语义，它自家界面的主按钮也这么发。

### 13.3 需要填答案的工具只提醒，不假装能答

`AskUserQuestion` / `ask_user_question` / `CursorAskQuestion` / `request_user_input` 这一族
要用 `answers` 回复，而 `answers` 的**键名**（问题文本？header？）没有权威来源，线上也没有
选项结构可依赖。给一张带输入框的卡等于让用户白打一遍字，所以：

- 不投影成确认卡（否则 `isWaitingForAnswer` 会把输入区占住）；
- 用 `Notify("warning")` 提醒一次「去电脑上回答」，按 requestId 去重。

计划模式三兄弟（`ExitPlanMode` / `exit_plan_mode` / `CursorCreatePlan`）**不在此列**：
HAPI 在通知口径上把它们归到 input，但回复仍是 approve/deny，所以正常上按钮，只是不给
「始终允许」——退出计划是一次性决定，不是一条可以记住的工具策略。

提醒走 `Notify` 而不是 `SystemNote`：快照是整份重建，塞进转录本的通知活不过下一条消息。

### 13.4 版本闸门与「不本地抢清」

- `agentState` 是**整块替换**，且只在 `agentStateVersion` 前进时采纳。补丁会乱序到达
  （重连补发、并发客户端），拿旧版本覆盖会把已经答过的确认重新弹回卡片上。
- 提交成功后**不本地清卡**：等 hub 的 `session-updated` 把这条从 `requests` 里删掉。
  抢着清会让「其实没答上」也看起来像成功了。
- 但 404 要清：那条请求服务端已经没有了（多半在电脑上答过），留着会一直占住输入区。
  这是唯一会主动作废本地卡片的路径。

### 13.5 待真机确认 / 已知缺口

- 整节 **没有真实报文样本**：手头那个 hub 会话从没触发过确认。字段名与语义全部取自
  hub 自己的 zod schema 与它家界面源码（`requests: requestId → {tool, toolCallId?,
  arguments, createdAt?}`、`decision: approved | approved_for_session | denied | abort`）。
  真机跑到之后应补一份抓包，替换 `HapiFixtureDecodeTest` 里那三条手写帧。
- `agentState` 显式 `null` 按「未知」处理（不清空）。若 hub 用 `null` 表示「已清空」，
  卡片会留到用户点一次（那时 404 自愈）。宁可这样，也不要在「未知」时清掉一张真的卡。
- `answers` 通道（AskUserQuestion 族）未实现，需要一份真实样本才能确定键名。
- 多客户端并发：另一个客户端答完之后，我们靠 `session-updated` 收敛；如果那条补丁正好
  落在断线窗口里，卡片会残留到下一次点击。

## 14. S5 取证（已完成，真 hub 实测）

环境：hub `0.37.3`，本机 `127.0.0.1:3006`。除 git 成功分支（会话目录恰好不是 git 仓库）外，
下面每一条都是对着活 hub 跑出来的，不是从二进制读出来的。

### 14.1 端点与实测形状

| 端点 | 请求 | 实测响应 |
|---|---|---|
| `POST /api/sessions/:id/upload` | `{filename(1..255), content(base64), mimeType(1..255)}`，三者必填 | `{"success":true,"path":"/tmp/hapi-blobs/<sid>-<rand>/<ts>-<uuid>-<name>"}` |
| `POST /api/sessions/:id/upload/delete` | `{path}` | `{"success":true}`；路径不在本会话上传目录内则 `{success:false,error:"Invalid upload path"}` |
| `POST /api/sessions/:id/uploads` | `{filename, size, mimeType}` 分块上传第一步 | `{success, uploadId, chunkSize}` |
| `GET /api/sessions/:id/files?query=&limit=` | 默认 `limit=200` | `{"success":true,"files":[{"fileName","filePath","fullPath","fileType":"file","size","modified"}],"pathSearch":true}` |
| `GET /api/sessions/:id/file?path=&maxBytes=` | `maxBytes` 上限 10 MiB | `{"success":true,"content":"<base64>","size":11,"modified":…}`；越界 `{success:false,error:"Access denied: …"}` |
| `GET /api/sessions/:id/directory?path=` | `path` 可空＝工作目录 | `{"success":true,"entries":[{"name","type":"directory|file|other","size","modified"}]}`，已按目录优先 + 名字排序 |
| `GET /api/sessions/:id/git-status` | — | `{success,stdout,stderr,exitCode}`，`stdout` 是 `git status --porcelain=v2 --branch --untracked-files=all` 的**原文** |
| `GET /api/sessions/:id/git-diff-numstat?staged=` | `staged=true/false` | `git diff [--cached] --numstat` 原文 |
| `GET /api/sessions/:id/git-diff-file?path=&staged=` | — | `git diff [--cached] --no-ext-diff -- <path>` 原文 |
| `GET /api/machines` | — | `{"machines":[{id,namespace,seq,createdAt,updatedAt,active,activeAt,metadata,metadataVersion,runnerState}]}` |
| `POST /api/machines/:id/list-directory` | `{path, includeHidden?}` | `{"success":true,"entries":[{name,type,size,modified,"isGitRepo"}]}` —— **比会话级多 `isGitRepo`** |
| `POST /api/machines/:id/paths/exists` | `{paths:[…]}`（≤1000） | `{"exists":{"<path>":true},"outsideWorkspaceRoots":["/nope"]}` |
| `POST /api/machines/:id/spawn` | `{directory, agent, model?, effort?, permissionMode?, startingMode?, …}` | `{"type":"success","sessionId":"…"}`；**失败也是 200**，必须读 `type` |

`agent` 取值实测为本机 runner 的 `metadata.runnerState.capabilities.agentConfigs[].flavor`：
`agy` / `claude` / `codex` / `dsh` / `copilot` / `cursor` / `gemini` / `grok` / `kimi` /
`opencode` / `pi`。**不能写死**：换一台机器、换一个 hub 版本，这份表就不同。

### 14.2 附件在 hub 里的真实归宿（决定 ETA 怎么用）

hub 收到消息后把 `attachments[]` 交给 adapter，只有两条路：

```js
if (!adapter.supportsImagePrompts()) {
  let a = attachments.map(h => `@${h.path}`).join(" ")
  return [{type:"text", text: text ? `${a}\n\n${text}` : a}]        // 退化成路径文本
}
for (let a of attachments) {
  if (!insideUploadDir(a.path, sessionId)) throw …                   // 只认本会话上传目录
  let bytes = await readUpload(a.path, BUDGET - used)                // 逐个别累加，总预算 50 MiB
  blocks.push({type:"image", data: bytes.toString("base64"), mimeType: a.mimeType})
}
```

三条要记住的：

1. **附件只是一个路径**。`POST /upload` 回的就是 `path`，发消息时带 `{id, filename, mimeType,
   size, path}`，hub 自己读文件。所以 ETA 的 `uploadAttachment` 返回 `path` 当 id 最省事——
   不需要额外的「id → 文件」映射表（只留一份 `path → 原始文件名/mime/size` 供发消息时拼体）。
2. **不看文件类型**。只要 agent 声明支持图片输入，任何文件都会被塞成 `{type:"image"}` 块；
   不支持就把 `@/tmp/hapi-blobs/…` 写进文本。所以对 `pi` 这类不支持图片输入的 agent，
   附件实际等价于「把路径告诉它」——能读就赚，读不了是 hub 的行为，不是 ETA 能修的。
3. **50 MiB 是整条 prompt 的总预算**（`BUDGET - used` 逐累减），不是每个文件。多张图会互相挤，
   挤到的那张只发一条 notice。

上传结果里的文件名被改写过（`<ts>-<uuid>-<原名>`），所以界面要显示**原始** filename，
不能从 path 里反推。

### 14.3 新建会话必须走三跳

`machines` → `list-directory`（逐层，带 `isGitRepo`）→ `spawn`。没有「列目录树」的捷径：
`workspaceRoots`（实测 `["/home/sam/WorkBuddy"]`）只是起点，`paths/exists` 会明确告诉你
哪些路径在 roots 之外（`outsideWorkspaceRoots`）——那正是「用户手打了一个绝对路径」时要拦的地方。

`spawn` 失败仍是 HTTP 200，`{type:"error", message, code}`，其中 `code` 有
`runner_upgrade_required`（runner 太旧、没有 `agent-availability` 能力）与
`spawn_remit_not_supported`（body 里带了 `message`/`text` 之类——这个端点只建空会话，
不接首条消息）。

### 14.4 文件与 Git：hub 只转发命令原文

`git-status` 的 `stdout` 就是 `--porcelain=v2` 的文本，`git-diff-numstat` 就是 numstat 的
三列文本。**hub 不做任何解析**。这意味着：

- 协议层成本≈0（原样 GET，原样塞给界面）；
- 但界面成本是全仓最高的一块——porcelain v2 的状态码、rename 的 `X`/`Y` 两列、numstat 的
  `-` 二进制标记、逐文件 diff 的高亮，全要客户端自己写。

所以这一块即便做，也应该**先只做「改动了哪些文件 + 增删行数」**，diff 原文按等宽文本展示，
不做语法高亮与并排视图。

### 14.5 对 ETA 的三条决定

1. **附件先做**：`supportsAttachments = true`，`uploadAttachment` 走 `POST /upload` 并把
   `path` 当 id，`sendMessage` 拼 `attachments[]`。界面链路（选图 → 上传 → 待发预览 → 随消息发出）
   `RemoteCoordinator` 已经有，不用改 UI。
2. **新建会话要新界面**：机器（下拉）+ 目录（逐层浏览，`isGitRepo` 打标）+ agent（下拉，
   来自该 runner 的 `agentConfigs`）。接口要加**带参**的 `spawnSession`，不能塞进无参的
   `newSession()`——`newSession()` 的语义是「照旧再来一个」，这里要选三样东西。
3. **文件 / Git 单列一块**：协议层几乎免费，界面才是主体。在没决定「先做文件树还是先做
   diff 列表」之前不写，避免做出一个半吊子浏览器。

### 14.6 上传落点不在 `~/.hapi`

实测上传目录是 `/tmp/hapi-blobs/<sessionId>-<rand>/`，**会随系统 tmp 清理消失**。所以：

- 不能把它当长期存储（历史消息里引用的附件可能已经没了）；
- 我们的 `fetchAttachment(id)` 应该接受「读不到」这个结果，界面显示占位而不是崩。

## 15. S5-B 实现落地（已完成）

「+」在 HAPI 上不再是一个帧，而是三跳 REST：`GET /api/machines` →
`POST /api/machines/:id/list-directory` → `POST /api/machines/:id/spawn`。

### 15.1 为什么能力位多一位，而不是在协调器里按协议 id 特判

同一个「+」，两种语义：

- **pi / OpenCode**：服务端只有它自己、一个目录一个服务，新建就是「照旧再来一个」——
  发一帧 `new_session` 就完了，没有任何可选项；
- **HAPI**：底下可能挂着多台机器，每台的目录与 agent 清单都不同，必须先问三件事。

`RemoteCapabilities` 因此多了 `newSessionNeedsTarget`（在 `supportsNewSession` 之后）。
`RemoteCoordinator.requestNewSession` 是**唯一的分叉点**：为 true 就置起
`newSessionPickerServer` 让界面弹选择器，否则走原来的无参 `newSession()`。
界面只渲染，不做判断——否则「某个入口忘了判」会成为第二种分叉。

`newSession()` 的语义一个字没动。带参的建会话是**另一个方法** `spawnSession(hostId,
directory, agent)`：把「挑三样东西」塞进无参方法，会让 pi 那条路凭空多出三个它永远
用不上的参数。

### 15.2 三个新方法的默认实现

```kotlin
suspend fun newSessionHosts(): List<RemoteHost> = emptyList()
suspend fun listHostDirectory(hostId: String, path: String): List<RemoteDirectoryEntry> = emptyList()
suspend fun spawnSession(hostId: String, directory: String, agent: String): String? = null
```

默认值全部「什么也没有」，符合接口既有的分档策略（`docs` 里那条：协议本来就没有的能力
不该变成必须补的空实现）。三者**都不吞异常**：读不到机器清单和「这台服务器没有机器」
是两件事，前者要给用户重试按钮。

### 15.3 空 `workspaceRoots` 不是错误

hub 侧的判定是 `isWithinSpawnRoots(r) { !hasWorkspaceRoots() || NF(r, roots) }`——**空表
恒真，等于不限制**。所以客户端也不能把空表读成「这台机器不能建」，否则会给一个完全
可用的 hub 打上红标。`HapiSpawn.hosts` 的处理是：空表退回 `homeDir` 当浏览起点，
两者都空才判 `NoDirectory`。

同理，`RemotePath.inside` 对空 roots 恒真——这是服务端的语义，不是客户端的漏洞。

### 15.4 spawn 体只带两个字段

```json
{ "directory": "/abs/path", "agent": "claude" }
```

- **不带 `model` / `effort` / `permissionMode`**：hub 用 `ea({...}, defaults)` 把缺的字段
  补成它自己的 spawn 默认值。我们随手填一个，就会把用户在电脑上配好的默认覆盖掉，
  而手机上并没有「改回来」的入口。
- **不带 `message` / `text`**：hub 有 `HG(m)` 检查，body 里出现这类字段直接回 400 +
  `code: "spawn_remit_not_supported"`，原文是「Machine spawn creates an empty composer」。
  这个端点只建空会话，首条消息得等会话建好之后再走 S3 的发送路径。

`HapiSpawnTest.spawnBodyCarriesOnlyDirectoryAndAgent` 用 `assertFalse(body.contains("model"))`
这类断言把这条锁住——将来谁想「顺手加个模型选择」，测试会先红。

### 15.5 失败也是 HTTP 200，只能读 `type`

`spawn` 的响应：成功 `{"type":"success","sessionId":"…"}`，失败
`{"type":"error","message":"…","code":"…"}`，**两者状态码都是 200**。
实测到的 `code` 有 `agent_unavailable` / `outside_workspace_roots` /
`runner_upgrade_required` / `spawn_remit_not_supported` /
`hub_spawn_defaults_unavailable` / `invalid_permission_mode`。

所以 `HapiSpawn.spawnedSessionId` 只读 `type`，并把服务端的 `message` 原话抛给界面——
`directory is outside workspace roots` 比一句「新建失败」有用得多。`type=success` 但没有
`sessionId` 也算失败：少一个 id 就不知道该切到哪条会话，当成空串往下走会在界面上留一条
幽灵会话。

**非 2xx 是另一种形状**：路由守卫与 zod 校验回的是 `{"error":"…"}`，而
`HapiHttpException.message` 只有 `HTTP 400`。所以适配器在这三跳外面包了一层
`readable { }`，用 `HapiSpawn.failureMessage` 把 body 里的那句话捞出来再抛——否则用户
看到的是一个没有任何信息量的状态码。认不出来就退回状态码，不编句子。

### 15.6 blocker 的判定顺序有实际后果

```
缺 agent-availability → runner 没 running → 没 agent → 没目录
```

顺序不能换。runner 停掉时 `agentConfigs` 本来就是空的，先判「没 agent」会把一个
「升级/开机就好」说成「这台机器什么都没有」——两种情况下用户要做的事完全不同。

`agent-availability` 是 hub 侧 `spawn` 路由的第一道闸：没有这条能力直接回
`runner_upgrade_required`。在客户端先认出来，用户看到的是「升级一下」而不是「新建失败」。

### 15.7 界面：一个对话框，不是三个页面

三样东西互相约束（换机器要重选目录、目录决定会话的 cwd、agent 决定能跑什么）。分成三页
会让「回去改一个」变成三次返回；挤在一屏里，改哪一项都只多一次点击。

- **机器下拉**：建不了的机器**仍然显示**（`supportingText` 给原因、文字用
  `onSurfaceVariant`），但 `onClick` 里 `if (host.spawnable)` 才切换。让它可见是为了
  说明原因，不是为了让人选中之后再被拒一次。
  `SelectableDropdownMenuItem` **没有 `enabled` 参数**（`javap` 过 `MenuKt`），禁用态只能
  这样表达。
- **目录**：当前路径 + 「上一级」+ 子目录列表，git 仓库带 `git` 尾标。没有「选中」这个
  动作——当前所在的目录就是新建位置，少一次点击，也少一个「选中了但没确认」的状态。
  「上一级」的边界在**客户端**算：`RemotePath.parent(current)?.takeIf {
  RemotePath.inside(it, roots) }`，走到根就禁用。`inside` 必须挡住 `/workspace-other`
  这种同前缀兄弟目录，只 `startsWith` 会放过它。
  多个 `workspaceRoots` 时另给一行 root 切换——`parent` 只沿同一支往上，没有这一行，
  第二个 root 以后的目录在界面上根本到不了。
- **换目录只有一个入口**（`enter(path)`），它在改路径的同时把 `entriesLoading` **同步**
  置起。等到 `LaunchedEffect` 跑起来再置，中间会有一帧「空列表 + 不在加载」，界面闪一下
  「这里没有子目录」；路径没变时整段跳过，否则会清空列表却因为键没变而不重新拉取，
  界面永远停在「读取中」。
- **加载态**走 `EtaLoadingSlot(progress = null, size = DenseIconSize)`（RULES §2.4 的
  无分母档），不自绘 `CircularProgressIndicator`；间距与图标尺寸一律取 `EtaDimens`。
- **agent 下拉**：选项来自该机器 `runnerState.capabilities.agentConfigs[].flavor`，
  **不能写死**（本机实测 11 个，别的机器/版本不同）。展示名只做首字母大写，不编品牌全名。

两个 `LaunchedEffect` 分别管「读机器」与「读目录」，重试都靠**计数器**（`hostsAttempt` /
`dirAttempt`）而不是「先清空再填回去」——后者依赖时序，会和 `LaunchedEffect` 的相等判定打架。

目录列举失败**抛**而不是回空表：空表和「这个目录是空的」在界面上长得一模一样，用户会以为
自己选错了目录。

### 15.8 落位顺序

`spawnRemoteSession` 的顺序是「关选择器 → 记 `requestedPath` → 广播 `newSessionReady` →
`switchSession`」。**必须先记 `requestedPath` 再切**：`current` 一变会触发会话列表刷新，
不先记上，`resolveSessionMigration` 会把它当成「服务端自己迁移了」再落位一次。

### 15.9 待真机确认

- `GET /api/machines` 的完整响应只在开发机上抓过一次，`runnerState.capabilities` 之外的
  字段（`active` 与 `runnerState.status` 谁更权威）没有跨版本样本；
- 多台机器时「默认选第一台 spawnable」是否合手，要真机点一遍才知道；
- `list-directory` 的 `includeHidden:false` 在 Windows runner 上是否也生效（分隔符与隐藏
  属性的定义不同）；
- 大目录（几千个条目）下 `LazyColumn` 的表现未测，必要时加分页；
- 报文形状本身已经从 hub 二进制的路由处理函数里逐字读过（`agent`、`directory` 两个字段名
  都在 `r.post("/machines/:id/spawn")` 的处理体里），但**没有发过一次真实 spawn 请求**。
  若真机回 `agent_unavailable`，先怀疑 flavor 名字与 `agentConfigs` 里的对不上。
