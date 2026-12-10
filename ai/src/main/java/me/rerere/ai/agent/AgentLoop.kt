package me.rerere.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.sum
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.util.json
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

// 输出为空的工具会被当成没执行过，之后每一步都会再执行一次，所以换成占位文本
private const val EMPTY_TOOL_OUTPUT = "(no output)"

/** [errorOutput] 的前缀, 用来认出「工具没跑起来」 */
private const val ERROR_OUTPUT_PREFIX = "{\"error\":"

private class StreamChunkHandlingException(override val cause: Throwable) : RuntimeException(cause)

internal class AgentLoop(
    private val request: AgentRequest,
    private val hooks: AgentHooks,
    private val events: FlowCollector<AgentEvent>,
) {
    private val history: List<UIMessage>

    // 本轮的助手消息；新的一轮在第一次请求模型时才创建
    private var message: UIMessage?

    init {
        val last = request.messages.lastOrNull()
        if (last?.role == MessageRole.ASSISTANT) {
            history = request.messages.dropLast(1)
            message = last
        } else {
            history = request.messages
            message = null
        }
    }

    suspend fun run() {
        var steps = 0
        // 收尾核查只做一次：模型仍不处理时也要能正常结束
        var finishChecked = false
        while (true) {
            val current = message
            var toolsExecuted = false
            if (current != null && current.getTools().any { !it.isExecuted }) {
                val pending = requestApprovals(current)
                if (pending.isNotEmpty()) return finish(AgentFinishReason.AwaitingApproval(pending))
                // 工具把活交出去了：这一轮到此为止，用户能立刻发消息，任务结束会再叫醒
                if (executeTools()) return finish(AgentFinishReason.YieldedToUser)
                toolsExecuted = true
            } else if (current != null && steps > 0) {
                // 模型认为做完了：先让它核查还有没有没结束的后台任务，否则命令跑完也无人收尾
                if (!finishChecked) {
                    finishChecked = true
                    val notice = hooks.beforeFinish()
                    if (notice != null) {
                        update(current.copy(parts = current.parts + notice))
                        continue
                    }
                }
                return finish(AgentFinishReason.Completed)
            }
            if (steps == request.maxSteps) return finish(AgentFinishReason.StepLimitReached)
            // 用户在回复过程中发了新消息：在当前这一步结束、工具都执行完之后让出，
            // 已经执行的结果都保留，调用方立刻用它开下一轮，不必等整轮跑完
            if (toolsExecuted && hooks.shouldYieldToUser()) return finish(AgentFinishReason.YieldedToUser)
            // 只在刚执行完工具时问：接着一条已经执行完的消息继续时不问，否则暂停之后再运行又会立刻暂停
            if (toolsExecuted && hooks.shouldPause(checkNotNull(message))) return finish(AgentFinishReason.Paused)
            generateStep()
            steps++
        }
    }

    // 新的工具调用按定义判断是否需要审批，需要的标为 Pending；返回仍在等待审批的调用
    private suspend fun requestApprovals(current: UIMessage): Set<String> {
        val updated = current.copy(
            parts = current.parts.map { part ->
                if (part is UIMessagePart.Tool && !part.isExecuted &&
                    part.approvalState == ToolApprovalState.Auto &&
                    findTool(part.toolName)?.needsApproval?.invoke(part.inputAsJson()) == true
                ) {
                    part.copy(approvalState = ToolApprovalState.Pending)
                } else {
                    part
                }
            }
        )
        if (updated != current) update(updated)
        return updated.getTools().filter { it.isPending }.mapTo(LinkedHashSet()) { it.toolCallId }
    }

    private suspend fun generateStep() {
        appendPendingParts()
        val current = message
        val step = hooks.prepareStep(if (current == null) history else history + current)
        val params = step.params.copy(tools = request.tools)
        // 只带着追加内容创建的消息还没有模型 id
        val base = current?.let { it.copy(modelId = it.modelId ?: params.model.id) } ?: UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            modelId = params.model.id,
        )
        events.emit(AgentEvent.StepStarted)
        val generated = if (request.stream) {
            stream(step.messages, params, base)
        } else {
            generate(step.messages, params, base)
        }
        // 这一步的输出到此为止，后面的工具执行不会再产生流式内容
        events.emit(AgentEvent.StepFinished)
        update(hooks.finishStep(generated, newPartsFrom = base.parts.size).copy(finishedAt = now()))
    }

    // 续写普通回复时最后一个 part 不是执行完的工具或通知，这时追加会把续写变成新的一轮
    private suspend fun appendPendingParts() {
        val current = message
        if (current != null && !current.parts.lastOrNull().isModelsTurn()) return
        val parts = hooks.pendingParts()
        if (parts.isEmpty()) return
        val base = current ?: UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        update(base.copy(parts = base.parts + parts))
    }

    private suspend fun stream(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        base: UIMessage,
    ): UIMessage {
        // 多轮工具调用共用同一条助手消息，消息上已有的 usage 和耗时来自之前的步骤。
        // 本步从清空的统计开始（merge 只适合同一次请求内的快照），再与之前的步骤累加。
        val stepStart = base.copy(usage = null, generationTimeMs = null)
        return try {
            withRetry(request.retry, onRetry = { events.emit(AgentEvent.Retrying(it)) }) {
                // 每次重试都从本步开始时的消息重新合并，不会把重试的响应接在已经展示的半截回复后面；
                // 各次尝试共用同一个消息 id，调用方直接覆盖即可。
                val handler = StreamChunkHandler(params.model)
                var attempt = stepStart
                var firstChunk: TimeMark? = null
                request.provider.streamText(request.providerSetting, messages, params).collect { chunk ->
                    try {
                        val mark = firstChunk ?: TimeSource.Monotonic.markNow().also { firstChunk = it }
                        attempt = handler.handle(listOf(attempt), chunk).single()
                        preview(attempt.withStepStats(base, mark.elapsedNow()), newPartsFrom = base.parts.size)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // 合并失败或下游处理失败都不是网络故障，不能重放模型请求
                        throw StreamChunkHandlingException(e)
                    }
                }
                attempt.withStepStats(base, firstChunk?.elapsedNow() ?: Duration.ZERO)
            }
        } catch (e: StreamChunkHandlingException) {
            throw e.cause
        }
    }

    private suspend fun generate(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        base: UIMessage,
    ): UIMessage {
        // 非流式拿不到首 token 时间，只能统计最后一次尝试的整个请求耗时
        var requestMark = TimeSource.Monotonic.markNow()
        val result = withRetry(request.retry, onRetry = { events.emit(AgentEvent.Retrying(it)) }) {
            requestMark = TimeSource.Monotonic.markNow()
            request.provider.generateText(request.providerSetting, messages, params)
        }
        val requestTime = requestMark.elapsedNow()
        // 和流式一样只追加 part，不并进之前步骤的文本或推理里，否则 newPartsFrom 之后就不全是这一步的内容了。
        // 一次请求只有一份 usage；没有返回时保持为空，累加时沿用之前步骤的统计
        val generated = base.copy(
            parts = base.parts + result.message.parts,
            annotations = result.message.annotations.ifEmpty { base.annotations },
            modelId = params.model.id,
            usage = result.usage,
        ).finishReasoning().withStepStats(base, requestTime)
        preview(generated, newPartsFrom = base.parts.size)
        return generated
    }

    // 按调用顺序逐个执行，每执行完一个就更新一次，中途取消时已经执行的结果不会丢
    /** 执行这一批工具；返回 true 表示其中某个工具把活交给了后台，本轮应当结束 */
    private suspend fun executeTools(): Boolean {
        val tools = checkNotNull(message).getTools().filter { !it.isExecuted }
        var handedOff = false
        for (tool in tools) {
            // 只给真正运行的工具计时；开始时先写一次，界面才能在执行中实时显示耗时
            val runs = tool.approvalState == ToolApprovalState.Auto || tool.approvalState == ToolApprovalState.Approved
            if (runs) updateTool(tool.toolCallId) { it.copy(startedAt = Clock.System.now(), finishedAt = null) }
            val output = executeWithCache(tool)
            updateTool(tool.toolCallId) {
                it.copy(output = output, finishedAt = if (runs) Clock.System.now() else it.finishedAt)
            }
            // 交给后台只决定这一轮要不要结束，不能把同一批里后面的调用丢掉：
            // 模型一次发多个调用时，漏掉的那些永远没有结果，下一轮既发不出去也接不下去，
            // 表现为「工具没运行、任务中断」，整条回复还可能因为悬空的调用被当成失败丢掉
            if (isBackgroundHandOff(tool) && !output.isErrorOutput()) handedOff = true
        }
        return handedOff
    }

    /**
     * 同名同参数的工具调用，本轮内复用第一次的结果。
     *
     * 模型每轮都会生成新的 toolCallId，isExecuted 挡不住跨轮的重复；
     * 免费模型很容易陷进「反复 ls / read 同一批文件」的循环，
     * 所以第二次起直接回放上次结果，并明确告诉它不要重复。
     */
    private val toolResultCache = mutableMapOf<String, List<UIMessagePart>>()

    private suspend fun executeWithCache(tool: UIMessagePart.Tool): List<UIMessagePart> {
        val key = tool.toolName + "|" + tool.input
        val cached = toolResultCache[key]
        if (cached != null) {
            return cached + UIMessagePart.Text(
                "\n[系统] 这条调用你刚刚已经执行过，结果就是上面这份，内容不会变。" +
                    "不要重复执行同一条命令，直接基于已有结果继续，或者换一个思路。",
            )
        }
        val output = execute(tool)
        toolResultCache[key] = output
        return output
    }

    private fun isBackgroundHandOff(tool: UIMessagePart.Tool) =
        findTool(tool.toolName)?.yieldsTurn == true

    private suspend fun updateTool(toolCallId: String, transform: (UIMessagePart.Tool) -> UIMessagePart.Tool) {
        val current = checkNotNull(message)
        update(
            current.copy(
                parts = current.parts.map { part ->
                    if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) transform(part) else part
                }
            )
        )
    }

    private suspend fun execute(tool: UIMessagePart.Tool): List<UIMessagePart> =
        when (val state = tool.approvalState) {
            is ToolApprovalState.Denied -> errorOutput(
                "Tool execution denied by user. Reason: ${state.reason.ifBlank { "No reason provided" }}"
            )

            is ToolApprovalState.Answered -> listOf(UIMessagePart.Text(state.answer))
            ToolApprovalState.Auto, ToolApprovalState.Approved -> runTool(tool)
            ToolApprovalState.Pending -> error("Tool ${tool.toolCallId} is still waiting for approval")
        }

    private suspend fun runTool(tool: UIMessagePart.Tool): List<UIMessagePart> = try {
        val definition = findTool(tool.toolName) ?: error(
            "Tool ${tool.toolName} not found. Available tools: " +
                request.tools.joinToString(", ") { it.name }
        )
        val args = runCatching { json.parseToJsonElement(tool.input.ifBlank { "{}" }) }
            .getOrElse { error("Invalid tool arguments JSON for ${tool.toolName}: ${it.message}") }
        definition.execute(args).ifEmpty { listOf(UIMessagePart.Text(EMPTY_TOOL_OUTPUT)) }
    } catch (e: CancellationException) {
        // 取消必须向上传播，否则停止生成会被误报为工具执行错误
        throw e
    } catch (e: Throwable) {
        errorOutput("[${e.javaClass.name}] ${e.message}\n${e.stackTraceToString()}")
    }

    private fun findTool(name: String) = request.tools.resolveTool(name)

    private suspend fun update(updated: UIMessage) {
        message = updated
        events.emit(AgentEvent.MessageUpdated(updated))
    }

    // 生成中途的内容只发给调用方，这一步结束前循环内部一直基于原始内容合并
    private suspend fun preview(generating: UIMessage, newPartsFrom: Int) {
        events.emit(AgentEvent.MessageUpdated(hooks.previewStep(generating, newPartsFrom)))
    }

    private suspend fun finish(reason: AgentFinishReason) {
        events.emit(AgentEvent.Finished(checkNotNull(message), reason))
    }
}

private fun UIMessagePart?.isModelsTurn() =
    (this is UIMessagePart.Tool && isExecuted) || this is UIMessagePart.Notice

/**
 * 按名字找工具，容忍模型常见的写法偏差。
 *
 * 模型经常把工具名写短（`shell` 而不是 `workspace_shell`）、改大小写，或者沿用别的客户端里的叫法。
 * 名字对不上时这条调用只会拿到一句 "not found"，同一个批次里排在它后面的调用也跟着白跑，
 * 整轮工作就断在这里。所以按「完全一致 → 忽略大小写 → 唯一后缀」依次匹配：
 * 后缀只在结果唯一时采用，`output` 这种能同时对上多个工具的名字仍然算歧义，不去猜。
 */
internal fun List<Tool>.resolveTool(name: String): Tool? {
    val wanted = name.trim()
    if (wanted.isEmpty()) return null
    find { it.name == wanted }?.let { return it }
    find { it.name.equals(wanted, ignoreCase = true) }?.let { return it }
    return filter {
        it.name.endsWith("_$wanted", ignoreCase = true) || it.name.endsWith(".$wanted", ignoreCase = true)
    }.singleOrNull()
}

private fun errorOutput(error: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject { put("error", error) }.toString()))

// 工具压根没跑起来（参数不对、后台任务数到上限等）：这一轮不能交出去。
// 交出去这一轮就结束了，而失败的任务不会再结束，也就不会有通知把模型叫回来，
// 结果是对话停在一个报错上，看起来就是「调用没启动也没结束，任务中断」。
private fun List<UIMessagePart>.isErrorOutput(): Boolean =
    size == 1 && (this[0] as? UIMessagePart.Text)?.text?.startsWith(ERROR_OUTPUT_PREFIX) == true

// 把本步的 usage 和生成耗时累加到之前步骤的统计上；接收者只带本步的 usage
private fun UIMessage.withStepStats(stepBase: UIMessage, stepTime: Duration): UIMessage = copy(
    usage = stepBase.usage.sum(usage),
    generationTimeMs = (stepBase.generationTimeMs ?: 0L) + stepTime.inWholeMilliseconds,
    // 上下文占用只看最后一次请求，usage 是多步累计值；本步没返回 usage 时沿用之前步骤的
    lastUsage = usage ?: stepBase.lastUsage,
    stepCount = (stepBase.stepCount ?: 0) + 1,
)

private fun now() = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
