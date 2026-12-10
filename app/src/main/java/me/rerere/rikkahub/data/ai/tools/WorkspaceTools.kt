package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.BackgroundShellTask
import me.rerere.rikkahub.service.MAX_EXPECT_MILLIS
import me.rerere.rikkahub.service.expectMillisOf
import me.rerere.rikkahub.service.formatSeconds
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceCapabilities
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import org.koin.java.KoinJavaComponent.getKoin
import java.io.ByteArrayOutputStream
import kotlin.uuid.Uuid
import me.rerere.rikkahub.service.BackgroundShellStatus

private const val MAX_READ_FILE_BYTES = 8L * 1024 * 1024

val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    "workspace_shell" to true,
)

/** 直接写文件的工具, 只在支持 [WorkspaceCapabilities.fileWriteTools] 的工作区提供 */
val WorkspaceFileWriteToolNames: Set<String> = setOf("workspace_write_file", "workspace_edit_file")

fun resolveWorkspaceToolApproval(name: String, overrides: Map<String, Boolean>): Boolean =
    overrides[name] ?: WorkspaceToolDefaultApprovals[name] ?: false

suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    conversationId: Uuid? = null,
    backgroundShellManager: BackgroundShellManager? = null,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    val layout = workspaceRepository.layout(workspaceId) ?: return emptyList()
    val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
    val approvalOverrides = workspace.toolApprovalOverrides()
    fun needsApproval(name: String) = resolveWorkspaceToolApproval(name, approvalOverrides)

    val shellCwd = cwd?.let(layout::relativeToWorkspace)
    // 命令只有后台这一种：没有会话或后端不支持后台命令时不提供 shell 工具，
    // 免得模型拿到一个每次调用都失败的壳
    val background = backgroundShellManager
        ?.takeIf { workspace.capabilities().backgroundShell }
        ?.let { manager -> conversationId?.let { BackgroundShell(manager, it) } }

    return buildList {
        add(createReadFileTool(workspaceId, layout, ::needsApproval, workspaceRepository))
        if (workspace.capabilities().fileWriteTools) {
            add(createWriteFileTool(workspaceId, layout, ::needsApproval, workspaceRepository))
            add(createEditFileTool(workspaceId, layout, ::needsApproval, workspaceRepository))
        }
        add(createShellTool(workspaceId, layout, ::needsApproval, workspaceRepository, shellCwd, background))
        if (background != null) {
            add(createShellListTool(background))
            add(createShellOutputTool(background))
            add(createShellKillTool(background))
        }
    }
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

private fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private fun createReadFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_read_file",
    description = """
        Read a file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs.
        Use ${layout.workspaceDir} for the workspace files area.
        Supports UTF-8 text files and image files (png, jpg, jpeg, gif, webp, bmp, svg, heic, heif, avif, ico).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
            },
            required = listOf("path"),
        )
    },
    needsApproval = { needsApproval("workspace_read_file") },
    execute = {
        val path = it.jsonObject.absolutePath("path")
        if (path.isImagePath()) {
            workspaceRepository.readImageInRootfs(workspaceId, path)
        } else {
            val text = workspaceRepository.readTextInRootfs(workspaceId, path)
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("path", path)
                        put("text", text)
                    }.toString()
                )
            )
        }
    },
)

private fun createWriteFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_write_file",
    description = """
        Write a UTF-8 text file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs.
        Use ${layout.workspaceDir} for the workspace files area.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "UTF-8 text content to write")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to overwrite an existing file. Defaults to true.")
                })
            },
            required = listOf("path", "text"),
        )
    },
    needsApproval = { needsApproval("workspace_write_file") || it.pathOutsideWritableRoots(layout, "path") },
    execute = {
        val params = it.jsonObject
        val path = params.absolutePath("path")
        val text = params.string("text") ?: error("text is required")
        val overwrite = params["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
        val entry = workspaceRepository.writeAbsoluteText(workspaceId, path, text, overwrite)
        listOf(UIMessagePart.Text(entry.toJson().toString()))
    },
)

private fun createEditFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_edit_file",
    description = """
        Edit a UTF-8 text file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs.
        Use ${layout.workspaceDir} for the workspace files area.
        Provide old_text and new_text. By default old_text must occur exactly once; set replace_all=true to replace every occurrence.
        If no exact match is found, whitespace-tolerant line matching is attempted automatically.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                put("old_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact text to replace")
                })
                put("new_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Replacement text")
                })
                put("replace_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to replace every occurrence. Defaults to false.")
                })
            },
            required = listOf("path", "old_text", "new_text"),
        )
    },
    needsApproval = { needsApproval("workspace_edit_file") || it.pathOutsideWritableRoots(layout, "path") },
    execute = {
        val params = it.jsonObject
        val path = params.absolutePath("path")
        val oldText = params.string("old_text") ?: error("old_text is required")
        val newText = params.string("new_text") ?: error("new_text is required")
        val replaceAll = params["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        require(oldText.isNotEmpty()) { "old_text must not be empty" }

        val original = workspaceRepository.readTextInRootfs(workspaceId, path)
        // 逐级尝试 exact -> line_trimmed -> block_anchor 替换器, 见 TextReplacers.kt
        val result = try {
            replaceText(original, oldText, newText, replaceAll)
        } catch (e: IllegalArgumentException) {
            error("${e.message} (path: $path)")
        }
        val entry = workspaceRepository.writeAbsoluteText(workspaceId, path, result.updated, overwrite = true)
        val diff = generateUnifiedDiff(original, result.updated, entry.path)
        listOf(
            UIMessagePart.Text(
                text = buildJsonObject {
                    put("path", entry.path)
                    put("replacements", result.replacements)
                    if (result.strategy != ExactReplacer.name) put("matchStrategy", result.strategy)
                    put("sizeBytes", entry.sizeBytes)
                    put("updatedAt", entry.updatedAt)
                }.toString(),
                // diff 存入 metadata 供 UI 渲染 diff view, 不会随工具结果发送给 API
                metadata = diff?.let { d -> DiffMetadata(diff = d).toMetadata() },
            )
        )
    },
)

private class BackgroundShell(val manager: BackgroundShellManager, val conversationId: Uuid)

private fun createShellTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String? = null,
    /** 支持后台命令时交给它；不支持就同步跑完把结果给出去，模型看到的是同一个工具 */
    background: BackgroundShell?,
) = Tool(
    name = "workspace_shell",
    description = buildString {
        append(
            "Run a shell command in the assistant's bound workspace. The workspace files area is mounted at ${layout.workspaceDir}. "
        )
        append("Use cwd for a path relative to the workspace files root. ")
        if (!defaultCwd.isNullOrBlank()) {
            append("Defaults to '$defaultCwd'. ")
        }
        append(
            "Give every command an expect_seconds: how long you expect it to take (0.3 to " +
                "${MAX_EXPECT_MILLIS / 1000}). The result tells you the command's `status`: " +
                "when it is `exited` the output and exit code are in the same result and you can carry on; " +
                "when it is still `running` you get a task id and the command keeps going after this turn ends, " +
                "and you are woken up by a notice when it finishes or when expect_seconds passes. " +
                "So never poll or sleep to wait. For a command that must not block you, pass 0.3: you are " +
                "pinged almost immediately, can confirm it started, and go on with other work while it runs. " +
                "While a task is running, read more of its output with workspace_shell_output, list your tasks " +
                "with workspace_shell_list, and stop one with workspace_shell_kill. " +
                "When you have nothing useful to do until a command finishes, end your turn: say what is still " +
                "running and that you will continue when it is done. " +
                "Give every command a short description so the task list stays readable."
        )
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Shell command to run")
                })
                put("description", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Clear, concise description of what this command does in active voice, usually 5-10 words, " +
                            "written in the user's language. It is shown to the user in place of the raw command."
                    )
                })
                put("cwd", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        if (!defaultCwd.isNullOrBlank()) {
                            "Working directory relative to the workspace files root. Defaults to '$defaultCwd'."
                        } else {
                            "Working directory relative to the workspace files root. Defaults to root."
                        }
                    )
                })
                put("expect_seconds", buildJsonObject {
                    put("type", "number")
                    put(
                        "description",
                        "Required. How long you expect this command to run before you want to be woken up to " +
                            "check on it, in seconds. Minimum 0.3, maximum " +
                            "${MAX_EXPECT_MILLIS / 1000}. When it elapses and the command is still running you " +
                            "get a notice asking you to look at it, so you never have to poll or wait. " +
                            "Use 0.3 for a command that must not block you: you are pinged right away, can " +
                            "confirm it started, and can go on with other work while it keeps running."
                    )
                })
            },
            required = listOf("command", "expect_seconds"),
        )
    },
    needsApproval = { needsApproval("workspace_shell") },
    // 只有把命令交给后台任务时才让出这一轮：同步执行的结果已经在手里，接着往下做就行
    yieldsTurn = background != null,
    execute = {
        val params = it.jsonObject
        val command = params.string("command") ?: error("command is required")
        val cwd = layout.relativeToWorkspace(params.string("cwd") ?: defaultCwd.orEmpty())
        val expectSeconds = params["expect_seconds"]?.jsonPrimitive?.doubleOrNull
            // 系统提示里偶尔会写成 expected_seconds，两种写法都认，别让一次拼写毁掉整条调用
            ?: params["expected_seconds"]?.jsonPrimitive?.doubleOrNull
            ?: error(
                "expect_seconds is required: how long you expect this command to run before you want to be " +
                    "woken up to check on it, in seconds (0.3 for a command that must not block you, " +
                    "maximum ${MAX_EXPECT_MILLIS / 1000})."
            )
        val expectMillis = expectMillisOf(expectSeconds)
        val title = params.string("description").orEmpty()
        val payload = if (background != null) {
            background.manager.start(
                conversationId = background.conversationId,
                workspaceId = workspaceId,
                command = command,
                cwd = cwd,
                title = title,
                expectMillis = expectMillis,
            ).toJson {
                put("expectSeconds", expectMillis / 1000.0)
                put("wakeUpAt", System.currentTimeMillis() + expectMillis)
            }
        } else {
            // 这个后端没有后台命令: 同步跑完直接给出结果。工具名、参数和结果里的 status/output
            // 都和后台模式一样, 模型不需要知道自己落在哪种执行方式上
            runInForeground(workspaceRepository, workspaceId, command, cwd, expectMillis)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

/**
 * 没有后台命令的工作区里同步执行一条命令。
 *
 * [expectMillis] 既是预期也是上限：超过就停掉，把已经拿到的输出交给模型，
 * 否则一条卡住的命令会把整轮对话一直占着。
 */
private suspend fun runInForeground(
    workspaceRepository: WorkspaceRepository,
    workspaceId: String,
    command: String,
    cwd: String,
    expectMillis: Long,
): kotlinx.serialization.json.JsonObject {
    val startedAt = System.currentTimeMillis()
    val result = workspaceRepository.executeCommand(
        id = workspaceId,
        command = command,
        cwd = cwd,
        timeoutMillis = expectMillis,
    )
    return buildJsonObject {
        put("status", if (result.timedOut) "killed" else "exited")
        put("exitCode", result.exitCode)
        put("output", listOf(result.stdout, result.stderr).filter { it.isNotBlank() }.joinToString("\n"))
        put("elapsedSeconds", (System.currentTimeMillis() - startedAt) / 1000)
        put("expectSeconds", expectMillis / 1000.0)
        if (result.timedOut) {
            put(
                "note",
                "Stopped after ${formatSeconds(expectMillis)} because you expected it to take that long. " +
                    "Split it into smaller commands or give a larger expect_seconds."
            )
        }
        if (result.truncated) put("truncated", true)
    }
}

private fun createShellListTool(background: BackgroundShell) = Tool(
    name = "workspace_shell_list",
    description = """
        List every background command started from this conversation, newest last: task id, status
        (running / exited / killed), how long it has been running, the expected time you set when you started
        it, and whether it is already overdue. Background commands keep running even when the conversation
        stops or the page is closed, so check here before starting more work, when the user asks what is
        still running, or when you need the task id of an earlier command.
    """.trimIndent().replace("\n", " "),
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    execute = {
        val now = System.currentTimeMillis()
        val payload = buildJsonArray {
            background.manager.tasksOf(background.conversationId).forEach { task ->
                add(buildJsonObject {
                    put("task_id", task.id)
                    put("status", task.status.name.lowercase())
                    task.title.takeIf { it.isNotBlank() }?.let { put("title", it) }
                    put("command", task.command.take(120))
                    task.exitCode?.let { put("exitCode", it) }
                    put("startedAt", task.startedAt)
                    task.endedAt?.let { put("endedAt", it) }
                    put("elapsedSeconds", task.elapsedMillis(now) / 1000)
                    put("expectSeconds", task.expectMillis / 1000.0)
                    if (task.status == BackgroundShellStatus.RUNNING) {
                        put("wakeUpInSeconds", ((task.deadlineAt - now).coerceAtLeast(0)) / 1000)
                        put("overdue", now >= task.deadlineAt)
                        task.deadlineNotified.takeIf { it }?.let { put("checkInSent", true) }
                    }
                })
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

private fun createShellOutputTool(background: BackgroundShell) = Tool(
    name = "workspace_shell_output",
    description = """
        Read the output of a background command started by workspace_shell.
        Returns immediately with whatever has been printed since the previous read, plus the command status.
        It never waits: if the command is still running, end your turn and the finish notice will wake you up.
        Only use it when you need an early peek, such as checking that a server started, or when a notice tells
        you a command is still running past the expect_seconds you set. Reading also acknowledges that notice.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id returned by workspace_shell")
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = {
        val params = it.jsonObject
        val taskId = params.string("task_id") ?: error("task_id is required")
        // 永远不等待：等待会把这一轮和用户的消息一起卡住，任务结束会自动通知
        val result = background.manager.readOutput(background.conversationId, taskId)
        listOf(
            UIMessagePart.Text(
                result.task.toJson {
                    put("output", result.output)
                    if (result.skippedBytes > 0) {
                        put("skippedBytes", result.skippedBytes)
                        put("note", "Earlier output was omitted. The full log is at ${result.task.logPath}.")
                    }
                    if (result.task.status == BackgroundShellStatus.RUNNING) {
                        put(
                            "hint",
                            "Still running. Do not call this again to wait: end your turn and the finish " +
                                "notice will wake you up."
                        )
                    }
                }.toString()
            )
        )
    },
)

private fun createShellKillTool(background: BackgroundShell) = Tool(
    name = "workspace_shell_kill",
    description = "Stop a background command started by workspace_shell, together with every process it started. Use it as soon as the task is no longer needed, or when the user asks to stop it; you can end tasks you started yourself.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id returned by workspace_shell")
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = {
        val taskId = it.jsonObject.string("task_id") ?: error("task_id is required")
        val task = background.manager.kill(background.conversationId, taskId)
        listOf(UIMessagePart.Text(task.toJson().toString()))
    },
)

private fun BackgroundShellTask.toJson(extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("taskId", id)
    put("status", status.name.lowercase())
    title.takeIf { it.isNotBlank() }?.let { put("title", it) }
    exitCode?.let { put("exitCode", it) }
    put("logPath", logPath)
    extra()
}

private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private suspend fun WorkspaceRepository.readTextInRootfs(
    workspaceId: String,
    path: String,
): String = readRootfsBuffer(workspaceId, path).toString(Charsets.UTF_8.name())

/**
 * 按环境内绝对路径读入内存。路径映射交给工作区后端, 本地工作区由它统一处理
 * /workspace、bind mount 与 Rootfs 内部路径。
 */
private suspend fun WorkspaceRepository.readRootfsBuffer(
    workspaceId: String,
    path: String,
): ByteArrayOutputStream {
    val size = absoluteFileSize(workspaceId, path)
    require(size <= MAX_READ_FILE_BYTES) {
        "File is too large to read: $path (${size / 1024 / 1024}MB, max ${MAX_READ_FILE_BYTES / 1024 / 1024}MB). Use shell commands like head, tail, or grep to read parts of it."
    }
    return ByteArrayOutputStream(size.toInt()).also { exportAbsoluteFile(workspaceId, path, it) }
}

private suspend fun WorkspaceRepository.readImageInRootfs(
    workspaceId: String,
    path: String,
): List<UIMessagePart> {
    val bytes = readRootfsBuffer(workspaceId, path).toByteArray()

    val filesManager = getKoin().get<FilesManager>()
    val uris = filesManager.createChatFilesByByteArrays(listOf(bytes))
    return listOf(
        UIMessagePart.Image(url = uris.first().toString()),
        UIMessagePart.Text(
            buildJsonObject {
                put("path", path)
                put("description", "Image file read successfully")
            }.toString()
        ),
    )
}

private fun kotlinx.serialization.json.JsonObject.absolutePath(name: String): String {
    val path = string(name)?.replace('\\', '/')?.trim() ?: error("$name is required")
    require(path.isNotBlank()) { "$name is required" }
    require(path.startsWith("/")) { "$name must be an absolute path inside Rootfs" }
    require(!path.contains('\u0000')) { "$name contains invalid character" }
    return path
}

// 免强制审批的可写安全区由工作区后端给出, 本地为工作区文件目录、临时目录和技能目录
private fun kotlinx.serialization.json.JsonElement.pathOutsideWritableRoots(
    layout: WorkspaceLayout,
    name: String,
): Boolean =
    runCatching {
        !layout.isWritable(jsonObject.absolutePath(name))
    }.getOrDefault(true)

private fun JsonObjectBuilder.putPathProperty(layout: WorkspaceLayout, required: Boolean) {
    put("path", buildJsonObject {
        put("type", "string")
        put(
            "description",
            if (required) {
                "Absolute path inside Rootfs. Use ${layout.workspaceDir} for the workspace files area."
            } else {
                "Optional absolute path inside Rootfs. Use ${layout.workspaceDir} for the workspace files area."
            }
        )
    })
}

private fun WorkspaceFileEntry.toJson() = buildJsonObject {
    put("path", path)
    put("name", name)
    put("isDirectory", isDirectory)
    put("sizeBytes", sizeBytes)
    put("updatedAt", updatedAt)
}
