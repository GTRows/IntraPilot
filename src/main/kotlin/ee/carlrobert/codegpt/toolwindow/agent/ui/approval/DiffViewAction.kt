// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui.approval

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import ee.carlrobert.codegpt.util.ApplicationUtil

object DiffViewAction {

    fun showDiff(filePath: String, project: Project) {
        val virtualFile = VirtualFileManager.getInstance().findFileByUrl("file://$filePath")
        if (virtualFile != null) {
            val contentFactory = DiffContentFactory.getInstance()
            val currentContent = contentFactory.create(project, virtualFile)
            val emptyContent = contentFactory.createEmpty()

            val diffRequest = SimpleDiffRequest(
                "Changes in ${virtualFile.name}",
                emptyContent,
                currentContent,
                "Before",
                "After"
            )

            DiffManager.getInstance().showDiff(project, diffRequest)
        }
    }

    fun showDiff(filePath: String, before: String, after: String, title: String, project: Project?) {
        val proj = project ?: ApplicationUtil.findCurrentProject() ?: return
        DiffManager.getInstance().showDiff(proj, snapshotRequest(proj, filePath, before, after, title))
    }

    internal fun snapshotRequest(
        project: Project,
        filePath: String,
        before: String,
        after: String,
        title: String,
        leftTitle: String = "Before",
        rightTitle: String = "After"
    ): SimpleDiffRequest {
        val name = filePath.substringAfterLast('/').substringAfterLast('\\')
        val type = FileTypeManager.getInstance().getFileTypeByFileName(name)
            .takeUnless { it == FileTypes.UNKNOWN || it.isBinary } ?: FileTypes.PLAIN_TEXT
        val factory = DiffContentFactory.getInstance()
        fun snapshot(text: String) = factory.create(
            project,
            EditorFactory.getInstance().createDocument(text).apply { setReadOnly(true) },
            type
        )
        return SimpleDiffRequest(title, snapshot(before), snapshot(after), leftTitle, rightTitle)
    }
}
