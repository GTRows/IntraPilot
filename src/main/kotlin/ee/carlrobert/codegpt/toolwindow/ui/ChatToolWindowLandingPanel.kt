// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.ui

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.settings.prompts.ChatActionsState
import ee.carlrobert.codegpt.ui.PilotIcon
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal class WelcomeActionButton(text: String, icon: PilotIcon) : JButton(text, icon) {
    init {
        alignmentX = CENTER_ALIGNMENT
        horizontalAlignment = LEADING
        iconTextGap = JBUI.scale(10)
        isBorderPainted = false
        isContentAreaFilled = false
        isRolloverEnabled = true
        isOpaque = false
        border = JBUI.Borders.empty(0, 14)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }
    override fun getPreferredSize() = JBUI.size(268, 39)
    override fun getMaximumSize() = preferredSize
    override fun paintComponent(g: Graphics) {
        val graphics = g.create() as Graphics2D
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        graphics.color = if (model.isRollover || model.isPressed || hasFocus())
            JBColor(0xDCE9FF, 0x354765) else JBColor(0xEBEDF1, 0x393B40)
        graphics.fillRoundRect(0, 0, width, height, JBUI.scale(14), JBUI.scale(14))
        graphics.dispose()
        super.paintComponent(g)
    }
}

class ChatToolWindowLandingPanel(onAction: (LandingPanelAction, Point) -> Unit) : ResponseMessagePanel() {

    init {
        val choices = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = JBUI.Borders.emptyTop(20)
        }
        choices.add(JBLabel(CodeGPTBundle.get("ui.chat.welcome")).apply {
            alignmentX = CENTER_ALIGNMENT
            font = font.deriveFont(java.awt.Font.BOLD, font.size2D + 5)
        })
        choices.add(Box.createVerticalStrut(JBUI.scale(6)))
        choices.add(JBLabel(CodeGPTBundle.get("ui.chat.selectionHint")).apply {
            alignmentX = CENTER_ALIGNMENT
            foreground = UIUtil.getContextHelpForeground()
        })
        choices.add(Box.createVerticalStrut(JBUI.scale(20)))
        for ((action, icon) in listOf(
            LandingPanelAction.EXPLAIN to PilotIcon.CHAT,
            LandingPanelAction.WRITE_TESTS to PilotIcon.RUN,
            LandingPanelAction.FIND_BUGS to PilotIcon.SEARCH
        )) {
            choices.add(WelcomeActionButton(action.userMessage, icon).apply {
                addActionListener { onAction(action, locationOnScreen) }
            })
            choices.add(Box.createVerticalStrut(JBUI.scale(6)))
        }
        addContent(choices)
    }
}

enum class LandingPanelAction(
    val label: String,
    val userMessage: String,
    val prompt: String
) {
    FIND_BUGS(
        "Find Bugs",
        "Find bugs in this code",
        ChatActionsState.DEFAULT_FIND_BUGS_PROMPT
    ),
    WRITE_TESTS(
        "Write Tests",
        "Write unit tests for this code",
        ChatActionsState.DEFAULT_WRITE_TESTS_PROMPT
    ),
    EXPLAIN(
        "Explain",
        "Explain the selected code",
        ChatActionsState.DEFAULT_EXPLAIN_PROMPT
    )
}
