// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.JSONSerializer
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import ee.carlrobert.codegpt.agent.rollback.RollbackService
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.hooks.HookEventType
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.tokens.truncateToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File

class EditTool(
    private val project: Project,
    private val sessionId: String,
    private val hookManager: HookManager,
) : BaseTool<EditTool.Args, EditTool.Result>(
    workingDirectory = project.basePath ?: System.getProperty("user.dir"),
    name = NAME,
    description = """
        Performs an exact string replacement in a file.

        The tool searches for the exact old_string pattern and replaces it with new_string.
        Matching is exact - whitespace, indentation, and all characters must match precisely.

        Parameters:
        - file_path: Absolute path to the file
        - old_string: Exact string to find (case-sensitive, includes whitespace)
        - new_string: Replacement string
        - short_description: Short description of the requested edit.
        - replace_all: If true, replaces ALL occurrences. If false, replaces only the first occurrence

        Important notes:
        - Always verify the old_string matches exactly before attempting edits
        - Use replace_all=true for global replacements
        - The file must exist and be writable
        - Binary files are not supported
        - old_string and new_string must be different
        - Tool will fail if no replacements are made
    """.trimIndent(),
    argsClass = Args::class,
    resultClass = Result::class,
    hookManager = hookManager,
    sessionId = sessionId,
) {

    companion object {
        const val NAME = "Edit"
    }

    private fun getLineAndColumn(document: Document, offset: Int): Pair<Int, Int> {
        val line = document.getLineNumber(offset)
        val lineStart = document.getLineStartOffset(line)
        val column = offset - lineStart
        return Pair(line + 1, column)
    }

    private fun getLineContext(document: Document, line: Int, contextLines: Int = 2): String {
        val startLine = maxOf(0, line - contextLines)
        val endLine = minOf(document.lineCount - 1, line + contextLines)
        return buildString {
            for (i in startLine..endLine) {
                val lineStart = document.getLineStartOffset(i)
                val lineEnd = document.getLineEndOffset(i)
                appendLine(document.getText(TextRange(lineStart, lineEnd)))
            }
        }.trim()
    }

    @Serializable
    data class Args(
        @property:LLMDescription(
            "The absolute path to the file to edit. Must be an absolute path, not a relative path."
        )
        @SerialName("file_path")
        val filePath: String,
        @property:LLMDescription(
            "The exact string to search for in the file. Must match exactly including whitespace and indentation."
        )
        @SerialName("old_string")
        val oldString: String,
        @property:LLMDescription(
            "The new string to replace the old string with. Use empty string to delete."
        )
        @SerialName("new_string")
        val newString: String,
        @property:LLMDescription(
            "Short description of the edit."
        )
        @SerialName("short_description")
        val shortDescription: String,
        @property:LLMDescription(
            "Replace all occurrences of old_string with new_string. Default is false (only replace first occurrence)."
        )
        @SerialName("replace_all")
        val replaceAll: Boolean = false
    )

    @Serializable
    data class EditLocation(
        val line: Int,
        val column: Int,
        val context: String
    )

    @Serializable
    sealed class Result {
        @Serializable
        data class Success(
            val filePath: String,
            val replacementsMade: Int,
            val message: String,
            val oldStringPreview: String? = null,
            val newStringPreview: String? = null,
            val editLocations: List<EditLocation> = emptyList()
        ) : Result()

        @Serializable
        data class Error(
            val filePath: String,
            val error: String
        ) : Result()
    }

    private val approved = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<Args, ProjectFileAccess.Mutation>())

    internal suspend fun prepareApproval(args: Args): ProjectFileAccess.Mutation = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val access = ProjectFileAccess(project.basePath)
        require(!project.service<ProxyAISettingsService>().isPathIgnored(args.filePath)) { "File is ignored" }
        val oldString = ProjectFileAccess.normalizeText(args.oldString)
        val newString = ProjectFileAccess.normalizeText(args.newString)
        require(oldString.isNotEmpty() && oldString != newString) { "A nonempty, different replacement is required" }
        access.capture(project, args.filePath, args, false) { before ->
            require(before.contains(oldString)) { "String not found in file" }
            access.encode(newString)
            var replacements = 1L
            if (args.replaceAll) {
                replacements = 0
                var offset = 0
                while (true) {
                    val index = before.indexOf(oldString, offset)
                    if (index < 0) break
                    replacements++
                    offset = index + oldString.length
                }
            }
            require(before.length.toLong() + replacements * (newString.length.toLong() - oldString.length) <= ProjectFileAccess.MAX_BYTES) { "Replacement is too large" }
            if (args.replaceAll) before.replace(oldString, newString)
            else before.replaceFirst(oldString, newString)
        }
    }

    internal suspend fun executeApproved(args: Args, mutation: ProjectFileAccess.Mutation): Result {
        currentCoroutineContext().ensureActive()
        approved[args] = mutation
        return try { execute(args) } finally { approved.remove(args) }
    }

    override suspend fun doExecute(args: Args): Result {
        return try {
            val job = currentCoroutineContext()
            job.ensureActive()
            val mutation = requireNotNull(approved.remove(args)) { "Fresh approval is required" }
            require(mutation.claim(args)) { "Approval already consumed" }
            val access = ProjectFileAccess(project.basePath)
            require(!project.service<ProxyAISettingsService>().isPathIgnored(mutation.path.toString())) { "File is ignored" }
            val oldString = ProjectFileAccess.normalizeText(args.oldString)
            val firstOffset = mutation.before.indexOf(oldString)
            require(firstOffset >= 0) { "String not found in file" }
            var count = 1
            var offset = firstOffset
            while (args.replaceAll) {
                offset = mutation.before.indexOf(oldString, offset + oldString.length)
                if (offset < 0) break
                count++
            }
            val document = requireNotNull(mutation.document)
            val first = ProjectFileAccess.onEdt {
                WriteCommandAction.runWriteCommandAction(project) {
                    require(!project.isDisposed && access.unchanged(mutation)) { "File changed after approval" }
                    job.ensureActive()
                    document.setText(mutation.after)
                    FileDocumentManager.getInstance().saveDocument(document)
                    project.service<RollbackService>().recordAppliedMutation(sessionId, access, mutation)
                }
                val line = document.getLineNumber(firstOffset)
                EditLocation(line + 1, firstOffset - document.getLineStartOffset(line), "")
            }
            Result.Success(mutation.path.toString(), count, "Successfully made $count replacement(s)",
                args.oldString.take(200), args.newString.take(200), listOf(first))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Error(args.filePath, error.message ?: "File operation failed")
        }
    }

    override fun createDeniedResult(
        originalArgs: Args,
        deniedReason: String
    ): Result {
        return Result.Error(
            filePath = originalArgs.filePath,
            error = deniedReason
        )
    }

    override fun encodeResultToString(result: Result, serializer: JSONSerializer): String =
        when (result) {
            is Result.Success -> {
                val raw = buildString {
                    appendLine("Successfully edited file '${result.filePath}'")
                    appendLine("Made ${result.replacementsMade} replacement${if (result.replacementsMade != 1) "s" else ""}")

                    if (result.replacementsMade > 0) {
                        appendLine()
                        appendLine("Changes made:")
                        appendLine("- File: ${result.filePath}")
                        appendLine("- Replacements: ${result.replacementsMade}")

                        if (result.oldStringPreview != null || result.newStringPreview != null) {
                            appendLine()
                            if (result.oldStringPreview != null) {
                                val oldPreview = if (result.oldStringPreview.length > 100) {
                                    result.oldStringPreview.take(97) + "..."
                                } else result.oldStringPreview
                                appendLine("- Old text: \"$oldPreview\"")
                            }
                            if (result.newStringPreview != null) {
                                val newPreview = if (result.newStringPreview.length > 100) {
                                    result.newStringPreview.take(97) + "..."
                                } else result.newStringPreview
                                appendLine("- New text: \"$newPreview\"")
                            }
                        }
                    }
                }.trimEnd()
                raw.truncateToolResult()
            }

            is Result.Error -> {
                ("Error editing file '${result.filePath}': ${result.error}").truncateToolResult()
            }
        }
}
