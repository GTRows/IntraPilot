package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import java.awt.BorderLayout
import javax.swing.JPanel

internal fun reviewChoice(project: Project, message: String, heading: String, choices: Array<String>): Int {
    val items = ComboBox(choices)
    val dialog = object : DialogWrapper(project) {
        init {
            title = heading
            init()
        }
        override fun getPreferredFocusedComponent() = items
        override fun createCenterPanel() = JPanel(BorderLayout(0, 8)).apply {
            add(JBLabel(message).apply { putClientProperty("html.disable", true) }, BorderLayout.NORTH)
            add(items, BorderLayout.CENTER)
        }
    }
    return if (dialog.showAndGet()) items.selectedIndex else -1
}
