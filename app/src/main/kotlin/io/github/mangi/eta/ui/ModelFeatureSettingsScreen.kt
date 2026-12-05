package io.github.mangi.eta.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.ModelFeature
import io.github.mangi.eta.agent.model.ModelFeaturePreferences
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.ui.adaptive.EtaClickableRow
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow
import io.github.mangi.eta.ui.adaptive.EtaText
import io.github.mangi.eta.ui.adaptive.EtaTextStyle
import io.github.mangi.eta.ui.model.AgentModelPickerProjector
import io.github.mangi.eta.ui.model.supportsTranslationImageRecognition
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing

@Composable
internal fun ModelFeatureSettingsScreen(feature: ModelFeature, onBack: () -> Unit) {
    var selection by remember(feature) { mutableStateOf(ModelFeaturePreferences.selection(feature)) }
    // 翻译图片识别是「翻译模型」页内的独立一节，不再占用设置首页的入口。
    var visionSelection by remember(feature) {
        mutableStateOf(ModelFeaturePreferences.selection(ModelFeature.TRANSLATE_VISION))
    }
    var visionPicker by remember { mutableStateOf(false) }
    // 标题跟随刷新只属于标题模型页；辅助视觉页没有"每轮刷新"的概念。
    var followTitle by remember(feature) {
        mutableStateOf(ModelFeaturePreferences.titleFollowsConversation())
    }
    var picker by remember { mutableStateOf(false) }
    val providers by remember { ProviderRepository.providersFlow() }.collectAsState(initial = emptyList())
    // 只有辅助视觉页严格按 supportsVision 过滤：它必须真的能读图。
    // 翻译模型主列表不能过滤——Index-Translate 这类端点把 vision 标成 false（实测图片输入可用），
    // 按元数据过滤会把模型隐藏；下方翻译图片识别列表仅对该系列单独放行。
    val vision = feature == ModelFeature.VISION
    val title = stringResource(
        when (feature) {
            ModelFeature.VISION -> R.string.auxiliary_vision_title
            ModelFeature.TITLE -> R.string.title_model_title
            ModelFeature.TRANSLATE -> R.string.translate_model_title
            ModelFeature.TRANSLATE_VISION -> R.string.translate_vision_model_title
        },
    )
    val models = remember(providers, selection, vision) {
        // 翻译页放行无需 Key 的来源（Index-Translate 公共端点）；其余页仍要求填 Key。
        val all = AgentModelPickerProjector.project(
            providers,
            selection.providerId,
            selection.modelId,
            includeKeylessSources = feature == ModelFeature.TRANSLATE,
        )
        all.copy(
            providerGroups = all.providerGroups.map { group ->
                group.copy(models = group.models.filter { !it.supportsImageGeneration && !it.supportsVideoGeneration && (!vision || it.supportsVision) })
            }.filter { it.models.isNotEmpty() },
            selectedModel = all.selectedModel?.takeIf { !it.supportsImageGeneration && !it.supportsVideoGeneration && (!vision || it.supportsVision) },
        )
    }
    val visionModels = remember(providers, visionSelection) {
        val all = AgentModelPickerProjector.project(
            providers,
            visionSelection.providerId,
            visionSelection.modelId,
            includeKeylessSources = feature == ModelFeature.TRANSLATE,
        )
        all.copy(
            providerGroups = all.providerGroups.map { group ->
                group.copy(models = group.models.filter {
                    !it.supportsImageGeneration && !it.supportsVideoGeneration &&
                        it.supportsTranslationImageRecognition
                })
            }.filter { it.models.isNotEmpty() },
            selectedModel = all.selectedModel?.takeIf {
                !it.supportsImageGeneration && !it.supportsVideoGeneration &&
                    it.supportsTranslationImageRecognition
            },
        )
    }
    EtaScaffoldPage(title = title, onBack = onBack) {
        item {
            // 与「网页搜索与读取」页一致：说明放在分组卡下方；视觉页与翻译页各有自己的说明。
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedGroupSpacing,
                    ),
                verticalArrangement = Arrangement.spacedBy(EtaSegmentedGroupSpacing),
            ) {
                EtaSegmentedColumn {
                    item {
                        EtaSwitchRow(
                            title = stringResource(R.string.model_feature_custom),
                            checked = selection.custom,
                            onCheckedChange = {
                                selection = selection.copy(custom = it)
                                ModelFeaturePreferences.save(feature, selection)
                            },
                        )
                    }
                    item(key = "title_follow", visible = feature == ModelFeature.TITLE) {
                        EtaSwitchRow(
                            title = stringResource(R.string.model_feature_title_follow),
                            summary = stringResource(R.string.model_feature_title_follow_summary),
                            checked = followTitle,
                            onCheckedChange = {
                                followTitle = it
                                ModelFeaturePreferences.saveTitleFollowsConversation(it)
                            },
                        )
                    }
                    item(visible = selection.custom) {
                        EtaClickableRow(
                            title = stringResource(R.string.model_feature_select),
                            summary = models.selectedModel?.let { "${it.providerName} / ${it.displayName}" }
                            ?: stringResource(R.string.model_feature_missing),
                            onClick = { picker = true },
                        )
                    }
                }
                if (feature == ModelFeature.VISION) {
                    EtaText(
                        text = stringResource(R.string.vision_feature_description),
                        style = EtaTextStyle.Secondary,
                    )
                } else if (feature == ModelFeature.TRANSLATE) {
                    EtaText(
                        text = stringResource(R.string.translate_model_description),
                        style = EtaTextStyle.Secondary,
                    )
                    // 独立节：翻译图片识别。翻译模型读不了图时先把图中文字逐字转写，再翻译。
                    EtaSegmentedColumn {
                        item {
                            EtaSwitchRow(
                                title = stringResource(R.string.translate_vision_model_title),
                                checked = visionSelection.custom,
                                onCheckedChange = {
                                    visionSelection = visionSelection.copy(custom = it)
                                    ModelFeaturePreferences.save(ModelFeature.TRANSLATE_VISION, visionSelection)
                                },
                            )
                        }
                        item(visible = visionSelection.custom) {
                            EtaClickableRow(
                                title = stringResource(R.string.model_feature_select),
                                summary = visionModels.selectedModel?.let { "${it.providerName} / ${it.displayName}" }
                                    ?: stringResource(R.string.model_feature_missing),
                                onClick = { visionPicker = true },
                            )
                        }
                    }
                    EtaText(
                        text = stringResource(R.string.translate_vision_model_description),
                        style = EtaTextStyle.Secondary,
                    )
                }
            }
        }
    }
    TtsModelPickerDialog(models, picker, { picker = false }, { providerId, modelId ->
        selection = selection.copy(providerId = providerId, modelId = modelId)
        ModelFeaturePreferences.save(feature, selection)
        picker = false
    }, title)
    TtsModelPickerDialog(
        visionModels,
        visionPicker,
        { visionPicker = false },
        { providerId, modelId ->
            visionSelection = visionSelection.copy(custom = true, providerId = providerId, modelId = modelId)
            ModelFeaturePreferences.save(ModelFeature.TRANSLATE_VISION, visionSelection)
            visionPicker = false
        },
        stringResource(R.string.translate_vision_model_title),
    )
}
