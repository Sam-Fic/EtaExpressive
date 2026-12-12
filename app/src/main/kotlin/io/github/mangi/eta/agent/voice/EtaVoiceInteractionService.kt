package io.github.mangi.eta.agent.voice

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.widget.Toast
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.ModuleConfig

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
        // 安全锁屏：走状态气泡 Activity（浮窗 overlay 盖不住安全 keyguard）。命中即短路。
        if (AssistantKeyguardGate.route(this)) return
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
        // 安全锁屏：ACTION_ASSIST 由系统直起本透明桥（不受后台启动限制），此处是命中锁屏最稳的一环。
        if (AssistantKeyguardGate.route(this)) {
            finish()
            return
        }
        if (intent?.getBooleanExtra(EXTRA_SKIP_SESSION, false) == true) {
            // 来自电源键 Hook 或系统会话的二次兜底：会话进程 startService 被后台限制拦下时，
            // 由 Activity 取得前台身份后再拉起入口服务；服务再按主应用是否可见决定应用内响应
            // 还是展示浮窗，避免直接再请求一次会话造成递归。
            showOverlayOrReport()
        } else if (!EtaVoiceInteractionService.requestSession()) {
            // 系统会话拿不到时不能静默 finish：浮窗本身不依赖系统会话，直接走同一入口的
            // 第二条路径（:voice 冷启动、会话服务未就绪、系统拒绝 showSession 都会到这里）。
            showOverlayOrReport()
        }
        finish()
    }

    private fun showOverlayOrReport() {
        if (EtaAssistantOverlayService.show(this)) return
        // Activity 已经是前台仍启动失败：给用户一个可见的失败原因，而不是静默 finish。
        Toast.makeText(this, R.string.assistant_wake_start_failed, Toast.LENGTH_LONG).show()
    }

    internal companion object {
        /** 跳过会话请求、直接从 Activity 拉起入口服务（供电源键 Hook 与后台启动限制兜底使用）。 */
        const val EXTRA_SKIP_SESSION = ModuleConfig.ETA_ASSIST_SKIP_SESSION_EXTRA
    }
}
