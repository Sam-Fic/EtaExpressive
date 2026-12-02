// 端侧 OCR 模型设置页（整屏子页 = 独立路由 AppRoute.TraditionalOcrSettings）。
// 结构：模型总开关 + 应用场景开关 + 说明；页面只读写 TraditionalOcrSettings，
// 具体场景的接入点在取码 / 唤醒识屏 / 翻译 / 整理屏幕内容各自的链路里。

package io.github.mangi.eta.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.ocr.TraditionalOcrScene
import io.github.mangi.eta.agent.ocr.TraditionalOcrSettings
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow
import io.github.mangi.eta.ui.adaptive.EtaText
import io.github.mangi.eta.ui.adaptive.EtaTextStyle

@Composable
internal fun TraditionalOcrSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    // 设置页的读写都很轻（单个 SharedPreferences 文件），与 ModelFeatureSettingsScreen
    // 同口径在首次组合时直接读，避免默认值闪一帧。
    var enabled by remember {
        TraditionalOcrSettings.load(context)
        mutableStateOf(TraditionalOcrSettings.enabled)
    }
    var scenes by remember {
        mutableStateOf(
            TraditionalOcrScene.entries.associateWith { TraditionalOcrSettings.isSceneEnabled(it) },
        )
    }

    fun setScene(scene: TraditionalOcrScene, value: Boolean) {
        TraditionalOcrSettings.setSceneEnabled(context, scene, value)
        scenes = scenes + (scene to value)
    }

    EtaScaffoldPage(title = stringResource(R.string.traditional_ocr_title), onBack = onBack) {
        item {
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
                            title = stringResource(R.string.traditional_ocr_enable_title),
                            summary = stringResource(R.string.traditional_ocr_enable_summary),
                            checked = enabled,
                            onCheckedChange = { value ->
                                TraditionalOcrSettings.setEnabled(context, value)
                                enabled = value
                            },
                        )
                    }
                }

                // 总开关关闭时整组隐藏（只隐藏行会留下一个空组标题）。
                if (enabled) {
                    EtaSegmentedColumn(title = stringResource(R.string.traditional_ocr_scenes_title)) {
                        item(key = TraditionalOcrScene.PICKUP_CODE) {
                            SceneSwitch(
                                scene = TraditionalOcrScene.PICKUP_CODE,
                                checked = scenes[TraditionalOcrScene.PICKUP_CODE] == true,
                                onCheckedChange = { setScene(TraditionalOcrScene.PICKUP_CODE, it) },
                            )
                        }
                        item(key = TraditionalOcrScene.WAKE_SCREEN) {
                            SceneSwitch(
                                scene = TraditionalOcrScene.WAKE_SCREEN,
                                checked = scenes[TraditionalOcrScene.WAKE_SCREEN] == true,
                                onCheckedChange = { setScene(TraditionalOcrScene.WAKE_SCREEN, it) },
                            )
                        }
                        item(key = TraditionalOcrScene.TRANSLATE) {
                            SceneSwitch(
                                scene = TraditionalOcrScene.TRANSLATE,
                                checked = scenes[TraditionalOcrScene.TRANSLATE] == true,
                                onCheckedChange = { setScene(TraditionalOcrScene.TRANSLATE, it) },
                            )
                        }
                        item(key = TraditionalOcrScene.ORGANIZE) {
                            SceneSwitch(
                                scene = TraditionalOcrScene.ORGANIZE,
                                checked = scenes[TraditionalOcrScene.ORGANIZE] == true,
                                onCheckedChange = { setScene(TraditionalOcrScene.ORGANIZE, it) },
                            )
                        }
                    }
                }

                EtaText(
                    text = stringResource(R.string.traditional_ocr_description),
                    style = EtaTextStyle.Secondary,
                )
            }
        }
    }
}

/** 场景开关：标题与摘要按场景取同一份字符串，写回统一由调用方完成。 */
@Composable
private fun SceneSwitch(
    scene: TraditionalOcrScene,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val title = stringResource(
        when (scene) {
            TraditionalOcrScene.PICKUP_CODE -> R.string.traditional_ocr_scene_pickup_title
            TraditionalOcrScene.WAKE_SCREEN -> R.string.traditional_ocr_scene_wake_title
            TraditionalOcrScene.TRANSLATE -> R.string.traditional_ocr_scene_translate_title
            TraditionalOcrScene.ORGANIZE -> R.string.traditional_ocr_scene_organize_title
        },
    )
    val summary = stringResource(
        when (scene) {
            TraditionalOcrScene.PICKUP_CODE -> R.string.traditional_ocr_scene_pickup_summary
            TraditionalOcrScene.WAKE_SCREEN -> R.string.traditional_ocr_scene_wake_summary
            TraditionalOcrScene.TRANSLATE -> R.string.traditional_ocr_scene_translate_summary
            TraditionalOcrScene.ORGANIZE -> R.string.traditional_ocr_scene_organize_summary
        },
    )
    EtaSwitchRow(
        title = title,
        summary = summary,
        checked = checked,
        onCheckedChange = onCheckedChange,
    )
}
