package io.github.mangi.eta.agent.model

/**
 * 请求前缀的「追加 / 改写」判定。
 *
 * provider 的前缀缓存只认「同一段前缀」。一次多轮任务里，历史每轮都会在尾部追加
 * 工具结果——这是缓存友好的，前缀本身没变；真正让缓存整段失效的是**中段改写**：
 * 上下文压缩、工具结果占位替换、删除消息、system 段插入。
 *
 * 所以判断「上一轮请求是否是当前请求的前缀」不能比较历史总长度或尾部摘要
 * （那样每轮都会被判成 changed），必须逐条比较消息序列。
 */
internal object AgentRequestPrefixRelation {

    /**
     * [previous] 是否逐条等于 [current] 的开头。
     *
     * 空的上轮序列视为前缀（首次请求后的第一轮），由调用方决定 first / same 的语义。
     */
    fun isPrefix(previous: List<String>, current: List<String>): Boolean {
        if (previous.size > current.size) return false
        for (index in previous.indices) {
            if (previous[index] != current[index]) return false
        }
        return true
    }
}
