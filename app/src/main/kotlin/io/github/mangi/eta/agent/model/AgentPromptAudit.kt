package io.github.mangi.eta.agent.model

/**
 * 系统前缀的一个命名段。
 *
 * 段名是**计价与取证用的稳定标识**，不进请求体：同一段在不同轮次必须同名，否则
 * [AgentPromptAudit] 的分项无法横向对比。内容为空的段不会出现在消息列表里，也不会记账。
 *
 * 段名清单（新增段必须在此登记，测试 `test_prompt_section_audit_contract.py` 会核对）：
 * persona / calendar_fast / preset_time / entry_screen / screen_observation / delegation /
 * delegation_result / pure_chat / core_strategy / screen_strategy / device_strategy /
 * personal_strategy / root_strategy / compaction_strategy / terminal / device / hosted_web /
 * web / browser / memory / skills / group_index / disabled_capabilities
 */
internal data class PromptSection(val name: String, val content: String)

/**
 * 系统前缀的分段计价审计。
 *
 * 存在理由：一次「你好」的请求要付 9K 输入 token，而云端回执只给一个总数——不落到段，
 * 优化就只能靠猜。这里把 [PromptSection] 按 [AgentContextBudget] 折算成 token，
 * 与工具 JSON 的合计拼成一行，交给调用方写进诊断日志（仅文件日志开启时才写）。
 *
 * 纪律：
 * - 只计量，不改任何内容，不参与请求体构造；
 * - 关掉日志时零额外开销（不收集段，不折算）；
 * - 段名为空或内容为空不计入，避免"看起来有这一段"的假象。
 */
internal object AgentPromptAudit {
    /** 日志前缀；取值稳定，便于 adb / 文件日志里 grep。 */
    const val TAG = "[prompt-audit]"

    /**
     * 一行分项：`[prompt-audit] system=4210 tools=5310 total=9520 | persona=52 core_strategy=2135 …`
     *
     * 各段按传入顺序输出（等于消息顺序），便于和真实请求逐条对照。
     */
    fun line(sections: List<PromptSection>, toolsJson: String? = null): String {
        val priced = sections
            .filter { it.name.isNotBlank() && it.content.isNotBlank() }
            .map { it.name to AgentContextBudget.countTokens(it.content) }
        val tools = toolsJson?.takeIf { it.isNotBlank() }?.let { AgentContextBudget.countTokens(it) } ?: 0
        val systemTotal = priced.sumOf { it.second }
        return buildString {
            append(TAG)
            append(" system=").append(systemTotal)
            append(" tools=").append(tools)
            append(" total=").append(systemTotal + tools)
            append(" |")
            for ((name, tokens) in priced) append(' ').append(name).append('=').append(tokens)
        }
    }
}
