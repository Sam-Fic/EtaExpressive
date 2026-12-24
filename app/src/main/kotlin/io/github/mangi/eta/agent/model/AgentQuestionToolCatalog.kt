package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * ask_user 的无设置工具合同：主代理在「关键参数确实缺失且无法从上下文推断」时，单独成批向用户提一个问题。
 *
 * 这里只声明模型可见的 Schema；解析与受理边界在 [io.github.mangi.eta.agent.question.AgentQuestionCodec]。
 * 该工具不依赖任何用户开关，默认随主目录发布；子代理白名单会把它排除，子代理只能把缺信息报告给主代理。
 */
internal object AgentQuestionToolCatalog {
    const val NAME = "ask_user"

    fun appendTo(tools: JSONArray) {
        val option = JSONObject()
            .put("type", "object")
            .put("additionalProperties", false)
            .put(
                "properties",
                JSONObject()
                    .put("id", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 64)
                        .put("description", "Stable option id that the answer is matched against; never substitute display text for it."))
                    .put("label", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200)
                        .put("description", "Short label shown to the user."))
                    .put("description", JSONObject().put("type", "string").put("maxLength", 1000)
                        .put("description", "Optional additional note explaining what the option means or implies.")),
            )
            .put("required", JSONArray().put("id").put("label"))

        tools.put(
            AgentToolSchema.function(
                name = NAME,
                // 只写"这个工具是什么、参数怎么填"。调用纪律（单独成批、推荐项不当选择、
                // 只问无法推断的关键参数）已经在常驻策略段里，一份就够——两处重复既费 token
                // 又会在改动时分叉。
                description =
                    "Ask the user one question and wait for the answer. Provide 2-8 mutually " +
                        "exclusive, actionable options. The answer may be an option, a custom answer, " +
                        "or a deferral back to you; the result carries guidance for the deferral case.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("additionalProperties", false)
                    .put(
                        "properties",
                        JSONObject()
                            .put("title", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200)
                                .put("description", "Question title stating what must be decided."))
                            .put("question", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 4000)
                                .put("description", "Full question with the background and constraints needed to choose."))
                            .put(
                                "options",
                                JSONObject()
                                    .put("type", "array")
                                    .put("minItems", 2)
                                    .put("maxItems", 8)
                                    .put("items", option)
                                    .put("description", "2-8 candidate options; ids must be unique and stable."),
                            )
                            .put("recommended_option_id", JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "Optional hint; must match an option id."))
                            .put("allow_other", JSONObject().put("type", "boolean")
                                .put("description", "Whether the user may write a custom answer; default true."))
                            .put("allow_delegation", JSONObject().put("type", "boolean")
                                .put("description", "Whether the user may defer; default true."))
                            .put("allow_note", JSONObject().put("type", "boolean")
                                .put("description", "Whether the user may add a note; default true.")),
                    )
                    .put("required", JSONArray().put("title").put("question").put("options")),
            ),
        )
    }
}
