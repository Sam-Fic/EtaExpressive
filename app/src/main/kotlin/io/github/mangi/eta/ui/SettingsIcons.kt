package io.github.mangi.eta.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.Accessibility
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Handyman
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.ImageSearch
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Policy
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RemoveRedEye
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.Window
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * 设置行首图标的唯一出处。
 *
 * 背景：设置主页（`SettingsScreen` 的 `row(key = …)`）与设置搜索索引（`SettingsCatalog` 的
 * `SettingsEntry`）是两套结构与写法——主页是带状态的控件树，索引是可在不组合 Compose 的
 * 前提下枚举的纯数据。两者共享 `SettingsKeys` 常量，但图标曾经各写一份，已经出现过
 * 「主页换了、搜索页没换」的漂移（深度思考 / 记忆 / 系统增强 / 审查档位 / 审查引擎）。
 * 把 `key → ImageVector` 收在这里后，两处都只引用本表，物理上不可能再分叉。
 *
 * 仍然双写的只有 `title`（两处都从同一个 `R.string` 取，语义天然一致）、`group` 与显隐门控
 * （主页控制渲染、索引控制可搜索性）——真要单源需要把整行数据化，见 `docs/RULES.md` §2.15。
 *
 * 改图标只改这里；新增设置项时先加 `SettingsKeys` 常量，再在本表登记，最后在主页与索引各加一行。
 */
internal object SettingsIcons {

    /**
     * 取该设置项的行首图标。
     *
     * 未登记的键会直接抛错而不是回落到某个默认图标：漏登记只会在首次渲染时暴露一次，
     * 比悄悄显示一个语义错误的图标容易发现得多。
     */
    fun of(key: String): ImageVector = when (key) {
        SettingsKeys.ABOUT -> Icons.Rounded.Info
        SettingsKeys.ACCESSIBILITY_TOOLS -> Icons.Rounded.AccessibilityNew
        SettingsKeys.AGENT_TASK_PREFERENCE -> Icons.Rounded.DesktopWindows
        SettingsKeys.APPEARANCE -> Icons.Rounded.Palette
        SettingsKeys.ASSISTANTS -> Icons.Rounded.SmartToy
        SettingsKeys.AUXILIARY_VISION -> Icons.Rounded.RemoveRedEye
        SettingsKeys.CLEAR_LOGS -> Icons.Rounded.DeleteForever
        SettingsKeys.CONTEXT_COMPRESSION -> Icons.Rounded.Compress
        SettingsKeys.DATA_BACKUP -> Icons.Rounded.Backup
        SettingsKeys.DECISION_MODEL -> Icons.Rounded.Psychology
        SettingsKeys.DISPATCH_HOME -> Icons.Rounded.Home
        SettingsKeys.ENFORCE_ACCESSIBILITY -> Icons.Rounded.Accessibility
        SettingsKeys.ERROR_RECONNECT -> Icons.Rounded.Refresh
        SettingsKeys.EXPORT_LOGS -> Icons.Rounded.Share
        SettingsKeys.FILE_LOGGING -> Icons.Rounded.BugReport
        SettingsKeys.HAPTICS -> Icons.Rounded.Vibration
        SettingsKeys.LANGUAGE -> Icons.Rounded.Language
        SettingsKeys.LINUX_ENVIRONMENT -> Icons.Rounded.Terminal
        SettingsKeys.LIVE_ACTIVITY -> Icons.Rounded.NotificationsActive
        SettingsKeys.MCP_SERVERS -> Icons.Rounded.Router
        SettingsKeys.MCP_TOOL_EXPOSURE -> Icons.Rounded.Dns
        SettingsKeys.MEDIA_INDEX -> Icons.Rounded.ImageSearch
        SettingsKeys.MEMORY -> Icons.AutoMirrored.Rounded.Notes
        SettingsKeys.MIJIA_SETTINGS -> Icons.Rounded.Hub
        SettingsKeys.MOBILE_ACTIONS -> Icons.Rounded.TouchApp
        SettingsKeys.MODEL_PROVIDER -> Icons.Rounded.Memory
        SettingsKeys.OVERLAY_PERMISSION -> Icons.Rounded.Window
        SettingsKeys.PERMISSION_HEALTH -> Icons.Rounded.HealthAndSafety
        SettingsKeys.PICKUP_CODES -> Icons.AutoMirrored.Rounded.ReceiptLong
        SettingsKeys.REMOTE_AGENTS -> Icons.Rounded.Lan
        SettingsKeys.SCHEDULED_TASKS -> Icons.Rounded.Schedule
        SettingsKeys.SKILLS -> Icons.Rounded.Extension
        // 子代理沿用历史别名 SubAgents（其值就是 AccountTree）：直接取官方图标，别名不再参与。
        SettingsKeys.SUB_AGENTS -> Icons.Rounded.AccountTree
        SettingsKeys.SYSTEM_ENHANCE -> Icons.Rounded.Bolt
        SettingsKeys.SYSTEM_TAKEOVER -> Icons.Rounded.PowerSettingsNew
        SettingsKeys.THINKING_EFFORT -> Icons.Rounded.Tune
        SettingsKeys.TITLE_MODEL -> Icons.Rounded.AutoAwesome
        // 翻译模型与浮窗「翻译屏幕」预设同用官方 Translate 图标，语义一致。
        SettingsKeys.TRANSLATE_MODEL -> Icons.Rounded.Translate
        SettingsKeys.TOOLS -> Icons.Rounded.Dashboard
        SettingsKeys.TOOL_CONFIRM_DANGEROUS -> Icons.Rounded.Security
        SettingsKeys.TOOL_LOADING_MODE -> Icons.Rounded.Layers
        SettingsKeys.TOOL_RECIPES -> Icons.Rounded.Handyman
        SettingsKeys.TOOL_REVIEW_ENGINE -> Icons.Rounded.Policy
        SettingsKeys.TOOL_REVIEW_TIMEOUT -> Icons.Rounded.Timer
        SettingsKeys.TOOL_SHELL -> Icons.Rounded.Code
        SettingsKeys.TOOL_SUBAGENT -> Icons.Rounded.Groups
        SettingsKeys.TRASH_RETENTION -> Icons.Rounded.DeleteSweep
        SettingsKeys.TRADITIONAL_OCR -> Icons.Rounded.DocumentScanner
        SettingsKeys.USAGE_STATS -> Icons.Rounded.BarChart
        SettingsKeys.VOICE -> Icons.Rounded.RecordVoiceOver
        SettingsKeys.WEB_TOOLS_SETTINGS -> Icons.Rounded.TravelExplore
        SettingsKeys.WORKSPACE -> Icons.Rounded.Folder
        else -> error("设置行图标未在 SettingsIcons.of 登记：$key")
    }
}
