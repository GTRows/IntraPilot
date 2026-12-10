// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui

import com.intellij.openapi.project.Project
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallDescriptorFactory
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallView
import java.awt.BorderLayout
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

class AgentRunDslPanel(
    private val project: Project,
    private val vm: AgentRunViewModel
) {
    private val rowsPanel = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
    }

    val component: JComponent get() = rowsPanel
    private val viewByEntryId = mutableMapOf<String, ToolCallView>()

    fun refresh() {
        val items = vm.items
        val entriesByParent = items.groupBy(RunEntry::parentId)
        val ids = items.mapTo(mutableSetOf(), RunEntry::id)
        val visited = mutableSetOf<String>()
        rowsPanel.removeAll()

        fun addBranch(entry: RunEntry, depth: Int) {
            if (!visited.add(entry.id)) return
            val children = entriesByParent[entry.id].orEmpty()
            val task = entry as? RunEntry.TaskEntry
            val descriptor = ToolCallDescriptorFactory.create(
                project = project,
                toolName = entry.toolName,
                args = entry.args ?: "",
                result = entry.result,
                overrideKind = if (entry is RunEntry.OtherEntry) null else entry.kind,
                summary = task?.let { formatTaskSummary(it, children.size) }
            )
            val view = viewByEntryId.getOrPut(entry.id) { ToolCallView(descriptor) }
            if (view.getDescriptor() != descriptor) view.refreshDescriptor(descriptor)
            if (entry.result != null) view.complete(true, entry.result)
            rowsPanel.add(BorderLayoutPanel().apply {
                isOpaque = false
                border = JBUI.Borders.empty(2, depth * 16, 2, 0)
                add(view, BorderLayout.CENTER)
                if (task != null && children.isNotEmpty()) {
                    val expanded = vm.isExpanded(task.id)
                    add(ActionLink(if (expanded) "Hide tools" else "Show tools") {
                        vm.toggleTask(task.id)
                        refresh()
                    }.apply {
                        accessibleContext.accessibleDescription = "${task.args?.description.orEmpty()}: ${children.size} child tools"
                    }, BorderLayout.EAST)
                }
            })
            if (task == null || vm.isExpanded(task.id)) children.forEach { addBranch(it, depth + 1) }
        }

        items.filter { it.parentId !in ids }.forEach { addBranch(it, 0) }
        val expandableTasks = items.filterIsInstance<RunEntry.TaskEntry>()
            .filter { !entriesByParent[it.id].isNullOrEmpty() }.map { it.id }
        if (expandableTasks.isNotEmpty()) {
            val allExpanded = expandableTasks.all(vm::isExpanded)
            rowsPanel.add(ActionLink(if (allExpanded) "Collapse all" else "Expand all") {
                vm.setExpanded(expandableTasks, !allExpanded)
                refresh()
            }.apply { border = JBUI.Borders.emptyLeft(16) })
        }
        viewByEntryId.keys.retainAll(ids)
        rowsPanel.revalidate()
        rowsPanel.repaint()
    }

    fun appendStreaming(entryId: String, text: String, isError: Boolean): Boolean {
        val view = viewByEntryId[entryId] ?: return false
        view.appendStreamingLine(text, isError)
        return true
    }

    private fun formatTaskSummary(task: RunEntry.TaskEntry, toolCount: Int): String = buildList {
        add(task.status.label)
        task.summary?.runtimeLabel?.takeIf { it.isNotBlank() }?.let(::add)
        add(if (toolCount == 1) "1 tool" else "$toolCount tools")
        task.summary?.tokens?.takeIf { it > 0 }?.let { tokens ->
            add(if (tokens >= 1_000) "${tokens / 1_000}K tokens" else "$tokens tokens")
        }
    }.joinToString(" · ")
}
