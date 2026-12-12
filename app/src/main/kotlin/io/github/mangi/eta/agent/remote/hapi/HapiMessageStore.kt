package io.github.mangi.eta.agent.remote.hapi

/**
 * 一个会话的消息表。
 *
 * **按 `id` 幂等 upsert，不 append。** HAPI 每条消息只推一次整条内容（没有逐字 token 流），
 * 但同一条消息会从两条路进来：`message-received` 帧，以及断线补拉的 `latest` 页。
 * append 会让一次补拉把整段尾巴复制一遍；upsert 天然幂等，两条路可以随便重放。
 *
 * **顺序不在写侧维护。** 补拉页与实时帧是乱序交织的（请求先发、响应后到），在写侧排序
 * 只会写出一堆看不见的错误；读的时候按 `HapiDecode.ORDER` 全序排一次即可。
 */
internal class HapiMessageStore {
    private val byId = HashMap<String, HapiMessage>()

    val size: Int get() = byId.size

    /** 同 id 整条替换原位。没有 id 的消息无法对账，直接丢弃。 */
    fun upsert(message: HapiMessage) {
        if (message.id.isBlank()) return
        byId[message.id] = message
    }

    /**
     * 并入一页，**不清空**。
     *
     * 补拉请求可能比某些实时帧更早发出、更晚返回；「先清再填」会把那期间到达的消息
     * 抹掉，而它不会再来第二次。切会话这种真的要换一片数据的地方由调用方显式 [clear]。
     */
    fun mergePage(messages: List<HapiMessage>) {
        messages.forEach(::upsert)
    }

    fun clear() = byId.clear()

    fun ordered(): List<HapiMessage> = HapiDecode.ordered(byId.values)
}
