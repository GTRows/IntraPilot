package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.Tool
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.typeToken
import com.intellij.openapi.application.runReadAction
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.IncorrectOperationException
import ee.carlrobert.codegpt.agent.rollback.RollbackDiffData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private fun summary(result: EditTool.Result) = when (result) {
    is EditTool.Result.Success -> result.message
    is EditTool.Result.Error -> result.error
}

class EditSymbolTool(private val editor: ConfirmingEditTool) : Tool<EditSymbolTool.Args, EditTool.Result>(
    argsType = typeToken<Args>(), resultType = typeToken<EditTool.Result>(), name = NAME,
    description = "Replace a body in file_path. Use Java package.Class#method or JS/TS Class#method or #function (block bodies), " +
        "declaration_line (1-based method name line, required for multiple matching bodies), new_body including braces, " +
        "and short_description. Preserves annotations, signature and documentation. Requires a fresh preview."
) {
    companion object { const val NAME = "EditSymbol" }

    @Serializable
    data class Args(
        @SerialName("file_path") val filePath: String,
        val symbol: String,
        @SerialName("new_body") val newBody: String,
        @SerialName("short_description") val shortDescription: String,
        @SerialName("declaration_line") val declarationLine: Int? = null
    )

    override fun encodeResultToString(result: EditTool.Result, serializer: JSONSerializer) = summary(result)

    override suspend fun execute(args: Args): EditTool.Result {
        val job = currentCoroutineContext()
        return editor.structured(args.filePath, "EditSymbol: " + args.shortDescription, 1) { project, document, before ->
            val hint = EditTool.Issue.SYMBOL.hint
            val body = ProjectFileAccess.normalizeText(args.newBody).trim()
            require(args.shortDescription.isNotBlank() && args.symbol.count { it == '#' } == 1 &&
                body.length <= ProjectFileAccess.MAX_BYTES && body.startsWith('{') && body.endsWith('}')) { hint }
            val ext = runReadAction {
                com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(document)?.extension?.lowercase()
            }
            if (ext != null && ext != "java") {
                val range = try {
                    ee.carlrobert.codegpt.treesitter.ScriptBody.resolve(ext, before, args.symbol, args.declarationLine, body) { job.ensureActive() }
                } catch (_: LinkageError) { null }
                requireNotNull(range) { hint }
                return@structured EditTool.Match(range.first, before.substring(range), body, false)
            }
            runReadAction {
                val manager = PsiDocumentManager.getInstance(project)
                require(manager.isCommitted(document) && document.text == before) { EditTool.Issue.STALE.hint }
                val file = requireNotNull(manager.getPsiFile(document) as? PsiJavaFile) { hint }
                val method = PsiTreeUtil.findChildrenOfType(file, PsiMethod::class.java).singleOrNull {
                    it.containingClass?.qualifiedName == args.symbol.substringBefore('#') &&
                        it.name == args.symbol.substringAfter('#') &&
                        (args.declarationLine == null || document.getLineNumber(it.textOffset) + 1 == args.declarationLine)
                }
                val block = requireNotNull(method?.body) { hint }
                val parsed = try {
                    JavaPsiFacade.getElementFactory(project).createCodeBlockFromText(body, block)
                } catch (_: IncorrectOperationException) {
                    throw IllegalArgumentException(hint)
                }
                require(parsed.text == body && parsed.rBrace?.textRange?.endOffset == parsed.textRange.endOffset &&
                    PsiTreeUtil.findChildOfType(parsed, PsiErrorElement::class.java) == null) { hint }
                EditTool.Match(block.textRange.startOffset, block.text, body, false)
            }
        }
    }
}

class MultiEditTool(
    private val editor: ConfirmingEditTool,
    private val review: (suspend (List<RollbackDiffData>) -> Set<Int>)? = null
) : Tool<MultiEditTool.Args, EditTool.Result>(
    argsType = typeToken<Args>(), resultType = typeToken<EditTool.Result>(), name = NAME,
    description = "Apply 2 to 20 edits in one preview. file_path is the default target. " +
        (if (review != null) "Each edit may override file_path for up to five existing files in main Build. " else "Use only one file. ") +
        "Each old_string must occur " +
        "exactly once in the original file. Supply new_string for each and one short_description. " +
        "No overlapping edits or sequential dependencies. All matches must pass before any change."
) {
    companion object { const val NAME = "MultiEdit" }

    @Serializable
    data class Change(@SerialName("old_string") val oldString: String, @SerialName("new_string") val newString: String,
                      @SerialName("file_path") val filePath: String? = null)

    @Serializable
    data class Args(
        @SerialName("file_path") val filePath: String,
        val edits: List<Change>,
        @SerialName("short_description") val shortDescription: String
    )

    override fun encodeResultToString(result: EditTool.Result, serializer: JSONSerializer) = summary(result)

    override suspend fun execute(args: Args): EditTool.Result {
        fun failed(message: String) = EditTool.Result.Error(args.filePath, message)
        if (args.shortDescription.isBlank() || args.edits.size !in 2..20 || args.filePath.isBlank())
            return failed(EditTool.Issue.BATCH.hint)
        val groups = args.edits.groupBy { it.filePath ?: args.filePath }
        if (groups.size > 5 || args.filePath !in groups || groups.keys.any { it.isBlank() })
            return failed(EditTool.Issue.BATCH.hint)
        val title = "MultiEdit (" + args.edits.size + "): " + args.shortDescription
        if (groups.size == 1) return editor.structured(args.filePath, title, args.edits.size) { _, _, before ->
            match(before, args.edits)
        }
        val approve = review ?: return failed("Multi-file edits require the main Build agent.")
        return try {
            editor.delegate.reviewEdits(groups, title, approve, ::match)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: com.intellij.openapi.progress.ProcessCanceledException) {
            throw cancelled
        } catch (error: Exception) {
            failed(EditTool.failure(error))
        }
    }

    private fun match(before: String, edits: List<Change>): EditTool.Match {
        val matches = edits.map {
            val old = ProjectFileAccess.normalizeText(it.oldString)
            val replacement = ProjectFileAccess.normalizeText(it.newString)
            require(old.isNotEmpty() && old != replacement) { EditTool.Issue.SAME.hint }
            val offset = before.indexOf(old)
            require(offset >= 0) { EditTool.Issue.MISSING.hint }
            require(before.indexOf(old, offset + 1) < 0) { EditTool.Issue.AMBIGUOUS.hint }
            EditTool.Match(offset, old, replacement, false)
        }.sortedBy { it.offset }
        require(before.length + matches.sumOf { it.replacement.length.toLong() - it.old.length } <=
            ProjectFileAccess.MAX_BYTES) { EditTool.Issue.SIZE.hint }
        val start = matches.first().offset
        var cursor = start
        val replacement = buildString {
            for (match in matches) {
                require(match.offset >= cursor) { EditTool.Issue.BATCH.hint }
                append(before, cursor, match.offset)
                append(match.replacement)
                cursor = match.offset + match.old.length
            }
        }
        return EditTool.Match(start, before.substring(start, cursor), replacement, false)
    }
}
