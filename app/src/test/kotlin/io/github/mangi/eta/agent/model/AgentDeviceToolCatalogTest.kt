package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备侧工具的组归属：直达 + 敏感写 = 设备控制组；个人内容读 + 设备状态读 + 日程 = 个人数据组。
 *
 * 断言的是**集合级**归属而不是逐个工具名：组成员由 [AgentToolGroups] 单点定义，目录必须与
 * 它完全一致，否则工具能力页会宣传一个目录里根本不存在的工具（或者反过来漏掉一个）。
 */
class AgentDeviceToolCatalogTest {
    @Test fun deviceGroupIsExactlyDirectToolsPlusSensitiveActions() {
        // 日程写工具虽然声明在 ACTION_NAMES 里，但归属日历组、跟随个人数据开关，
        // 因此设备开关独自打开时不该出现在目录里。
        assertEquals(
            AgentToolGroups.DEVICE_GROUP.toolNames,
            names(deviceTools = true, personalTools = false),
        )
    }

    /**
     * 日程组跟随「个人数据」开关：设备开关对它无效，个人数据开关才是它的闸门，
     * 打开与否仍由 tools_use_group 决定（延迟组语义不变）。
     */
    @Test fun calendarToolsFollowThePersonalSwitchAndTheirOwnGroup() {
        val personalOnly = AgentToolCatalog.build(
            basicTools = false, terminalTools = false, browserTools = false, screenTools = false,
            deviceTools = false, personalTools = true, extensionsTools = false,
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true),
            openedToolGroups = setOf(
                AgentToolGroups.PERSONAL_GROUP.id,
                AgentToolGroups.DEVICE_STATE_GROUP.id,
            ),
        ).toolNames()
        // 日程组的工具本体被延迟，但个人数据开关开着，所以目录里留一个 tools_use_group
        // 供模型打开它。少了这个入口，日程能力就永远开不出来。
        // tools_search（按工具渐进加载档）与 tools_use_group 同一门面：有可打开组即常驻下发。
        // pickup_code / pickup_rule 走自己的门禁，不随延迟组收起：个人数据开关放行即常驻。
        assertEquals(
            AgentDeviceToolCatalog.personalReadToolNames() +
                AgentDeviceToolCatalog.deviceStateReadToolNames() +
                setOf(AgentMediaSearchToolCatalog.SEARCH_MEDIA) +
                AgentToolGroupCatalog.USE_GROUP +
                AgentToolSearchCatalog.SEARCH +
                setOf(AgentPickupCodeToolCatalog.PICKUP_CODE) +
                setOf(AgentPickupRuleToolCatalog.PICKUP_RULE),
            personalOnly,
        )

        val everythingOpen = AgentToolCatalog.build(
            basicTools = false, terminalTools = false, browserTools = false, screenTools = false,
            deviceTools = false, personalTools = true, extensionsTools = false,
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true),
            openedToolGroups = AgentToolGroups.allIds,
        ).toolNames()
        assertEquals(
            AgentToolGroups.CALENDAR_GROUP.toolNames,
            everythingOpen - personalOnly,
        )
    }

    @Test fun calendarDisappearsWithThePersonalSwitch() {
        val deviceOnly = names(deviceTools = true, personalTools = false)
        assertTrue(
            "设备开关不该放出任何日程工具",
            deviceOnly.none { it in AgentToolGroups.CALENDAR_GROUP.toolNames },
        )
    }

    @Test fun personalGroupIsExactlyThePersonalContentTier() {
        // 个人数据开关同时门禁「个人内容」「设备状态」「日程」三个延迟组；目录用 allIds
        // （视为全部打开），因此这里断言的是三者并集——设备状态与日程都不混进设备控制组。
        assertEquals(
            AgentDeviceToolCatalog.personalReadToolNames() +
                AgentDeviceToolCatalog.deviceStateReadToolNames() +
                setOf(AgentMediaSearchToolCatalog.SEARCH_MEDIA) +
                AgentToolGroups.CALENDAR_GROUP.toolNames +
                setOf(AgentPickupCodeToolCatalog.PICKUP_CODE) +
                setOf(AgentPickupRuleToolCatalog.PICKUP_RULE),
            names(deviceTools = false, personalTools = true),
        )
    }

    /** 设备状态读取独立成组：旧版与个人内容合并成 33 个工具，一次查联系人要多背 18 个 schema。 */
    @Test fun deviceStateReadsAreWithheldUntilTheirOwnGroupOpens() {
        val withheld = AgentToolCatalog.build(
            basicTools = false, terminalTools = false, browserTools = false, screenTools = false,
            deviceTools = false, personalTools = true, extensionsTools = false,
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true),
            openedToolGroups = setOf(AgentToolGroups.PERSONAL_GROUP.id),
        ).toolNames()
        // 设备状态组的工具本体被延迟，但个人数据开关开着，所以目录里留一个 tools_use_group
        // 供模型打开它（枚举此时应只剩 device_state）；tools_search 随按工具档常驻下发。
        assertEquals(
            AgentDeviceToolCatalog.personalReadToolNames() +
                setOf(AgentMediaSearchToolCatalog.SEARCH_MEDIA) +
                AgentToolGroupCatalog.USE_GROUP +
                AgentToolSearchCatalog.SEARCH +
                setOf(AgentPickupCodeToolCatalog.PICKUP_CODE) +
                setOf(AgentPickupRuleToolCatalog.PICKUP_RULE),
            withheld,
        )

        val both = AgentToolCatalog.build(
            basicTools = false, terminalTools = false, browserTools = false, screenTools = false,
            deviceTools = false, personalTools = true, extensionsTools = false,
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true),
            openedToolGroups = setOf(AgentToolGroups.PERSONAL_GROUP.id, AgentToolGroups.DEVICE_STATE_GROUP.id),
        ).toolNames()
        assertEquals(AgentDeviceToolCatalog.deviceStateReadToolNames(), both - withheld)
    }

    @Test fun bothGroupsOffPublishesNothingOnTheDeviceSide() {
        assertEquals(emptySet<String>(), names(deviceTools = false, personalTools = false))
    }

    @Test fun mediaSearchFollowsThePersonalSwitchInsideThePersonalGroup() {
        // 媒体语义搜索没有组级开关：个人数据开关放行即下发（细粒度交给单工具禁用）。
        assertTrue(AgentMediaSearchToolCatalog.SEARCH_MEDIA in names(deviceTools = false, personalTools = true))
        val withMedia = AgentToolCatalog.build(
            basicTools = false,
            terminalTools = false,
            browserTools = false,
            screenTools = false,
            personalTools = true,
            extensionsTools = false,
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true),
            openedToolGroups = AgentToolGroups.allIds,
        ).toolNames()
        assertEquals(
            AgentToolGroups.PERSONAL_GROUP.toolNames +
                AgentToolGroups.DEVICE_STATE_GROUP.toolNames +
                AgentToolGroups.CALENDAR_GROUP.toolNames,
            withMedia,
        )
    }

    @Test fun representativeToolsLandInTheGroupUsersWouldExpect() {
        val device = names(deviceTools = true, personalTools = false)
        val personal = names(deviceTools = false, personalTools = true)

        // 免 Root 直达与改设备的写操作同属一组；细粒度取舍交给单工具开关。
        listOf(
            "set_alarm", "set_ringer_mode", "set_volume", "media_control", "inspect_app",
            "set_do_not_disturb", "set_brightness", "screen_action", "manage_app", "package_control",
            "power_control", "system_property", "manage_file", "display_control", "deep_launch",
            "user_control", "appops_control", "connect_wifi", "set_timezone", "ime_control",
            "update_alarm", "delete_alarm",
        ).forEach { assertTrue("$it 应属设备控制组", it in device) }

        // 个人内容读与设备状态读分别成组，但同受个人数据开关门禁。此处两组都已打开。
        listOf(
            "read_sms_code", "search_messages", "search_contacts", "get_health_summary",
            "search_coloros_notes", "search_coloros_recordings", "search_recording_summaries",
            "search_coloros_memories", "search_notification_history", "search_saved_places",
            "search_personal_orders", "search_qq_chat_images", "search_wechat_chat_images",
            "search_clipboard_history",
            "get_setting", "search_settings", "list_alarms", "list_active_timers",
            "get_current_location", "get_device_environment", "recent_app_activity",
            "app_usage_summary", "list_installed_apps", "dumpsys_diag",
        ).forEach { assertTrue("$it 应属个人数据组", it in personal) }

        assertEquals("两组不得互相渗透", emptySet<String>(), device.intersect(personal))
        assertFalse("send_message" in device + personal)
        assertFalse("read_image" in device + personal)
    }

    @Test fun selfAuthoringToolsArePublishedWithTheExtensionsGroup() {
        val deferred = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            extensionsTools = true,
        ).toolNames()
        assertFalse("扩展组默认折叠，省固定 token", "eta_author_tool" in deferred)

        val tools = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            extensionsTools = true,
            openedToolGroups = setOf(AgentToolGroups.EXTENSIONS_GROUP.id),
        ).toolNames()

        // 自进化：模型写工具与列出工具的接口。
        assertTrue("eta_author_tool" in tools)
        assertTrue("eta_list_recipes" in tools)
    }

    @Test fun selfAuthoringToolsDisappearWithTheExtensionsSwitch() {
        val tools = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            extensionsTools = false,
            openedToolGroups = AgentToolGroups.allIds,
        ).toolNames()

        assertFalse("eta_author_tool" in tools)
        assertFalse("eta_list_recipes" in tools)
    }

    @Test fun locatorToolsRequireAtLeastOneLocatorField() {
        // 「按 id 或标题/时间定位」的工具如果所有参数都可选，空参数与历史脱敏占位都能
        // 通过 schema 进入执行器；anyOf 把约束前移到本地校验。
        val catalog = AgentToolCatalog.build(
            basicTools = false,
            terminalTools = false,
            browserTools = false,
            screenTools = false,
            deviceTools = true,
            personalTools = true,
            extensionsTools = false,
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true),
            openedToolGroups = AgentToolGroups.allIds,
        )
        val byName = (0 until catalog.length()).associate { index ->
            catalog.getJSONObject(index).getJSONObject("function").getString("name") to
                catalog.getJSONObject(index).getJSONObject("function").getJSONObject("parameters")
        }
        mapOf(
            "delete_calendar_event" to listOf(listOf("event_id"), listOf("match_title")),
            "update_calendar_event" to listOf(listOf("event_id"), listOf("match_title")),
            "delete_alarm" to listOf(listOf("alarm_id"), listOf("match_time"), listOf("match_label")),
            "update_alarm" to listOf(listOf("alarm_id"), listOf("match_time"), listOf("match_label")),
            "set_alarm_enabled" to listOf(listOf("alarm_id"), listOf("match_time"), listOf("match_label")),
            "update_alarm_time" to listOf(listOf("alarm_id"), listOf("match_time"), listOf("match_label")),
        ).forEach { (name, expectedBranches) ->
            val anyOf = requireNotNull(byName.getValue(name).optJSONArray("anyOf")) {
                "$name 必须声明 anyOf 定位字段"
            }
            val branches = (0 until anyOf.length()).map { index ->
                val required = anyOf.getJSONObject(index).getJSONArray("required")
                (0 until required.length()).map(required::getString)
            }
            assertEquals(expectedBranches, branches)
        }
        val emptyDelete = AgentToolCallValidator(
            JSONArray().put(
                JSONObject()
                    .put("type", "function")
                    .put("function", JSONObject()
                        .put("name", "delete_calendar_event")
                        .put("parameters", byName.getValue("delete_calendar_event"))),
            ),
        ).validate(AgentModelClient.ToolCall("", "delete_calendar_event", "{}"))
        assertTrue(requireNotNull(emptyDelete).contains("anyOf"))
    }

    @Test fun onDeviceActionModelIsNotPartOfAnyConversationModelCatalog() {
        val payload = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceTools = true,
            personalTools = true,
            openedToolGroups = AgentToolGroups.allIds,
        ).toString()

        assertFalse(payload.contains("device_actions"))
        assertFalse(payload.contains("FunctionGemma"))
        assertFalse(payload.contains("端侧"))
    }

    /** 只留设备侧两组：其余组关掉，断言才是「这个组下发了什么」而不是「目录里还有什么」。 */
    private fun names(deviceTools: Boolean, personalTools: Boolean): Set<String> =
        AgentToolCatalog.build(
            basicTools = false,
            terminalTools = false,
            browserTools = false,
            screenTools = false,
            deviceTools = deviceTools,
            personalTools = personalTools,
            extensionsTools = false,
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true),
            // 全部组默认延迟；这里断言完整目录，因此视为都已打开。
            openedToolGroups = AgentToolGroups.allIds,
        ).toolNames()

    private fun JSONArray.toolNames(): Set<String> =
        (0 until length()).mapTo(mutableSetOf()) { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }
}
