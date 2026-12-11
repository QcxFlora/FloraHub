package me.rerere.rikkahub.data.ai.subagent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * 执行一次子代理任务。
 *
 * 用现成的 [runAgent] 跑，把事件流归纳成一条 [SubAgentTraceTurn]：最终输出、工具步骤、耗时、错误。
 * 不建会话、不落库——这是和已删除的旧实现（每个子代理一个 Conversation）最根本的区别。
 *
 * 设计来源：清水 1.4.5 的 SubAgentRunner，但只保留「跑一轮 + 记录轨迹」，
 * 不碰它的团队调度（那在 [SubAgentTeamRun]）。
 *
 * 模型、provider、工具都由调用方解析好传进来：Runner 只负责跑，
 * 不猜配置，出问题更容易定位。
 */
class SubAgentRunner(private val providerManager: ProviderManager) {

    suspend fun run(
        agent: SubAgent,
        task: String,
        /** 已经拼好身份与权限边界的系统提示 */
        systemPrompt: String,
        model: Model,
        providerSetting: ProviderSetting,
        tools: List<Tool>,
        retry: RetryPolicy = RetryPolicy.NONE,
    ): SubAgentTraceTurn {
        val startedAt = System.currentTimeMillis()
        val steps = mutableListOf<SubAgentTraceStep>()
        var output = ""
        var error: String? = null
        var cancelled = false

        val messages = listOf(
            UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(systemPrompt))),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(task))),
        )

        val request = AgentRequest(
            provider = providerManager.getProviderByType(providerSetting),
            providerSetting = providerSetting,
            messages = messages,
            tools = tools,
            stream = true,
            retry = retry,
        )

        try {
            runAgent(request, object : AgentHooks {
                // 子代理不发通知、不暂停、不让出：所有钩子都用默认值，只有这个必须实现
                override suspend fun prepareStep(messages: List<UIMessage>): StepRequest =
                    StepRequest(
                        messages = messages,
                        // 模型和工具由调用方传进来，这里原样交给 provider
                        params = TextGenerationParams(model = model, tools = tools),
                    )
            }).collect { event ->
                when (event) {
                    is AgentEvent.MessageUpdated -> {
                        recordSteps(event.message, steps)
                        event.message.assistantText().takeIf { it.isNotBlank() }?.let { output = it }
                    }

                    is AgentEvent.Finished -> {
                        recordSteps(event.message, steps)
                        output = event.message.assistantText()
                    }

                    else -> Unit
                }
            }
        } catch (e: CancellationException) {
            // 取消要往上抛，让任务槽正常收尾；但轨迹里要留下「是被停掉」的标记
            cancelled = true
            throw e
        } catch (e: Exception) {
            // 失败原因必须原样带回给主代理，否则它只能盲猜是网络问题还是任务写错了
            error = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "子代理执行失败"
        }

        return SubAgentTraceTurn(
            agentName = agent.name,
            task = task,
            output = output,
            model = model.displayName,
            readOnly = agent.readOnly,
            steps = steps.toList(),
            cancelled = cancelled,
            error = error,
            elapsedMs = System.currentTimeMillis() - startedAt,
        )
    }

    /**
     * 记录已执行的工具步骤。
     *
     * 整条助手消息会随每次流式更新反复推过来，同一个 [UIMessagePart.Tool] 会出现多次，
     * 所以按 toolCallId 去重；没执行完（output 为空）的不记，避免记成「调过但没结果」。
     */
    private fun recordSteps(message: UIMessage, into: MutableList<SubAgentTraceStep>) {
        message.parts.filterIsInstance<UIMessagePart.Tool>().forEach { tool ->
            if (!tool.isExecuted) return@forEach
            if (into.any { it.toolCallId == tool.toolCallId }) return@forEach
            into += SubAgentTraceStep(
                toolCallId = tool.toolCallId,
                toolName = tool.toolName,
                // input 本身就是模型给的原始参数字符串，不是 part 列表
                arguments = tool.input,
                result = tool.output.textOfParts(),
            )
        }
    }

    /** 助手消息里所有文本段拼起来；工具段不算正文 */
    private fun UIMessage.assistantText(): String = parts.textOfParts()

    private fun List<UIMessagePart>.textOfParts(): String =
        filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
}
