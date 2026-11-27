package io.github.mangi.eta.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.delegation.ConversationSubAgentConfig
import io.github.mangi.eta.agent.delegation.ConversationSubAgentPreferences
import io.github.mangi.eta.agent.delegation.SubAgentConfigKey
import io.github.mangi.eta.agent.delegation.SubAgentProfile
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.ui.adaptive.EtaDialog
import io.github.mangi.eta.ui.adaptive.EtaDialogActions
import io.github.mangi.eta.ui.adaptive.EtaExtendedFab
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaMenuItemShape
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSegmentedItemContainer
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow
import io.github.mangi.eta.ui.adaptive.EtaTooltip
import io.github.mangi.eta.ui.adaptive.rememberFabExpandedState
import io.github.mangi.eta.ui.components.ConversationSubAgentEditor
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.LocalConversationSubAgentEditor
import io.github.mangi.eta.ui.components.SubAgentDropdownMenu
import io.github.mangi.eta.ui.components.SubAgentEditorState
import io.github.mangi.eta.ui.components.SubAgentPresetNameDialog
import io.github.mangi.eta.ui.components.SubAgentProfileConfigDialog
import io.github.mangi.eta.ui.components.SubAgentProfileDraftSession
import io.github.mangi.eta.ui.components.SubAgentProfileHeaderCard
import io.github.mangi.eta.ui.components.SubAgentProfileRow
import io.github.mangi.eta.ui.components.WithoutPressRipple
import io.github.mangi.eta.ui.components.etaRippleConfiguration
import io.github.mangi.eta.ui.haptics.TouchHaptics

/**
 * 子代理设置：一层全局目录 + 本会话覆盖。
 *
 * 目录是所有会话的默认来源（Global owner）；「本会话」区块只保存稀疏覆盖（模型/思考等执行字段）
 * 与逐条可见性。会话覆盖缺失时以目录为基线，因此目录里 enabled 的代理默认对所有会话生效。
 */
@Composable
internal fun SubAgentSettingsScreen(
    onBack: () -> Unit,
    repositoryFactory: () -> ConversationSubAgentPreferences = { ConversationSubAgentPreferences() },
    // 由 AgentAppRoot 按当前会话/草稿提供；本页只消费，不另行创建会话编辑器。
    conversationEditor: ConversationSubAgentEditor? = LocalConversationSubAgentEditor.current,
) {
    val repository = remember { repositoryFactory() }
    val catalogEditor = remember { ConversationSubAgentEditor(SubAgentConfigKey.Global, repository) { true } }
    DisposableEffect(catalogEditor) { onDispose { catalogEditor.dispose() } }
    val catalogState = catalogEditor.observe()
    val catalogConfig = (catalogState as? SubAgentEditorState.Loaded)?.config
    val catalogEditable = catalogEditor.enabled && catalogConfig != null

    val conversationState = conversationEditor?.observe()
    val sessionConfig = (conversationState as? SubAgentEditorState.Loaded)?.config
    val sessionEnabled = conversationEditor?.enabled == true && sessionConfig != null && catalogConfig != null
    val effective = remember(sessionConfig, catalogConfig) {
        if (sessionConfig == null || catalogConfig == null) null else sessionConfig.effectiveWith(catalogConfig)
    }

    val providers by remember { ProviderRepository.providersFlow() }.collectAsState(initial = emptyList())
    val view = LocalView.current
    var addedDraft by remember(catalogEditor) { mutableStateOf<SubAgentProfileDraftSession?>(null) }
    var rename by remember(catalogEditor) { mutableStateOf<SubAgentProfile?>(null) }
    var delete by remember(catalogEditor) { mutableStateOf<SubAgentProfile?>(null) }
    var name by remember(catalogEditor) { mutableStateOf("") }
    val listState = rememberLazyListState()
    val fabExpanded by rememberFabExpandedState(listState)
    LaunchedEffect(catalogEditable) { if (!catalogEditable) { rename = null; delete = null } }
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
                                TouchHaptics.click(view)
                                SubAgentProfileDraftSession.open(catalogEditor)?.let { addedDraft = it }
                            },
                        )
                    }
                } else {
                    null
                },
            ) {
                item(key = "catalog") {
                    CompositionLocalProvider(LocalConversationSubAgentEditor provides catalogEditor) {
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
                                        SubAgentProfileRow(
                                            profile = profile,
                                            providers = providers,
                                            enabled = catalogEditable,
                                            settings = true,
                                            header = {
                                                SubAgentCatalogHeaderRow(
                                                    profile = profile,
                                                    editable = catalogEditable,
                                                    onEnabledChange = { active ->
                                                        if (catalogEditor.enabled) {
                                                            TouchHaptics.click(view)
                                                            catalogEditor.updateProfile(profile.id) { it.copy(enabled = active) }
                                                        }
                                                    },
                                                    onConfigure = {
                                                        if (catalogEditor.enabled) SubAgentProfileDraftSession.open(catalogEditor, profile)?.let {
                                                            TouchHaptics.click(view)
                                                            addedDraft = it
                                                        }
                                                    },
                                                    onRename = { name = profile.name; rename = profile },
                                                    onDelete = { delete = profile },
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (conversationEditor != null) {
                    item(key = "session") {
                        SubAgentConversationSection(
                            conversationEditor = conversationEditor,
                            conversationState = conversationState ?: SubAgentEditorState.Loading,
                            sessionConfig = sessionConfig,
                            effective = effective,
                            catalogConfig = catalogConfig,
                            enabled = sessionEnabled,
                            providers = providers,
                            onRetry = { TouchHaptics.click(view); conversationEditor.retry() },
                        )
                    }
                }
            }
            addedDraft?.let { session ->
                SubAgentProfileConfigDialog(
                    session = session,
                    currentEditor = catalogEditor,
                    providers = providers,
                    enabled = catalogEditable,
                    onDismiss = {
                        session.dismiss()
                        if (addedDraft === session) addedDraft = null
                    },
                )
            }
            rename?.let { profile ->
                if (catalogEditable) SubAgentPresetNameDialog(
                    title = stringResource(R.string.sas_rename_agent),
                    fieldHint = stringResource(R.string.sap_name),
                    name = name,
                    onNameChange = { if (catalogEditor.enabled) name = it },
                    saveEnabled = name.trim().isNotBlank(),
                    onDismiss = { rename = null },
                    onSave = {
                        if (catalogEditor.enabled && catalogEditor.updateProfile(profile.id) { it.copy(name = name.trim()) } is ConversationSubAgentPreferences.WriteResult.Saved)
                            rename = null
                    },
                )
            }
            delete?.let { profile ->
                if (catalogEditable) EtaDialog(
                    show = true,
                    title = stringResource(R.string.sas_delete_agent_title),
                    onDismissRequest = { delete = null },
                    summary = stringResource(R.string.sas_delete_agent_note, profile.name),
                    actions = {
                        EtaDialogActions(
                            confirmText = stringResource(R.string.action_delete),
                            destructive = true,
                            onCancel = { delete = null },
                            onConfirm = {
                                if (catalogEditor.enabled && catalogEditor.remove(profile.id) is ConversationSubAgentPreferences.WriteResult.Saved)
                                    delete = null
                            },
                        )
                    },
                )
            }
        }
    }
}

/**
 * 「本会话」区块：自动委派开关 + 目录代理的可见性与执行字段覆盖。
 *
 * 行内容来自 [effective]（目录 × 会话覆盖）；会话行不展示职责编辑，职责永远来自目录。
 * 关闭某行的可见性开关后，该 id 记入 `hiddenProfileIds`，下一次回复不再下发该代理。
 */
@Composable
private fun SubAgentConversationSection(
    conversationEditor: ConversationSubAgentEditor,
    conversationState: SubAgentEditorState,
    sessionConfig: ConversationSubAgentConfig?,
    effective: ConversationSubAgentConfig?,
    catalogConfig: ConversationSubAgentConfig?,
    enabled: Boolean,
    providers: List<ProviderSetting>,
    onRetry: () -> Unit,
) {
    CompositionLocalProvider(LocalConversationSubAgentEditor provides conversationEditor) {
        EtaSegmentedColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    bottom = EtaSegmentedGroupSpacing,
                ),
            title = stringResource(R.string.sas_conversation_title),
        ) {
            when {
                conversationState is SubAgentEditorState.Error -> item(key = "error") {
                    EtaSegmentedItemContainer {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Text(
                                text = stringResource(R.string.sas_read_error, conversationState.reason),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                            TextButton(onClick = onRetry) { Text(stringResource(R.string.sas_retry_restore)) }
                        }
                    }
                }
                sessionConfig == null || catalogConfig == null || effective == null -> item(key = "loading") {
                    EtaSegmentedItemContainer {
                        Text(
                            text = stringResource(R.string.sas_loading),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
                else -> {
                    if (!enabled) item(key = "readonly") {
                        EtaSegmentedItemContainer {
                            Text(
                                text = stringResource(R.string.sas_conversation_readonly),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                    }
                    item(key = "auto-delegation") {
                        EtaSwitchRow(
                            title = stringResource(R.string.sas_auto_delegation),
                            summary = stringResource(R.string.sas_auto_delegation_desc),
                            checked = sessionConfig.enabled,
                            enabled = enabled,
                            onCheckedChange = { if (enabled) conversationEditor.setEnabled(it) },
                        )
                    }
                    if (catalogConfig.profiles.isEmpty()) item(key = "no-catalog") {
                        EtaSegmentedItemContainer {
                            Text(
                                text = stringResource(R.string.sas_session_no_catalog),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    } else effective.profiles.forEach { profile ->
                        item(key = profile.id) {
                            val visible = profile.id !in sessionConfig.hiddenProfileIds
                            val view = LocalView.current
                            SubAgentProfileRow(
                                profile = profile,
                                providers = providers,
                                enabled = enabled,
                                settings = true,
                                roleEditable = false,
                                header = {
                                    SubAgentProfileHeaderCard(
                                        role = profile.role,
                                        name = profile.name,
                                        enabled = visible,
                                        switchEnabled = enabled,
                                        switchDescription = stringResource(R.string.sas_session_visible_for, profile.name),
                                        onEnabledChange = { next ->
                                            if (enabled) {
                                                TouchHaptics.click(view)
                                                conversationEditor.setHidden(profile.id, !next)
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                },
                            )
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

/**
 * 目录条目标题行：角色图标 + 名称 + 溢出菜单（配置/重命名/删除）+ 启用开关。
 * 与配置弹窗 header 卡共用 [SubAgentProfileHeaderCard] 本体。
 */
@Composable
private fun SubAgentCatalogHeaderRow(
    profile: SubAgentProfile,
    editable: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onConfigure: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val view = LocalView.current
    var menuExpanded by remember(profile.id) { mutableStateOf(false) }
    LaunchedEffect(editable) { if (!editable) menuExpanded = false }
    SubAgentProfileHeaderCard(
        role = profile.role,
        name = profile.name,
        enabled = profile.enabled,
        switchEnabled = editable,
        onEnabledChange = onEnabledChange,
        modifier = Modifier.fillMaxWidth(),
        menuContent = {
            Box {
                val moreDescription = stringResource(R.string.sas_more_for, profile.name)
                EtaTooltip(text = moreDescription) {
                    IconButton(
                        enabled = editable,
                        modifier = Modifier.size(IconButtonDefaults.mediumContainerSize()),
                        onClick = { if (editable) { TouchHaptics.click(view); menuExpanded = true } },
                        shapes = IconButtonDefaults.shapes(),
                    ) { Icon(Icons.Rounded.MoreVert, moreDescription) }
                }
                if (editable) SubAgentDropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    itemCount = 3,
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.sas_configure)) },
                        leadingIcon = { Icon(Icons.Rounded.Tune, null) },
                        shape = EtaMenuItemShape(index = 0, count = 3),
                        onClick = { menuExpanded = false; onConfigure() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.sas_rename_agent)) },
                        leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                        shape = EtaMenuItemShape(index = 1, count = 3),
                        onClick = { menuExpanded = false; onRename() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
                        shape = EtaMenuItemShape(index = 2, count = 3),
                        onClick = { menuExpanded = false; onDelete() },
                    )
                }
            }
        },
    )
}
