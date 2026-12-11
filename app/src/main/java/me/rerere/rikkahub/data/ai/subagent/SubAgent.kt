package me.rerere.rikkahub.data.ai.subagent

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/**
 * 一个可配置的子代理定义。
 *
 * 和旧版「子代理 = 一个会话」不同，这里只是一份配置：名字、职责、系统提示、模型、能用哪些工具。
 * 真正跑起来的是 [DynamicSubAgentStore] 里的内存实例，不落库、不进会话列表。
 *
 * 设计来源：清水 1.4.5 的 SubAgent 模型（name/description/systemPrompt/modelId/readOnly/builtin/toolNames）。
 */
@Serializable
data class SubAgent(
    val id: Uuid = Uuid.random(),
    /** 唯一名字。dispatch 时用它指定谁干活；同一会话内重名会覆盖旧定义 */
    val name: String,
    /** 一句话职责。会写进主代理的工具描述，让它知道什么时候该派给谁 */
    val description: String,
    /** 子代理自己的系统提示；为空时继承主代理的 */
    val systemPrompt: String = "",
    /** 用哪个模型；为空时跟随主代理 */
    val modelId: Uuid? = null,
    /** 只读代理：不给写文件、执行命令这类工具，适合纯调研 */
    val readOnly: Boolean = false,
    /** 内置代理不允许删除，方便引导主代理「先定义再派活」 */
    val builtin: Boolean = false,
    /** 额外允许的工具名；空表示继承主代理的全部工具 */
    val toolNames: List<String> = emptyList(),
)
