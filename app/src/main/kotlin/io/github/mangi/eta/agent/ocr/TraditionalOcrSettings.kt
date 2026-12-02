// 应用级传统 OCR 配置。
// 走独立 SharedPreferences 文件而不是全局 config/Prefs：本地 OCR 是自包含能力，
// 其开关只在设置页与后台识别链路（浮窗、唤醒、翻译）读写；与 PickupCodeSettings /
// EtaScreenSmartRankingSettings 同口径，不为一个子功能膨胀全局偏好键空间与备份格式。
// 引擎实现仍在 agent.pickup.ocr（历史落点），本层只负责「应用级开关 + 场景粒度」，
// 取码之外的翻译转写、屏幕内容整理都从这里取配置。

package io.github.mangi.eta.agent.ocr

import android.content.Context
import android.content.SharedPreferences

/** 传统 OCR 的应用场景。枚举名会写进 prefs 键，新增场景不要改名既有枚举常量。 */
internal enum class TraditionalOcrScene(
    /** 未写过偏好时的默认值。 */
    val enabledByDefault: Boolean,
) {
    /** 截图识别取餐码 / 取件码（PickupCodeExtractor），沿用本地识别现状。 */
    PICKUP_CODE(enabledByDefault = true),

    /** 唤醒后无障碍文字不足时读屏，供快捷功能排序（EtaScreenWakeOcr），沿用现状。 */
    WAKE_SCREEN(enabledByDefault = true),

    /**
     * 图片 / 截图翻译：默认走视觉识别模型（VLM），
     * 开启后才改为「本地 OCR 优先，文字不足再回退视觉模型」。
     */
    TRANSLATE(enabledByDefault = false),

    /** 「整理屏幕内容」预设先用本地 OCR 提取屏幕文字。 */
    ORGANIZE(enabledByDefault = true),
}

internal object TraditionalOcrSettings {
    private const val PREFS_NAME = "traditional_ocr_prefs"
    private const val KEY_ENABLED = "enabled"

    /** 总开关：默认开，保持取码 / 唤醒识屏的既有行为。 */
    @Volatile
    var enabled: Boolean = true
        private set

    /** 场景开关。默认值按场景区分：取码 / 识屏 / 整理沿用现状，翻译默认交给视觉模型。 */
    private val sceneStates = mutableMapOf<TraditionalOcrScene, Boolean>()

    private val lock = Any()

    @Volatile
    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        load(context)
    }

    fun load(context: Context) {
        val prefs = prefs(context)
        synchronized(lock) {
            enabled = prefs.getBoolean(KEY_ENABLED, true)
            TraditionalOcrScene.entries.forEach { scene ->
                sceneStates[scene] = prefs.getBoolean(sceneKey(scene), scene.enabledByDefault)
            }
            loaded = true
        }
    }

    fun isSceneEnabled(scene: TraditionalOcrScene): Boolean = synchronized(lock) {
        sceneStates[scene] ?: scene.enabledByDefault
    }

    /** 场景是否真正可用：总开关与场景开关同时开启。 */
    fun isEnabledFor(context: Context, scene: TraditionalOcrScene): Boolean {
        ensureLoaded(context)
        return enabled && isSceneEnabled(scene)
    }

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
        synchronized(lock) {
            enabled = value
            loaded = true
        }
    }

    fun setSceneEnabled(context: Context, scene: TraditionalOcrScene, value: Boolean) {
        prefs(context).edit().putBoolean(sceneKey(scene), value).apply()
        synchronized(lock) {
            sceneStates[scene] = value
            loaded = true
        }
    }

    private fun sceneKey(scene: TraditionalOcrScene): String = "scene_${scene.name.lowercase()}"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
