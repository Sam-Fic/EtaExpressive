package io.github.mangi.eta.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.R
import io.github.mangi.eta.data.repository.AppUpdateRepository
import io.github.mangi.eta.ui.navigation.AppRoute

/**
 * 设置项锚点键。
 *
 * 主页每一行用 [row] 的 `key` 登记自己在列表里的位置，搜索索引在这里取同一个键：
 * 搜索命中没有子页的行（开关 / 选择器 / 一次性动作）时回到主页并滚到这一行。
 * 两侧共用常量，改一处即可，不会像分开硬编码那样悄悄对不上。
 */
internal object SettingsKeys {
    // LLM 提供商
    const val MODEL_PROVIDER = "model_provider"
    const val MOBILE_ACTIONS = "mobile_actions"
    const val TRADITIONAL_OCR = "traditional_ocr"

    // 模型功能
    const val CONTEXT_COMPRESSION = "context_compression"
    const val DECISION_MODEL = "decision_model"
    const val AUXILIARY_VISION = "auxiliary_vision"
    const val TITLE_MODEL = "title_model"
    const val TRANSLATE_MODEL = "translate_model"
    const val ERROR_RECONNECT = "error_reconnect"
    const val WEB_TOOLS_SETTINGS = "web_tools_settings"
    const val MIJIA_SETTINGS = "mijia_settings"
    const val THINKING_EFFORT = "thinking_effort"

    // 扩展
    const val ASSISTANTS = "assistants"
    const val MEMORY = "memory"
    const val SKILLS = "skills"
    const val MCP_SERVERS = "mcp_servers"
    const val TOOL_RECIPES = "tool_recipes"
    const val SUB_AGENTS = "sub_agents"
    const val REMOTE_AGENTS = "remote_agents"
    const val PICKUP_CODES = "pickup_codes"
    const val SCHEDULED_TASKS = "scheduled_tasks"

    // 通用
    const val DISPATCH_HOME = "dispatch_home"
    const val VOICE = "voice"
    const val APPEARANCE = "appearance"
    const val LANGUAGE = "language"
    const val USAGE_STATS = "usage_stats"
    const val DATA_BACKUP = "data_backup"
    const val TRASH_RETENTION = "trash_retention"
    const val HAPTICS = "haptics"

    // Agent 工具能力
    const val TOOLS = "tools"
    const val AGENT_TASK_PREFERENCE = "agent_task_preference"
    const val TOOL_SHELL = "tool_shell"
    const val TOOL_CONFIRM_DANGEROUS = "tool_confirm_dangerous"
    const val TOOL_LOADING_MODE = "tool_loading_mode"
    const val MCP_TOOL_EXPOSURE = "mcp_tool_exposure"
    const val TOOL_REVIEW_ENGINE = "tool_review_engine"
    const val TOOL_REVIEW_TIMEOUT = "tool_review_timeout"
    const val TOOL_SUBAGENT = "tool_subagent"
    const val MEDIA_INDEX = "media_index"

    // 运行环境
    const val LINUX_ENVIRONMENT = "linux_environment"
    const val WORKSPACE = "workspace"
    const val LIVE_ACTIVITY = "live_activity"

    // 系统助手接管
    const val SYSTEM_TAKEOVER = "system_takeover"

    // 诊断
    const val FILE_LOGGING = "file_logging"
    const val EXPORT_LOGS = "export_logs"
    const val CLEAR_LOGS = "clear_logs"

    // 权限
    const val PERMISSION_HEALTH = "permission_health"
    const val SYSTEM_ENHANCE = "system_enhance"
    const val ENFORCE_ACCESSIBILITY = "enforce_accessibility"
    const val OVERLAY_PERMISSION = "overlay_permission"
    const val ACCESSIBILITY_TOOLS = "accessibility_tools"

    // 关于
    const val ABOUT = "about"
}

/** 设置项的跳转目标。 */
internal sealed interface SettingsDestination {
    /** 有自己的子页，直接进栈。 */
    data class Route(val route: AppRoute) : SettingsDestination

    /** 系统「悬浮窗权限」页。 */
    data object OverlayPermission : SettingsDestination

    /** 系统「无障碍」设置页。 */
    data object AccessibilitySettings : SettingsDestination

    /**
     * 行内控件：开关 / 选择器 / 一次性动作，没有可跳转的子页。
     * 命中后回到设置主页并滚动聚焦到这一行。
     */
    data object Inline : SettingsDestination
}

/**
 * 设置项条目：设置搜索索引里的一行。
 *
 * 与主页**共享的只有两样**：[SettingsKeys] 常量（定位回主页哪一行）与 [SettingsIcons]
 * 图标映射（保证两边图标一致）。`summary` / `group` / `destination` 只有索引侧需要，
 * 主页的行内容由自己的控件决定。
 *
 * [keywords] 是同义词 / 别名 / 拼音表，只参与匹配、不显示——让「TTS」能搜到「语音」、
 * 「震动」能搜到「触感」。中英混排一份即可：两边用户各取所需，不必走 string resource
 * 的多语言分流。
 */
internal data class SettingsEntry(
    val key: String,
    val title: String,
    val summary: String?,
    val keywords: String,
    val icon: ImageVector,
    val group: String,
    val destination: SettingsDestination,
    /** 破坏性设置项（清理、清除、删除、移除、重置等）：搜索结果的标题与图标取官方 `error` 角色色。 */
    val destructive: Boolean = false,
)

/**
 * 设置项总表：给设置搜索用的纯数据索引，顺序与主页分组逐行一致。
 *
 * 主页**不**消费本表：主页每行是带状态的控件树（开关读 prefs、下拉持有菜单状态、还有
 * `ToolReviewModeRow` 这类定制 wrapper），没法从数据列表直接还原，所以两边仍是各写一行、
 * 靠 [SettingsKeys] 常量对齐。**行首图标是唯一被收编的部分**——统一走
 * [SettingsIcons.of]，主页与索引都只引用映射表，不会再出现「主页换了、搜索页没换」的漂移
 * （历史上漂移过 5 次，由 `DesignSystemRulesTest` 的 R8 兜底）。
 *
 * 新增设置项：先在 [SettingsKeys] 登记常量 → 在 [SettingsIcons] 登记图标 → 本表加一条
 * → 主页对应分组加一行。`title` 两处都取同一个 `R.string`，语义天然一致；`group` 与显隐
 * 门控仍两处各写，改门控时记得两边同步（搜索命中一个渲染不出来的行会跳空）。
 */
@Composable
internal fun settingsCatalog(): List<SettingsEntry> {
    val groupLlmProviders = stringResource(R.string.settings_llm_providers)
    val groupModelFeatures = stringResource(R.string.settings_model_features)
    val groupContextExtensions = stringResource(R.string.settings_context_extensions)
    val groupGeneral = stringResource(R.string.settings_general)
    val groupToolCapabilities = stringResource(R.string.settings_tool_capabilities)
    val groupRuntimeEnvironment = stringResource(R.string.settings_runtime_environment)
    val groupSystemTakeover = stringResource(R.string.settings_system_takeover)
    val groupDiagnostics = stringResource(R.string.settings_diagnostics)
    val groupPermissions = stringResource(R.string.ui_permissions_560165)
    val groupAbout = stringResource(R.string.ui_about_bed172)
    return buildList {
        // ── 模型提供商 ──────────────────────────────────────────
        add(
            SettingsEntry(
                key = SettingsKeys.MODEL_PROVIDER,
                title = stringResource(R.string.ui_model_provider_e8c7f5),
                summary = null,
                keywords = "provider model api key 供应商 大模型 接口 密钥 选模型 提供商 openai anthropic",
                icon = SettingsIcons.of(SettingsKeys.MODEL_PROVIDER),
                group = groupLlmProviders,
                destination = SettingsDestination.Route(AppRoute.ModelProviders),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.MOBILE_ACTIONS,
                title = stringResource(R.string.mobile_actions_settings_title),
                summary = null,
                keywords = "mobile actions 端侧 动作 模型 设备操作 手机操作 ui 自动化 点击 滑动 gui agent",
                icon = SettingsIcons.of(SettingsKeys.MOBILE_ACTIONS),
                group = groupLlmProviders,
                destination = SettingsDestination.Route(AppRoute.MobileActionsSettings),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.TRADITIONAL_OCR,
                title = stringResource(R.string.traditional_ocr_title),
                summary = stringResource(R.string.traditional_ocr_home_summary),
                keywords = "ocr 端侧ocr 本地ocr 文字识别 识屏 取码 翻译 离线 paddle pp-ocr 端侧",
                icon = SettingsIcons.of(SettingsKeys.TRADITIONAL_OCR),
                group = groupLlmProviders,
                destination = SettingsDestination.Route(AppRoute.TraditionalOcrSettings),
            ),
        )

        // ── 模型功能 ────────────────────────────────────────────
        add(
            SettingsEntry(
                key = SettingsKeys.CONTEXT_COMPRESSION,
                title = stringResource(R.string.route_context_compression),
                summary = null,
                keywords = "context compression 上下文 压缩 总结 token 长对话 裁剪",
                icon = SettingsIcons.of(SettingsKeys.CONTEXT_COMPRESSION),
                group = groupModelFeatures,
                destination = SettingsDestination.Route(AppRoute.ContextCompression),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.DECISION_MODEL,
                title = stringResource(R.string.route_decision_model),
                summary = null,
                keywords = "decision model routing 判断模型 工具组 路由 systemone 影子模式",
                icon = SettingsIcons.of(SettingsKeys.DECISION_MODEL),
                group = groupModelFeatures,
                destination = SettingsDestination.Route(AppRoute.DecisionModel),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.AUXILIARY_VISION,
                title = stringResource(R.string.auxiliary_vision_title),
                summary = null,
                keywords = "vision 视觉 看图 识图 图片理解 多模态 vlm 截图识别",
                icon = SettingsIcons.of(SettingsKeys.AUXILIARY_VISION),
                group = groupModelFeatures,
                destination = SettingsDestination.Route(AppRoute.AuxiliaryVision),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.TITLE_MODEL,
                title = stringResource(R.string.title_model_title),
                summary = null,
                keywords = "title 标题 命名 会话名 自动起名 摘要模型",
                icon = SettingsIcons.of(SettingsKeys.TITLE_MODEL),
                group = groupModelFeatures,
                destination = SettingsDestination.Route(AppRoute.TitleModel),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.TRANSLATE_MODEL,
                title = stringResource(R.string.translate_model_title),
                summary = null,
                keywords = "translate translation 翻译 译 译文 多语言 屏幕翻译 划词 图片识别 转写 视觉 ocr index-translate bilibili",
                icon = SettingsIcons.of(SettingsKeys.TRANSLATE_MODEL),
                group = groupModelFeatures,
                destination = SettingsDestination.Route(AppRoute.TranslateModel),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.ERROR_RECONNECT,
                title = stringResource(R.string.error_reconnect_title),
                summary = null,
                keywords = "error retry reconnect 报错 失败 重试 重连 超时 断线",
                icon = SettingsIcons.of(SettingsKeys.ERROR_RECONNECT),
                group = groupModelFeatures,
                destination = SettingsDestination.Route(AppRoute.ErrorReconnectSettings),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.WEB_TOOLS_SETTINGS,
                title = stringResource(R.string.web_tools_settings_title),
                summary = stringResource(R.string.tool_web_search_description),
                keywords = "web search browse 联网 搜索 网页 抓取 读取 浏览器 搜索引擎",
                icon = SettingsIcons.of(SettingsKeys.WEB_TOOLS_SETTINGS),
                group = groupModelFeatures,
                destination = SettingsDestination.Route(AppRoute.WebToolsSettings),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.THINKING_EFFORT,
                title = stringResource(R.string.settings_default_reasoning_effort),
                summary = null,
                // 开启推理与深度已在同一行：搜索词同时覆盖两种表述。
                keywords = "thinking reasoning effort 深度思考 推理 思维链 新草稿 默认 最小 低 中 高 超高 极高 关闭",
                icon = SettingsIcons.of(SettingsKeys.THINKING_EFFORT),
                group = groupModelFeatures,
                destination = SettingsDestination.Inline,
            ),
        )

        // ── 扩展 ────────────────────────────────────────────────
        add(
            SettingsEntry(
                key = SettingsKeys.ASSISTANTS,
                title = stringResource(R.string.settings_assistants),
                summary = null,
                keywords = "assistant 助手 人设 角色 提示词 prompt 人格 分身",
                icon = SettingsIcons.of(SettingsKeys.ASSISTANTS),
                group = groupContextExtensions,
                destination = SettingsDestination.Route(AppRoute.Assistants()),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.MEMORY,
                title = stringResource(R.string.ui_memory_b55ff5),
                summary = null,
                keywords = "memory 记忆 MEMORY.md 长期记忆 记住 遗忘",
                // 与设置主页同一行保持一致：记忆库是笔记（Notes）语义。
                icon = SettingsIcons.of(SettingsKeys.MEMORY),
                group = groupContextExtensions,
                destination = SettingsDestination.Route(AppRoute.Memory),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.SKILLS,
                title = stringResource(R.string.route_skills),
                summary = null,
                keywords = "skill skills 技能 插件 能力包 工作流",
                icon = SettingsIcons.of(SettingsKeys.SKILLS),
                group = groupContextExtensions,
                destination = SettingsDestination.Route(AppRoute.Skills),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.MCP_SERVERS,
                title = stringResource(R.string.route_mcp_servers),
                summary = null,
                keywords = "mcp server 服务器 工具协议 外部工具 model context protocol",
                icon = SettingsIcons.of(SettingsKeys.MCP_SERVERS),
                group = groupContextExtensions,
                destination = SettingsDestination.Route(AppRoute.McpServers),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.TOOL_RECIPES,
                title = stringResource(R.string.settings_tool_recipes),
                summary = null,
                keywords = "recipe recipes 配方 自建工具 自定义工具 模型写工具 审计",
                icon = SettingsIcons.of(SettingsKeys.TOOL_RECIPES),
                group = groupContextExtensions,
                destination = SettingsDestination.Route(AppRoute.ToolRecipes),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.MIJIA_SETTINGS,
                title = stringResource(R.string.mijia_title),
                summary = stringResource(R.string.mijia_entry_summary),
                keywords = "mijia mi home 米家 小米 智能家居 设备 灯 空调 开关 控制小米",
                icon = SettingsIcons.of(SettingsKeys.MIJIA_SETTINGS),
                group = groupContextExtensions,
                destination = SettingsDestination.Route(AppRoute.MijiaSettings),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.SUB_AGENTS,
                title = stringResource(R.string.settings_subagent_title),
                summary = stringResource(R.string.settings_subagent_entry_summary),
                keywords = "subagent sub agent 子代理 子助手 分身 并行 委派",
                icon = SettingsIcons.of(SettingsKeys.SUB_AGENTS),
                group = groupContextExtensions,
                destination = SettingsDestination.Route(AppRoute.SubAgents),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.REMOTE_AGENTS,
                title = stringResource(R.string.route_remote_agents),
                summary = null,
                keywords = "remote agent 远程 远端 智能体 智慧体 局域网 lan pi opencode 电脑 同步 远程对话 远程控制 webui",
                icon = SettingsIcons.of(SettingsKeys.REMOTE_AGENTS),
                group = groupContextExtensions,
                destination = SettingsDestination.Route(AppRoute.RemoteAgents),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.PICKUP_CODES,
                title = stringResource(R.string.settings_pickup_codes_title),
                summary = null,
                keywords = "pickup code 取码 取餐码 取件码 取货码 提货码 快递 外卖 拾取 提醒",
                icon = SettingsIcons.of(SettingsKeys.PICKUP_CODES),
                group = groupContextExtensions,
                destination = SettingsDestination.Route(AppRoute.PickupCodes),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.SCHEDULED_TASKS,
                title = stringResource(R.string.settings_scheduled_tasks_title),
                summary = null,
                keywords = "scheduled proactive dot 定时 主动 日程 伙伴 早报 晚报 心跳 提醒 简报 规划 cron",
                icon = SettingsIcons.of(SettingsKeys.SCHEDULED_TASKS),
                group = groupContextExtensions,
                destination = SettingsDestination.Route(AppRoute.ScheduledTasks),
            ),
        )

        // ── 通用 ────────────────────────────────────────────────
        add(
            SettingsEntry(
                key = SettingsKeys.DISPATCH_HOME,
                title = stringResource(R.string.settings_dispatch_home_title),
                summary = null,
                keywords = "调度台 dispatch console 主页 首页 home 新建对话 新建会话 普通模式 冷启动 复位 落地 启动 会话池",
                icon = SettingsIcons.of(SettingsKeys.DISPATCH_HOME),
                group = groupGeneral,
                destination = SettingsDestination.Inline,
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.VOICE,
                title = stringResource(R.string.voice_title),
                summary = null,
                keywords = "voice tts asr 语音 语音合成 语音识别 朗读 播报 音色 唤醒 识别 豆包 doubao mimo 语音对话 语速 离线包",
                icon = SettingsIcons.of(SettingsKeys.VOICE),
                group = groupGeneral,
                destination = SettingsDestination.Route(AppRoute.VoiceSettings),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.APPEARANCE,
                title = stringResource(R.string.appearance_title),
                summary = null,
                // 语言已收进外观页：搜索词同时覆盖两种表述（语言 / 中文 / 英文 …）。
                keywords = "appearance theme 外观 主题 深色 暗色 夜间 浅色 配色 动态取色 壁纸 language locale 语言 中文 英文 繁体 多语言 国际化 i18n 耗时 用时 时长 duration elapsed",
                icon = SettingsIcons.of(SettingsKeys.APPEARANCE),
                group = groupGeneral,
                destination = SettingsDestination.Route(AppRoute.AppearanceSettings),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.USAGE_STATS,
                title = stringResource(R.string.stats_page_title),
                summary = null,
                keywords = "usage stats 用量 统计 消耗 token 花费 计费 额度",
                icon = SettingsIcons.of(SettingsKeys.USAGE_STATS),
                group = groupGeneral,
                destination = SettingsDestination.Route(AppRoute.UsageStats),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.DATA_BACKUP,
                title = stringResource(R.string.data_backup_title),
                summary = null,
                keywords = "backup restore 备份 恢复 导出 导入 迁移 数据",
                icon = SettingsIcons.of(SettingsKeys.DATA_BACKUP),
                group = groupGeneral,
                destination = SettingsDestination.Route(AppRoute.DataBackup),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.TRASH_RETENTION,
                title = stringResource(R.string.settings_trash_retention_title),
                summary = null,
                keywords = "trash retention 回收站 保留 留存 天数 自动清理 软删除",
                icon = SettingsIcons.of(SettingsKeys.TRASH_RETENTION),
                group = groupGeneral,
                destination = SettingsDestination.Inline,
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.HAPTICS,
                title = stringResource(R.string.haptics_list),
                summary = null,
                keywords = "haptics vibration 震动 触感 反馈 马达 振动",
                icon = SettingsIcons.of(SettingsKeys.HAPTICS),
                group = groupGeneral,
                destination = SettingsDestination.Route(AppRoute.Haptics),
            ),
        )

        // ── Agent 工具能力 ──────────────────────────────────────
        add(
            SettingsEntry(
                key = SettingsKeys.TOOLS,
                title = stringResource(R.string.settings_tools_list),
                summary = null,
                // 分组开关搬进工具能力页后，这里要接住原来的搜索词：用户搜「设备控制」
                // 「日历」「命令执行」仍然是找这页，落到同一个入口比散落 9 条结果更好用。
                keywords = "tools 工具 清单 列表 开关 能力 权限 启用 停用 " +
                    "基础交互 屏幕 网页 浏览器 终端 命令执行 shell 设备控制 个人数据 " +
                    "扩展 日历 日程 通讯录 媒体搜索",
                icon = SettingsIcons.of(SettingsKeys.TOOLS),
                group = groupToolCapabilities,
                destination = SettingsDestination.Route(AppRoute.Tools),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.TOOL_CONFIRM_DANGEROUS,
                title = stringResource(R.string.settings_tool_review_mode),
                summary = null,
                keywords = "dangerous confirm 危险 高危 确认 审查 只读 标准 智能审查 完全放行 不审查 安全 拦截 review permission unrestricted",
                // 与设置主页 ToolReviewModeRow 同一个图标（Security），搜索命中后不会出现两套符号。
                icon = SettingsIcons.of(SettingsKeys.TOOL_CONFIRM_DANGEROUS),
                group = groupToolCapabilities,
                destination = SettingsDestination.Inline,
            ),
        )
        // 智能审查档专属：非智能档时主页不渲染这两行，搜索也不该命中不存在的锚点。
        if (Prefs.toolReviewMode() == Prefs.Keys.TOOL_REVIEW_MODE_SMART) {
            add(
                SettingsEntry(
                    key = SettingsKeys.TOOL_REVIEW_ENGINE,
                    title = stringResource(R.string.settings_tool_review_engine_title),
                    summary = stringResource(R.string.settings_tool_review_engine_summary),
                    keywords = "smart review 智能审查 LLM 决策模型 decision 引擎 engine 模型审查 逐次判定",
                    // 与主页 ToolReviewEngineRow 一致（Policy）；Psychology 归「决策模型」入口。
                    icon = SettingsIcons.of(SettingsKeys.TOOL_REVIEW_ENGINE),
                    group = groupToolCapabilities,
                    destination = SettingsDestination.Inline,
                ),
            )
            add(
                SettingsEntry(
                    key = SettingsKeys.TOOL_REVIEW_TIMEOUT,
                    title = stringResource(R.string.settings_tool_review_timeout_title),
                    summary = stringResource(R.string.settings_tool_review_engine_summary),
                    keywords = "review timeout 审查 超时 超时时间 模型调用 秒",
                    icon = SettingsIcons.of(SettingsKeys.TOOL_REVIEW_TIMEOUT),
                    group = groupToolCapabilities,
                    destination = SettingsDestination.Inline,
                ),
            )
        }
        add(
            SettingsEntry(
                key = SettingsKeys.TOOL_LOADING_MODE,
                title = stringResource(R.string.tools_loading_mode_title),
                summary = stringResource(R.string.tools_loading_mode_summary),
                keywords = "progressive 渐进 工具加载 tools_search tools_use_group 按需加载 按工具 按组 关闭 延迟 搜索 转发 缓存",
                icon = SettingsIcons.of(SettingsKeys.TOOL_LOADING_MODE),
                group = groupToolCapabilities,
                destination = SettingsDestination.Inline,
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.MCP_TOOL_EXPOSURE,
                title = stringResource(R.string.tools_mcp_deferred_title),
                summary = null,
                keywords = "mcp 按需 延迟 deferred 常驻 全量 schema 服务器 server",
                icon = SettingsIcons.of(SettingsKeys.MCP_TOOL_EXPOSURE),
                group = groupToolCapabilities,
                destination = SettingsDestination.Inline,
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.TOOL_SHELL,
                title = stringResource(R.string.settings_shell_tools),
                summary = null,
                keywords = "shell command 命令 执行 终端 run_command terminal 安全",
                icon = SettingsIcons.of(SettingsKeys.TOOL_SHELL),
                group = groupToolCapabilities,
                destination = SettingsDestination.Inline,
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.TOOL_SUBAGENT,
                title = stringResource(R.string.settings_subagent_tools),
                summary = null,
                keywords = "subagent 子代理工具 委派 并行 分身工具",
                icon = SettingsIcons.of(SettingsKeys.TOOL_SUBAGENT),
                group = groupToolCapabilities,
                destination = SettingsDestination.Inline,
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.MEDIA_INDEX,
                title = stringResource(R.string.media_settings_entry_title),
                summary = null,
                keywords = "media index 媒体 索引 语义 嵌入 embedding 相册 扫描 本地检索 向量",
                // 与设置主页的入口行保持一致：媒体索引取 ImageSearch，TravelExplore 归网页工具。
                icon = SettingsIcons.of(SettingsKeys.MEDIA_INDEX),
                group = groupToolCapabilities,
                destination = SettingsDestination.Route(AppRoute.MediaIndexSettings),
            ),
        )

        // ── 运行环境 ────────────────────────────────────────────
        add(
            SettingsEntry(
                key = SettingsKeys.AGENT_TASK_PREFERENCE,
                title = stringResource(R.string.agent_task_surface_title),
                summary = null,
                keywords = "task execution surface 执行位置 前台 后台 虚拟屏 副屏 实时画面 任务",
                icon = SettingsIcons.of(SettingsKeys.AGENT_TASK_PREFERENCE),
                group = groupRuntimeEnvironment,
                destination = SettingsDestination.Route(AppRoute.AgentTaskPreference),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.LINUX_ENVIRONMENT,
                title = stringResource(R.string.ui_linux_tool_environment_314d22),
                summary = null,
                keywords = "linux 环境 容器 proot 发行版 debian ubuntu 安装 卸载",
                icon = SettingsIcons.of(SettingsKeys.LINUX_ENVIRONMENT),
                group = groupRuntimeEnvironment,
                destination = SettingsDestination.Route(AppRoute.LinuxEnvironment),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.WORKSPACE,
                title = stringResource(R.string.capability_workspace),
                summary = null,
                keywords = "workspace 工作区 目录 文件夹 文件 沙箱 路径",
                icon = SettingsIcons.of(SettingsKeys.WORKSPACE),
                group = groupRuntimeEnvironment,
                destination = SettingsDestination.Route(AppRoute.Workspace),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.LIVE_ACTIVITY,
                title = stringResource(R.string.live_activity_settings_title),
                summary = null,
                keywords = "live activity island 灵动岛 流体云 超级岛 实时活动 状态栏 通知 完成横幅 Shizuku 焦点通知 白名单 绕过 小米服务框架",
                icon = SettingsIcons.of(SettingsKeys.LIVE_ACTIVITY),
                group = groupRuntimeEnvironment,
                destination = SettingsDestination.Route(AppRoute.LiveActivitySettings),
            ),
        )

        // ── 系统助手接管 ────────────────────────────────────────
        add(
            SettingsEntry(
                key = SettingsKeys.SYSTEM_TAKEOVER,
                title = stringResource(R.string.ui_system_assistant_takes_over_f46043),
                summary = null,
                keywords = "assistant takeover 接管 系统助手 默认助手 gemini 厂商兼容 电源键 长按 一圈即搜 侧键",
                icon = SettingsIcons.of(SettingsKeys.SYSTEM_TAKEOVER),
                group = groupSystemTakeover,
                destination = SettingsDestination.Route(AppRoute.SystemTakeover),
            ),
        )

        // ── 诊断 ────────────────────────────────────────────────
        add(
            SettingsEntry(
                key = SettingsKeys.FILE_LOGGING,
                title = stringResource(R.string.settings_file_logging),
                summary = null,
                keywords = "log logging 日志 诊断 记录 调试 debug 排查",
                icon = SettingsIcons.of(SettingsKeys.FILE_LOGGING),
                group = groupDiagnostics,
                destination = SettingsDestination.Inline,
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.EXPORT_LOGS,
                title = stringResource(R.string.settings_export_logs),
                summary = null,
                keywords = "export 导出 日志 zip 分享 保存 反馈",
                icon = SettingsIcons.of(SettingsKeys.EXPORT_LOGS),
                group = groupDiagnostics,
                destination = SettingsDestination.Inline,
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.CLEAR_LOGS,
                title = stringResource(R.string.settings_clear_logs),
                summary = null,
                keywords = "clear 清除 清空 删除 日志",
                // 「一次性清空」用 DeleteForever；DeleteSweep 归「回收站留存」的定期清扫。
                icon = SettingsIcons.of(SettingsKeys.CLEAR_LOGS),
                group = groupDiagnostics,
                destination = SettingsDestination.Inline,
                destructive = true,
            ),
        )

        // ── 权限 ────────────────────────────────────────────────
        add(
            SettingsEntry(
                key = SettingsKeys.PERMISSION_HEALTH,
                title = stringResource(R.string.ui_permission_health_3048bb),
                summary = null,
                keywords = "permission 权限 检查 健康 授权 缺失",
                icon = SettingsIcons.of(SettingsKeys.PERMISSION_HEALTH),
                group = groupPermissions,
                destination = SettingsDestination.Route(AppRoute.Permissions),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.SYSTEM_ENHANCE,
                title = stringResource(R.string.capability_enhancements),
                summary = null,
                keywords = "root enhance 增强 系统增强 lsposed 框架 hook 隐藏 指纹",
                icon = SettingsIcons.of(SettingsKeys.SYSTEM_ENHANCE),
                group = groupPermissions,
                destination = SettingsDestination.Route(AppRoute.SystemEnhance),
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.ENFORCE_ACCESSIBILITY,
                title = stringResource(R.string.ui_enforce_accessibility_55e838),
                summary = null,
                keywords = "accessibility 无障碍 保活 强制 常驻 服务 被杀 自启",
                icon = SettingsIcons.of(SettingsKeys.ENFORCE_ACCESSIBILITY),
                group = groupPermissions,
                destination = SettingsDestination.Inline,
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.OVERLAY_PERMISSION,
                title = stringResource(R.string.ui_floating_window_permissions_076b77),
                summary = null,
                keywords = "overlay 悬浮窗 权限 弹窗 上层显示 系统弹窗",
                // 悬浮窗是「窗口」语义；Layers 归渐进加载。
                icon = SettingsIcons.of(SettingsKeys.OVERLAY_PERMISSION),
                group = groupPermissions,
                destination = SettingsDestination.OverlayPermission,
            ),
        )
        add(
            SettingsEntry(
                key = SettingsKeys.ACCESSIBILITY_TOOLS,
                title = stringResource(R.string.ui_accessibility_enhancement_tools_8fd257),
                summary = null,
                keywords = "accessibility 无障碍 增强工具 系统设置 服务 开关",
                icon = SettingsIcons.of(SettingsKeys.ACCESSIBILITY_TOOLS),
                group = groupPermissions,
                destination = SettingsDestination.AccessibilitySettings,
            ),
        )

        // ── 关于（固定收尾，保持整页最后一组）─────────────────────────
        // 与主页「关于」行同一份文案：分组标题已经是「关于」，行标题再用同一资源的话，
        // 搜索结果的「摘要 · 分组」拼接会把「关于」渲染两遍。
        val context = LocalContext.current
        val versionName = remember { AppUpdateRepository.currentVersionName(context) }
        add(
            SettingsEntry(
                key = SettingsKeys.ABOUT,
                title = stringResource(R.string.app_name),
                summary = stringResource(
                    R.string.update_current_version,
                    versionName.ifBlank { stringResource(R.string.update_unknown_version) },
                ),
                keywords = "about 关于 版本 更新 开源 许可 license 作者 github 检查更新",
                icon = SettingsIcons.of(SettingsKeys.ABOUT),
                group = groupAbout,
                destination = SettingsDestination.Route(AppRoute.About),
            ),
        )
    }
}
