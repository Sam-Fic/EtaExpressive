package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ReasoningEffort

internal object AgentRuntimeRequestConfigResolver {
    /**
     * 入口没有提交可用的模型配置：按用户当前保存的模型执行。
     *
     * 第一方入口（App、语音浮窗、小爱/Breeno Hook）都用 `RuntimeConfigRepository` 组装完整
     * 配置再发请求，因此不走这条。外部 Agent（MiAIPlus 的超级小爱中转器）只发任务本身，
     * 不带地址、密钥、模型名，交由 Eta 用自己的模型与提示词执行；`eta_voice` 的
     * `external_archive` 归档也只带会话键和标题。
     *
     * 判据用「配置不完整」而不是入口来源：来源只能说明是谁调的，不能说明它带没带配置；
     * 以配置是否可用为准，新旧外部集成都不必各自登记。3.4.4 之后这条兜底曾按来源被删掉，
     * 空配置就一直走到模型请求才失败，接管方只看到一个没有原因的结果。
     */
    fun requiresSavedRuntimeConfig(request: AgentRuntimeWire.RunRequest): Boolean =
        request.config.baseUrl.isBlank() || request.config.model.isBlank()

    /**
     * 只有账号登录（OAuth）才需要用本进程的解密凭据刷新配置。
     *
     * 语音浮窗与主界面使用同一个 `RuntimeConfigRepository.buildRuntimeConfig` 组装请求，
     * 工具开关、助手人格、思考档位都已随 config 传入；这里再整体替换会抹掉发起方的
     * 设置（历史问题：语音运行因此永远拿到默认工具开关），所以不再按入口来源替换。
     */
    fun requiresRuntimeConfig(request: AgentRuntimeWire.RunRequest): Boolean =
        ProviderAuthModes.isOAuth(request.config.authMode)

    fun applyRuntimeConfig(
        request: AgentRuntimeWire.RunRequest,
        config: AgentModelClient.ModelConfig,
    ): AgentRuntimeWire.RunRequest {
        if (!requiresRuntimeConfig(request)) return request
        // 账号登录的凭据只在本进程解密：配置以本地仓库为准，仅保留发起方声明的工具权限，
        // 否则远端进程传来的旧配置会绕开刚更新的登录状态。
        val entry = request.config
        require(
            config.providerId == entry.providerId &&
                config.authMode == entry.authMode && config.model == entry.model,
        ) { "账号登录配置已变更，请重新选择服务商和模型" }
        val effort = config.reasoningCapabilities?.normalize(entry.effectiveReasoningEffort)
            ?: config.effectiveReasoningEffort
        return request.copy(
            config = config.copy(
                terminalTools = entry.terminalTools,
                browserTools = entry.browserTools,
                screenTools = entry.screenTools,
                deviceTools = entry.deviceTools,
                personalTools = entry.personalTools,
                thinkingEnabled = effort.enablesReasoning,
                reasoningEffort = effort,
            ),
        )
    }

    /**
     * 用本进程保存的模型配置接手一次外部请求。
     *
     * 服务商、地址、密钥、模型名、系统提示词与推理档位一律取自 [config]（用户当前选择），
     * 只保留入口声明的工具组布尔值——它们仍会由 `AgentRuntimePolicy.constrain` 与用户开关
     * 取交集，入口只能收紧，不能借这条路径放宽任何能力。归档载荷里的思考档位同步成实际
     * 生效值，避免运行记录展示与真实请求不一致。
     */
    fun applySavedRuntimeConfig(
        request: AgentRuntimeWire.RunRequest,
        config: AgentModelClient.ModelConfig,
    ): AgentRuntimeWire.RunRequest {
        val entry = request.config
        val effort = config.effectiveReasoningEffort
        return request.copy(
            assistantId = request.assistantId.ifBlank { config.assistantId },
            config = config.copy(
                terminalTools = entry.terminalTools,
                browserTools = entry.browserTools,
                screenTools = entry.screenTools,
                deviceTools = entry.deviceTools,
                personalTools = entry.personalTools,
                thinkingEnabled = effort.enablesReasoning,
                reasoningEffort = effort,
            ),
            handoff = request.handoff?.withEffectiveThinking(effort),
        )
    }

    /** 只改 `external_archive` 载荷；其它载荷原样保留，不替入口解释内容。 */
    private fun AgentRuntimeWire.EntryHandoff.withEffectiveThinking(
        effort: ReasoningEffort,
    ): AgentRuntimeWire.EntryHandoff {
        val payload = AgentExternalArchivePayload.from(payload) ?: return this
        return copy(
            payload = payload.copy(
                thinkingEnabled = effort.enablesReasoning,
                reasoningEffort = effort,
            ).toJson(),
        )
    }
}
