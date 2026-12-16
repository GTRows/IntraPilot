// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.chat.editor.actions

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.CustomComponentAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.AnActionLink
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.util.EditorUtil
import javax.swing.JComponent

class AutoApplyAction(
    private val project: Project,
    private val toolwindowEditor: EditorEx,
    private val filePath: String?,
    private val virtualFile: VirtualFile?,
    private val onApply: (AnActionLink) -> Unit,
) : CustomComponentAction, AnAction(
    CodeGPTBundle.get("shared.apply"),
    CodeGPTBundle.get("inlineEdit.apply.description"),
    AllIcons.Actions.Execute
) {

    private val anActionLink: AnActionLink = AnActionLink(CodeGPTBundle.get("shared.apply"), this).apply {
        icon = AllIcons.Actions.Execute
        border = JBUI.Borders.empty(0, 4)
    }

    private data class Target(val file: VirtualFile, val path: String)
    private data class Check(val target: Target, val fileStamp: Long, val documentStamp: Long?, val snippetStamp: Long)
    private data class Result(val check: Check, val changed: Boolean)

    private companion object {
        val targetKey = Key.create<Target>("IntraPilot.ApplyTarget")
    }

    private var displayedTarget: Target? = null

    // Presentation only. The click handler resolves and validates the file again.
    @Volatile
    private var lastResult: Result? = null

    override fun actionPerformed(e: AnActionEvent) {
        val target = displayedTarget ?: return
        if (project.isDisposed || toolwindowEditor.isDisposed || !target.file.isValid ||
            !target.file.isWritable || target.path != target.file.path) return
        if (virtualFile == null && EditorUtil.getSelectedEditorFile(project) != target.file) return
        onApply(anActionLink)
    }

    override fun update(e: AnActionEvent) {
        val presentation = e.presentation
        presentation.isEnabledAndVisible = false
        presentation.putClientProperty(targetKey, null)
        if (project.isDisposed || toolwindowEditor.isDisposed) return
        val file = virtualFile ?: if (filePath == null) {
            e.updateSession.compute(this, "selectedFile", ActionUpdateThread.EDT) {
                EditorUtil.getSelectedEditorFile(project)
            } ?: return
        } else return
        if (!file.isValid || !file.isInLocalFileSystem || !file.isWritable || file.isDirectory) return

        val target = Target(file, file.path)
        val snippet = toolwindowEditor.document
        val document = if (virtualFile != null) FileDocumentManager.getInstance().getCachedDocument(file) else null
        val check = Check(target, file.modificationStamp, document?.modificationStamp,
            if (virtualFile != null) snippet.modificationStamp else 0L)
        val result = lastResult?.takeIf { it.check == check } ?: run {
            // A synchronous final update must never fall back to disk I/O on the UI thread.
            if (ApplicationManager.getApplication().isDispatchThread) return
            if (ModelFileAccess.projectPath(project, target.path) == null) return
            val changed = if (virtualFile == null) true else {
                val source = document ?: FileDocumentManager.getInstance().getDocument(file) ?: return
                !source.immutableCharSequence.trim().contentEquals(snippet.immutableCharSequence.trim())
            }
            Result(check, changed).also { lastResult = it }
        }

        presentation.text = if (virtualFile == null) CodeGPTBundle.get("inlineEdit.apply.toFile", file.name)
            else CodeGPTBundle.get("shared.apply")
        presentation.description = if (result.changed) CodeGPTBundle.get("inlineEdit.apply.changesTo", file.name)
            else CodeGPTBundle.get("inlineEdit.apply.noChanges")
        presentation.putClientProperty(targetKey, target)
        presentation.isVisible = true
        presentation.isEnabled = result.changed
    }

    override fun createCustomComponent(presentation: Presentation, place: String): JComponent {
        updateCustomComponent(anActionLink, presentation)
        return anActionLink
    }

    override fun updateCustomComponent(component: JComponent, presentation: Presentation) {
        displayedTarget = if (presentation.isEnabledAndVisible) presentation.getClientProperty(targetKey) else null
        anActionLink.text = presentation.text
        anActionLink.toolTipText = presentation.description
        anActionLink.isEnabled = displayedTarget != null
        anActionLink.isVisible = presentation.isVisible
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
