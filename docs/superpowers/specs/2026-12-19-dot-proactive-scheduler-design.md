# DOT 主动日程规划与定时任务引擎设计文档

> 日期：2026-12-19  
> 状态：待用户评审  
> 上游基线：`Mangi-11/Eta` 提交 `a4169ba` / `90d2191`（`agent/scheduler/` + `ScheduledTask*`）  
> 目标仓库：`bqj6666/EtaExpressive`（`EtaDatabase` v45，M3E UI，`docs/RULES.md` 规范）

## 1. 目标与边界

为 Eta 增加类似 DOT 的**主动日程规划与消息提醒**能力：

- **双轨主动节奏**：固定早间规划简报 + 晚间复盘预排 + 周期性动态心跳跟进（无值得关注变化时静默，不打扰）。
- **专属连续伴侣会话**：所有早晚简报、动态跟进和主动提醒统一落进固定会话 `companion_proactive_dot`（「日程伙伴」），同时推送通知 / 超级岛；点击通知或岛直达该会话继续对话。
- **高自主日历操作**：无人值守唤醒时允许读取系统日历、核心记忆与近期伴侣对话上下文，并可自动创建、修改、删除系统日历事件与提醒；每次对日历的实质改动必须在回复消息里逐条列明（标题、时间、动作、原因）。
- **不重复造轮子**：直接移植上游 `Mangi-11/Eta` 的 `agent/scheduler/` 引擎架构（单一主闹钟、Cron/周期排期、漏跑窗口、跨午夜免打扰、防重入、超时、连续失败熔断、私有 Memo、`on_change` 静默上报、常规对话管理工具）。
- **不改动 Room schema**：本仓 `EtaDatabase` 已是 v45 且启用 `exportSchema = true`；在「只写代码不编译」约束下不新增 Room 表，而是将 `ScheduledTaskRepository` 的底层替换为 `filesDir/scheduled_tasks/` 下的原子 JSON 文件存储。专属伴侣会话本身复用既有 Room `conversations` / `conversation_messages` 表（零 schema 变更）。

### 非目标（首版不做）

- 不引入 WorkManager 或其他新 Gradle 依赖。
- 不在本轮接入 `Loe159/Jean-Calcul-Assistant` 的 `NotificationAgendaPolicy`（可作为后续增强）。
- 不默认开启后台 GUI 自动化（`guiTools = false`，确保锁屏熄屏安全运行）。

## 2. 模块划分与文件清单

### 2.1 数据模型与原子 JSON 存储（适配上游）

| 文件 | 职责 |
|---|---|
| `data/model/ScheduledTaskModels.kt` | 移植上游枚举与模型：`ScheduledTaskTriggerKind`（`ONCE`/`DAILY`/`WEEKDAYS`/`WEEKLY`/`INTERVAL`/`CRON`）、`ScheduledTaskDeliveryMode`（`ALWAYS`/`ON_CHANGE`/`SILENT`）、`ScheduledTaskSessionMode`（`ISOLATED`/`DEDICATED`）、`ScheduledTaskMisfirePolicy`、`ScheduledTaskSchedule`、`ScheduledTaskQuietHours`、`ScheduledTaskCapabilities`、`ScheduledTaskRunStatus`、`ScheduledTaskTriggerSource`、`ScheduledTask`、`ScheduledTaskRun`。保留 `kotlinx.serialization` 注解。新增字段 `isProactivePreset: Boolean = false`、`presetKind: String = ""`（`morning_brief` / `evening_review` / `dynamic_heartbeat` / 空串）。 |
| `data/repository/ScheduledTaskRepository.kt` | 接口语义对齐上游 `ScheduledTaskRepository`，底层改为 `filesDir/scheduled_tasks/tasks.json` 与 `runs.json` 原子写入（写 `.tmp` → `renameTo`），进程内用 `Mutex` / `synchronized` 串行化。提供 CRUD、`dueTasks`、`nextEnabledTask`、`recordRunStarted`、`recordRunFinished`（含连续失败熔断计数与 `autoDisabledReason`）、`updateMemo`、`reconcileAfterRestartOrClockChange`、以及 `ensureProactivePresets`（幂等补建 3 个 DOT 预设，默认关闭，由用户显式开启）。 |

### 2.2 调度与执行引擎（移植上游 `agent/scheduler/`）

| 文件 | 职责 |
|---|---|
| `agent/scheduler/ScheduledTaskScheduleCalculator.kt` | 纯函数排期引擎，1:1 移植上游 5 字段 Cron、ONCE/DAILY/WEEKDAYS/WEEKLY/INTERVAL、跨午夜免打扰窗口、`evaluateMisfire` 漏跑策略。 |
| `agent/scheduler/ScheduledTaskAlarmScheduler.kt` | 单一主闹钟 `AlarmManager` 调度器（仅注册最近一个待触发点，避免 Doze `allow_while_idle_quota` 耗尽）；有精确闹钟权限走 `setExactAndAllowWhileIdle`，否则（或被撤销抛 `SecurityException`）平滑降级为 `setAndAllowWhileIdle`。 |
| `agent/scheduler/ScheduledTaskReceiver.kt` | `ScheduledTaskAlarmReceiver`（`exported="false"`，处理闹钟到期与「立即执行」快捷动作）+ `ScheduledTaskSystemReceiver`（处理 `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` / `TIME_CHANGED` / `TIMEZONE_CHANGED` / `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`，仅重算排期与重排闹钟，不在开机广播内强拉前台服务）。 |
| `agent/scheduler/ScheduledTaskRunContext.kt` | 封装受控运行上下文（任务元信息、触发源、交付模式、能力开关、Memo、高自主日历协议与 `companion_proactive_dot` 上下文说明）。通过 `AgentRuntimeWire.EntryHandoff(source = ETA_SCHEDULED_HANDOFF_SOURCE, payload = ...)` 传递，避免破坏性修改 `RunRequest` 的顶层 Bundle 字段。 |
| `agent/scheduler/ScheduledTaskRunReportRegistry.kt` | 进程内暂存本轮 `runId` 的 `scheduled_task_report` 上报结果（`deliver` / `no_change` + 摘要）。 |
| `agent/scheduler/ScheduledTaskToolCatalog.kt` | 声明 `scheduled_tasks`（常规对话管理：list/get/create/update/set_enabled/delete/run_now）、`scheduled_task_update_memo`（仅定时执行态下发）、`scheduled_task_report`（仅定时执行态下发）。 |
| `agent/scheduler/ScheduledTaskToolExecutor.kt` | 实现上述三类工具；创建/修改/启停/删除后同步调用 `ScheduledTaskAlarmScheduler.syncNextAlarm`。 |
| `agent/scheduler/ScheduledTaskRunner.kt` | 统一承接闹钟到期与手动试跑：单任务防重入、锁屏 GUI 守门、按需申请 `AgentExecutionService` 前台租约与有界 `WakeLock`、构造 `AgentRuntimeWire.RunRequest`（`DEDICATED` 模式加载固定会话最近 16 条 / 最多 8000 字符历史）、调用 `AgentRuntimeClient` 执行、把用户触发提示与模型最终回复落入 Room 既有会话表、硬超时守护、连续失败熔断（默认连续失败 3 次自动停用并告警）、提交运行记录并触发通知。 |
| `agent/scheduler/ScheduledTaskNotificationManager.kt` | 双渠道：`eta_scheduled_results`（常规结果）与 `eta_scheduled_alerts`（失败/熔断/待解锁 GUI 提醒）。常规结果优先走 `AgentCompletionNotifier.notifyIslandTerminal`（超级岛优先），未发出时落独立 `eta_scheduled_results` 横幅通知；两者点击均带 `AgentCompletionNotifier.EXTRA_CONVERSATION_ID` 直达对应会话（`DEDICATED` 即 `companion_proactive_dot`）。 |
| `agent/scheduler/ScheduledTaskHealthChecker.kt` | 检测通知权限、电池优化豁免、精确闹钟权限、后台运行健康状态，供 UI 页展示可操作提示。 |

### 2.3 DOT 主动规划层

| 文件 | 职责 |
|---|---|
| `agent/scheduler/ProactiveCompanion.kt` | 定义固定伴侣会话 ID `companion_proactive_dot`、默认标题「日程伙伴」、会话懒创建与历史窗口读取（复用现有 `EtaDatabase.conversationDao()`）、消息追加落库（同步刷新会话 `updatedAt` / 摘要）、以及 3 个内置 DOT 预设工厂与高自主日历 Prompt 模板：<br>1. **早间日程规划简报**（`DAILY 08:30`，`ALWAYS`，`DEDICATED`，`deviceReadTools=true`，`deviceActionTools=true`，`guiTools=false`）<br>2. **晚间复盘与明日预排**（`DAILY 21:30`，`ALWAYS`，`DEDICATED`，`deviceReadTools=true`，`deviceActionTools=true`，`guiTools=false`）<br>3. **动态心跳与跟进提醒**（`INTERVAL 120m`，`ON_CHANGE`，`DEDICATED`，免打扰 `23:00–07:30`，`deviceReadTools=true`，`deviceActionTools=true`，`guiTools=false`） |

### 2.4 与现有运行时和工具链的最小接线

- `agent/runtime/AgentRuntimeWire.kt`：新增常量 `ETA_SCHEDULED_HANDOFF_SOURCE = "eta_scheduled"`（不动既有 Bundle 结构）。
- `agent/runtime/AgentRuntimeRunExecutor.kt`：从 `request.handoff` 解析 `ScheduledTaskRunContext`（若存在），传给 `AgentModelClient` / `AgentPromptBuilder` / `AgentLocalTools`；当存在时按 `ScheduledTaskCapabilities` 收窄工具组（例如关闭 `guiTools` 时强制 `screenTools = false`），并放行 `scheduled_task_update_memo` / `scheduled_task_report`。
- `agent/model/AgentModelClient.kt`：`ModelConfig` 或 run 参数增加可选 `scheduledTaskContext: ScheduledTaskRunContext? = null`（或沿用现有 `dispatchTools` 同款布尔/上下文透传模式）。
- `agent/model/AgentToolCatalog.kt`：增加 `scheduledTasksManage: Boolean = true`（常规对话暴露 `scheduled_tasks`）与 `scheduledTaskRunTools: Boolean = false`（仅定时任务运行态下发 memo/report）。
- `agent/model/AgentPromptBuilder.kt`：定时运行态追加 `ScheduledTaskRunContext.buildSystemGuidance()` 系统提示段（含当前本地时间、触发原因、交付规则、Memo 内容、高自主日历改动说明协议）。
- `agent/tool/AgentLocalTools.kt`：转发 `scheduled_tasks`、`scheduled_task_update_memo`、`scheduled_task_report` 到 `ScheduledTaskToolExecutor`。
- `EtaApp.kt`：在后台初始化协程中调用 `ScheduledTaskAlarmScheduler.syncNextAlarm` / `reconcileAfterRestartOrClockChange(recomputeAllSchedules = false, rescheduleAlarm = true)` 与 `ScheduledTaskNotificationManager.ensureChannels`。
- `AndroidManifest.xml`：注册 `ScheduledTaskAlarmReceiver`（`exported="false"`）与 `ScheduledTaskSystemReceiver`（监听 `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` / `TIME_CHANGED` / `TIMEZONE_CHANGED` / `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`）。

### 2.5 M3E 界面与导航接线

严格遵循 `AGENTS.md` 与 `docs/RULES.md`（§2.5 官方 `shapes`、§2.15 `PreferenceIcon` + `SettingsIcons.of` + 同组全有图标、§2.16 行内副标题克制、§3.3 整屏子页独立路由）：

| 文件 | 职责 |
|---|---|
| `ui/navigation/AppRoute.kt` | 新增 `ScheduledTasks`、`ScheduledTaskDetail(val taskId: String)`、`ScheduledTaskEditor(val taskId: String? = null)`。 |
| `ui/navigation/AgentNavigator.kt` | 同步登记上述 3 个 `AppRoute.*::class`（满足 `test_app_route_entry_parity_contract.py`）。 |
| `ui/app/AgentAppRoot.kt` | 同步注册 `entry<AppRoute.ScheduledTasks>`、`entry<AppRoute.ScheduledTaskDetail>`、`entry<AppRoute.ScheduledTaskEditor>`。 |
| `ui/SettingsCatalog.kt`、`ui/SettingsIcons.kt`、`ui/SettingsScreen.kt` | 在「扩展」组新增 `SettingsKeys.SCHEDULED_TASKS`（「主动日程与定时任务」），图标统一走 `SettingsIcons.of(SettingsKeys.SCHEDULED_TASKS)`，并收录搜索关键词（满足 `test_settings_search_coverage_contract.py`）。 |
| `ui/screens/scheduled/ScheduledTasksScreen.kt` | M3E 主列表页：顶部后台健康状态提醒卡（权限/电池优化缺失时显示）、DOT 主动伴侣入口卡（一键直达「日程伙伴」会话 + 一键开启/关闭早晚简报与动态心跳）、自定义定时任务列表（开关/下次运行时间/最近结果/立即试跑）。 |
| `ui/screens/scheduled/ScheduledTaskDetailScreen.kt` | 任务详情控制中心：启停开关、立即试跑/取消、查看/清空 Memo、打开专属会话、最近运行时间线与失败原因、编辑与删除。 |
| `ui/screens/scheduled/ScheduledTaskEditorScreen.kt` | 新建/编辑页：名称、任务提示词、触发类型与时间/星期/间隔/Cron、免打扰时段、漏跑策略、交付方式（始终通知/仅变化/静默）、会话归属（固定/独立）、能力开关（含高自主日历读写说明与 GUI 默认关闭警告）。 |
| `ui/screens/scheduled/ScheduledTaskUiFormatting.kt` | 排期文案、状态与耗时格式化纯函数。 |
| `res/values/strings.xml`、`res/values-b+zh+Hans/strings.xml`（及项目既有 locales） | 补齐中文/英文字符串资源，遵守 §2.6 末尾标点规则。 |

## 3. 关键数据流与安全护栏

### 3.1 闹钟触发与后台执行流

```text
AlarmManager 单一主闹钟到点
  → ScheduledTaskAlarmReceiver.onReceive() [goAsync()]
  → ScheduledTaskRunner.onAlarmFired()
      → 扫描 dueTasks，逐个 evaluateMisfire()（含安静时段与漏跑窗口）
      → 立即 syncNextAlarm() 保证后续任务不丢
      → launchExecution()
          → 防重入检查 (activeByTaskId)
          → 锁屏 GUI 守门 (guiTools && locked → 跳过并发待解锁提醒)
          → 申请 AgentExecutionService 前台租约 + 有界 WakeLock
          → 读取 companion_proactive_dot 近期历史（DEDICATED 模式）
          → AgentRuntimeClient.run(request + ETA_SCHEDULED_HANDOFF_SOURCE)
          → 写入任务结果消息至 companion_proactive_dot（DEDICATED 模式）
          → ScheduledTaskRepository.recordRunFinished()（含失败计数与熔断）
          → 交付判定：ALWAYS 或 (ON_CHANGE && report=="deliver") → 超级岛优先/横幅兜底
          → 释放 WakeLock 与前台租约
```

### 3.2 高自主模式护栏

- **日历改动必须可审计**：系统提示强制要求模型在回复中逐条列出本次创建/修改/删除的日程（标题、时间、动作、原因）；删除前必须先用 `read_calendar_event` / `search_calendar_events` 核对 `event_id`，严禁未经依据批量删除。
- **不硬闯锁屏 GUI**：`guiTools` 默认 `false`；用户手动打开后，锁屏非手动触发会自动延期并提示解锁执行。
- **防失控与防骚扰**：
  - 单次运行硬超时（默认 300s，范围 30–1800s）；
  - 连续失败 3 次自动熔断停用并发送 `eta_scheduled_alerts` 高优先级告警；
  - 动态心跳默认 `ON_CHANGE` + 跨午夜免打扰 `23:00–07:30`；
  - 三个 DOT 预设默认不擅自偷跑 API，用户进入页面一键开启后立即排期。
- **全局开关仍为上限**：`ScheduledTaskCapabilities` 只能收窄能力，不能绕过用户在 Eta 设置里关闭的工具总开关。

## 4. 错误处理与恢复

- **JSON 存储损坏或半写**：全部写入走 `.tmp` 临时文件 + 原子替换；读取异常时记录警告日志并退回空列表，不阻塞启动。
- **精确闹钟权限缺失或运行时被撤销**：自动捕获 `SecurityException` 降级 `setAndAllowWhileIdle`，健康自检卡提示用户可按需授权。
- **无可用默认模型**：记录 `FAILED` 状态与明确错误摘要并走告警渠道通知，不重试空转。
- **进程被杀 / 设备重启 / 时区变更**：`ScheduledTaskSystemReceiver` 接收系统广播后调用 `reconcileAfterRestartOrClockChange`，将残留 `RUNNING` 记录结算为中断、按新时区重算 `nextRunAt` 并同步主闹钟。

## 5. 验证与测试策略

受仓库规则「**只需写代码，不要编译**」约束，本轮交付验证包括：

1. 新增纯函数单元测试 `app/src/test/kotlin/io/github/mangi/eta/agent/scheduler/ScheduledTaskScheduleCalculatorTest.kt`（移植并扩展覆盖 6 种触发类型、5 字段 Cron、跨午夜免打扰、漏跑策略与 DOT 预设校验）。
2. 运行 Python 契约测试套件：`python3 -m pytest app/src/test/python -q`（重点保证 `test_app_route_entry_parity_contract.py`、`test_settings_search_coverage_contract.py` 等全部通过）。
3. 静态审查：逐项核对 `AGENTS.md` / `docs/RULES.md`（按钮 `shapes`、`PreferenceIcon` + `SettingsIcons.of`、行内副标题、中文注释/KDoc、无未登记路由与缺失字符串资源）。
4. 明确列出需要用户在本地 Android Studio / Gradle 编译与真机验证的清单（如 `assembleRelease`、闹钟唤醒、超级岛跳转、日历真实写入与免打扰行为）。
