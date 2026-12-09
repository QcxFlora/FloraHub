package me.rerere.rikkahub.data.ai.tools

import kotlin.uuid.Uuid

/** 一个对话同时能跑多少个子代理（会话没设置上限时用这个） */
const val DEFAULT_MAX_SUB_AGENTS = 3

/** 子代理会话的摘要，工具和界面共用的只读视图 */
data class SubAgentSummary(
    val id: Uuid,
    val title: String,
    /** 是否还在执行 */
    val running: Boolean,
    /** 最近一条助手回复的纯文本；还没回复时为空 */
    val lastReply: String?,
    /** 正在执行的工具调用，例如「正在执行 read_file」；空闲时为空 */
    val currentActivity: String? = null,
)

/**
 * 主助手拉起子代理的入口。由 ChatService 实现；工具只依赖这个接口，避免
 * ChatToolFactory → ChatService 的循环依赖。
 */
interface SubAgentHost {
    /**
     * 新开一个子代理会话并立刻把 [task] 交给它，返回时子代理已经在执行。
     * 子代理继承主助手的能力和工具，但不能再拉起下一级子代理。
     */
    suspend fun spawn(task: String, title: String): SubAgentSummary

    /**
     * 派一个审核员子代理去审代码。
     *
     * 和 [spawn] 分开：审核员只读只评，交回问题清单，不改文件。
     * 多个子代理协作时用它做第三方复查。
     */
    suspend fun spawnReviewer(target: String, focus: String?): SubAgentSummary

    /** 当前主会话拉起的全部子代理，按创建时间排序 */
    suspend fun list(): List<SubAgentSummary>

    /** 读取一个子代理；不是当前主会话的子代理时返回 null */
    suspend fun read(id: Uuid): SubAgentSummary?

    /**
     * 关闭一个子代理：先停掉它正在跑的生成，再删掉会话。
     *
     * 交付完就要关，否则它会一直挂在会话表里占用额度。
     */
    suspend fun close(id: Uuid)

    /**
     * 给子代理发一条消息，不等它回复。
     *
     * 阻塞式工具调用会把整个对话卡住（用户发消息时还会把工具一起取消），
     * 所以这里只负责投递；子代理的回复会作为通知送到主会话。
     */
    suspend fun sendMessage(id: Uuid, message: String): String
}
