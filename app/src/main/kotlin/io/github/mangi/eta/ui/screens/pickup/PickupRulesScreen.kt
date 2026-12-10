// 取码识别规则总览：反馈入口、文本规则品牌列表、截图定位词入口、模型修改回滚。
// 规则本体是 SimpleRulePack + PickupWordRulePack；本页只做入口与启停，增删改在子页/弹窗。

package io.github.mangi.eta.ui.screens.pickup

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.pickup.PickupCodeExtractor
import io.github.mangi.eta.agent.pickup.rules.PickupRuleSnapshot
import io.github.mangi.eta.agent.pickup.rules.PickupWordRulePack
import io.github.mangi.eta.agent.pickup.rules.PickupWordRuleRepository
import io.github.mangi.eta.agent.pickup.rules.SimpleBrandRule
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleCategory
import io.github.mangi.eta.agent.pickup.rules.SimpleRulePack
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleRepository
import io.github.mangi.eta.ui.adaptive.EtaClickableRow
import io.github.mangi.eta.ui.adaptive.EtaDialog
import io.github.mangi.eta.ui.adaptive.EtaDialogActions
import io.github.mangi.eta.ui.adaptive.EtaExtendedFab
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSegmentedItemContainer
import io.github.mangi.eta.ui.adaptive.EtaSegmentedTitleSpacing
import io.github.mangi.eta.ui.adaptive.EtaSwitch
import io.github.mangi.eta.ui.adaptive.rememberFabExpandedState
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.PendingImageStrip
import io.github.mangi.eta.ui.model.PendingImageUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@Composable
internal fun PickupRulesScreen(
    onBack: () -> Unit,
    onOpenBrand: (String) -> Unit,
    onOpenWords: () -> Unit,
    onAskAssistant: (String, List<String>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val fabExpanded by rememberFabExpandedState(listState)

    var textPack by remember { mutableStateOf<SimpleRulePack?>(null) }
    var wordPack by remember { mutableStateOf<PickupWordRulePack?>(null) }
    var showFeedback by remember { mutableStateOf(false) }
    var feedbackText by remember { mutableStateOf("") }
    var feedbackExpected by remember { mutableStateOf("") }
    var showNewBrand by remember { mutableStateOf(false) }
    var newBrandName by remember { mutableStateOf("") }
    var newBrandKeywords by remember { mutableStateOf("") }
    var newBrandCategory by remember { mutableStateOf(SimpleRuleCategory.EXPRESS) }
    var showRestoreConfirm by remember { mutableStateOf(false) }
    var snapshotAvailable by remember { mutableStateOf(false) }
    var feedbackImages by remember { mutableStateOf<List<PendingImageUi>>(emptyList()) }

    val feedbackImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(MAX_FEEDBACK_IMAGES),
    ) { uris ->
        uris.forEach { uri ->
            // 与聊天输入区同一套 URI 授权策略：先拿持久读权限，发送落盘后由 attach 流程释放。
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
        val known = feedbackImages.mapTo(mutableSetOf()) { it.uri }
        val additions = uris.map { it.toString() }
            .filterNot { it in known }
            .map { uri ->
                PendingImageUi(
                    id = "img-${UUID.randomUUID()}",
                    uri = uri,
                    // 预览缓存以 dataUrl 为键：用各自的 URI，避免多张图共用空串命中同一张缩略图。
                    dataUrl = uri,
                    mimeType = "",
                )
            }
        feedbackImages = (feedbackImages + additions).take(MAX_FEEDBACK_IMAGES)
    }

    fun reload() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                SimpleRuleRepository(context.applicationContext).load() to
                    PickupWordRuleRepository(context.applicationContext).load()
            }
            textPack = loaded.first
            wordPack = loaded.second
            snapshotAvailable = PickupRuleSnapshot.exists(context)
        }
    }

    LaunchedEffect(Unit) { reload() }
    LifecycleResumeEffect(Unit) {
        reload()
        onPauseOrDispose { }
    }

    EtaScaffoldPage(
        title = stringResource(R.string.settings_pickup_rules_title),
        onBack = onBack,
        listState = listState,
        floatingActionButton = {
            EtaExtendedFab(
                text = stringResource(R.string.pickup_rules_add_brand),
                icon = Icons.Rounded.Add,
                expanded = fabExpanded,
                onClick = {
                    newBrandName = ""
                    newBrandKeywords = ""
                    newBrandCategory = SimpleRuleCategory.EXPRESS
                    showNewBrand = true
                },
            )
        },
    ) {
        item(key = "feedback") {
            EtaSegmentedColumn(
                modifier = Modifier.padding(horizontal = EtaGroupHorizontalPadding),
                title = stringResource(R.string.pickup_rules_group_feedback),
            ) {
                item {
                    EtaClickableRow(
                        title = stringResource(R.string.pickup_rules_feedback_title),
                        summary = stringResource(R.string.pickup_rules_feedback_summary),
                        onClick = { showFeedback = true },
                    )
                }
            }
        }

        val brands = textPack?.brands.orEmpty()
        item(key = "templates") {
            EtaSegmentedColumn(
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    top = EtaSegmentedGroupSpacing,
                ),
                title = stringResource(R.string.pickup_rules_group_templates),
            ) {
                if (brands.isEmpty()) {
                    // 空态本身是该组唯一的「卡片」：必须按 surface 参与首/末圆角计算，
                    // 否则会拿到分段内圆角（4dp），与上方分组卡片的外圆角对不上。
                    item {
                        EtaSegmentedItemContainer(modifier = Modifier.fillMaxWidth()) {
                            ListEmptyState(
                                title = stringResource(R.string.pickup_rules_empty_title),
                                summary = stringResource(R.string.pickup_rules_empty_summary),
                            )
                        }
                    }
                } else {
                    brands.forEach { brand ->
                        item(key = brand.id) {
                            BrandRow(
                                brand = brand,
                                onOpen = { onOpenBrand(brand.id) },
                                onEnabledChange = { enabled ->
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            SimpleRuleRepository(context.applicationContext).update { pack ->
                                                pack.copy(
                                                    brands = pack.brands.map {
                                                        if (it.id == brand.id) it.copy(enabled = enabled) else it
                                                    },
                                                )
                                            }
                                        }
                                        reload()
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        item(key = "words") {
            val words = wordPack
            EtaSegmentedColumn(
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    top = EtaSegmentedGroupSpacing,
                ),
                title = stringResource(R.string.pickup_rules_group_words),
            ) {
                item {
                    EtaClickableRow(
                        title = stringResource(R.string.pickup_rules_words_entry),
                        summary = words?.let {
                            stringResource(
                                R.string.pickup_rules_words_summary,
                                it.foodKeywords.size,
                                it.expressKeywords.size,
                                it.auxiliaryKeywords.size,
                            )
                        },
                        onClick = onOpenWords,
                    )
                }
            }
        }

        item(key = "restore") {
            EtaSegmentedColumn(
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    top = EtaSegmentedGroupSpacing,
                ),
            ) {
                item {
                    EtaClickableRow(
                        title = stringResource(R.string.pickup_rules_restore_backup),
                        summary = stringResource(
                            if (snapshotAvailable) {
                                R.string.pickup_rules_restore_backup_summary
                            } else {
                                R.string.pickup_rules_restore_backup_empty
                            },
                        ),
                        enabled = snapshotAvailable,
                        onClick = { showRestoreConfirm = true },
                    )
                }
            }
        }

        item(key = "bottom_spacer") {
            Column(modifier = Modifier.padding(bottom = EtaSegmentedGroupSpacing)) {}
        }
    }

    if (showFeedback) {
        FeedbackDialog(
            rawText = feedbackText,
            expectedCode = feedbackExpected,
            images = feedbackImages,
            onRawTextChange = { feedbackText = it },
            onExpectedChange = { feedbackExpected = it },
            onPickImages = {
                feedbackImagePicker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                )
            },
            onRemoveImage = { id -> feedbackImages = feedbackImages.filterNot { it.id == id } },
            onDismiss = { showFeedback = false },
            onSend = {
                val summary = textPack?.let(PickupRuleFeedbackPrompts::packSummary).orEmpty()
                val words = wordPack?.let(PickupRuleFeedbackPrompts::wordSummary).orEmpty()
                // 只有截图时原文为空：用占位文案告诉模型直接看图。
                val raw = PickupRuleFeedbackPrompts.truncateRaw(feedbackText).ifBlank {
                    context.getString(R.string.pickup_rules_feedback_text_none)
                }
                val imageCount = feedbackImages.size
                val prompt = buildString {
                    append(
                        context.getString(
                            R.string.pickup_rules_feedback_prompt,
                            raw,
                            feedbackExpected.ifBlank {
                                context.getString(R.string.pickup_rules_feedback_expected_none)
                            },
                            summary,
                            words,
                        ),
                    )
                    if (imageCount > 0) {
                        append("\n\n")
                        append(context.getString(R.string.pickup_rules_feedback_images_note, imageCount))
                    }
                }
                val imageUris = feedbackImages.map { it.uri }
                showFeedback = false
                feedbackText = ""
                feedbackExpected = ""
                feedbackImages = emptyList()
                onAskAssistant(prompt, imageUris)
            },
        )
    }

    if (showNewBrand) {
        NewBrandDialog(
            name = newBrandName,
            keywords = newBrandKeywords,
            category = newBrandCategory,
            onNameChange = { newBrandName = it },
            onKeywordsChange = { newBrandKeywords = it },
            onCategoryChange = { newBrandCategory = it },
            onDismiss = { showNewBrand = false },
            onConfirm = {
                val name = newBrandName.trim()
                val keywords = splitKeywords(newBrandKeywords)
                showNewBrand = false
                scope.launch {
                    val failure = withContext(Dispatchers.IO) {
                        val brand = SimpleBrandRule(
                            id = UUID.randomUUID().toString(),
                            category = newBrandCategory,
                            name = name,
                            keywords = keywords,
                        )
                        SimpleRuleRepository(context.applicationContext).update { pack ->
                            pack.copy(brands = pack.brands + brand)
                        }
                    }.exceptionOrNull()
                    if (failure != null) {
                        Toast.makeText(context, failure.message, Toast.LENGTH_SHORT).show()
                    }
                    reload()
                }
            },
        )
    }

    if (showRestoreConfirm) {
        EtaDialog(
            show = true,
            title = stringResource(R.string.pickup_rules_restore_title),
            summary = stringResource(R.string.pickup_rules_restore_message),
            onDismissRequest = { showRestoreConfirm = false },
            actions = {
                EtaDialogActions(
                    confirmText = stringResource(R.string.pickup_rules_restore_confirm),
                    onCancel = { showRestoreConfirm = false },
                    onConfirm = {
                        showRestoreConfirm = false
                        scope.launch {
                            val restored = withContext(Dispatchers.IO) {
                                val snapshot = PickupRuleSnapshot.read(context.applicationContext)
                                    ?: return@withContext false
                                SimpleRuleRepository(context.applicationContext).save(snapshot.first)
                                PickupWordRuleRepository(context.applicationContext).save(snapshot.second)
                                PickupCodeExtractor.reloadWordRules()
                                true
                            }
                            Toast.makeText(
                                context,
                                if (restored) R.string.pickup_rules_restore_done else R.string.pickup_rules_restore_failed,
                                Toast.LENGTH_SHORT,
                            ).show()
                            reload()
                        }
                    },
                )
            },
        )
    }
}

@Composable
private fun BrandRow(
    brand: SimpleBrandRule,
    onOpen: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
) {
    EtaClickableRow(
        title = brand.name,
        summary = stringResource(
            R.string.pickup_rules_brand_summary,
            brand.category.resultType,
            brand.templates.size,
        ),
        onClick = onOpen,
        endActions = {
            EtaSwitch(checked = brand.enabled, onCheckedChange = onEnabledChange)
        },
    )
}

@Composable
private fun FeedbackDialog(
    rawText: String,
    expectedCode: String,
    images: List<PendingImageUi>,
    onRawTextChange: (String) -> Unit,
    onExpectedChange: (String) -> Unit,
    onPickImages: () -> Unit,
    onRemoveImage: (String) -> Unit,
    onDismiss: () -> Unit,
    onSend: () -> Unit,
) {
    EtaDialog(
        show = true,
        title = stringResource(R.string.pickup_rules_feedback_dialog_title),
        summary = stringResource(R.string.pickup_rules_feedback_privacy),
        onDismissRequest = onDismiss,
        actions = {
            EtaDialogActions(
                confirmText = stringResource(R.string.pickup_rules_feedback_send),
                confirmEnabled = rawText.isNotBlank() || images.isNotEmpty(),
                onCancel = onDismiss,
                onConfirm = onSend,
            )
        },
        content = {
            OutlinedTextField(
                value = rawText,
                onValueChange = onRawTextChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.pickup_rules_feedback_text_label)) },
                minLines = 4,
                maxLines = 8,
            )
            OutlinedTextField(
                value = expectedCode,
                onValueChange = onExpectedChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.pickup_rules_feedback_expected_label)) },
                singleLine = true,
            )
            if (images.isNotEmpty()) {
                PendingImageStrip(images = images, onRemoveImage = onRemoveImage)
            }
            TextButton(onClick = onPickImages) {
                Icon(imageVector = Icons.Rounded.AddPhotoAlternate, contentDescription = null)
                Text(
                    text = stringResource(R.string.pickup_rules_feedback_attach_images),
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        },
    )
}

@Composable
private fun NewBrandDialog(
    name: String,
    keywords: String,
    category: SimpleRuleCategory,
    onNameChange: (String) -> Unit,
    onKeywordsChange: (String) -> Unit,
    onCategoryChange: (SimpleRuleCategory) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    EtaDialog(
        show = true,
        title = stringResource(R.string.pickup_rules_brand_new_title),
        onDismissRequest = onDismiss,
        actions = {
            EtaDialogActions(
                confirmText = stringResource(R.string.action_save),
                confirmEnabled = name.isNotBlank(),
                onCancel = onDismiss,
                onConfirm = onConfirm,
            )
        },
        content = {
            OutlinedTextField(
                value = name,
                onValueChange = onNameChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.pickup_rules_brand_name_label)) },
                singleLine = true,
            )
            OutlinedTextField(
                value = keywords,
                onValueChange = onKeywordsChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.pickup_rules_brand_keywords_label)) },
                singleLine = true,
            )
            Text(
                text = stringResource(R.string.pickup_rules_brand_category_label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SimpleRuleCategory.entries.forEach { entry ->
                    FilterChip(
                        selected = category == entry,
                        onClick = { onCategoryChange(entry) },
                        label = { Text(entry.resultType) },
                    )
                }
            }
        },
    )
}

internal fun splitKeywords(raw: String): List<String> =
    raw.split(',', '，', '、')
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()

/** 反馈随附截图上限：足够定位一条通知/页面，又不超过常见多模态模型的单次图片数。 */
private const val MAX_FEEDBACK_IMAGES = 4