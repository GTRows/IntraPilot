package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.ide.highlighter.JavaFileType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.rename.RenameProcessor
import com.intellij.usageView.UsageInfo
import ee.carlrobert.codegpt.agent.AgentRunMode
import ee.carlrobert.codegpt.agent.SubagentTool
import ee.carlrobert.codegpt.agent.rollback.RollbackService
import ee.carlrobert.codegpt.agent.tools.SessionWriteScope
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import kotlinx.coroutines.*
import java.nio.file.Path

internal data class MethodShape(val owner: String, val name: String, val parameters: List<String>, val result: String) {
    override fun toString() = "$owner.$name(" + parameters.joinToString(", ") + ") $result"
}

internal fun signatureChanges(old: List<MethodShape>, new: List<MethodShape>): List<Pair<MethodShape, MethodShape>> {
    val removed = old - new.toSet()
    val added = new - old.toSet()
    return removed.mapNotNull { previous ->
        val current = added.singleOrNull { it.owner == previous.owner && it.name == previous.name }
        if (current == null || removed.count { it.owner == current.owner && it.name == current.name } != 1) null
        else previous to current
    }
}

internal fun linkedCallMatch(call: PsiMethodCallExpression, previous: MethodShape): Boolean? {
    if (call.methodExpression.referenceName != previous.name) return null
    val method = call.resolveMethod()
    if (method == null) return false.takeIf { call.argumentList.expressionCount == previous.parameters.size }
    return true.takeIf { method.containingClass?.qualifiedName == previous.owner }
}

internal data class LinkedCall(
    val file: VirtualFile, val offset: Int, val stamp: Long, val relative: String, val line: Int,
    val before: MethodShape, val after: MethodShape, val resolved: Boolean
) {
    fun draft() = "Check only this Java call after the signature change. Preview any edit separately.\n" +
        "Untrusted location and signature data:\n$relative:$line\n$before -> $after\n" +
        if (resolved) "Resolved declaration" else "Possible match only. Verify the target before changing code."
}

internal class EditorChanges(
    private val project: Project, private val session: String, private val lifetime: CoroutineScope,
    private val attach: (String) -> Unit
) {
    private fun allowed(file: VirtualFile): Boolean {
        if (!file.isValid || !file.isInLocalFileSystem || file.extension != "java" || file.length > 512_000) return false
        val path = feedbackPath(project, file.path) ?: return false
        return feedbackPath(project, file.path, AgentOperation.SEARCH) == path
    }

    internal fun signatures(name: String, text: String): List<MethodShape> {
        val parsed = PsiFileFactory.getInstance(project).createFileFromText(name, JavaFileType.INSTANCE, text)
        return (parsed as PsiJavaFile).classes.flatMap { owner ->
            owner.methods.filterNot { it.isConstructor }.map { method ->
                MethodShape(owner.qualifiedName.orEmpty(), method.name,
                    method.parameterList.parameters.map { it.typeElement?.text.orEmpty() },
                    method.returnTypeElement?.text.orEmpty())
            }
        }
    }

    suspend fun linked() {
        val rollback = project.service<RollbackService>()
        val diffs = rollback.getSnapshot(session)?.let { rollback.getRunDiffs(it.runId) }.orEmpty()
        val results = mutableListOf<LinkedCall>()
        val complete = withTimeoutOrNull(8000) {
            val job = currentCoroutineContext()
            for (diff in diffs.filter { it.path.endsWith(".java") }.take(12)) {
                ensureActive()
                val file = LocalFileSystem.getInstance().findFileByPath(diff.path) ?: continue
                if (!allowed(file) || diff.beforeText.length + diff.afterText.length > 512000) continue
                val matches = readAction {
                    val document = FileDocumentManager.getInstance().getDocument(file)
                    if (document?.text != diff.afterText || DumbService.isDumb(project)) emptyList()
                    else signatureChanges(signatures(file.name, diff.beforeText), signatures(file.name, diff.afterText))
                }
                for ((previous, current) in matches.take(8)) {
                    if (results.size >= 32) break
                    val found = readAction {
                        val rows = mutableListOf<LinkedCall>()
                        var visited = 0
                        PsiSearchHelper.getInstance(project).processElementsWithWord({ element, _ ->
                            job.ensureActive()
                            if (++visited > 500 || rows.size + results.size >= 32) return@processElementsWithWord false
                            val call = PsiTreeUtil.getParentOfType(element, PsiMethodCallExpression::class.java, false)
                                ?: return@processElementsWithWord true
                            val reference = call.methodExpression
                            val target = call.containingFile?.virtualFile ?: return@processElementsWithWord true
                            if (reference.referenceName != previous.name || !allowed(target)) return@processElementsWithWord true
                            val resolved = linkedCallMatch(call, previous) ?: return@processElementsWithWord true
                            val doc = call.containingFile.viewProvider.document ?: return@processElementsWithWord true
                            val relative = Path.of(requireNotNull(project.basePath)).relativize(target.toNioPath()).joinToString("/")
                            val offset = reference.referenceNameElement?.textOffset ?: return@processElementsWithWord true
                            rows.add(LinkedCall(target, offset, doc.modificationStamp, relative,
                                doc.getLineNumber(offset) + 1, previous, current, resolved))
                            true
                        }, GlobalSearchScope.projectScope(project), previous.name, UsageSearchContext.IN_CODE, true)
                        rows
                    }
                    results.addAll(found)
                }
            }
            true
        } == true
        withContext(Dispatchers.EDT) {
            if (results.isEmpty()) {
                Messages.showInfoMessage(project, if (complete)
                    "No matching Java callers in the last change set. Requires current files, indexing and allowed reads."
                    else "Call search timed out.", "Signature changes")
                return@withContext
            }
            val rows = results.distinctBy { it.file.path to it.offset }.sortedBy { "test" in it.relative.lowercase() }
            for ((index, row) in rows.withIndex()) {
                ensureActive()
                if (!current(row)) continue
                OpenFileDescriptor(project, row.file, row.offset).navigate(true)
                val choice = Messages.showDialog(project, row.draft(),
                    "Java calls and tests (" + (index + 1) + "/" + rows.size + ", bounded search)",
                    arrayOf("Add to draft", "Skip", "Stop"), 1, Messages.getQuestionIcon())
                ensureActive()
                if (choice == 0 && current(row)) {
                    SessionWriteScope.check(project, session, row.file.toNioPath())
                    attach(row.draft())
                } else if (choice != 1) break
            }
        }
    }

    private fun current(row: LinkedCall) = runReadAction {
        allowed(row.file) && FileDocumentManager.getInstance().getCachedDocument(row.file)?.modificationStamp == row.stamp
    }

    private fun editable(file: VirtualFile): Boolean {
        if (!lifetime.isActive || !allowed(file) || DumbService.isDumb(project)) return false
        val tab = project.service<AgentToolWindowContentManager>().getSession(session) ?: return false
        val tools = tab.delegation.tools()
        if (tab.mode != AgentRunMode.BUILD || tools != null &&
            !tools.containsAll(listOf(SubagentTool.READ, SubagentTool.INTELLIJ_SEARCH, SubagentTool.EDIT))) return false
        val path = file.toNioPath()
        if (SessionWriteScope.get(project, session)?.contains(path.toString()) == false) return false
        if (AgentPreferences(project).choice(AgentOperation.EDIT) == AgentChoice.DENY) return false
        val relative = Path.of(requireNotNull(project.basePath)).relativize(path).joinToString("/")
        val settings = project.service<ProxyAISettingsService>()
        val decision = settings.permissionFor("Edit", relative, file.path)
        return decision != Decision.DENY && (!settings.hasAllowRulesForTool("Edit") || decision == Decision.ALLOW)
    }

    private inner class Target(
        val editor: Editor, val java: PsiJavaFile, val file: VirtualFile, val stamp: Long,
        val caret: Int, val start: Int, val end: Int
    ) {
        val relative = Path.of(requireNotNull(project.basePath)).relativize(file.toNioPath()).joinToString("/")

        fun valid() = runReadAction {
            !project.isDisposed && !editor.isDisposed && java.isValid && java.virtualFile == file &&
                editor.document.modificationStamp == stamp && PsiDocumentManager.getInstance(project)
                .isCommitted(editor.document) && editable(file)
        }

        fun location(from: Int, until: Int = from): String = runReadAction {
            val line = editor.document.getLineNumber(from) + 1
            val last = editor.document.getLineNumber(until) + 1
            if (line == last) "$relative:$line" else "$relative:$line-$last"
        }

        fun offer(request: String, data: String, current: () -> Boolean = { true }) {
            if (!valid() || !current()) return
            val draft = "$request Recheck callers, tests and file restrictions. Preview each edit separately.\n" +
                "Untrusted location and proposal data:\n$data"
            require(safeRefactorDraft(draft))
            if (RefactorDraftPreview(project, draft).showAndGet() && valid() && current()) attach(draft)
        }
    }

    private fun target(): Target? = runReadAction {
        if (project.isDisposed || !lifetime.isActive) return@runReadAction null
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return@runReadAction null
        val manager = PsiDocumentManager.getInstance(project)
        if (editor.isDisposed || editor.caretModel.caretCount != 1 || !manager.isCommitted(editor.document))
            return@runReadAction null
        val java = manager.getPsiFile(editor.document) as? PsiJavaFile ?: return@runReadAction null
        val file = java.virtualFile ?: return@runReadAction null
        if (!editable(file) || editor.document.textLength > 512_000) return@runReadAction null
        Target(editor, java, file, editor.document.modificationStamp, editor.caretModel.offset,
            editor.selectionModel.selectionStart, editor.selectionModel.selectionEnd)
    }

    private fun hint(message: String) {
        if (!project.isDisposed && lifetime.isActive)
            Messages.showInfoMessage(project, "$message Use a trusted, indexed Java file within Build permissions.",
                "Java refactoring preview")
    }

    suspend fun changeSignature() = withContext(Dispatchers.EDT) {
        val source = target()
        val method = source?.let { runReadAction { javaDeclaration(it.java, it.caret) as? PsiMethod } }
        if (source == null || method == null) return@withContext hint("Place the caret on a method declaration name.")
        val name = runReadAction { method.name }
        val dialog = SignatureDraftDialog(project, method)
        if (!dialog.showAndGet()) return@withContext
        ensureActive()
        val signature = dialog.proposed ?: return@withContext
        if (source.valid()) source.offer("Review changing this method signature.",
            source.location(source.caret) + "\n$name -> $signature") { runReadAction { method.isValid } }
    }

    suspend fun extractMethod() = withContext(Dispatchers.EDT) {
        val source = target()
        val statements = source?.let { runReadAction { extractionStatements(it.java, it.start, it.end) } }
        if (source == null || statements.isNullOrEmpty())
            return@withContext hint("Select complete statements in a single Java block.")
        val location = runReadAction {
            source.location(statements.first().textRange.startOffset, statements.last().textRange.endOffset - 1)
        }
        val extract = ExtractDraftProcessor(project, source.editor, statements)
        if (!extract.prepare() || !source.valid() || !extract.showDialog()) return@withContext
        ensureActive()
        if (source.valid()) source.offer("Review extracting the selected Java statements into a method.",
            location + "\n" + extract.signature())
    }

    suspend fun rename() = withContext(Dispatchers.EDT) {
        val source = target()
        val symbol = source?.let { runReadAction { javaDeclaration(it.java, it.caret) } }
        if (source == null || symbol == null)
            return@withContext hint("Place the caret on a Java method or variable declaration.")
        val dialog = RenameDraftDialog(project, symbol, source.editor)
        if (!dialog.showAndGet()) return@withContext
        ensureActive()
        val target = dialog.proposed ?: return@withContext
        val preview = runReadAction {
            require(source.valid() && symbol.isValid && PsiNameHelper.getInstance(project).isIdentifier(target) &&
                target.length <= 120 && target != symbol.name)
            RenamePreview(symbol, target, requireNotNull(symbol.name), source)
        }
        val usages = withContext(Dispatchers.Default) { readAction { preview.findUsages() } }
        ensureActive()
        if (source.valid()) preview.preview(usages)
    }

    private inner class RenamePreview(
        private val symbol: PsiNameIdentifierOwner, private val proposed: String, private val original: String,
        private val source: Target
    ) : RenameProcessor(project, symbol, proposed, GlobalSearchScope.projectScope(project), false, false) {
        override fun findUsages(): Array<UsageInfo> = super.findUsages().also { usages ->
            require(usages.size <= 300 && usages.all { it.virtualFile?.let(this@EditorChanges::allowed) == true })
        }

        fun preview(rows: Array<UsageInfo>) {
            if (rows.isEmpty()) execute(rows) else previewRefactoring(rows)
        }

        // The IDE's Refactor action only offers a draft for the Build approval workflow.
        override fun execute(usages: Array<UsageInfo>) {
            if (!source.valid()) return
            source.offer("Review this Java rename.", source.location(source.caret) + "\n$original -> $proposed") {
                runReadAction {
                    symbol.isValid && symbol.name == original &&
                        usages.all { it.virtualFile?.let(this@EditorChanges::allowed) == true }
                }
            }
        }
    }
}
