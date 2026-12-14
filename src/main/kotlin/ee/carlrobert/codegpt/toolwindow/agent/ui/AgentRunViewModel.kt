// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui

import ee.carlrobert.codegpt.agent.tools.*
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolKind

enum class SubagentStatus(val label: String) {
    WAITING("Queued"), RUNNING("Running"), APPROVAL("Needs approval"), STOPPING("Stopping"), COMPLETED("Completed"), INCOMPLETE("Incomplete"), FAILED("Failed"), STOPPED("Stopped");

    val isActive: Boolean get() = this == WAITING || this == RUNNING || this == APPROVAL || this == STOPPING
}

sealed class RunEntry {
    abstract val id: String
    abstract val parentId: String?
    abstract val kind: ToolKind
    abstract val toolName: String
    abstract val args: Any?
    abstract val result: Any?
    abstract fun withAnyResult(result: Any?): RunEntry

    data class ReadEntry(
        override val id: String,
        override val parentId: String? = null,
        override val args: ReadTool.Args? = null,
        override val result: ReadTool.Result? = null,
    ) : RunEntry() {
        override val kind: ToolKind = ToolKind.READ
        override val toolName: String = "Read"
        override fun withAnyResult(result: Any?): RunEntry =
            copy(result = result as? ReadTool.Result)
    }

    data class IntelliJSearchEntry(
        override val id: String,
        override val parentId: String? = null,
        override val args: IntelliJSearchTool.Args? = null,
        override val result: IntelliJSearchTool.Result? = null,
    ) : RunEntry() {
        override val kind: ToolKind = ToolKind.SEARCH
        override val toolName: String = "IntelliJSearch"
        override fun withAnyResult(result: Any?): RunEntry =
            copy(result = result as? IntelliJSearchTool.Result)
    }

    data class BashEntry(
        override val id: String,
        override val parentId: String? = null,
        override val args: BashTool.Args? = null,
        override val result: BashTool.Result? = null,
    ) : RunEntry() {
        override val kind: ToolKind = ToolKind.BASH
        override val toolName: String = "Bash"
        override fun withAnyResult(result: Any?): RunEntry =
            copy(result = result as? BashTool.Result)
    }




    data class WriteEntry(
        override val id: String,
        override val parentId: String? = null,
        override val args: WriteTool.Args? = null,
        override val result: WriteTool.Result? = null,
    ) : RunEntry() {
        override val kind: ToolKind = ToolKind.WRITE
        override val toolName: String = "Write"
        override fun withAnyResult(result: Any?): RunEntry =
            copy(result = result as? WriteTool.Result)
    }

    data class EditEntry(
        override val id: String,
        override val parentId: String? = null,
        override val args: EditTool.Args? = null,
        override val result: EditTool.Result? = null,
    ) : RunEntry() {
        override val kind: ToolKind = ToolKind.EDIT
        override val toolName: String = "Edit"
        override fun withAnyResult(result: Any?): RunEntry =
            copy(result = result as? EditTool.Result)
    }

    data class TaskEntry(
        override val id: String,
        override val parentId: String? = null,
        override val args: TaskTool.Args? = null,
        override val result: TaskTool.Result? = null,
        val summary: TaskSummary? = null,
        val status: SubagentStatus = SubagentStatus.WAITING,
        val startedAt: Long = System.nanoTime(),
        val finishedAt: Long? = null,
        val hasStarted: Boolean = false,
    ) : RunEntry() {
        override val kind: ToolKind = ToolKind.TASK
        override val toolName: String = "Task"
        override fun withAnyResult(result: Any?): RunEntry =
            copy(result = result as? TaskTool.Result)
    }

    data class TodoWriteEntry(
        override val id: String,
        override val parentId: String? = null,
        override val args: TodoWriteTool.Args? = null,
        override val result: String? = null,
    ) : RunEntry() {
        override val kind: ToolKind = ToolKind.TODO_WRITE
        override val toolName: String = "TodoWrite"
        override fun withAnyResult(result: Any?): RunEntry =
            copy(result = result as? String)
    }






    data class OtherEntry(
        override val id: String,
        override val parentId: String? = null,
        val name: String,
        override val args: Any? = null,
        override val result: Any? = null,
    ) : RunEntry() {
        override val kind: ToolKind = ToolKind.OTHER
        override val toolName: String get() = name
        override fun withAnyResult(result: Any?): RunEntry = copy(result = result)
    }
}

class AgentRunViewModel {
    private val expandedTasks = mutableSetOf<String>()
    private val controls = mutableMapOf<String, Pair<() -> Unit, () -> Long>>()

    fun control(id: String, stop: (() -> Unit)?, tokens: () -> Long) {
        if (stop == null) controls.remove(id)
        else if (items.any { it.id == id && it is RunEntry.TaskEntry && it.status.isActive }) {
            controls[id] = stop to tokens
        }
    }

    fun runningTokens(id: String) = controls[id]?.second?.invoke() ?: 0L
    fun canStop(id: String) = id in controls

    fun stop(id: String) {
        val control = controls.remove(id) ?: return
        items = items.map { if (it is RunEntry.TaskEntry && it.id == id && it.status.isActive)
            it.copy(status = SubagentStatus.STOPPING) else it }
        control.first()
    }

    fun waitingForApproval(id: String, waiting: Boolean) {
        items = items.map {
            if (it is RunEntry.TaskEntry && it.id == id && it.status.isActive && it.status != SubagentStatus.STOPPING) {
                it.copy(status = when {
                    waiting -> SubagentStatus.APPROVAL
                    it.hasStarted -> SubagentStatus.RUNNING
                    else -> SubagentStatus.WAITING
                })
            } else it
        }
    }

    var items: List<RunEntry> = emptyList()
        private set

    fun isExpanded(taskId: String): Boolean = taskId in expandedTasks

    fun toggleTask(taskId: String) {
        if (!expandedTasks.remove(taskId)) expandedTasks.add(taskId)
    }

    fun setExpanded(taskIds: Collection<String>, expanded: Boolean) {
        if (expanded) expandedTasks.addAll(taskIds) else expandedTasks.removeAll(taskIds.toSet())
    }

    fun markTaskStarted(id: String) {
        items = items.map {
            if (it is RunEntry.TaskEntry && it.id == id && it.status == SubagentStatus.WAITING) {
                it.copy(status = SubagentStatus.RUNNING, hasStarted = true)
            } else it
        }
    }

    fun finishActiveTasks(status: SubagentStatus) {
        items = items.map {
            if (it is RunEntry.TaskEntry && it.status.isActive) {
                expandedTasks.remove(it.id)
                it.copy(status = status, finishedAt = System.nanoTime(),
                    summary = it.summary?.copy(tokens = runningTokens(it.id)))
            } else it
        }
        controls.clear()
    }

    fun addEntry(entry: RunEntry) {
        if (entry is RunEntry.TaskEntry && entry.status.isActive) expandedTasks.add(entry.id)
        items = items + entry
    }

    fun completeEntry(id: String, result: Any?) {
        val updated = items.map { existing ->
            if (existing.id != id || (existing is RunEntry.TaskEntry && !existing.status.isActive)) existing else when (existing) {
                is RunEntry.TaskEntry -> {
                    val children = items.filter { it.parentId == existing.id }
                    val calls = children.size

                    val taskResult = result as? TaskTool.Result
                    val totalTokens = taskResult?.totalTokens ?: runningTokens(id)
                    val completedStatus = when {
                        taskResult?.stopped == true -> SubagentStatus.STOPPED
                        taskResult?.incomplete == true -> SubagentStatus.INCOMPLETE
                        !existing.hasStarted || taskResult == null ||
                            taskResult.output.startsWith("Error:") -> SubagentStatus.FAILED
                        else -> SubagentStatus.COMPLETED
                    }

                    controls.remove(id)
                    expandedTasks.remove(id)
                    existing.copy(
                        finishedAt = System.nanoTime(),
                        result = taskResult,
                        status = completedStatus,
                        summary = existing.summary?.copy(
                            toolCalls = calls,
                            tokens = totalTokens
                        ) ?: TaskSummary(
                            toolCalls = calls,
                            tokens = totalTokens
                        )
                    )
                }

                else -> existing.withAnyResult(result)
            }
        }
        items = updated
    }
}

data class TaskSummary(
    val toolCalls: Int,
    val tokens: Long,
    val runtimeLabel: String? = null,
)
