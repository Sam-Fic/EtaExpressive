package io.github.mangi.eta.config

import android.os.Build
import io.github.mangi.eta.agent.live.MiuiIslandFocus

/**
 * 需要实时活动形态的提醒（任务完成岛提醒、取码提醒等）的呈现方式。
 * 只由 App 进程的通知链路消费，因此存本地 Agent 配置，不依赖 LSPosed。
 *
 * - [NATIVE]：普通通知，不注入任何实时活动形态；
 * - [XIAOMI_ISLAND]：miui.focus 模板 16 私有焦点路径（HyperOS 超级岛，含 Android 16
 *   以下的 legacy 焦点协议路径）；仅小米且岛可用时生效，否则落回原生；不叠加 promoted；
 * - [COLOROS_FLUID]：纯官方 promoted-ongoing 通道（Android 16+），由厂商各自桥接——
 *   ColorOS 15+ 即流体云，HyperOS 上等效超级岛胶囊，Samsung / Pixel 等 Android 16+ 同样支持。
 *   不注入 miui.focus 私有参数，所以非小米设备也是一等选项；与小米超级岛路径互斥。
 *
 * 未显式保存过偏好时按机型自动选择（见 [defaultForDevice]）：
 * 小米系默认 [XIAOMI_ISLAND]；非小米 Android 16+ 默认 [COLOROS_FLUID]；其他机型默认 [NATIVE]。
 */
internal enum class LiveActivityStyle(
    val persistedValue: String,
) {
    NATIVE("native"),
    XIAOMI_ISLAND("xiaomi_island"),
    COLOROS_FLUID("coloros_fluid"),
    ;

    companion object {
        fun defaultForDevice(): LiveActivityStyle = when {
            MiuiIslandFocus.isXiaomiDevice() -> XIAOMI_ISLAND
            Build.VERSION.SDK_INT >= 36 &&
                Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA -> COLOROS_FLUID
            else -> NATIVE
        }

        fun resolve(
            persistedValue: String?,
            fallback: LiveActivityStyle = XIAOMI_ISLAND,
        ): LiveActivityStyle =
            entries.firstOrNull { it.persistedValue == persistedValue } ?: fallback
    }
}
