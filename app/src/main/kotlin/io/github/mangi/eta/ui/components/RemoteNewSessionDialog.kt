package io.github.mangi.eta.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.remote.RemoteDirectoryEntry
import io.github.mangi.eta.agent.remote.RemoteHost
import io.github.mangi.eta.agent.remote.RemoteHostBlocker
import io.github.mangi.eta.agent.remote.RemotePath
import io.github.mangi.eta.ui.adaptive.EtaClickableRow
import io.github.mangi.eta.ui.adaptive.EtaDialog
import io.github.mangi.eta.ui.adaptive.EtaDialogActions
import io.github.mangi.eta.ui.adaptive.EtaDimens
import io.github.mangi.eta.ui.adaptive.EtaLoadingSlot
import io.github.mangi.eta.ui.adaptive.EtaPickerSheet
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedDropdownRow
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGap
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSegmentedItem
import io.github.mangi.eta.ui.adaptive.EtaSegmentedItemContainer
import io.github.mangi.eta.ui.adaptive.EtaSegmentedRow
import io.github.mangi.eta.ui.adaptive.EtaTooltipIconButton
import io.github.mangi.eta.ui.adaptive.EtaTrailingChevron
import kotlinx.coroutines.launch

/**
 * 「+」在需要挑目标的协议上弹出的三步选择器：机器 → 目录 → agent。
 *
 * 为什么是一个对话框而不是三个页面：三样东西互相约束（换机器要重选目录、目录决定
 * 会话的 cwd、agent 决定能跑什么），分成三页会让「回去改一个」变成三次返回。
 * 主界面只放三个当前值（与设置页同款的分段卡片行），目录浏览这种长列表选择交给
 * 底部面板承载，避免把滚动列表塞进弹窗里。
 *
 * 界面只负责取值与展示，**不判断业务边界**：能不能建、目录到哪儿为止，全由
 * `RemoteCoordinator` 背后的适配器给（它才知道允许的根目录与阻塞原因）。
 */
@Composable
internal fun RemoteNewSessionDialog(
    serverName: String,
    /** 读机器清单；失败抛异常，异常 message 直接显示给用户。 */
    loadHosts: suspend () -> List<RemoteHost>,
    loadDirectory: suspend (hostId: String, path: String) -> List<RemoteDirectoryEntry>,
    /** 真正建会话；成功由调用方关闭对话框并落位。 */
    onSpawn: suspend (hostId: String, directory: String, agent: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val latestLoadHosts by rememberUpdatedState(loadHosts)
    val latestLoadDirectory by rememberUpdatedState(loadDirectory)

    // null 与空表含义不同：null 是「还没读到」，空表是「读到了但没有机器」。
    var hosts by remember { mutableStateOf<List<RemoteHost>?>(null) }
    var hostsError by remember { mutableStateOf<String?>(null) }
    var hostsAttempt by remember { mutableStateOf(0) }

    var hostId by remember { mutableStateOf<String?>(null) }
    var directory by remember { mutableStateOf<String?>(null) }
    var dirAttempt by remember { mutableStateOf(0) }
    var entries by remember { mutableStateOf<List<RemoteDirectoryEntry>>(emptyList()) }
    var entriesLoading by remember { mutableStateOf(false) }
    var entriesError by remember { mutableStateOf<String?>(null) }
    var agentId by remember { mutableStateOf<String?>(null) }

    var creating by remember { mutableStateOf(false) }
    var createError by remember { mutableStateOf<String?>(null) }

    // 目录选择面板的开关与进入前的路径：面板里可以随便走，取消时回到原处，确认才生效。
    var directoryPickerOpen by remember { mutableStateOf(false) }
    var directoryBeforePicker by remember { mutableStateOf<String?>(null) }

    /**
     * 换目录（含换机器、点进子目录、回上一级、切 root）的唯一入口。
     *
     * `entriesLoading` 必须在这里**同步**置起：等到 `LaunchedEffect` 跑起来再置，
     * 中间会有一帧「空列表 + 不在加载」，界面闪一下「这里没有子目录」。
     *
     * 路径没变就整段跳过——否则会把 `entries` 清空、把 loading 置起，而
     * `LaunchedEffect` 的键（[directory]）没变不会重跑，界面就永远停在「读取中」。
     */
    fun enter(path: String?) {
        createError = null
        if (path == directory) return
        directory = path
        entries = emptyList()
        entriesError = null
        entriesLoading = path != null
    }

    LaunchedEffect(hostsAttempt) {
        hostsError = null
        hosts = null
        runCatching { latestLoadHosts() }
            .onSuccess { list ->
                hosts = list
                // 默认落到第一台能建的机器：多半只有一台，省一次点击。
                if (hostId == null) {
                    val first = list.firstOrNull { it.spawnable } ?: list.firstOrNull()
                    hostId = first?.id
                    agentId = first?.agents?.firstOrNull()?.id
                    enter(first?.roots?.firstOrNull())
                }
            }
            .onFailure { hostsError = it.message }
    }

    val selectedHost = hosts?.firstOrNull { it.id == hostId }

    LaunchedEffect(hostId, directory, dirAttempt) {
        val host = hostId
        val path = directory
        if (host == null || path == null) {
            entriesLoading = false
            return@LaunchedEffect
        }
        entriesLoading = true
        entriesError = null
        runCatching { latestLoadDirectory(host, path) }
            .onSuccess { entries = it }
            .onFailure {
                entries = emptyList()
                entriesError = it.message
            }
        entriesLoading = false
    }

    fun selectHost(host: RemoteHost) {
        if (host.id == hostId) return
        hostId = host.id
        agentId = host.agents.firstOrNull()?.id
        val root = host.roots.firstOrNull()
        // 换机器必须无条件清掉上一台机器的目录状态：新 root 与当前路径同串时
        // `enter` 会早退，`directory` 键也没变（靠 `hostId` 键重拉），
        // 不在这里复位就会在重拉完成前闪一帧上一台机器的目录。
        createError = null
        directory = root
        entries = emptyList()
        entriesError = null
        entriesLoading = root != null
    }

    fun openDirectoryPicker() {
        if (directory == null) return
        directoryBeforePicker = directory
        directoryPickerOpen = true
    }

    fun closeDirectoryPicker(apply: Boolean) {
        if (!apply) enter(directoryBeforePicker)
        directoryPickerOpen = false
    }

    EtaDialog(
        show = true,
        title = stringResource(R.string.remote_new_session_title),
        // 服务器可能刚被删掉（列表还在刷新）：空串会留一行空白，直接不给。
        summary = serverName.takeIf { it.isNotBlank() },
        // 建的过程中不许点外部或返回键关掉：会话已经在服务端建出来了，
        // 这时关窗会留下一条用户不知道存在的会话。
        onDismissRequest = { if (!creating) onDismiss() },
        actions = {
            // RULES §2.17：槽位只在自身读到状态时才重组。host / busy / 可建条件都在槽位里
            // 现读 State 派生，不能在内容外层算好再捕获进来——否则按钮会停在首次组合的禁用态。
            val host = hosts?.firstOrNull { it.id == hostId }
            val busy = creating
            EtaDialogActions(
                confirmText = stringResource(
                    if (busy) R.string.remote_new_session_creating else R.string.remote_new_session_create,
                ),
                // 触感由 EtaDialogActions 自己打，回调里不再补一次（会震两下）。
                onCancel = onDismiss,
                onConfirm = {
                    val target = hostId
                    val path = directory
                    val agent = agentId
                    if (target != null && path != null && agent != null && !creating) {
                        creating = true
                        createError = null
                        scope.launch {
                            runCatching { onSpawn(target, path, agent) }
                                .onFailure { createError = it.message ?: "" }
                            creating = false
                        }
                    }
                },
                cancelEnabled = !busy,
                confirmEnabled = !busy &&
                    host?.spawnable == true &&
                    directory != null &&
                    agentId != null,
            )
        },
    ) {
        val loaded = hosts
        when {
            loaded == null -> {
                val failure = hostsError
                if (failure != null) {
                    // 弹窗内的状态占位统一坐分段卡片底板（RULES §2.14 第 2 档）。
                    EtaSegmentedItemContainer {
                        LoadError(failure) { hostsAttempt += 1 }
                    }
                } else {
                    EtaSegmentedItemContainer { LoadingRow() }
                }
            }

            loaded.isEmpty() -> EtaSegmentedItemContainer {
                ListEmptyState(title = stringResource(R.string.remote_new_session_no_hosts))
            }

            else -> {
                val host = loaded.firstOrNull { it.id == hostId }
                val agents = host?.agents.orEmpty()

                Column(verticalArrangement = Arrangement.spacedBy(EtaDimens.SpaceMd)) {
                    // 三个选择项同处一张分段卡片：与设置页同款的外观、行内边距与首末外圆角。
                    // 机器/目录/智能体属于不同维度的参数选择器且混排了下拉与导航行，
                    // 按 RULES §2.15「整组都加」第 2、3 条整组配可区分的前导图标。
                    EtaSegmentedColumn(modifier = Modifier.fillMaxWidth()) {
                        item(key = "host") {
                            // 与设置页职责/任务分工同款：行尾显示当前值（primary），
                            // 阻塞机器的原因作为菜单项第二行，保留可见但不可选。
                            EtaSegmentedDropdownRow(
                                title = stringResource(R.string.remote_new_session_host),
                                items = loaded.map { it.name },
                                selectedIndex = loaded.indexOfFirst { it.id == hostId },
                                onItemSelected = { index ->
                                    loaded.getOrNull(index)
                                        ?.takeIf { it.spawnable }
                                        ?.let(::selectHost)
                                },
                                icon = Icons.Rounded.Dns,
                                description = stringResource(R.string.remote_new_session_host),
                                itemSummaries = loaded.map { option ->
                                    option.blocker?.let { stringResource(it.labelRes()) }
                                },
                                itemEnabled = loaded.map { it.spawnable },
                            )
                        }
                        item(key = "directory") {
                            val directoryEnabled = host?.spawnable == true && directory != null
                            // 行尾箭头表示进入下层目录选择面板；值放副标题承载长路径。
                            EtaClickableRow(
                                title = stringResource(R.string.remote_new_session_directory),
                                summary = directory ?: "—",
                                onClick = ::openDirectoryPicker,
                                enabled = directoryEnabled,
                                leading = {
                                    PreferenceIcon(
                                        icon = Icons.Rounded.Folder,
                                        enabled = directoryEnabled,
                                    )
                                },
                            )
                        }
                        item(key = "agent") {
                            EtaSegmentedDropdownRow(
                                title = stringResource(R.string.remote_new_session_agent),
                                items = agents.map { it.label },
                                selectedIndex = agents.indexOfFirst { it.id == agentId },
                                onItemSelected = { index ->
                                    agents.getOrNull(index)?.let { agentId = it.id }
                                },
                                icon = Icons.Rounded.SmartToy,
                                description = stringResource(R.string.remote_new_session_agent),
                                enabled = host?.spawnable == true && agents.isNotEmpty(),
                            )
                        }
                    }

                    val blocker = host?.blocker
                    if (blocker != null) {
                        Text(
                            text = stringResource(blocker.labelRes()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = EtaDimens.SpaceLg),
                        )
                    }

                    val failure = createError
                    if (failure != null) {
                        // 一句「失败」+ 服务端原话。两者之间只差 4dp：它们是一句话的两截，
                        // 不是两段并列的信息。
                        Column(
                            modifier = Modifier.padding(horizontal = EtaDimens.SpaceLg),
                            verticalArrangement = Arrangement.spacedBy(EtaDimens.SpaceXs),
                        ) {
                            Text(
                                text = stringResource(R.string.remote_new_session_failed),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                            if (failure.isNotBlank()) {
                                Text(
                                    text = failure,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 目录浏览面板放在弹窗之外：长列表有独立的底部面板容器（EtaPickerSheet），
    // 打开期间弹窗内容被遮住，取消恢复原目录、确认采用面板里走到的目录。
    if (directoryPickerOpen) {
        DirectoryPickerSheet(
            path = directory,
            roots = selectedHost?.roots.orEmpty(),
            entries = entries,
            loading = entriesLoading,
            error = entriesError,
            onEnter = ::enter,
            onRetry = { dirAttempt += 1 },
            onDismiss = { closeDirectoryPicker(apply = false) },
            onConfirm = { closeDirectoryPicker(apply = true) },
        )
    }
}

/**
 * 目录浏览面板：当前路径 + 上一级 + 根目录切换（多根时）+ 子目录列表。
 *
 * **没有「选中某一项」这个动作**——当前所在的目录就是新建位置；面板底部的确认即采用。
 * 上一级到根为止：再往上就出了服务端允许建会话的范围，走出去只会被拒。
 */
@Composable
private fun DirectoryPickerSheet(
    path: String?,
    roots: List<String>,
    entries: List<RemoteDirectoryEntry>,
    loading: Boolean,
    error: String?,
    onEnter: (String) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val folders = entries.filter { it.isDirectory }
    val up = remember(path, roots) {
        val current = path
        if (current == null) {
            null
        } else {
            RemotePath.parent(current)?.takeIf { RemotePath.inside(it, roots) }
        }
    }
    // 多个 root 时，「上一级」是走不到另一个 root 的（`parent` 只沿同一支往上），
    // 根切换行提供跨 root 的入口。
    val rootIndex = roots.indexOfFirst { root ->
        path != null && RemotePath.inside(path, listOf(root))
    }

    EtaPickerSheet(
        title = stringResource(R.string.remote_new_session_pick_directory),
        onDismiss = onDismiss,
        actions = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
            TextButton(
                enabled = path != null,
                onClick = onConfirm,
            ) {
                Text(stringResource(R.string.action_confirm))
            }
        },
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp),
        ) {
            item(key = "location") {
                // 根切换与当前路径同卡：它们都是「现在在哪儿」，分成两张卡会显得割裂。
                EtaSegmentedColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = EtaSegmentedGroupSpacing),
                ) {
                    if (roots.size > 1) {
                        item(key = "root") {
                            EtaSegmentedDropdownRow(
                                title = stringResource(R.string.remote_new_session_root),
                                items = roots,
                                selectedIndex = rootIndex,
                                onItemSelected = { index ->
                                    roots.getOrNull(index)?.let(onEnter)
                                },
                            )
                        }
                    }
                    item(key = "path-row") {
                        EtaSegmentedRow(
                            modifier = Modifier.fillMaxWidth(),
                            content = {
                                Text(
                                    text = path ?: "—",
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingContent = {
                                // 图标按钮走统一封装：自带官方 shapes（按压 morph）、触觉与长按 Tooltip，
                                // 不再手搓 IconButton + Icon（RULES §2.5）。
                                EtaTooltipIconButton(
                                    icon = Icons.Rounded.ArrowUpward,
                                    contentDescription = stringResource(R.string.remote_new_session_up),
                                    enabled = up != null,
                                    onClick = { up?.let(onEnter) },
                                )
                            },
                        )
                    }
                }
            }
            when {
                loading -> item(key = "loading") {
                    EtaSegmentedItemContainer { LoadingRow() }
                }

                error != null -> item(key = "error") {
                    EtaSegmentedItemContainer { LoadError(error, onRetry) }
                }

                folders.isEmpty() -> item(key = "empty") {
                    EtaSegmentedItemContainer {
                        ListEmptyState(title = stringResource(R.string.remote_new_session_empty_directory))
                    }
                }

                else -> itemsIndexed(
                    items = folders,
                    key = { _, entry -> entry.path },
                ) { index, entry ->
                    EtaSegmentedItem(index = index, count = folders.size) {
                        FolderPickerRow(
                            entry = entry,
                            modifier = Modifier.padding(
                                bottom = if (index == folders.lastIndex) 0.dp else EtaSegmentedGap,
                            ),
                            onClick = { onEnter(entry.path) },
                        )
                    }
                }
            }
        }
    }
}

/** 目录选择行：KernelSU 式分段行，点击进入该子目录。 */
@Composable
private fun FolderPickerRow(
    entry: RemoteDirectoryEntry,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    EtaSegmentedRow(
        modifier = modifier.fillMaxWidth(),
        onClick = onClick,
        leadingContent = {
            // 文件类型图标属「内容列表的前导位」（RULES §2.15 整组都不加第 4 条），
            // 走 PreferenceIcon 的中性 onSurfaceVariant。
            PreferenceIcon(icon = Icons.Rounded.Folder)
        },
        content = {
            Text(
                text = entry.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        // 点击是进入子目录而不是选中，行尾给导航箭头把「会进下一层」说清。
        trailingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(EtaDimens.TrailingElementGap),
            ) {
                if (entry.isGitRepo) {
                    // 纯信息标记，中性色；只有状态位与动作才是 primary（RULES §2.15）。
                    Text(
                        text = stringResource(R.string.remote_new_session_git_repo),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                EtaTrailingChevron()
            }
        },
    )
}

@Composable
private fun LoadingRow() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(
            horizontal = EtaDimens.SpaceLg,
            vertical = EtaDimens.SpaceMd,
        ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EtaDimens.SpaceSm),
    ) {
        // 无分母的短等待走官方约定（RULES §2.4），不自绘转圈；行内加载槽取 18dp 令牌。
        EtaLoadingSlot(progress = null, size = EtaDimens.InlineLoadingSize)
        Text(
            text = stringResource(R.string.remote_new_session_loading),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LoadError(detail: String?, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(
            horizontal = EtaDimens.SpaceLg,
            vertical = EtaDimens.SpaceMd,
        ),
        verticalArrangement = Arrangement.spacedBy(EtaDimens.SpaceXs),
    ) {
        Text(
            text = stringResource(R.string.remote_new_session_load_failed),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
        if (!detail.isNullOrBlank()) {
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        TextButton(onClick = onRetry) {
            Text(stringResource(R.string.remote_new_session_retry))
        }
    }
}

/** blocker → 文案。放在这里而不是模型里：模型不该知道语言。 */
private fun RemoteHostBlocker.labelRes(): Int = when (this) {
    RemoteHostBlocker.RunnerUpgradeRequired -> R.string.remote_host_upgrade_required
    RemoteHostBlocker.Offline -> R.string.remote_host_offline
    RemoteHostBlocker.NoAgents -> R.string.remote_host_no_agents
    RemoteHostBlocker.NoDirectory -> R.string.remote_host_no_directory
}
