package io.github.mangi.eta.hook.system

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import io.github.mangi.eta.core.HookInstallation
import io.github.mangi.eta.core.HookRegistrar
import io.github.mangi.eta.core.HookSupport
import io.github.mangi.eta.core.ModuleConfig
import io.github.mangi.eta.core.ModuleLogger
import io.github.mangi.eta.core.safeLogType
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 绕过 HyperOS 焦点通知白名单，让 Eta 自己的 `miui.focus` 参数稳定进入超级岛渲染。
 *
 * 背景（参考 [SubwayIsland](https://github.com/baiyigrey/SubwayIsland)（MIT）与
 * [dsha-island](https://github.com/Ralsei1337/dsha-island)（MIT）的真机结论）：
 * 通知带 `miui.focus.param` 还不够，SystemUI 渲染前还会做两道校验，任何一道不过就
 * **静默丢弃**焦点参数，通知退化成普通样式：
 *
 * 1. `miui.systemui.notification.NotificationSettingsManager#canShowFocus` / `#canCustomFocus`
 * 2. `miui.systemui.notification.focus.SignatureChecker#checkSignatures`（小米白名单签名）
 *
 * Eta 是第三方签名，必然过不了第 2 道。这里只对 [ModuleConfig.ETA_PACKAGE] 精确放行：
 * 参数里出现 Eta 包名才把校验结果改成通过；其余应用一律走原逻辑。签名校验额外允许
 * 「Eta 通知刚进入 SystemUI 管线后的 2 秒窗口」，但只在参数里拿不到任何包名载体时生效，
 * 覆盖个别版本无参签名的调用。
 *
 * 焦点实现可能被移进 SystemUI 插件 APK 的独立 ClassLoader，因此额外 Hook
 * `PluginInstance$PluginFactory#createPluginContext`，在插件 ClassLoader 上重装。
 */
internal object SystemUiFocusHooks {
    /** 签名校验的短窗兜底：Eta 通知进入管线后 2 秒内允许放行。 */
    private const val ARM_WINDOW_MS = 2_000L

    private const val SHOW_METHOD = "canShowFocus"
    private const val CUSTOM_METHOD = "canCustomFocus"
    private const val SIGNATURE_METHOD = "checkSignatures"
    private const val PIPELINE_METHOD = "generateInnerNotifBean"

    private const val PLUGIN_FACTORY_CLASS =
        "com.android.systemui.shared.plugins.PluginInstance\$PluginFactory"

    /** HyperOS 3/4 的焦点权限管理类；按版本从高到低尝试。 */
    private val SETTINGS_CLASSES = arrayOf(
        "miui.systemui.notification.NotificationSettingsManager",
        "com.miui.systemui.notification.NotificationSettingsManager",
        "com.android.systemui.statusbar.notification.MiuiNotificationSettingsManager",
    )

    /** 小米白名单签名校验类。 */
    private val SIGNATURE_CLASSES = arrayOf(
        "miui.systemui.notification.focus.SignatureChecker",
        "com.miui.systemui.notification.focus.SignatureChecker",
    )

    /** 通知进入 SystemUI 渲染管线前的必经点，仅用于 arm 时间窗。 */
    private val PIPELINE_CLASSES = arrayOf(
        "com.miui.systemui.notification.MiuiBaseNotifUtil",
        "miui.systemui.notification.MiuiBaseNotifUtil",
        "com.android.systemui.statusbar.notification.MiuiBaseNotifUtil",
        "com.miui.systemui.notification.MiuiNotifUtil",
    )

    /** 已安装过焦点放行的 ClassLoader（插件重装会换 loader，不能重复装）。 */
    private val installedLoaders: MutableSet<ClassLoader> = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    )

    /**
     * 已经 Hook 过的 Executable。父委派可能让插件 loader 解析到同一个 Method，
     * 重复 Hook 会抛 HookFailedError（Error，HookRegistrar 的 catch(Exception) 接不住）。
     */
    private val hookedMethods: MutableSet<Executable> = Collections.synchronizedSet(
        Collections.newSetFromMap(ConcurrentHashMap<Executable, Boolean>())
    )

    private val pluginSequence = AtomicInteger()

    /** 首次放行打一条 info，之后不再刷 hot path 日志。 */
    private val allowLogged = AtomicBoolean(false)

    private val threadArmedAt = ThreadLocal<Long>()

    @Volatile
    private var armedAt = 0L

    fun install(
        module: XposedModule,
        rootLogger: ModuleLogger,
        classLoader: ClassLoader,
    ): HookInstallation {
        if (!isXiaomiDevice()) {
            return skippedInstallation(module, rootLogger, "非小米设备，跳过焦点通知放行")
        }
        if (!installedLoaders.add(classLoader)) {
            return skippedInstallation(module, rootLogger, "该 ClassLoader 已安装焦点通知放行 Hook")
        }
        return installForLoader(module, rootLogger, classLoader, suffix = "")
    }

    private fun installForLoader(
        module: XposedModule,
        rootLogger: ModuleLogger,
        classLoader: ClassLoader,
        suffix: String,
    ): HookInstallation {
        val hooks = HookRegistrar(module, rootLogger, "SystemUiFocus")
        return hooks.install {
            hookPermissionMethods(
                hooks = hooks,
                classLoader = classLoader,
                classNames = SETTINGS_CLASSES,
                methodNames = setOf(SHOW_METHOD, CUSTOM_METHOD),
                tag = "settings",
                allowInt = false,
                allowNoArgs = false,
                suffix = suffix,
            )
            hookPermissionMethods(
                hooks = hooks,
                classLoader = classLoader,
                classNames = SIGNATURE_CLASSES,
                methodNames = setOf(SIGNATURE_METHOD),
                tag = "signature",
                allowInt = true,
                allowNoArgs = true,
                suffix = suffix,
            )
            hookPipelineArm(hooks, classLoader, suffix)
            hookPluginFactory(module, rootLogger, hooks, classLoader, suffix)
        }
    }

    /**
     * Hook 权限/签名校验：参数里出现 Eta 包名时直接改返回值。
     *
     * @param allowInt 是否同时接受 `int` 返回值（PackageManager 的 `SIGNATURE_MATCH == 0`）。
     * @param allowNoArgs 是否 Hook 无参重载。无参重载没有包名证据，只由签名校验的
     *   2 秒短窗兜底；权限查询必须靠参数里的包名，因此不 Hook 无参版本。
     */
    private fun hookPermissionMethods(
        hooks: HookRegistrar,
        classLoader: ClassLoader,
        classNames: Array<String>,
        methodNames: Set<String>,
        tag: String,
        allowInt: Boolean,
        allowNoArgs: Boolean,
        suffix: String,
    ) {
        for ((classIndex, className) in classNames.withIndex()) {
            val clazz = HookSupport.findClassOrNull(classLoader, className)
            if (clazz == null) {
                hooks.missing(
                    id = "systemui.focus-$tag-class-$classIndex$suffix",
                    description = className,
                    detail = "未找到 $className",
                )
                continue
            }
            val methods = HookSupport.findDeclaredMethods(clazz, makeAccessible = true) { method ->
                method.name in methodNames && isSupportedReturnType(method, allowInt) &&
                    (allowNoArgs || method.parameterCount > 0)
            }
            if (methods.isEmpty()) {
                val candidates = runCatching {
                    clazz.declaredMethods
                        .map { it.name }
                        .filter { name ->
                            name.contains("Focus", ignoreCase = true) ||
                                name.contains("Custom", ignoreCase = true) ||
                                name.contains("Signature", ignoreCase = true)
                        }
                        .distinct()
                        .sorted()
                        .take(12)
                }.getOrDefault(emptyList())
                hooks.missing(
                    id = "systemui.focus-$tag-method-$classIndex$suffix",
                    description = "$className#${methodNames.joinToString("/")}",
                    detail = "类存在但未找到可放行的方法；候选=${candidates.ifEmpty { listOf("<无>") }}",
                )
                continue
            }
            for ((methodIndex, method) in methods.withIndex()) {
                val id = "systemui.focus-$tag-$classIndex-$methodIndex$suffix"
                val description = "$className#${method.name}"
                if (!hookedMethods.add(method)) {
                    hooks.skipped(id, description, "已由其它 ClassLoader 安装，跳过重复 Hook")
                    continue
                }
                val handle = hooks.intercept(id, method, description) { chain ->
                    val args: List<*> = runCatching { chain.getArgs() }.getOrNull().orEmpty()
                    val byPackage = FocusWhitelistPolicy.mentionsPackage(
                        args = args,
                        packageName = ModuleConfig.ETA_PACKAGE,
                    )
                    val byWindow = method.name == SIGNATURE_METHOD &&
                        !FocusWhitelistPolicy.hasPackageArgument(args) && recentlyArmed()
                    if (!byPackage && !byWindow) {
                        chain.proceed()
                    } else {
                        if (allowLogged.compareAndSet(false, true)) {
                            hooks.logger.info(
                                "已放行 Eta 焦点通知校验: $description " +
                                    "(byPackage=$byPackage, byWindow=$byWindow)"
                            )
                        }
                        when (method.returnType) {
                            Boolean::class.javaPrimitiveType -> true
                            Int::class.javaPrimitiveType -> 0
                            else -> chain.proceed()
                        }
                    }
                }
                if (handle == null) hookedMethods.remove(method)
            }
            // 命中一个类名即可；其余是不同版本的别名，继续尝试只会刷 missing 噪音。
            return
        }
    }

    /**
     * Eta 通知进入 SystemUI 管线时 arm 时间窗；只影响签名校验，不放宽权限查询。
     * 管线类名随版本漂移，缺失时静默跳过，包名参数仍是主路径。
     */
    private fun hookPipelineArm(
        hooks: HookRegistrar,
        classLoader: ClassLoader,
        suffix: String,
    ) {
        for ((classIndex, className) in PIPELINE_CLASSES.withIndex()) {
            val clazz = HookSupport.findClassOrNull(classLoader, className) ?: continue
            val methods = HookSupport.findDeclaredMethods(clazz, makeAccessible = true) { method ->
                method.name == PIPELINE_METHOD &&
                    method.parameterTypes.any { it == StatusBarNotification::class.java }
            }
            if (methods.isEmpty()) continue
            for ((methodIndex, method) in methods.withIndex()) {
                val id = "systemui.focus-arm-$classIndex-$methodIndex$suffix"
                val description = "$className#$PIPELINE_METHOD"
                if (!hookedMethods.add(method)) {
                    hooks.skipped(id, description, "已由其它 ClassLoader 安装，跳过重复 Hook")
                    continue
                }
                val handle = hooks.intercept(id, method, description) { chain ->
                    val sbn = runCatching {
                        chain.getArgs().firstOrNull { it is StatusBarNotification } as? StatusBarNotification
                    }.getOrNull()
                    if (sbn?.packageName == ModuleConfig.ETA_PACKAGE) arm()
                    chain.proceed()
                }
                if (handle == null) hookedMethods.remove(method)
            }
            // 命中一个管线类即可，避免同一条通知在多个别名类上重复 arm。
            return
        }
    }

    /** 焦点实现移进插件 APK 时，在插件 ClassLoader 上重装同一组 Hook。 */
    private fun hookPluginFactory(
        module: XposedModule,
        rootLogger: ModuleLogger,
        hooks: HookRegistrar,
        classLoader: ClassLoader,
        suffix: String,
    ) {
        val clazz = HookSupport.findClassOrNull(classLoader, PLUGIN_FACTORY_CLASS) ?: return
        val methods = HookSupport.findDeclaredMethods(clazz, makeAccessible = true) {
            it.name == "createPluginContext"
        }
        for ((methodIndex, method) in methods.withIndex()) {
            val id = "systemui.focus-plugin-$methodIndex$suffix"
            val description = "$PLUGIN_FACTORY_CLASS#createPluginContext"
            if (!hookedMethods.add(method)) {
                hooks.skipped(id, description, "已由其它 ClassLoader 安装，跳过重复 Hook")
                continue
            }
            val handle = hooks.intercept(id, method, description) { chain ->
                val result = chain.proceed()
                val pluginLoader = (result as? Context)?.classLoader
                if (pluginLoader != null && installedLoaders.add(pluginLoader)) {
                    runCatching {
                        installForLoader(
                            module = module,
                            rootLogger = rootLogger,
                            classLoader = pluginLoader,
                            suffix = "-l${pluginSequence.incrementAndGet()}",
                        )
                    }.onFailure { throwable ->
                        hooks.logger.warnThrottled("systemui_focus_plugin") {
                            "插件 ClassLoader 重装焦点放行失败 type=${throwable.safeLogType()}"
                        }
                    }
                }
                result
            }
            if (handle == null) hookedMethods.remove(method)
        }
    }

    private fun isSupportedReturnType(method: Method, allowInt: Boolean): Boolean =
        method.returnType == Boolean::class.javaPrimitiveType ||
            (allowInt && method.returnType == Int::class.javaPrimitiveType)

    private fun arm() {
        val now = SystemClock.elapsedRealtime()
        armedAt = now
        threadArmedAt.set(now)
    }

    private fun recentlyArmed(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val threadArmed = threadArmedAt.get()
        if (threadArmed != null && now - threadArmed <= ARM_WINDOW_MS) return true
        val globalArmed = armedAt
        return globalArmed != 0L && now - globalArmed <= ARM_WINDOW_MS
    }

    private fun isXiaomiDevice(): Boolean {
        val signature = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.ROOT)
        return signature.contains("xiaomi") ||
            signature.contains("redmi") ||
            signature.contains("poco")
    }

    private fun skippedInstallation(
        module: XposedModule,
        rootLogger: ModuleLogger,
        reason: String,
    ): HookInstallation {
        val hooks = HookRegistrar(module, rootLogger, "SystemUiFocus")
        return hooks.install {
            hooks.skipped("systemui.focus-skip", "焦点通知白名单放行", reason)
        }
    }
}