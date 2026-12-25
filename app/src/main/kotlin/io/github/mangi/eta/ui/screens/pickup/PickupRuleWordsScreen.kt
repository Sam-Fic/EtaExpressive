// 截图 OCR 的三组定位词管理：餐食 / 快递 / 辅助锚点。
// 定位词不参与文本模板；保存后通过 PickupCodeExtractor.reloadWordRules() 立即刷新
// 已缓存的两步引擎，否则要等进程重启才生效。

package io.github.mangi.eta.ui.screens.pickup

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.pickup.PickupCodeExtractor
import io.github.mangi.eta.agent.pickup.rules.PickupRuleValidation
import io.github.mangi.eta.agent.pickup.rules.PickupWordRule
import io.github.mangi.eta.agent.pickup.rules.PickupWordRulePack
import io.github.mangi.eta.agent.pickup.rules.PickupWordRuleRepository
import io.github.mangi.eta.agent.pickup.rules.WordType
import io.github.mangi.eta.ui.adaptive.EtaClickableRow
import io.github.mangi.eta.ui.adaptive.EtaDialog
import io.github.mangi.eta.ui.adaptive.EtaDialogActions
import io.github.mangi.eta.ui.adaptive.EtaExtendedFab
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSwitch
import io.github.mangi.eta.ui.adaptive.rememberFabExpandedState
import io.github.mangi.eta.ui.haptics.TouchHaptics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PickupRuleWordsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val listState = rememberLazyListState()
    val fabExpanded by rememberFabExpandedState(listState)

    var pack by remember { mutableStateOf<PickupWordRulePack?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var editingWord by remember { mutableStateOf<Pair<WordType, PickupWordRule>?>(null) }
    var editorType by remember { mutableStateOf(WordType.EXPRESS) }
    var editorWord by remember { mutableStateOf("") }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    fun reload() {
        scope.launch {
            pack = withContext(Dispatchers.IO) {
                PickupWordRuleRepository(context.applicationContext).load()
            }
        }
    }

    LaunchedEffect(Unit) { reload() }
    LifecycleResumeEffect(Unit) {
        reload()
        onPauseOrDispose { }
    }

    fun openCreate() {
        editingWord = null
        editorType = WordType.EXPRESS
        editorWord = ""
        showEditor = true
    }

    fun openEdit(type: WordType, word: PickupWordRule) {
        editingWord = type to word
        editorType = type
        editorWord = word.word
        showEditor = true
    }

    fun save() {
        val word = editorWord.trim()
        if (word.isEmpty()) return
        val existing = editingWord
        val type = existing?.first ?: editorType
        showEditor = false
        scope.launch {
            val failure = runCatching {
                withContext(Dispatchers.IO) {
                    PickupWordRuleRepository(context.applicationContext).update(type) { words ->
                        if (existing == null) {
                            if (words.any { it.word.equals(word, ignoreCase = true) }) {
                                error("定位词已存在：$word")
                            }
                            words + PickupWordRule(word = word)
                        } else {
                            words.map {
                                if (it.id == existing.second.id) it.copy(word = word) else it
                            }
                        }
                    }
                }
            }.exceptionOrNull()
            if (failure != null) {
                Toast.makeText(context, failure.message, Toast.LENGTH_SHORT).show()
            }
            PickupCodeExtractor.reloadWordRules()
            reload()
        }
    }

    fun setEnabled(type: WordType, word: PickupWordRule, enabled: Boolean) {
        scope.launch {
            withContext(Dispatchers.IO) {
                PickupWordRuleRepository(context.applicationContext).update(type) { words ->
                    words.map { if (it.id == word.id) it.copy(enabled = enabled) else it }
                }
            }
            PickupCodeExtractor.reloadWordRules()
            reload()
        }
    }

    EtaScaffoldPage(
        title = stringResource(R.string.pickup_rules_words_title),
        onBack = onBack,
        listState = listState,
        floatingActionButton = {
            EtaExtendedFab(
                text = stringResource(R.string.pickup_rules_words_add),
                icon = Icons.Rounded.Add,
                expanded = fabExpanded,
                onClick = ::openCreate,
            )
        },
    ) {
        pack?.let { current ->
            WordType.entries.forEach { type ->
                item(key = type.name) {
                    EtaSegmentedColumn(
                        modifier = Modifier.padding(
                            start = EtaGroupHorizontalPadding,
                            end = EtaGroupHorizontalPadding,
                            top = EtaSegmentedGroupSpacing,
                        ),
                        title = wordTypeTitle(type),
                    ) {
                        PickupRuleValidation.wordsOf(current, type).forEach { word ->
                            item(key = word.id) {
                                EtaClickableRow(
                                    title = word.word,
                                    onClick = { openEdit(type, word) },
                                    endActions = {
                                        EtaSwitch(
                                            checked = word.enabled,
                                            onCheckedChange = { enabled ->
                                                TouchHaptics.toggle(view, enabled)
                                                setEnabled(type, word, enabled)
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

    if (showEditor) {
        val editing = editingWord
        EtaDialog(
            show = true,
            title = stringResource(
                if (editing == null) R.string.pickup_rules_words_new_title
                else R.string.pickup_rules_words_edit_title,
            ),
            onDismissRequest = { showEditor = false },
            actions = {
                EtaDialogActions(
                    confirmText = stringResource(R.string.action_save),
                    confirmEnabled = editorWord.isNotBlank(),
                    onCancel = { showEditor = false },
                    onConfirm = { save() },
                )
            },
            content = {
                if (editing == null) {
                    Text(text = stringResource(R.string.pickup_rules_words_type_label))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WordType.entries.forEach { type ->
                            FilterChip(
                                selected = editorType == type,
                                onClick = { editorType = type },
                                label = { Text(wordTypeTitle(type)) },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = editorWord,
                    onValueChange = { editorWord = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.pickup_rules_words_label)) },
                    singleLine = true,
                )
                if (editing != null) {
                    TextButton(onClick = {
                        showEditor = false
                        showDeleteConfirm = true
                    }) {
                        Text(
                            text = stringResource(R.string.pickup_rules_words_delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
        )
    }

    if (showDeleteConfirm) {
        val editing = editingWord
        EtaDialog(
            show = true,
            title = stringResource(R.string.pickup_rules_words_delete_title),
            summary = stringResource(R.string.pickup_rules_words_delete_message),
            onDismissRequest = { showDeleteConfirm = false },
            actions = {
                EtaDialogActions(
                    confirmText = stringResource(R.string.action_delete),
                    destructive = true,
                    onCancel = { showDeleteConfirm = false },
                    onConfirm = {
                        showDeleteConfirm = false
                        showEditor = false
                        if (editing != null) {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    PickupWordRuleRepository(context.applicationContext).update(editing.first) { words ->
                                        words.filterNot { it.id == editing.second.id }
                                    }
                                }
                                PickupCodeExtractor.reloadWordRules()
                                reload()
                            }
                        }
                    },
                )
            },
        )
    }
}

@Composable
private fun wordTypeTitle(type: WordType): String = stringResource(
    when (type) {
        WordType.FOOD -> R.string.pickup_rules_words_food
        WordType.EXPRESS -> R.string.pickup_rules_words_express
        WordType.AUXILIARY -> R.string.pickup_rules_words_auxiliary
    },
)