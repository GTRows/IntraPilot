// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.textarea.header.tag

import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.SelectionModel
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import ee.carlrobert.codegpt.diagnostics.DiagnosticsFilter
import ee.carlrobert.codegpt.settings.prompts.PersonaDetails
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import java.util.*
import javax.swing.Icon

@Serializable
sealed class TagDetails(
    val name: String,
    val icon: Icon? = null,
    @Contextual
    val id: UUID = UUID.randomUUID(),
    val createdOn: Long = System.currentTimeMillis(),
    val isRemovable: Boolean = true
) {

    var selected: Boolean = true

    abstract fun getTooltipText(): String?

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TagDetails) return false
        return id == other.id
    }

    override fun hashCode(): Int {
        return id.hashCode()
    }
}

class EditorTagDetails(val virtualFile: VirtualFile, isRemovable: Boolean = true) :
    TagDetails(virtualFile.name, virtualFile.fileType.icon, isRemovable = isRemovable) {

    private val type: String = "EditorTagDetails"

    override fun getTooltipText(): String = virtualFile.path

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as EditorTagDetails

        if (virtualFile != other.virtualFile) return false
        if (type != other.type) return false

        return true
    }

    override fun hashCode(): Int =
        31 * virtualFile.hashCode() + type.hashCode()

}

class FileTagDetails(val virtualFile: VirtualFile) :
    TagDetails(virtualFile.name, virtualFile.fileType.icon) {

    private val type: String = "FileTagDetails"

    override fun getTooltipText(): String = virtualFile.path

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as FileTagDetails

        if (virtualFile != other.virtualFile) return false
        if (type != other.type) return false

        return true
    }

    override fun hashCode(): Int =
        31 * virtualFile.hashCode() + type.hashCode()
}

private fun SelectionModel.selectedLines(): IntRange? {
    if (!hasSelection() || editor.isDisposed || editor.caretModel.caretCount != 1 || selectionEnd <= selectionStart) return null
    val document = editor.document
    return (document.getLineNumber(selectionStart) + 1)..(document.getLineNumber(selectionEnd - 1) + 1)
}

data class SelectionTagDetails internal constructor(
    val virtualFile: VirtualFile,
    val selectedText: String?,
    internal val lines: IntRange?,
    internal val exactRange: Boolean = false
) : TagDetails(
    virtualFile.name + (lines?.let { " (" + it.first + "-" + it.last + ")" } ?: ""),
    AllIcons.Actions.PinTab
) {
    constructor(virtualFile: VirtualFile, selectionModel: SelectionModel) :
        this(virtualFile, selectionModel.selectedText, selectionModel.selectedLines())

    override fun getTooltipText(): String = virtualFile.path
}

class EditorSelectionTagDetails(
    val virtualFile: VirtualFile,
    val selectionModel: SelectionModel
) : TagDetails(
    virtualFile.name,
    virtualFile.fileType.icon
) {
    var selectedText: String? = selectionModel.selectedText
        private set
    internal val lines = selectionModel.selectedLines()
    internal val label = lines?.let { virtualFile.name + ":" + it.first + "-" + it.last } ?: virtualFile.name

    internal fun snapshot() = SelectionTagDetails(virtualFile, selectedText, lines)

    override fun getTooltipText(): String = virtualFile.path

    override fun equals(other: Any?): Boolean {
        if (other === null) return false
        return other::class == this::class
    }

    override fun hashCode(): Int {
        return this::class.hashCode()
    }
}

internal class ComposerSymbolTagDetails(
    label: String,
    private val relativePath: String,
    val pointer: com.intellij.psi.SmartPsiElementPointer<com.intellij.psi.PsiNamedElement>,
    val withCallers: Boolean
) : TagDetails(if (withCallers) "$label + callers" else label, AllIcons.Nodes.Method) {
    override fun getTooltipText(): String = relativePath
}

data class PersonaTagDetails(var personaDetails: PersonaDetails) :
    TagDetails(personaDetails.name, AllIcons.General.User) {
    override fun getTooltipText(): String? = null
}

data class GitCommitTagDetails(
    val commitHash: String,
    val fullMessage: String,
    val repository: String? = null
) : TagDetails((repository?.let { "$it / " } ?: "") + commitHash.take(7), AllIcons.Vcs.CommitNode) {
    override fun getTooltipText(): String = fullMessage
}

class CurrentGitChangesTagDetails(val repository: String? = null) :
    TagDetails(repository?.let { "Changes / $it" } ?: "Current Git Changes", AllIcons.Vcs.CommitNode) {
    override fun getTooltipText(): String? = null
}

data class FolderTagDetails(var folder: VirtualFile) :
    TagDetails(folder.name, AllIcons.Nodes.Folder) {
    override fun getTooltipText(): String = folder.path
}

class WebTagDetails : TagDetails("Web", AllIcons.General.Web) {
    override fun getTooltipText(): String? = null
}



data class ImageTagDetails(val imagePath: String) :
    TagDetails(imagePath.substringAfterLast('/'), AllIcons.FileTypes.Image) {
    override fun getTooltipText(): String = imagePath
}

data class HistoryTagDetails(
    val conversationId: UUID,
    val title: String,
) : TagDetails(title, AllIcons.General.Balloon) {
    override fun getTooltipText(): String? = null
}

class EmptyTagDetails : TagDetails("") {
    override fun getTooltipText(): String? = null
}

class CodeAnalyzeTagDetails : TagDetails("Code Analyze", AllIcons.Actions.DependencyAnalyzer) {
    override fun getTooltipText(): String? = null
}

data class DiagnosticsTagDetails(
    val virtualFile: VirtualFile,
    val filter: DiagnosticsFilter = DiagnosticsFilter.ALL
) : TagDetails("${virtualFile.name} Problems (${filter.displayName})", AllIcons.General.InspectionsEye) {
    override fun getTooltipText(): String = "${virtualFile.path} (${filter.displayName})"
}

data class SelectedProblemTagDetails(
    val virtualFile: VirtualFile,
    val relativePath: String,
    val line: Int,
    val column: Int,
    val severity: String?,
    val description: String,
) : TagDetails("Problem: ${virtualFile.name}", AllIcons.General.InspectionsEye) {
    val location: String
        get() = buildString {
            append(relativePath)
            if (line >= 0) {
                append(':').append(line + 1)
                if (column >= 0) append(':').append(column + 1)
            }
        }

    override fun getTooltipText(): String = "$location — $description"
}
