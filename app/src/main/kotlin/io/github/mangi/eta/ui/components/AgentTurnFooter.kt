package io.github.mangi.eta.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.adaptive.EtaConnectedGroupRow
import io.github.mangi.eta.ui.adaptive.EtaConnectedIconAction
import io.github.mangi.eta.ui.adaptive.EtaType
import io.github.mangi.eta.ui.adaptive.etaTextStyle
import io.github.mangi.eta.ui.app.LocalAppearanceSettings
import io.github.mangi.eta.ui.haptics.TouchHaptics
import io.github.mangi.eta.ui.markdown.NumericCitationMarkup
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.SystemNoticeMessageUi
import io.github.mangi.eta.ui.model.formatReconnectElapsed
import kotlinx.coroutines.delay
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text as M3Text
import io.github.mangi.eta.ui.adaptive.EtaTooltip
import io.github.mangi.eta.ui.adaptive.rememberCopyToClipboard

/**
 * 消息操作条的长按提示。实现已收编到 `ui/adaptive/EtaTooltips` 的 [EtaTooltip]，
 * 这里只保留旧名以兼容存量调用点；新代码请直接用 [EtaTooltip]。
 */
@Composable
internal fun FooterTooltipBox(
    text: String,
    enabled: Boolean,
    content: @Composable () -> Unit,
) {
    EtaTooltip(text = text, enabled = enabled, content = content)
}

/**
 * 连体按钮组统一配色与图标动作已收编进 `ui/adaptive/EtaExpressiveKit`
 * （[io.github.mangi.eta.ui.adaptive.EtaConnectedIconAction] / `etaConnectedGroupColors`），
 * 本文件只保留消息操作条的组装。
 */

/** Renders the original projection owner; never manufactures a callback message. */
@Composable
internal fun AgentTurnFooter(
    message: AgentChatMessageUi,
    actions: ChatMessageActions,
    revealPending: Boolean,
    messageActionsEnabled: Boolean,
    branchEnabled: Boolean,
    speechPreface: String = "",
    isRunActive: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (revealPending || isRunActive) return
    val content = when (message) {
        is AgentMessageUi -> {
            if (message.isStreaming || message.content.isBlank()) return
            message.content
        }
        is io.github.mangi.eta.ui.model.ErrorReconnectMessageUi -> errorReconnectLabel(message)
        is SystemNoticeMessageUi -> {
            val label = stringResource(when (message.code) {
                SystemNoticeCode.Stopped -> R.string.system_notice_stopped
                SystemNoticeCode.EmptyResult -> R.string.system_notice_empty_result
                SystemNoticeCode.ModelRetry -> R.string.system_notice_model_retry
                SystemNoticeCode.RuntimeFailed -> R.string.system_notice_runtime_failed
                SystemNoticeCode.Interrupted -> R.string.system_notice_interrupted
                SystemNoticeCode.DecisionFallback -> R.string.system_notice_decision_fallback
                SystemNoticeCode.Completed -> R.string.system_notice_completed
            })
            if (message.code == SystemNoticeCode.RuntimeFailed) label
            else listOfNotNull(label, message.detail?.takeIf(String::isNotBlank)).joinToString("\n\n")
        }
        else -> return
    }
    AgentMessageActionRow(
        messageId = message.id,
        content = content,
        allowSpeech = message is AgentMessageUi,
        speechPreface = speechPreface,
        generatedAtMillis = (message as? AgentMessageUi)?.generatedAtMillis,
        durationMs = (message as? AgentMessageUi)?.durationMs,
        showMessageActions = true,
        messageActionsEnabled = messageActionsEnabled,
        branchEnabled = branchEnabled,
        onDelete = { actions.onDeleteMessage(message.id) },
        onRegenerate = { actions.onRegenerateMessage(message.id) },
        onBranch = { actions.onBranchMessage(message.id) },
        modifier = modifier
            .testTag("turn-footer:${message.id}")
            // 上侧不另加外距：有效上间隙 = 文字行底 8 + 按钮行内层 2 = 10dp，按钮组贴住所属回复；
            // 下侧基准半距与下一行合成 16dp 轮间间隙。
            .padding(
                start = AgentChatSpacing.RowHorizontal,
                end = AgentChatSpacing.RowHorizontal,
                bottom = AgentChatSpacing.RowBaseHalf,
            ),
    )
}

/** Shared by detached turn footers and standalone message rendering. */
@Composable
internal fun AgentMessageActionRow(
    messageId: String,
    content: String,
    allowSpeech: Boolean,
    speechPreface: String,
    generatedAtMillis: Long?,
    durationMs: Long?,
    showMessageActions: Boolean,
    messageActionsEnabled: Boolean,
    branchEnabled: Boolean,
    onDelete: () -> Unit,
    onRegenerate: () -> Unit,
    onBranch: () -> Unit,
    modifier: Modifier = Modifier,
    showCopyAction: Boolean = true,
) {
    @Suppress("DEPRECATION")
    val copyToClipboard = rememberCopyToClipboard()
    val view = LocalView.current
    var copied by remember(messageId) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_400)
            copied = false
        }
    }
    val speechContent = remember(speechPreface, content) {
        listOf(NumericCitationMarkup.strip(speechPreface).trim(), NumericCitationMarkup.strip(content))
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
    }
    // 动作回调只定义一次。
    val onCopyClick: () -> Unit = {
        TouchHaptics.click(view)
        @Suppress("DEPRECATION")
        copyToClipboard(content)
        copied = true
    }
    val onBranchClick: () -> Unit = { TouchHaptics.click(view); onBranch() }
    val onRegenerateClick: () -> Unit = { TouchHaptics.click(view); onRegenerate() }
    val onDeleteClick: () -> Unit = { TouchHaptics.click(view); onDelete() }
    Row(
        modifier = modifier
            // 滚到底时与右侧轮次跳转组中轴对齐：两组容器同为 small 档 40dp，但本行中线
            // 比跳转组固定中线高 4dp，故整行下移该差值（只改放置，不改布局流中的间距）。
            .offset(y = AgentChatSpacing.ActionRowCenterLift)
            .fillMaxWidth()
            .padding(top = AgentChatSpacing.ActionRowTopGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // M3 Expressive：KernelSU 同款官方连体按钮组 —— EtaConnectedGroupRow
        // （ConnectedSpaceBetween）+ 每个动作一个官方 ToggleButton（连体形状按
        // 首位/中间/末位分配），尺寸统一 ToggleButtonSize.Small，配色 secondaryContainer。
        // 容器走官方 small 档（smallContainerSize = 40dp），图标必须配套同档官方令牌
        // smallIconSize（24dp，material3 1.5.0-alpha29 源码核实：SmallIconButtonTokens
        // ContainerHeight 40 / IconSize 24），与右侧 TurnNavigation 组的图标规格对齐。
        val copyDescription = stringResource(if (copied) R.string.copy_copied else R.string.copy_answer)
        val copyTooltip = stringResource(R.string.ui_copy_4edd1d)
        val branchLabel = stringResource(R.string.ui_branch_conversation)
        val regenerateTooltip = stringResource(R.string.ui_regenerate_2e1905)
        val regenerateDescription = stringResource(R.string.ui_regenerate_reply_84a7d9)
        val deleteTooltip = stringResource(R.string.ui_delete_3755f5)
        val deleteDescription = stringResource(R.string.ui_delete_this_conversation_3f351b)
        val groupActions: List<@Composable (Int, Int) -> Unit> = buildList {
            if (showCopyAction) {
                add { index, count ->
                    FooterTooltipBox(copyTooltip, true) {
                        EtaConnectedIconAction(onClick = onCopyClick, enabled = true, index = index, count = count, small = true) {
                            Icon(
                                imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                contentDescription = copyDescription,
                                modifier = Modifier.size(IconButtonDefaults.smallIconSize),
                            )
                        }
                    }
                }
            }
            if (allowSpeech) {
                add { index, count ->
                    SpeechPlaybackButton(messageId, speechContent, index = index, count = count)
                }
            }
            if (showMessageActions) {
                add { index, count ->
                    FooterTooltipBox(branchLabel, branchEnabled) {
                        EtaConnectedIconAction(onClick = onBranchClick, enabled = branchEnabled, index = index, count = count, small = true) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.CallSplit,
                                contentDescription = branchLabel,
                                modifier = Modifier.size(IconButtonDefaults.smallIconSize),
                            )
                        }
                    }
                }
                add { index, count ->
                    FooterTooltipBox(regenerateTooltip, messageActionsEnabled) {
                        EtaConnectedIconAction(onClick = onRegenerateClick, enabled = messageActionsEnabled, index = index, count = count, small = true) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = regenerateDescription,
                                modifier = Modifier.size(IconButtonDefaults.smallIconSize),
                            )
                        }
                    }
                }
                add { index, count ->
                    FooterTooltipBox(deleteTooltip, messageActionsEnabled) {
                        EtaConnectedIconAction(onClick = onDeleteClick, enabled = messageActionsEnabled, index = index, count = count, small = true) {
                            Icon(
                                imageVector = Icons.Rounded.Delete,
                                contentDescription = deleteDescription,
                                modifier = Modifier.size(IconButtonDefaults.smallIconSize),
                            )
                        }
                    }
                }
            }
        }
        EtaConnectedGroupRow {
            groupActions.forEachIndexed { index, action -> action(index, groupActions.size) }
        }
        val appearance = LocalAppearanceSettings.current
        val timestamp = generatedAtMillis?.takeIf { it > 0L }
        val zone = java.time.ZoneId.systemDefault()
        val timestampLabel = if (appearance.messageTimestampsEnabled && timestamp != null) {
            remember(timestamp, zone) { formatMessageTimestamp(timestamp, zone) }
        } else null
        val duration = durationMs?.takeIf { it >= 0L }
        val durationLabel = if (appearance.messageDurationEnabled && duration != null) {
            stringResource(R.string.message_duration_label, formatReconnectElapsed(duration))
        } else null
        if (timestampLabel != null || durationLabel != null) {
            // 右对齐尾槽：时间戳在上、耗时在下；两者都关闭时不发射，保持按钮组贴左。
            Column(
                modifier = Modifier.weight(1f).padding(start = 8.dp),
                horizontalAlignment = Alignment.End,
            ) {
                if (timestampLabel != null) {
                    M3Text(
                        text = timestampLabel,
                        style = etaTextStyle(EtaType.Caption),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                if (durationLabel != null) {
                    M3Text(
                        text = durationLabel,
                        style = etaTextStyle(EtaType.Caption),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
