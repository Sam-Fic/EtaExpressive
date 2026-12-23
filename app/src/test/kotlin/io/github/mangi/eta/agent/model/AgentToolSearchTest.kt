package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具级搜索（移植自 ZCode 的 ToolSearch 本地投影）：
 * 分词（camelCase/snake_case/MCP 名）、select: 精确选择、+term 必含词与评分排序，
 * 以及 `tools_search` 在目录中的下发条件（与 tools_use_group 同一门面）。
 */
class AgentToolSearchTest {
    private fun candidate(
        name: String,
        description: String? = null,
        mcp: Boolean = false,
        groupId: String = "g",
        searchHint: String? = null,
        aliases: List<String> = emptyList(),
    ) = AgentToolSearch.Candidate(name, description, searchHint, mcp, groupId, aliases)

    @Test fun keywordMatchesCamelCaseTokens() {
        val hits = AgentToolSearch.search(
            "send text",
            listOf(
                candidate("sendTextMessage", "Send a text message to a contact"),
                candidate("observeScreen", "Read the current screen"),
            ),
        )
        assertEquals(listOf("sendTextMessage"), hits.map { it.name })
    }

    @Test fun snakeCaseTokensMatch() {
        val hits = AgentToolSearch.search(
            "terminal run",
            listOf(
                candidate("run_command", "Run a shell command in a terminal session"),
                candidate("read_file", "Read a file"),
            ),
        )
        assertEquals(listOf("run_command"), hits.map { it.name })
    }

    @Test fun mcpNameTokensScoreServerAndTool() {
        val hits = AgentToolSearch.search(
            "browser navigate",
            listOf(
                candidate("mcp_webtools_browser_navigate_ab12", "Navigate the browser", mcp = true, groupId = "mcp:s1"),
                candidate("mcp_webtools_notes_add_cd34", "Add a note", mcp = true, groupId = "mcp:s1"),
            ),
        )
        assertEquals(listOf("mcp_webtools_browser_navigate_ab12"), hits.map { it.name })
    }

    /** 真实装配名是 8 位十六进制摘要；分词必须仍能拆出 server/tool。 */
    @Test fun mcpNameWithEightHexDigestStillScores() {
        val hits = AgentToolSearch.search(
            "browser navigate",
            listOf(
                candidate("mcp_webtools_browser_navigate_ab12cd34", "Navigate", mcp = true, groupId = "mcp:s1"),
                candidate("mcp_webtools_notes_add_ef56ab78", "Add a note", mcp = true, groupId = "mcp:s1"),
            ),
        )
        assertEquals(listOf("mcp_webtools_browser_navigate_ab12cd34"), hits.map { it.name })
    }

    @Test fun mcpPrefixQueryReturnsPrefixMatches() {
        val hits = AgentToolSearch.search(
            "mcp_webtools_",
            listOf(
                candidate("mcp_webtools_browser_navigate_ab12", null, mcp = true, groupId = "mcp:s1"),
                candidate("read_file", null),
            ),
        )
        assertEquals(listOf("mcp_webtools_browser_navigate_ab12"), hits.map { it.name })
    }

    @Test fun selectPicksExactNames() {
        val hits = AgentToolSearch.search(
            "select:read_file,run_command",
            listOf(
                candidate("read_file"),
                candidate("run_command"),
                candidate("observe_screen"),
            ),
        )
        assertEquals(listOf("read_file", "run_command"), hits.map { it.name })
    }

    /** `select:` 可直接用 MCP 原始工具名与 `server/tool`，不必记装配名。 */
    @Test fun selectResolvesMcpAliases() {
        val candidates = listOf(
            candidate(
                "mcp_github_create_issue_ab12",
                mcp = true,
                groupId = "mcp:github",
                aliases = listOf("GitHub/create_issue", "create_issue", "Create issue"),
            ),
            candidate("read_file"),
        )
        assertEquals(
            listOf("mcp_github_create_issue_ab12"),
            AgentToolSearch.search("select:create_issue", candidates).map { it.name },
        )
        assertEquals(
            listOf("mcp_github_create_issue_ab12"),
            AgentToolSearch.search("select:GitHub/create_issue", candidates).map { it.name },
        )
    }

    /** 同一裸名存在于多个 server 时全部返回，由回执按组展示，不静默挑一个。 */
    @Test fun selectKeepsAmbiguousAliases() {
        val candidates = listOf(
            candidate(
                "mcp_github_search_ab12",
                mcp = true,
                groupId = "mcp:github",
                aliases = listOf("search"),
            ),
            candidate(
                "mcp_gitlab_search_cd34",
                mcp = true,
                groupId = "mcp:gitlab",
                aliases = listOf("search"),
            ),
        )
        assertEquals(
            setOf("mcp_github_search_ab12", "mcp_gitlab_search_cd34"),
            AgentToolSearch.search("select:search", candidates).map { it.name }.toSet(),
        )
    }

    @Test fun searchHintParticipatesInScoring() {
        val hits = AgentToolSearch.search(
            "reminder",
            listOf(
                candidate("create_event", "Create an event", searchHint = "schedule calendar reminder"),
                candidate("read_file", "Read a file"),
            ),
        )
        assertEquals(listOf("create_event"), hits.map { it.name })
    }

    @Test fun requiredTermFiltersNonMatches() {
        val hits = AgentToolSearch.search(
            "+slack send",
            listOf(
                candidate("send_message", "Send a slack message to a channel"),
                candidate("send_message_sms", "Send an SMS"),
            ),
        )
        assertEquals(listOf("send_message"), hits.map { it.name })
    }

    @Test fun descriptionTermsRankCandidates() {
        val hits = AgentToolSearch.search(
            "calendar",
            listOf(
                candidate("create_event", "Create a calendar event"),
                candidate("read_file", "Read a file"),
            ),
        )
        assertEquals(listOf("create_event"), hits.map { it.name })
    }

    @Test fun noMatchReturnsEmpty() {
        val hits = AgentToolSearch.search(
            "quantum",
            listOf(candidate("read_file", "Read a file")),
        )
        assertTrue(hits.isEmpty())
    }

    @Test fun maxResultsBoundsOutput() {
        val candidates = (1..10).map { index -> candidate("tool_$index", "tool number $index for testing") }
        val hits = AgentToolSearch.search("tool", candidates, maxResults = 3)
        assertEquals(3, hits.size)
    }

    /** tools_search 与 tools_use_group 同一门面：有可打开组才下发，全部打开后消失。 */
    @Test fun searchToolOnlyEmittedWhenGroupsOpenable() {
        fun emittedTools(opened: Set<String>): Set<String> =
            AgentToolCatalog.build(
                terminalTools = true,
                browserTools = true,
                deviceTools = true,
                personalTools = true,
                extensionsTools = true,
                openedToolGroups = opened,
            ).let { tools ->
                (0 until tools.length()).mapTo(mutableSetOf()) {
                    tools.getJSONObject(it).getJSONObject("function").getString("name")
                }
            }
        assertTrue(AgentToolSearchCatalog.SEARCH in emittedTools(emptySet()))
        val allOpened = AgentToolGroups.deferredGroups.mapTo(mutableSetOf()) { it.id }
        assertFalse(AgentToolSearchCatalog.SEARCH in emittedTools(allOpened))
        assertFalse(AgentToolGroupCatalog.USE_GROUP in emittedTools(allOpened))
    }

    @Test fun searchToolSurvivesPerToolDisables() {
        // 单工具禁用不影响 tools_search 下发：它没有枚举参数，且组仍可打开（可搜索）。
        val tools = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceTools = true,
            personalTools = true,
            extensionsTools = true,
            disabledTools = setOf("run_command"),
        ).let { tools ->
            (0 until tools.length()).mapTo(mutableSetOf()) {
                tools.getJSONObject(it).getJSONObject("function").getString("name")
            }
        }
        assertTrue(AgentToolSearchCatalog.SEARCH in tools)
        assertFalse("run_command" in tools)
    }

    /** 搜索索引在 withheld 过滤前填：未打开延迟组的名字与描述必须可搜。 */
    @Test fun searchIndexCoversWithheldDeferredTools() {
        val index = mutableMapOf<String, String>()
        AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceTools = true,
            personalTools = true,
            extensionsTools = true,
            openedToolGroups = emptySet(),
            searchIndex = index,
        )
        assertTrue("run_command" in index)
        assertTrue("observe_screen" in index)
        assertTrue(index["run_command"]?.contains("shell") == true)
    }

    @Test fun searchIndexRespectsGroupSwitches() {
        val index = mutableMapOf<String, String>()
        AgentToolCatalog.build(
            terminalTools = true,
            browserTools = false,
            deviceTools = true,
            personalTools = true,
            extensionsTools = true,
            openedToolGroups = emptySet(),
            searchIndex = index,
        )
        assertFalse("browser_use" in index)
        assertTrue("run_command" in index)
    }

    /** 动态组（MCP server）参与可用性与枚举：未打开时进索引，打开后消失。 */
    @Test fun dynamicGroupsJoinAvailabilityAndIndex() {
        val mcpGroup = AgentToolGroup(
            id = AgentToolGroups.mcpGroupId("srv1"),
            summary = "MCP 服务器「srv1」的 2 个工具",
            toolNames = setOf("mcp_srv1_tool_a_aa11", "mcp_srv1_tool_b_bb22"),
            label = "MCP 服务器「srv1」",
        )
        val availability = AgentToolGroups.availability(
            emptySet(),
            gate = { AgentToolGroups.isMcpGroupId(it.id) },
            extraGroups = listOf(mcpGroup),
        )
        assertTrue(mcpGroup.id in availability.openable)
        assertEquals(mcpGroup.id, AgentToolGroups.groupOfTool("mcp_srv1_tool_a_aa11", listOf(mcpGroup)))
        assertTrue(AgentToolGroups.isDeferredTool("mcp_srv1_tool_a_aa11", listOf(mcpGroup)))
        // withheld：未打开的动态组整组剔除（静态延迟组同样被剔除，这里是超集断言）。
        val withheld = AgentToolGroups.withheldTools(emptySet(), emptySet(), listOf(mcpGroup))
        assertTrue(mcpGroup.toolNames.all { it in withheld })
        val withheldOpened = AgentToolGroups.withheldTools(setOf(mcpGroup.id), emptySet(), listOf(mcpGroup))
        assertTrue(mcpGroup.toolNames.none { it in withheldOpened })
        // 标签走组自带 label，不回退到 when 表。
        assertEquals("MCP 服务器「srv1」", AgentToolGroups.label(mcpGroup.id, listOf(mcpGroup)))
    }

    @Test fun deferredGroupsOfRecoversDynamicGroupsFromNames() {
        val mcpGroup = AgentToolGroup(
            id = AgentToolGroups.mcpGroupId("srv1"),
            summary = "MCP",
            toolNames = setOf("mcp_srv1_tool_a_aa11"),
        )
        val recovered = AgentToolGroups.deferredGroupsOf(
            listOf("mcp_srv1_tool_a_aa11", "run_command"),
            listOf(mcpGroup),
        )
        assertEquals(setOf(AgentToolGroups.mcpGroupId("srv1"), "terminal"), recovered)
    }

    /** 压缩边界标记：写入→解析往返；非标记内容不误读。 */
    @Test fun markerRoundTrip() {
        val marker = AgentToolGroups.openedGroupsMarker(setOf("web", AgentToolGroups.mcpGroupId("srv1")))
        assertTrue(marker!!.startsWith(AgentToolGroups.OPENED_GROUPS_MARKER_PREFIX))
        assertEquals(
            setOf("web", AgentToolGroups.mcpGroupId("srv1")),
            AgentToolGroups.openedGroupsFromMarkers(listOf(marker)),
        )
        assertNull(AgentToolGroups.openedGroupsMarker(emptySet()))
        // 无关消息与坏 JSON 不抛错、不误读。
        assertTrue(AgentToolGroups.openedGroupsFromMarkers(listOf("[Eta opened tool groups v1] not json")).isEmpty())
        assertTrue(AgentToolGroups.openedGroupsFromMarkers(listOf("普通消息")).isEmpty())
    }

    @Test fun toolNamesFromToolCallsJson() {
        val calls = """[{"id":"1","function":{"name":"read_file","arguments":"{}"}},
            {"id":"2","function":{"name":"run_command","arguments":"{}"}}]"""
        assertEquals(
            setOf("read_file", "run_command"),
            AgentToolGroups.toolNamesFromToolCallsJson(listOf(calls, "", "bad json")),
        )
    }

    /** 中文关键词靠内置别名表命中：工具名与描述都是英文，不补这层就永远搜不到。 */
    @Test fun chineseKeywordMatchesThroughStaticHint() {
        val hits = AgentToolSearch.search(
            "短信",
            listOf(
                candidate(
                    "search_messages",
                    "Search SMS messages",
                    searchHint = AgentToolSearch.staticHint("search_messages"),
                ),
                candidate("read_file", "Read a file"),
            ),
        )
        assertEquals(listOf("search_messages"), hits.map { it.name })
    }

    /** `\b` 只认 ASCII 词：描述里的中文必须按子串匹配，否则一个都命中不了。 */
    @Test fun chineseTermsMatchInsideDescriptions() {
        val hits = AgentToolSearch.search(
            "取件码",
            listOf(
                candidate("pickup_code", "读取取件码并展示给用户"),
                candidate("read_file", "Read a file"),
            ),
        )
        assertEquals(listOf("pickup_code"), hits.map { it.name })
    }

    /** 全部词都命中才算命中（与写给模型的 schema 语义一致）。 */
    @Test fun allTermsMustMatchBeforeFallingBack() {
        val hits = AgentToolSearch.search(
            "calendar reminder",
            listOf(
                candidate("create_event", "Create a calendar event"),
                candidate("set_reminder", "Set a reminder"),
                candidate("create_reminder_event", "Create a calendar event with a reminder"),
            ),
        )
        assertEquals(listOf("create_reminder_event"), hits.map { it.name })
    }

    /** 一个词都收窄不出来时退回「任一命中」，避免模型多写一个词就彻底搜不到。 */
    @Test fun fallsBackToAnyTermWhenNothingMatchesAll() {
        val hits = AgentToolSearch.search(
            "calendar quantum",
            listOf(candidate("create_event", "Create a calendar event")),
        )
        assertEquals(listOf("create_event"), hits.map { it.name })
    }

    /** `+term` 是显式必含词：两趟里都必须命中，退回也不放宽。 */
    @Test fun requiredTermStillFiltersInTheFallbackPass() {
        val hits = AgentToolSearch.search(
            "+quantum calendar",
            listOf(candidate("create_event", "Create a calendar event")),
        )
        assertTrue(hits.isEmpty())
    }

    /** 文档预算：放得下的随回执下发，放不下的只留名字。 */
    @Test fun docsBudgetKeepsSmallDocsAndListsOmittedNames() {
        val small = JSONObject().put("name", "a").put("parameters", JSONObject())
        val big = JSONObject().put("name", "b").put("parameters", JSONObject().put("pad", "x".repeat(200)))
        val selection = AgentToolDocsBudget.select(listOf(small, big), budgetChars = 100)
        assertEquals(1, selection.docs.length())
        assertEquals("a", selection.docs.getJSONObject(0).getString("name"))
        assertEquals(listOf("b"), selection.omitted)
    }

    /**
     * 预算要按**整份回执**算：塞不下的名字仍要占 `docs_omitted` 的体积，
     * 只约束 tool_docs 会让回执整体超过工具结果入历史上限被拦腰截断。
     */
    @Test fun docsBudgetLeavesRoomForNamesThatDidNotFit() {
        val candidates = (1..60).map { index ->
            JSONObject()
                .put("name", "mcp_srv_tool_%04d".format(index))
                .put("description", "x".repeat(200))
        }
        val baseChars = 4_000
        val budget = AgentToolDocsBudget.roomFor(baseChars, candidates)
        val selection = AgentToolDocsBudget.select(candidates, budget)
        assertTrue("长名单必须把文档预算压到 MAX_CHARS 以下", budget < AgentToolDocsBudget.MAX_CHARS)
        assertTrue("本用例要真的挤掉一些工具，否则是空跑", selection.omitted.isNotEmpty())
        val docsChars = if (selection.docs.length() == 0) 0 else selection.docs.toString().length + 14
        val omittedChars = if (selection.omitted.isEmpty()) 0 else JSONArray(selection.omitted).toString().length + 16
        assertTrue(
            "整份回执 ${baseChars + docsChars + omittedChars} 不得超过历史上限",
            baseChars + docsChars + omittedChars <= AgentToolDocsBudget.HISTORY_CAP,
        )
    }

    /**
     * 组加载回执是**全有或全无**：整组装得下才随回执带文档，装不下就整段不附——
     * 只给目录序前几条等于赌命中率，命不中要白付几千字符还得再取一轮。
     */
    @Test fun groupLoadReceiptAttachesDocsOnlyWhenTheWholeGroupFits() {
        fun group(id: String, count: Int, pad: Int) = AgentToolGroup(
            id = id,
            summary = "probe",
            toolNames = (1..count).map { "%s_tool_%04d".format(id, it) }.toSet(),
        ).let { g ->
            g to g.toolNames.toList().map { name ->
                JSONObject().put("name", name).put("description", "x".repeat(pad))
            }
        }

        val small = group("small", 3, 300)
        val smallNames = small.second.map { it.getString("name") }
        val smallBase = AgentToolGroupCatalog.receiptCharsWithoutDocs(
            small.first, smallNames, requiresToolCall = true,
        )
        val fitted = checkNotNull(AgentToolDocsBudget.groupSelection(smallBase, small.second)) {
            "小组应整组附上文档（base=$smallBase）"
        }
        assertEquals(small.second.size, fitted.docs.length())
        assertTrue(fitted.omitted.isEmpty())
        val fittedReceipt = AgentToolGroupCatalog.result(
            group = small.first,
            availableTools = smallNames,
            requiresToolCall = true,
            docs = fitted,
        )
        assertTrue(
            "整份组回执 ${fittedReceipt.length} 超过历史上限",
            fittedReceipt.length <= AgentToolDocsBudget.HISTORY_CAP,
        )

        val big = group("mcp_probe_server", 60, 300)
        val bigNames = big.second.map { it.getString("name") }
        val bigBase = AgentToolGroupCatalog.receiptCharsWithoutDocs(
            big.first, bigNames, requiresToolCall = true,
        )
        assertNull(
            "大组必须整段不附，而不是给目录序前几条",
            AgentToolDocsBudget.groupSelection(bigBase, big.second),
        )

        // 中等规模组即使字符预算放得下，工具数超过上限也不整组内联：
        // 14 个工具的试探性打开会把整份文档钉进历史，按名取文档更省。
        val many = group("device_state_probe", AgentToolDocsBudget.WHOLE_GROUP_MAX_TOOLS + 1, 80)
        val manyNames = many.second.map { it.getString("name") }
        val manyBase = AgentToolGroupCatalog.receiptCharsWithoutDocs(
            many.first, manyNames, requiresToolCall = true,
        )
        assertNull(
            "工具数超过 WHOLE_GROUP_MAX_TOOLS 时只列名字",
            AgentToolDocsBudget.groupSelection(manyBase, many.second),
        )
        val declined = JSONObject(
            AgentToolGroupCatalog.result(
                group = big.first,
                availableTools = bigNames,
                requiresToolCall = true,
                docs = AgentToolDocsBudget.groupSelection(bigBase, big.second),
            ),
        )
        assertFalse("不附文档的回执不能出现 tool_docs", declined.has("tool_docs"))
        assertFalse("不附文档就不该有 docs_omitted", declined.has("docs_omitted"))
        assertTrue(
            "文案要告诉模型可以一次批量取多个名字",
            declined.getString("message").contains("tool=name1,name2"),
        )
    }

    /** 命中回执（max_results 可到 20）按同一条预算装配，整体也要留在历史上限之内。 */
    @Test fun searchReceiptStaysWithinHistoryCap() {
        val hits = (1..20).map { index ->
            AgentToolSearch.Hit("mcp_srv_probe_tool_%04d".format(index), "g", 10)
        }
        val labels = mapOf("g" to "探针组")
        val docs = hits.map { JSONObject().put("name", it.name).put("description", "x".repeat(400)) }
        val baseChars = AgentToolSearchCatalog.receiptCharsWithoutDocs(
            hits, labels, setOf("g"), emptyMap(), requiresToolCall = true,
        )
        val receipt = AgentToolSearchCatalog.result(
            hits = hits,
            labels = labels,
            unlockedGroups = setOf("g"),
            unavailableGroups = emptyMap(),
            requiresToolCall = true,
            docs = AgentToolDocsBudget.select(docs, AgentToolDocsBudget.roomFor(baseChars, docs)),
        )
        assertTrue("整份命中回执 ${receipt.length} 超过历史上限", receipt.length <= AgentToolDocsBudget.HISTORY_CAP)
    }

    /** 一条文档都没装上时，回执不能谎称「Parameters for X」——模型会凭猜测直接调用。 */
    @Test fun emptyDocSelectionSaysNoParametersWereReturned() {
        val group = AgentToolGroup(id = "probe", summary = "probe", toolNames = setOf("fat_a", "fat_b"))
        val docs = listOf(
            JSONObject().put("name", "fat_a").put("description", "x".repeat(9_000)),
            JSONObject().put("name", "fat_b").put("description", "y".repeat(9_000)),
        )
        val receipt = JSONObject(
            AgentToolGroupCatalog.toolDocResult(
                group = group,
                docs = AgentToolDocsBudget.select(docs, budgetChars = 100),
                requiresToolCall = true,
            ),
        )
        assertEquals(0, receipt.getJSONArray("tool_docs").length())
        assertTrue(receipt.getString("message").startsWith("No parameters fit in this receipt"))
    }
}
