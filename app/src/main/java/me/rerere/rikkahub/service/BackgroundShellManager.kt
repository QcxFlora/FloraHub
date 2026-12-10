package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceBackgroundCommand
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

private const val TAG = "BackgroundShellManager"

/** 每个会话同时运行的后台命令上限 */
private const val MAX_RUNNING_PER_CONVERSATION = 10

/** 每个会话保留多少条已经结束的任务记录; 再早的从任务列表里去掉, 日志文件还在 */
private const val MAX_FINISHED_PER_CONVERSATION = 20

/** 一次读取返回的输出上限; 新输出更多时只返回末尾, 其余留在日志文件里 */
private const val MAX_OUTPUT_BYTES = 16 * 1024

/** 终止命令后等待退出状态写回的时间, 正常情况下 kill 返回时进程已经退出 */
private const val KILL_EXIT_WAIT_MS = 5_000L

/** 结束通知附带的输出末尾: 最多这么多行, 且只从最后这么多字节里取 */
private const val NOTICE_TAIL_LINES = 20
private const val NOTICE_TAIL_BYTES = 2 * 1024L

/** 任务面板显示的日志末尾 */
private const val LOG_TAIL_BYTES = 32 * 1024L

private const val COMMAND_PREVIEW_CHARS = 80

/** 预期运行时间的下限: 模型可以用 0.3s 表示「发出去就不用等」, 到点只确认它起来了 */
internal const val MIN_EXPECT_MILLIS = 300L

/** 预期运行时间的上限: 超过一小时的命令更适合拆开跑, 否则只会把模型的注意力吊太久 */
internal const val MAX_EXPECT_MILLIS = 60 * 60 * 1000L

/** 模型没给预期时间时用的默认值 */
internal const val DEFAULT_EXPECT_MILLIS = 30_000L

/** 把模型给的秒数换算成毫秒并夹到允许区间; 非法值按默认值处理 */
internal fun expectMillisOf(seconds: Double?): Long = when {
    seconds == null || seconds.isNaN() || seconds <= 0.0 -> DEFAULT_EXPECT_MILLIS
    else -> (seconds * 1000).toLong().coerceIn(MIN_EXPECT_MILLIS, MAX_EXPECT_MILLIS)
}

/** 任务结束后先别急着退出前台服务: 让被叫起来的那一轮先申请到自己的前台服务 */
private const val FOREGROUND_HANDOFF_MS = 5_000L

enum class BackgroundShellStatus {
    RUNNING,
    EXITED,
    KILLED,
}

data class BackgroundShellTask(
    val id: String,
    val conversationId: Uuid,
    val workspaceId: String,
    val command: String,
    /** 模型给这个任务起的短名，显示在任务列表；为空时回退到命令本身 */
    val title: String = "",
    /** 日志在执行环境内的路径 */
    val logPath: String,
    val startedAt: Long,
    /** 模型给的预期运行时间: 到点还没结束会再叫醒它检查一次, 不会一直干等 */
    val expectMillis: Long = DEFAULT_EXPECT_MILLIS,
    val status: BackgroundShellStatus = BackgroundShellStatus.RUNNING,
    val exitCode: Int? = null,
    val endedAt: Long? = null,
    /** 预期时间的提醒已经发过, 同一段时间内只叫醒一次 */
    val deadlineNotified: Boolean = false,
) {
    /** 到点该提醒的时间点 */
    val deadlineAt: Long get() = startedAt + expectMillis

    /** 已经跑了多少毫秒 */
    fun elapsedMillis(now: Long = System.currentTimeMillis()): Long =
        ((endedAt ?: now) - startedAt).coerceAtLeast(0)
}

/** 发给会话收件箱的通知变化, 由 ChatService 转给对应会话; [key] 对应 [QueuedNotice.key] */
sealed interface BackgroundShellNoticeEvent {
    val conversationId: Uuid
    val key: String

    /** 命令自行结束, 或被用户终止 */
    data class Posted(
        override val conversationId: Uuid,
        override val key: String,
        val notice: UIMessagePart.Notice,
    ) : BackgroundShellNoticeEvent

    /** 模型已经读到了全部输出或终止了命令, 还没发出的通知不用再发 */
    data class Withdrawn(
        override val conversationId: Uuid,
        override val key: String,
    ) : BackgroundShellNoticeEvent
}

/** 一次读取的结果, [output] 为上次读取之后的新输出, 超出上限时跳过了中间的 [skippedBytes] 字节 */
class BackgroundShellOutput(
    val task: BackgroundShellTask,
    val output: String,
    val skippedBytes: Long,
)

/** 给用户看的日志末尾, [truncated] 表示前面还有更早的内容 */
data class BackgroundShellLogTail(
    val text: String,
    val truncated: Boolean,
)

/**
 * AI 在工作区里启动的后台命令, 按会话归属: 模型只能读取和终止自己会话启动的命令。
 *
 * 命令自行结束时把结束通知发到会话收件箱 (见 [ConversationInbox]), 模型不需要轮询;
 * 模型在通知送达前已经读过结果或终止了命令时撤回。
 *
 * 任务只保存在内存里, 进程随应用进程一起结束, 应用重启后不再存在。
 * 有命令在运行时由 [BackgroundShellForegroundService] 让进程留在前台。
 */
class BackgroundShellManager(
    private val context: Context,
    private val workspaceRepository: WorkspaceRepository,
) {
    private class Handle(val command: WorkspaceBackgroundCommand) {
        val exited = CompletableDeferred<Unit>()

        /** 预期时间的提醒任务, 命令结束时取消 */
        var deadlineJob: Job? = null

        @Volatile
        var killing = false

        // 要在 killing 之前写: onExit 看到 killing 时, 也就能看到是用户终止的
        @Volatile
        var stoppedByUser = false

        // 只在 readMutex 内读写
        var readOffset = 0L
    }

    private val handles = ConcurrentHashMap<String, Handle>()
    private val readMutex = Mutex()

    // 预期时间的计时器: 不占用会话的协程, 会话被回收了也要能到点叫醒它
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _tasks = MutableStateFlow<Map<String, BackgroundShellTask>>(emptyMap())
    val tasks: StateFlow<Map<String, BackgroundShellTask>> = _tasks.asStateFlow()

    private val _noticeEvents = MutableSharedFlow<BackgroundShellNoticeEvent>(extraBufferCapacity = 64)
    val noticeEvents: SharedFlow<BackgroundShellNoticeEvent> = _noticeEvents.asSharedFlow()

    fun tasksOf(conversationId: Uuid): List<BackgroundShellTask> =
        _tasks.value.values.filter { it.conversationId == conversationId }.sortedBy { it.startedAt }

    suspend fun start(
        conversationId: Uuid,
        workspaceId: String,
        command: String,
        cwd: String,
        title: String = "",
        expectMillis: Long = DEFAULT_EXPECT_MILLIS,
    ): BackgroundShellTask {
        val running = tasksOf(conversationId).count { it.status == BackgroundShellStatus.RUNNING }
        require(running < MAX_RUNNING_PER_CONVERSATION) {
            "$running background commands are already running. Wait for one to finish or stop one with workspace_shell_kill."
        }
        val expected = expectMillis.coerceIn(MIN_EXPECT_MILLIS, MAX_EXPECT_MILLIS)
        val id = newId()
        val backgroundCommand = workspaceRepository.startBackgroundCommand(workspaceId, command, cwd, id)
        val task = BackgroundShellTask(
            id = id,
            conversationId = conversationId,
            workspaceId = workspaceId,
            command = command,
            title = title.trim(),
            logPath = backgroundCommand.logPath,
            startedAt = System.currentTimeMillis(),
            expectMillis = expected,
        )
        val handle = Handle(backgroundCommand)
        handles[id] = handle
        _tasks.update { it + (id to task) }
        pruneFinished(conversationId)
        BackgroundShellForegroundService.acquire(context, id, conversationId)
        // 到点还没结束就叫醒模型检查一次: 它是「预期」而不是超时上限, 命令照常跑, 只是让模型有机会看一眼
        handle.deadlineJob = timerScope.launch {
            delay(expected)
            onDeadline(id)
        }
        // 每个命令一个守护线程等待退出, 不占用协程的 IO 线程池
        thread(name = "background-shell-$id", isDaemon = true) {
            val exitCode = try {
                backgroundCommand.waitFor()
            } catch (e: Exception) {
                Log.e(TAG, "waitFor failed: $id", e)
                -1
            }
            onExit(id, handle, exitCode)
        }
        Log.i(TAG, "start: $id, conversation=$conversationId, workspace=$workspaceId")
        return task
    }

    /** 读取上次之后的新输出; 从不等待, 命令没结束就把已经打印的部分给出去 */
    suspend fun readOutput(conversationId: Uuid, id: String): BackgroundShellOutput {
        val handle = requireHandle(conversationId, id)
        return readMutex.withLock {
            // 先取状态再读日志: 状态已是结束时, 读到的就是全部输出
            val finished = handle.exited.isCompleted
            val (output, skipped) = withContext(Dispatchers.IO) { readNewOutput(handle, finished) }
            // 模型刚看过这个任务, 预期时间的提醒就不用再发了
            withdrawNotice(conversationId, deadlineNoticeKey(id))
            // 模型已经读到了全部输出, 结束通知就不用再发了
            if (finished) withdrawNotice(conversationId, noticeKey(id))
            BackgroundShellOutput(requireTask(conversationId, id), output, skipped)
        }
    }

    suspend fun kill(conversationId: Uuid, id: String): BackgroundShellTask {
        val handle = requireHandle(conversationId, id)
        terminate(handle)
        withTimeoutOrNull(KILL_EXIT_WAIT_MS) { handle.exited.await() }
        // 模型自己终止的命令不发结束通知, 也不用再提醒它检查
        withdrawNotice(conversationId, noticeKey(id))
        withdrawNotice(conversationId, deadlineNoticeKey(id))
        return requireTask(conversationId, id)
    }

    /**
     * 用户在任务面板里读取日志末尾; 不动模型的读取位置, 也不撤回结束通知。
     * 任务已经不存在时返回 null。
     */
    suspend fun readLogTail(id: String): BackgroundShellLogTail? {
        val handle = handles[id] ?: return null
        return withContext(Dispatchers.IO) {
            BackgroundShellLogTail(
                text = readTailLines(handle.command, LOG_TAIL_BYTES).joinToString("\n"),
                truncated = handle.command.outputSize() > LOG_TAIL_BYTES,
            )
        }
    }

    /** 用户在任务面板里终止命令; 模型在等结束通知, 所以 [onExit] 会和命令自行结束时一样通知它 */
    suspend fun stop(id: String) {
        val handle = handles[id] ?: return
        handle.stoppedByUser = true
        terminate(handle)
        withTimeoutOrNull(KILL_EXIT_WAIT_MS) { handle.exited.await() }
    }

    /** 删除会话时终止它的所有后台命令 */
    suspend fun killConversation(conversationId: Uuid) = killAll { it.conversationId == conversationId }

    /** 删除工作区前终止在其中运行的后台命令, 避免进程继续写入将被删除的目录 */
    suspend fun killWorkspace(workspaceId: String) = killAll { it.workspaceId == workspaceId }

    private suspend fun killAll(predicate: (BackgroundShellTask) -> Boolean) {
        val ids = _tasks.value.values.filter(predicate).map { it.id }.toSet()
        if (ids.isEmpty()) return
        _tasks.update { it - ids }
        val removed = ids.mapNotNull(handles::remove)
        coroutineScope {
            removed.forEach { handle -> launch { terminate(handle) } }
        }
    }

    // 终止过程不受调用方取消影响, 否则进程可能只收到 SIGTERM 而留在后台
    private suspend fun terminate(handle: Handle) {
        if (handle.exited.isCompleted) return
        handle.killing = true
        // 已经在终止了, 预期时间的提醒没有意义
        handle.deadlineJob?.cancel()
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { handle.command.kill() }.onFailure { Log.e(TAG, "kill failed", it) }
        }
    }

    /** 到点还没结束: 叫醒模型看一眼, 命令照常跑 */
    private fun onDeadline(id: String) {
        val handle = handles[id] ?: return
        if (handle.exited.isCompleted) return
        val task = _tasks.value[id] ?: return
        if (task.status != BackgroundShellStatus.RUNNING) return
        _tasks.update { tasks ->
            val current = tasks[id] ?: return@update tasks
            tasks + (id to current.copy(deadlineNotified = true))
        }
        Log.i(TAG, "deadline: $id, expected=${task.expectMillis}ms")
        _noticeEvents.tryEmit(
            BackgroundShellNoticeEvent.Posted(
                conversationId = task.conversationId,
                key = deadlineNoticeKey(id),
                notice = buildDeadlineNotice(task),
            )
        )
    }

    // 在等待退出的线程上调用, 可以直接读日志
    private fun onExit(id: String, handle: Handle, exitCode: Int) {
        // 只读一次: 状态和通知要对同一个结论, 退出时才收到的终止请求算作自行结束
        val killed = handle.killing
        val stoppedByUser = killed && handle.stoppedByUser
        handle.deadlineJob?.cancel()
        Log.i(TAG, "exit: $id, code=$exitCode, killed=$killed, stoppedByUser=$stoppedByUser")
        val endedAt = System.currentTimeMillis()
        val tail = if (killed) {
            ""
        } else {
            runCatching { readTail(handle.command) }
                .onFailure { Log.w(TAG, "read tail failed: $id", it) }
                .getOrDefault("")
        }
        _tasks.update { tasks ->
            val task = tasks[id] ?: return@update tasks
            tasks + (id to task.copy(
                status = if (killed) BackgroundShellStatus.KILLED else BackgroundShellStatus.EXITED,
                exitCode = exitCode,
                endedAt = endedAt,
            ))
        }
        // 结束通知只在这里发出, 内容也在这里定下来, 之后每次请求都原样发送。
        // 要在标记结束之前发出: 读取输出看到结束后会撤回通知, 撤回必须排在发出之后
        val notice = _tasks.value[id]?.let { task ->
            when {
                stoppedByUser -> buildStoppedNotice(context, task)
                killed -> null
                else -> buildNotice(context, task, tail)
            }?.let { BackgroundShellNoticeEvent.Posted(task.conversationId, noticeKey(id), it) }
        }
        notice?.let(_noticeEvents::tryEmit)
        // 结束通知已经代替了「到点该看一眼」的提醒, 两条一起发只会让模型重复处理
        _tasks.value[id]?.let { task -> withdrawNotice(task.conversationId, deadlineNoticeKey(id)) }
        handle.exited.complete(Unit)
        // 结束通知会叫起下一轮，而那一轮自己要申请前台服务。这里立刻释放会让进程掉回后台，
        // Android 12+ 在后台再启动前台服务会被系统拒绝，那一轮就被冻结了 ——
        // 表现出来就是「任务已经结束，AI 却再也没动」。留一点时间给下一轮把手接过去。
        timerScope.launch {
            delay(FOREGROUND_HANDOFF_MS)
            BackgroundShellForegroundService.release(context, id)
        }
    }

    private fun readNewOutput(handle: Handle, finished: Boolean): Pair<String, Long> {
        val size = handle.command.outputSize()
        // 日志被删掉或截断时从头读
        val offset = handle.readOffset.takeIf { it <= size } ?: 0L
        val skipped = (size - offset - MAX_OUTPUT_BYTES).coerceAtLeast(0)
        val bytes = handle.command.readOutput(offset + skipped, (size - offset - skipped).toInt())
        // 运行中的命令可能刚写了半个字符, 留到下次读取; 已结束的不会再有后续字节
        val length = if (finished) bytes.size else bytes.completeUtf8Length()
        handle.readOffset = offset + skipped + length
        return bytes.decodeToString(0, length) to skipped
    }

    private fun withdrawNotice(conversationId: Uuid, key: String) {
        _noticeEvents.tryEmit(BackgroundShellNoticeEvent.Withdrawn(conversationId, key))
    }

    /** 只留最近一批结束的任务: 不然任务列表会随会话越跑越长, 每次列出来都塞满历史 */
    private fun pruneFinished(conversationId: Uuid) {
        val finished = _tasks.value.values
            .filter { it.conversationId == conversationId && it.status != BackgroundShellStatus.RUNNING }
            .sortedBy { it.endedAt ?: it.startedAt }
        if (finished.size <= MAX_FINISHED_PER_CONVERSATION) return
        val dropped = finished.dropLast(MAX_FINISHED_PER_CONVERSATION).mapTo(HashSet()) { it.id }
        _tasks.update { tasks -> tasks - dropped }
        dropped.forEach(handles::remove)
    }

    private fun requireTask(conversationId: Uuid, id: String): BackgroundShellTask =
        _tasks.value[id]?.takeIf { it.conversationId == conversationId }
            ?: throw IllegalArgumentException(
                "Unknown background command: $id. Background commands do not survive app restarts or conversation deletion."
            )

    private fun requireHandle(conversationId: Uuid, id: String): Handle {
        requireTask(conversationId, id)
        return handles[id] ?: error("Unknown background command: $id")
    }

    private fun newId(): String {
        while (true) {
            val id = Uuid.random().toHexString().take(8)
            if (!handles.containsKey(id)) return id
        }
    }
}

private fun noticeKey(taskId: String) = "background_shell:$taskId"

/** 预期时间的提醒单独一个来源: 模型读过输出或命令结束后就撤回 */
private fun deadlineNoticeKey(taskId: String) = "background_shell:$taskId:expected"

/** 日志最后 [maxBytes] 字节里的行; 从中间开始读时第一行可能不完整, 丢掉 */
internal fun readTailLines(command: WorkspaceBackgroundCommand, maxBytes: Long): List<String> {
    val size = command.outputSize()
    val start = (size - maxBytes).coerceAtLeast(0)
    val bytes = command.readOutput(start, (size - start).toInt())
    val lines = bytes.decodeToString(0, bytes.completeUtf8Length()).lines()
    return (if (start > 0 && lines.size > 1) lines.drop(1) else lines).dropLastWhile { it.isBlank() }
}

private fun readTail(command: WorkspaceBackgroundCommand): String =
    readTailLines(command, NOTICE_TAIL_BYTES).takeLast(NOTICE_TAIL_LINES).joinToString("\n")

private fun BackgroundShellTask.commandPreview(): String = command.replace("\n", " ").trim().let {
    if (it.length > COMMAND_PREVIEW_CHARS) it.take(COMMAND_PREVIEW_CHARS) + "…" else it
}

private fun BackgroundShellTask.durationSeconds(): Long = ((endedAt ?: startedAt) - startedAt) / 1000

private fun buildStoppedNotice(context: Context, task: BackgroundShellTask): UIMessagePart.Notice {
    val command = task.commandPreview()
    val text = buildString {
        appendLine("<background_shell_notice>")
        appendLine(
            "Background command `${task.id}` was stopped by the user after ${task.durationSeconds()}s: `$command`"
        )
        appendLine("Full log: ${task.logPath}")
        append("</background_shell_notice>")
    }
    return UIMessagePart.Notice(
        title = context.getString(R.string.background_shell_notice_stopped, command),
        text = text,
    )
}

/** 到点还没结束时发给模型的提醒: 命令还在跑, 只是该看一眼了 */
private fun buildDeadlineNotice(task: BackgroundShellTask): UIMessagePart.Notice {
    val command = task.commandPreview()
    val seconds = task.elapsedMillis() / 1000
    val expected = formatSeconds(task.expectMillis)
    val text = buildString {
        appendLine("<background_shell_notice>")
        appendLine(
            "Background command `${task.id}` is still running after ${seconds}s; you expected it to take " +
                "$expected. It was not stopped: this is your scheduled check-in."
        )
        appendLine(
            "Read what it printed with workspace_shell_output (task_id `${task.id}`), " +
                "stop it with workspace_shell_kill, or ignore this and keep working on something else."
        )
        appendLine("Full log: ${task.logPath}")
        append("</background_shell_notice>")
    }
    return UIMessagePart.Notice(
        // 标题只给界面看；这条没有走 strings.xml, 免得为一句话补 9 种语言
        title = "Task still running after ${seconds}s: $command",
        text = text,
    )
}

/** 30s / 0.3s: 整秒不带小数点 */
internal fun formatSeconds(millis: Long): String =
    if (millis % 1000 == 0L) "${millis / 1000}s" else "${millis / 1000.0}s"

private fun buildNotice(context: Context, task: BackgroundShellTask, tail: String): UIMessagePart.Notice {
    val command = task.commandPreview()
    val seconds = task.durationSeconds()
    val text = buildString {
        appendLine("<background_shell_notice>")
        appendLine("Background command `${task.id}` exited with code ${task.exitCode} after ${seconds}s: `$command`")
        if (tail.isBlank()) {
            appendLine("It produced no output.")
        } else {
            appendLine("Last lines of its output:")
            appendLine(tail)
        }
        appendLine("Full log: ${task.logPath}")
        append("</background_shell_notice>")
    }
    return UIMessagePart.Notice(
        // 标题只给界面看, 按发出时的语言写入; 发给模型的 text 保持英文
        title = context.getString(R.string.background_shell_notice_exited, task.exitCode ?: -1, command),
        text = text,
    )
}

/** 末尾不完整的 UTF-8 字符之前的长度 */
private fun ByteArray.completeUtf8Length(): Int {
    var index = size - 1
    var continuation = 0
    while (index >= 0 && continuation < 3 && (this[index].toInt() and 0xC0) == 0x80) {
        index--
        continuation++
    }
    if (index < 0) return size
    val lead = this[index].toInt() and 0xFF
    val expected = when {
        lead shr 5 == 0x6 -> 2
        lead shr 4 == 0xE -> 3
        lead shr 3 == 0x1E -> 4
        else -> 1
    }
    return if (continuation + 1 < expected) index else size
}
