// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui

import com.intellij.openapi.project.Project
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import java.awt.event.HierarchyEvent
import javax.swing.Timer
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

    private val ticks = mutableListOf<() -> Unit>()
    private val timer = Timer(700) { ticks.forEach { update -> update() } }

    init {
        rowsPanel.addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) syncTimer()
        }
    }

    private fun syncTimer() {
        if (rowsPanel.isShowing && ticks.isNotEmpty()) timer.start() else timer.stop()
    }

    private fun textLabel(value: String) = JBLabel().apply {
        putClientProperty("html.disable", true)
        text = value
        font = JBFont.small()
    }

    private fun taskFooter(task: RunEntry.TaskEntry, children: List<RunEntry>): JComponent {
        val footer = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = JBUI.Borders.emptyLeft(18)
        }
        val metrics = textLabel("").apply {
            foreground = when (task.status) {
                SubagentStatus.APPROVAL, SubagentStatus.INCOMPLETE -> JBColor.namedColor("Component.warningFocusColor", JBColor.ORANGE)
                SubagentStatus.FAILED -> JBColor.RED
                SubagentStatus.RUNNING -> JBColor.namedColor("Link.activeForeground", JBColor.BLUE)
                else -> JBUI.CurrentTheme.Label.foreground()
            }
            toolTipText = task.summary?.runtimeLabel
        }
        val update = {
            val seconds = ((task.finishedAt ?: System.nanoTime()) - task.startedAt).coerceAtLeast(0) / 1_000_000_000
            val count = task.summary?.tokens?.takeIf { it > 0 } ?: vm.runningTokens(task.id)
            metrics.text = buildList {
                val dots = if (task.status == SubagentStatus.RUNNING) ".".repeat(1 + (seconds % 3).toInt()) else ""
                add(task.status.label + dots)
                add(if (seconds < 60) "${seconds}s" else "${seconds / 60}m ${seconds % 60}s")
                add(if (children.size == 1) "1 tool" else "${children.size} tools")
                if (count > 0) add("~$count tokens cumulative")
            }.joinToString(" · ")
        }
        update()
        if (task.status.isActive) ticks.add(update)
        footer.add(BorderLayoutPanel().apply {
            isOpaque = false
            add(metrics, BorderLayout.CENTER)
            if (vm.canStop(task.id)) add(ActionLink("Stop") {
                vm.stop(task.id)
                refresh()
            }.apply {
                accessibleContext.accessibleDescription = "Stop " + task.args?.description.orEmpty()
            }, BorderLayout.EAST)
        })
        val activity = when (task.status) {
            SubagentStatus.RUNNING -> children.lastOrNull { it.result == null }?.let { tool ->
                val detail = when (val args = tool.args) {
                    is ee.carlrobert.codegpt.agent.tools.ReadTool.Args -> args.filePath.substringAfterLast('/').substringAfterLast('\\')
                    is ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Args -> args.pattern
                    else -> ""
                }
                tool.toolName + " " + detail
            } ?: "Waiting for model response"
            SubagentStatus.APPROVAL -> "Review the pending request below"
            SubagentStatus.COMPLETED, SubagentStatus.INCOMPLETE, SubagentStatus.FAILED -> task.result?.output?.lineSequence()
                ?.firstOrNull { it.isNotBlank() }?.trim()
            else -> null
        }
        if (!activity.isNullOrBlank()) footer.add(BorderLayoutPanel().apply {
            isOpaque = false
            add(textLabel(activity.take(120)), BorderLayout.CENTER)
        })
        if (children.isNotEmpty()) footer.add(BorderLayoutPanel().apply {
            isOpaque = false
            add(ActionLink(if (vm.isExpanded(task.id)) "Hide tools" else "Show tools") {
                vm.toggleTask(task.id)
                refresh()
            }.apply {
                accessibleContext.accessibleDescription = task.args?.description.orEmpty() + ": " + children.size + " child tools"
            }, BorderLayout.WEST)
        })
        return footer
    }

    fun refresh() {
        ticks.clear()
        val items = vm.items
        val entriesByParent = items.groupBy(RunEntry::parentId)
        val ids = items.mapTo(mutableSetOf(), RunEntry::id)
        val visited = mutableSetOf<String>()
        rowsPanel.removeAll()
        val tasks = items.filterIsInstance<RunEntry.TaskEntry>()
        val expandableTasks = tasks.filter { !entriesByParent[it.id].isNullOrEmpty() }.map { it.id }
        if (tasks.isNotEmpty()) {
            val counts = tasks.groupingBy { it.status }.eachCount()
            val summary = counts.entries.joinToString(" · ") { (status, count) ->
                "$count " + status.label.lowercase()
            }
            rowsPanel.add(BorderLayoutPanel().apply {
                isOpaque = false
                border = JBUI.Borders.empty(6, 0, 4, 0)
                add(JBLabel("Subagents").apply { font = JBFont.label().asBold() }, BorderLayout.WEST)
                if (expandableTasks.isNotEmpty()) {
                    val allExpanded = expandableTasks.all(vm::isExpanded)
                    add(ActionLink(if (allExpanded) "Collapse all" else "Expand all") {
                        vm.setExpanded(expandableTasks, !allExpanded)
                        refresh()
                    }, BorderLayout.EAST)
                }
                add(textLabel(summary), BorderLayout.SOUTH)
            })
        }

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
            val view = viewByEntryId.getOrPut(entry.id) { ToolCallView(descriptor, showInlineSummary = task == null) }
            if (view.getDescriptor() != descriptor) view.refreshDescriptor(descriptor)
            if (entry.result != null) view.complete(true, entry.result)
            rowsPanel.add(BorderLayoutPanel().apply {
                isOpaque = false
                border = if (depth == 0) JBUI.Borders.empty(5, 0) else JBUI.Borders.compound(
                    JBUI.Borders.emptyLeft(depth.coerceAtMost(6) * 14),
                    JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 0, 1, 0, 0),
                        JBUI.Borders.empty(2, 8, 2, 0))
                )
                add(view, BorderLayout.CENTER)
                if (task != null) add(taskFooter(task, children), BorderLayout.SOUTH)
                ToolCardGroups.register(this, view, entry.args, entry.result,
                    task == null && children.isEmpty() && entry.result != null, entry.parentId)
            })
            if (task == null || vm.isExpanded(task.id)) children.forEach { addBranch(it, depth + 1) }
        }

        items.filter { it.parentId !in ids }.forEach { addBranch(it, 0) }
        ToolCardGroups.refresh(rowsPanel)
        syncTimer()
        viewByEntryId.keys.retainAll(ids)
        rowsPanel.revalidate()
        rowsPanel.repaint()
    }

    fun appendStreaming(entryId: String, text: String, isError: Boolean): Boolean {
        val view = viewByEntryId[entryId] ?: return false
        if (isError) ToolCardGroups.markError(view)
        view.appendStreamingLine(text, isError)
        return true
    }

    private fun formatTaskSummary(task: RunEntry.TaskEntry, toolCount: Int): String = buildList {
        add(task.status.label)
        task.summary?.runtimeLabel?.takeIf { it.isNotBlank() }?.let(::add)
        add(if (toolCount == 1) "1 tool" else "$toolCount tools")
        task.summary?.tokens?.takeIf { it > 0 }?.let { tokens ->
            add(if (tokens >= 1_000) "~${tokens / 1_000}K tokens cumulative" else "~$tokens tokens cumulative")
        }
    }.joinToString(" · ")
}
