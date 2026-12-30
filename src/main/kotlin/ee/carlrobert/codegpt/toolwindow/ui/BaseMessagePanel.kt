// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.ui

import com.intellij.icons.AllIcons.Actions
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.ui.JBPopupMenu
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.toolwindow.chat.editor.actions.CopyAction
import ee.carlrobert.codegpt.ui.IconActionButton
import ee.carlrobert.codegpt.ui.PilotIcon
import java.awt.FlowLayout
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel

abstract class BaseMessagePanel : BorderLayoutPanel() {

    private class MenuAction(val code: String, val title: String, val icon: Icon, val run: () -> Unit)

    private val headerPanel = BorderLayoutPanel()
    private val iconsWrapper = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0))
    private val secondary = mutableListOf<MenuAction>()
    private var disabledCodes = emptySet<String>()

    protected val body: Body = Body()

    init {
        setupUI()
    }

    protected abstract fun createDisplayNameLabel(): JBLabel

    protected fun addIconActionButton(iconActionButton: IconActionButton) {
        addHeaderRightComponent(iconActionButton)
    }

    protected fun addHeaderRightComponent(component: JComponent) {
        val index = iconsWrapper.componentCount - if (secondary.isEmpty()) 0 else 1
        iconsWrapper.add(component, index)
    }

    internal fun addMenuAction(code: String, title: String, icon: Icon, run: () -> Unit) {
        if (secondary.isEmpty()) {
            val more = object : AnAction(CodeGPTBundle.get("ui.agent.moreActions"), null, PilotIcon.MORE) {
                override fun actionPerformed(e: AnActionEvent) {
                    val anchor = iconsWrapper.getComponent(iconsWrapper.componentCount - 1)
                    val menu = createMessageMenu()
                    menu.show(anchor, anchor.width - menu.preferredSize.width, anchor.height)
                }
            }
            iconsWrapper.add(IconActionButton(more, "MESSAGE_MORE").apply { isFocusable = true })
        }
        secondary.add(MenuAction(code, title, icon, run))
    }

    internal fun createMessageMenu() = JBPopupMenu().apply {
        secondary.sortedBy { it.code == "DELETE" }.forEach { action ->
            if (action.code in setOf("DELETE", "UNDO_PROMPT") && componentCount > 0) addSeparator()
            add(JMenuItem(action.title, action.icon).apply {
                putClientProperty("actionCode", action.code)
                isEnabled = iconsWrapper.isEnabled && action.code !in disabledCodes
                addActionListener {
                    if (action.code !in disabledCodes && iconsWrapper.isEnabled) action.run()
                }
            })
        }
    }

    fun enableAllActions(enabled: Boolean) {
        if (enabled) disabledCodes = emptySet()
        iconsWrapper.isEnabled = enabled
        iconsWrapper.components.forEach { it.isEnabled = enabled }
    }

    fun disableActions(actionCodes: List<String>) {
        disabledCodes = disabledCodes + actionCodes
        iconsWrapper.components.filterIsInstance<IconActionButton>()
            .filter { it.getClientProperty("actionCode") in disabledCodes }
            .forEach { it.isEnabled = false }
    }

    fun addCopyAction(onCopy: Runnable) {
        addIconActionButton(
            IconActionButton(
                object : AnAction(
                    CodeGPTBundle.get("shared.copyMessageContents"),
                    CodeGPTBundle.get("shared.copyToClipboard"),
                    Actions.Copy
                ) {
                    override fun actionPerformed(event: AnActionEvent) {
                        onCopy.run()
                        CopyAction.showCopyBalloon(event)
                    }
                },
                "COPY"
            )
        )
    }

    fun addHeaderAction(action: AnAction, actionCode: String) {
        addIconActionButton(IconActionButton(action, actionCode))
    }

    fun addContent(content: JComponent) {
        body.addContent(content)
    }

    fun updateContent(content: JComponent) {
        body.updateContent(content)
    }

    fun getContent(): JComponent = body.content

    private fun setupUI() {
        headerPanel.apply {
            isOpaque = false
            border = JBUI.Borders.empty(12, 8, 4, 8)

            addToCenter(createDisplayNameLabel().apply {
                name = "message.author"
                toolTipText = text
            })
            addToRight(iconsWrapper)
        }
        iconsWrapper.apply {
            name = "message.actions"
            isOpaque = false
        }

        addToTop(headerPanel)
        addToCenter(body)
    }

    protected class Body : BorderLayoutPanel() {
        var content: JComponent = BorderLayoutPanel()
            private set

        init {
            border = JBUI.Borders.empty(4, 8, 8, 8)
            isOpaque = false
        }

        fun addContent(component: JComponent) {
            content = component
            addToCenter(component)
        }

        fun updateContent(component: JComponent) {
            removeAll()
            revalidate()
            repaint()
            addContent(component)
        }
    }
}
