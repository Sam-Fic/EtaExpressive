package io.github.mangi.eta.data.repository

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import io.github.mangi.eta.agent.model.AgentHttpClient
import io.github.mangi.eta.core.ResumableDownload
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.AppUpdateOffer
import io.github.mangi.eta.data.model.AppVersion
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

internal object AppUpdateRepository {
    const val FILE_PROVIDER_AUTHORITY = "io.github.mangi.eta.fileprovider"
    const val LATEST_RELEASE_URL = "https://api.github.com/repos/Sam-Fic/Eta/releases/latest"
    private const val MAX_APK_BYTES = 120L * 1024L * 1024L

    /**
     * GitHub 的国内下载代理。
     *
     * 更新元数据与安装包都先直连 GitHub，失败后按这里的顺序改走代理；代理只改变传输路径，
     * 返回内容仍是同一个公开 Release，落盘前的大小校验与系统安装器签名校验不变。
     */
    private val GITHUB_PROXY_PREFIXES = listOf("https://gh-proxy.com/")

    /**
     * 同一版本的自动提醒间隔。
     *
     * 用户点「稍后」后，一天之内多次冷启动不应该反复被同一个版本拦一次；
     * 过了这个窗口自动检查才会再提。手动检查与更高版本不受影响。
     */
    private const val PROMPT_INTERVAL_MS = 24L * 60L * 60L * 1000L

    fun currentVersionName(context: Context): String =
        runCatching {
            context.packageManager
                .getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
                .versionName
        }.getOrNull().orEmpty()

    /**
     * 检查更新。
     *
     * 自动检查（冷启动）不要传 `respectIgnored = false`：用户点了「忽略此版本」之后，
     * 只应该在发布更高版本时再提醒。用户在关于页主动检查时传 `false`，否则会
     * 因为命中忽略列表或提醒节流而错误地提示「已是最新版本」。
     */
    suspend fun checkForUpdate(
        context: Context,
        respectIgnored: Boolean = true,
    ): Result<AppUpdateOffer?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val current = currentVersionName(context)
                val offer = fetchLatest()
                if (offer == null) return@runCatching null
                val newer = AppVersion.isNewer(offer.versionName, current) ||
                    AppVersion.isNewer(offer.tagName, current)
                if (!newer) {
                    return@runCatching null
                }
                if (respectIgnored && isIgnored(offer)) {
                    return@runCatching null
                }
                if (respectIgnored && recentlyPrompted(offer)) {
                    return@runCatching null
                }
                offer
            }
        }

    /** 同一版本在 [PROMPT_INTERVAL_MS] 内已经提醒过。 */
    private suspend fun recentlyPrompted(offer: AppUpdateOffer): Boolean {
        val (version, promptedAt) = SettingsDataStore.updateLastPrompt()
        if (promptedAt <= 0L) return false
        if (AppVersion.normalize(version) != offer.normalizedVersion) return false
        return System.currentTimeMillis() - promptedAt < PROMPT_INTERVAL_MS
    }

    /** 记住“这个版本刚刚提醒过”，用于 [recentlyPrompted] 的节流。 */
    suspend fun markPrompted(offer: AppUpdateOffer) {
        SettingsDataStore.setUpdateLastPrompt(offer.normalizedVersion, System.currentTimeMillis())
    }

    /**
     * 该 offer 是否已被用户忽略。
     *
     * 忽略是“不高于已忽略版本都不再提醒”，所以用户忽略 5.3.16 后，5.3.17 仍会提示。
     */
    private suspend fun isIgnored(offer: AppUpdateOffer): Boolean =
        AppVersion.isIgnoredBy(
            remoteVersion = offer.normalizedVersion,
            ignoredVersion = SettingsDataStore.updateDismissedVersion(),
        )

    /**
     * 用户选择「忽略此版本」：持久化后，自动检查不再提示该版本及更低版本。
     */
    suspend fun dismissVersion(version: String) {
        val normalized = AppVersion.normalize(version)
        if (normalized.isNotBlank()) {
            SettingsDataStore.setUpdateDismissedVersion(normalized)
            // 忽略本身就意味着长期静默，不必再占着“刚刚提醒过”的标记。
            SettingsDataStore.setUpdateLastPrompt("", 0L)
        }
    }

    /**
     * 下载 APK，支持进度回调。下载完成后返回文件路径。
     * 进度回调在 IO 线程上调用，UI 线程请通过其他机制（如 StateFlow/LiveData）接收。
     */
    suspend fun downloadApk(
        context: Context,
        offer: AppUpdateOffer,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    ): File = withContext(Dispatchers.IO) {
        // 只收 https：feed 源是 GitHub API（恒 https），release asset 的
        // browser_download_url 也恒为 https；明文下载面一律拒绝。
        val url = offer.apkUrl?.takeIf { it.startsWith("https") }
            ?: error("没有可下载的安装包")
        val destination = apkDestination(context, offer)
        destination.parentFile?.mkdirs()
        // `.part` 与目标同目录：取消/进程被杀都保留，下次同一 URL 才续传；校验通过才改名。
        val part = File(destination.path + ".part")
        var completed = false
        var resumed = false
        var lastFailure: Throwable? = null
        for (candidate in downloadCandidates(url)) {
            try {
                resumed = ResumableDownload.download(
                    client = AgentHttpClient.client,
                    url = candidate,
                    part = part,
                    maxBytes = MAX_APK_BYTES,
                    headers = mapOf("Accept" to "application/octet-stream"),
                    onProgress = { bytesRead, totalBytes -> onProgress?.invoke(bytesRead, totalBytes ?: 0L) },
                )
                if (!part.isFile || part.length() <= 0L) error("下载失败")
                completed = true
                break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                lastFailure = failure
            }
        }
        if (!completed) throw lastFailure ?: IllegalStateException("下载失败")
        if (!ResumableDownload.commit(part, destination)) error("无法写入安装包")
        if (resumed) {
            // 续传后的完整文件仍要过大小校验；AppUpdateService/系统安装器后续还会校验签名。
            if (destination.length() > MAX_APK_BYTES) {
                destination.delete()
                error("安装包过大")
            }
        }
        destination
    }

    /** 已经存在的可续传字节数；对话框据此把按钮文案换成「继续下载」。 */
    fun partialDownloadBytes(context: Context, offer: AppUpdateOffer): Long {
        val url = offer.apkUrl?.takeIf { it.startsWith("https") } ?: return 0L
        val destination = apkDestination(context, offer)
        val part = File(destination.path + ".part")
        return downloadCandidates(url).maxOfOrNull { candidate ->
            ResumableDownload.partialBytes(part, candidate)
        } ?: 0L
    }

    /** 直连 GitHub 优先，失败后再依次尝试国内代理。 */
    private fun downloadCandidates(url: String): List<String> =
        (listOf(url) + GITHUB_PROXY_PREFIXES.map { prefix -> prefix + url }).distinct()

    private fun apkDestination(context: Context, offer: AppUpdateOffer): File {
        val name = offer.apkName
            ?.substringAfterLast('/')
            ?.takeIf { it.endsWith(".apk", ignoreCase = true) }
            ?: "eta-${offer.normalizedVersion.ifBlank { "update" }}.apk"
        val dir = File(context.applicationContext.cacheDir, "updates").apply { mkdirs() }
        return File(dir, name)
    }

    fun canInstallPackages(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun requestInstallPermission(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun installApk(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openReleasePage(context: Context, offer: AppUpdateOffer) {
        val url = offer.htmlUrl.ifBlank { offer.apkUrl }.orEmpty()
        if (url.isBlank()) return
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun fetchLatest(): AppUpdateOffer? {
        var lastFailure: Throwable? = null
        for (url in downloadCandidates(LATEST_RELEASE_URL)) {
            try {
                return fetchLatestFrom(url)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                lastFailure = failure
            }
        }
        throw lastFailure ?: IllegalStateException("检查更新失败")
    }

    private fun fetchLatestFrom(url: String): AppUpdateOffer? {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .get()
            .build()
        return AgentHttpClient.client.newCall(request).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) {
                error("检查更新失败 HTTP ${response.code}")
            }
            AppUpdateParser.parseLatestRelease(body)
        }
    }
}
