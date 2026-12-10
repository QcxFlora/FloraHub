package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.SubAgentHost
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.BackgroundShellStatus
import org.koin.java.KoinJavaComponent.getKoin
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "ChatRequestFactory"

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩用同一份上下文组装请求，系统提示词、工具定义、参数和 sessionId 都相同，
 * 压缩请求的前缀才能和上一轮对话一致，命中提示词缓存。
 */
class ChatTurnContext(
    val settings: Settings,
    val assistant: Assistant,
    val model: Model,
    val providerSetting: ProviderSetting,
    val conversationId: Uuid,
    /** 是否是子代理会话：子代理是执行器，不继承主 AI 的提示词 */
    val isSubAgent: Boolean = false,
    /** 用量记到哪个会话：子代理的消耗算到父会话头上，统计里不会多出一堆孤立条目 */
    val billingConversationId: Uuid? = null,
    val conversationSystemPrompt: String?,
    val workspaceCwd: String?,
    val memories: List<MemoryFile>,
    /** 这一轮是「用户插话打断上一段回复」之后的续做：上一段是在任务中途停下的 */
    val interruptedByUser: Boolean = false,
    val tools: List<Tool>,
)

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    templateTransformer: TemplateTransformer,
    workspaceRepository: WorkspaceRepository,
) {
    private val inputTransformers: List<InputMessageTransformer> = listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
        templateTransformer,
        WorkspaceReminderTransformer(workspaceRepository),
    )

    private val outputTransformers: List<OutputMessageTransformer> = listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )

    /**
     * 收尾前核查后台任务用。
     *
     * BackgroundShellManager 是 Koin 单例，取不到说明依赖装配坏了 —— 直接抛错，
     * 不要降级成 null 让「收尾核查」悄悄消失：那样这一轮会当作做完了结束，
     * 后台命令跑完也没人收尾，正好是这道检查想防的问题。
     */
    private val backgroundShellManager: BackgroundShellManager by lazy {
        getKoin().get<BackgroundShellManager>()
    }

    /** 解析本轮的助手、模型、记忆和工具；MCP 服务名不合法时抛出 InvalidMcpServerNamesException */
    suspend fun createContext(
        settings: Settings,
        conversation: Conversation,
        subAgentHost: SubAgentHost? = null,
        interruptedByUser: Boolean = false,
    ): ChatTurnContext {
        // 模型、思考级别、搜索、工具等以会话上固定的配置为准
        val assistant = settings.getAssistantOf(conversation)
        val model = settings.getChatModelOf(conversation)
            ?: throw IllegalStateException("No chat model selected")
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        return ChatTurnContext(
            settings = settings,
            assistant = assistant,
            model = model,
            providerSetting = provider,
            conversationId = conversation.id,
            isSubAgent = conversation.parentConversationId != null,
            // 子代理的花费算到父会话，统计里不会多出一堆孤立的子代理条目
            billingConversationId = conversation.parentConversationId,
            conversationSystemPrompt = conversation.customSystemPrompt,
            workspaceCwd = conversation.workspaceCwd,
            memories = if (assistant.enableMemory) memoryRepository.getFiles(assistant.memoryId) else emptyList(),
            interruptedByUser = interruptedByUser,
            tools = chatToolFactory.createTools(
                settings = settings,
                assistant = assistant,
                model = model,
                conversationId = conversation.id,
                workspaceCwd = conversation.workspaceCwd,
                subAgentHost = subAgentHost,
            ),
        )
    }

    /**
     * 本轮交给 runAgent 的请求和钩子。[messages] 的最后一条是助手消息时从它继续，否则新建一条助手消息。
     * [processingStatus] 用来显示 OCR 这类输入转换的进度；[takePendingParts] 取出要在请求模型前写进助手消息的通知。
     * [pauseAfterTools] 在一批工具执行完之后调用，返回 true 时这次运行以 Paused 结束。
     */
    fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
        takePendingParts: suspend () -> List<UIMessagePart> = { emptyList() },
        pauseAfterTools: (UIMessage) -> Boolean = { false },
        yieldToUser: () -> Boolean = { false },
    ): Pair<AgentRequest, AgentHooks> {
        val request = AgentRequest(
            provider = usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(
                    UsageSource.CHAT,
                    turn.assistant.id,
                    // 子代理的用量记到父会话，统计里不会多出孤立的子代理条目
                    turn.billingConversationId ?: turn.conversationId,
                ),
            ),
            providerSetting = turn.providerSetting,
            messages = messages,
            tools = turn.tools,
            stream = turn.assistant.streamOutput,
            retry = turn.settings.retryPolicy(),
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                Log.i(TAG, "prepareStep: ${turn.model.id}")
                return buildStep(turn, messages, processingStatus)
            }

            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.transforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .onGenerationFinish(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun pendingParts() = takePendingParts()

            override suspend fun shouldPause(message: UIMessage) = pauseAfterTools(message)

            override suspend fun shouldYieldToUser() = yieldToUser()

            /**
             * 收尾前把还没结束的后台命令摆到模型面前。
             *
             * 没有这一道，模型说完「我跑一下」就直接结束这一轮，
             * 命令跑完的结束通知一旦没送达，这一轮就永久停在半路。
             * 只提醒一次，模型确认过后仍可以正常结束。
             */
            override suspend fun beforeFinish(): UIMessagePart.Notice? {
                val running = backgroundShellManager.tasksOf(turn.conversationId)
                    .filter { it.status == BackgroundShellStatus.RUNNING }
                if (running.isEmpty()) return null
                val listing = running.joinToString("\n") { task ->
                    val preview = task.command.replace("\n", " ").take(80)
                    "- `${task.id}` (预期 ${task.expectMillis / 1000}s, 已跑 ${task.elapsedMillis() / 1000}s): $preview"
                }
                val text = buildString {
                    appendLine("<background_shell_notice>")
                    appendLine("You are about to finish this turn, but ${running.size} background command(s) are still running:")
                    appendLine(listing)
                    appendLine(
                        "Check them with workspace_shell_list and read output with workspace_shell_output. " +
                            "If one is not actually making progress, stop it with workspace_shell_kill. " +
                            "After that you may finish normally."
                    )
                    append("</background_shell_notice>")
                }
                return UIMessagePart.Notice(title = "还有 ${running.size} 个后台命令在运行", text = text)
            }
        }
        return request to hooks
    }

    /**
     * 生成压缩摘要。
     *
     * 请求按正常对话组装（系统提示词、工具定义、参数和 sessionId 都相同），只在末尾追加压缩指令，
     * 前缀与上一轮对话一致，可以命中提示词缓存，模型也能看到工具调用和结果。
     * 工具定义必须保留：它属于请求前缀，去掉或改动 tool_choice 都会让缓存失效。
     */
    suspend fun generateCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        // 组装请求要把全部历史过一遍输入转换器，长对话要算好几秒：不能放在调用方的主线程上，
        // 这段纯计算里也检查不到取消。放进独立的协程，调用方取消时 await 立刻返回、不用等它算完；
        // 没算完的那份同时被取消，在下一个挂起点停下，最迟在发出请求之前
        val work = CoroutineScope(Dispatchers.IO).async { requestCompressionSummary(turn, messages, compressPrompt) }
        return try {
            work.await()
        } finally {
            work.cancel()
        }
    }

    private suspend fun requestCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        val (requestMessages, params) = buildStep(turn, messages)
        // 压缩指令不经过输入转换器，模板转换器会把其中的花括号当成模板语法
        val result = withRetry(
            policy = turn.settings.retryPolicy(),
            onRetry = { Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause) },
        ) {
            usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
            ).generateText(
                providerSetting = turn.providerSetting,
                messages = requestMessages + UIMessage.user(compressPrompt),
                // 助手的输出上限是给聊天回复定的，结构化摘要写不完会被截断；max_tokens 不属于请求前缀，改了不影响缓存
                params = params.copy(maxTokens = null),
            )
        }
        val summary = result.message.compressionSummaryOrNull()
            ?: error(context.getString(R.string.chat_page_compress_tool_call_response))
        return summary.ifBlank { error("Failed to generate compressed summary") }
    }

    /** 一步请求实际发出的消息和参数；正常对话和压缩共用，二者的请求前缀必须一致才能命中提示词缓存 */
    private suspend fun buildStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    ): StepRequest {
        val assistant = turn.assistant
        val requestMessages = buildList {
            val system = buildString {
                val effectiveSystemPrompt =
                    if (assistant.allowConversationSystemPrompt && !turn.conversationSystemPrompt.isNullOrBlank()) {
                        turn.conversationSystemPrompt
                    } else {
                        assistant.systemPrompt
                    }
                // 子代理提醒放在最前面：长提示词里放在末尾容易被模型忽略
                if (!turn.isSubAgent && turn.tools.any { it.name == "spawn_subagent" }) {
                    appendLine(SUB_AGENT_URGENT)
                }

                // 子代理也继承主 AI 的提示词：那是用户配置的规范与偏好，本来就该遵守。
                if (effectiveSystemPrompt.isNotBlank()) {
                    append(effectiveSystemPrompt)
                }

                // 但「先列待办、等用户确认」这类对话层约束必须压掉，
                // 否则子代理会停下来问「回一句开始我就跑」，永远不推进。
                if (turn.isSubAgent) {
                    appendLine()
                    append(SUB_AGENT_EXECUTOR_RULE)
                }

                appendLine()
                append(SECRET_HYGIENE_RULE)

                // 后台任务的纪律：只看工具描述模型经常忘，收尾时会以为一轮已经结束
                if (turn.tools.any { it.name == "workspace_shell" || it.name == "workspace_shell_list" }) {
                    appendLine()
                    append(BACKGROUND_TASK_RULE)
                }

                // 这一轮是插话之后接着做：提醒它别从头重来
                if (turn.interruptedByUser) {
                    appendLine()
                    append(INTERJECTION_HINT)
                }

                // 工作区与子代理的硬规则追加在用户提示之后，不覆盖用户自己的设置
                appendLine()
                append(APK_STAGING_GUIDE)
                if (!turn.isSubAgent && turn.tools.any { it.name == "spawn_subagent" }) {
                    appendLine()
                    append(SUB_AGENT_GUIDE)
                }

                // 记忆
                if (assistant.enableMemory) {
                    appendLine()
                    append(buildMemoryPrompt(turn.memories))
                }
                // 工具prompt
                turn.tools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(turn.model, messages))
                }
            }
            if (system.isNotBlank()) {
                add(UIMessage.system(prompt = system).copy(isSynthetic = true))
            }
            addAll(messages.limitContext(assistant.contextMessageLimit).withContinuationHint())
        }.transforms(
            transformers = inputTransformers,
            context = context,
            model = turn.model,
            assistant = assistant,
            settings = turn.settings,
            processingStatus = processingStatus,
            workspaceCwd = turn.workspaceCwd,
        ).expandNotices()
        val params = TextGenerationParams(
            model = turn.model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            tools = turn.tools,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(turn.model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(turn.model.customBodies)
            },
            sessionId = turn.conversationId.toString(),
        )
        return StepRequest(requestMessages, params)
    }
}

private const val CONTINUATION_HINT =
    "The conversation history before this point was replaced by the summary above. " +
        "If a task was in progress, continue it from where it left off: do not reply to the summary itself, " +
        "and do not ask the user to repeat anything."

/**
 * 检查点后面不是用户消息时（一轮中途压缩，后面直接是助手的回复或什么都没有），告诉模型接着干活，
 * 否则它会把摘要当成用户发来的内容去回应。
 *
 * 按"后面不是用户消息"而不是"在末尾"判断：这一轮之后的请求里检查点仍然带着这段话，前缀不变，不影响提示词缓存。
 */
internal fun List<UIMessage>.withContinuationHint(): List<UIMessage> {
    val index = indexOfLast { it.isContextCheckpoint }
    if (index < 0 || getOrNull(index + 1)?.role == MessageRole.USER) return this
    val checkpoint = this[index]
    return toMutableList().also {
        it[index] = checkpoint.copy(parts = checkpoint.parts + UIMessagePart.Text(CONTINUATION_HINT))
    }
}

/**
 * 取出压缩请求回复里的摘要正文。
 *
 * 指令要求不调用工具，模型仍可能发起调用。这时附带的文本只是"我先看看文件"之类的说明，
 * 当成摘要保存会让之后的请求丢掉全部历史，所以返回 null 交给调用方报错。
 * 压缩请求不经过输出转换器，正文开头的 <think> 思考内容也要在这里剥掉，否则会存进摘要。
 */
internal fun UIMessage.compressionSummaryOrNull(): String? {
    if (getTools().isNotEmpty()) return null
    return listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
        .toText()
        .trim()
}

/**
 * 输出转换只处理这一步新生成的 part：之前步骤的内容已经处理过，再处理一遍会让正则这类改写叠加，
 * 也能让每一步开头的 <think> 都被识别出来。
 */
internal suspend fun UIMessage.transformNewParts(
    newPartsFrom: Int,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): UIMessage {
    val transformed = transform(listOf(copy(parts = parts.drop(newPartsFrom)))).single()
    return transformed.copy(parts = parts.take(newPartsFrom) + transformed.parts)
}

/** 标题、建议、记忆整理这类后台请求的参数：只带模型自己的自定义请求头和请求体 */
internal fun backgroundTextGenerationParams(
    model: Model,
    sessionId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = sessionId.toString(),
)

internal fun Settings.retryPolicy() =
    if (networkSetting.enableAutoRetry) RetryPolicy.NETWORK else RetryPolicy.NONE

/**
 * 工作区里 APK 目录的约定。
 *
 * 这个目录每次启动都会被清空，所以模型不能把它当项目目录用；
 * 要改包必须先建项目目录并复制过去，否则改动会随清理一起消失。
 */
private const val APK_STAGING_GUIDE = """
工作区约定：
- 工作区根目录下的「APK」文件夹只放用户临时传给你的安装包。应用每次启动都会清空这个文件夹，里面的东西不会保留。
- 要分析或修改这些安装包，先在工作区里新建一个项目文件夹（例如 `<包名>-项目`），把 APK 复制过去再动手。
- 不要在 APK 文件夹里直接改文件，也不要把自己的产物写进去。
"""

/**
 * 子代理开启时追加到系统提示。
 *
 * 只靠工具名和工具描述，模型几乎不会主动派活；这里把「派出去之后怎么用」写成操作细节。
 * 「什么时候该派」只放在开头那段 [SUB_AGENT_URGENT] 里，两处都写一遍会让模型把
 * 「必须派」当成死命令反复自问，长对话里尤其容易越绕越远。
 */
private const val SUB_AGENT_GUIDE = """
子代理的操作细节：
- 子代理从空上下文开始，看不到这段对话。任务里必须写清目标、限制、以及你要它交回什么（结论、路径、数字）。
- 派出去之后不要轮询等它。它跑完会把回复作为通知送到会话里，你下一轮接着做就行。
- 写代码的活派出去之后必须验收：只派了一个子代理就你自己读一遍再审；派了多个就用 spawn_reviewer 派独立审核员复核，它只读只评。
- 子代理如果回「要我开跑就说一声」「需要我开始吗」这类话，必须用 send_subagent_message 回一句「开始执行，别再确认」，不要直接关掉它。
  关掉一个还能干活的子代理等于把活白扔了。
- 确认它真的没进展（连续两轮只列计划、不调用任何工具），才调用 close_subagent 关掉。
- 拿到需要的东西后立刻调用 close_subagent 关掉。不关会一直占用额度，系统每轮结束都会提醒你，直到你关掉为止。
"""


/** 放在系统提示最前面的短提醒，只讲「什么时候该派」，怎么派见 [SUB_AGENT_GUIDE] */
private const val SUB_AGENT_URGENT = """
【子代理】子代理有完整的读写和命令能力，能独立交付。要读 3 个以上文件、要探索一块还不熟的代码、
要跑的命令输出可能超过 200 行，或者手上有一个边界清晰的子任务（新文件/模块、照现有实现复刻、
补测试、修隔离的 bug），就派给它，不要自己从头做。派了多个就按分工验收：只派一个自己读一遍再审，
派了多个用 spawn_reviewer 派独立审核员复核。

不要派：需要和你正在改的同一批文件保持一致的多点修改、需要你拍板的架构决策。
"""

/** 凭据安全：放在系统提示里，防止模型把 token 写进会被看见的地方 */
private const val SECRET_HYGIENE_RULE = """
凭据安全（硬规则）：
- 永远不要把 token、密码、密钥写进 git remote URL、命令行参数、代码、日志或配置文件。
- 需要认证时，从环境变量或权限受控的本地文件读取，不要在输出里回显它的值。
- 看到仓库配置、脚本或日志里出现明文凭据，先提示用户轮换，再继续手上的事。
"""

/**
 * 后台命令的纪律。
 *
 * 光靠工具描述模型会忘：发完命令就当作这一轮结束了，等通知却不检查任务状态。
 * 这里把「发之前要估时间、收尾前要核查」写成硬规则。
 */
private const val BACKGROUND_TASK_RULE = """
后台任务（硬规则）：
- 每条 workspace_shell 命令都必须给 expect_seconds：你估它要跑多久。估短了会被叫醒检查，估长了卡住也发现不了。
- 命令是后台跑的，发出去只拿到任务 id，不会等它结束。不要发完就当作已完成。
- 收尾之前（准备回一句「做完了」之前）必须用 workspace_shell_list 核查：还有命令在跑就不能说完成，要么等，要么说明还在跑什么。
- 收到结束后台命令的提醒，先用 workspace_shell_output 读结果再决定下一步。
- 任务卡住时不要干等：用 workspace_shell_kill 停掉，换个命令重试。
"""

/**
 * 用户插话之后的续做提示。
 *
 * 插话会让这一轮在步骤边界让出，回复被切成两段，模型看到自己「说到一半就停了」，
 * 容易从头再来一遍：重复已经做过的读取和命令，把已经改好的东西又改回去。
 * 这段提示只在这一轮出现，讲清楚上一段是中途停下的、接着做。
 */
private const val INTERJECTION_HINT = """
【接着做】上一条回复是被用户插话打断的，停下时任务还没做完（工具和后台任务都已经跑完，结论还没给）。
- 先把用户插进来的这句话处理掉。
- 然后接着把原来的任务做完：不要从头重来，不要重复已经做过的读取、命令和修改。
- 已经拿到的结果以对话历史里的工具输出为准，不要再查一遍。
"""

/** 追加在子代理系统提示末尾：说明它此刻的身份与权限边界 */
private const val SUB_AGENT_EXECUTOR_RULE = """
你现在是子代理，被主助手派出来做事。

- 你收到的消息就是任务指令，按你原本的规则处理即可，该确认就确认——主助手会回应你，它在你这边扮演用户的角色。
- 你没有派子代理的权限：不要尝试调用 spawn_subagent。
- 做完必须用文字交回结果：结论、文件路径、数字。只留工具调用不算交付。
- 如果确实做不了，明确写清卡在哪、缺什么，不要沉默。
"""
