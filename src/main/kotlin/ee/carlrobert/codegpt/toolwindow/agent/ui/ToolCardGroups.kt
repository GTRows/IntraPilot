package ee.carlrobert.codegpt.toolwindow.agent.ui

import com.intellij.ui.components.ActionLink
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool
import ee.carlrobert.codegpt.agent.tools.ReadTool
import java.awt.BorderLayout
import java.awt.Container
import java.awt.FlowLayout
import javax.swing.JComponent
import javax.swing.JPanel

internal object ToolCardGroups {
    private val rowKey = Any()
    private val expandedKey = Any()
    private val errorKey = Any()

    private data class Key(val label: String, val owner: String?)

    private class Row(val host: JComponent, val details: JComponent, val key: Key) {
        var members = emptyList<Row>()
        private var header: JPanel? = null
        private var link: ActionLink? = null

        fun showGroup(group: List<Row>) {
            members = group
            if (link == null) {
                val toggle = ActionLink("Show completed " + key.label) {
                    val open = details.getClientProperty(expandedKey) != true
                    members.forEach { it.details.putClientProperty(expandedKey, open) }
                    refresh(host.parent)
                }
                link = toggle
                header = JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
                    isOpaque = false
                    add(toggle)
                }
                host.add(header, BorderLayout.NORTH)
            }
            val open = group.any { it.details.getClientProperty(expandedKey) == true }
            link?.text = (if (open) "Hide " else "Show ") + group.size + " completed " + key.label
            group.forEach { row ->
                row.details.putClientProperty(expandedKey, open)
                if (row !== this) row.clearHeader()
                row.host.isVisible = row === this || open
                row.details.isVisible = open
            }
        }

        fun clearHeader() {
            members = emptyList()
            header?.let { host.remove(it) }
            header = null
            link = null
        }
    }

    fun markError(details: JComponent) {
        details.putClientProperty(errorKey, true)
        val host = details.parent as? JComponent ?: return
        if (host.getClientProperty(rowKey) != null) {
            register(host, details, null, null, false)
            refresh(host.parent)
        }
    }

    fun register(host: JComponent, details: JComponent, args: Any?, result: Any?,
                 success: Boolean, owner: String? = null) {
        (host.getClientProperty(rowKey) as? Row)?.clearHeader()
        host.putClientProperty(rowKey, null)
        host.isVisible = true
        details.isVisible = true
        if (!success || details.getClientProperty(errorKey) == true) return
        val label = when {
            args is ReadTool.Args && result is ReadTool.Result.Success -> "reads"
            args is IntelliJSearchTool.Args && result is IntelliJSearchTool.Result &&
                result.status == IntelliJSearchTool.Status.COMPLETE && result.totalMatches != null -> "searches"
            else -> return
        }
        host.putClientProperty(rowKey, Row(host, details, Key(label, owner)))
    }

    // Recompute by display order, not completion order. Every other component is a hard boundary.
    fun refresh(parent: Container?) {
        if (parent == null) return
        val components = parent.components
        fun row(i: Int) = (components[i] as? JComponent)?.getClientProperty(rowKey) as? Row
        var start = 0
        while (start < components.size) {
            val first = row(start++)
            if (first == null) continue
            var end = start
            while (end < components.size && row(end)?.key == first.key) end++
            if (end == start) {
                first.clearHeader()
                first.host.isVisible = true
                first.details.isVisible = true
            } else {
                first.showGroup((start - 1 until end).map { requireNotNull(row(it)) })
            }
            start = end
        }
        parent.revalidate()
        parent.repaint()
    }
}
