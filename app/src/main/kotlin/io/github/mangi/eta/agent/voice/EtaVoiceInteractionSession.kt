package io.github.mangi.eta.agent.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.view.View
import io.github.mangi.eta.core.AndroidAgentLogger

/**
 * 系统数字助理的入口桥接。
 *
 * 系统会为本类创建 TYPE_VOICE_INTERACTION 窗口，但 Eta 的实际界面由自己的
 * TYPE_APPLICATION_OVERLAY 窗口承载，避免把厂商助手动画和输入层级绑定到系统会话窗口。
 */
internal class EtaVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_HIDE_FOR_FOREGROUND_OPERATION) {
                hide()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        setUiEnabled(false)
        context.registerReceiver(
            controlReceiver,
            IntentFilter(ACTION_HIDE_FOR_FOREGROUND_OPERATION),
            Context.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onCreateContentView(): View = View(context)

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        // 安全锁屏：改由状态气泡 Activity 承载（会话进程同 UID 直起主进程 Activity）。命中即收起会话。
        if (AssistantKeyguardGate.route(context)) {
            hide()
            return
        }
        if (!EtaAssistantOverlayService.show(context)) {
            // 会话进程没有前台身份时 startService 会被后台启动限制拒绝（Android 12+）。
            // 透明桥 Activity 能先取得前台身份，再由它启动同一个浮窗服务。
            val launched = runCatching {
                context.startActivity(
                    Intent(context, EtaVoiceAssistActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(EtaVoiceAssistActivity.EXTRA_SKIP_SESSION, true),
                )
                true
            }.getOrElse { throwable ->
                AndroidAgentLogger.warnThrottled("eta_assistant_overlay_fallback_failed") {
                    "Eta assistant overlay fallback activity failed, " +
                        "type=${throwable.javaClass.simpleName}"
                }
                false
            }
            if (!launched) {
                AndroidAgentLogger.warnThrottled("eta_assistant_overlay_wake_failed") {
                    "Eta assistant overlay could not be started from the voice session"
                }
            }
        }
    }

    override fun onBackPressed() {
        EtaAssistantOverlayService.dismiss(context)
        hide()
    }

    override fun onCloseSystemDialogs() {
        EtaAssistantOverlayService.dismiss(context)
        hide()
    }

    override fun onDestroy() {
        // 浮窗拥有独立生命周期；系统会话重建不代表用户关闭了助理。
        context.unregisterReceiver(controlReceiver)
        super.onDestroy()
    }

    internal companion object {
        private const val ACTION_HIDE_FOR_FOREGROUND_OPERATION =
            "io.github.mangi.eta.agent.voice.HIDE_FOR_FOREGROUND_OPERATION"

        fun requestHideForForegroundOperation(context: Context) {
            context.sendBroadcast(
                Intent(ACTION_HIDE_FOR_FOREGROUND_OPERATION)
                    .setPackage(context.packageName),
            )
        }
    }
}
