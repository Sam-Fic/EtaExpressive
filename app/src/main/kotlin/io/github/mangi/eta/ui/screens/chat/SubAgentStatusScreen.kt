package io.github.mangi.eta.ui.screens.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.delegation.ConversationSubAgentPreferences
import io.github.mangi.eta.agent.delegation.SubAgentConfigKey
import io.github.mangi.eta.agent.delegation.SubAgentContextStats
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSegmentedItemContainer
import io.github.mangi.eta.ui.adaptive.EtaSegmentedRow
import io.github.mangi.eta.ui.adaptive.EtaSwitch
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow
import io.github.mangi.eta.ui.components.ConversationSubAgentEditor
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.LocalConversationSubAgentEditor
import io.github.mangi.eta.ui.components.SubAgentEditorState
import io.github.mangi.eta.ui.components.SubAgentSettingsRow
import io.github.mangi.eta.ui.components.WithoutPressRipple
import io.github.mangi.eta.ui.components.contextLabel
import io.github.mangi.eta.ui.components.contextStatusLabel
import io.github.mangi.eta.ui.components.etaRippleConfiguration
import io.github.mangi.eta.ui.components.subAgentModelLabel
import io.github.mangi.eta.ui.components.subAgentRoleIcon
import io.github.mangi.eta.ui.haptics.TouchHaptics

/**
 * 会话作用域的「子代理」页。
 *
 * 从对话顶栏溢出菜单进入，属于当前会话而非全局设置：
 * - 「本会话」组：允许委派开关 + 目录代理的逐条可见性，点行进入会话覆盖详情；
 * - 「运行中的子任务」组：当前会话的实时名册，留在返回栈上也会随子助手起落而变化。
 *
 * 全局目录在设置页的子代理页维护；这里只消费目录，不提供新增/删除/改名入口。
 */
@Composable
internal fun SubAgentStatusScreen(
    agents: List<SubAgentContextStats>,
    onBack: () -> Unit,
    onOpenAgent: (agentId: String) -> Unit = {},
    repositoryFactory: () -> ConversationSubAgentPreferences = { ConversationSubAgentPreferences() },
    conversationEditor: ConversationSubAgentEditor? = LocalConversationSubAgentEditor.current,
) {
    val context = LocalContext.current
    val ordered = remember(agents) {
        agents.sortedWith(compareBy({ statusRank(it.status) }, { it.contextLabel(context) }))
    }

    val repository = remember { repositoryFactory() }
    val catalogEditor = remember { ConversationSubAgentEditor(SubAgentConfigKey.Global, repository) { true } }
    DisposableEffect(catalogEditor) { onDispose { catalogEditor.dispose() } }
    val catalogState = catalogEditor.observe()
    val catalogConfig = (catalogState as? SubAgentEditorState.Loaded)?.config

    val conversationState = conversationEditor?.observe()
    val sessionConfig = (conversationState as? SubAgentEditorState.Loaded)?.config
    val sessionEnabled = conversationEditor?.enabled == true && sessionConfig != null
    // 清空 hidden 再合并：被本会话隐藏的代理仍要留在列表里，否则开关一关行就消失。
    val effective = remember(sessionConfig, catalogConfig) {
        if (sessionConfig == null || catalogConfig == null) null
        else sessionConfig.copy(hiddenProfileIds = emptySet()).effectiveWith(catalogConfig)
    }
    val providers by remember { ProviderRepository.providersFlow() }.collectAsState(initial = emptyList())
    // 设置页的总开关关闭时，本会话开关没有实际效果，置灰并说明原因。
    val delegationAllowed = remember { Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_TOOLS) }
    val view = LocalView.current

    CompositionLocalProvider(LocalRippleConfiguration provides etaRippleConfiguration()) {
        WithoutPressRipple {
            EtaScaffoldPage(
                title = stringResource(R.string.action_sub_agent_status),
                onBack = onBack,
            ) {
                if (conversationEditor != null) {
                    item(key = "session") {
                        EtaSegmentedColumn(
                            title = stringResource(R.string.sas_conversation_title),
                            modifier = groupModifier(),
                        ) {
                            when {
                                conversationState is SubAgentEditorState.Error -> item(key = "error") {
                                    SubAgentSectionStatus(
                                        text = stringResource(
                                            R.string.sas_read_error,
                                            conversationState.reason,
                                        ),
                                        isError = true,
                                        onRetry = {
                                            TouchHaptics.click(view)
                                            conversationEditor.retry()
                                        },
                                    )
                                }
                                sessionConfig == null -> item(key = "loading") {
                                    SubAgentSectionStatus(
                                        text = stringResource(R.string.sas_loading),
                                        isError = false,
                                    )
                                }
                                else -> {
                                    item(key = "auto-delegation") {
                                        EtaSwitchRow(
                                            title = stringResource(R.string.sas_auto_delegation),
                                            // 总开关关闭时优先说明原因；打开时只在关闭态给出一句效果说明。
                                            summary = if (delegationAllowed) {
                                                stringResource(R.string.sas_auto_delegation_desc)
                                            } else {
                                                stringResource(R.string.sas_delegation_global_off)
                                            },
                                            summaryOff = if (delegationAllowed) {
                                                stringResource(R.string.sas_auto_delegation_off_hint)
                                            } else {
                                                null
                                            },
                                            checked = sessionConfig.enabled,
                                            enabled = sessionEnabled && delegationAllowed,
                                            onCheckedChange = {
                                                if (sessionEnabled && delegationAllowed) {
                                                    conversationEditor.setEnabled(it)
                                                }
                                            },
                                        )
                                    }
                                    when {
                                        catalogState is SubAgentEditorState.Error -> item(key = "catalog-error") {
                                            SubAgentSectionStatus(
                                                text = stringResource(
                                                    R.string.sas_read_error,
                                                    catalogState.reason,
                                                ),
                                                isError = true,
                                                onRetry = {
                                                    TouchHaptics.click(view)
                                                    catalogEditor.retry()
                                                },
                                            )
                                        }
                                        catalogConfig == null -> item(key = "catalog-loading") {
                                            SubAgentSectionStatus(
                                                text = stringResource(R.string.sas_loading),
                                                isError = false,
                                            )
                                        }
                                        catalogConfig.profiles.isEmpty() -> item(key = "no-catalog") {
                                            SubAgentSectionStatus(
                                                text = stringResource(R.string.sas_session_no_catalog),
                                                isError = false,
                                            )
                                        }
                                        effective != null -> effective.profiles.forEach { profile ->
                                            item(key = profile.id) {
                                                val visibleLabel = stringResource(
                                                    R.string.sas_session_visible_for,
                                                    profile.name,
                                                )
                                                SubAgentSettingsRow(
                                                    label = profile.name,
                                                    value = subAgentModelLabel(profile, providers),
                                                    icon = subAgentRoleIcon(profile.role),
                                                    description = stringResource(
                                                        R.string.sas_open_agent_for,
                                                        profile.name,
                                                    ),
                                                    enabled = sessionEnabled,
                                                    badge = if (profile.id in sessionConfig.hiddenProfileIds) {
                                                        stringResource(R.string.sas_hidden_badge)
                                                    } else {
                                                        null
                                                    },
                                                    onClick = { onOpenAgent(profile.id) },
                                                    trailing = {
                                                        EtaSwitch(
                                                            checked = profile.id !in sessionConfig.hiddenProfileIds,
                                                            enabled = sessionEnabled,
                                                            modifier = Modifier.semantics {
                                                                contentDescription = visibleLabel
                                                            },
                                                            onCheckedChange = { next ->
                                                                if (sessionEnabled) {
                                                                    // 开关翻转统一用 toggle 反馈。
                                                                    TouchHaptics.toggle(view, next)
                                                                    conversationEditor.setHidden(profile.id, !next)
                                                                }
                                                            },
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                    }
                                    item(key = "hint", surface = false) {
                                        Text(
                                            text = stringResource(R.string.sas_session_hint),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "roster") {
                    EtaSegmentedColumn(
                        title = stringResource(R.string.sas_running_tasks_title),
                        modifier = groupModifier(),
                    ) {
                        if (ordered.isEmpty()) {
                            item(key = "empty") {
                                EtaSegmentedItemContainer {
                                    ListEmptyState(
                                        title = stringResource(R.string.sas_running_tasks_empty),
                                    )
                                }
                            }
                        } else {
                            ordered.forEachIndexed { index, agent ->
                                item(key = index) {
                                    SubAgentStatusRow(agent = agent)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 分组统一留白：左右与设置页一致，组间留 [EtaSegmentedGroupSpacing]。 */
private fun groupModifier(): Modifier = Modifier
    .fillMaxWidth()
    .padding(
        start = EtaGroupHorizontalPadding,
        end = EtaGroupHorizontalPadding,
        bottom = EtaSegmentedGroupSpacing,
    )

/** 组内的一行状态说明（加载 / 错误 / 空目录）；错误时提供重试。 */
@Composable
private fun SubAgentSectionStatus(
    text: String,
    isError: Boolean,
    onRetry: (() -> Unit)? = null,
) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (onRetry != null) {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.sas_retry_restore)) }
        }
    }
}

/** 单个子助手：左侧两行（会话标题 / 模型），右侧状态文案。 */
@Composable
private fun SubAgentStatusRow(agent: SubAgentContextStats) {
    val context = LocalContext.current
    EtaSegmentedRow(
        content = {
            Column {
                Text(
                    text = agent.contextLabel(context),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = agent.modelName.ifBlank { agent.model },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        trailingContent = {
            Text(
                text = agent.contextStatusLabel(context),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
            )
        },
    )
}

/** 状态优先级：在跑的排前面，终态排后面（沿用旧弹窗的次序）。 */
private fun statusRank(status: String): Int = when (status) {
    "running" -> 0
    "pausing" -> 1
    "queued" -> 2
    "awaiting_decision" -> 3
    "paused" -> 4
    "failed" -> 5
    "timed_out" -> 6
    "cancelled" -> 7
    "completed" -> 8
    else -> 9
}
