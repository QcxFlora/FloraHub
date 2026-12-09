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
    // 让模型能看见它此刻在跑什么，而不是只看到一个 running 标签
    currentActivity?.let { put("currentActivity", it) }
    if (includeReply) lastReply?.let { put("lastReply", it) }
}

/**
 * 主助手用来拉起、查看和管理子代理的工具。
 *
 * 只有主会话会拿到这一组；子代理会话的对话里不会再出现这些工具，所以不能再往下套一层。
 * 子代理执行时不阻塞主对话：spawn 立刻返回，结束时主会话会收到通知。
 */

/** 子代理的使用规则，只挂在 spawn_subagent 上，避免三个工具各说一遍 */
private val SUB_AGENT_SYSTEM_PROMPT = """
子代理使用说明：

spawn_subagent 立刻返回，子代理在后台跑。它跑完后，回复会作为通知送到这个会话，
你在下一轮就能看到，然后接着往下做。不要为了等回复去轮询。

如果它回来的只是计划、待办或反问，用 send_subagent_message 继续下命令，
例如「不要列计划，直接执行，改完把 diff 贴出来」。这条也是投递即返回。

子代理看不到这段对话。任务里必须写清：目标、限制、相关路径、要它交回什么。
写得含糊它就会只给个计划。

结束时必须用文字交回结果：结论、路径、数字。
不要只留一串工具调用就结束——那样调用方拿到的是空白，等于白跑一趟。
如果查了半天没查到，也要明确写「没找到，因为……」，不要沉默。
不再需要时调用 close_subagent 关掉，不关会被每轮提醒。
""".trimIndent()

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
            - It returns immediately; the sub-agent keeps running in the background.
            - When it finishes, its reply arrives here as a notice, and you can continue from there.
            - Do not poll in a loop. Continue with other work, or just wait for the notice.
            - Call close_subagent when you no longer need it.
            - The user sees each sub-agent folded under this conversation.

            Sub-agents cannot start further sub-agents. You can start several at once (one call each) and
            tell the user what each one is doing.
        """.trimIndent(),
        systemPrompt = { _, _ -> SUB_AGENT_SYSTEM_PROMPT },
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
            // 异步：这里只有会话 id，子代理的结果稍后以通知形式送达
            listOf(UIMessagePart.Text(summary.toJson(includeReply = false).toString()))
        },
    ),
    Tool(
        name = "spawn_reviewer",
        description = """
            Spawn a reviewer sub-agent to audit code written by another sub-agent.

            Use it only when more than one sub-agent worked on the task; if a single sub-agent
            did the work, review its output yourself instead.

            The reviewer only reads and reports: it returns a problem list and never edits files.
            Pass the files or the change to inspect, and optionally what to focus on.
        """.trimIndent(),
        systemPrompt = { _, _ -> SUB_AGENT_SYSTEM_PROMPT },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("target", buildJsonObject {
                        put("type", "string")
                        put("description", "What to review: file paths, the module, or the change")
                    })
                    put("focus", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional: what to look at specifically, e.g. error handling or concurrency")
                    })
                },
                required = listOf("target"),
            )
        },
        execute = {
            val params = it.jsonObject
            val target = params.string("target") ?: error("target is required")
            val summary = host.spawnReviewer(target, params.string("focus"))
            listOf(UIMessagePart.Text(summary.toJson(includeReply = false).toString()))
        },
    ),
    Tool(
        name = "list_subagents",
        description = """
            List the sub-agents you started from this conversation, newest first.

            Each entry has `running`, `lastReply`, and `currentActivity` — what it is executing
            right now. Use this whenever you are unsure whether a sub-agent is still working:
            check it instead of closing the sub-agent. Closing something you cannot see working
            is how finished work gets thrown away.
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
                    // 等子代理回完这一轮，把它的回复原样交回给模型
                    val reply = host.sendMessage(id, message)
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("conversationId", raw)
                        put("reply", reply)
                    }.toString()))
                }
            }
        },
    ),
        Tool(
            name = "close_subagent",
            description = """
                Close a sub-agent and free it. Call this as soon as you have what you needed from it.
                Do not leave sub-agents open: each one holds a conversation and keeps costing tokens.
                Closing stops any running generation and deletes the conversation.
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
            execute = { args ->
                val raw = args.string("conversationId")
                val id = raw?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                if (id == null) {
                    listOf(UIMessagePart.Text("Invalid conversationId: $raw"))
                } else {
                    host.close(id)
                    listOf(UIMessagePart.Text("""{"closed":"$raw"}"""))
                }
            },
        ),
)

private fun kotlinx.serialization.json.JsonElement.string(key: String): String? =
    jsonObject[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
