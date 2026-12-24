package io.github.mangi.eta.agent.model

/**
 * 本轮「同类检索调用过多」的软护栏。
 *
 * 与 [AgentRepeatedToolFailureGuard] 分工：那边管「同样的参数反复失败」，这边管
 * 「参数每次都不同、但都是同一个工具在猜关键词」。真实会话里为了找一周短信，
 * `search_messages` 被调用 9 次（取件码/取餐码/快递/丰巢/菜鸟/驿站/外卖/美团/取件），
 * 其中多次零结果。
 *
 * 这里不阻断调用，只在超过阈值后给结果附一条 `loop_notice`。理由：检索次数多不一定是
 * 错（用户可能就是要全量列举），但模型需要知道「已经搜够多了，该换策略或收敛」。
 *
 * 计数只在单个 [AgentLoop] 实例内有效：一个实例对应一次用户回合，跨回合不会误触发。
 */
internal class AgentToolCallConvergence(
    private val perToolLimit: Int = DEFAULT_LIMIT,
) {
    private val counts = HashMap<String, Int>()

    /** 记录一次调用；超过阈值后返回给模型看的提示，否则返回 null。 */
    @Synchronized
    fun note(toolName: String): String? {
        if (!toolName.startsWith(SEARCH_PREFIX)) return null
        val next = (counts[toolName] ?: 0) + 1
        counts[toolName] = next
        if (next <= perToolLimit) return null
        return "search_budget: 本轮 $toolName 已调用 $next 次。不要继续逐个猜关键词：" +
            "优先用时间窗 + 无关键词列举，或读取上一次结果里的 recent_senders / 已命中条目，" +
            "基于已有证据收敛作答。"
    }

    companion object {
        /** 同一个检索工具在本轮超过这个次数后开始提示。 */
        const val DEFAULT_LIMIT = 4
        private const val SEARCH_PREFIX = "search_"
    }
}
