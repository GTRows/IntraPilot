// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.queue

import com.intellij.ui.JBColor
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
        val contentPanel = JBPanel<JBPanel<*>>().apply {
            layout = BorderLayout()
            isOpaque = false
            border = JBUI.Borders.empty(8, 12)
        }

        val messagesPanel = JBPanel<JBPanel<*>>().apply {
            layout = BorderLayout()
            isOpaque = false
        }

        val count = queuedMessages.size
        val labelText = CodeGPTBundle.get("ui.agent.queue.title", count.toString())

        val label = JBLabel(labelText).apply {
            font = JBUI.Fonts.smallFont().deriveFont(Font.BOLD)
            foreground = JBColor(0x808080, 0x808080)
            border = JBUI.Borders.empty(0, 0, 4, 0)
        }

        messagesPanel.add(label, BorderLayout.NORTH)

        val messagesContentPanel = JBPanel<JBPanel<*>>().apply {
            layout = java.awt.GridBagLayout()
            isOpaque = false
        }

        for ((index, message) in queuedMessages.withIndex()) {
            val preview = message.prompt.take(160).replace('\n', ' ').replace('\r', ' ')
            val messageLabel = JBLabel("${index + 1}. $preview").apply {
                font = JBUI.Fonts.smallFont()
                border = JBUI.Borders.empty(2, 0, 2, 6)
                minimumSize = java.awt.Dimension(0, preferredSize.height)
            }
            val gbc = java.awt.GridBagConstraints().apply {
                gridx = 0
                gridy = index * 3
                gridwidth = java.awt.GridBagConstraints.REMAINDER
                weightx = 1.0
                fill = java.awt.GridBagConstraints.HORIZONTAL
            }
            messagesContentPanel.add(messageLabel, gbc)
            gbc.gridwidth = 1
            gbc.gridy++
            gbc.gridx = -1
            gbc.weightx = 0.0
            gbc.insets = JBUI.insetsLeft(6)
            fun action(key: String, handle: (UUID) -> Unit) {
                gbc.gridx++
                val link = ActionLink(if (key.startsWith("ui.")) CodeGPTBundle.get(key) else key) { handle(message.id) }
                link.font = JBUI.Fonts.smallFont()
                messagesContentPanel.add(link, gbc)
            }
            action("Take back", onEdit)
            change?.let { action("Edit", it) }
            onMove?.let { move ->
                if (index > 0) action("Up") { move(it, -1) }
                if (index < queuedMessages.lastIndex) action("Down") { move(it, 1) }
            }
            gbc.gridy++
            gbc.gridx = -1
            action("ui.agent.queue.remove", onRemove)
            onSteer?.let { action("ui.agent.queue.steer", it) }
            action(if (paused) "Run next" else "ui.agent.queue.run", onRunNow)
        }

        val scrollPane = JBScrollPane(messagesContentPanel).apply {
            verticalScrollBarPolicy = JBScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED
            horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
            border = null
            isOpaque = false
            viewport.isOpaque = false
        }

        scrollPane.preferredSize = java.awt.Dimension(0, minOf(messagesContentPanel.preferredSize.height, JBUI.scale(182)))
        messagesPanel.add(scrollPane, BorderLayout.CENTER)
        contentPanel.add(messagesPanel, BorderLayout.CENTER)
        add(contentPanel, BorderLayout.CENTER)
    }

}