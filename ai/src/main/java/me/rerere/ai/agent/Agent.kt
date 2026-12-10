package me.rerere.ai.agent

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * 一次 agent 运行的输入。
 *
 * [messages] 的最后一条是助手消息时，从它继续：先处理它上面还没执行的工具调用（比如审批之后），
 * 再请求模型；否则新建一条助手消息。一次运行只产出这一条助手消息，其余消息只读，不会被改写。
 */
data class AgentRequest(
    val provider: Provider<ProviderSetting>,
    val providerSetting: ProviderSetting,
    val messages: List<UIMessage>,
    val tools: List<Tool> = emptyList(),
    val stream: Boolean = true,
    /** 最多请求模型的次数 */
    val maxSteps: Int = 256,
    val retry: RetryPolicy = RetryPolicy.NONE,
)

/** 调用方在循环各个节点上的介入点 */
interface AgentHooks {
    /**
     * 每次请求模型之前调用，返回这一步实际发出的消息和参数，系统提示词、上下文裁剪、输入转换都在这里做。
     *
     * [messages] 是历史加上本轮的助手消息；第一步还没有内容时不包含它。
     * 返回的 [StepRequest.params] 里的 tools 会被换成 [AgentRequest.tools]，声明给模型的工具和能执行的工具始终是同一份。
     */
    suspend fun prepareStep(messages: List<UIMessage>): StepRequest

    /**
     * 生成过程中每次发出更新之前调用，返回值只用于这一次 [AgentEvent.MessageUpdated]，不会写回循环内部。
     * 适合 think 标签这类要边生成边展示、等这一步结束才真正处理的转换；[newPartsFrom] 的含义同 [finishStep]。
     */
    suspend fun previewStep(message: UIMessage, newPartsFrom: Int): UIMessage = message

    /**
     * 每一步生成结束、执行工具之前调用，返回值作为这一步的结果。
     *
     * 下标 [newPartsFrom] 及之后的 part 是这一步新生成的；之前的来自更早的步骤，已经处理过一次。
     */
    suspend fun finishStep(message: UIMessage, newPartsFrom: Int): UIMessage = message

    /**
     * 请求模型之前、[prepareStep] 之前调用，返回要追加到本轮助手消息末尾的 part，通常是 [UIMessagePart.Notice]。
     *
     * 只在轮到模型回复时调用：新的一轮开始时，一批工具执行完之后，或消息以通知结尾时；续写已有的回复时不调用，
     * 否则追加的内容会变成新的一轮。返回的 part 会立即写回消息，调用方取出后应当不再重复返回。
     */
    suspend fun pendingParts(): List<UIMessagePart> = emptyList()

    /**
     * 一批工具执行完、再次请求模型之前调用，返回 true 时以 [AgentFinishReason.Paused] 结束这次运行。
     *
     * 这时 [message] 上的工具调用都已经有结果，调用方可以在这里改写历史（比如压缩上下文）再开始下一次运行。
     */
    suspend fun shouldPause(message: UIMessage): Boolean = false

    /**
     * 一批工具执行完、再次请求模型之前调用，返回 true 时以 [AgentFinishReason.YieldedToUser] 结束这次运行。
     *
     * 用户在 agent 回复过程中发来新消息时用它让出这一轮：已经执行完的工具结果都保留在消息上，
     * 调用方结束本轮后立刻用排队的新消息开始下一轮。不需要用户手动停止，也不会取消正在执行的任务。
     */
    suspend fun shouldYieldToUser(): Boolean = false

    /**
     * 模型认为这一轮做完了、即将以 [AgentFinishReason.Completed] 结束时调用。
     *
     * 返回非 null 时不结束，而是把这条通知追加到消息上再跑一轮，让它先处理完这件事。
     * 用来在收尾前强制核查后台任务：还有命令在跑就不能当这一轮做完了。
     * 每个步骤只会问一次，避免模型和调用方来回拉扯。
     */
    suspend fun beforeFinish(): UIMessagePart.Notice? = null
}

data class StepRequest(
    val messages: List<UIMessage>,
    val params: TextGenerationParams,
)

sealed interface AgentEvent {
    /** 本轮助手消息的最新内容，整次运行 id 不变 */
    data class MessageUpdated(val message: UIMessage) : AgentEvent

    /** 开始请求模型：接下来会有流式内容。界面据此区分"正在输出"和"正在执行工具" */
    data object StepStarted : AgentEvent

    /** 这一步的模型输出结束，接下来只会执行工具或收尾，不会再有流式内容 */
    data object StepFinished : AgentEvent

    /** 请求失败，即将重试；之后再收到 [MessageUpdated] 说明重试的请求已经返回内容 */
    data class Retrying(val attempt: RetryAttempt) : AgentEvent

    /** 运行结束，总是最后一个事件；出错时直接抛出异常，不会发出这个事件 */
    data class Finished(val message: UIMessage, val reason: AgentFinishReason) : AgentEvent
}

sealed interface AgentFinishReason {
    /** 模型最后一步没有再调用工具 */
    data object Completed : AgentFinishReason

    /** 有工具在等待用户审批；写入审批结果后，用这条消息再运行一次即可继续 */
    data class AwaitingApproval(val toolCallIds: Set<String>) : AgentFinishReason

    /** [AgentHooks.shouldPause] 要求停下：工具都已经执行，模型还没有回复；再运行一次即可继续 */
    data object Paused : AgentFinishReason

    /**
     * [AgentHooks.shouldYieldToUser] 让出这一轮：用户中途发来了新消息，工具都已经执行。
     * 调用方这一轮到此为止，立刻开始处理新消息；已经执行完的工具结果保留，不算取消。
     */
    data object YieldedToUser : AgentFinishReason

    /** 达到 [AgentRequest.maxSteps]，最后一步调用的工具已经执行，但模型还没有回复 */
    data object StepLimitReached : AgentFinishReason
}

/**
 * 运行 agent 循环：请求模型 → 执行工具 → 再请求模型，直到模型不再调用工具、有工具需要审批、调用方要求暂停或达到步数上限。
 *
 * 工具按调用顺序逐个执行，有任意一个需要审批时，同一批的工具都等审批后再一起执行。
 * 返回的 Flow 不切换调度器，Provider 请求和工具执行都在收集方的上下文里运行，需要时由调用方 flowOn。
 * 取消时直接抛出，最后一个 [AgentEvent.MessageUpdated] 就是取消前的状态，已经执行完的工具结果都在里面。
 */
fun runAgent(request: AgentRequest, hooks: AgentHooks): Flow<AgentEvent> = flow {
    require(request.maxSteps > 0) { "maxSteps must be positive" }
    AgentLoop(request, hooks, this).run()
}
