package io.github.mangi.eta.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Visibility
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
import io.github.mangi.eta.agent.delegation.ConversationSubAgentPreferences
import io.github.mangi.eta.agent.delegation.SubAgentConfigKey
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.ui.adaptive.EtaDialog
import io.github.mangi.eta.ui.adaptive.EtaDialogActions
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSegmentedItemContainer
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow
import io.github.mangi.eta.ui.components.ConversationSubAgentEditor
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.LocalConversationSubAgentEditor
import io.github.mangi.eta.ui.components.PreferenceIcon
import io.github.mangi.eta.ui.components.SubAgentEditorState
import io.github.mangi.eta.ui.components.SubAgentPresetNameDialog
import io.github.mangi.eta.ui.components.SubAgentProfileRow
import io.github.mangi.eta.ui.components.SubAgentSettingsRow
import io.github.mangi.eta.ui.components.WithoutPressRipple
import io.github.mangi.eta.ui.components.etaRippleConfiguration
import io.github.mangi.eta.ui.haptics.TouchHaptics

/**
 * 单个子代理的整屏配置页。
 *
 * 目录作用域（[sessionScoped] = false）编辑全局目录本体：名称、启用、模型/职责/分工/
 * 分辨率/思考/并行上限，以及删除。会话作用域只编辑执行字段与本会话可见性，
 * 「恢复全局默认」删除该 id 的稀疏覆盖并回落到目录基线；名称/启用/删除始终属于目录。
 *
 * 会话作用域解析档案时清空 `hiddenProfileIds` 再走 effectiveWith：关闭「本会话可见」
 * 后页面不能立刻变成「已被删除」，否则开关一按页面就自我失效。
 */
@Composable
internal fun SubAgentDetailScreen(
    agentId: String,
    sessionScoped: Boolean,
    onBack: () -> Unit,
    repositoryFactory: () -> ConversationSubAgentPreferences = { ConversationSubAgentPreferences() },
    conversationEditor: ConversationSubAgentEditor? = LocalConversationSubAgentEditor.current,
) {
    val repository = remember { repositoryFactory() }
    val catalogEditor = remember { ConversationSubAgentEditor(SubAgentConfigKey.Global, repository) { true } }
    DisposableEffect(catalogEditor) { onDispose { catalogEditor.dispose() } }
    val catalogState = catalogEditor.observe()
    val catalogConfig = (catalogState as? SubAgentEditorState.Loaded)?.config
    val catalogEditable = catalogEditor.enabled && catalogConfig != null

    val sessionEditor = if (sessionScoped) conversationEditor else null
    val sessionState = sessionEditor?.observe()
    val sessionConfig = (sessionState as? SubAgentEditorState.Loaded)?.config
    val sessionEditable = sessionEditor?.enabled == true && sessionConfig != null && catalogConfig != null

    val catalogProfile = catalogConfig?.profiles?.singleOrNull { it.id == agentId }
    // 会话作用域：隐藏只影响「是否下发」，不改变本页可配置性，故解析时先清空 hidden。
    val unfilteredSession = remember(sessionConfig) { sessionConfig?.copy(hiddenProfileIds = emptySet()) }
    val effective = remember(unfilteredSession, catalogConfig) {
        if (unfilteredSession == null || catalogConfig == null) null
        else unfilteredSession.effectiveWith(catalogConfig)
    }
    val profile = if (sessionScoped) effective?.profiles?.singleOrNull { it.id == agentId } else catalogProfile
    val visible = sessionConfig?.hiddenProfileIds?.contains(agentId)?.not() ?: false
    val hasOverride = sessionConfig?.profiles?.any { it.id == agentId } == true
    val editable = if (sessionScoped) sessionEditable else catalogEditable

    val providers by remember { ProviderRepository.providersFlow() }.collectAsState(initial = emptyList())
    val view = LocalView.current
    var nameDialog by remember(catalogEditor) { mutableStateOf(false) }
    var name by remember(catalogEditor) { mutableStateOf("") }
    var deleteDialog by remember(catalogEditor) { mutableStateOf(false) }
    LaunchedEffect(catalogEditable) { if (!catalogEditable) deleteDialog = false }

    CompositionLocalProvider(
        LocalRippleConfiguration provides etaRippleConfiguration(),
        LocalConversationSubAgentEditor provides if (sessionScoped) sessionEditor else catalogEditor,
    ) {
        WithoutPressRipple {
            EtaScaffoldPage(
                title = profile?.name ?: stringResource(R.string.sas_detail_title),
                onBack = onBack,
            ) {
                when {
                    catalogConfig == null -> item(key = "status") {
                        EtaSegmentedColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = EtaGroupHorizontalPadding,
                                    end = EtaGroupHorizontalPadding,
                                    bottom = EtaSegmentedGroupSpacing,
                                ),
                        ) {
                            item {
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
                        }
                    }
                    profile == null -> item(key = "missing") {
                        EtaSegmentedColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = EtaGroupHorizontalPadding,
                                    end = EtaGroupHorizontalPadding,
                                    bottom = EtaSegmentedGroupSpacing,
                                ),
                        ) {
                            item {
                                EtaSegmentedItemContainer {
                                    ListEmptyState(title = stringResource(R.string.sas_agent_missing))
                                }
                            }
                        }
                    }
                    else -> {
                        if (sessionScoped) {
                            item(key = "session") {
                                EtaSegmentedColumn(
                                    title = stringResource(R.string.sas_session_scope_title),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = EtaGroupHorizontalPadding,
                                            end = EtaGroupHorizontalPadding,
                                            bottom = EtaSegmentedGroupSpacing,
                                        ),
                                ) {
                                    item(key = "visible") {
                                        EtaSwitchRow(
                                            title = stringResource(R.string.sas_session_visible),
                                            checked = visible,
                                            enabled = sessionEditable,
                                            leading = {
                                                PreferenceIcon(
                                                    icon = Icons.Rounded.Visibility,
                                                    enabled = sessionEditable,
                                                )
                                            },
                                            onCheckedChange = { next ->
                                                if (sessionEditable) sessionEditor.setHidden(agentId, !next)
                                            },
                                        )
                                    }
                                    item(key = "reset") {
                                        SubAgentSettingsRow(
                                            label = stringResource(R.string.sas_reset_override),
                                            value = stringResource(R.string.sas_reset_override_hint),
                                            icon = Icons.Rounded.Restore,
                                            description = stringResource(R.string.sas_reset_override),
                                            enabled = sessionEditable && hasOverride,
                                            onClick = {
                                                if (sessionEditable) sessionEditor.remove(agentId)
                                            },
                                        )
                                    }
                                }
                            }
                        } else {
                            item(key = "basic") {
                                EtaSegmentedColumn(
                                    title = stringResource(R.string.sas_basic_title),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = EtaGroupHorizontalPadding,
                                            end = EtaGroupHorizontalPadding,
                                            bottom = EtaSegmentedGroupSpacing,
                                        ),
                                ) {
                                    item(key = "name") {
                                        val renameLabel = stringResource(R.string.sas_rename_agent)
                                        SubAgentSettingsRow(
                                            label = stringResource(R.string.sap_name),
                                            value = profile.name,
                                            icon = Icons.Rounded.Badge,
                                            description = renameLabel,
                                            enabled = catalogEditable,
                                            onClick = {
                                                if (catalogEditor.enabled) {
                                                    name = profile.name
                                                    nameDialog = true
                                                }
                                            },
                                        )
                                    }
                                    item(key = "enabled") {
                                        EtaSwitchRow(
                                            title = stringResource(R.string.sas_agent_enabled),
                                            checked = profile.enabled,
                                            enabled = catalogEditable,
                                            leading = {
                                                PreferenceIcon(
                                                    icon = Icons.Rounded.PowerSettingsNew,
                                                    enabled = catalogEditable,
                                                )
                                            },
                                            onCheckedChange = { next ->
                                                if (catalogEditor.enabled) {
                                                    catalogEditor.updateProfile(agentId) { it.copy(enabled = next) }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        item(key = "execution") {
                            // SubAgentProfileRow(settings = true) 自带无标题分段列；
                            // 这里补上与其它组一致的左右边距和组间距。
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = EtaGroupHorizontalPadding,
                                        end = EtaGroupHorizontalPadding,
                                        bottom = EtaSegmentedGroupSpacing,
                                    ),
                            ) {
                                SubAgentProfileRow(
                                    profile = profile,
                                    providers = providers,
                                    enabled = editable,
                                    settings = true,
                                    roleEditable = !sessionScoped,
                                )
                            }
                        }
                        if (!sessionScoped) {
                            item(key = "delete") {
                                EtaSegmentedColumn(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = EtaGroupHorizontalPadding,
                                            end = EtaGroupHorizontalPadding,
                                            bottom = EtaSegmentedGroupSpacing,
                                        ),
                                ) {
                                    item(key = "delete") {
                                        val deleteLabel = stringResource(R.string.sas_delete_agent)
                                        SubAgentSettingsRow(
                                            label = deleteLabel,
                                            value = stringResource(R.string.sas_delete_agent_note, profile.name),
                                            icon = Icons.Rounded.DeleteOutline,
                                            description = deleteLabel,
                                            enabled = catalogEditable,
                                            destructive = true,
                                            onClick = { if (catalogEditor.enabled) deleteDialog = true },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (nameDialog && catalogProfile != null) {
            SubAgentPresetNameDialog(
                title = stringResource(R.string.sas_rename_agent),
                fieldHint = stringResource(R.string.sap_name),
                name = name,
                onNameChange = { if (catalogEditor.enabled) name = it },
                saveEnabled = name.trim().isNotBlank(),
                onDismiss = { nameDialog = false },
                onSave = {
                    if (catalogEditor.enabled) {
                        val result = catalogEditor.updateProfile(agentId) { it.copy(name = name.trim()) }
                        if (result is ConversationSubAgentPreferences.WriteResult.Saved) nameDialog = false
                    }
                },
            )
        }
        if (deleteDialog && catalogProfile != null) {
            EtaDialog(
                show = true,
                title = stringResource(R.string.sas_delete_agent_title),
                onDismissRequest = { deleteDialog = false },
                summary = stringResource(R.string.sas_delete_agent_note, catalogProfile.name),
                actions = {
                    EtaDialogActions(
                        confirmText = stringResource(R.string.action_delete),
                        destructive = true,
                        onCancel = { deleteDialog = false },
                        onConfirm = {
                            if (catalogEditor.enabled) {
                                val result = catalogEditor.remove(agentId)
                                if (result is ConversationSubAgentPreferences.WriteResult.Saved) {
                                    deleteDialog = false
                                    onBack()
                                }
                            }
                        },
                    )
                },
            )
        }
    }
}
