package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemoteAgentOption
import io.github.mangi.eta.agent.remote.RemoteDirectoryEntry
import io.github.mangi.eta.agent.remote.RemoteHost
import io.github.mangi.eta.agent.remote.RemoteHostBlocker
import io.github.mangi.eta.agent.remote.RemotePath
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 新建会话的三跳（机器 → 目录 → spawn）里**所有能离线验证的部分**。
 *
 * 抽出来是因为这三跳的难点全在「报文怎么读」和「路径怎么拼」，而两者都不需要网络：
 * 把它们留在适配器里就只能靠真机点一遍才知道对不对。适配器只负责发请求、接异常，
 * 判定与拼装全在这里。
 *
 * 三跳的实测依据见 `docs/HAPI_REMOTE_PLAN.md` §14.1、§14.3。
 */
internal object HapiSpawn {

    /** hub 用来判断「这台 runner 支不支持新建会话」的能力名；没有它 spawn 一定被拒。 */
    const val AGENT_AVAILABILITY = "agent-availability"

    private const val RUNNER_RUNNING = "running"
    private const val TYPE_SUCCESS = "success"
    private const val TYPE_DIRECTORY = "directory"

    // ─── 第一跳：机器 ──────────────────────────────────────────────────────

    /**
     * `GET /api/machines` 的响应 → 可选机器。
     *
     * 报文不认识时返回空表而不是抛：机器列表读不出来只意味着「现在没得选」，
     * 而这里抛异常会让界面把一次解码问题报成「连接失败」。
     */
    fun hosts(machinesJson: String): List<RemoteHost> {
        val page = runCatching {
            hapiJson.decodeFromString(HapiMachinePage.serializer(), machinesJson)
        }.getOrNull() ?: return emptyList()
        // 没有 id 的机器直接丢掉：后面两跳都要拿 id 拼路径（`/machines/:id/...`），
        // 空 id 会拼出一个必然 404 的地址，而界面上它看起来和别的机器一模一样。
        return page.machines.filter { it.id.isNotBlank() }.map { it.toHost() }
    }

    private fun HapiMachine.toHost(): RemoteHost {
        val meta = metadata
        val agents = runnerState?.capabilities?.agentConfigs
            .orEmpty()
            .mapNotNull { config -> config.flavor.trim().takeIf { it.isNotEmpty() } }
            .distinct()
            .map { RemoteAgentOption(id = it, label = agentLabel(it)) }

        // workspaceRoots 为空**不等于**不能建：hub 侧的判定是「没有 roots 就不限制」
        // （`isWithinSpawnRoots` 对空表恒真），所以退回 home 目录当起点。
        val roots = meta?.workspaceRoots
            .orEmpty()
            .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            .distinct()
            .ifEmpty { listOfNotNull(meta?.homeDir?.trim()?.takeIf(String::isNotEmpty)) }

        // 顺序有讲究：runner 太旧/离线时 agentConfigs 本来就可能是空的，
        // 先判「没 agent」会把一个「升级一下就好」说成「这台机器什么都没有」。
        val blocker = when {
            meta?.capabilities?.contains(AGENT_AVAILABILITY) != true -> RemoteHostBlocker.RunnerUpgradeRequired
            !isRunnerRunning() -> RemoteHostBlocker.Offline
            agents.isEmpty() -> RemoteHostBlocker.NoAgents
            roots.isEmpty() -> RemoteHostBlocker.NoDirectory
            else -> null
        }

        val name = meta?.host?.trim()?.takeIf(String::isNotEmpty) ?: id.take(8)
        return RemoteHost(id = id, name = name, roots = roots, agents = agents, blocker = blocker)
    }

    /** runner 进程在不在跑。`status` 缺失的旧版本退回机器上的 `active` 位。 */
    private fun HapiMachine.isRunnerRunning(): Boolean {
        val status = runnerState?.status.orEmpty()
        return if (status.isNotEmpty()) status == RUNNER_RUNNING else active
    }

    /**
     * flavor → 展示名。
     *
     * 只做首字母大写，**不编品牌全名**：`claude` → `Claude`、`pi` → `Pi` 是安全的，
     * 而把 `agy` 猜成「Agy CLI」、把 `dsh` 猜成某个产品名就是瞎编——这两个 flavor
     * 连 hub 自己的界面上都只显示原词。
     */
    fun agentLabel(flavor: String): String =
        flavor.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }

    // ─── 第二跳：目录 ──────────────────────────────────────────────────────

    /** `POST /api/machines/:id/list-directory` 的请求体。[path] 必须是绝对路径。 */
    fun listDirectoryBody(path: String): String = buildJsonObject {
        put("path", path)
        // 隐藏目录（`.git`、`.config`…）在选工作目录时只是噪音；需要时再开。
        put("includeHidden", false)
    }.toString()

    /**
     * 目录列表的响应 → 条目（目录优先，再按名字）。
     *
     * 条目里只有**名字**（实测：`{"name":"Claw","type":"directory",…}`），绝对路径由
     * [childPath] 在这里拼。若哪天 hub 改成回绝对路径，拼出来的会是 `/w//w/Claw` 这种
     * 东西——真机上第一次列举就能看出来。
     *
     * `success:false` 与「报文看不懂」都抛：这两种情况下界面拿到的空列表和
     * 「这个目录是空的」长得一模一样，而用户会以为自己选错了目录。
     */
    fun entries(directoryJson: String, parent: String): List<RemoteDirectoryEntry> {
        val response = runCatching {
            hapiJson.decodeFromString(HapiDirectoryResponse.serializer(), directoryJson)
        }.getOrNull() ?: throw IllegalStateException("目录列表的响应看不懂")
        if (!response.success) {
            throw IllegalStateException(
                response.error?.takeIf { it.isNotBlank() } ?: "读取目录失败",
            )
        }
        return response.entries
            .filter { it.name.isNotBlank() && it.name != "." && it.name != ".." }
            .map { entry ->
                RemoteDirectoryEntry(
                    name = entry.name,
                    path = childPath(parent, entry.name),
                    isDirectory = entry.type == TYPE_DIRECTORY,
                    isGitRepo = entry.isGitRepo == true,
                )
            }
            .sortedWith(
                compareByDescending<RemoteDirectoryEntry> { it.isDirectory }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
    }

    // ─── 第三跳：spawn ─────────────────────────────────────────────────────

    /**
     * `POST /api/machines/:id/spawn` 的请求体。
     *
     * 只带 `directory` 与 `agent` 两个字段，**故意不带 `model` / `effort` /
     * `permissionMode`**：hub 会把缺的字段用它自己的 spawn 默认值补齐
     * （`ea({...}, defaults)`），我们随便填一个反而会把用户在电脑上配好的默认覆盖掉。
     *
     * 也不能带 `message` / `text` 之类的首条消息：hub 会直接回
     * `spawn_remit_not_supported`——这个端点只建空会话。
     */
    fun spawnBody(directory: String, agent: String): String = buildJsonObject {
        put("directory", directory)
        put("agent", agent)
    }.toString()

    /**
     * spawn 的响应 → 新会话 id。
     *
     * **失败也是 HTTP 200**，所以只能读 `type`：成功是 `{"type":"success","sessionId"}`，
     * 失败是 `{"type":"error","message","code"}`。把服务端的原话抛出去——`outside
     * workspace roots` 这种说法比一句「新建失败」有用得多。
     */
    fun spawnedSessionId(response: String): String {
        val parsed = runCatching {
            hapiJson.decodeFromString(HapiSpawnResponse.serializer(), response)
        }.getOrNull() ?: throw IllegalStateException("新建会话的响应看不懂")
        val sessionId = parsed.sessionId?.takeIf { it.isNotBlank() }
        if (parsed.type == TYPE_SUCCESS && sessionId != null) return sessionId
        throw IllegalStateException(parsed.message?.takeIf { it.isNotBlank() } ?: "新建会话失败")
    }

    /**
     * 非 2xx 的响应体 → 一句能显示的话；认不出来返回 null。
     *
     * hub 的失败体有两种形状：路由守卫与 zod 校验给 `{"error":"…"}`（状态码 400/409/500），
     * spawn 的业务失败给 `{"type":"error","message":"…"}`（状态码 200）。后者走
     * [spawnedSessionId]，前者只能在这里捞——`HapiHttpException.message` 只有
     * `HTTP 400`，用户看到的会是一个没有任何信息量的状态码。
     */
    fun failureMessage(body: String): String? {
        val obj = runCatching { hapiJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        return listOf("error", "message")
            .mapNotNull { key -> (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content }
            .firstOrNull { it.isNotBlank() }
    }

    // ─── 路径 ──────────────────────────────────────────────────────────────
    //
    // hub 只认绝对路径，而它返回的条目只有名字。拼接与边界判断都在 `RemotePath` 里
    // （界面也要用同一份），这里直接用它，不再转一层。

    /** 拼子路径。 */
    private fun childPath(parent: String, name: String): String = RemotePath.child(parent, name)
}
