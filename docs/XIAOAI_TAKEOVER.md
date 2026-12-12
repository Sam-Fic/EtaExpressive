# 超级小爱接管与 MiAIPlus 互操作

超级小爱有两条能被 Eta 接管的链路，它们的开关、通道和失效表现完全不同。排查「小爱不走我的模型」之前先分清是哪一条。

## 链路 A：Eta 模块自己接管（本仓 `hook/xiaoai/`）

Eta 以 LSPosed 模块身份注入 `com.miui.voiceassist` 主进程，拦截小爱出站 `Nlp.Request`，把整轮对话交给 Eta Runtime（`AgentRuntimeClient` → `AgentRuntimeService`），结果经 `XiaoAiStreamRenderer` 流式写回小爱气泡。

| 环节 | 事实源 | 失效表现 |
| --- | --- | --- |
| 接管总闸 | `AGENT_CUSTOM_MODEL`（`agent_custom_model`） | 关闭时完全原生，无日志 |
| 前缀门禁 | `AGENT_REQUIRE_PREFIX`：只接管 `/agent ` 或 `/agent%20` 开头 | 未加前缀的请求全部放行给原生小爱 |
| 模型与提示词 | `AGENT_RUNTIME_CONFIG_JSON` 快照，由 `RuntimeConfigRepository.syncToRemotePreferences` 在每次切模型/改服务商/换助手时写入，应用启动的 `ensureDefaults` 再兜底一次 | 快照缺失时回落 `builtin-openai / gpt-5.5` 且 `apiKey` 为空，运行必然 401 |
| 工具开关 | `agent_terminal_tools`、`agent_browser_tools`、`agent_screen_tools`、`agent_device_tools`、`agent_personal_tools` 与单工具禁用集，每轮重读 | 入口只能收紧，用户关掉的不会被执行侧重新打开 |

开关与快照都走 RemotePreferences（组名固定 `eta_prefs`，`libxposed` 102 的 module 与 service 两端共用同一 group），因此**不随包名变化**。包名分叉后唯一必须手动处理的是 LSPosed 侧：模块按包名注册，新包是全新的未启用项，没重新启用并勾选「超级小爱」作用域时，`Prefs` 读不到任何开关，`XiaoAiTakeoverPolicy.decide` 恒返回 null——接管静默失效，小爱看起来完全正常。

源码里没有硬编码的自身包名：服务组件、广播、Intent、RemotePreferences 组名要么用固定字符串，要么用 `BuildConfig.APPLICATION_ID` 推导（`EntrySurfaceGuard`、`AgentRuntimeWire.serviceIntent`）。

## 链路 B：MiAIPlus 中继（第三方模块）

MiAIPlus 把「小爱调用的模型」换成它自己配置的模型，再把需要多步执行的任务整理成自包含 `task`，通过 Eta 的 `AgentRuntimeService` Messenger 交给 Eta，用 **Eta 自己保存的模型与提示词**执行（`handoff_source = eta_voice`，不带地址、密钥、模型名）。它把 Eta 视为外部 Agent，不修改 Eta。

### 硬闸门：身份写死在 MiAIPlus 编译期

| 条件 | MiAIPlus 里的值 | 本仓当前值 |
| --- | --- | --- |
| 包名（含 `<queries>`） | `io.github.mangi.eta` | `io.github.samfic.etaexpressive` |
| 签名证书 SHA-256 | `5a7815…bdcd1a87`（上游官方发布签名） | `ED:14:B9:…:9C:B0:37`（本仓 release keystore） |
| `versionCode` 下限 | `2026111302`（3.4.4） | `2026121102`（5.8.0） |

前两项目前都不满足，所以 MiAIPlus 的 `EtaAgent.availability()` 返回 `NOT_INSTALLED`（包名不符时连签名检查都走不到），「Eta Agent」开关始终不可用，工具目录里不会出现 `miaiplus_eta_run` / `miaiplus_eta_status`。这跟 Eta 侧代码是否正确无关。

要真正跑通只能二选一：

1. **官方身份构建**：`applicationId` 改回 `io.github.mangi.eta`，并用上游官方 keystore 签名。两者缺一不可；只有包名而没有官方签名会得到 `UNTRUSTED`（小爱侧表现是同样的「开关不可用」，摘要写「不是官方发布版」）。
2. **给 MiAIPlus 打补丁**：改 `EtaAgent.PACKAGE`、`EtaAgent.SIGNER_SHA256`、`AndroidManifest.xml` 的 `<queries><package>` 三处，指向本仓包名与本仓证书摘要；`AgentRuntimeService` 的类名和 action 与包名无关，不用动。

两种做法都不改变 Eta 侧的任何代码——协议契约（消息码 1–8、`eta_voice`、`external_archive`、`conversationKey = miaiplus:<run_id>`）本来就照 3.4.4 保留着。

**本仓当前的选择是「先把 Eta 侧补齐，不动第三方仓库」**：协议、键名、接管后的模型与开关取值全部对齐到 3.4.4（见下节），身份那一步留到真正要联调时再定。这样无论将来走方案 1 还是方案 2，Eta 侧都不需要再改。

### 两条链路不能同时生效

链路 A 打开时，小爱的出站请求在 `Nlp.Request` 阶段就被 Eta 整轮接管，小爱自己的 agent 循环根本不运行，MiAIPlus 的工具目录也就永远不会被调用。反过来 MiAIPlus 把「动作协议」设为 Eta 时，它的控屏工具让位，控屏请求全部转给 Eta。

结论：想用 MiAIPlus 委派，就关掉 Eta 的「接管小爱对话」（`AGENT_CUSTOM_MODEL`）；想用 Eta 直接接管，就不要指望 MiAIPlus 的工具链同时起作用。

## Eta 侧已修的三处（与身份无关）

1. **空模型配置兜底**：`AgentRuntimeRequestConfigResolver.requiresSavedRuntimeConfig` 以「配置是否完整」为判据（`baseUrl`／`model` 为空），由本进程用 `RuntimeConfigRepository.currentRuntimeConfig()` 接上用户当前模型、提示词与推理档位，只保留入口声明的工具组布尔值（仍经 `AgentRuntimePolicy.constrain` 与用户开关取交集）。此前只按 OAuth 刷新配置，MiAIPlus 的空配置会一路走到模型请求才失败，接管方只拿到一条没有原因的失败。
2. **旧工具键兼容**：`device_direct_tools`、`device_sensitive_read_tools` 在现代键缺席时兜底读取，映射到设备组与个人数据组。漏读会让入口声明的「关」静默失效（入口以为没开敏感工具，运行时按用户默认值放行）。`device_sensitive_action_tools` 在组粒度上没有独立开关，由危险操作确认闸门与入口提示词约束。
3. **`complete_result_refs`**：只要结果头的清理请求不再编码正文、推理与 transcript，一页 8 条结果稳定落在 Binder 事务预算内。MiAIPlus 每次新建连接都用它确认自己遗留的结果（`handoff_source = eta_voice` 且 `conversationKey` 以 `miaiplus:` 开头），其他入口的结果不动。

这三处都有源码级守卫：`app/src/test/python/test_external_entry_wire_contract.py`（键名、判据、headers-only 编码顺序）与 `app/src/test/kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeExternalEntryInteropTest.kt`（照抄 MiAIPlus `startRequest` 的请求体逐字段解码）。

委派跑起来之后，Eta 侧看到的是：一条独立会话（标题取用户任务前 40 字，`assistant-` 前缀），任务提示词前置一段「用户不在 Eta 界面、不要做不可逆操作」的说明，模型、提示词、推理档位全部取用户当前选择，工具开关取入口声明与用户开关的交集。MiAIPlus 侧只拿到最终正文，用不到事件流里的中间步骤。

## 协议契约速查（对照 3.4.4，未变部分）

- 绑定：显式组件 `AgentRuntimeService`，action `io.github.mangi.eta.agent.runtime.BIND`（action 是常量，不随包名变化）。
- 消息码：`MSG_START_RUN`1／`MSG_EVENT`2／`MSG_RESULT`3／`MSG_CANCEL`4／`MSG_ACK_RESULT`5／`MSG_DRAIN_RESULTS`6／响应 7／`MSG_REQUEST_INGESTED`8。
- 调用方门禁：只接受 Eta 自身 UID 与 `com.miui.voiceassist`、`com.heytap.speechassist`；其他 UID 静默丢弃（MiAIPlus 的中继因此运行在小爱进程内，以小爱 UID 发送）。
- 结果保留：待交付队列上限 8 条、12 小时，超出按时间淘汰；未被 ACK 的结果一直保留。
- 归档：每次委派一个独立会话（`external_archive`，`eta_voice` 前缀为 `assistant-`），`history` 为空，不延续上次委派上下文。
