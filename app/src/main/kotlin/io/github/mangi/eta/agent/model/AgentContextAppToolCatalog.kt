package io.github.mangi.eta.agent.model

import io.github.mangi.eta.BuildConfig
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
                    description = "Get the phone's current time, timezone and last known location; call it whenever now, today, tomorrow or the current location matters.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject())
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "search_apps",
                    description = "Search installed Android apps on the phone; returns app names and package names. Call this first when you are unsure of a package name before opening an app.",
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
                    description = "Launch an installed Android app. Prefer package_name; a bare app name allows fuzzy matching, and multiple matches return candidates without launching. An app already open in this run's virtual display switches back to its original task (reused=true). When the resolved target is Eta itself (${BuildConfig.APPLICATION_ID}) it opens in the main screen foreground without triggering ASK; later Eta GUI segments are also self-foreground and do not change the ASK/background preference of other apps. Never start a virtual display for Eta itself or ask where to execute. By default (display=auto) cross-app tasks are silently executed on the background virtual display when available; the app is opened on the main screen when it is already in the main-display foreground.",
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
                                            "启动目标画布：auto（默认，跨应用任务优先在后台虚拟屏执行，不打断用户当前主屏）、virtual（显式在后台虚拟屏启动）、main（显式在物理主屏前台打开）。"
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
                    description = "Observe the current phone screen. By default it returns only the foreground app, screen size, observation_id and visible UI nodes, without a screenshot. Set include_screenshot=true explicitly when nodes are empty, when the target cannot be uniquely identified, when the UI is mostly visual content such as Canvas/maps/images/QR codes, or when the task depends on colour, imagery or spatial layout; when adding a screenshot keep include_ui_tree=true so the same new observation refreshes both nodes and observation_id, and never mix a new screenshot with old nodes. Node actions must carry the observation_id of that same observation. When the tree is truncated but node semantics are still usable, raise max_nodes to 120 and retry instead of requesting a screenshot just because of truncation.",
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
                                        .put("description", "Whether to attach the current screen image for the model; default false. Enable it explicitly only when UI nodes are insufficient for the task.")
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
