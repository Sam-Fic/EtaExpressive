package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemoteAttachment

/**
 * 已发出、但还没在消息流里落位的用户消息。
 *
 * ## 为什么需要这本账
 *
 * HAPI 的 `POST /api/sessions/:id/messages` 只回 `{"ok":true}`（实测），**没有任何回执
 * id**。刚发出去的那条消息要等它作为一条普通消息从 `message-received` 帧或分页里回来，
 * 而回来的那条会带着我们发过去的 `localId`（服务端 `messages.local_id` 就是给这个用的）。
 *
 * 所以「我发过、它还没回来」这件事必须由客户端自己记：不记的话，界面只有两个选择——
 * 要么立刻把气泡画上去、等下一次快照重建时被整份覆盖抹掉，要么发了没反应。前者是
 * 「消息在眼前消失」的经典 bug，后者更糟。
 *
 * ## 对账是幂等的一条路
 *
 * [reconcileWith] 不管消息来自实时帧、断线补拉的 `latest` 页，还是 `messages-consumed`
 * 之后的兜底刷新——只要表里出现了一条带同 `localId` 的消息，对应的乐观行就勾掉。
 * 因此重放、重复补拉、乱序到达都不会多出一个气泡。
 *
 * ## 过期
 *
 * 消息可能永远不回来：agent 进程崩了、排队消息被 hub 标成 `indeterminate`、或者对端是
 * 一个不填 `local_id` 的旧版本。所以条目有 [ttlMs] 的上限，[pending] 顺手清掉过期的。
 * 10 分钟是「一轮长任务里 agent 忙完再取走排队消息」的量级：把排队中的消息提前抹掉比
 * 多显示一会儿更糟——前者让人以为没发出去，又发一遍。
 *
 * 全部读写都在主线程（适配器的事件与命令都在 Main.immediate 上），不加锁。
 */
internal class HapiOutbox(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    /** 一条还在等回音的消息。[at] 是本地发出时刻，用于排序与判过期。 */
    class Entry(
        val localId: String,
        val text: String,
        val at: Long,
        /**
         * 随这条消息发出的附件。
         *
         * 存下来是因为**乐观行要显示图片**：HAPI 把附件只放在 agent 的输入块里，
         * 落表之后回来的那条消息里通常没有图片数据——不留一份在这儿，用户发完图
         * 就看不到自己发过什么了。
         */
        val attachments: List<RemoteAttachment> = emptyList(),
    )

    /** 插入顺序即发出顺序，[pending] 依赖它。 */
    private val byLocalId = LinkedHashMap<String, Entry>()

    /** 服务端说过「已被 agent 取走」的 localId，只用于诊断与「该不该补拉」的判断。 */
    private val consumed = HashSet<String>()

    val size: Int get() = byLocalId.size

    /** 记下一条刚发出的消息。同 id 重记按新内容覆盖（重发同一 localId 是幂等语义）。 */
    fun record(
        localId: String,
        text: String,
        at: Long,
        attachments: List<RemoteAttachment> = emptyList(),
    ) {
        if (localId.isBlank()) return
        byLocalId.remove(localId)
        byLocalId[localId] = Entry(localId, text, at, attachments)
        while (byLocalId.size > capacity) {
            val oldest = byLocalId.keys.first()
            byLocalId.remove(oldest)
            consumed.remove(oldest)
        }
    }

    /** 撤掉一条（发送失败时用）。返回是否真的撤掉了。 */
    fun reconcile(localId: String): Boolean {
        consumed.remove(localId)
        return byLocalId.remove(localId) != null
    }

    /**
     * 用一批已落表的消息对账：带 `localId` 且我们记过的，从账上勾掉。
     *
     * 返回勾掉几条，只用于日志。**这是唯一的对账入口**——三条到达路径都汇到这里。
     */
    fun reconcileWith(messages: Collection<HapiMessage>): Int {
        var removed = 0
        for (message in messages) {
            val localId = message.localId?.takeIf { it.isNotBlank() } ?: continue
            if (byLocalId.remove(localId) != null) {
                consumed.remove(localId)
                removed += 1
            }
        }
        return removed
    }

    /**
     * `messages-consumed` 到了：这些 localId 已被 agent 取走。
     *
     * 返回 true 表示其中**有我们自己的**消息——调用方据此决定要不要补拉一次尾巴：
     * 取走意味着真实消息已落表，但那一帧可能正好落在我们重连的空窗里。
     */
    fun markConsumed(localIds: Collection<String>): Boolean {
        var mine = false
        for (id in localIds) {
            if (byLocalId.containsKey(id)) {
                consumed += id
                mine = true
            }
        }
        return mine
    }

    fun isConsumed(localId: String): Boolean = localId in consumed

    /** 还没落位的消息，按发出顺序。顺手清掉超过 [ttlMs] 的。 */
    fun pending(now: Long): List<Entry> {
        if (byLocalId.isNotEmpty()) {
            val expired = byLocalId.values.filter { now - it.at >= ttlMs }.map { it.localId }
            expired.forEach {
                byLocalId.remove(it)
                consumed.remove(it)
            }
        }
        return byLocalId.values.toList()
    }

    fun clear() {
        byLocalId.clear()
        consumed.clear()
    }

    companion object {
        const val DEFAULT_TTL_MS = 10 * 60 * 1000L

        /**
         * 上限。正常情况下一轮对话只有个位数在飞；这个值只在「对端永远不回 localId」时
         * 起作用——防止每发一条就永久多一个气泡、把屏幕堆满幽灵消息。
         */
        const val DEFAULT_CAPACITY = 32
    }
}
