package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

private fun SubAgentSummary.toJson(includeReply: Boolean = true) = buildJsonObject {
    put("conversationId", id.toString())
    put("title", title)
    put("status", if (running) "running" else "finished")
    if (includeReply) lastReply?.let { put("lastReply", it) }
}

/**
 * 主助手用来拉起、查看和管理子代理的工具。
 *
 * 只有主会话会拿到这一组；子代理会话的对话里不会再出现这些工具，所以不能再往下套一层。
 * 子代理执行时不阻塞主对话：spawn 立刻返回，结束时主会话会收到通知。
 */
fun createSubAgentTools(host: SubAgentHost): List<Tool> = listOf(
    Tool(
        name = "spawn_subagent",
        description = """
            Start a sub-agent: a separate conversation with its own context, tools and workspace access,
            running the same assistant configuration as you. The sub-agent works on one task in parallel
            while you keep talking to the user; you do NOT have to wait for it.

            When to use it:
            - The task is big enough to split: several independent pieces of research, file edits or checks.
            - The work is long (builds, large code searches, multi-file refactors) and the user may want to
              keep chatting in the meantime.
            - You want a "second pair of hands" that works from a clean context.

            When NOT to use it:
            - The task is short or you need its result to continue in the very next step: just do it yourself.
            - The user asked for a single quick answer.

            How to write the task:
            The sub-agent cannot see this conversation. Give it everything it needs in the task text:
            background, the exact goal, constraints, relevant file paths or ids, and the expected output
            format. State plainly what "done" looks like and what it must NOT do.

            What happens next:
            - You get a conversationId back immediately; the sub-agent is already running.
            - When it finishes, a notice with its final reply is delivered to this conversation, so do not
              poll it in a loop. Use list_subagents or read_subagent only if the user asks about progress.
            - The user sees each sub-agent folded under this conversation.

            Sub-agents cannot start further sub-agents. You can start several at once (one call each) and
            tell the user what each one is doing.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("task", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Complete, self-contained instructions for the sub-agent. It cannot see this " +
                                "conversation, so include background, goal, constraints, paths/ids and the " +
                                "expected output format."
                        )
                    })
                    put("title", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Short title shown in the user's conversation list, e.g. '调研 A 库的 API'. " +
                                "Keep it under 20 characters."
                        )
                    })
                },
                required = listOf("task"),
            )
        },
        execute = {
            val params = it.jsonObject
            val task = params.string("task") ?: error("task is required")
            val title = params.string("title").orEmpty()
            val summary = host.spawn(task, title)
            listOf(UIMessagePart.Text(summary.toJson(includeReply = false).toString()))
        },
    ),
    Tool(
        name = "list_subagents",
        description = """
            List the sub-agents you started from this conversation, newest first, with their status
            (running / finished) and a short preview of the latest reply. Use it when the user asks
            "what are the sub-agents doing" or before starting a duplicate task. Do not poll it in a loop.
        """.trimIndent(),
        parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
        execute = {
            val payload = buildJsonArray {
                host.list().forEach { add(it.toJson()) }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    ),
    Tool(
        name = "read_subagent",
        description = """
            Read the latest reply of one sub-agent in full. Use it when the user asks for details or when
            you need the complete result instead of the preview from the finish notice.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("conversationId", buildJsonObject {
                        put("type", "string")
                        put("description", "Id returned by spawn_subagent or list_subagents")
                    })
                },
                required = listOf("conversationId"),
            )
        },
        execute = {
            val raw = it.jsonObject.string("conversationId") ?: error("conversationId is required")
            val id = runCatching { Uuid.parse(raw) }.getOrNull()
            when {
                id == null -> listOf(UIMessagePart.Text("Invalid conversationId: $raw"))
                else -> host.read(id)?.let { summary ->
                    listOf(UIMessagePart.Text(summary.toJson().toString()))
                } ?: listOf(UIMessagePart.Text("No sub-agent with id $raw in this conversation."))
            }
        },
    ),
    Tool(
        name = "send_subagent_message",
        description = """
            Send an extra instruction or follow-up question to a sub-agent. If it is still running it sees
            the message at the next step and adjusts; if it already finished, it starts a new turn with the
            message. Use it to steer work without starting another sub-agent.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("conversationId", buildJsonObject {
                        put("type", "string")
                        put("description", "Id returned by spawn_subagent or list_subagents")
                    })
                    put("message", buildJsonObject {
                        put("type", "string")
                        put("description", "What to tell or ask the sub-agent, written so it stands alone")
                    })
                },
                required = listOf("conversationId", "message"),
            )
        },
        execute = {
            val params = it.jsonObject
            val raw = params.string("conversationId") ?: error("conversationId is required")
            val message = params.string("message") ?: error("message is required")
            val id = runCatching { Uuid.parse(raw) }.getOrNull()
            when {
                id == null -> listOf(UIMessagePart.Text("Invalid conversationId: $raw"))
                host.read(id) == null ->
                    listOf(UIMessagePart.Text("No sub-agent with id $raw in this conversation."))
                else -> {
                    host.sendMessage(id, message)
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("conversationId", raw)
                        put("status", "sent")
                    }.toString()))
                }
            }
        },
    ),
)

private fun kotlinx.serialization.json.JsonElement.string(key: String): String? =
    jsonObject[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
