package io.github.mangi.eta.systemizer

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.RootSu
import io.github.mangi.eta.agent.runtime.localizedText
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal data class RootProbeResult(
    val exitCode: Int,
    val output: String,
) {
    val isKernelSu: Boolean
        get() = exitCode == 0 && output.contains("KernelSU", ignoreCase = true)

    val isMagisk: Boolean
        get() = exitCode == 0 && output.contains("Magisk", ignoreCase = true)
}

internal enum class RootManager {
    MAGISK,
    KERNEL_SU,
    UNSUPPORTED,
}

/**
 * KernelSU 元模块状态。
 *
 * KernelSU 3.x 把 `system/` 的挂载整体委托给元模块，模块自带 installer.sh 里调用的
 * `mark_replace` 并没有定义，只有元模块的 `metainstall.sh` 才会补上（官方 meta-overlayfs
 * 就是这样）。所以「元模块存在」远不等于「能按 REPLACE 语义替换系统目录」。
 */
internal enum class KernelSuMetamoduleState {
    /** `/data/adb/metamodule` 不存在：`system/` 目录根本不会被挂载。 */
    MISSING,

    /** 元模块在，但被禁用或没带 `metainstall.sh`：REPLACE 会静默退化成目录合并。 */
    UNUSABLE,

    READY,
}

internal enum class InstallPreflight {
    READY,
    KERNEL_SU_METAMODULE_MISSING,
    KERNEL_SU_METAMODULE_UNUSABLE,
    UNSUPPORTED_ROOT_MANAGER,
}

internal sealed interface SystemizerInstallResult {
    data object AlreadySystemized : SystemizerInstallResult
    data object GoogleAppMissing : SystemizerInstallResult
    data object UnsupportedRootManager : SystemizerInstallResult
    data object KernelSuMetamoduleMissing : SystemizerInstallResult
    data object KernelSuMetamoduleUnusable : SystemizerInstallResult

    /**
     * Google App 不是系统应用、却声明了 signature|privileged 权限：放进 `/system/priv-app`
     * 后 PMS 会在开机时强制校验这些权限必须在系统 privapp-permissions 白名单里，缺了就抛
     * "requires unavailable permission"，可能把 SystemServer 拖垮成开机循环。
     */
    data object PrivappAllowlistMissing : SystemizerInstallResult
    data class RootPermissionUnavailable(val rootManager: RootManager) : SystemizerInstallResult
    data class InstalledRebootRequired(val rootManager: RootManager) : SystemizerInstallResult
    data class Failed(val message: String, val commandOutput: String = "") : SystemizerInstallResult
}

internal class GoogleAppSystemizerInstaller(
    private val context: Context,
) {

    fun install(): SystemizerInstallResult {
        val appInfo = findGoogleAppInfo() ?: return SystemizerInstallResult.GoogleAppMissing
        if (isSystemApp(appInfo) && appInfo.hasPrivilegedPrivateFlag()) {
            return SystemizerInstallResult.AlreadySystemized
        }
        // 已经是系统应用时，厂商必然已经给过 privapp 白名单；只有「自装 + 声明特权权限」
        // 这个组合会踩开机循环，且用户自己补不了白名单，所以直接拒绝而不是装完等重启。
        if (!isSystemApp(appInfo) && declaredPrivilegedPermissions().isNotEmpty()) {
            return SystemizerInstallResult.PrivappAllowlistMissing
        }

        val rootManager = detectRootManager()
        if (rootManager == RootManager.UNSUPPORTED) {
            return SystemizerInstallResult.UnsupportedRootManager
        }
        if (!canRunRootCommands()) {
            return SystemizerInstallResult.RootPermissionUnavailable(rootManager)
        }

        val metamoduleState = if (rootManager == RootManager.KERNEL_SU) {
            kernelSuMetamoduleStateOnDevice()
        } else {
            KernelSuMetamoduleState.READY
        }
        return when (preflight(rootManager, metamoduleState)) {
            InstallPreflight.UNSUPPORTED_ROOT_MANAGER -> SystemizerInstallResult.UnsupportedRootManager
            InstallPreflight.KERNEL_SU_METAMODULE_MISSING -> SystemizerInstallResult.KernelSuMetamoduleMissing
            InstallPreflight.KERNEL_SU_METAMODULE_UNUSABLE -> SystemizerInstallResult.KernelSuMetamoduleUnusable
            InstallPreflight.READY -> installModule(rootManager)
        }
    }

    fun isGoogleAppSystemPrivApp(): Boolean {
        val appInfo = findGoogleAppInfo() ?: return false
        return isSystemApp(appInfo) && appInfo.hasPrivilegedPrivateFlag()
    }

    private fun isSystemApp(appInfo: ApplicationInfo): Boolean =
        appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 ||
            appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0

    /**
     * Google App 声明的 `signature|privileged` 权限集合。
     *
     * 返回空集说明它不声明任何特权权限，放进 priv-app 不会触发白名单强制校验。
     * 单个权限查不到定义时按「非特权」处理；整包读不到时返回空集（放行），调用方因此
     * 只在「不是系统应用」这一种确实缺白名单的情形下才用这个判定。
     */
    private fun declaredPrivilegedPermissions(): Set<String> {
        val packageInfo = runCatching {
            context.packageManager.getPackageInfo(
                GOOGLE_PACKAGE,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        }.getOrNull() ?: return emptySet()
        val requested = packageInfo.requestedPermissions ?: return emptySet()
        return requested.filterTo(mutableSetOf()) { name ->
            runCatching {
                // 公开 SDK 只有 int flags 的旧签名，PermissionInfoFlags 是 @SystemApi，编译期不存在。
                @Suppress("DEPRECATION")
                val level = context.packageManager.getPermissionInfo(name, 0).protectionLevel
                (level and PermissionInfo.PROTECTION_MASK_BASE) == PermissionInfo.PROTECTION_SIGNATURE &&
                    (level and PermissionInfo.PROTECTION_FLAG_PRIVILEGED) != 0
            }.getOrDefault(false)
        }
    }

    private fun installModule(rootManager: RootManager): SystemizerInstallResult {
        val moduleZip = runCatching { copyModuleAssetToCache() }
            .getOrElse {
                AndroidAgentLogger.error(
                    "Google App systemizer action=prepare outcome=failed " +
                        "errorType=${it.safeLogType()}"
                )
                return SystemizerInstallResult.Failed(localizedText(R.string.systemizer_resource_prepare_failed, "模块资源准备失败"))
            }

        val command = buildInstallCommand(rootManager, moduleZip.absolutePath)
        val result = runSu(command, timeoutSeconds = 120)
        return if (result.exitCode == 0) {
            AndroidAgentLogger.info(
                "Google App systemizer action=install outcome=succeeded " +
                    "rootManager=$rootManager exitCode=${result.exitCode} outputChars=${result.output.length}"
            )
            SystemizerInstallResult.InstalledRebootRequired(rootManager)
        } else {
            AndroidAgentLogger.error(
                "Google App systemizer action=install outcome=failed " +
                    "rootManager=$rootManager exitCode=${result.exitCode} outputChars=${result.output.length}"
            )
            SystemizerInstallResult.Failed(
                message = localizedText(R.string.systemizer_install_failed, "模块安装失败"),
                commandOutput = result.output.takeLast(1200),
            )
        }
    }

    private fun detectRootManager(): RootManager =
        detectRootManager(
            suVersionProbe = runProcess(timeoutSeconds = 8, "su", "-v").toRootProbeResult(),
        )

    private fun canRunRootCommands(): Boolean {
        val result = runSu("id -u", timeoutSeconds = 8)
        return result.exitCode == 0 && result.output.lineSequence().any { it.trim() == "0" }
    }

    /**
     * 一次性探测元模块的三个关键路径，交给 [kernelSuMetamoduleState] 判定。
     *
     * 末尾补 `true`：否则最后一条路径不存在时整条命令以非零退出，会把已探测到的结果一起丢掉。
     * 探测失败（无输出）一律按 MISSING 处理，宁可拒绝安装也不能放行一个不会生效的模块。
     */
    private fun kernelSuMetamoduleStateOnDevice(): KernelSuMetamoduleState {
        val paths = listOf(
            KERNEL_SU_METAMODULE_PATH,
            KERNEL_SU_METAMODULE_DISABLE_PATH,
            KERNEL_SU_METAMODULE_INSTALL_SCRIPT_PATH,
        )
        val script = paths.joinToString(separator = "; ") { path ->
            val escaped = path.escapeForSingleQuotedShell()
            "if [ -e '$escaped' ]; then echo '$escaped'; fi"
        } + "; true"
        val result = runSu(script, timeoutSeconds = 8)
        return kernelSuMetamoduleState(
            result.output.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        )
    }

    private fun copyModuleAssetToCache(): File {
        val target = File(context.cacheDir, MODULE_ASSET_NAME)
        context.assets.open(MODULE_ASSET_NAME).use { input ->
            target.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        target.setReadable(true, false)
        return target
    }

    private fun findGoogleAppInfo(): ApplicationInfo? =
        runCatching {
            context.packageManager.getApplicationInfo(
                GOOGLE_PACKAGE,
                PackageManager.ApplicationInfoFlags.of(0),
            )
        }.getOrNull()

    private fun runSu(command: String, timeoutSeconds: Long): RootCommandResult {
        return runProcess(timeoutSeconds, *RootSu.args(command))
    }

    private fun runProcess(timeoutSeconds: Long, vararg command: String): RootCommandResult {
        val process = runCatching {
            ProcessBuilder(*command)
                .redirectErrorStream(true)
                .start()
        }.getOrElse {
            return RootCommandResult(exitCode = -1, output = it.message.orEmpty())
        }

        val output = StringBuilder()
        val reader = thread(name = "google-systemizer-shell-reader") {
            runCatching {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { output.appendLine(it) }
                }
            }
        }

        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            reader.join(1000)
            return RootCommandResult(exitCode = -2, output = localizedText(R.string.systemizer_command_timeout, "命令执行超时"))
        }

        reader.join(1000)
        return RootCommandResult(exitCode = process.exitValue(), output = output.toString().trim())
    }

    companion object {
        private const val GOOGLE_PACKAGE = "com.google.android.googlequicksearchbox"
        private const val MODULE_ASSET_NAME = "googlequicksearchbox-systemizer.zip"
        private const val KERNEL_SU_METAMODULE_PATH = "/data/adb/metamodule"

        /** 元模块被禁用时的标记文件；存在时 `system/` 不会挂载。 */
        private const val KERNEL_SU_METAMODULE_DISABLE_PATH = "$KERNEL_SU_METAMODULE_PATH/disable"

        /**
         * 元模块的安装钩子。KernelSU 自带 installer.sh 调用 `mark_replace` 却没有定义它，
         * REPLACE 语义只能靠这个脚本补上；缺了它模块目录会被「合并」而不是「替换」。
         */
        private const val KERNEL_SU_METAMODULE_INSTALL_SCRIPT_PATH = "$KERNEL_SU_METAMODULE_PATH/metainstall.sh"

        fun detectRootManager(
            suVersionProbe: RootProbeResult = RootProbeResult(exitCode = -1, output = ""),
        ): RootManager = when {
            suVersionProbe.isKernelSu -> RootManager.KERNEL_SU
            suVersionProbe.isMagisk -> RootManager.MAGISK
            else -> RootManager.UNSUPPORTED
        }

        fun buildInstallCommand(rootManager: RootManager, zipPath: String): String =
            when (rootManager) {
                RootManager.MAGISK -> "magisk --install-module '${zipPath.escapeForSingleQuotedShell()}'"
                RootManager.KERNEL_SU -> buildKernelSuInstallCommand(zipPath)
                RootManager.UNSUPPORTED -> ""
            }

        private fun buildKernelSuInstallCommand(zipPath: String): String =
            "ksud module install '${zipPath.escapeForSingleQuotedShell()}'"

        /**
         * 由探测到的路径集合判定元模块是否真的能让 REPLACE 生效。
         *
         * @param existingPaths 设备上实际存在的路径集合。
         */
        fun kernelSuMetamoduleState(existingPaths: Set<String>): KernelSuMetamoduleState = when {
            KERNEL_SU_METAMODULE_PATH !in existingPaths -> KernelSuMetamoduleState.MISSING
            KERNEL_SU_METAMODULE_DISABLE_PATH in existingPaths -> KernelSuMetamoduleState.UNUSABLE
            KERNEL_SU_METAMODULE_INSTALL_SCRIPT_PATH !in existingPaths -> KernelSuMetamoduleState.UNUSABLE
            else -> KernelSuMetamoduleState.READY
        }

        fun preflight(
            rootManager: RootManager,
            metamoduleState: KernelSuMetamoduleState,
        ): InstallPreflight =
            when {
                rootManager == RootManager.UNSUPPORTED -> InstallPreflight.UNSUPPORTED_ROOT_MANAGER
                rootManager != RootManager.KERNEL_SU -> InstallPreflight.READY
                metamoduleState == KernelSuMetamoduleState.MISSING ->
                    InstallPreflight.KERNEL_SU_METAMODULE_MISSING
                metamoduleState == KernelSuMetamoduleState.UNUSABLE ->
                    InstallPreflight.KERNEL_SU_METAMODULE_UNUSABLE
                else -> InstallPreflight.READY
            }

        internal val kernelSuMetamodulePath: String
            get() = KERNEL_SU_METAMODULE_PATH
    }
}

private data class RootCommandResult(
    val exitCode: Int,
    val output: String,
) {
    fun toRootProbeResult(): RootProbeResult =
        RootProbeResult(exitCode = exitCode, output = output)
}

private fun ApplicationInfo.hasPrivilegedPrivateFlag(): Boolean {
    val privateFlags = runCatching {
        ApplicationInfo::class.java
            .getDeclaredField("privateFlags")
            .also { it.isAccessible = true }
            .getInt(this)
    }.getOrNull()

    val privilegedFlag = runCatching {
        ApplicationInfo::class.java
            .getDeclaredField("PRIVATE_FLAG_PRIVILEGED")
            .getInt(null)
    }.getOrDefault(1 shl 3)

    if (privateFlags != null) {
        return privateFlags and privilegedFlag != 0
    }

    return sourceDir?.contains("/priv-app/") == true ||
        publicSourceDir?.contains("/priv-app/") == true
}

private fun String.escapeForSingleQuotedShell(): String =
    replace("'", "'\\''")
