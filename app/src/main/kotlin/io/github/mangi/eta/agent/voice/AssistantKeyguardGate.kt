package io.github.mangi.eta.agent.voice

import android.app.KeyguardManager
import android.content.Context

/**
 * 安全锁屏唤醒的分流闸门。
 *
 * 需求：把 Eta 设为系统助手后，在「有 PIN/图案/密码」的锁屏上唤醒时**只弹一个状态气泡**
 * 示意「已启用」，绝不在锁屏展示任何对话结果；实际录入/运行照跑，结果留待解锁后在主 App 呈现。
 *
 * 为什么用 Activity 而不是复用浮窗：唤醒 UI 原本是主进程 [EtaAssistantOverlayService] 的
 * `TYPE_APPLICATION_OVERLAY` 窗，`FLAG_SHOW_WHEN_LOCKED` 对 overlay 在安全 keyguard 上并非框架
 * 承诺的可见性（该 flag 契约只覆盖 Activity 窗），且后台态 `startService` 会被启动限制拦下——
 * 二者叠加正是「安全锁屏唤不出弹窗」的根因。改由 [EtaKeyguardAssistActivity]
 * （`showWhenLocked` + `turnScreenOn`）承载，是平台保证能盖住安全锁屏的唯一公开途径。
 */
internal object AssistantKeyguardGate {

    /** 安全锁屏（已锁定且设了 PIN/图案/密码）正在展示：仅此情形走气泡模式。 */
    fun isSecureKeyguardShowing(context: Context): Boolean = runCatching {
        val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return false
        keyguard.isKeyguardLocked && keyguard.isKeyguardSecure
    }.getOrDefault(false)

    /**
     * 命中安全锁屏则拉起气泡 Activity 并返回 true；调用方据此短路原链路。
     *
     * 未命中、或 Activity 启动失败（个别 ROM 的后台启动限制）时返回 false——调用方继续走原有
     * 浮窗/会话链路，行为退回现状，绝不因分流失败而让唤醒彻底无响应。
     */
    fun route(context: Context): Boolean =
        isSecureKeyguardShowing(context) && EtaKeyguardAssistActivity.launch(context)
}
