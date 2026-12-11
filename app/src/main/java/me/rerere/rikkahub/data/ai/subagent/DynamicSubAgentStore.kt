package me.rerere.rikkahub.data.ai.subagent

import kotlin.uuid.Uuid

/**
 * 每个会话的动态代理定义，纯内存。
 *
 * 不落库的理由：代理是这一轮对话里现场定义出来的，进程重启就该清空。
 * 落库会让几天前的定义一直粘在新对话上，用户还删不掉，反而更难用。
 * 设计来源：清水 1.4.5 的 DynamicSubAgentStore（每会话最多 16 个，同名覆盖）。
 */
object DynamicSubAgentStore {

    /** 一个会话最多定义这么多。超了要明确拒绝，不能悄悄丢掉最后一个 */
    const val MAX_AGENTS_PER_CONVERSATION = 16

    private val agents = LinkedHashMap<Uuid, MutableList<SubAgent>>()

    fun list(conversationId: Uuid): List<SubAgent> =
        synchronized(agents) { agents[conversationId]?.toList().orEmpty() }

    fun find(conversationId: Uuid, name: String): SubAgent? =
        synchronized(agents) {
            agents[conversationId]?.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }

    /**
     * 放一个定义进去。
     *
     * 返回 false 表示同名覆盖了旧定义，返回 null 表示超过上限、放不进去。
     * 调用方拿到 null 必须告诉模型「满了，先删或用已有的」，不能当成功。
     */
    fun put(conversationId: Uuid, agent: SubAgent): Boolean? = synchronized(agents) {
        val bucket = agents.getOrPut(conversationId) { mutableListOf() }
        val index = bucket.indexOfFirst { it.name.equals(agent.name, ignoreCase = true) }
        if (index >= 0) {
            bucket[index] = agent
            return false
        }
        if (bucket.size >= MAX_AGENTS_PER_CONVERSATION) return null
        bucket.add(agent)
        true
    }

    fun remove(conversationId: Uuid, name: String): Boolean = synchronized(agents) {
        agents[conversationId]?.removeAll { it.name.equals(name, ignoreCase = true) } == true
    }

    fun clear(conversationId: Uuid) {
        synchronized(agents) { agents.remove(conversationId) }
    }
}
