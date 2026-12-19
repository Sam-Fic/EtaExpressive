package io.github.mangi.eta.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SelectableDropdownMenuItem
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.remote.RemoteAgentOption
import io.github.mangi.eta.agent.remote.RemoteDirectoryEntry
import io.github.mangi.eta.agent.remote.RemoteHost
import io.github.mangi.eta.agent.remote.RemoteHostBlocker
import io.github.mangi.eta.agent.remote.RemotePath
import io.github.mangi.eta.ui.adaptive.EtaDialog
import io.github.mangi.eta.ui.adaptive.EtaDialogActions
import io.github.mangi.eta.ui.adaptive.EtaDimens
import io.github.mangi.eta.ui.adaptive.EtaLoadingSlot
import io.github.mangi.eta.ui.adaptive.EtaMenuItemShapes
import io.github.mangi.eta.ui.haptics.TouchHaptics
import kotlinx.coroutines.launch

/**
 * 「+」在需要挑目标的协议上弹出的三步选择器：机器 → 目录 → agent。
 *
 * 为什么是一个对话框而不是三个页面：三样东西互相约束（换机器要重选目录、目录决定
 * 会话的 cwd、agent 决定能跑什么），分成三页会让「回去改一个」变成三次返回。
 * 挤在一屏里，改哪一项都只多一次点击。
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
    val view = LocalView.current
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
        enter(host.roots.firstOrNull())
    }

    val canCreate = !creating &&
        selectedHost?.spawnable == true &&
        directory != null &&
        agentId != null

    EtaDialog(
        show = true,
        title = stringResource(R.string.remote_new_session_title),
        // 服务器可能刚被删掉（列表还在刷新）：空串会留一行空白，直接不给。
        summary = serverName.takeIf { it.isNotBlank() },
        // 建的过程中不许点外部或返回键关掉：会话已经在服务端建出来了，
        // 这时关窗会留下一条用户不知道存在的会话。
        onDismissRequest = { if (!creating) onDismiss() },
        actions = {
            EtaDialogActions(
                confirmText = if (creating) {
                    stringResource(R.string.remote_new_session_creating)
                } else {
                    stringResource(R.string.remote_new_session_create)
                },
                // 触感由 EtaDialogActions 自己打，这里不再补一次（会震两下）。
                onCancel = onDismiss,
                onConfirm = {
                    val host = hostId
                    val path = directory
                    val agent = agentId
                    if (host != null && path != null && agent != null && !creating) {
                        TouchHaptics.click(view)
                        creating = true
                        createError = null
                        scope.launch {
                            runCatching { onSpawn(host, path, agent) }
                                .onFailure { createError = it.message ?: "" }
                            creating = false
                        }
                    }
                },
                cancelEnabled = !creating,
                confirmEnabled = canCreate,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(EtaDimens.SpaceSm)) {
            val loaded = hosts
            when {
                loaded == null -> {
                    val failure = hostsError
                    if (failure != null) {
                        LoadError(failure) { hostsAttempt += 1 }
                    } else {
                        LoadingRow()
                    }
                }

                loaded.isEmpty() -> Text(
                    text = stringResource(R.string.remote_new_session_no_hosts),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )

                else -> {
                    HostField(
                        label = stringResource(R.string.remote_new_session_host),
                        hosts = loaded,
                        selected = selectedHost,
                        onSelect = ::selectHost,
                    )
                    DirectoryField(
                        label = stringResource(R.string.remote_new_session_directory),
                        path = directory,
                        roots = selectedHost?.roots.orEmpty(),
                        entries = entries,
                        loading = entriesLoading,
                        error = entriesError,
                        onEnter = ::enter,
                        onRetry = { dirAttempt += 1 },
                    )
                    AgentField(
                        label = stringResource(R.string.remote_new_session_agent),
                        agents = selectedHost?.agents.orEmpty(),
                        selectedId = agentId,
                        onSelect = { agentId = it },
                    )
                }
            }

            val blocker = selectedHost?.blocker
            if (blocker != null) {
                Text(
                    text = stringResource(blocker.labelRes()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            val failure = createError
            if (failure != null) {
                // 一句「失败」+ 服务端原话。两者之间只差 4dp：它们是一句话的两截，
                // 不是两段并列的信息。
                Column(verticalArrangement = Arrangement.spacedBy(EtaDimens.SpaceXs)) {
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

@Composable
private fun LoadingRow() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = EtaDimens.SpaceMd),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EtaDimens.SpaceSm),
    ) {
        // 无分母的短等待走官方约定（RULES §2.4），不自绘转圈；行内尺寸统一 20dp。
        EtaLoadingSlot(progress = null, size = EtaDimens.DenseIconSize)
        Text(stringResource(R.string.remote_new_session_loading))
    }
}

/** 机器下拉。建不了的机器**仍然显示**——「这台机器为什么不能用」本身就是信息。 */
@Composable
private fun HostField(
    label: String,
    hosts: List<RemoteHost>,
    selected: RemoteHost?,
    onSelect: (RemoteHost) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val view = LocalView.current
    // 建不了的机器在选中项里也把原因带出来，否则用户只会看到一个「选了但建不了」的名字。
    val blockerText = selected?.blocker?.let { stringResource(it.labelRes()) }
    val selectedText = when {
        selected == null -> stringResource(R.string.remote_new_session_loading)
        blockerText != null -> "${selected.name} · $blockerText"
        else -> selected.name
    }
    Box {
        SubAgentChoiceField(
            label = label,
            value = selectedText,
            enabled = hosts.isNotEmpty(),
            description = label,
            onClick = {
                TouchHaptics.click(view)
                expanded = true
            },
        )
        SubAgentDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            itemCount = hosts.size,
            selectableMenu = true,
        ) {
            hosts.forEachIndexed { index, host ->
                // 文案先在组合外面算好：`supportingText` 是 `(@Composable () -> Unit)?`，
                // 在 `?.let` 里直接调 stringResource 会把「这个 lambda 是不是 @Composable」
                // 交给类型推导去猜。
                val reason = host.blocker?.let { stringResource(it.labelRes()) }
                SelectableDropdownMenuItem(
                    selected = host.id == selected?.id,
                    onClick = {
                        TouchHaptics.click(view)
                        expanded = false
                        // 建不了的机器点了也不切换：让它可见是为了说明原因，
                        // 不是为了让人选中之后再被拒一次。
                        if (host.spawnable) onSelect(host)
                    },
                    shapes = EtaMenuItemShapes(index, hosts.size),
                    text = {
                        Text(
                            text = host.name,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (host.spawnable) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    },
                    supportingText = reason?.let { subtitle -> { Text(text = subtitle) } },
                    selectedLeadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = null,
                            modifier = Modifier.size(MenuDefaults.LeadingIconSize),
                        )
                    },
                )
            }
        }
    }
}

/**
 * 目录：根切换（多根时）+ 当前路径 + 上一级 + 子目录列表。
 *
 * **没有「选中」这个动作**——当前所在的目录就是新建位置。少一次点击，也少一个
 * 「选中了但没确认」的状态。
 */
@Composable
private fun DirectoryField(
    label: String,
    path: String?,
    roots: List<String>,
    entries: List<RemoteDirectoryEntry>,
    loading: Boolean,
    error: String?,
    onEnter: (String) -> Unit,
    onRetry: () -> Unit,
) {
    // 上一级到根为止：再往上就出了服务端允许建会话的范围，走出去只会被拒。
    val up = remember(path, roots) {
        val current = path
        if (current == null) {
            null
        } else {
            RemotePath.parent(current)?.takeIf { RemotePath.inside(it, roots) }
        }
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        // 多个 root 时，「上一级」是走不到另一个 root 的（`parent` 只沿同一支往上）。
        // 没有这一行，第二根以后的目录在界面上根本到不了。
        if (roots.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(EtaDimens.SpaceXs),
            ) {
                roots.forEach { root ->
                    // 当前所在的那个 root 置灰：它就是「你在哪儿」，点了也没得可换。
                    TextButton(
                        onClick = { onEnter(root) },
                        enabled = root != path,
                    ) {
                        Text(
                            text = root,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = label, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = path ?: "—",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = { if (up != null) onEnter(up) }, enabled = up != null) {
                Icon(
                    imageVector = Icons.Rounded.ArrowUpward,
                    contentDescription = stringResource(R.string.remote_new_session_up),
                    modifier = Modifier.size(EtaDimens.DenseIconSize),
                )
            }
        }
        HorizontalDivider()
        when {
            loading -> LoadingRow()

            error != null -> LoadError(error, onRetry)

            entries.none { it.isDirectory } -> Text(
                text = stringResource(R.string.remote_new_session_empty_directory),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = EtaDimens.SpaceMd),
            )

            else -> LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 232.dp)) {
                // 选的是「在哪建」，不是「建什么文件」——文件留给后面的文件树。
                items(entries.filter { it.isDirectory }, key = { it.path }) { entry ->
                    ListItem(
                        onClick = { onEnter(entry.path) },
                        leadingContent = {
                            Icon(
                                imageVector = Icons.Rounded.Folder,
                                contentDescription = null,
                                modifier = Modifier.size(EtaDimens.DenseIconSize),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        },
                        content = {
                            Text(
                                text = entry.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        // 尾槽恒给 lambda：非 git 目录渲染空，宽度自然为 0，
                        // 不必在 `(@Composable () -> Unit)?` 上做条件表达式。
                        trailingContent = {
                            if (entry.isGitRepo) {
                                Text(
                                    text = stringResource(R.string.remote_new_session_git_repo),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun AgentField(
    label: String,
    agents: List<RemoteAgentOption>,
    selectedId: String?,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val view = LocalView.current
    val selected = agents.firstOrNull { it.id == selectedId }
    Box {
        SubAgentChoiceField(
            label = label,
            value = selected?.label ?: stringResource(R.string.remote_new_session_loading),
            enabled = agents.isNotEmpty(),
            description = label,
            onClick = {
                TouchHaptics.click(view)
                expanded = true
            },
        )
        SubAgentDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            itemCount = agents.size,
            selectableMenu = true,
        ) {
            agents.forEachIndexed { index, agent ->
                SubAgentSelectionItem(
                    text = agent.label,
                    selected = agent.id == selectedId,
                    index = index,
                    count = agents.size,
                    onClick = {
                        expanded = false
                        onSelect(agent.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun LoadError(detail: String?, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = EtaDimens.SpaceSm),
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
