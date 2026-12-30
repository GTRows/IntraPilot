// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.queue

import ee.carlrobert.codegpt.ui.PilotIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.CodeGPTBundle
import java.util.UUID
import ee.carlrobert.codegpt.conversations.message.QueuedMessage
import java.awt.BorderLayout
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.JPanel

class QueuedMessagePanel(
    private val queuedMessages: List<QueuedMessage>,
    private val onEdit: (UUID) -> Unit,
    private val onRemove: (UUID) -> Unit,
    private val onRunNow: (UUID) -> Unit,
    private val onSteer: ((UUID) -> Unit)? = null,
    private val onMove: ((UUID, Int) -> Unit)? = null,
    private val paused: Boolean = false,
    private val change: ((UUID) -> Unit)? = null
) : JBPanel<QueuedMessagePanel>() {

    init {
        layout = BorderLayout()
        background = JBUI.CurrentTheme.ToolWindow.background()
        border = BorderFactory.createCompoundBorder(
            JBUI.Borders.empty(2, 0),
            BorderFactory.createLineBorder(
                JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground(),
                1
            )
        )
        setupUI()
    }

    private fun setupUI() {
        val rows = object : JPanel(), javax.swing.Scrollable {
            override fun getPreferredScrollableViewportSize() = preferredSize
            override fun getScrollableUnitIncrement(r: java.awt.Rectangle, axis: Int, direction: Int) = JBUI.scale(24)
            override fun getScrollableBlockIncrement(r: java.awt.Rectangle, axis: Int, direction: Int) = r.height
            override fun getScrollableTracksViewportWidth() = true
            override fun getScrollableTracksViewportHeight() = false
        }.apply {
            isOpaque = false
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
        }
        queuedMessages.forEachIndexed { index, message ->
            val row = JPanel(BorderLayout(6, 2)).apply {
                isOpaque = false
                border = JBUI.Borders.empty(4, 6)
            }
            val preview = message.prompt.take(160).replace('\n', ' ').replace('\r', ' ')
            row.add(JBLabel("${index + 1}. $preview").apply {
                minimumSize = java.awt.Dimension(0, preferredSize.height)
            }, BorderLayout.CENTER)
            fun link(text: String, callback: (UUID) -> Unit) = ActionLink(text) {
                callback(message.id)
            }.apply { font = JBUI.Fonts.smallFont() }
            row.add(link(CodeGPTBundle.get(if (paused) "ui.queue.runNext" else "ui.agent.queue.run"), onRunNow)
                .apply { icon = PilotIcon.RUN }, BorderLayout.EAST)
            val tools = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEADING, 3, 0)).apply {
                isOpaque = false
                add(link(CodeGPTBundle.get("ui.queue.takeBack"), onEdit))
                if (!paused && onSteer != null) add(link(CodeGPTBundle.get(if (message.steering) "ui.queue.separate" else "ui.agent.queue.steer"), onSteer))
                add(link(CodeGPTBundle.get("ui.agent.queue.remove"), onRemove))
            }
            val menu = javax.swing.JPopupMenu()
            fun item(title: String, symbol: javax.swing.Icon, action: () -> Unit) {
                menu.add(javax.swing.JMenuItem(title, symbol).apply { addActionListener { action() } })
            }
            change?.let { edit -> item(CodeGPTBundle.get("ui.agent.queue.edit"), PilotIcon.EDIT) { edit(message.id) } }
            onMove?.let { move ->
                if (index > 0) item(CodeGPTBundle.get("ui.queue.up"), PilotIcon.UP) { move(message.id, -1) }
                if (index < queuedMessages.lastIndex) item(CodeGPTBundle.get("ui.queue.down"), PilotIcon.DOWN) { move(message.id, 1) }
            }
            row.add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(tools, BorderLayout.CENTER)
                if (menu.componentCount > 0) add(javax.swing.JButton(PilotIcon.MORE).apply {
                    toolTipText = CodeGPTBundle.get("ui.agent.moreActions")
                    accessibleContext.accessibleName = toolTipText
                    isContentAreaFilled = false
                    border = JBUI.Borders.empty(2)
                    preferredSize = JBUI.size(26, 20)
                    addActionListener { menu.show(this, 0, height) }
                }, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
            rows.add(row)
        }
        val title = when {
            paused || queuedMessages.all { it.held } -> "ui.queue.paused"
            queuedMessages.any { it.steering } -> "ui.queue.guidanceTitle"
            queuedMessages.any { it.held } -> "ui.queue.mixed"
            else -> "ui.queue.auto"
        }
        add(JBLabel(CodeGPTBundle.get(title, queuedMessages.size.toString())).apply {
            font = JBUI.Fonts.smallFont().deriveFont(Font.BOLD)
            border = JBUI.Borders.empty(4, 6, 0, 6)
        }, BorderLayout.NORTH)
        add(JBScrollPane(rows).apply {
            horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            border = null
            viewport.isOpaque = false
            isOpaque = false
            preferredSize = java.awt.Dimension(0, minOf(rows.preferredSize.height, JBUI.scale(98)))
        }, BorderLayout.CENTER)
    }

}
