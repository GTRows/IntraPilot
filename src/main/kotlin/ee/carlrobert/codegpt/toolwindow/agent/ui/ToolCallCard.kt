// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui

import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBPanel
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallDescriptor
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallDescriptorFactory
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallView
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolKind
import java.awt.BorderLayout
import javax.swing.BoxLayout
import javax.swing.JPanel
import javax.swing.JToggleButton
import com.intellij.ui.components.JBLabel

class ToolCallCard(
    private val project: Project,
    private var toolName: String,
    private var args: Any?,
    private val overrideKind: ToolKind? = null
) : JBPanel<ToolCallCard>() {

    private val view: ToolCallView

    init {
        layout = BorderLayout()
        isOpaque = false
        border = JBUI.Borders.empty()

        val descriptor = ToolCallDescriptorFactory.create(
            project = project,
            toolName = toolName,
            args = args ?: Unit,
            result = null,
            overrideKind = overrideKind
        )
        view = ToolCallView(descriptor)
        add(view, BorderLayout.CENTER)
    }

    fun complete(success: Boolean, result: Any?) {
        val updated = ToolCallDescriptorFactory.create(
            project = project,
            toolName = toolName,
            args = args ?: Unit,
            result = result,
            overrideKind = overrideKind
        )
        view.refreshDescriptor(updated)
        val outcome = ee.carlrobert.codegpt.agent.tools.SaveState.of(result, args)
        val mutation = updated.kind == ToolKind.EDIT || updated.kind == ToolKind.WRITE
        val completed = success && (outcome == null && !mutation ||
            outcome == ee.carlrobert.codegpt.agent.tools.SaveState.VERIFIED)
        view.complete(completed, result)
        ToolCardGroups.register(this, view, args, result, completed)
        ToolCardGroups.refresh(parent)
    }

    fun updateDescriptor(transform: (ToolCallDescriptor) -> ToolCallDescriptor) {
        val updated = transform(view.getDescriptor())
        view.refreshDescriptor(updated)
    }

    fun showRecoveredChildTools(tools: List<String>) {
        if (tools.isEmpty()) return
        val rows = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = JBUI.Borders.emptyLeft(16)
            tools.forEach { add(JBLabel(it)) }
            isVisible = false
        }
        val toggle = JToggleButton("Child tools (${tools.size})").apply {
            addActionListener {
                rows.isVisible = isSelected
                this@ToolCallCard.revalidate()
            }
        }
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEADING)).apply {
                isOpaque = false
                add(toggle)
            }, BorderLayout.NORTH)
            add(rows, BorderLayout.CENTER)
        }, BorderLayout.SOUTH)
    }

    fun getDescriptor(): ToolCallDescriptor = view.getDescriptor()

    fun appendStreamingLine(text: String, isError: Boolean) {
        if (isError) ToolCardGroups.markError(view)
        view.appendStreamingLine(text, isError)
    }
}
