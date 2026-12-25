package io.github.mangi.eta.ui.screens.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.RootRequirement
import io.github.mangi.eta.ui.components.PreferenceIcon
import io.github.mangi.eta.agent.tool.ToolPresentation
import io.github.mangi.eta.ui.adaptive.EtaDimens
import io.github.mangi.eta.ui.adaptive.EtaSegmentedRow
import io.github.mangi.eta.ui.adaptive.EtaSwitch
import io.github.mangi.eta.ui.haptics.TouchHaptics
import io.github.mangi.eta.ui.model.AgentToolsAction
import io.github.mangi.eta.ui.model.ToolItemUi
import io.github.mangi.eta.ui.model.actualToolName
import io.github.mangi.eta.ui.model.toolCardAction
import io.github.mangi.eta.ui.model.toolCardRequirement
import androidx.compose.material3.Text as M3Text

/**
 * 工具列表的分段行（Material 3）：KernelSU `SegmentedListItem` 式条目——
 * 前导工具图标、标题、完整摘要与能力要求说明，行尾是跳转动作（若有）与单工具开关。
 *
 * 摘要不截断，也没有「查看说明」弹窗：说明本来就在行里，弹窗只是把同一段文字再念一遍。
 * 因此只有真需要跳转的行才可点击并显示动作标签，其余行只留开关。
 *
 * 形状与容器色由外层 `EtaSegmentedColumn` 注入，行本身不画容器。
 */
@Composable
internal fun ToolListRow(
    tool: ToolItemUi,
    groupEnabled: Boolean,
    rootGranted: Boolean,
    capabilities: AgentToolCapabilities,
    onAction: (AgentToolsAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val description = toolDescription(tool, rootGranted)
    val requirementText = toolRequirementText(tool.id, rootGranted, capabilities)
    val action = toolCardAction(tool.id, capabilities)
    val actionText = toolActionText(action)
    val accentColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant
    // 显式类型：let 返回嵌套 lambda 时推断器会落到 Nothing?。
    val onClick: (() -> Unit)? = action?.let { navigate -> { onAction(navigate) } }

    EtaSegmentedRow(
        modifier = modifier.fillMaxWidth(),
        onClick = onClick,
        leadingContent = {
            // 行首类别图标统一走 PreferenceIcon（onSurfaceVariant；禁用随官方 38%）。
            PreferenceIcon(icon = ToolPresentation.icon(tool.id))
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // 描述行走 supportingContent 槽位默认（bodyMedium + onSurfaceVariant）；
                // 下面两行是更小的元数据，才显式给 bodySmall。
                M3Text(
                    text = description,
                )
                requirementText?.let {
                    M3Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryColor,
                    )
                }
                // 外部闸门（设置页里的执行策略开关）关着时指路：不说明原因的话，
                // 用户会以为这行的开关坏了。
                tool.blockedReason?.let {
                    M3Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryColor,
                    )
                }
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                actionText?.let { label ->
                    M3Text(
                        text = label,
                        style = MaterialTheme.typography.bodySmall,
                        color = accentColor,
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = null,
                        modifier = Modifier.size(EtaDimens.StatusIconSize),
                        tint = accentColor,
                    )
                    // 动作标签与箭头是一组「带标签的尾元素」，组内保持 4dp；
                    // 组与开关之间按尾槽统一间距留 12dp。
                    Spacer(modifier = Modifier.width(EtaDimens.TrailingElementGap))
                }
                // 单工具开关：组开关之下的细粒度取舍。关掉后该工具不再下发给模型，
                // 但仍在清单里可见，用户随时能恢复。说明卡（browser_read 等）按实际工具归一。
                // 所在分组关闭、或被设置页的外部闸门（命令执行等）挡住时禁用变灰：
                // 先解决上层的关闭原因，这一档开关才有意义。
                EtaSwitch(
                    checked = tool.enabled,
                    enabled = groupEnabled,
                    onCheckedChange = { enabled ->
                        // 开关翻转统一用 toggle 反馈，与 EtaSwitchRow 一致。
                        TouchHaptics.toggle(view, enabled)
                        onAction(AgentToolsAction.ToggleTool(actualToolName(tool.id), enabled))
                    },
                )
            }
        },
        content = {
            M3Text(text = tool.title)
        },
    )
}

/** 行内展示的工具说明：未授权 ROOT 的终端会额外提示降级能力。 */
@Composable
private fun toolDescription(tool: ToolItemUi, rootGranted: Boolean): String =
    if (!rootGranted && tool.id == "terminal") {
        stringResource(R.string.capability_terminal_ordinary_summary)
    } else {
        tool.summary
    }

/** 行尾跳转动作的标签；没有跳转动作就没有标签（说明已在行内，无需入口）。 */
@Composable
private fun toolActionText(action: AgentToolsAction?): String? = when (action) {
    AgentToolsAction.OpenBrowser -> stringResource(R.string.action_open_browser)
    AgentToolsAction.OpenWebToolsSettings -> stringResource(R.string.web_tools_configure_action)
    AgentToolsAction.OpenPermissions -> stringResource(R.string.tools_manage_permissions)
    AgentToolsAction.OpenEnhancements -> stringResource(R.string.tools_view_enhancements)
    else -> null
}

@Composable
private fun toolRequirementText(id: String, rootGranted: Boolean, capabilities: AgentToolCapabilities): String? {
    val requirement = toolCardRequirement(id)
    val unavailableCode = capabilities.unavailableCode(actualToolName(id))
    return when {
        !rootGranted && requirement.rootRequirement == RootRequirement.REQUIRED -> stringResource(R.string.capability_root_required)
        !capabilities.accessibilityAvailable && requirement.accessibility -> stringResource(R.string.capability_accessibility_required)
        unavailableCode == "NOTIFICATION_ACCESS_REQUIRED" -> stringResource(R.string.capability_notification_access_required)
        unavailableCode == "APP_USAGE_ACCESS_REQUIRED" -> stringResource(R.string.capability_usage_access_required)
        unavailableCode == "LOCATION_PERMISSION_REQUIRED" -> stringResource(R.string.capability_location_access_required)
        unavailableCode == "CALENDAR_PERMISSION_REQUIRED" -> stringResource(R.string.capability_calendar_access_required)
        requirement.colorOs -> stringResource(R.string.capability_coloros_required)
        !rootGranted && requirement.rootRequirement == RootRequirement.PARTIAL -> stringResource(R.string.capability_root_partial)
        else -> null
    }
}
