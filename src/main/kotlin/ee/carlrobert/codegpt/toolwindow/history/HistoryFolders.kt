// Modified by the IntraPilot contributors.
package ee.carlrobert.codegpt.toolwindow.history

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.ui.Messages
import javax.swing.JComponent

object HistoryFolders {
    private fun key(id: String) = "intrapilot.history.folder.$id"

    fun label(id: String): String = PropertiesComponent.getInstance().getValue(key(id)).orEmpty()

    fun title(id: String, text: String): String = label(id).let { if (it.isBlank()) text else "[$it] $text" }

    @JvmStatic
    fun clear(id: String) = PropertiesComponent.getInstance().unsetValue(key(id))

    internal fun assign(id: String, input: String): Boolean {
        val value = input.trim()
        if (value.length > 40 || value.any { it.isISOControl() || it == '<' || it == '>' }) return false
        if (value.isEmpty()) clear(id) else PropertiesComponent.getInstance().setValue(key(id), value)
        return true
    }

    fun choose(parent: JComponent, id: String): Boolean {
        val input = Messages.showInputDialog(
            parent, "Folder name (leave empty to remove)", "History Folder", null, label(id), null
        ) ?: return false
        if (assign(id, input)) return true
        Messages.showErrorDialog(parent, "Use up to 40 plain text characters without angle brackets.", "History Folder")
        return false
    }
}
