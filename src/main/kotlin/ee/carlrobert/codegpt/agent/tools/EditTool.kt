// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.JSONSerializer
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.agent.context.LessonPromotion
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import ee.carlrobert.codegpt.agent.rollback.RollbackService
import ee.carlrobert.codegpt.agent.rollback.RollbackDiffData
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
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
        - replace_all: If true, replaces ALL occurrences. Otherwise the match must be unique

        Important notes:
        - Copy current text exactly, including tabs. Omit Read line numbers and their separator.
        - Prefer a short unique fragment. On a mismatch, correct the fragment using the latest Read.
        - Never repeat the same failed edit or use Write to bypass a mismatch.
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

    internal enum class Issue(val badge: String, val hint: String) {
        MISSING("Text not found", "No exact match. Copy a smaller unique old_string from the latest Read. Preserve tabs and omit line numbers. Do not repeat identical arguments."),
        SYMBOL("Check method", "Specify Java package.Class#method or JS/TS Class#method or #function with a block body. For overloads include its declaration_line. Supply a complete valid method body in braces."),
        BATCH("Check edits", "Supply 2 to 20 unique, non-overlapping edits against the original file. No changes applied."),
        AMBIGUOUS("Multiple matches", "Multiple blocks match. Include unique surrounding lines from Read."),
        NUMBERED("Check line numbers", "Remove Read line numbers and their tab separators from both strings. Use current lines."),
        SAME("No change", "Provide a nonempty old_string and a different new_string."),
        STALE("File changed", "File changed. Read the current text and request a fresh preview."),
        SIZE("File too large", "Edit supports text files up to 1 MiB. Check the file and replacement size."),
        ENCODING("Check encoding", "Check the file encoding in IntelliJ and use representable characters."),
        PATH("Check file path", "Check the file exists and is a writable, non-ignored local project file."),
        SCOPE("Read-only file", SessionWriteScope.DENIED),
        DIRTY("Unsaved edits", ProjectFileAccess.DIRTY),
        UNSAVED("Check saved file", ProjectFileAccess.SAVE_FAILED),
        UNTRUSTED("Project not trusted", WriteTool.UNTRUSTED),
        DENIED("Edit denied", "Edit blocked by a project rule. Do not retry."),
        REJECTED("Not approved", "User rejected edit operation. Do not retry without user direction."),
        FAILED("Edit failed", "Check the editor, permissions and current file contents before retrying.")
    }

    companion object {
        const val NAME = "Edit"

        internal fun issue(message: String): Issue = Issue.entries.firstOrNull { it.hint == message } ?: when {
            message.startsWith("The proposed text cannot be saved as ") || message.startsWith("Cannot decode file as ") -> Issue.ENCODING
            message.startsWith("File changed") || message.startsWith("File encoding changed") -> Issue.STALE
            message in setOf("Only bounded text files are supported", "File is too large", "Replacement is too large") -> Issue.SIZE
            message == "User rejected edit operation" -> Issue.REJECTED
            message == "String not found in file" -> Issue.MISSING
            else -> Issue.FAILED
        }

        internal fun failure(error: Exception): String {
            val message = error.message.orEmpty()
            ProjectFileAccess.exclusion(message)?.let { return it }
            return when (val problem = issue(message)) {
                Issue.ENCODING -> message
                Issue.FAILED -> if (error is IllegalArgumentException || error is java.nio.file.FileSystemException)
                    Issue.PATH.hint else problem.hint
                else -> problem.hint
            }
        }

        private val lineLabel = Regex("""^([1-9][0-9]{0,8})\t""")
        private fun String.indentPrefix() = takeWhile { it == ' ' || it == '\t' }

        // Only whole lines with identical non-margin text qualify for a fresh, explicit preview.
        private fun matchBlock(before: String, old: String, replacement: String, checkActive: () -> Unit): Match {
            require(old.length <= 65536 && replacement.length <= 65536) { Issue.MISSING.hint }
            val newline = old.endsWith('\n')
            val lines = old.removeSuffix("\n").lines()
            require(lines.size <= ReadTool.MAX_PAGE_LINES) { Issue.MISSING.hint }
            val first = lineLabel.find(lines.first())?.groupValues?.get(1)?.toInt()
            val requested = if (first == null) lines else lines.mapIndexed { i, line ->
                val prefix = (first + i).toString() + "\t"
                require(line.startsWith(prefix)) { Issue.NUMBERED.hint }
                line.removePrefix(prefix)
            }
            require(replacement.lineSequence().none { lineLabel.containsMatchIn(it) }) { Issue.NUMBERED.hint }
            val bodies = requested.map { it.trim(' ', '\t') }
            require(bodies.first().isNotEmpty() && bodies.last().isNotEmpty()) { Issue.MISSING.hint }
            var found = -1
            var end = 0
            var start = 0
            var attempts = 0
            before.lineSequence().forEachIndexed { index, line ->
                checkActive()
                if ((first == null || index + 1 == first) && line.trim(' ', '\t') == bodies.first()) {
                    require(++attempts <= 128) { Issue.AMBIGUOUS.hint }
                    var cursor = start
                    val matches = bodies.all { body ->
                        if (cursor > before.length) return@all false
                        val next = before.indexOf('\n', cursor).let { if (it < 0) before.length else it }
                        val same = before.substring(cursor, next).trim(' ', '\t') == body
                        cursor = next + 1
                        same
                    }
                    if (matches && (!newline || cursor <= before.length)) {
                        require(found < 0) { Issue.AMBIGUOUS.hint }
                        found = start
                        end = if (newline) cursor else cursor - 1
                    }
                }
                start += line.length + 1
            }
            require(found >= 0) { if (first == null) Issue.MISSING.hint else Issue.NUMBERED.hint }
            val actual = before.substring(found, end)
            val indents = mutableMapOf<String, String>()
            actual.lineSequence().take(requested.size).forEachIndexed { index, line ->
                if (bodies[index].isNotEmpty()) {
                    val indent = line.indentPrefix()
                    require(indent.length <= 256) { Issue.MISSING.hint }
                    val previous = indents.put(requested[index].indentPrefix(), indent)
                    require(previous == null || previous == indent) { Issue.MISSING.hint }
                }
            }
            require(replacement.count { it == '\n' } <= 500) { Issue.MISSING.hint }
            val adjusted = replacement.lines().joinToString("\n") { line ->
                if (line.isBlank()) line else {
                    val prefix = indents.keys.filter { line.startsWith(it) }.maxByOrNull { it.length }
                    if (prefix == null) line else indents.getValue(prefix) + line.removePrefix(prefix)
                }
            }
            require(actual.length <= 65536 && adjusted.length <= 65536) { Issue.MISSING.hint }
            require(actual != adjusted) { Issue.SAME.hint }
            return Match(found, actual, adjusted, true)
        }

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
            "Replace all occurrences of old_string with new_string. Default is false (require a unique match)."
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
            val editLocations: List<EditLocation> = emptyList(),
            val adjustedOld: String? = null,
            val adjustedNew: String? = null,
            val appliedIndices: List<Int> = emptyList()
        ) : Result()

        @Serializable
        data class Error(
            val filePath: String,
            val error: String,
            val confirmedFiles: Int = 0,
            val recovery: String? = null
        ) : Result()
    }

    internal data class Match(val offset: Int, val old: String, val replacement: String, val adjusted: Boolean)
    internal class Plan(val mutation: ProjectFileAccess.Mutation, val match: Match, val edits: Int = 1, val run: String? = null)

    internal suspend fun prepareStructured(
        filePath: String, description: String, count: Int,
        resolve: (Project, Document, String) -> Match
    ): Pair<Args, Plan> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val access = ProjectFileAccess(project.basePath)
        require(!project.service<ProxyAISettingsService>().isPathIgnored(filePath)) { "File is ignored" }
        val target = access.resolve(filePath)
        checkTarget(target)
        val settings = project.service<ProxyAISettingsService>()
        val root = java.nio.file.Path.of(requireNotNull(project.basePath)).toAbsolutePath().normalize()
        val read = settings.permissionFor(ReadTool.NAME, target.toString(), root.relativize(target).toString().replace('\\', '/'))
        require(AgentPreferences(project).choice(AgentOperation.READ) != AgentChoice.DENY &&
            read != ToolPermissionPolicy.Decision.DENY &&
            (!settings.hasAllowRulesForTool(ReadTool.NAME) || read == ToolPermissionPolicy.Decision.ALLOW)) { Issue.DENIED.hint }
        lateinit var match: Match
        lateinit var args: Args
        val mutation = access.captureBound(project, filePath, false) { before, document ->
            match = resolve(project, requireNotNull(document), before)
            require(match.old.isNotEmpty() && match.old != match.replacement) { Issue.SAME.hint }
            require(before.startsWith(match.old, match.offset)) { Issue.STALE.hint }
            args = Args(filePath, match.old, match.replacement, description)
            args to before.replaceRange(match.offset, match.offset + match.old.length, match.replacement)
        }
        args to Plan(mutation, match, count)
    }

    internal suspend fun reviewEdits(
        groups: Map<String, List<MultiEditTool.Change>>, title: String,
        approve: suspend (List<RollbackDiffData>) -> Set<Int>,
        resolve: (String, List<MultiEditTool.Change>) -> Match
    ): Result = withContext(Dispatchers.IO) {
        val first = groups.keys.first()
        val ledger = project.service<RollbackService>()
        val run = ledger.activeRunId(sessionId)
            ?: return@withContext Result.Error(first, "Start a Build turn before editing multiple files.")
        val prepared = groups.map { (path, changes) ->
            prepareStructured(path, title, changes.size) { _, _, text -> resolve(text, changes) }
        }
        val plans = prepared.map { it.second.mutation }
        if (plans.distinctBy { it.path }.size != plans.size || plans.distinctBy { it.document }.size != plans.size ||
            plans.sumOf { it.before.length + it.after.length } > 512_000)
            return@withContext Result.Error(first, "Use distinct files and at most 512000 preview characters.")
        currentCoroutineContext().ensureActive()
        val selected = approve(plans.map { RollbackDiffData(it.path.toString(), it.before, it.after) }).sorted()
        currentCoroutineContext().ensureActive()
        if (selected.isEmpty() || selected.any { it !in plans.indices })
            return@withContext Result.Error(first, Issue.REJECTED.hint)
        val access = ProjectFileAccess(project.basePath)
        for (plan in plans) {
            checkTarget(plan.path)
            require(access.unchanged(plan) && ledger.activeRunId(sessionId) == run) { Issue.STALE.hint }
        }
        val saved = mutableListOf<Int>()
        var changes = 0
        fun positions() = saved.joinToString { (it + 1).toString() }
        for (index in selected) {
            currentCoroutineContext().ensureActive()
            val (input, plan) = prepared[index]
            val result = try {
                executeApproved(input, Plan(plan.mutation, plan.match, plan.edits, run))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cancelled: com.intellij.openapi.progress.ProcessCanceledException) {
                throw cancelled
            } catch (error: Exception) {
                Result.Error(input.filePath, failure(error))
            }
            if (result is Result.Error) return@withContext Result.Error(input.filePath,
                "Stopped at file ${index + 1}. Confirmed positions: ${positions().ifEmpty { "none" }}. " +
                    "${result.error} Inspect changes. Do not replay the batch.", saved.size)
            saved += index
            changes += plan.edits
        }
        val note = if (selected.size == plans.size) "" else " Omitted files were not approved. Do not retry."
        Result.Success(prepared[saved.first()].first.filePath, changes,
            "Applied file positions ${positions()} of ${plans.size} in first appearance order.$note", appliedIndices = saved)
    }

    private val approved = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<Args, Plan>())

    private fun checkTarget(path: java.nio.file.Path) {
        require(!project.isDisposed && TrustedProjects.isProjectTrusted(project)) { Issue.UNTRUSTED.hint }
        SessionWriteScope.check(project, sessionId, path)
        val settings = project.service<ProxyAISettingsService>()
        val root = java.nio.file.Path.of(requireNotNull(project.basePath)).toAbsolutePath().normalize()
        require(!settings.isWritePathIgnored(path, root)) { "File is ignored" }
        val decision = settings.permissionFor(NAME, path.toString(), root.relativize(path).toString().replace('\\', '/'))
        require(AgentPreferences(project).choice(AgentOperation.EDIT) != AgentChoice.DENY &&
            decision != ToolPermissionPolicy.Decision.DENY &&
            (!settings.hasAllowRulesForTool(NAME) || decision == ToolPermissionPolicy.Decision.ALLOW)) { Issue.DENIED.hint }
    }

    internal suspend fun prepareApproval(args: Args, suggest: ((Int) -> Unit)? = null): Plan = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val access = ProjectFileAccess(project.basePath)
        require(!project.service<ProxyAISettingsService>().isPathIgnored(args.filePath)) { "File is ignored" }
        checkTarget(access.resolve(args.filePath))
        val oldString = ProjectFileAccess.normalizeText(args.oldString)
        val newString = ProjectFileAccess.normalizeText(args.newString)
        require(oldString.isNotEmpty() && oldString != newString) { Issue.SAME.hint }
        val context = currentCoroutineContext()
        lateinit var match: Match
        val mutation = access.capture(project, args.filePath, args, false) { before ->
            val index = before.indexOf(oldString)
            if (index < 0) {
                require(!args.replaceAll) { Issue.MISSING.hint }
                try {
                    match = matchBlock(before, oldString, newString) { context.ensureActive() }
                } catch (error: IllegalArgumentException) {
                    if (suggest != null && issue(error.message.orEmpty()) == Issue.MISSING) {
                        val sample = oldString.take(4096)
                        val anchors = sample.lineSequence().take(32).map { it.trim() }
                            .filter { it.length in 8..180 }.sortedByDescending { it.length }.take(3) +
                            Regex("[A-Za-z_][A-Za-z_0-9]{7,79}").findAll(sample).map { it.value }.distinct().take(3)
                        for (anchor in anchors) {
                            context.ensureActive()
                            val at = before.indexOf(anchor)
                            if (at >= 0 && before.indexOf(anchor, at + 1) < 0) {
                                suggest(1 + before.subSequence(0, at).count { it == '\n' })
                                break
                            }
                        }
                    }
                    throw error
                }
                return@capture before.replaceRange(match.offset, match.offset + match.old.length, match.replacement)
            }
            require(args.replaceAll || before.indexOf(oldString, index + 1) < 0) { Issue.AMBIGUOUS.hint }
            match = Match(index, oldString, newString, false)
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
        Plan(mutation, match)
    }

    internal suspend fun executeApproved(args: Args, plan: Plan): Result {
        currentCoroutineContext().ensureActive()
        suspend fun apply(): Result {
            approved[args] = plan
            return try { execute(args) } finally { approved.remove(args) }
        }
        val review = project.getServiceIfCreated(LessonPromotion::class.java) ?: return apply()
        return review.applyApproved<Result>(sessionId, plan.mutation,
            Result.Error(args.filePath, "Review stopped. Recheck the note and index before a new approval."),
            { it is Result.Success }, ::apply)
    }

    override suspend fun doExecute(args: Args): Result {
        return try {
            val job = currentCoroutineContext()
            job.ensureActive()
            val plan = requireNotNull(approved.remove(args)) { "Fresh approval is required" }
            val mutation = plan.mutation
            val match = plan.match
            require(mutation.claim(args)) { "Approval already consumed" }
            val access = ProjectFileAccess(project.basePath)
            require(!project.service<ProxyAISettingsService>().isPathIgnored(mutation.path.toString())) { "File is ignored" }
            val oldString = match.old
            val firstOffset = match.offset
            var count = plan.edits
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
                    checkTarget(mutation.path)
                    require(plan.run == null || project.service<RollbackService>().activeRunId(sessionId) == plan.run) {
                        Issue.STALE.hint
                    }
                    job.ensureActive()
                    document.setText(mutation.after)
                    FileDocumentManager.getInstance().saveDocument(document)
                    project.service<RollbackService>().recordAppliedMutation(sessionId, access, mutation)
                }
                access.confirmSaved(mutation)
                val line = document.getLineNumber(firstOffset)
                EditLocation(line + 1, firstOffset - document.getLineStartOffset(line), "")
            }
            Result.Success(mutation.path.toString(), count, "Successfully made $count replacement(s)",
                match.old.take(200), match.replacement.take(200), listOf(first),
                match.old.takeIf { match.adjusted }, match.replacement.takeIf { match.adjusted })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Error(args.filePath, failure(error))
        }
    }

    override fun createDeniedResult(
        originalArgs: Args,
        deniedReason: String
    ): Result {
        return Result.Error(
            filePath = originalArgs.filePath,
            error = Issue.DENIED.hint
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
