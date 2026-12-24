package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemoteHostBlocker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 新建会话三跳的纯逻辑。
 *
 * 这里的每一条断言都对应一个「猜错就会静默出错」的点：机器能不能建、agent 清单从哪来、
 * 目录怎么拼、spawn 的失败为什么不能靠状态码判断。真机跑一遍只能证明「某一台机器上能通」，
 * 证明不了这些分支。
 */
class HapiSpawnTest {

    private fun machine(
        id: String = "m1",
        host: String? = "build-box",
        capabilities: String? = null,
        workspaceRoots: String? = null,
        homeDir: String? = null,
        runnerStatus: String? = "running",
        flavors: List<String> = listOf("claude", "codex"),
        active: Boolean = true,
    ): String {
        val meta = buildList {
            host?.let { add("\"host\":\"$it\"") }
            homeDir?.let { add("\"homeDir\":\"$it\"") }
            capabilities?.let { add("\"capabilities\":$it") }
            workspaceRoots?.let { add("\"workspaceRoots\":$workspaceRoots") }
        }.joinToString(",")
        val runner = buildList {
            runnerStatus?.let { add("\"status\":\"$it\"") }
            add("\"capabilities\":{\"agentConfigs\":[${flavors.joinToString(",") { "{\"flavor\":\"$it\"}" }}]}")
        }.joinToString(",")
        return """{"id":"$id","active":$active,"metadata":{$meta},"runnerState":{$runner}}"""
    }

    private fun page(vararg machines: String): String =
        """{"machines":[${machines.joinToString(",")}]}"""

    // ─── 机器 ──────────────────────────────────────────────────────────────

    @Test
    fun hostsCarryRootsAgentsAndNoBlockerWhenEverythingIsInPlace() {
        val hosts = HapiSpawn.hosts(
            page(
                machine(
                    capabilities = """["agent-availability"]""",
                    workspaceRoots = """["/workspace"]""",
                ),
            ),
        )

        assertEquals(1, hosts.size)
        val host = hosts.single()
        assertEquals("m1", host.id)
        assertEquals("build-box", host.name)
        assertEquals(listOf("/workspace"), host.roots)
        assertEquals(listOf("claude", "codex"), host.agents.map { it.id })
        assertNull(host.blocker)
        assertTrue(host.spawnable)
    }

    @Test
    fun missingAgentAvailabilityBlamesTheRunnerNotTheMachine() {
        // hub 的 spawn 路由第一件事就是查这条能力，缺了直接回 runner_upgrade_required。
        // 在客户端先认出来，用户看到的是「升级一下」而不是「新建失败」。
        val host = HapiSpawn.hosts(
            page(machine(capabilities = """["workspace-file-access"]""", workspaceRoots = """["/w"]""")),
        ).single()

        assertEquals(RemoteHostBlocker.RunnerUpgradeRequired, host.blocker)
        assertFalse(host.spawnable)
    }

    @Test
    fun offlineRunnerIsReportedBeforeTheEmptyAgentList() {
        // 顺序有讲究：runner 停了，agentConfigs 本来就是空的。先判「没 agent」会把
        // 一个「机器不在线」说成「这台机器什么都没有」。
        val host = HapiSpawn.hosts(
            page(
                machine(
                    capabilities = """["agent-availability"]""",
                    workspaceRoots = """["/w"]""",
                    runnerStatus = "shutting-down",
                    flavors = emptyList(),
                ),
            ),
        ).single()

        assertEquals(RemoteHostBlocker.Offline, host.blocker)
    }

    @Test
    fun runnerWithoutStatusFallsBackToTheMachineActiveFlag() {
        val running = HapiSpawn.hosts(
            page(
                machine(
                    capabilities = """["agent-availability"]""",
                    workspaceRoots = """["/w"]""",
                    runnerStatus = null,
                    active = true,
                ),
            ),
        ).single()
        assertNull(running.blocker)

        val stopped = HapiSpawn.hosts(
            page(
                machine(
                    capabilities = """["agent-availability"]""",
                    workspaceRoots = """["/w"]""",
                    runnerStatus = null,
                    active = false,
                ),
            ),
        ).single()
        assertEquals(RemoteHostBlocker.Offline, stopped.blocker)
    }

    @Test
    fun emptyWorkspaceRootsFallBackToHomeInsteadOfBlocking() {
        // hub 侧的判定是「没有 roots 就不限制」（isWithinSpawnRoots 对空表恒真），
        // 所以空表不是错误，起点退回 home 目录就行。
        val host = HapiSpawn.hosts(
            page(
                machine(
                    capabilities = """["agent-availability"]""",
                    workspaceRoots = """[]""",
                    homeDir = "/home/example",
                ),
            ),
        ).single()

        assertEquals(listOf("/home/example"), host.roots)
        assertNull(host.blocker)
    }

    @Test
    fun aMachineWithNeitherRootsNorHomeHasNowhereToStart() {
        val host = HapiSpawn.hosts(
            page(machine(capabilities = """["agent-availability"]""", workspaceRoots = """[]""")),
        ).single()

        assertEquals(RemoteHostBlocker.NoDirectory, host.blocker)
    }

    @Test
    fun agentLabelsCapitalizeWithoutInventingBrandNames() {
        // `agy` / `dsh` 这种连 hub 自己的界面都只显示原词，我们不替它编全名。
        assertEquals("Claude", HapiSpawn.agentLabel("claude"))
        assertEquals("Pi", HapiSpawn.agentLabel("pi"))
        assertEquals("Agy", HapiSpawn.agentLabel("agy"))
        assertEquals("Opencode", HapiSpawn.agentLabel("opencode"))
    }

    @Test
    fun duplicateAndBlankFlavorsCollapse() {
        val host = HapiSpawn.hosts(
            page(
                machine(
                    capabilities = """["agent-availability"]""",
                    workspaceRoots = """["/w"]""",
                    flavors = listOf("claude", "claude", "", "pi"),
                ),
            ),
        ).single()

        assertEquals(listOf("claude", "pi"), host.agents.map { it.id })
    }

    @Test
    fun undecodableMachineListIsEmptyRatherThanAnException() {
        // 读不出来只意味着「现在没得选」，抛异常会让界面把一次解码问题报成连接失败。
        assertTrue(HapiSpawn.hosts("not json").isEmpty())
        assertTrue(HapiSpawn.hosts("""{"machines":"nope"}""").isEmpty())
    }

    @Test
    fun machinesWithoutAnIdAreDropped() {
        // 后两跳都拿 id 拼路径（`/machines/:id/list-directory`），空 id 拼出来的地址
        // 必然 404，而它在界面上和别的机器长得一模一样。
        val hosts = HapiSpawn.hosts(page(machine(id = ""), machine(id = "m2")))

        assertEquals(listOf("m2"), hosts.map { it.id })
    }

    // ─── 目录 ──────────────────────────────────────────────────────────────

    @Test
    fun entriesGetAbsolutePathsAndDirectoriesComeFirst() {
        val json = """
            {"success":true,"entries":[
              {"name":"zeta","type":"file","size":1,"modified":1,"isGitRepo":false},
              {"name":"beta","type":"directory","size":4096,"modified":1,"isGitRepo":true},
              {"name":"Alpha","type":"directory","size":4096,"modified":1,"isGitRepo":false}
            ]}
        """.trimIndent()

        val entries = HapiSpawn.entries(json, "/workspace")

        assertEquals(listOf("Alpha", "beta", "zeta"), entries.map { it.name })
        assertEquals(listOf("/workspace/Alpha", "/workspace/beta", "/workspace/zeta"), entries.map { it.path })
        assertEquals(listOf(true, true, false), entries.map { it.isDirectory })
        // isGitRepo 只对目录有意义；这里如实透传，界面自己决定怎么显示。
        assertTrue(entries.first { it.name == "beta" }.isGitRepo)
        assertFalse(entries.first { it.name == "Alpha" }.isGitRepo)
    }

    @Test
    fun selfAndParentEntriesAreDropped() {
        val json = """
            {"success":true,"entries":[
              {"name":".","type":"directory"},
              {"name":"..","type":"directory"},
              {"name":"  ","type":"directory"},
              {"name":"real","type":"directory"}
            ]}
        """.trimIndent()

        assertEquals(listOf("real"), HapiSpawn.entries(json, "/w").map { it.name })
    }

    @Test
    fun aFailedListingThrowsInsteadOfLookingEmpty() {
        // 空列表和「这个目录是空的」长得一模一样，而用户会以为自己选错了目录。
        try {
            HapiSpawn.entries("""{"success":false,"error":"ENOENT: no such file"}""", "/w")
            fail("失败的目录列举必须抛异常")
        } catch (e: IllegalStateException) {
            assertEquals("ENOENT: no such file", e.message)
        }
    }

    @Test
    fun listingBodyAlwaysCarriesAnAbsolutePathAndSkipsHidden() {
        val body = HapiSpawn.listDirectoryBody("/workspace/app")
        assertTrue(body.contains("\"path\":\"/workspace/app\""))
        // 隐藏目录在选工作目录时只是噪音。
        assertTrue(body.contains("\"includeHidden\":false"))
    }

    // ─── spawn ─────────────────────────────────────────────────────────────

    @Test
    fun spawnBodyCarriesOnlyDirectoryAndAgent() {
        val body = HapiSpawn.spawnBody("/workspace/app", "claude")

        assertTrue(body.contains("\"directory\":\"/workspace/app\""))
        assertTrue(body.contains("\"agent\":\"claude\""))
        // 缺的字段由 hub 用它自己的 spawn 默认值补齐；我们填一个反而会覆盖用户在电脑上的配置。
        assertFalse(body.contains("model"))
        assertFalse(body.contains("effort"))
        assertFalse(body.contains("permissionMode"))
        // 这个端点只建空会话，带首条消息会被回 spawn_remit_not_supported。
        assertFalse(body.contains("message"))
        assertFalse(body.contains("text"))
    }

    @Test
    fun spawnSuccessYieldsTheSessionId() {
        val id = HapiSpawn.spawnedSessionId("""{"type":"success","sessionId":"s-42"}""")
        assertEquals("s-42", id)
    }

    @Test
    fun spawnErrorSurfacesTheServersOwnWords() {
        // 失败也是 HTTP 200，所以只能读 type。服务端的原话（这里是目录越界）
        // 比一句通用的「新建失败」有用得多。
        try {
            HapiSpawn.spawnedSessionId(
                """{"type":"error","message":"directory is outside workspace roots","code":"outside_workspace_roots"}""",
            )
            fail("type=error 必须抛异常")
        } catch (e: IllegalStateException) {
            assertEquals("directory is outside workspace roots", e.message)
        }
    }

    @Test
    fun successWithoutASessionIdIsAFailureNotAnEmptyPath() {
        // 少了 sessionId 就不知道该切到哪条会话；当成空串往下走会在界面上留一条幽灵会话。
        try {
            HapiSpawn.spawnedSessionId("""{"type":"success"}""")
            fail("没有 sessionId 的 success 必须抛异常")
        } catch (e: IllegalStateException) {
            assertEquals("新建会话失败", e.message)
        }
    }

    @Test
    fun anUndecodableSpawnResponseDoesNotProduceAnId() {
        try {
            HapiSpawn.spawnedSessionId("<html>502</html>")
            fail("看不懂的响应必须抛异常")
        } catch (e: IllegalStateException) {
            assertEquals("新建会话的响应看不懂", e.message)
        }
    }

    @Test
    fun aNonSuccessStatusBodyYieldsTheServersOwnSentence() {
        // 400/500 的体是 `{"error":"…"}`，而 `HapiHttpException.message` 只有 `HTTP 400`。
        // 不把这句话捞出来，用户看到的就是一个没有任何信息量的状态码。
        assertEquals(
            "AGY only supports remote mode",
            HapiSpawn.failureMessage("""{"error":"AGY only supports remote mode"}"""),
        )
        assertEquals("Invalid body", HapiSpawn.failureMessage("""{"message":"Invalid body"}"""))
        // 认不出来就返回 null，让调用方退回状态码——不能编一句话。
        assertNull(HapiSpawn.failureMessage("<html>502</html>"))
        assertNull(HapiSpawn.failureMessage("""{"error":""}"""))
    }
}
