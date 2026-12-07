package io.github.mangi.eta.ui.screens.mcp

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ToggleOff
import androidx.compose.material.icons.rounded.ToggleOn
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.mcp.McpServerManager
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpDiscoveryTruncation
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.ui.adaptive.EtaDialog
import io.github.mangi.eta.ui.adaptive.EtaDialogActions
import io.github.mangi.eta.ui.adaptive.EtaExtendedFab
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaNoticeText
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGap
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSegmentedTitleSpacing
import io.github.mangi.eta.ui.adaptive.EtaSegmentedItem
import io.github.mangi.eta.ui.adaptive.EtaSegmentedItemContainer
import io.github.mangi.eta.ui.adaptive.EtaSegmentedRow
import io.github.mangi.eta.ui.adaptive.EtaSelectionAction
import io.github.mangi.eta.ui.adaptive.EtaSelectionBar
import io.github.mangi.eta.ui.adaptive.EtaSelectionBarOverlay
import io.github.mangi.eta.ui.adaptive.EtaSelectionBottomSpacer
import io.github.mangi.eta.ui.adaptive.EtaSelectionEntryAction
import io.github.mangi.eta.ui.adaptive.EtaSelectionTopBarAction
import io.github.mangi.eta.ui.adaptive.EtaSwitch
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow
import io.github.mangi.eta.ui.adaptive.EtaTrailingChevron
import io.github.mangi.eta.ui.adaptive.rememberFabExpandedState
import io.github.mangi.eta.ui.components.EtaStatusPage
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.PreferenceIcon
import io.github.mangi.eta.ui.haptics.TouchHaptics
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton as M3IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text as M3Text


@Composable
internal fun McpServersScreen(
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val servers by McpServerRepository.serversFlow().collectAsState(initial = emptyList())
    val view = LocalView.current
    val listState = rememberLazyListState()
    val fabExpanded by rememberFabExpandedState(listState)
    // 多选态与勾选集合：入口在顶栏（Checklist→Close 原位切换），长按行也可进入。
    // 批量删除逐条走既有 delete()，保留 secret 清理逻辑。
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var showBatchDeleteDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resources = LocalResources.current
    val allSelected = servers.isNotEmpty() && selectedIds.containsAll(servers.map { it.id })

    // 返回键优先退出多选，不退页面。
    val selectionBackState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        state = selectionBackState,
        isBackEnabled = selectionMode,
        onBackCompleted = {
            selectionMode = false
            selectedIds = emptySet()
        },
    )

    fun exitSelection() {
        selectionMode = false
        selectedIds = emptySet()
    }

    EtaScaffoldPage(
        title = stringResource(R.string.route_mcp_servers),
        onBack = onBack,
        listState = listState,
        // 多选态隐藏新增入口：批量操作栏占住底部，FAB 让位。
        floatingActionButton = if (!selectionMode) {
            {
                EtaExtendedFab(
                    text = stringResource(R.string.mcp_add_server),
                    icon = Icons.Rounded.Add,
                    expanded = fabExpanded,
                    onClick = {
                        TouchHaptics.click(view)
                        // 添加服务器是整屏表单子页：走路由（RULES §3.3），进出场交给 NavDisplay。
                        onNavigate(AppRoute.McpServerAdd)
                    },
                )
            }
        } else {
            null
        },
        actions = {
            // 多选入口原位切换：Checklist→Close，退出并清空勾选。无服务器可管时禁用。
            EtaSelectionTopBarAction(
                selectionMode = selectionMode,
                onToggle = {
                    TouchHaptics.click(view)
                    if (selectionMode) exitSelection() else selectionMode = true
                },
                enabled = servers.isNotEmpty() || selectionMode,
            )
        },
    ) {
        if (servers.isEmpty()) {
            // 空态升格为整页状态页（与搜索页官方 Empty state 同观感，EtaStatusPage 单源）：
            // 占满列表视口居中；计数行在零态失去意义不再出。新增入口交给右下角 FAB，避免重复按钮。
            item(key = "servers_empty") {
                EtaStatusPage(
                    icon = Icons.Rounded.Dns,
                    title = stringResource(R.string.mcp_empty_title),
                    modifier = Modifier.fillParentMaxSize(),
                )
            }
        } else {
            // 服务器行升格为顶层 LazyColumn item（会话管理页/取码管理页同款）：官方
            // animateItem 承载批量删除淡出与补位弹簧；分段外观由 EtaSegmentedItem 逐行注入。
            item(key = "servers_header") {
                M3Text(
                    text = if (selectionMode) {
                        stringResource(R.string.mcp_configured_servers, servers.size) + " · " +
                            stringResource(R.string.media_selected_count, selectedIds.size)
                    } else {
                        stringResource(R.string.mcp_configured_servers, servers.size)
                    },
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedTitleSpacing,
                    ),
                )
            }
            itemsIndexed(
                items = servers,
                key = { _, server -> server.id },
                contentType = { _, _ -> "mcp-server" },
            ) { index, server ->
                EtaSegmentedItem(index = index, count = servers.size) {
                    Column(
                        modifier = Modifier
                            .animateItem(
                                fadeInSpec = null,
                                fadeOutSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                                placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                            )
                            .fillMaxWidth()
                            .padding(
                                start = EtaGroupHorizontalPadding,
                                end = EtaGroupHorizontalPadding,
                                bottom = if (index == servers.lastIndex) {
                                    EtaSegmentedGroupSpacing
                                } else {
                                    EtaSegmentedGap
                                },
                            ),
                    ) {
                        McpServerRow(
                            serverName = server.name,
                            summary = stringResource(
                                if (server.toolsTruncationReason != null) {
                                    R.string.mcp_server_row_summary_truncated
                                } else {
                                    R.string.mcp_server_row_summary
                                },
                                server.activeTools.size,
                                server.tools.size,
                            ),
                            selectionMode = selectionMode,
                            checked = server.id in selectedIds,
                            onClick = {
                                if (selectionMode) {
                                    selectedIds = if (server.id in selectedIds) {
                                        selectedIds - server.id
                                    } else {
                                        selectedIds + server.id
                                    }
                                } else {
                                    onNavigate(AppRoute.McpServerDetail(server.id))
                                }
                            },
                            onLongClick = {
                                if (!selectionMode) {
                                    selectionMode = true
                                    selectedIds = setOf(server.id)
                                }
                            },
                        )
                    }
                }
            }
        }
        item(key = "bottom_spacer", contentType = "spacer") {
            // 多选操作栏悬浮在底部时预留高度，避免遮挡最后一个列表项。
            EtaSelectionBottomSpacer(isSelecting = selectionMode)
        }
    }

    // 批量操作栏：共享多选套件的官方 M3E 浮动药丸，底部居中悬浮。
    Box(modifier = Modifier.fillMaxSize()) {
        EtaSelectionBarOverlay(visible = selectionMode) {
            EtaSelectionBar(
                selectedCount = selectedIds.size,
                allSelected = allSelected,
                onSelectAll = {
                    TouchHaptics.click(view)
                    selectedIds = if (allSelected) {
                        emptySet()
                    } else {
                        servers.map { it.id }.toSet()
                    }
                },
                actions = listOf(
                    // 删除是破坏性操作：error 色图标区分，执行前另有确认弹窗。
                    EtaSelectionAction(
                        icon = Icons.Rounded.Delete,
                        contentDescription = stringResource(R.string.action_delete),
                        onClick = {
                            TouchHaptics.click(view)
                            showBatchDeleteDialog = true
                        },
                        destructive = true,
                    ),
                ),
            )
        }
    }

    // 批量删除二次确认：逐条走既有 delete()（含 secret 清理与失败回滚），不新建批量 API。
    if (showBatchDeleteDialog) {
        EtaDialog(
            show = true,
            title = stringResource(R.string.mcp_delete_server),
            summary = stringResource(R.string.mcp_batch_delete_message, selectedIds.size),
            onDismissRequest = { showBatchDeleteDialog = false },
            actions = {
                EtaDialogActions(
                    confirmText = stringResource(R.string.ui_delete_3755f5),
                    destructive = true,
                    onCancel = { showBatchDeleteDialog = false },
                    onConfirm = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                selectedIds.forEach { id ->
                                    runCatching { McpServerRepository.delete(id) }
                                }
                            }
                            showBatchDeleteDialog = false
                            exitSelection()
                        }
                    },
                )
            },
        ) {
        }
    }
}

/**
 * MCP 服务器单行：多选态行尾换官方 Checkbox，点按行切勾选、长按进多选；
 * 常规态保持原有的「整行进详情页 + 行尾 chevron」。
 */
@Composable
private fun McpServerRow(
    serverName: String,
    summary: String,
    selectionMode: Boolean,
    checked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    EtaSegmentedRow(
        modifier = modifier.fillMaxWidth(),
        onClick = onClick,
        onLongClick = onLongClick,
        onLongClickLabel = stringResource(R.string.action_enter_selection),
        leadingContent = { PreferenceIcon(icon = Icons.Rounded.Dns) },
        content = { M3Text(text = serverName) },
        supportingContent = { M3Text(text = summary) },
        trailingContent = {
            if (selectionMode) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = { onClick() },
                )
            } else {
                EtaTrailingChevron()
            }
        },
    )
}

@Composable
internal fun McpServerDetailScreen(
    serverId: String,
    onEdit: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val servers by McpServerRepository.serversFlow().collectAsState(initial = emptyList())
    val server = servers.firstOrNull { it.id == serverId }
    val view = LocalView.current
    var working by remember { mutableStateOf(false) }
    var pendingRiskyTool by remember { mutableStateOf<McpToolDefinition?>(null) }
    var showDelete by remember { mutableStateOf(false) }
    var showToken by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    // 工具多选：入口在「工具 · N」段标题行（Checklist→Close 原位切换），长按工具行也可进入。
    // 勾选只作用于工具，服务器级设置行不受影响。
    var selectionMode by remember { mutableStateOf(false) }
    var selectedToolNames by remember { mutableStateOf(setOf<String>()) }
    var pendingBatchEnableTools by remember { mutableStateOf<Set<String>?>(null) }
    val enabledToolNames = server?.enabledToolNames.orEmpty()
    // 以服务器当前工具表为准取勾选集：刷新后消失的工具自动退出统计与批量口径。
    val selectedTools = server?.tools?.filter { it.name in selectedToolNames }.orEmpty()
    val allToolsSelected = server?.let { current ->
        current.tools.isNotEmpty() && current.tools.all { it.name in selectedToolNames }
    } ?: false
    val allSelectedToolsEnabled = selectedTools.isNotEmpty() &&
        selectedTools.all { it.name in enabledToolNames }

    // 返回键优先退出多选，不退页面。
    val selectionBackState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        state = selectionBackState,
        isBackEnabled = selectionMode,
        onBackCompleted = {
            selectionMode = false
            selectedToolNames = emptySet()
        },
    )

    fun exitSelection() {
        selectionMode = false
        selectedToolNames = emptySet()
    }

    EtaScaffoldPage(
        title = server?.name ?: stringResource(R.string.route_mcp_server_detail),
        onBack = onBack,
        actions = {
            McpActionIcon(
                icon = Icons.Rounded.Edit,
                contentDescription = stringResource(R.string.mcp_edit_server),
                enabled = server != null,
                onClick = onEdit,
            )
            McpActionIcon(
                icon = Icons.Rounded.Refresh,
                contentDescription = stringResource(R.string.mcp_refresh_tools),
                enabled = server != null && !working,
                onClick = {
                    scope.launch {
                        working = true
                        val result = withContext(Dispatchers.IO) {
                            runCatching { McpServerManager.refresh(serverId) }
                        }
                        working = false
                        Toast.makeText(
                            context,
                            result.fold(
                                onSuccess = {
                                    resources.getString(
                                        if (it.toolsTruncationReason != null) {
                                            R.string.mcp_refreshed_truncated
                                        } else {
                                            R.string.mcp_refreshed
                                        },
                                        it.tools.size,
                                    )
                                },
                                onFailure = { it.message ?: resources.getString(R.string.mcp_refresh_failed) },
                            ),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        },
    ) {
        if (server == null) {
            item(key = "missing") {
                // 纯说明文字不带容器，直接排在页面背景上。
                EtaNoticeText(
                    title = stringResource(R.string.mcp_server_missing),
                    modifier = mcpGroupModifier(),
                )
            }
            return@EtaScaffoldPage
        }
        item(key = "server") {
            EtaSegmentedColumn(
                modifier = mcpGroupModifier(),
                title = stringResource(R.string.mcp_server_settings),
            ) {
                item {
                    EtaSwitchRow(
                        title = stringResource(R.string.mcp_enable_server),
                        summary = server.url,
                        checked = server.enabled,
                        leading = { PreferenceIcon(icon = Icons.Rounded.Dns) },
                        onCheckedChange = { enabled ->
                            scope.launch(Dispatchers.IO) {
                                McpServerRepository.update(server.copy(enabled = enabled))
                            }
                        },
                    )
                }
                item {
                    // 常驻加载：开启后该 server 的工具直接进 tools，不再折叠成延迟组。
                    EtaSwitchRow(
                        title = stringResource(R.string.mcp_always_load),
                        summary = stringResource(R.string.mcp_always_load_summary),
                        checked = server.alwaysLoad,
                        leading = { PreferenceIcon(icon = Icons.Rounded.Layers) },
                        onCheckedChange = { enabled ->
                            scope.launch(Dispatchers.IO) {
                                McpServerRepository.update(server.copy(alwaysLoad = enabled))
                            }
                        },
                    )
                }
                item {
                    McpClickableRow(
                        title = stringResource(R.string.mcp_update_token),
                        summary = stringResource(
                            if (server.authorizationType == McpAuthorizationType.BEARER) {
                                R.string.mcp_token_configured
                            } else {
                                R.string.mcp_no_authentication
                            }
                        ),
                        leading = { PreferenceIcon(icon = Icons.Rounded.Key) },
                        onClick = { showToken = true },
                    )
                }
            }
        }
        server.toolsTruncationReason?.let { reason ->
            item(key = "tools-truncated") {
                EtaNoticeText(
                    title = stringResource(R.string.mcp_tools_truncated_title, server.tools.size),
                    summary = stringResource(reason.summaryRes()),
                    modifier = mcpGroupModifier(),
                )
            }
        }
        item(key = "tools") {
            Column(modifier = mcpGroupModifier()) {
                // 段标题行：多选态把「已选 n 项」并入标题；右端纯图标入口原位切换
                // （与模型列表 / 搜索结果计数行同款），进入多选不复用顶栏刷新位。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = EtaSegmentedTitleSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    M3Text(
                        text = if (selectionMode) {
                            stringResource(R.string.mcp_tools_count, server.tools.size) + " · " +
                                stringResource(R.string.media_selected_count, selectedTools.size)
                        } else {
                            stringResource(R.string.mcp_tools_count, server.tools.size)
                        },
                        style = MaterialTheme.typography.titleSmallEmphasized,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    EtaSelectionEntryAction(
                        selectionMode = selectionMode,
                        onToggle = {
                            TouchHaptics.click(view)
                            if (selectionMode) exitSelection() else selectionMode = true
                        },
                        enabled = server.tools.isNotEmpty() || selectionMode,
                    )
                }
                EtaSegmentedColumn {
                    if (server.tools.isEmpty()) {
                        item {
                            EtaSegmentedItemContainer {
                                ListEmptyState(
                                    title = stringResource(R.string.mcp_no_tools),
                                    summary = stringResource(R.string.mcp_refresh_tools_hint),
                                )
                            }
                        }
                    } else {
                        // 每个工具一条独立分段行，首末项自动接管外圆角，符合 KernelSU 分段列表约定。
                        server.tools.forEach { tool ->
                            item(key = tool.name) {
                                McpToolRow(
                                    title = tool.title.ifBlank { tool.name },
                                    summary = toolSummary(tool),
                                    selectionMode = selectionMode,
                                    checked = tool.name in selectedToolNames,
                                    switchChecked = tool.name in server.enabledToolNames,
                                    onToggle = { enabled ->
                                        if (enabled && tool.readOnlyHint != true) {
                                            pendingRiskyTool = tool
                                        } else {
                                            scope.launch(Dispatchers.IO) {
                                                McpServerRepository.setToolEnabled(serverId, tool.name, enabled)
                                            }
                                        }
                                    },
                                    onToggleChecked = {
                                        selectedToolNames = if (tool.name in selectedToolNames) {
                                            selectedToolNames - tool.name
                                        } else {
                                            selectedToolNames + tool.name
                                        }
                                    },
                                    onLongClick = {
                                        if (!selectionMode) {
                                            selectionMode = true
                                            selectedToolNames = setOf(tool.name)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        item(key = "delete") {
            EtaSegmentedColumn(modifier = mcpGroupModifier()) {
                item {
                    McpDestructiveRow(
                        title = stringResource(R.string.mcp_delete_server),
                        summary = stringResource(R.string.mcp_delete_server_summary),
                        onClick = { showDelete = true },
                    )
                }
            }
        }
        item(key = "bottom_spacer", contentType = "spacer") {
            // 多选操作栏悬浮在底部时预留高度，避免遮挡最后一个列表项。
            EtaSelectionBottomSpacer(isSelecting = selectionMode)
        }
    }

    // 批量启停操作栏：共享多选套件的官方 M3E 浮动药丸，底部居中悬浮。
    Box(modifier = Modifier.fillMaxSize()) {
        EtaSelectionBarOverlay(visible = selectionMode) {
            EtaSelectionBar(
                selectedCount = selectedTools.size,
                allSelected = allToolsSelected,
                onSelectAll = {
                    TouchHaptics.click(view)
                    selectedToolNames = if (allToolsSelected) {
                        emptySet()
                    } else {
                        server?.tools?.map { it.name }?.toSet().orEmpty()
                    }
                },
                actions = listOf(
                    // 批量启停：按勾选集合状态自适应（全部已启用 → 停用，否则启用）。
                    EtaSelectionAction(
                        icon = if (allSelectedToolsEnabled) Icons.Rounded.ToggleOff else Icons.Rounded.ToggleOn,
                        contentDescription = stringResource(
                            if (allSelectedToolsEnabled) {
                                R.string.mcp_disable_selected_tools
                            } else {
                                R.string.mcp_enable_selected_tools
                            },
                        ),
                        onClick = {
                            TouchHaptics.click(view)
                            if (allSelectedToolsEnabled) {
                                scope.launch(Dispatchers.IO) {
                                    McpServerRepository.setToolsEnabled(
                                        serverId,
                                        selectedTools.map { it.name },
                                        false,
                                    )
                                }
                            } else {
                                // 只对尚未启用的工具生效；其中含可能改数据的工具时先确认。
                                val toEnable = selectedTools.filterNot { it.name in enabledToolNames }
                                when {
                                    toEnable.isEmpty() -> Unit
                                    toEnable.any { it.readOnlyHint != true } -> {
                                        pendingBatchEnableTools = toEnable.map { it.name }.toSet()
                                    }
                                    else -> {
                                        scope.launch(Dispatchers.IO) {
                                            McpServerRepository.setToolsEnabled(
                                                serverId,
                                                toEnable.map { it.name },
                                                true,
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    ),
                ),
            )
        }
    }

    // 批量启用可能改数据的工具：与单条启用同一口径，执行前二次确认。
    pendingBatchEnableTools?.let { pending ->
        val riskyCount = server?.tools?.count { it.name in pending && it.readOnlyHint != true } ?: 0
        EtaDialog(
            show = true,
            title = stringResource(R.string.mcp_batch_enable_risky_tools),
            summary = stringResource(
                R.string.mcp_batch_enable_risky_tools_summary,
                riskyCount,
                server?.name.orEmpty(),
            ),
            onDismissRequest = { pendingBatchEnableTools = null },
            actions = {
                EtaDialogActions(
                    confirmText = stringResource(R.string.mcp_enable_tool),
                    destructive = true,
                    onCancel = { pendingBatchEnableTools = null },
                    onConfirm = {
                        scope.launch(Dispatchers.IO) {
                            McpServerRepository.setToolsEnabled(serverId, pending, true)
                        }
                        pendingBatchEnableTools = null
                    },
                )
            },
        ) {
        }
    }

    pendingRiskyTool?.let { tool ->
        EtaDialog(
            show = true,
            title = stringResource(R.string.mcp_enable_risky_tool),
            summary = stringResource(R.string.mcp_enable_risky_tool_summary, tool.name, server?.name.orEmpty()),
            onDismissRequest = { pendingRiskyTool = null },
            actions = {
                EtaDialogActions(
                    confirmText = stringResource(R.string.mcp_enable_tool),
                    destructive = true,
                    onCancel = { pendingRiskyTool = null },
                    onConfirm = {
                        scope.launch(Dispatchers.IO) {
                            McpServerRepository.setToolEnabled(serverId, tool.name, true)
                        }
                        pendingRiskyTool = null
                    },
                )
            },
        ) {
        }
    }

    EtaDialog(
        show = showToken,
        title = stringResource(R.string.mcp_update_token),
        summary = stringResource(R.string.mcp_update_token_summary),
        onDismissRequest = { showToken = false },
        actions = {
            EtaDialogActions(
                confirmText = stringResource(R.string.action_save),
                onCancel = { showToken = false },
                onConfirm = {
                    server?.let { current ->
                        scope.launch(Dispatchers.IO) {
                            McpServerRepository.update(
                                current.copy(
                                    authorizationType = if (token.isBlank()) {
                                        McpAuthorizationType.NONE
                                    } else {
                                        McpAuthorizationType.BEARER
                                    },
                                ),
                                bearerToken = token,
                            )
                        }
                        token = ""
                        showToken = false
                    }
                },
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            McpTextField(
                value = token,
                onValueChange = { token = it },
                label = stringResource(R.string.mcp_bearer_token),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
        }
    }

    EtaDialog(
        show = showDelete,
        title = stringResource(R.string.mcp_delete_server),
        summary = stringResource(R.string.mcp_delete_confirm, server?.name.orEmpty()),
        onDismissRequest = { showDelete = false },
        actions = {
            EtaDialogActions(
                confirmText = stringResource(R.string.ui_delete_3755f5),
                destructive = true,
                onCancel = { showDelete = false },
                onConfirm = {
                    scope.launch {
                        withContext(Dispatchers.IO) { McpServerRepository.delete(serverId) }
                        onBack()
                    }
                },
            )
        },
    ) {
    }
}

/**
 * MCP 工具单行：多选态行尾换官方 Checkbox，点按行切勾选、长按进多选；
 * 常规态保持「整行 / 行尾开关都能启停」，可能改数据的工具启用前由页面弹确认。
 */
@Composable
private fun McpToolRow(
    title: String,
    summary: String,
    selectionMode: Boolean,
    checked: Boolean,
    switchChecked: Boolean,
    onToggle: (Boolean) -> Unit,
    onToggleChecked: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    EtaSegmentedRow(
        modifier = modifier.fillMaxWidth(),
        onClick = {
            if (selectionMode) onToggleChecked() else onToggle(!switchChecked)
        },
        onLongClick = onLongClick,
        onLongClickLabel = stringResource(R.string.action_enter_selection),
        content = { M3Text(text = title) },
        supportingContent = { M3Text(text = summary) },
        trailingContent = {
            if (selectionMode) {
                Checkbox(checked = checked, onCheckedChange = { onToggleChecked() })
            } else {
                EtaSwitch(
                    checked = switchChecked,
                    onCheckedChange = { value ->
                        TouchHaptics.toggle(view, value)
                        onToggle(value)
                    },
                )
            }
        },
    )
}

@Composable
private fun toolSummary(tool: McpToolDefinition): String = when {
    tool.readOnlyHint == true -> tool.description.ifBlank { stringResource(R.string.mcp_read_only_tool) }
    else -> tool.description.ifBlank { stringResource(R.string.mcp_may_modify_data) }
}

/** 分段列表分组的统一页边距与组间距（引用项目自适应令牌，不手写数值）。 */
private fun mcpGroupModifier(): Modifier = Modifier.padding(
    start = EtaGroupHorizontalPadding,
    end = EtaGroupHorizontalPadding,
    bottom = EtaSegmentedGroupSpacing,
)

/** 顶栏动作：官方 [M3IconButton]。 */
@Composable
private fun McpActionIcon(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    M3IconButton(onClick = onClick, enabled = enabled, shapes = IconButtonDefaults.shapes(), ) {
        Icon(imageVector = icon, contentDescription = contentDescription)
    }
}

/** 可点击设置行：官方分段行（onClick 重载自带涟漪与语义）。 */
@Composable
private fun McpClickableRow(
    title: String,
    summary: String,
    onClick: () -> Unit,
    leading: (@Composable () -> Unit)? = null,
) {
    EtaSegmentedRow(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        leadingContent = leading,
        content = { M3Text(text = title) },
        supportingContent = {
            M3Text(text = summary)
        },
        trailingContent = {
            EtaTrailingChevron()
        },
    )
}

/** 破坏性设置行（删除）：用 error 色强调破坏性。 */
@Composable
private fun McpDestructiveRow(
    title: String,
    summary: String,
    onClick: () -> Unit,
) {
    EtaSegmentedRow(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        leadingContent = {
            // 破坏性行首图标统一走 PreferenceIcon(destructive)：错误色由组件给，禁用随官方 38%。
            PreferenceIcon(icon = Icons.Rounded.DeleteOutline, destructive = true)
        },
        content = {
            M3Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.error,
            )
        },
        supportingContent = {
            M3Text(
                text = summary,
            )
        },
    )
}

/** 输入框：官方 [OutlinedTextField]。internal：本文件与 McpServerAddScreen 共用。 */
@Composable
internal fun McpTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        label = { M3Text(text = label) },
        singleLine = singleLine,
        keyboardOptions = keyboardOptions,
        visualTransformation = visualTransformation,
    )
}

private fun McpDiscoveryTruncation.summaryRes(): Int = when (this) {
    McpDiscoveryTruncation.TOOL_LIMIT -> R.string.mcp_tools_truncated_tool_limit
    McpDiscoveryTruncation.PAGE_LIMIT -> R.string.mcp_tools_truncated_page_limit
    McpDiscoveryTruncation.SIZE_LIMIT -> R.string.mcp_tools_truncated_size_limit
    McpDiscoveryTruncation.CURSOR_LOOP -> R.string.mcp_tools_truncated_cursor_loop
}
