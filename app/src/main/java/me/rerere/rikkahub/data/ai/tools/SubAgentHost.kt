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
     * 给子代理发一条消息并等它回复。
     *
     * 和用户在主对话里发消息一样：子代理跑一轮，回复文本直接返回给调用方。
     * 如果它正在执行，先等当前这一轮结束再发，避免两条消息抢同一轮。
     */
    suspend fun sendMessage(id: Uuid, message: String): String
}
