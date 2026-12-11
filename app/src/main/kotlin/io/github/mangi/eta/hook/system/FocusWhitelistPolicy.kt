package io.github.mangi.eta.hook.system

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.service.notification.StatusBarNotification

/**
 * 焦点通知校验的包名证据判定。
 *
 * HyperOS 在渲染超级岛前会调用 `NotificationSettingsManager#canShowFocus` /
 * `#canCustomFocus` 与 `focus.SignatureChecker#checkSignatures`。参考
 * [SubwayIsland](https://github.com/baiyigrey/SubwayIsland)（MIT）与
 * [dsha-island](https://github.com/Ralsei1337/dsha-island)（MIT）的真机结论：
 * 这两类方法把目标包名放在 String / String[] / ApplicationInfo 等参数里，
 * 参数命中目标包名即可定向放行。
 *
 * 判定必须**精确相等**，不能用 `startsWith` / `contains`：否则
 * `io.github.mangi.eta.plugin` 这类近邻串会被误放行，等于把白名单扩到了别的包。
 */
internal object FocusWhitelistPolicy {
    /** 参数嵌套上限：Bundle / 数组理论上可无限套，但真实调用只有一两层。 */
    private const val MAX_DEPTH = 3

    /** 单层集合扫描上限：避免异常参数把 hot path 拖长。 */
    private const val MAX_COLLECTION = 32

    /** Bundle 只扫少量 key：`canShowFocus` 的 provider 参数是单键 Bundle。 */
    private const val MAX_BUNDLE_KEYS = 16

    /**
     * 参数列表里是否存在与 [packageName] 精确相等的包名证据。
     *
     * @param args Hook 链上拿到的原始参数（元素可能为 null）
     * @param packageName 目标包名，固定传 [io.github.mangi.eta.core.ModuleConfig.ETA_PACKAGE]
     */
    fun mentionsPackage(
        args: List<*>,
        packageName: String,
        depth: Int = 0,
    ): Boolean {
        if (depth > MAX_DEPTH) return false
        return args.any { mentionsPackage(it, packageName, depth) }
    }

    /**
     * 参数里是否存在包名载体（不要求值等于目标包名）。
     *
     * 签名校验的短窗兜底只在**拿不到任何包名载体**时启用：如果参数里明确写着别的包名，
     * 就不该被时间窗放行。
     */
    fun hasPackageArgument(args: List<*>, depth: Int = 0): Boolean {
        if (depth > MAX_DEPTH) return false
        return args.any { hasPackageArgument(it, depth) }
    }

    private fun hasPackageArgument(value: Any?, depth: Int): Boolean {
        if (depth > MAX_DEPTH) return false
        return when (value) {
            null -> false
            is String -> true
            is CharSequence -> true
            is ApplicationInfo -> true
            is PackageInfo -> true
            is ComponentName -> true
            is StatusBarNotification -> true
            is Context -> true
            is Bundle -> bundleHasPackageArgument(value, depth + 1)
            is Array<*> -> value.size <= MAX_COLLECTION &&
                value.take(MAX_COLLECTION).any { hasPackageArgument(it, depth + 1) }
            is Iterable<*> -> {
                var scanned = 0
                for (item in value) {
                    if (scanned++ >= MAX_COLLECTION) break
                    if (hasPackageArgument(item, depth + 1)) return true
                }
                false
            }
            else -> false
        }
    }

    private fun mentionsPackage(value: Any?, packageName: String, depth: Int): Boolean {
        if (depth > MAX_DEPTH) return false
        return when (value) {
            null -> false
            is String -> value == packageName
            is CharSequence -> value.toString() == packageName
            is ApplicationInfo -> value.packageName == packageName
            is PackageInfo -> value.packageName == packageName
            is ComponentName -> value.packageName == packageName
            is StatusBarNotification -> value.packageName == packageName
            is Context -> value.packageName == packageName
            is Bundle -> bundleMentions(value, packageName, depth + 1)
            is Array<*> -> value.size <= MAX_COLLECTION &&
                value.take(MAX_COLLECTION).any { mentionsPackage(it, packageName, depth + 1) }
            is Iterable<*> -> {
                var scanned = 0
                for (item in value) {
                    if (scanned++ >= MAX_COLLECTION) break
                    if (mentionsPackage(item, packageName, depth + 1)) return true
                }
                false
            }
            else -> false
        }
    }

    private fun bundleMentions(bundle: Bundle, packageName: String, depth: Int): Boolean {
        val keys = runCatching { bundle.keySet() }.getOrDefault(emptySet())
        for (key in keys.take(MAX_BUNDLE_KEYS)) {
            val value = runCatching { bundle.get(key) }.getOrNull() ?: continue
            if (mentionsPackage(value, packageName, depth)) return true
        }
        return false
    }

    private fun bundleHasPackageArgument(bundle: Bundle, depth: Int): Boolean {
        val keys = runCatching { bundle.keySet() }.getOrDefault(emptySet())
        for (key in keys.take(MAX_BUNDLE_KEYS)) {
            val value = runCatching { bundle.get(key) }.getOrNull() ?: continue
            if (hasPackageArgument(value, depth)) return true
        }
        return false
    }
}