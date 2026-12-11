package me.rerere.rikkahub.data.ai.subagent

import kotlinx.serialization.Serializable

/** 子代理执行过的一次工具调用：调了什么、参数是什么、拿到什么 */
@Serializable
data class SubAgentTraceStep(
    /** 模型给的调用 id，用来去重：整条消息会反复推过来，同一步不能记两次 */
    val toolCallId: String,
    val toolName: String,
    val arguments: String,
    val result: String,
)

/**
 * 一次子代理任务的完整轨迹。
 *
 * [error] 和 [cancelled] 分开记：前者是跑失败了，后者是被主动停掉，
 * 主代理需要能看到区别，否则会对着一个被取消的任务反复重试。
 */
@Serializable
data class SubAgentTraceTurn(
    val agentName: String,
    val task: String,
    /** 最终交回的文字；失败或取消时可能为空，此时必须看 [error] / [cancelled] */
    val output: String,
    val model: String,
    val readOnly: Boolean,
    val steps: List<SubAgentTraceStep> = emptyList(),
    val cancelled: Boolean = false,
    val error: String? = null,
    val elapsedMs: Long = 0,
)

/** 任务状态：调度器据此判断依赖它的任务能不能开始 */
enum class SubAgentTaskState {
    QUEUED,
    RUNNING,
    DONE,
    FAILED,
    CANCELLED,
}
