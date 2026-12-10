// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.dnd

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.ui.textarea.UserInputPanel
import java.awt.GraphicsEnvironment
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.dnd.*
import java.io.File
import java.net.URI
import javax.swing.JComponent

object FileDragAndDrop {
    fun install(
        project: Project,
        component: JComponent,
        highlightTarget: JComponent = component,
        onFilesDropped: (List<VirtualFile>) -> Unit
    ) {
        val appHeadless = try {
            ApplicationManager.getApplication()?.isHeadlessEnvironment == true
        } catch (_: Throwable) {
            false
        }
        if (GraphicsEnvironment.isHeadless() || appHeadless) return
        DropTarget(component, DnDConstants.ACTION_COPY, object : DropTargetAdapter() {
            override fun dragEnter(dragEvent: DropTargetDragEvent) {
                if (canImport(dragEvent.currentDataFlavors)) {
                    dragEvent.acceptDrag(DnDConstants.ACTION_COPY)
                    setHighlight(highlightTarget, true)
                } else dragEvent.rejectDrag()
            }

            override fun drop(dropEvent: DropTargetDropEvent) {
                try {
                    if (!canImport(dropEvent.currentDataFlavors)) {
                        dropEvent.rejectDrop()
                        return
                    }
                    dropEvent.acceptDrop(DnDConstants.ACTION_COPY)
                    val files = extractVirtualFiles(project, dropEvent.transferable)
                    if (files.isNotEmpty()) onFilesDropped(files)
                    dropEvent.dropComplete(files.isNotEmpty())
                } finally {
                    setHighlight(highlightTarget, false)
                }
            }

            override fun dragExit(dte: DropTargetEvent) {
                setHighlight(highlightTarget, false)
            }
        }, true)
    }

    internal fun canImport(flavors: Array<DataFlavor>): Boolean {
        return flavors.any {
            it == DataFlavor.javaFileListFlavor
                    || it == DataFlavor.stringFlavor
                    || isUriListFlavor(it)
        }
    }

    private fun isUriListFlavor(flavor: DataFlavor): Boolean {
        return flavor.primaryType.equals("text", true) && flavor.subType.equals("uri-list", true)
    }

    internal fun extractVirtualFiles(project: Project, transferable: Transferable): List<VirtualFile> {
        val access = runCatching { ProjectFileAccess(project.basePath) }.getOrNull() ?: return emptyList()
        return extractFiles(transferable).mapNotNull { file ->
            val allowed = runCatching { access.resolve(file.path) }.getOrNull() ?: return@mapNotNull null
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(allowed)
        }.distinct()
    }

    internal fun isFileDrop(transferable: Transferable): Boolean {
        if (transferable.transferDataFlavors.any { it == DataFlavor.javaFileListFlavor || isUriListFlavor(it) }) {
            return true
        }
        return runCatching {
            transferable.isDataFlavorSupported(DataFlavor.stringFlavor) &&
                (transferable.getTransferData(DataFlavor.stringFlavor) as? String)
                    ?.lineSequence()?.any { it.trimStart().startsWith("file:", ignoreCase = true) } == true
        }.getOrDefault(false)
    }

    internal fun extractFiles(transferable: Transferable): List<File> {
        val nativeFiles = runCatching {
            if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                (transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<*>)?.filterIsInstance<File>()
            } else null
        }.getOrNull().orEmpty()
        if (nativeFiles.isNotEmpty()) return nativeFiles.filter(File::isAbsolute).distinct()

        val flavor = transferable.transferDataFlavors.firstOrNull(::isUriListFlavor)
            ?: DataFlavor.stringFlavor.takeIf(transferable::isDataFlavorSupported)
            ?: return emptyList()
        return runCatching {
            flavor.getReaderForText(transferable).buffered().useLines { lines ->
                lines.map(String::trim).filter { it.startsWith("file:", ignoreCase = true) }
                    .mapNotNull(::localFile).distinct().toList()
            }
        }.getOrDefault(emptyList())
    }

    private fun localFile(text: String): File? = runCatching {
        val uri = URI.create(text)
        if (!uri.authority.isNullOrEmpty() && !uri.authority.equals("localhost", ignoreCase = true)) {
            return@runCatching null
        }
        File(URI("file", null, uri.path, null)).takeIf(File::isAbsolute)
    }.getOrNull()

    private fun setHighlight(component: JComponent, enabled: Boolean) {
        if (component is UserInputPanel) {
            component.setDragActive(enabled)
            return
        }
        val key = "codegpt.dnd.prev.border"
        if (enabled) {
            if (component.getClientProperty(key) == null) component.putClientProperty(
                key,
                component.border
            )
            val focusColor = JBUI.CurrentTheme.Focus.defaultButtonColor()
            val overlay = JBUI.Borders.customLine(focusColor, 1)
            val base = component.getClientProperty(key) as? javax.swing.border.Border
            component.border = JBUI.Borders.merge(base, overlay, true)
        } else {
            val prev = component.getClientProperty(key) as? javax.swing.border.Border
            if (prev != null) {
                component.border = prev
                component.putClientProperty(key, null)
            }
        }
        component.revalidate()
        component.repaint()
    }
}
