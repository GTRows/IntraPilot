// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui.approval

sealed interface ToolApprovalPayload

data class BashPayload(
    val command: String,
    val description: String?
) : ToolApprovalPayload

data class WritePayload(
    val filePath: String,
    val content: String,
    val beforeContent: String,
    val newDirectoryCount: Int = 0
) : ToolApprovalPayload {
    internal val folderPreview: String?
        get() {
            if (newDirectoryCount == 0) return null
            val path = java.nio.file.Path.of(filePath)
            val parent = path.parent
            val folders = parent.subpath(parent.nameCount - newDirectoryCount, parent.nameCount)
            return "Create folders: $folders\nNew file: $filePath"
        }

    internal fun folderPanel() = folderPreview?.let { preview ->
        javax.swing.JTextArea(preview).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = false
            rows = 3
            columns = 32
            caretPosition = 0
        }.let { com.intellij.ui.components.JBScrollPane(it) }
    }
}

data class EditPayload(
    val filePath: String,
    val oldString: String,
    val newString: String,
    val replaceAll: Boolean,
    val proposedContent: String,
    val beforeContent: String,
    val adjusted: Boolean = false
) : ToolApprovalPayload
