// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.JSONSerializer
import com.intellij.ide.util.gotoByName.ChooseByNameModel
import com.intellij.ide.util.gotoByName.GotoClassModel2
import com.intellij.ide.util.gotoByName.GotoFileModel
import com.intellij.ide.util.gotoByName.GotoSymbolModel2
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.*
import com.intellij.psi.codeStyle.NameUtil
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.search.PsiShortNamesCache
import com.intellij.psi.search.searches.MethodReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import com.intellij.util.concurrency.AppExecutorUtil
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.tokens.truncateToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

class IntelliJSearchTool(
    private val project: Project,
    sessionId: String,
    hookManager: HookManager,
) : BaseTool<IntelliJSearchTool.Args, IntelliJSearchTool.Result>(
    workingDirectory = project.basePath ?: System.getProperty("user.dir"),
    argsClass = Args::class,
    resultClass = Result::class,
    name = NAME,
    description = """
        Search the current project. Use mode 'names' (default) for file, class, and symbol names.
        Use mode 'text' for literal text in saved project files, such as routes and error messages.
        Use mode 'callers' with an exact Java method name to find IntelliJ-resolved references and their enclosing methods.
        Text search returns at most one match per line. Provide a path to narrow the search.
    """.trimIndent(),
    hookManager = hookManager,
    sessionId = sessionId,
) {

    companion object {
        const val NAME = "IntelliJSearch"
        internal const val TIMEOUT_MESSAGE = "Search timed out. Match count unknown. Narrow the scope or use Read on a known file. Do not repeat the same search."
        const val MAX_CONTEXT_CHARS = 200
        const val MAX_OUTPUT_LINES = 100
        const val MAX_OUTPUT_CHARS = 6000
    }

    @Serializable
    data class Args(
        @property:LLMDescription(
            "The name or literal text to search for, up to 200 characters"
        )
        val pattern: String,

        @property:LLMDescription(
            "Search scope: 'project', 'module', 'directory', or 'file'"
        )
        val scope: String? = null,

        @property:LLMDescription(
            "Optional project-relative file or directory to search in"
        )
        val path: String? = null,

        @property:LLMDescription(
            "File extension filter, such as 'java', 'kt', 'js', or 'py'"
        )
        val fileType: String? = null,

        @property:LLMDescription(
            "Match letter case in text mode. Default: false"
        )
        val caseSensitive: Boolean? = null,

        @property:LLMDescription(
            "Output mode: 'content', 'files_with_matches', or 'count' of returned matches"
        )
        val outputMode: String? = null,

        @property:LLMDescription(
            "Maximum number of results to return"
        )
        val limit: Int? = null,

        @property:LLMDescription(
            "Use names for symbols, text for literal contents, regex for bounded line patterns, glob for file names, list for direct entries in a directory (pattern *), callers for Java method references"
        )
        val mode: String = "names",
        @property:LLMDescription("Skip this many entries in list mode, starting at zero")
        val offset: Int = 0
    ) {
        internal fun validationError(): String? = when {
            pattern.isBlank() || pattern.length > MAX_CONTEXT_CHARS -> "Search pattern must contain 1 to 200 characters."
            mode.lowercase() !in setOf("names", "text", "callers", "regex", "glob", "list") -> "Use names, text, callers, regex, glob or list."
            offset !in 0..10000 || offset != 0 && !mode.equals("list", true) -> "Use offset 0 to 10000 only for list."
            mode.equals("list", true) && (scope.equals("file", true) || scope.equals("module", true)) ->
                "Use directory scope or omit scope to list the project root."
            mode.equals("regex", true) && (pattern.length > 120 || Regex("""\)[?*+{]|\\[1-9]""").containsMatchIn(pattern)) ->
                "Use a simple line regex without repeated groups or backreferences."
            scope != null && scope.lowercase() !in setOf("project", "module", "directory", "file") ->
                "Search scope must be 'project', 'module', 'directory', or 'file'."
            (path != null && path.isBlank()) || (scope?.lowercase() in setOf("directory", "file") && path == null) ->
                "Provide a project-relative path for this search."
            else -> null
        }
    }

    @Serializable
    enum class Status { COMPLETE, TIMED_OUT, FAILED, DENIED }

    @Serializable
    data class Result(
        val pattern: String,
        val scope: String,
        val totalMatches: Int?,
        val matches: List<SearchMatch>,
        val output: String,
        val status: Status = when {
            matches.isEmpty() && output.startsWith("Search timed out.") -> Status.TIMED_OUT
            matches.isEmpty() && output.startsWith("Search failed:") -> Status.FAILED
            totalMatches == null -> Status.FAILED
            else -> Status.COMPLETE
        }
    )

    @Serializable
    data class SearchMatch(
        val file: String,
        val line: Int?,
        val column: Int?,
        val text: String,
        val context: String?
    )

    override suspend fun doExecute(args: Args): Result {
        try {
            currentCoroutineContext().ensureActive()
            args.validationError()?.let { return failedSearch(it) }
            val mode = args.mode.lowercase()
            val maxResults = (args.limit ?: 10).coerceIn(1, 50)
            val matches = withTimeout(5.seconds) {
                withContext(Dispatchers.IO) {
                    ProgressManager.checkCanceled()
                    val target = args.path?.let { resolvePath(it) }
                    if (args.path != null && target == null) return@withContext null
                    if (args.scope.equals("file", true) && target?.isDirectory != false) return@withContext null
                    if (args.scope.equals("directory", true) && target?.isDirectory != true) return@withContext null
                    val searchContext = currentCoroutineContext()
                    val checkCancelled = {
                        searchContext.ensureActive()
                        ProgressManager.checkCanceled()
                    }
                    val promise = ReadAction
                        .nonBlocking<List<SearchMatch>> {
                            checkCancelled()
                            val scope = createSearchScope(args, target)
                            when (mode) {
                                "list" -> listItems(args, target, maxResults, checkCancelled)
                                "glob", "regex", "text" -> searchText(args, target, scope, maxResults, checkCancelled)
                                "callers" -> findMethodCallers(args, scope, maxResults, checkCancelled)
                                else -> searchEverywhere(args, scope, maxResults, checkCancelled)
                            }
                        }
                        .inSmartMode(project)
                        .expireWith(project)
                        .submit(AppExecutorUtil.getAppExecutorService())
                    suspendCancellableCoroutine<List<SearchMatch>> { continuation ->
                        continuation.invokeOnCancellation { promise.cancel(true) }
                        promise.onSuccess { continuation.resume(it) }
                        promise.onError { continuation.resumeWithException(it) }
                    }
                }
            }
            if (matches == null) return failedSearch("Check the project path and the file or directory scope.")
            val output = formatOutput(matches, args) + if (mode == "list" && matches.size == maxResults &&
                args.offset + maxResults <= 10000) "\nNext page offset: " + (args.offset + maxResults) else ""

            return Result(
                pattern = args.pattern,
                scope = args.scope ?: args.path ?: "project",
                totalMatches = matches.size,
                matches = matches,
                output = output
            )
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            return Result(
                pattern = args.pattern,
                scope = args.scope ?: "project",
                totalMatches = null,
                matches = emptyList(),
                output = TIMEOUT_MESSAGE,
                status = Status.TIMED_OUT
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return failedSearch("Check the search pattern and project scope.")
        }
    }

    private fun failedSearch(reason: String) = Result("", "", null, emptyList(), "Search failed: $reason", Status.FAILED)

    override fun createDeniedResult(
        originalArgs: Args,
        deniedReason: String
    ): Result {
        return Result(
            pattern = originalArgs.pattern,
            scope = originalArgs.scope ?: "project",
            totalMatches = null,
            matches = emptyList(),
            output = deniedReason,
            status = Status.DENIED
        )
    }

    private fun createSearchScope(args: Args, target: VirtualFile?): GlobalSearchScope {
        val scope = args.scope?.lowercase()
        if (target != null) {
            return if (target.isDirectory) {
                GlobalSearchScopesCore.directoriesScope(project, true, target)
            } else {
                GlobalSearchScope.filesScope(project, listOf(target))
            }
        }

        return when (scope) {
            "directory", "file" -> GlobalSearchScope.EMPTY_SCOPE
            "module" -> {
                val access = ProjectFileAccess(project.basePath)
                val roots = ProjectRootManager.getInstance(project).contentRoots.filter { root ->
                    root.path == project.basePath || runCatching { access.resolve(root.path) }.isSuccess
                }.toTypedArray()
                require(roots.isNotEmpty()) { "Search module roots are unavailable." }
                GlobalSearchScopesCore.directoriesScope(project, true, *roots)
            }

            null, "project" -> GlobalSearchScope.projectScope(project)
            else -> GlobalSearchScope.EMPTY_SCOPE
        }
    }

    private fun listItems(args: Args, target: VirtualFile?, limit: Int, checkCancelled: () -> Unit): List<SearchMatch> {
        val folder = target ?: LocalFileSystem.getInstance().findFileByPath(requireNotNull(project.basePath))
        require(folder != null && folder.isDirectory && folder.isInLocalFileSystem)
        val settings = project.service<ProxyAISettingsService>()
        val access = ProjectFileAccess(project.basePath)
        val index = ProjectFileIndex.getInstance(project)
        val children = folder.children
        require(children.size <= 20_000)
        return children.asSequence().onEach { checkCancelled() }
            .filter { index.isInContent(it) && !settings.isPathIgnored(it.path) &&
                matchesFileType(it, args.fileType) && runCatching { access.resolve(it.path) }.isSuccess }
            .sortedBy { it.name }.drop(args.offset).take(limit)
            .map { SearchMatch(it.path, null, null, it.name, if (it.isDirectory) "directory" else "file") }.toList()
    }

    private class GuardedLine(private val text: String, val check: () -> Unit) : CharSequence by text {
        private var remaining = 100_000
        override fun get(index: Int): Char {
            require(--remaining > 0) { "Pattern too expensive" }
            if (remaining % 1024 == 0) check()
            return text[index]
        }
        override fun toString() = text
    }

    private fun searchText(
        args: Args,
        target: VirtualFile?,
        scope: GlobalSearchScope,
        limit: Int,
        checkCancelled: () -> Unit
    ): List<SearchMatch> {
        val access = ProjectFileAccess(project.basePath)
        val settings = project.service<ProxyAISettingsService>()
        val matches = mutableListOf<SearchMatch>()

        val flags = if (args.caseSensitive == true) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val glob = if (args.mode.equals("glob", true)) Regex(args.pattern.map {
            when (it) {
                '*' -> ".*"
                '?' -> "."
                else -> Regex.escape(it.toString())
            }
        }.joinToString(""), flags) else null
        val regex = if (args.mode.equals("regex", true)) Regex(args.pattern, flags) else null
        fun visit(file: VirtualFile): Boolean {
            checkCancelled()
            if (file.isDirectory || !file.isInLocalFileSystem || !scope.contains(file) ||
                !matchesFileType(file, args.fileType) || settings.isPathIgnored(file.path)
            ) return true

            if (glob != null) {
                if (glob.matches(GuardedLine(file.name, checkCancelled)) && runCatching { access.resolve(file.path) }.isSuccess)
                    matches.add(SearchMatch(file.path, null, null, file.name, null))
                return matches.size < limit
            }
            val content = runCatching {
                val path = access.resolve(file.path)
                if (file.fileType.isBinary) return true
                val revision = access.revision(path, ProjectFileAccess.fileCharset(project, file))
                if (!revision.exists) return true
                access.decode(revision.bytes, revision.charset).removePrefix("\uFEFF")
            }.getOrNull() ?: return true

            for ((lineIndex, line) in content.lineSequence().withIndex()) {
                checkCancelled()
                val hit = regex?.find(GuardedLine(line, checkCancelled))
                val column = if (regex == null) line.indexOf(args.pattern, ignoreCase = args.caseSensitive != true)
                    else hit?.range?.first ?: continue
                if (column < 0) continue
                val contextStart = (column - MAX_CONTEXT_CHARS / 2).coerceAtLeast(0)
                matches.add(
                    SearchMatch(
                        file.path,
                        lineIndex + 1,
                        column,
                        line.substring(column, minOf(hit?.range?.let { it.last + 1 } ?: (column + args.pattern.length), column + MAX_CONTEXT_CHARS)),
                        line.substring(contextStart, minOf(line.length, contextStart + MAX_CONTEXT_CHARS))
                    )
                )
                if (matches.size == limit) return false
                if (args.outputMode.equals("files_with_matches", ignoreCase = true)) break
            }
            return true
        }

        val index = ProjectFileIndex.getInstance(project)
        when {
            target == null -> index.iterateContent(::visit)
            target.isDirectory -> index.iterateContentUnderDirectory(target, ::visit)
            else -> visit(target)
        }
        return matches
    }

    private fun findMethodCallers(
        args: Args,
        scope: GlobalSearchScope,
        limit: Int,
        checkCancelled: () -> Unit
    ): List<SearchMatch> {
        val name = args.pattern.trim()
        require(name.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*"))) { "An exact Java method name is required." }
        val locations = linkedMapOf<Triple<String, Int?, Int?>, SearchMatch>()
        val paths = ProjectFileAccess(project.basePath)
        val settings = project.service<ProxyAISettingsService>()
        val methods = PsiShortNamesCache.getInstance(project).getMethodsByName(name, scope)
        for (method in methods) {
            checkCancelled()
            val declaration = method.containingFile?.virtualFile ?: continue
            if (runCatching { paths.resolve(declaration.path) }.isFailure || settings.isPathIgnored(declaration.path)) continue

            MethodReferencesSearch.search(method, scope, true).forEach(Processor<PsiReference> { reference ->
                checkCancelled()
                val element = reference.element
                val file = element.containingFile
                val virtualFile = file?.virtualFile
                if (virtualFile == null || !virtualFile.isInLocalFileSystem ||
                    !matchesFileType(virtualFile, args.fileType) ||
                    runCatching { paths.resolve(virtualFile.path) }.isFailure ||
                    settings.isPathIgnored(virtualFile.path)
                ) return@Processor true

                val offset = element.textRange.startOffset + reference.rangeInElement.startOffset
                val document = PsiDocumentManager.getInstance(project).getDocument(file)
                val (line, column) = computeLineCol(document, offset)
                val caller = PsiTreeUtil.getParentOfType(element, PsiMethod::class.java)
                val owner = listOfNotNull(caller?.containingClass?.qualifiedName, caller?.name).joinToString(".")
                val label = owner.takeIf { it.isNotBlank() }?.let { "$it references $name" } ?: "Reference to $name"
                val key = Triple(virtualFile.path, line, column)
                locations.putIfAbsent(key, SearchMatch(virtualFile.path, line, column, label, getContextText(file, offset)))
                locations.size < limit
            })
            if (locations.size >= limit) break
        }
        return locations.values.toList()
    }

    private fun matchesFileType(file: VirtualFile, extension: String?): Boolean =
        extension.isNullOrBlank() || file.extension.equals(extension.trim().removePrefix("."), ignoreCase = true)

    private fun searchEverywhere(
        args: Args,
        scope: GlobalSearchScope,
        limit: Int?,
        checkCancelled: () -> Unit
    ): List<SearchMatch> {
        val results = mutableListOf<SearchMatch>()
        val max = (limit ?: 10).coerceAtLeast(1)
        val pattern = args.pattern

        val tokens = pattern.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotBlank() }
        val tokenMatchers = if (tokens.isEmpty()) {
            listOf(NameUtil.buildMatcher("*${pattern.trim()}*").build())
        } else {
            tokens.map { t -> NameUtil.buildMatcher("*$t*").build() }
        }

        fun addElements(name: String, elements: Iterable<PsiElement>) {
            for (psi in elements) {
                checkCancelled()
                val target = psi.navigationElement ?: psi
                val psiFile = target.containingFile
                val vf = psiFile?.virtualFile ?: continue
                if (!vf.isInLocalFileSystem || !scope.contains(vf)) continue
                if (!matchesFileType(vf, args.fileType)) continue
                if (runCatching { ProjectFileAccess(project.basePath).resolve(vf.path) }.isFailure) continue
                val svc = project.service<ProxyAISettingsService>()
                if (svc.isPathIgnored(vf.path)) continue

                val offset = when (target) {
                    is PsiNameIdentifierOwner -> target.nameIdentifier?.textOffset
                        ?: target.textOffset

                    else -> target.textOffset
                }.coerceAtLeast(0)

                val document = PsiDocumentManager.getInstance(project).getDocument(psiFile)
                val (line, col) = computeLineCol(document, offset)
                val snippet = getContextText(psiFile, offset)
                val context = if (target is PsiMethod && document != null) {
                    val declaration = target.children.firstOrNull {
                        it !is PsiComment && it !is PsiWhiteSpace && it.textLength > 0
                    }?.textRange?.startOffset ?: offset
                    val first = document.getLineNumber(declaration) + 1
                    val end = target.body?.textRange?.endOffset ?: target.textRange.endOffset
                    val last = document.getLineNumber(maxOf(offset, end - 1)) + 1
                    val count = minOf(last - first + 1, ReadTool.MAX_PAGE_LINES)
                    "Read(offset=$first, limit=$count) $snippet"
                } else snippet

                if (results.any { it.file == vf.path && it.line == line && it.column == col }) continue
                results.add(
                    SearchMatch(
                        file = vf.path,
                        line = line,
                        column = col,
                        text = (target as? PsiNamedElement)?.name ?: name,
                        context = context
                    )
                )

                if (results.size >= max) return
            }
        }

        fun addFromModel(model: ChooseByNameModel) {
            checkCancelled()
            val names: Array<String> = when (model) {
                is GotoFileModel -> model.getNames(true)
                is GotoClassModel2 -> model.getNames(true)
                is GotoSymbolModel2 -> model.getNames(true)
                else -> emptyArray()
            }

            val ranked = names.mapNotNull { name ->
                checkCancelled()
                val degree = tokenMatchers.maxOfOrNull { it.matchingDegree(name) } ?: Int.MIN_VALUE
                if (degree != Int.MIN_VALUE) name to degree else null
            }.sortedByDescending { checkCancelled(); it.second }

            for ((name, _) in ranked) {
                checkCancelled()
                val elements = when (model) {
                    is GotoFileModel -> model.getElementsByName(name, true, name)
                    is GotoClassModel2 -> model.getElementsByName(name, true, name)
                    is GotoSymbolModel2 -> model.getElementsByName(name, true, name)
                    else -> emptyArray()
                }.filterIsInstance<PsiElement>()

                addElements(name, elements)
                if (results.size >= max) return
            }
        }

        val methodName = pattern.trim().removeSuffix("()")
        if (methodName.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*")) &&
            (args.fileType.isNullOrBlank() || args.fileType.trimStart('.').equals("java", true))
        ) {
            val methods = PsiShortNamesCache.getInstance(project).getMethodsByName(methodName, scope)
            addElements(methodName, methods.asIterable())
            if (results.isNotEmpty()) return results
        }
        addFromModel(GotoFileModel(project))
        if (results.size >= max) return results.distinctBy { Triple(it.file, it.line, it.column) }
        addFromModel(GotoClassModel2(project))
        if (results.size >= max) return results.distinctBy { Triple(it.file, it.line, it.column) }
        addFromModel(GotoSymbolModel2(project, project))

        return results.distinctBy { Triple(it.file, it.line, it.column) }.take(max)
    }

    private fun computeLineCol(document: Document?, offset: Int): Pair<Int?, Int?> {
        return if (document != null) {
            val line = document.getLineNumber(offset)
            val col = offset - document.getLineStartOffset(line)
            Pair(line + 1, col)
        } else {
            Pair(null, null)
        }
    }

    private fun resolvePath(relativeOrAbsolute: String): VirtualFile? {
        val path = ProjectFileAccess(project.basePath).resolve(relativeOrAbsolute)
        return LocalFileSystem.getInstance().findFileByPath(path.toString().replace('\\', '/'))
    }

    private fun getContextText(psiFile: PsiFile?, offset: Int): String? {
        if (psiFile == null) return null

        val document = PsiDocumentManager.getInstance(project).getDocument(psiFile) ?: return null
        val lineNumber = document.getLineNumber(offset)
        val lineStart = document.getLineStartOffset(lineNumber)
        val lineEnd = document.getLineEndOffset(lineNumber)

        return document.getText(TextRange(lineStart, minOf(lineEnd, lineStart + MAX_CONTEXT_CHARS))).trim()
    }

    private fun formatOutput(matches: List<SearchMatch>, args: Args): String {
        val outputMode = args.outputMode?.lowercase() ?: "content"

        return when (outputMode) {
            "files_with_matches" -> {
                val lines = matches.map { it.file }.distinct()
                lines.take(MAX_OUTPUT_LINES).joinToString("\n").truncate(MAX_OUTPUT_CHARS)
            }

            "count" -> {
                val fileCounts = matches.groupBy { it.file }.mapValues { it.value.size }
                val lines = fileCounts.map { "${it.key}: ${it.value}" }
                lines.take(MAX_OUTPUT_LINES).joinToString("\n").truncate(MAX_OUTPUT_CHARS)
            }

            "content" -> {
                val lines = matches.map { match ->
                    val location = if (match.line != null) {
                        "${match.file}:${match.line}"
                    } else {
                        match.file
                    }
                    val context = match.context
                        ?.let {
                            it.condenseWhitespace()
                                .take(MAX_CONTEXT_CHARS) + if (it.length > MAX_CONTEXT_CHARS) "..." else ""
                        }
                        ?.let { " | $it" } ?: ""
                    "$location: ${match.text}$context"
                }
                lines.take(MAX_OUTPUT_LINES).joinToString("\n").truncate(MAX_OUTPUT_CHARS)
            }

            else -> matches.joinToString("\n") { "${it.file}: ${it.text}" }
        }
    }

    override fun encodeResultToString(result: Result, serializer: JSONSerializer): String {
        when (result.status) {
            Status.TIMED_OUT -> return TIMEOUT_MESSAGE
            Status.FAILED -> return result.output.truncateToolResult()
            Status.DENIED -> return "Search denied. No results were obtained. Respect the current permissions."
            Status.COMPLETE -> Unit
        }
        val raw = result.output
        val lines = if (raw.isEmpty()) emptyList() else raw.lines()
        val limitedLines = lines.take(MAX_OUTPUT_LINES)
        val limitedOutput = limitedLines.joinToString("\n").truncate(MAX_OUTPUT_CHARS)

        val truncatedInfo = buildString {
            val linesTruncated = lines.size - limitedLines.size
            if (linesTruncated > 0) append(" (showing first ${limitedLines.size} lines)")
            val charsTruncated = raw.length - limitedOutput.length
            if (charsTruncated > 0) append(" (truncated $charsTruncated chars)")
        }

        val s = buildString {
            appendLine("Pattern: ${result.pattern}")
            appendLine("Scope: ${result.scope}")
            appendLine("Total matches: ${result.totalMatches}")
            if (result.matches.isNotEmpty()) {
                appendLine()
                appendLine(limitedOutput)
                if (truncatedInfo.isNotEmpty()) appendLine(truncatedInfo.trim())
            } else {
                appendLine(raw.ifBlank { "No matches found." })
            }
        }.trimEnd()
        return s.truncateToolResult()
    }
}

private fun String.truncate(max: Int): String =
    if (length <= max) this else this.substring(0, max)

private fun String.condenseWhitespace(): String =
    this.replace("\r", " ").replace("\n", " ").replace(Regex("\\s+"), " ").trim()
