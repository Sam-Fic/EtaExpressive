package io.github.mangi.eta.ui.haptics

/**
 * 用户当前正在查看的哪一路会话（主进程内存态，由 AgentAppRoot 登记）。
 *
 * 终态与提问提醒据此做**按会话**的前台抑制：Eta 在前台且看的就是这一路对话时，结果已经摊在
 * 眼前，岛展开与横幅都只是重复；看的是别的会话则照发——后台派发、多会话并跑时，这一路正在看
 * 并不等于其余会话的结果也可以不提醒。
 *
 * 只有 Home 路由的对话面板算「正在查看」；离开该路由、切会话或 Activity 销毁都由调用侧复位。
 * 没有登记（副进程、单测、不在对话页）时一律视为「没在看」，不改变既有提醒行为。
 */
internal object ViewedConversation {
    @Volatile
    var conversationId: String? = null

    /**
     * 这一路会话是否正被用户看着。
     *
     * [AppForeground.isForeground] 在未注册生命周期回调时恒为 true（见其 KDoc），因此判定退化成
     * 「登记的 id 是否等于本条通知的会话」——单测直接设 id 即可复现「在前台看着这一路」。
     */
    fun isBeingViewed(id: String): Boolean =
        AppForeground.isForeground && conversationId == id
}
