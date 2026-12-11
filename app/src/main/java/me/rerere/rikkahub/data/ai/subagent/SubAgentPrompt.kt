package me.rerere.rikkahub.data.ai.subagent

import me.rerere.ai.core.Tool

/** 只读子代理不能用的工具：能写文件或执行任意命令的都算 */
private val WRITE_TOOL_NAMES = setOf(
    "workspace_write_file",
    "workspace_edit_file",
    "workspace_shell",
)

/**
 * 子代理的系统提示。
 *
 * 只写「它此刻是谁、能做什么、必须交回什么」。主代理的规范（编码纪律、凭据纪律等）
 * 由调用方拼在前面，这里不重复——两处都写会让模型把它们当成两份互相冲突的指令。
 */
internal fun buildSubAgentSystemPrompt(agent: SubAgent): String = buildString {
    appendLine("【子代理】你是「${agent.name}」，被主助手派出来做事。")
    appendLine()
    appendLine("职责：${agent.description}")
    if (agent.systemPrompt.isNotBlank()) {
        appendLine()
        append(agent.systemPrompt)
    }
    appendLine()
    appendLine("规则：")
    appendLine("- 你收到的消息就是任务指令，按你自己的判断直接执行，不要反问我「要不要开始」。")
    appendLine("- 你看不到主对话的历史，任务里没写的信息就是没有，缺什么要明确说出来。")
    appendLine("- 做完必须用文字交回结果：结论、文件路径、关键数字。只留工具调用不算交付。")
    appendLine("- 做不了就写清卡在哪、缺什么，不要沉默，也不要编一个看起来合理的答案。")
    if (agent.readOnly) {
        appendLine("- 你是只读代理：不能写文件、不能执行命令，只能读和查。")
    }
}

/**
 * 按代理权限过滤工具。
 *
 * 只读代理拿不到写操作工具；子代理也永远拿不到子代理管理工具（调用方不会把
 * create_sub_agent 之类传进来），否则会无限套娃。
 */
internal fun List<Tool>.forAgent(agent: SubAgent): List<Tool> {
    if (!agent.readOnly) return this
    return filterNot { it.name in WRITE_TOOL_NAMES }
}
