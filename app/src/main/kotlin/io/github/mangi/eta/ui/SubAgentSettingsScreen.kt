package io.github.mangi.eta.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.delegation.ConversationSubAgentPreferences
import io.github.mangi.eta.agent.delegation.SubAgentConfigKey
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.ui.adaptive.EtaExtendedFab
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSegmentedItemContainer
import io.github.mangi.eta.ui.adaptive.EtaSwitch
import io.github.mangi.eta.ui.adaptive.rememberFabExpandedState
import io.github.mangi.eta.ui.components.ConversationSubAgentEditor
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.SubAgentEditorState
import io.github.mangi.eta.ui.components.SubAgentSettingsRow
import io.github.mangi.eta.ui.components.WithoutPressRipple
import io.github.mangi.eta.ui.components.etaRippleConfiguration
import io.github.mangi.eta.ui.components.subAgentModelLabel
import io.github.mangi.eta.ui.components.subAgentRoleIcon
import io.github.mangi.eta.ui.haptics.TouchHaptics
import io.github.mangi.eta.ui.navigation.AppRoute

/**
 * 子代理设置（全局目录）。
 *
 * 目录是所有会话的默认来源（Global owner）。本页只负责目录本身：新增、启用/停用、
 * 改名与执行配置；本会话的委派开关和逐条可见性在对话顶栏的「子代理」页里配置。
 *
 * 本页只列代理（每行一个），具体配置点进 [AppRoute.SubAgentDetail]（目录作用域）：
 * 行尾保留「启用」快捷开关，点行其余区域进入详情。新增代理会立即落库并跳进它的详情页。
 */
@Composable
internal fun SubAgentSettingsScreen(
    onBack: () -> Unit,
    // 打开单代理详情；sessionScoped 固定为 false，本页只编辑全局目录。
    onOpenAgent: (agentId: String, sessionScoped: Boolean) -> Unit = { _, _ -> },
    repositoryFactory: () -> ConversationSubAgentPreferences = { ConversationSubAgentPreferences() },
) {
    val repository = remember { repositoryFactory() }
    val catalogEditor = remember { ConversationSubAgentEditor(SubAgentConfigKey.Global, repository) { true } }
    DisposableEffect(catalogEditor) { onDispose { catalogEditor.dispose() } }
    val catalogState = catalogEditor.observe()
    val catalogConfig = (catalogState as? SubAgentEditorState.Loaded)?.config
    val catalogEditable = catalogEditor.enabled && catalogConfig != null

    val providers by remember { ProviderRepository.providersFlow() }.collectAsState(initial = emptyList())
    val view = LocalView.current
    val listState = rememberLazyListState()
    val fabExpanded by rememberFabExpandedState(listState)
    CompositionLocalProvider(LocalRippleConfiguration provides etaRippleConfiguration()) {
        WithoutPressRipple {
            EtaScaffoldPage(
                title = stringResource(R.string.settings_subagent_title),
                onBack = onBack,
                listState = listState,
                floatingActionButton = if (catalogEditable) {
                    {
                        EtaExtendedFab(
                            text = stringResource(R.string.sap_add_profile),
                            icon = Icons.Rounded.Add,
                            expanded = fabExpanded,
                            onClick = {
                                if (catalogEditor.enabled) {
                                    val result = catalogEditor.add()
                                    if (result is ConversationSubAgentPreferences.WriteResult.Saved) {
                                        TouchHaptics.click(view)
                                        result.config.profiles.lastOrNull()?.id?.let { onOpenAgent(it, false) }
                                    }
                                }
                            },
                        )
                    }
                } else {
                    null
                },
            ) {
                item(key = "catalog") {
                    EtaSegmentedColumn(
                        title = stringResource(R.string.sas_catalog_title),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = EtaGroupHorizontalPadding,
                                end = EtaGroupHorizontalPadding,
                                bottom = EtaSegmentedGroupSpacing,
                            ),
                    ) {
                        when {
                            catalogConfig == null -> item(key = "status") {
                                EtaSegmentedItemContainer {
                                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                                        Text(
                                            text = when (catalogState) {
                                                is SubAgentEditorState.Error -> stringResource(R.string.sas_read_error, catalogState.reason)
                                                else -> stringResource(R.string.sas_loading)
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (catalogState is SubAgentEditorState.Error)
                                                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        if (catalogState is SubAgentEditorState.Error) {
                                            TextButton(onClick = { TouchHaptics.click(view); catalogEditor.retry() }) {
                                                Text(stringResource(R.string.sas_retry_restore))
                                            }
                                        }
                                    }
                                }
                            }
                            catalogConfig.profiles.isEmpty() -> item(key = "empty") {
                                EtaSegmentedItemContainer {
                                    ListEmptyState(title = stringResource(R.string.sas_catalog_empty))
                                }
                            }
                            else -> catalogConfig.profiles.forEach { profile ->
                                item(key = profile.id) {
                                    val enableLabel = stringResource(R.string.sas_enable_for, profile.name)
                                    SubAgentSettingsRow(
                                        label = profile.name,
                                        value = subAgentModelLabel(profile, providers),
                                        icon = subAgentRoleIcon(profile.role),
                                        description = stringResource(R.string.sas_open_agent_for, profile.name),
                                        enabled = catalogEditable,
                                        badge = if (!profile.enabled) {
                                            stringResource(R.string.sas_disabled_badge)
                                        } else {
                                            null
                                        },
                                        onClick = { onOpenAgent(profile.id, false) },
                                        trailing = {
                                            EtaSwitch(
                                                checked = profile.enabled,
                                                enabled = catalogEditable,
                                                modifier = Modifier.semantics {
                                                    contentDescription = enableLabel
                                                },
                                                onCheckedChange = { next ->
                                                    if (catalogEditor.enabled) {
                                                        TouchHaptics.click(view)
                                                        catalogEditor.updateProfile(profile.id) { it.copy(enabled = next) }
                                                    }
                                                },
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
