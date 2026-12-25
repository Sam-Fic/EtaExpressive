// 单个取码品牌的详情：品牌字段、模板列表、模板试跑与增删改。
// 规则保存走 SimpleRuleRepository.update（文件锁内读改写），落盘后运行时立即生效。

package io.github.mangi.eta.ui.screens.pickup

import android.widget.Toast
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Checkbox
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
import io.github.mangi.eta.agent.pickup.rules.PickupRuleValidation
import io.github.mangi.eta.agent.pickup.rules.SimpleBrandRule
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleCategory
import io.github.mangi.eta.agent.pickup.rules.SimpleRulePack
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleRepository
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleSource
import io.github.mangi.eta.agent.pickup.rules.SimpleRuleTemplateCompiler
import io.github.mangi.eta.agent.pickup.rules.SimpleTemplateRule
import io.github.mangi.eta.ui.adaptive.EtaClickableRow
import io.github.mangi.eta.ui.adaptive.EtaDialog
import io.github.mangi.eta.ui.adaptive.EtaDialogActions
import io.github.mangi.eta.ui.adaptive.EtaExtendedFab
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSwitch
import io.github.mangi.eta.ui.haptics.TouchHaptics
import io.github.mangi.eta.ui.adaptive.rememberFabExpandedState
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PickupRuleBrandScreen(
    brandId: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val listState = rememberLazyListState()
    val fabExpanded by rememberFabExpandedState(listState)

    var pack by remember { mutableStateOf<SimpleRulePack?>(null) }
    var showBrandEditor by remember { mutableStateOf(false) }
    var brandName by remember { mutableStateOf("") }
    var brandKeywords by remember { mutableStateOf("") }
    var brandPackages by remember { mutableStateOf("") }
    var brandCategory by remember { mutableStateOf(SimpleRuleCategory.EXPRESS) }

    var showTemplateEditor by remember { mutableStateOf(false) }
    var editingTemplate by remember { mutableStateOf<SimpleTemplateRule?>(null) }
    var templateName by remember { mutableStateOf("") }
    var templateText by remember { mutableStateOf("") }
    var templateDigitsOnly by remember { mutableStateOf(false) }
    var templateExcluded by remember { mutableStateOf("") }
    var templateSources by remember { mutableStateOf(defaultSources()) }
    var templateTestText by remember { mutableStateOf("") }
    var templateTestResult by remember { mutableStateOf<String?>(null) }

    var showDeleteBrand by remember { mutableStateOf(false) }
    var showDeleteTemplate by remember { mutableStateOf(false) }

    val brand = pack?.brands?.firstOrNull { it.id == brandId }

    fun reload() {
        scope.launch {
            pack = withContext(Dispatchers.IO) {
                SimpleRuleRepository(context.applicationContext).load()
            }
        }
    }

    LaunchedEffect(Unit) { reload() }
    LifecycleResumeEffect(Unit) {
        reload()
        onPauseOrDispose { }
    }
    LaunchedEffect(pack, brand) {
        if (pack != null && brand == null) onBack()
    }

    fun openBrandEditor() {
        val current = brand ?: return
        brandName = current.name
        brandKeywords = current.keywords.joinToString("，")
        brandPackages = current.packageNames.joinToString("，")
        brandCategory = current.category
        showBrandEditor = true
    }

    fun openTemplateEditor(template: SimpleTemplateRule?) {
        editingTemplate = template
        templateName = template?.name ?: context.getString(R.string.pickup_rules_template_default_name)
        templateText = template?.template ?: ""
        templateDigitsOnly = template?.codeDigitsOnly ?: false
        templateExcluded = template?.excludedWords?.joinToString("，").orEmpty()
        // 空集在规则语义里表示「全部来源」；UI 上按全选展示，避免四个 chip 都不亮的误会。
        templateSources = template?.sources?.takeIf { it.isNotEmpty() } ?: allSources()
        templateTestText = ""
        templateTestResult = null
        showTemplateEditor = true
    }

    fun saveTemplate() {
        val currentBrand = brand ?: return
        val name = templateName.trim()
        val text = templateText.trim()
        val error = PickupRuleValidation.templateError(text, templateDigitsOnly)
        if (name.isEmpty()) {
            Toast.makeText(context, R.string.pickup_rules_template_name_required, Toast.LENGTH_SHORT).show()
            return
        }
        if (error != null) {
            Toast.makeText(context, error, Toast.LENGTH_LONG).show()
            return
        }
        // 空集=全部来源；保存时写成显式全集，避免「全部取消」被误读成「全部来源」。
        val sourceSet = templateSources.ifEmpty { allSources() }
        val excluded = splitKeywords(templateExcluded)
        showTemplateEditor = false
        scope.launch {
            val failure = withContext(Dispatchers.IO) {
                val repository = SimpleRuleRepository(context.applicationContext)
                repository.update { pack ->
                    val brandIndex = pack.brands.indexOfFirst { it.id == currentBrand.id }
                    if (brandIndex < 0) return@update pack
                    val target = pack.brands[brandIndex]
                    val existing = editingTemplate
                    val template = SimpleTemplateRule(
                        id = existing?.id ?: UUID.randomUUID().toString(),
                        name = name,
                        enabled = existing?.enabled ?: true,
                        template = text,
                        codeDigitsOnly = templateDigitsOnly,
                        excludedWords = excluded,
                        sources = sourceSet,
                    )
                    val templates = if (existing == null) {
                        target.templates + template
                    } else {
                        target.templates.map { if (it.id == template.id) template else it }
                    }
                    pack.copy(
                        brands = pack.brands.toMutableList().also {
                            it[brandIndex] = target.copy(templates = templates)
                        },
                    )
                }
            }.exceptionOrNull()
            if (failure != null) {
                Toast.makeText(context, failure.message, Toast.LENGTH_SHORT).show()
            }
            reload()
        }
    }

    EtaScaffoldPage(
        title = brand?.name ?: stringResource(R.string.pickup_rules_brand_title),
        onBack = onBack,
        listState = listState,
        floatingActionButton = {
            EtaExtendedFab(
                text = stringResource(R.string.pickup_rules_add_template),
                icon = Icons.Rounded.Add,
                expanded = fabExpanded,
                onClick = { openTemplateEditor(null) },
            )
        },
    ) {
        brand?.let { current ->
            item(key = "brand") {
                EtaSegmentedColumn(
                    modifier = Modifier.padding(horizontal = EtaGroupHorizontalPadding),
                    title = stringResource(R.string.pickup_rules_group_brand),
                ) {
                    item {
                        EtaClickableRow(
                            title = current.name,
                            summary = stringResource(
                                R.string.pickup_rules_brand_summary,
                                current.category.resultType,
                                current.templates.size,
                            ),
                            onClick = { openBrandEditor() },
                            endActions = {
                                EtaSwitch(
                                    checked = current.enabled,
                                    onCheckedChange = { enabled ->
                                        TouchHaptics.toggle(view, enabled)
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                SimpleRuleRepository(context.applicationContext).update { pack ->
                                                    pack.copy(
                                                        brands = pack.brands.map {
                                                            if (it.id == current.id) it.copy(enabled = enabled) else it
                                                        },
                                                    )
                                                }
                                            }
                                            reload()
                                        }
                                    },
                                )
                            },
                        )
                    }
                }
            }

            item(key = "templates") {
                EtaSegmentedColumn(
                    modifier = Modifier.padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        top = EtaSegmentedGroupSpacing,
                    ),
                    title = stringResource(R.string.pickup_rules_group_templates),
                ) {
                    current.templates.forEach { template ->
                        item(key = template.id) {
                            EtaClickableRow(
                                title = template.name,
                                summary = template.template,
                                onClick = { openTemplateEditor(template) },
                                endActions = {
                                    EtaSwitch(
                                        checked = template.enabled,
                                        onCheckedChange = { enabled ->
                                            TouchHaptics.toggle(view, enabled)
                                            scope.launch {
                                                withContext(Dispatchers.IO) {
                                                    SimpleRuleRepository(context.applicationContext).update { pack ->
                                                        pack.copy(
                                                            brands = pack.brands.map { item ->
                                                                if (item.id != current.id) {
                                                                    item
                                                                } else {
                                                                    item.copy(
                                                                        templates = item.templates.map {
                                                                            if (it.id == template.id) {
                                                                                it.copy(enabled = enabled)
                                                                            } else {
                                                                                it
                                                                            }
                                                                        },
                                                                    )
                                                                }
                                                            },
                                                        )
                                                    }
                                                }
                                                reload()
                                            }
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
            }

            item(key = "delete_brand") {
                EtaSegmentedColumn(
                    modifier = Modifier.padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        top = EtaSegmentedGroupSpacing,
                    ),
                ) {
                    item {
                        EtaClickableRow(
                            title = stringResource(R.string.pickup_rules_brand_delete),
                            destructive = true,
                            showChevron = false,
                            onClick = { showDeleteBrand = true },
                        )
                    }
                }
            }
        }
    }

    if (showBrandEditor) {
        BrandEditorDialog(
            name = brandName,
            keywords = brandKeywords,
            packages = brandPackages,
            category = brandCategory,
            onNameChange = { brandName = it },
            onKeywordsChange = { brandKeywords = it },
            onPackagesChange = { brandPackages = it },
            onCategoryChange = { brandCategory = it },
            onDismiss = { showBrandEditor = false },
            onConfirm = {
                val current = brand
                val name = brandName.trim()
                val keywords = splitKeywords(brandKeywords)
                val packages = splitKeywords(brandPackages)
                showBrandEditor = false
                if (current == null) return@BrandEditorDialog
                scope.launch {
                    val failure = withContext(Dispatchers.IO) {
                        SimpleRuleRepository(context.applicationContext).update { pack ->
                            pack.copy(
                                brands = pack.brands.map {
                                    if (it.id != current.id) {
                                        it
                                    } else {
                                        it.copy(
                                            name = name,
                                            category = brandCategory,
                                            keywords = keywords,
                                            packageNames = packages,
                                        )
                                    }
                                },
                            )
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

    // onTest 是普通（非 @Composable）回调，取字符串必须在这里先取好。
    val templateTestMiss = stringResource(R.string.pickup_rules_template_test_miss)
    if (showTemplateEditor) {
        TemplateEditorDialog(
            name = templateName,
            template = templateText,
            digitsOnly = templateDigitsOnly,
            excluded = templateExcluded,
            sources = templateSources,
            testText = templateTestText,
            testResult = templateTestResult,
            canDelete = editingTemplate != null,
            onNameChange = { templateName = it },
            onTemplateChange = {
                templateText = it
                templateTestResult = null
            },
            onDigitsOnlyChange = {
                templateDigitsOnly = it
                templateTestResult = null
            },
            onExcludedChange = { templateExcluded = it },
            onSourcesChange = { templateSources = it },
            onTestTextChange = { templateTestText = it },
            onTest = {
                templateTestResult = runTemplatePreview(
                    template = templateText,
                    digitsOnly = templateDigitsOnly,
                    rawText = templateTestText,
                    missLabel = templateTestMiss,
                )
            },
            onDismiss = { showTemplateEditor = false },
            onDelete = { showDeleteTemplate = true },
            onConfirm = { saveTemplate() },
        )
    }

    if (showDeleteTemplate) {
        EtaDialog(
            show = true,
            title = stringResource(R.string.pickup_rules_template_delete_title),
            summary = stringResource(R.string.pickup_rules_template_delete_message),
            onDismissRequest = { showDeleteTemplate = false },
            actions = {
                EtaDialogActions(
                    confirmText = stringResource(R.string.action_delete),
                    destructive = true,
                    onCancel = { showDeleteTemplate = false },
                    onConfirm = {
                        // 先取出目标再关闭弹窗：协程里不再依赖 Compose 状态。
                        val currentBrand = brand
                        val target = editingTemplate
                        showDeleteTemplate = false
                        showTemplateEditor = false
                        if (currentBrand != null && target != null) {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    SimpleRuleRepository(context.applicationContext).update { pack ->
                                        pack.copy(
                                            brands = pack.brands.map {
                                                if (it.id != currentBrand.id) {
                                                    it
                                                } else {
                                                    it.copy(templates = it.templates.filterNot { t -> t.id == target.id })
                                                }
                                            },
                                        )
                                    }
                                }
                                reload()
                            }
                        }
                    },
                )
            },
        )
    }

    if (showDeleteBrand) {
        EtaDialog(
            show = true,
            title = stringResource(R.string.pickup_rules_brand_delete_title),
            summary = stringResource(R.string.pickup_rules_brand_delete_message),
            onDismissRequest = { showDeleteBrand = false },
            actions = {
                EtaDialogActions(
                    confirmText = stringResource(R.string.action_delete),
                    destructive = true,
                    onCancel = { showDeleteBrand = false },
                    onConfirm = {
                        val target = brand
                        showDeleteBrand = false
                        if (target != null) {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    SimpleRuleRepository(context.applicationContext).update { pack ->
                                        pack.copy(brands = pack.brands.filterNot { it.id == target.id })
                                    }
                                }
                                onBack()
                            }
                        }
                    },
                )
            },
        )
    }
}

@Composable
private fun BrandEditorDialog(
    name: String,
    keywords: String,
    packages: String,
    category: SimpleRuleCategory,
    onNameChange: (String) -> Unit,
    onKeywordsChange: (String) -> Unit,
    onPackagesChange: (String) -> Unit,
    onCategoryChange: (SimpleRuleCategory) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    EtaDialog(
        show = true,
        title = stringResource(R.string.pickup_rules_brand_edit_title),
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
            OutlinedTextField(
                value = packages,
                onValueChange = onPackagesChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.pickup_rules_brand_packages_label)) },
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

@Composable
private fun TemplateEditorDialog(
    name: String,
    template: String,
    digitsOnly: Boolean,
    excluded: String,
    sources: Set<SimpleRuleSource>,
    testText: String,
    testResult: String?,
    canDelete: Boolean,
    onNameChange: (String) -> Unit,
    onTemplateChange: (String) -> Unit,
    onDigitsOnlyChange: (Boolean) -> Unit,
    onExcludedChange: (String) -> Unit,
    onSourcesChange: (Set<SimpleRuleSource>) -> Unit,
    onTestTextChange: (String) -> Unit,
    onTest: () -> Unit,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
    onConfirm: () -> Unit,
) {
    val error = PickupRuleValidation.templateError(template, digitsOnly)
    EtaDialog(
        show = true,
        title = stringResource(
            if (canDelete) {
                R.string.pickup_rules_template_edit_title
            } else {
                R.string.pickup_rules_template_new_title
            },
        ),
        onDismissRequest = onDismiss,
        actions = {
            EtaDialogActions(
                confirmText = stringResource(R.string.action_save),
                confirmEnabled = name.isNotBlank() && error == null,
                onCancel = onDismiss,
                onConfirm = onConfirm,
            )
        },
        content = {
            // 字段较多：小屏上让内容在弹窗内滚动，保存/取消按钮始终可见。
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = onNameChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.pickup_rules_template_name_label)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = template,
                    onValueChange = onTemplateChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.pickup_rules_template_label)) },
                    supportingText = {
                        Text(
                            text = error ?: stringResource(R.string.pickup_rules_template_hint),
                            color = if (error != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    },
                    isError = error != null,
                    minLines = 2,
                    maxLines = 4,
                )
                OutlinedTextField(
                    value = excluded,
                    onValueChange = onExcludedChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.pickup_rules_template_excluded_label)) },
                    singleLine = true,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(checked = digitsOnly, onCheckedChange = onDigitsOnlyChange)
                    Text(
                        text = stringResource(R.string.pickup_rules_template_digits_only),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Text(
                    text = stringResource(R.string.pickup_rules_template_sources_label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SimpleRuleSource.entries.forEach { source ->
                        val selected = source in sources
                        FilterChip(
                            selected = selected,
                            onClick = {
                                onSourcesChange(if (selected) sources - source else sources + source)
                            },
                            label = { Text(sourceLabel(source)) },
                        )
                    }
                }
                OutlinedTextField(
                    value = testText,
                    onValueChange = onTestTextChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.pickup_rules_template_test_label)) },
                    singleLine = true,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onTest, enabled = testText.isNotBlank() && error == null) {
                        Text(stringResource(R.string.pickup_rules_template_test_action))
                    }
                    testResult?.let { result ->
                        Text(
                            text = result,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (canDelete) {
                    TextButton(onClick = onDelete) {
                        Text(
                            text = stringResource(R.string.pickup_rules_template_delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun sourceLabel(source: SimpleRuleSource): String = stringResource(
    when (source) {
        SimpleRuleSource.IMAGE -> R.string.pickup_rules_source_image
        SimpleRuleSource.TEXT -> R.string.pickup_rules_source_text
        SimpleRuleSource.SMS -> R.string.pickup_rules_source_sms
        SimpleRuleSource.NOTIFICATION -> R.string.pickup_rules_source_notification
    },
)

private fun defaultSources(): Set<SimpleRuleSource> = setOf(
    SimpleRuleSource.TEXT,
    SimpleRuleSource.SMS,
    SimpleRuleSource.NOTIFICATION,
)

private fun allSources(): Set<SimpleRuleSource> = SimpleRuleSource.entries.toSet()

private fun runTemplatePreview(
    template: String,
    digitsOnly: Boolean,
    rawText: String,
    missLabel: String,
): String {
    if (rawText.isBlank()) return ""
    val error = PickupRuleValidation.templateError(template, digitsOnly)
    if (error != null) return error
    return runCatching {
        val regex = SimpleRuleTemplateCompiler.compile(template, digitsOnly)
        val normalized = rawText.lineSequence().map(String::trim)
            .filter(String::isNotBlank).joinToString(" ")
        val matches = SimpleRuleTemplateCompiler.findMatches(
            regex = regex,
            input = normalized,
            preferNestedMatch = SimpleRuleTemplateCompiler.countLocationPlaceholders(template) == 0,
        )
        val codeGroup = SimpleRuleTemplateCompiler.codeGroupIndex(template)
        val codes = matches.mapNotNull { match ->
            match.groups[codeGroup]?.value
                ?.trim()
                ?.trim(',', '，', ':', '：')
                ?.let(SimpleRuleTemplateCompiler::trimTrailingActionWords)
                ?.takeIf(String::isNotBlank)
        }
        if (codes.isEmpty()) missLabel else codes.joinToString(" / ")
    }.getOrElse { it.message ?: missLabel }
}