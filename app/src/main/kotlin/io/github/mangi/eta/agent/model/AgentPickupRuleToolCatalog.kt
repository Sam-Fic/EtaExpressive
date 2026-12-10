// `pickup_rule` schema：让模型读取、试跑并直接修正取码识别规则。
// 与 `pickup_code`（取码记录 CRUD）分开：这里改的是识别规则，不是用户记录。
// 规则保存后立即生效（SimpleRuleRepository / PickupWordRuleRepository 落盘即替换运行时）。

package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 声明取码识别规则工具。
 *
 * 两类规则：
 * - 文本模板（SimpleRulePack）：品牌 + 关键词 + 模板，决定短信/通知/文本里哪些片段
 *   被当成取码。模板必须且只能含一个 `{{code}}`，可选 `{{code:alnum:4-40}}` /
 *   `{{code:digits:4-8}}` / `{{location}}` / `{{any}}`。
 * - 截图定位词（PickupWordRulePack）：餐食/快递/辅助锚点三组词，决定两步 OCR
 *   引擎判页面类型与裁剪区域；不影响文本模板。
 *
 * 推荐调用顺序：`list` → `preview` → `*_upsert` → 再 `preview` 复核。
 * 所有删改必须带 id；新增品牌使用 `agent-` 前缀，工具只允许删除该前缀的品牌。
 */
internal object AgentPickupRuleToolCatalog {
    const val PICKUP_RULE = "pickup_rule"

    private fun stringArrayProperty(description: String): JSONObject = JSONObject()
        .put("type", "array")
        .put("items", JSONObject().put("type", "string"))
        .put("description", description)

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = PICKUP_RULE,
                description = "Read, test and modify the pickup-code recognition rules that decide which " +
                    "text becomes a pickup code. Two rule sets: text templates (brand keyword + template, " +
                    "used by SMS/notification/text and as the screenshot fallback) and screenshot anchor words " +
                    "(food/express/auxiliary words used by the two-pass OCR engine). " +
                    "Template syntax: exactly one {{code}} placeholder is required; optional forms are " +
                    "{{code:alnum:4-40}} or {{code:digits:4-8}}, plus optional {{location}} and {{any}}. " +
                    "Recommended workflow: action=list -> action=preview on the real text -> " +
                    "brand_upsert/template_upsert (or words_upsert) -> action=preview again to verify. " +
                    "Rules take effect immediately. Always use ids for update/delete; never rewrite the whole pack. " +
                    "New brands must use ids starting with 'agent-'; only such brands can be deleted by this tool. " +
                    "sources=[] means all sources. If the user reports a missed or wrong pickup code, inspect the " +
                    "original text first and keep other rules untouched.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "action",
                                JSONObject()
                                    .put("type", "string")
                                    .put(
                                        "enum",
                                        JSONArray()
                                            .put("list")
                                            .put("get")
                                            .put("preview")
                                            .put("brand_upsert")
                                            .put("brand_delete")
                                            .put("template_upsert")
                                            .put("template_delete")
                                            .put("set_enabled")
                                            .put("words_list")
                                            .put("words_upsert")
                                            .put("words_delete")
                                            .put("words_set_enabled"),
                                    )
                                    .put("description", "Required. What to do."),
                            )
                            .put(
                                "brand_id",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 128)
                                    .put("description", "Brand id from action=list/get. Required for template " +
                                        "actions and set_enabled(kind=brand only uses this)."),
                            )
                            .put(
                                "template_id",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 128)
                                    .put("description", "Template id from action=get. Required for " +
                                        "template_delete/set_enabled(kind=template); optional for template_upsert " +
                                        "(omit to create)."),
                            )
                            .put(
                                "category",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("FOOD").put("DRINK").put("EXPRESS"))
                                    .put("description", "brand_upsert only. FOOD=餐食, DRINK=饮品, EXPRESS=快递."),
                            )
                            .put(
                                "name",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 64)
                                    .put("description", "Brand or template display name."),
                            )
                            .put("keywords", stringArrayProperty("brand_upsert only: words that identify the brand in the text."))
                            .put("package_names", stringArrayProperty("brand_upsert only: exact app package names."))
                            .put("qr_patterns", stringArrayProperty("brand_upsert only: regexes matched against QR payloads."))
                            .put(
                                "template",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 300)
                                    .put("description", "template_upsert only. Text pattern with exactly one " +
                                        "{{code}} placeholder, e.g. 取件码{{code:alnum:1-40}}."),
                            )
                            .put(
                                "code_digits_only",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "template_upsert only: restrict {{code}} to digits."),
                            )
                            .put("excluded_words", stringArrayProperty("template_upsert only: if any appears in the text, skip this template."))
                            .put(
                                "sources",
                                JSONObject()
                                    .put("type", "array")
                                    .put("items", JSONObject().put("type", "string").put("enum", JSONArray()
                                        .put("IMAGE").put("TEXT").put("SMS").put("NOTIFICATION")))
                                    .put("description", "template_upsert only. Empty/omitted = all sources. " +
                                        "Default for new templates: TEXT/SMS/NOTIFICATION."),
                            )
                            .put(
                                "enabled",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "brand_upsert/template_upsert/set_enabled/words_upsert/" +
                                        "words_set_enabled: enable or disable the rule."),
                            )
                            .put(
                                "kind",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("brand").put("template"))
                                    .put("description", "set_enabled only: which entity to toggle."),
                            )
                            .put(
                                "raw_text",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 4000)
                                    .put("description", "preview only: the original notification/screenshot text " +
                                        "to test against. Never saved."),
                            )
                            .put(
                                "source",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("TEXT").put("SMS").put("NOTIFICATION").put("IMAGE"))
                                    .put("description", "preview only: source channel, default TEXT."),
                            )
                            .put(
                                "source_package",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 255)
                                    .put("description", "preview only: optional app package name."),
                            )
                            .put(
                                "qr_data",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 512)
                                    .put("description", "preview only: optional QR payload."),
                            )
                            .put(
                                "word_type",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("FOOD").put("EXPRESS").put("AUXILIARY"))
                                    .put("description", "words_* only: FOOD=餐食定位词, EXPRESS=快递定位词, " +
                                        "AUXILIARY=辅助锚点词."),
                            )
                            .put(
                                "word_id",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 128)
                                    .put("description", "words_upsert/words_delete/words_set_enabled: id from " +
                                        "words_list; omit to create."),
                            )
                            .put(
                                "word",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 32)
                                    .put("description", "words_upsert only: the anchor word."),
                            ),
                    )
                    .put("required", JSONArray().put("action")),
            ),
        )
    }
}