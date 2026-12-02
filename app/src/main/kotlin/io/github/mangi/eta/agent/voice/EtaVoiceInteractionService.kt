package io.github.mangi.eta.agent.voice

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import io.github.mangi.eta.core.AndroidAgentLogger

class EtaVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        activeService = this
        if (Build.VERSION.SDK_INT >= 37) {
            setInvocationEffectEnabled(true)
        }
    }

    override fun onShutdown() {
        if (activeService === this) activeService = null
        super.onShutdown()
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        startActivity(
            Intent(this, EtaVoiceAssistActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun showEtaSession() {
        showSession(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
    }

    companion object {
        @Volatile
        private var activeService: EtaVoiceInteractionService? = null

        /**
         * 请求系统助理会话。返回 false 表示这次没能走到会话侧，调用方必须自行兜底，
         * 不能当成“已唤起”直接结束。
         *
         * `showSession` 在服务不是当前活跃实现（进程刚起、系统刚切走）时会抛异常，
         * 旧实现不接异常，失败直接冒到 Activity 的 onCreate。
         */
        internal fun requestSession(): Boolean {
            val service = activeService ?: return false
            return runCatching {
                service.showEtaSession()
                true
            }.getOrElse { throwable ->
                AndroidAgentLogger.warnThrottled("eta_assistant_session_request_failed") {
                    "Eta assistant session request failed, type=${throwable.javaClass.simpleName}"
                }
                false
            }
        }
    }
}

class EtaVoiceAssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 系统会话拿不到时不能静默 finish：浮窗本身不依赖系统会话，直接走同一入口的
        // 第二条路径（:voice 冷启动、会话服务未就绪、系统拒绝 showSession 都会到这里）。
        if (!EtaVoiceInteractionService.requestSession()) {
            EtaAssistantOverlayService.show(this)
        }
        finish()
    }
}
