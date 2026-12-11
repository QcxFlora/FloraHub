package me.rerere.rikkahub.data.ai.subagent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * 主代理用来管理子代理的工具。
 *
 * 设计来源：清水 1.4.5 的 SubAgentToolsKt，首版取其中四个：
 * create_sub_agent / list_subagents / delete_sub_agent / dispatch_subagents。
 * 清水的 discuss_subagents、group_post、request_capability 是协作增强项，等主链路跑通再接。
 *
 * 子代理拿不到这一组工具（调用方不注入），所以不能再往下套一层。
 */
fun createSubAgentTools(
    conversationId: Uuid,
    teamRun: SubAgentTeamRun,
    /** 由调用方解析模型、工具和系统提示；工具层不猜配置 */
    buildPrepared: suspend (SubAgent) -> PreparedRun,
): List<Tool> = listOf(
    createSubAgentTool(conversationId),
    listSubAgentsTool(conversationId),
    deleteSubAgentTool(conversationId),
    dispatchSubAgentsTool(conversationId, teamRun, buildPrepared),
)

private fun createSubAgentTool(conversationId: Uuid): Tool = Tool(
    name = "create_sub_agent",
    description = """
        定义一个子代理。定义只存在于当前对话，不落库、不进会话列表。
        用 dispatch_subagents 按名字派活。同名会覆盖旧定义。
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "唯一名字，dispatch 时用它指定谁干活")
                })
                put("description", buildJsonObject {
                    put("type", "string")
                    put("description", "一句话职责，会写进主代理的工具描述")
                })
                put("system_prompt", buildJsonObject {
                    put("type", "string")
                    put("description", "子代理自己的系统提示；不填则继承主代理")
                })
                put("read_only", buildJsonObject {
                    put("type", "boolean")
                    put("description", "只读代理：不给写文件、执行命令的工具，适合纯调研")
                })
            },
            required = listOf("name", "description"),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val name = obj.text("name")
        require(name.isNotBlank()) { "create_sub_agent 需要 name，不能是空串" }
        val description = obj.text("description")
        require(description.isNotBlank()) { "子代理「$name」需要 description：不写清职责，主代理派活时会派错人" }

        val agent = SubAgent(
            name = name,
            description = description,
            systemPrompt = obj.text("system_prompt"),
            readOnly = obj["read_only"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false,
        )
        when (DynamicSubAgentStore.put(conversationId, agent)) {
            null -> throw IllegalStateException(
                "这个对话已经定义了 ${DynamicSubAgentStore.MAX_AGENTS_PER_CONVERSATION} 个子代理，" +
                    "先用 delete_sub_agent 删掉不用的，或复用已有定义"
            )
            true -> listOf(UIMessagePart.Text("已定义子代理「$name」"))
            false -> listOf(UIMessagePart.Text("已更新子代理「$name」的定义"))
        }
    },
)

private fun listSubAgentsTool(conversationId: Uuid): Tool = Tool(
    name = "list_subagents",
    description = "列出当前对话已定义的子代理（名字、职责、是否只读）",
    execute = {
        val agents = DynamicSubAgentStore.list(conversationId)
        if (agents.isEmpty()) {
            listOf(UIMessagePart.Text("当前对话还没有定义子代理。用 create_sub_agent 定义，再用 dispatch_subagents 派活。"))
        } else {
            val text = buildString {
                appendLine("当前对话的子代理（${agents.size}/${DynamicSubAgentStore.MAX_AGENTS_PER_CONVERSATION}）：")
                agents.forEach { agent ->
                    append("- ${agent.name}：${agent.description}")
                    if (agent.readOnly) append("（只读）")
                    appendLine()
                }
            }
            listOf(UIMessagePart.Text(text.trimEnd()))
        }
    },
)

private fun deleteSubAgentTool(conversationId: Uuid): Tool = Tool(
    name = "delete_sub_agent",
    description = "删掉一个子代理定义，释放名额",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "要删掉的子代理名字")
                })
            },
            required = listOf("name"),
        )
    },
    execute = { args ->
        val name = args.jsonObject.text("name")
        require(name.isNotBlank()) { "delete_sub_agent 需要 name" }
        if (DynamicSubAgentStore.remove(conversationId, name)) {
            listOf(UIMessagePart.Text("已删除子代理「$name」"))
        } else {
            listOf(UIMessagePart.Text("当前对话没有叫「$name」的子代理，没有可删的"))
        }
    },
)

private fun dispatchSubAgentsTool(
    conversationId: Uuid,
    teamRun: SubAgentTeamRun,
    buildPrepared: suspend (SubAgent) -> PreparedRun,
): Tool = Tool(
    name = "dispatch_subagents",
    description = """
        把一批任务派给已经定义的子代理并发执行，按 depends_on 排依赖。
        子代理从空上下文开始，看不到这段对话——任务里必须写清目标、限制、要交回什么。
        返回每个任务的状态和结果。
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("tasks", buildJsonObject {
                    put("type", "array")
                    put("description", "要派的任务，可以一次派多个并发跑")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("id", buildJsonObject {
                                put("type", "string")
                                put("description", "批内唯一 id，别的任务用 depends_on 引用它")
                            })
                            put("agent", buildJsonObject {
                                put("type", "string")
                                put("description", "用哪个子代理，必须是已经定义过的名字")
                            })
                            put("task", buildJsonObject {
                                put("type", "string")
                                put("description", "交给它做的具体任务")
                            })
                            put("title", buildJsonObject {
                                put("type", "string")
                                put("description", "给人看的短标题")
                            })
                            put("depends_on", buildJsonObject {
                                put("type", "array")
                                put("items", buildJsonObject { put("type", "string") })
                                put("description", "这些任务都成功后，本任务才开始")
                            })
                        })
                        put("required", buildJsonObject {
                            put("type", "array")
                            put("items", buildJsonObject { put("type", "string") })
                        })
                    })
                })
            },
            required = listOf("tasks"),
        )
    },
    execute = { args ->
        val tasks = args.jsonObject["tasks"]?.jsonArray
            ?: throw IllegalArgumentException("dispatch_subagents 需要 tasks 数组")
        require(tasks.isNotEmpty()) { "tasks 是空的，没有要派的任务" }
        val requests = tasks.mapIndexed { index, element -> element.toTaskRequest(index) }

        // 定义不存在就别让它跑到 Runner 里才炸，这里先给一条能看懂的错误
        requests.forEach { req ->
            requireNotNull(DynamicSubAgentStore.find(conversationId, req.agent)) {
                "任务 ${req.id} 指定的子代理「${req.agent}」还没定义。" +
                    "先用 create_sub_agent 定义，或者用 list_subagents 看有哪些可用的"
            }
        }

        val results = teamRun.run(requests, prepare = { request ->
            // 前面已经校验过每个 agent 都存在，这里再取一次是为了拿到定义本身
            val agent = requireNotNull(DynamicSubAgentStore.find(conversationId, request.agent)) {
                "任务 ${request.id} 指定的子代理「${request.agent}」在执行前被删掉了"
            }
            buildPrepared(agent)
        })
        listOf(UIMessagePart.Text(formatResults(results)))
    },
)

private fun kotlinx.serialization.json.JsonElement.toTaskRequest(index: Int): TeamTaskRequest {
    val obj = jsonObject
    val id = obj.text("id").ifBlank { "task-${index + 1}" }
    val agent = obj.text("agent")
    require(agent.isNotBlank()) { "任务 $id 缺少 agent" }
    val task = obj.text("task")
    require(task.isNotBlank()) { "任务 $id 缺少 task" }
    return TeamTaskRequest(
        id = id,
        agent = agent,
        task = task,
        title = obj.text("title").ifBlank { task.take(30) },
        dependsOn = obj["depends_on"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
    )
}

private fun formatResults(results: List<TeamTaskResult>): String = buildString {
    val done = results.count { it.state == SubAgentTaskState.DONE }
    appendLine("子代理任务：${results.size} 个，成功 $done 个。")
    results.forEach { result ->
        appendLine()
        appendLine("【${result.request.title}】（${result.request.agent}）${result.state}")
        if (result.error != null) {
            appendLine("失败原因：${result.error}")
        }
        val trace = result.trace
        if (trace != null) {
            if (trace.steps.isNotEmpty()) {
                appendLine("用了 ${trace.steps.size} 次工具：${trace.steps.joinToString("、") { it.toolName }}")
            }
            append(trace.output.ifBlank { "(没有正文输出)" })
        }
    }
}

/** 取字符串字段；字段不存在时给空串，调用方据此决定是不是必需项 */
private fun JsonObject.text(key: String): String =
    this[key]?.jsonPrimitive?.content?.trim().orEmpty()
