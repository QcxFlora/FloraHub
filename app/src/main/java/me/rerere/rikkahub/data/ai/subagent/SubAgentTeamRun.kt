package me.rerere.rikkahub.data.ai.subagent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** 一次派发单元。设计来源：清水 1.4.5 的 TeamTaskRequest */
data class TeamTaskRequest(
    /** 批内唯一 id，别的任务用 [dependsOn] 引用它 */
    val id: String,
    /** 用哪个代理干活，对应 [DynamicSubAgentStore] 里的名字 */
    val agent: String,
    /** 交给它做的具体任务 */
    val task: String,
    /** 给人看的短标题 */
    val title: String,
    /** 这些任务都成功后才能开始；空表示立刻开始 */
    val dependsOn: List<String> = emptyList(),
)

/** 一个任务跑完的结果。[error] 只在 [state] 不是 DONE 时有值 */
data class TeamTaskResult(
    val request: TeamTaskRequest,
    val state: SubAgentTaskState,
    val trace: SubAgentTraceTurn? = null,
    val error: String? = null,
)

/** 调度器交给 Runner 之前，调用方已经解析好的执行参数 */
data class PreparedRun(
    val agent: SubAgent,
    val systemPrompt: String,
    val model: me.rerere.ai.provider.Model,
    val providerSetting: me.rerere.ai.provider.ProviderSetting,
    val tools: List<me.rerere.ai.core.Tool>,
)

/**
 * 并发跑一批子代理任务，按 [TeamTaskRequest.dependsOn] 排依赖。
 *
 * 和旧实现的区别：旧的是「派一个就跑一个、彼此不知道对方」，这里一次能派多个，
 * 后面的任务可以等前面的结果。
 *
 * 依赖失败时依赖者不再启动：让它带着半截上下文硬跑，只会产出一个看起来像结论的错答案。
 */
class SubAgentTeamRun(private val runner: SubAgentRunner) {

    suspend fun run(
        requests: List<TeamTaskRequest>,
        prepare: suspend (TeamTaskRequest) -> PreparedRun,
        onStateChange: (id: String, state: SubAgentTaskState) -> Unit = { _, _ -> },
    ): List<TeamTaskResult> = coroutineScope {
        require(requests.isNotEmpty()) { "没有要派的子代理任务" }
        val ids = requests.map { it.id }
        require(ids.size == ids.toSet().size) { "派发批次里有重复的任务 id：$ids" }
        requests.forEach { req ->
            req.dependsOn.forEach { dep ->
                require(dep in ids) { "任务 ${req.id} 依赖了不存在的任务 $dep" }
                require(dep != req.id) { "任务 ${req.id} 依赖了自己" }
            }
        }

        val deferreds = requests.associate { it.id to CompletableDeferred<TeamTaskResult>() }

        requests.forEach { req ->
            launch {
                // 先等依赖；任何一个依赖没成功，这个任务就不启动
                val blockers = req.dependsOn.mapNotNull { dep ->
                    val result = deferreds.getValue(dep).await()
                    if (result.state == SubAgentTaskState.DONE) null else "$dep(${result.state})"
                }
                if (blockers.isNotEmpty()) {
                    val failed = TeamTaskResult(
                        request = req,
                        state = SubAgentTaskState.FAILED,
                        error = "前置任务没有成功：${blockers.joinToString("、")}",
                    )
                    onStateChange(req.id, failed.state)
                    deferreds.getValue(req.id).complete(failed)
                    return@launch
                }

                onStateChange(req.id, SubAgentTaskState.RUNNING)
                val result = try {
                    val prepared = prepare(req)
                    val trace = runner.run(
                        agent = prepared.agent,
                        task = req.task,
                        systemPrompt = prepared.systemPrompt,
                        model = prepared.model,
                        providerSetting = prepared.providerSetting,
                        tools = prepared.tools,
                    )
                    TeamTaskResult(
                        request = req,
                        state = if (trace.error == null) SubAgentTaskState.DONE else SubAgentTaskState.FAILED,
                        trace = trace,
                        error = trace.error,
                    )
                } catch (e: CancellationException) {
                    deferreds.getValue(req.id).complete(
                        TeamTaskResult(req, SubAgentTaskState.CANCELLED, error = "被取消"),
                    )
                    throw e
                } catch (e: Exception) {
                    TeamTaskResult(
                        request = req,
                        state = SubAgentTaskState.FAILED,
                        error = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "子代理任务失败",
                    )
                }
                onStateChange(req.id, result.state)
                deferreds.getValue(req.id).complete(result)
            }
        }

        deferreds.values.map { it.await() }
    }
}
