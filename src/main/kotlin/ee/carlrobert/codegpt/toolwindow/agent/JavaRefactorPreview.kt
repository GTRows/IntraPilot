package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.psi.*
import com.intellij.refactoring.changeSignature.JavaChangeSignatureDialog
import com.intellij.refactoring.extractMethod.ExtractMethodProcessor
import com.intellij.refactoring.rename.RenameDialog
import com.intellij.ui.components.JBScrollPane
import javax.swing.JTextArea

internal fun javaDeclaration(file: PsiJavaFile, caret: Int): PsiNameIdentifierOwner? {
    if (caret !in 0 until file.textLength) return null
    val token = file.findElementAt(caret) as? PsiIdentifier ?: return null
    return (token.parent as? PsiNameIdentifierOwner)?.takeIf {
        it.nameIdentifier == token && (it is PsiVariable || it is PsiMethod && !it.isConstructor)
    }
}

internal fun extractionStatements(file: PsiJavaFile, start: Int, end: Int): Array<PsiElement> {
    if (start < 0 || end > file.textLength || end <= start || end - start > 24_000) return emptyArray()
    val text = file.viewProvider.contents
    var from = start
    var until = end
    while (from < until && text[from].isWhitespace()) from++
    while (until > from && text[until - 1].isWhitespace()) until--
    if (from == until) return emptyArray()
    val first = generateSequence(file.findElementAt(from)) { it.parent }
        .filterIsInstance<PsiStatement>()
        .firstOrNull { it.parent is PsiCodeBlock && it.textRange.startOffset == from } ?: return emptyArray()
    val statements = (first.parent as PsiCodeBlock).statements
    val left = statements.indexOf(first)
    val right = statements.indexOfFirst { it.textRange.endOffset == until }
    if (left < 0 || right < left) return emptyArray()
    return Array(right - left + 1) { statements[left + it] }
}

internal class RenameDraftDialog(project: Project, symbol: PsiNameIdentifierOwner, editor: Editor) :
    RenameDialog(project, symbol, symbol, editor) {
    var proposed: String? = null
        private set

    init {
        title = "Rename preview only - code references"
        setRefactorButtonText("Preview usages")
    }

    override fun hasPreviewButton() = false

    override fun performRename(newName: String) {
        proposed = newName
        close(OK_EXIT_CODE)
    }
}

internal class SignatureDraftDialog(project: Project, method: PsiMethod) :
    JavaChangeSignatureDialog(project, method, false, method) {
    var proposed: String? = null
        private set

    init {
        title = "Change Signature - preview only"
        setRefactorButtonText("Review proposed signature")
    }

    override fun hasPreviewButton() = false

    override fun doAction() {
        if (myParametersTable?.cellEditor?.stopCellEditing() == false) return
        val problem = validateAndCommitData()
        if (problem != null) {
            if (problem.isNotBlank()) Messages.showErrorDialog(contentPane, "Check the method signature.", title)
            return
        }
        proposed = calculateSignature()
        close(OK_EXIT_CODE)
    }
}

internal class ExtractDraftProcessor(project: Project, editor: Editor, statements: Array<PsiElement>) :
    ExtractMethodProcessor(project, editor, statements, null, "Extract Method - preview only",
        "extracted", "refactoring.extractMethod") {
    fun signature(): String = runReadAction {
        val arguments = myVariableDatum.orEmpty().filter { it.passAsParameter }
            .joinToString(", ") { it.type.presentableText + " " + it.name }
        listOfNotNull(myMethodVisibility?.ifBlank { "package-private" }, "static".takeIf { isStatic },
            returnType?.presentableText, "$methodName($arguments)").joinToString(" ")
    }
}

internal fun safeRefactorDraft(text: String): Boolean = text.isNotBlank() && text.length <= 4096 &&
    text.none { it.isISOControl() && it !in "\n\t" } && !text.contains("://")

internal class RefactorDraftPreview(project: Project, private val draft: String) : DialogWrapper(project) {
    init {
        title = "Review Build draft - nothing will be applied or sent"
        setOKButtonText("Add to Build draft")
        init()
    }

    override fun createCenterPanel() = JBScrollPane(JTextArea(draft, 12, 72).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        caretPosition = 0
    })
}
