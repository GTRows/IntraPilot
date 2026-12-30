// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui

import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.ui.WrapLayout
import java.awt.Dimension
import javax.swing.JPanel
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout

class SimpleAgentApprovalPanel(
    title: String,
    details: String?,
    private val onApprove: (autoApproveSession: Boolean) -> Unit,
    private val onReject: () -> Unit,
    private val sessionLabel: String? = null,
) : BorderLayoutPanel() {

    init {
        layout = BorderLayout()
        isOpaque = false
        border = BorderFactory.createCompoundBorder(
            JBUI.Borders.empty(2, 0),
            BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(
                    JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground(),
                    1
                ),
                JBUI.Borders.empty(1)
            )
        )

        val content = JBPanel<JBPanel<*>>().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = JBUI.Borders.empty(8, 12)
        }

        val header = JBPanel<JBPanel<*>>().apply {
            layout = FlowLayout(FlowLayout.LEFT, 0, 0)
            isOpaque = false
        }
        header.add(JBLabel(Icons.DefaultSmall))
        header.add(Box.createHorizontalStrut(8))
        header.add(JBLabel(title).apply {
            font = JBUI.Fonts.label().asBold()
        })
        content.add(header)

        details?.takeIf { it.isNotBlank() }?.let { txt ->
            val detailsPanel = JBPanel<JBPanel<*>>().apply {
                layout = BorderLayout()
                isOpaque = false
                border = JBUI.Borders.empty(6, 0, 8, 0)
            }
            val area = createDetailsArea(txt)
            area.caretPosition = 0
            detailsPanel.add(com.intellij.ui.components.JBScrollPane(area).apply {
                border = JBUI.Borders.empty()
                preferredSize = JBUI.size(300, (area.lineCount.coerceIn(3, 11) + 1) * 18)
            }, BorderLayout.CENTER)
            content.add(detailsPanel)
        }

        content.add(Box.createVerticalStrut(2))
        content.add(ApprovalLinks(sessionLabel, ::approve, ::reject))

        add(content, BorderLayout.CENTER)
    }

    private fun approve(auto: Boolean) {
        onApprove(auto)
        removeSelf()
    }

    private fun reject() {
        onReject()
        removeSelf()
    }

    private fun removeSelf() {
        isVisible = false
        parent?.remove(this)
        parent?.revalidate()
        parent?.repaint()
    }

    private fun createDetailsArea(text: String): JBTextArea {
        return JBTextArea(text).apply {
            isEditable = false
            isFocusable = true
            lineWrap = true
            wrapStyleWord = false
            isOpaque = false
            font = JBUI.Fonts.label()
            foreground = com.intellij.util.ui.UIUtil.getLabelForeground()
            border = JBUI.Borders.emptyRight(12)
        }
    }
}

internal class ApprovalLinks(
    sessionLabel: String?,
    approve: (Boolean) -> Unit,
    reject: () -> Unit,
    viewDiff: (() -> Unit)? = null
) : JPanel(WrapLayout(FlowLayout.LEADING, 0, JBUI.scale(2))) {
    init {
        isOpaque = false
        if (viewDiff != null) {
            add(ActionLink("View Diff") { viewDiff() }.apply {
                border = JBUI.Borders.emptyRight(12)
            })
        }
        add(JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
            isOpaque = false
            if (sessionLabel != null) border = JBUI.Borders.emptyRight(12)
            add(ActionLink(CodeGPTBundle.get("ui.approval.accept")) { approve(false) })
            add(JBLabel(" | ").apply { foreground = JBUI.CurrentTheme.Label.disabledForeground() })
            add(ActionLink(CodeGPTBundle.get("ui.approval.reject")) { reject() })
        })
        if (sessionLabel != null) {
            add(ActionLink(sessionLabel) { approve(true) })
        }
    }

    override fun getMinimumSize() = Dimension(0, preferredSize.height)

    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        val resized = width != this.width
        super.setBounds(x, y, width, height)
        if (resized && height != preferredSize.height) revalidate()
    }
}
