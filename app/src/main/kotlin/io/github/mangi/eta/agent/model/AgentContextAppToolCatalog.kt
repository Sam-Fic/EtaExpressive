package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/** 上下文、应用入口与屏幕观察工具 schema。 */
internal object AgentContextAppToolCatalog {
    fun appendTo(
        tools: JSONArray,
        screenTools: Boolean = true,
        basicTools: Boolean = true,
        /**
         * 唤醒截图兜底：本次运行手里有一张「用户唤起助手时已采集、但未作为消息附件发送」
         * 的屏幕截图。只在弹窗链路且消息无附图时置 true；schema 一旦下发，模型可按需调用。
         */
        entryScreenFallback: Boolean = false,
    ) {
        if (screenTools && entryScreenFallback) tools.put(
            AgentToolSchema.function(
                name = "view_entry_screenshot",
                description = "Return the screenshot that was captured when the user woke this assistant, " +
                    "before the assistant UI was shown. Use it when the request depends on what the current " +
                    "screen shows but no screenshot was attached to the user message; it does not capture a " +
                    "new frame. Prefer it over observe_screen when the screen has not been changed by earlier " +
                    "tool actions in this run. If the result says the screenshot is unavailable, or you have " +
                    "already changed the screen, call observe_screen with include_screenshot=true instead.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()),
            )
        )
        if (screenTools) for ((name,description) in listOf(
            "start_virtual_session" to "Start the background virtual-display session for this run; repeated calls do not create another, and failure does not fall back to the main screen.",
            "finish_virtual_session" to "Hand the marked delivery tasks over to the main screen in the background. With no marked tasks it cleans up this run's intermediate tasks and closes the virtual display without delivering (handedOff=false, released=true). Always check handedOff and released; on failure do not kill processes and do not claim the delivery succeeded."
        )) tools.put(AgentToolSchema.function(name=name,description=description,parameters=JSONObject().put("type","object").put("properties",JSONObject())))
        if (basicTools) tools
            .put(
                AgentToolSchema.function(
                    name = "get_current_context",
                    description = "Return the phone's current time, timezone and last known location.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject())
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "search_apps",
                    description = "Search installed Android apps by name or package fragment; returns app names and " +
                        "package names. Use it before launch_app when the package name is unknown.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "query",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "App name or package name fragment, for example QQ, WeChat, com.tencent")
                                )
                                .put(
                                    "include_system",
                                    JSONObject()
                                        .put("type", "boolean")
                                        .put("description", "Whether system apps are included; default false")
                                )
                                .put(
                                    "limit",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Return between 1 and 20 results; default 10")
                                )
                        )
                        .put("required", JSONArray().put("query"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "launch_app",
                    // 分流语义（智能画布、Eta 自身固定主屏、不追问执行位置）已写在屏幕组的
                    // 常驻策略段，两处都写会重复付费并在改动时分叉；这里只留调用参数本身。
                    description = "Launch an installed Android app. Pass package_name (preferred) or app_name " +
                        "(fuzzy; several matches return candidates without launching). Re-launching an app " +
                        "already open in this run's virtual display reuses its task (reused=true). " +
                        "A target that is Eta itself opens in the main screen foreground without triggering ASK, " +
                        "and these self-foreground segments do not change the ASK/background preference of other apps.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "package_name",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Exact Android package name, for example com.tencent.mobileqq")
                                )
                                .put(
                                    "app_name",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "App display name, for example QQ")
                                )
                                .put(
                                    "display",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("auto").put("virtual").put("main"))
                                        .put("default", "auto")
                                        .put(
                                            "description",
                                            "auto（默认，跨应用任务优先后台虚拟屏，不打断主屏）/ virtual（显式虚拟屏）/ main（显式主屏前台）。"
                                        )
                                )
                        )
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "present_to_user",
                    description = "将后台虚拟屏中已经准备就绪的应用画面无缝放大并移交到物理主屏前台，供用户直接查看、完成验证或确认付款。当任务在虚拟屏内已完成前置操作、到达收银台/二维码/结果页，或遇到安全窗口需要用户本人操作时调用。",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "reason",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "可选，向用户呈现画面的简短原因，例如“已到达支付确认页”")
                                )
                        )
                        .put("additionalProperties", false),
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "keep_virtual_result",
                    description = "Mark the tasks this virtual-display session should deliver. Prefer task_ids; you may also select by packages launched in this run. This only marks them: you must then call finish_virtual_session to verify the migration and the close.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("task_ids", JSONObject().put("type","array").put("items",JSONObject().put("type","integer")).put("description","Exact task id returned by a launch tool in this run"))
                                .put(
                                    "package_name",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Exact package name of one final app")
                                )
                                .put(
                                    "packages",
                                    JSONObject()
                                        .put("type", "array")
                                        .put("items", JSONObject().put("type", "string"))
                                        .put("description", "Exact package names of several final apps")
                                )
                        )
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "open_uri",
                    description = "Hand a known-valid URI explicitly to an external Android app, such as https, tel, geo or an app deep link. It is not for reading or interacting with web pages. Never invent URIs.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "uri",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "A known-valid URI the system can handle")
                                )
                        )
                        .put("required", JSONArray().put("uri"))
                )
            )
        // 虚拟显示只有 GUI 工具会用到；关闭屏幕开关时一并隐藏，避免留下必然无用的入口。
        if (!screenTools) {
            val virtual = setOf("keep_virtual_result")
            for (index in tools.length() - 1 downTo 0) {
                val name = tools.getJSONObject(index).optJSONObject("function")?.optString("name")
                if (name in virtual) tools.remove(index)
            }
        }
        if (screenTools) tools.put(
                AgentToolSchema.function(
                    name = "observe_screen",
                    // 截图判据与 observation_id 纪律已完整写在屏幕组常驻策略段（screenActive 与
                    // observe_screen 在目录里同进同出），这里只留"调用时怎么填参数"。
                    description = "Observe the current phone screen: foreground app, screen size, observation_id " +
                        "and visible UI nodes, without a screenshot by default. Node actions must carry the " +
                        "observation_id of that same observation.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "include_screenshot",
                                    JSONObject()
                                        .put("type", "boolean")
                                        .put("default", AgentScreenObservationContract.DEFAULT_INCLUDE_SCREENSHOT)
                                        .put("description", "Attach the current screen image; default false. Enable it explicitly only when UI nodes are insufficient for the task.")
                                )
                                .put(
                                    "include_ui_tree",
                                    JSONObject()
                                        .put("type", "boolean")
                                        .put("default", AgentScreenObservationContract.DEFAULT_INCLUDE_UI_TREE)
                                        .put("description", "Whether to return the UI node list; default true")
                                )
                                .put(
                                    "max_nodes",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("minimum", AgentScreenObservationContract.MIN_MAX_NODES)
                                        .put("maximum", AgentScreenObservationContract.MAX_MAX_NODES)
                                        .put("default", AgentScreenObservationContract.DEFAULT_MAX_NODES)
                                        .put("description", "Return between 1 and 120 UI nodes; default 60")
                                )
                        )
                )
        )
    }
}
