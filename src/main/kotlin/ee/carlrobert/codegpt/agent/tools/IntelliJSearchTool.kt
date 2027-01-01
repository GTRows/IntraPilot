// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.JSONSerializer
import com.intellij.find.TextSearchService
import com.intellij.ide.util.gotoByName.ContributorsBasedGotoByModel
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.util.indexing.FindSymbolParameters
import com.intellij.ide.util.gotoByName.GotoClassModel2
import com.intellij.ide.util.gotoByName.GotoFileModel
import com.intellij.ide.util.gotoByName.GotoSymbolModel2
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.PsiSearchHelper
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
        For the workspace root use pattern "*" and mode "list" without a path. To list a directory use
        mode "list", pattern "*" and its path. Use mode "glob" for file patterns such as src/**/*.kt.
        Do not search or read protected metadata (.intrapilot, .proxyai, .ai, .idea, .git). Use supplied guidance.
        Use mode 'text' for literal text in project documents, such as routes and error messages.
        Use mode 'callers' with an exact Java method name to find IntelliJ-resolved references and their enclosing methods.
        Use 'usages' or 'implementations' with a qualified Java class (package.Type) or package.Type#method.
        Results stay inside the requested scope. All overloads of the specified method are considered.
        Use 'map' with * or a keyword for a bounded local module, file and Java symbol map with inferred calls.
        Use 'impact' with web:project/relative/page.jsp or web:project/relative/app.js to follow local scripts,
        static Spring routes, resolved Java calls, Mapper XML statements and application property candidates.
        For a screen name use web:?name, which needs one matching JS or JSP file.
        Omit fileType and use a scope containing client, server and resources. Verify profile activation independently.
        Use 'impact' with package.Class#method or package.Class#method:declarationLine for resolved Java references up to three hops.
        Empty text searches may try up to two user dictionary alternatives, reported separately.
        For a phrase in one file use {"pattern":"example","mode":"text","scope":"file","path":"src/Example.kt"}.
        Return at most one match per line. For specific line numbers use Read, never a search offset.
        On timeout use the partial locations with Read, a narrower path or an independent task. Never assume absence.
    """.trimIndent(),
    hookManager = hookManager,
    sessionId = sessionId,
) {

    companion object {
        const val NAME = "IntelliJSearch"

        internal fun budgetMillis(args: Args, indexing: Boolean): Long = when {
            indexing && args.mode.equals("names", true) -> 4_000L
            args.mode.equals("list", true) -> 45_000L
            args.mode.lowercase() in setOf("text", "regex", "glob") -> when {
                args.scope.equals("file", true) -> 30_000L
                args.path != null || args.scope.equals("directory", true) -> 45_000L
                else -> 60_000L
            }
            args.scope.equals("file", true) -> 15_000L
            args.path != null || args.scope.equals("directory", true) -> 30_000L
            args.mode.equals("names", true) -> 20_000L
            else -> 45_000L
        }

        internal const val PROTECTED_SCOPE = "Protected project metadata. Do not retry with another pattern or Read. Use supplied guidance and continue with accessible files."
        internal const val TIMEOUT_MESSAGE = "Search timed out. Match count unknown. Narrow the scope or use Read on a known file. Do not repeat the same search."
        private const val JAVA_IDENTIFIER = "[A-Za-z_$][A-Za-z0-9_$]*"
        private val METHOD_NAME = Regex(JAVA_IDENTIFIER)
        private val RELATED_SYMBOL = Regex("""$JAVA_IDENTIFIER(?:\.$JAVA_IDENTIFIER)*(?:#$JAVA_IDENTIFIER)?""")
        private val SCRIPT_EXTENSIONS = setOf("js", "mjs", "cjs", "jsx", "ts", "tsx")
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
            "Use names for symbols, text for literal contents, regex for bounded line patterns, glob for file names, list for direct entries in a directory (pattern *), callers for Java method names, usages or implementations for qualified Java symbols, impact for Java reference chains or web:relative/page.jsp flows, map for a ranked project overview"
        )
        val mode: String = "names",
        @property:LLMDescription("Only for mode=list. Skip this many entries, starting at zero. Omit for text search.")
        val offset: Int = 0
    ) {
        internal fun validationError(): String? = when {
            pattern.isBlank() || pattern.length > MAX_CONTEXT_CHARS -> "Search pattern must contain 1 to 200 characters."
            mode.lowercase() !in setOf("names", "text", "callers", "regex", "glob", "list", "map", "impact", "usages", "implementations") -> "Use names, text, callers, regex, glob, list, map, impact, usages or implementations."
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
    enum class Coverage { COMPLETE, PARTIAL, UNKNOWN }

    @Serializable
    enum class Evidence { RESOLVED, LITERAL, CANDIDATE, UNKNOWN }

    @Serializable
    enum class Limit { TRAVERSAL, RESOLUTION, DOCUMENT, UNSUPPORTED, DEPTH, RESULT_CAP, ALIAS, TIMEOUT, DENIED, OFFSET, REWRITTEN, DECODING, SIZE, INDEXING, TEXT_CANDIDATE }

    @Serializable
    data class Result(
        val pattern: String,
        val scope: String,
        val totalMatches: Int?,
        val matches: List<SearchMatch>,
        val output: String,
        val status: Status = if (totalMatches == null) Status.FAILED else Status.COMPLETE,
        val coverage: Coverage = Coverage.UNKNOWN,
        val resolution: Coverage = Coverage.UNKNOWN,
        val evidence: Evidence = Evidence.UNKNOWN,
        val limits: List<Limit> = emptyList(),
        val displayClipped: Boolean = false
    ) {
        fun definitiveEmpty() = status == Status.COMPLETE && coverage == Coverage.COMPLETE &&
            evidence == Evidence.LITERAL && limits.isEmpty() && totalMatches == 0 && matches.isEmpty() && !displayClipped

        fun denied() = status == Status.DENIED || Limit.DENIED in limits
        fun timedOut() = status == Status.TIMED_OUT || Limit.TIMEOUT in limits

        internal fun withAlternatives(attempts: List<Pair<String, Result>>, limit: Int): Result {
            val groups = mutableListOf("Original literal: no matches.")
            val hits = mutableListOf<SearchMatch>()
            val reasons = linkedSetOf<Limit>()
            for ((term, result) in attempts) {
                reasons.addAll(result.limits)
                if (result.status != Status.COMPLETE) {
                    reasons += Limit.ALIAS
                    if (result.status == Status.TIMED_OUT) {
                        reasons += Limit.TIMEOUT
                        if (result.matches.isNotEmpty()) {
                            hits += result.matches.take(limit - hits.size)
                            groups += result.output
                        }
                    }
                    if (result.status == Status.DENIED) reasons += Limit.DENIED
                    groups += "Alternative search incomplete (${result.status})."
                    break
                }
                if (result.coverage != Coverage.COMPLETE) reasons += Limit.ALIAS
                groups += "Alternative '$term':\n" + result.output.ifBlank { "No matches." }
                hits += result.matches
            }
            if (hits.size >= limit) reasons += Limit.RESULT_CAP
            val raw = groups.joinToString("\n")
            return copy(totalMatches = hits.size, matches = hits, output = raw.truncate(MAX_OUTPUT_CHARS),
                coverage = if (reasons.isEmpty()) Coverage.COMPLETE else Coverage.PARTIAL,
                evidence = Evidence.CANDIDATE, limits = reasons.toList(),
                displayClipped = raw.length > MAX_OUTPUT_CHARS || raw.count { it == '\n' } >= MAX_OUTPUT_LINES ||
                    attempts.any { it.second.displayClipped })
        }
    }

    @Serializable
    data class SearchMatch(
        val file: String,
        val line: Int?,
        val column: Int?,
        val text: String,
        val context: String?,
        val contextClipped: Boolean = false
    )

    override suspend fun doExecute(args: Args): Result =
        ee.carlrobert.codegpt.agent.timedLookup {
            val metrics = currentCoroutineContext()[ee.carlrobert.codegpt.agent.ToolTimings]
            val start = System.nanoTime()
            try {
                lookup(args).also { metrics?.scanned(it) }
            } finally {
                metrics?.add("Search", start)
            }
        }

    private suspend fun lookup(args: Args): Result {
        currentCoroutineContext().ensureActive()
        args.validationError()?.let { return failedSearch(it) }
        val mode = args.mode.lowercase()
        val directory = args.scope?.lowercase() !in setOf("file", "module")
        val path = args.path?.takeUnless { directory && mode in setOf("names", "list", "glob") && it in setOf(".", "./", ".\\") }
        val scope = if (path == null && args.path != null) "project" else args.scope
        val wildcard = args.pattern.any { it == '*' || it == '?' }
        val effective = when {
            mode == "names" && args.pattern == "*" && directory -> "list"
            mode == "names" && directory && (wildcard || (args.pattern.any { it == '/' || it == '\\' } &&
                '.' in args.pattern.substringAfterLast('/').substringAfterLast('\\'))) -> "glob"
            else -> mode
        }
        val lookup = args.copy(mode = effective, path = path, scope = scope)
        if (path != null && ProjectFileAccess.protectedSegment(path)) return createDeniedResult(args, PROTECTED_SCOPE)
        if (effective in setOf("usages", "implementations", "callers")) return lookupJavaSymbol(lookup)
        if (effective != "glob") return executeLookup(lookup)
        val pattern = args.pattern.replace('\\', '/').removePrefix("./")
        val parts = pattern.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." || ':' in it })
            return failedSearch("Use a relative glob without traversal or empty segments.")
        if (ProjectFileAccess.protectedSegment(pattern)) return createDeniedResult(args, PROTECTED_SCOPE)
        if (parts.size == 1) return executeLookup(lookup.copy(pattern = pattern))
        if (!directory) return failedSearch("Use a relative glob in a directory or project scope.")
        // Start at the literal directory prefix. Never fall back to a wider scope if it is missing.
        val prefix = parts.dropLast(1).takeWhile { '*' !in it && '?' !in it }.joinToString("/")
        val folder = when {
            prefix.isEmpty() -> path
            path == null -> prefix
            else -> path.trimEnd('/', '\\') + "/" + prefix
        }
        return executeLookup(lookup.copy(pattern = pattern, path = folder,
            scope = if (folder == null) scope else "directory"), globBase = path)
    }

    private suspend fun lookupJavaSymbol(args: Args): Result {
        val callers = args.mode == "callers"
        val pattern = args.pattern.trim()
        val shorthand = pattern.endsWith("()") && (callers || '#' in pattern)
        val name = if (shorthand) pattern.dropLast(2) else pattern
        if (callers && !METHOD_NAME.matches(name)) {
            return failedSearch("For callers use only the Java method name, e.g. calculate. Keep the same scope.")
        }
        if (!callers && !RELATED_SYMBOL.matches(name)) {
            return failedSearch("Use package.Type or package.Type#method without parameters or line numbers. " +
                "For literal syntax use text mode in the same scope.")
        }
        val result = executeLookup(args.copy(pattern = name))
        if (!shorthand || result.status != Status.COMPLETE) return result
        val output = "Method name search includes all overloads.\n" + result.output
        return result.copy(pattern = args.pattern, output = output.truncate(MAX_OUTPUT_CHARS),
            displayClipped = result.displayClipped || output.length > MAX_OUTPUT_CHARS ||
                output.count { it == '\n' } >= MAX_OUTPUT_LINES)
    }

    private suspend fun executeLookup(args: Args, globBase: String? = args.path): Result {
        val mode = args.mode.lowercase()
        val maxResults = (args.limit ?: 10).coerceIn(1, 50)
        val indexing = com.intellij.openapi.project.DumbService.isDumb(project)
        val budget = budgetMillis(args, indexing)
        val script = args.path?.substringAfterLast('.')?.lowercase() in SCRIPT_EXTENSIONS
        if (mode == "names" && script && args.scope?.lowercase() != "directory" &&
            args.pattern.removeSuffix("()").matches(Regex("""[\p{L}_$][\p{L}\p{N}\p{M}_$]*"""))) {
            val literal = IntelliJSearchTool(project, alternateSession, alternateHooks).also { it.expandDictionary = false }
                .executeLookup(args.copy(mode = "text", scope = "file", pattern = args.pattern.removeSuffix("()")))
            if (literal.status != Status.COMPLETE) return literal
            return literal.copy(pattern = args.pattern, evidence = Evidence.CANDIDATE,
                coverage = if (literal.coverage == Coverage.COMPLETE) Coverage.UNKNOWN else literal.coverage,
                limits = (literal.limits + Limit.TEXT_CANDIDATE + listOfNotNull(Limit.INDEXING.takeIf { indexing })).distinct(),
                output = "Script identifier occurrences. Verify the declaration with Read.\n" + literal.output)
        }
        val window = if (mode in setOf("text", "glob", "regex")) ScanWindow(System.nanoTime(), budget) else null
        val first = try {
            withTimeout(window?.ceilingMillis ?: budget) {
                if (window != null) scan(args, maxResults, window, globBase)
                else search(args, mode, maxResults)
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            if (window != null && window.completed.isNotEmpty()) return partialScan(args, window)
            if (indexing && window == null && mode != "list") return Result(args.pattern,
                args.path ?: args.scope ?: "project", null, emptyList(),
                "Index not ready. Match count unknown. Use text search or wait for indexing.",
                Status.TIMED_OUT, limits = listOf(Limit.INDEXING, Limit.TIMEOUT))
            return recoverTimeout(args)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: ProcessCanceledException) {
            throw cancelled
        } catch (e: Exception) {
            return failedSearch(ProjectFileAccess.exclusion(e.message.orEmpty()) ?: when {
                e.message == "Parent directory must exist" -> "Path not found. List the parent directory to verify the relative path."
                else -> "Check the search pattern and project scope."
            })
        } ?: return failedSearch("Check the project path and the file or directory scope.")

        if (first.timedOut() && first.matches.isEmpty() && window != null) {
            val fallback = recoverTimeout(args)
            return if (fallback.matches.isEmpty()) first else fallback
        }
        if (mode != "text" || !expandDictionary || !first.definitiveEmpty()) return first
        val terms = searchVariants(project.service<ProjectCodeMap>().dictionary(), args.pattern, args.caseSensitive == true)
        if (terms.isEmpty()) return first
        val attempts = mutableListOf<Pair<String, Result>>()
        val alternate = IntelliJSearchTool(project, alternateSession, alternateHooks).also { it.expandDictionary = false }
        var remaining = maxResults
        for (term in terms) {
            currentCoroutineContext().ensureActive()
            val result = alternate.execute(args.copy(pattern = term, limit = remaining))
            attempts += term to result
            remaining -= result.matches.size
            if (result.status != Status.COMPLETE || remaining <= 0) break
        }
        return first.withAlternatives(attempts, maxResults)
    }

    private val alternateSession = sessionId
    private val alternateHooks = hookManager
    private var expandDictionary = true

    internal suspend fun recoverTimeout(args: Args): Result {
        currentCoroutineContext().ensureActive()
        val leads = if (args.mode.lowercase() in setOf("text", "names") && args.validationError() == null) {
            try {
                withTimeout(900L) { search(args, "exactFilename", (args.limit ?: 3).coerceIn(1, 3)) }?.matches.orEmpty()
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                emptyList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cancelled: ProcessCanceledException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        } else emptyList()
        currentCoroutineContext().ensureActive()
        val output = if (leads.isEmpty()) TIMEOUT_MESSAGE else TIMEOUT_MESSAGE +
            "\nPartial leads in the same scope only. Original lookup unresolved. Continue independent work.\n" +
            leads.joinToString("\n") {
                relativeLocation(it.file) + (it.line?.let { n -> ":$n (literal match)" } ?: " (exact filename)")
            }
        return Result(args.pattern, args.scope ?: "project", null, leads, output, Status.TIMED_OUT,
            evidence = Evidence.CANDIDATE, limits = listOf(Limit.TIMEOUT))
    }

    internal class ScanWindow(
        val started: Long,
        val budgetMillis: Long,
        val clock: () -> Long = System::nanoTime
    ) {
        val completed = HashSet<VirtualFile>()
        val hits = mutableListOf<SearchMatch>()
        val limits = linkedSetOf<Limit>()
        var revision: Any? = null
        var passes = 0
        val ceilingMillis = minOf(120_000L, budgetMillis * 3)
        var sliceMillis = 750L
            private set
        private var previousPageMillis = 0L
        private var deadlineMillis = minOf(budgetMillis, ceilingMillis)
        private fun elapsedMillis() = (clock() - started) / 1_000_000L
        fun nearDeadline() = elapsedMillis() >= deadlineMillis - 300
        fun remainingMillis() = deadlineMillis - elapsedMillis()

        fun advance(files: Set<VirtualFile>): Boolean {
            val now = elapsedMillis()
            val progressed = completed.addAll(files)
            if (!progressed || now >= deadlineMillis || now >= ceilingMillis - 300) return false
            val elapsed = now - previousPageMillis
            previousPageMillis = now
            sliceMillis = when {
                elapsed > sliceMillis * 2 -> (sliceMillis / 2).coerceAtLeast(250L)
                elapsed < sliceMillis -> (sliceMillis + 125).coerceAtMost(750L)
                else -> sliceMillis
            }
            deadlineMillis = minOf(ceilingMillis, now + budgetMillis)
            return true
        }

        // Only a successfully completed read action may advance the cursor.
        inner class Page {
            val files = HashSet<VirtualFile>()
            private val start = clock()
            var paused = false
                private set

            fun seen(file: VirtualFile) = file in completed || file in files

            fun accept(file: VirtualFile): Boolean {
                if (files.isNotEmpty() && (clock() - start >= sliceMillis * 1_000_000L || files.size >= 4096 || nearDeadline())) {
                    paused = true
                    return false
                }
                files.add(file)
                return true
            }
        }
    }

    private data class SourceStamp(val file: VirtualFile, val path: String, val time: Long, val length: Long,
                                   val revision: Long, val document: Document?, val edit: Long?, val dirty: Boolean,
                                   val charset: java.nio.charset.Charset)
    private data class Step(val result: Result, val page: ScanWindow.Page? = null, val sources: List<SourceStamp> = emptyList())

    internal suspend fun scan(args: Args, maxResults: Int, window: ScanWindow, globBase: String? = args.path): Result? {
        require(window.revision == null && maxResults in 1..50)
        val mode = args.mode.lowercase()
        val generation = ee.carlrobert.codegpt.agent.searchRevision(project)
        window.revision = generation
        while (true) {
            currentCoroutineContext().ensureActive()
            val step = withTimeout(window.remainingMillis()) {
                searchPage(args, mode, maxResults, window, globBase)
            } ?: return null
            val page = step.page
            val result = step.result
            window.passes++
            if (generation != ee.carlrobert.codegpt.agent.searchRevision(project))
                return failedSearch("Project or access rules changed. Discarded the interrupted scan.")
            if (page == null || !page.paused) return result
            window.hits.addAll(result.matches.drop(window.hits.size))
            window.limits.addAll(result.limits)
            if (!window.advance(page.files)) return partialScan(args, window)
            if (window.completed.size >= 100_000) return result.copy(
                limits = (window.limits + Limit.TRAVERSAL).toList(), coverage = Coverage.PARTIAL,
                output = "Partial scan. Narrow the directory to continue.\n" + result.output)
            kotlinx.coroutines.yield()
        }
    }

    private fun partialScan(args: Args, window: ScanWindow): Result {
        if (window.revision != ee.carlrobert.codegpt.agent.searchRevision(project))
            return failedSearch("Project or access rules changed. Discarded the interrupted scan.")
        val leads = window.hits.map { it.copy(context = null, text = "") }
        val output = TIMEOUT_MESSAGE + "\nPartial scan. Checked " + window.completed.size +
            " files. Continue with a smaller directory or Read these locations.\n" +
            leads.joinToString("\n") { relativeLocation(it.file) + (it.line?.let { n -> ":$n" } ?: "") }
        return Result(args.pattern, args.scope ?: args.path ?: "project", null, leads, output.truncate(MAX_OUTPUT_CHARS),
            Status.TIMED_OUT, Coverage.PARTIAL, evidence = Evidence.LITERAL,
            limits = (window.limits + Limit.TIMEOUT).toList(), displayClipped = output.length > MAX_OUTPUT_CHARS)
    }

    private suspend fun search(args: Args, mode: String, limit: Int): Result? {
        val first = searchPage(args, mode, limit, null) ?: return null
        if (first.sources.isEmpty()) return first.result
        val snapshots = mutableMapOf<VirtualFile, String>()
        if (currentSources(first, snapshots, true)) return first.result
        val retry = searchPage(args, mode, limit, null, snapshots = snapshots) ?: return null
        return if (currentSources(retry, snapshots, false)) retry.result
        else failedSearch("Source files changed during inspection. Verify the current editor and disk revisions.")
    }

    private fun stamp(file: VirtualFile): SourceStamp {
        val manager = FileDocumentManager.getInstance()
        val document = manager.getDocument(file)
        return SourceStamp(file, file.path, file.timeStamp, file.length, file.modificationStamp,
            document, document?.modificationStamp, document != null && manager.isDocumentUnsaved(document),
            ProjectFileAccess.fileCharset(project, file))
    }

    private suspend fun currentSources(step: Step, snapshots: MutableMap<VirtualFile, String>,
                                       refresh: Boolean): Boolean = withContext(Dispatchers.IO) {
        val sources = step.sources
        val cited = step.result.matches.mapTo(hashSetOf()) { it.file }
        val access = ProjectFileAccess(project.basePath)
        var changed = false
        var xmlBytes = 0L
        for (source in sources) {
            currentCoroutineContext().ensureActive()
            val xml = source.file.extension == "xml"
            if (source.dirty) {
                if (source.file in snapshots) return@withContext false
                continue
            }
            val path = access.resolve(source.path)
            val state = java.nio.file.Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)
            require(state.isRegularFile)
            if (xml || source.length == state.size() && source.time == state.lastModifiedTime().toMillis()) {
                if (!xml && source.path !in cited) continue
                val text = access.readChecked(path) { size ->
                    if (xml) {
                        xmlBytes += size
                        require(xmlBytes <= 1_000_000)
                    }
                    val bytes = java.nio.file.Files.newInputStream(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        .use { it.readNBytes(size.toInt() + 1) }
                    require(bytes.size.toLong() == size)
                    ProjectFileAccess.normalizeText(access.decodeObservation(bytes, source.charset).removePrefix("\uFEFF"))
                }
                val used = snapshots[source.file] ?: source.document?.immutableCharSequence
                if (used != null && text.contentEquals(used)) continue
                if (xml && refresh) {
                    snapshots[source.file] = text
                    changed = true
                    continue
                }
            }
            changed = true
            if (refresh && com.intellij.openapi.application.readAction { source.file.isValid && stamp(source.file) == source }) {
                source.file.refresh(false, false)
            }
        }
        !changed && com.intellij.openapi.application.readAction {
            sources.all { it.file.isValid && stamp(it.file) == it }
        }
    }

    private suspend fun searchPage(args: Args, mode: String, limit: Int, window: ScanWindow?, globBase: String? = args.path,
                                   snapshots: Map<VirtualFile, String> = emptyMap()): Step? = withContext(Dispatchers.IO) {
        val target = args.path?.let { resolvePath(it) }
        if (args.path != null && target == null) return@withContext null
        if (args.scope.equals("file", true) && target?.isDirectory != false) return@withContext null
        if (args.scope.equals("directory", true) && target?.isDirectory != true) return@withContext null
        val searchContext = currentCoroutineContext()
        val check = {
            searchContext.ensureActive()
            ProgressManager.checkCanceled()
        }
        val metrics = searchContext[ee.carlrobert.codegpt.agent.ToolTimings]
        val waiting = System.nanoTime()
        val indexing = window == null && mode != "list" && com.intellij.openapi.project.DumbService.isDumb(project)
        val started = java.util.concurrent.atomic.AtomicBoolean()
        val promise = ReadAction.nonBlocking<Step> {
            if (started.compareAndSet(false, true)) metrics?.add(if (indexing) "Index wait" else "Search wait", waiting)
            check()
            if (window != null && window.revision != ee.carlrobert.codegpt.agent.searchRevision(project))
                return@nonBlocking Step(failedSearch("Project or access rules changed during the scan."))
            val scope = createSearchScope(args, target)
            val limits = linkedSetOf<Limit>().apply { window?.let { addAll(it.limits) } }
            val inspectedResources = linkedSetOf<VirtualFile>()
            val page = window?.Page()
            if (window != null && window.hits.isNotEmpty()) {
                val access = SearchScopeAccess(project, args, scope)
                if (window.hits.any { hit -> resolvePath(hit.file)?.let(access::accepts) != true })
                    return@nonBlocking Step(failedSearch("A previous match is no longer accessible."))
            }
            val (matches, note) = when (mode) {
                "map" -> project.service<ProjectCodeMap>().collect(args, target, scope, limit, check, limits)
                "impact" -> try {
                    if (args.pattern.startsWith("web:")) webImpact(project, args, target, scope, limit, check, limits, inspectedResources, snapshots)
                    else javaImpact(project, args, scope, limit, check, limits)
                } catch (problem: ImpactProblem) {
                    return@nonBlocking Step(failedSearch(problem.reason))
                }
                "exactFilename" -> {
                    val files = exactFilename(args, scope, limit, check)
                    val symbol = args.pattern.matches(Regex("[a-zA-Z_][a-zA-Z_0-9]{2,99}"))
                    if (files.isEmpty() && args.mode.equals("text", true) && (symbol || args.pattern.matches(Regex("[0-9]{3,}")))) searchText(args, target, scope, limit, check, indexedOnly = true) to ""
                    else files to ""
                }
                "list" -> listItems(args, target, limit, check) to ""
                "glob", "regex", "text" -> searchText(args, target, scope, limit, check, limits = limits,
                    page = page, prior = window?.hits.orEmpty(), globBase = globBase) to ""
                "usages", "implementations" -> findRelated(args, scope, limit, check) to ""
                "callers" -> findMethodCallers(args, scope, limit, check) to ""
                else -> searchEverywhere(args, scope, limit, check) to ""
            }
            val output = buildString {
                if (note.isNotEmpty()) appendLine(note)
                if (Limit.DECODING in limits) appendLine("Cannot decode some text. Check IntelliJ file encoding before retrying.")
                if (Limit.SIZE in limits) appendLine("Files above the 16 MiB read limit were skipped.")
                if (Limit.DOCUMENT in limits) appendLine("Some files were unavailable. Coverage is partial.")
                if (mode == "names" && matches.isEmpty())
                    appendLine("No indexed candidates. Try text mode in a specific file. Absence is not established.")
                append(formatOutput(matches, args))
                if (mode == "list" && matches.size == limit && args.offset + limit <= 10000)
                    append("\nNext page offset: " + (args.offset + limit))
            }
            if (matches.size >= limit) limits += Limit.RESULT_CAP
            if (args.offset > 0) limits += Limit.OFFSET
            val evidence = when (mode) {
                "text", "regex", "glob", "list" -> Evidence.LITERAL
                "callers", "usages", "implementations" -> Evidence.RESOLVED
                "impact" -> if (args.pattern.startsWith("web:")) Evidence.CANDIDATE else Evidence.RESOLVED
                else -> Evidence.CANDIDATE
            }
            val coverage = when {
                limits.isNotEmpty() -> Coverage.PARTIAL
                mode in setOf("text", "regex", "glob") -> Coverage.COMPLETE
                else -> Coverage.UNKNOWN
            }
            val resolution = when {
                Limit.RESOLUTION in limits || Limit.DEPTH in limits -> Coverage.PARTIAL
                evidence == Evidence.RESOLVED && limits.isEmpty() -> Coverage.COMPLETE
                else -> Coverage.UNKNOWN
            }
            val sources = if (mode == "impact" && args.pattern.startsWith("web:")) {
                val access = SearchScopeAccess(project, args, scope)
                for (path in matches.map { it.file }.distinct()) {
                    val file = LocalFileSystem.getInstance().findFileByPath(path)?.takeIf(access::accepts)
                        ?: return@nonBlocking Step(failedSearch("A source is no longer accessible."))
                    inspectedResources += file
                }
                inspectedResources.map(::stamp)
            } else emptyList()
            Step(Result(args.pattern, args.scope ?: args.path ?: "project", matches.size, matches,
                output.truncate(MAX_OUTPUT_CHARS), coverage = coverage, evidence = evidence,
                resolution = resolution, limits = limits.toList(),
                displayClipped = output.length > MAX_OUTPUT_CHARS || output.count { it == '\n' } >= MAX_OUTPUT_LINES), page, sources)
        }.let { action ->
            if (mode == "list" || window != null) action else action.inSmartMode(project)
        }.expireWith(project).submit(AppExecutorUtil.getAppExecutorService())
        suspendCancellableCoroutine<Step> { continuation ->
            continuation.invokeOnCancellation { promise.cancel(true) }
            promise.onSuccess { continuation.resume(it) }
            promise.onError { continuation.resumeWithException(it) }
        }
    }

    private fun exactFilename(args: Args, scope: GlobalSearchScope, limit: Int, check: () -> Unit): List<SearchMatch> {
        val access = SearchScopeAccess(project, args, scope)
        val matches = mutableListOf<SearchMatch>()
        FilenameIndex.processFilesByName(args.pattern, true, scope, Processor<VirtualFile> { file ->
            check()
            if (access.accepts(file) && file.name.equals(args.pattern, args.caseSensitive != true))
                matches += SearchMatch(file.path, null, null, file.name, "Exact filename")
            matches.size < limit
        })
        return matches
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
            status = Status.DENIED, limits = listOf(Limit.DENIED)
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
        val visible = project.service<ProxyAISettingsService>().searchVisibility()
        val access = ProjectFileAccess(project.basePath)
        val index = ProjectFileIndex.getInstance(project)
        val children = folder.children
        require(children.size <= 20_000)
        return children.asSequence().sortedBy { it.name }.onEach { checkCancelled() }
            .filter { matchesFileType(it, args.fileType) && index.isInContent(it) && visible(it) &&
                runCatching { access.resolve(it.path) }.isSuccess }
            .drop(args.offset).take(limit)
            .map { SearchMatch(it.path, null, null, it.name, if (it.isDirectory) "directory" else "file") }.toList()
    }

    internal class GuardedLine(private val text: String, val check: () -> Unit,
                               private var remaining: Int = 100_000) : CharSequence by text {
        override fun get(index: Int): Char {
            require(--remaining > 0) { "Pattern too expensive" }
            if (remaining % 1024 == 0) check()
            return text[index]
        }
        override fun toString() = text
    }

    private fun scanLiteral(
        text: String, pattern: String, ignoreCase: Boolean, check: () -> Unit,
        accept: (line: Int, column: Int, start: Int, end: Int) -> Boolean
    ) {
        if ('\n' in pattern || '\r' in pattern) return
        var line = 1
        var start = 0
        while (start < text.length) {
            check()
            val at = text.indexOf(pattern, start, ignoreCase)
            if (at < 0) return
            var cursor = start
            while (cursor < at) {
                if (cursor % 4096 == 0) check()
                val c = text[cursor++]
                if (c == '\n' || c == '\r') {
                    if (c == '\r' && text.getOrNull(cursor) == '\n') cursor++
                    line++
                    start = cursor
                }
            }
            var end = at + pattern.length
            while (end < text.length && text[end] != '\r' && text[end] != '\n') {
                if (end % 4096 == 0) check()
                end++
            }
            if (!accept(line, at - start, start, end) || end == text.length) return
            start = end + if (text[end] == '\r' && text.getOrNull(end + 1) == '\n') 2 else 1
            line++
        }
    }

    private class FileGlob(pattern: String, private val sensitive: Boolean) {
        private val parts = pattern.split('/')
        val directChildren = parts.size > 1 && parts.last() != "**" &&
            parts.dropLast(1).none { '*' in it || '?' in it }

        fun matches(path: String): Boolean {
            if (parts.size == 1) return segment(parts[0], path)
            val names = path.split('/')
            return wildcard(parts.size, names.size, { parts[it] == "**" }) { p, n -> segment(parts[p], names[n]) }
        }

        private fun segment(mask: String, name: String) =
            wildcard(mask.length, name.length, { mask[it] == '*' }) { p, n ->
                mask[p] == '?' || mask[p].equals(name[n], ignoreCase = !sensitive)
            }

        private inline fun wildcard(size: Int, length: Int, star: (Int) -> Boolean, accept: (Int, Int) -> Boolean): Boolean {
            var p = 0
            var n = 0
            var retry = -1
            var next = 0
            while (n < length) {
                when {
                    p < size && star(p) -> { retry = ++p; next = n }
                    p < size && accept(p, n) -> { p++; n++ }
                    retry >= 0 -> { p = retry; n = ++next }
                    else -> return false
                }
            }
            while (p < size && star(p)) p++
            return p == size
        }
    }

    private fun searchText(
        args: Args,
        target: VirtualFile?,
        scope: GlobalSearchScope,
        limit: Int,
        checkCancelled: () -> Unit,
        indexedOnly: Boolean = false,
        limits: MutableSet<Limit> = linkedSetOf(),
        page: ScanWindow.Page? = null,
        prior: List<SearchMatch> = emptyList(),
        globBase: String? = args.path
    ): List<SearchMatch> {
        val access = ProjectFileAccess(project.basePath)
        val visible = project.service<ProxyAISettingsService>().searchVisibility()
        val index = ProjectFileIndex.getInstance(project)
        val matches = prior.toMutableList()

        if (args.mode.equals("text", true) && args.pattern.any { it == '\n' || it == '\r' }) limits += Limit.UNSUPPORTED
        val flags = if (args.caseSensitive == true) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val glob = if (args.mode.equals("glob", true)) FileGlob(args.pattern, args.caseSensitive == true) else null
        val base = if (glob != null && '/' in args.pattern)
            (globBase?.let { access.resolve(it).toString() } ?: requireNotNull(project.basePath)).replace('\\', '/').trimEnd('/') + "/"
        else null
        val regex = if (args.mode.equals("regex", true)) Regex(args.pattern, flags) else null
        fun visit(file: VirtualFile): Boolean {
            checkCancelled()
            if (file.isDirectory || page?.seen(file) == true || !file.isInLocalFileSystem || !scope.contains(file) ||
                !matchesFileType(file, args.fileType) || !visible(file) || !index.isInContent(file)
            ) return true

            if (page != null && !page.accept(file)) return !page.paused
            if (glob != null) {
                val candidate = if (base == null) file.name else {
                    if (!file.path.startsWith(base, ignoreCase = !com.intellij.openapi.util.SystemInfo.isFileSystemCaseSensitive)) return true
                    file.path.substring(base.length)
                }
                if (glob.matches(candidate)) {
                    if (runCatching { access.resolve(file.path) }.isSuccess)
                        matches.add(SearchMatch(file.path, null, null, file.name, null))
                    else limits += Limit.DOCUMENT
                }
                return matches.size < limit
            }
            if (file.fileType.isBinary) return true
            val content = runCatching {
                val path = java.nio.file.Path.of(file.path)
                require(path.isAbsolute)
                access.readPageChecked(path) { size ->
                    val manager = FileDocumentManager.getInstance()
                    val document = manager.getCachedDocument(file)
                    if (document != null && (manager.isDocumentUnsaved(document) ||
                            size <= ProjectFileAccess.MAX_BYTES && file.length == size &&
                            file.timeStamp == java.nio.file.Files.getLastModifiedTime(path).toMillis())) {
                        require(document.textLength <= ProjectFileAccess.MAX_READ_BYTES)
                        document.text.also { require('\u0000' !in it) }
                    } else {
                        val bytes = java.nio.file.Files.newInputStream(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            .use { it.readNBytes(size.toInt() + 1) }
                        require(bytes.size.toLong() == size)
                        checkCancelled()
                        val charset = ProjectFileAccess.observationCharset(bytes, ProjectFileAccess.fileCharset(project, file))
                        access.decodeObservation(bytes, charset).removePrefix("\uFEFF")
                    }
                }
            }.getOrElse { failure ->
                if (failure is ProcessCanceledException || failure is CancellationException || failure is Error) throw failure
                limits += when {
                    failure.cause is java.nio.charset.CharacterCodingException -> Limit.DECODING
                    file.length > ProjectFileAccess.MAX_READ_BYTES -> Limit.SIZE
                    else -> Limit.DOCUMENT
                }
                return true
            }

            if (regex == null) {
                scanLiteral(content, args.pattern, args.caseSensitive != true, checkCancelled) { line, col, start, end ->
                    val at = start + col
                    val left = maxOf(start, at - MAX_CONTEXT_CHARS / 2)
                    matches.add(SearchMatch(file.path, line, col, content.substring(at, at + args.pattern.length),
                        content.substring(left, minOf(end, left + MAX_CONTEXT_CHARS)),
                        contextClipped = left > start || end - left > MAX_CONTEXT_CHARS))
                    matches.size < limit && !args.outputMode.equals("files_with_matches", true)
                }
                return matches.size < limit
            }
            for ((lineIndex, line) in content.lineSequence().withIndex()) {
                checkCancelled()
                val hit = regex.find(GuardedLine(line, checkCancelled)) ?: continue
                val column = hit.range.first
                val contextStart = (column - MAX_CONTEXT_CHARS / 2).coerceAtLeast(0)
                matches.add(
                    SearchMatch(
                        file.path,
                        lineIndex + 1,
                        column,
                        line.substring(column, minOf(hit.range.last + 1, column + MAX_CONTEXT_CHARS)),
                        line.substring(contextStart, minOf(line.length, contextStart + MAX_CONTEXT_CHARS)),
                        contextClipped = contextStart > 0 || line.length - contextStart > MAX_CONTEXT_CHARS
                    )
                )
                if (matches.size == limit) return false
                if (args.outputMode.equals("files_with_matches", ignoreCase = true)) break
            }
            return true
        }

        // Whole words are only a priority hint. A complete substring index can exclude non-candidates.
        val priority = java.util.concurrent.ConcurrentHashMap.newKeySet<VirtualFile>()
        val useIndexes = target?.isDirectory != false && args.mode.equals("text", true) &&
            !com.intellij.openapi.project.DumbService.isDumb(project)
        if (useIndexes) {
            val word = Regex("[A-Za-z0-9_]{3,}").findAll(args.pattern).maxByOrNull { it.value.length }?.value
            if (word != null) {
                PsiSearchHelper.getInstance(project).processAllFilesWithWord(word, scope, Processor<PsiFile> {
                    checkCancelled()
                    it.virtualFile?.let(priority::add)
                    priority.size < 64
                }, args.caseSensitive == true)
                for (file in priority) if (!visit(file)) break
                if (!indexedOnly && (matches.size == limit || page?.paused == true)) return matches
            }
        }
        if (indexedOnly) {
            if (target?.isDirectory == false) visit(target)
            return matches.map { it.copy(context = null) }
        }
        val substringIndex = if (useIndexes &&
            args.pattern.length >= 3 && args.pattern.all { it.code in 32..126 }) TextSearchService.getInstance() else null
        val candidates = java.util.concurrent.ConcurrentHashMap.newKeySet<VirtualFile>()
        val covered = substringIndex?.processFilesWithText(args.pattern, Processor { file ->
            checkCancelled()
            candidates.add(file)
            candidates.size < 4096
        }, scope) == TextSearchService.TextSearchResult.FINISHED
        // Check indexed candidates before walking unrelated roots, even for substring matches.
        for (file in candidates) {
            if (file !in priority && !visit(file)) return matches
        }
        val documents = FileDocumentManager.getInstance()
        fun remaining(file: VirtualFile): Boolean {
            checkCancelled()
            if (file in priority || file in candidates || file.isDirectory) return true
            // Large and legacy scripts can be absent from the substring index even inside its scope.
            if (covered && file.length <= ProjectFileAccess.MAX_BYTES &&
                file.extension?.lowercase() !in SCRIPT_EXTENSIONS && file !in candidates && !documents.isFileModified(file) &&
                substringIndex!!.isInSearchableScope(file, project)) return true
            return visit(file)
        }
        when {
            glob != null && target?.isDirectory == true && glob.directChildren -> {
                for (child in target.children) if (!remaining(child)) break
            }
            target == null -> index.iterateContent(::remaining)
            target.isDirectory -> index.iterateContentUnderDirectory(target, ::remaining)
            else -> visit(target)
        }
        return matches
    }

    private fun findRelated(
        args: Args, scope: GlobalSearchScope, limit: Int, check: () -> Unit
    ): List<SearchMatch> {
        val name = args.pattern
        val paths = ProjectFileAccess(project.basePath)
        val visible = project.service<ProxyAISettingsService>().searchVisibility()
        val index = ProjectFileIndex.getInstance(project)
        fun allowed(file: VirtualFile) = file.isInLocalFileSystem && scope.contains(file) &&
            index.isInContent(file) && visible(file) && runCatching { paths.resolve(file.path) }.isSuccess
        val results = linkedMapOf<Pair<String, Int>, SearchMatch>()
        fun collect(element: PsiElement, offset: Int, label: String): Boolean {
            check()
            val source = element.containingFile ?: return true
            val file = source.virtualFile ?: return true
            if (!allowed(file) || !matchesFileType(file, args.fileType)) return true
            val (line, column) = computeLineCol(PsiDocumentManager.getInstance(project).getDocument(source), offset)
            results[file.path to offset] = SearchMatch(file.path, line, column, label, getContextText(source, offset))
            return results.size < limit
        }
        val classes = JavaPsiFacade.getInstance(project).findClasses(name.substringBefore('#'), scope)
        for (type in classes) {
            check()
            if (type.containingFile?.virtualFile?.let(::allowed) != true) continue
            val targets = if ('#' in name) type.findMethodsByName(name.substringAfter('#'), false).toList() else listOf(type)
            for (target in targets) {
                if (args.mode.equals("usages", true)) {
                    com.intellij.psi.search.searches.ReferencesSearch.search(target, scope).forEach(Processor { ref ->
                        collect(ref.element, ref.element.textRange.startOffset + ref.rangeInElement.startOffset, "Usage of $name")
                    })
                } else if (target is PsiMethod) {
                    com.intellij.psi.search.searches.OverridingMethodsSearch.search(target, scope, true).forEach(Processor {
                        collect(it, it.textOffset, "Override in " + it.containingClass?.qualifiedName.orEmpty())
                    })
                } else {
                    com.intellij.psi.search.searches.ClassInheritorsSearch.search(type, scope, true).forEach(Processor {
                        collect(it, it.textOffset, "Subtype " + it.qualifiedName.orEmpty())
                    })
                }
                if (results.size >= limit) return results.values.toList()
            }
        }
        return results.values.toList()
    }

    private fun findMethodCallers(
        args: Args,
        scope: GlobalSearchScope,
        limit: Int,
        checkCancelled: () -> Unit
    ): List<SearchMatch> {
        val name = args.pattern
        val locations = linkedMapOf<Triple<String, Int?, Int?>, SearchMatch>()
        val paths = ProjectFileAccess(project.basePath)
        val visible = project.service<ProxyAISettingsService>().searchVisibility()
        val index = ProjectFileIndex.getInstance(project)
        val methods = PsiShortNamesCache.getInstance(project).getMethodsByName(name, scope)
        for (method in methods) {
            checkCancelled()
            val declaration = method.containingFile?.virtualFile ?: continue
            if (!visible(declaration) || !index.isInContent(declaration) ||
                runCatching { paths.resolve(declaration.path) }.isFailure) continue

            MethodReferencesSearch.search(method, scope, true).forEach(Processor<PsiReference> { reference ->
                checkCancelled()
                val element = reference.element
                val file = element.containingFile
                val virtualFile = file?.virtualFile
                if (virtualFile == null || !virtualFile.isInLocalFileSystem ||
                    !matchesFileType(virtualFile, args.fileType) ||
                    !visible(virtualFile) || !index.isInContent(virtualFile) ||
                    runCatching { paths.resolve(virtualFile.path) }.isFailure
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
        val access = SearchScopeAccess(project, args, scope)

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
                if (!access.accepts(vf)) continue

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

        fun addFromModel(model: ContributorsBasedGotoByModel) {
            checkCancelled()
            val parameters = FindSymbolParameters.wrap(pattern, scope)
            val ranked = RankedSearchNames((max * 8).coerceIn(64, 400))
            model.processNames(Processor<String> { name ->
                checkCancelled()
                val degree = tokenMatchers.maxOfOrNull { it.matchingDegree(name) } ?: Int.MIN_VALUE
                if (degree != Int.MIN_VALUE) ranked.offer(name, degree)
                true
            }, parameters)
            val indicator = ProgressManager.getInstance().progressIndicator ?: EmptyProgressIndicator()
            for (name in ranked.names()) {
                checkCancelled()
                val elements = model.getElementsByName(name, parameters, indicator).filterIsInstance<PsiElement>()
                addElements(name, elements)
                if (results.size >= max) return
            }
        }

        val methodName = pattern.trim().removeSuffix("()")
        if (methodName.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*")) &&
            (args.fileType.isNullOrBlank() || args.fileType.trimStart('.').equals("java", true))
        ) {
            val methods = mutableListOf<PsiMethod>()
            PsiShortNamesCache.getInstance(project).processMethodsWithName(methodName, scope, Processor { method ->
                checkCancelled()
                synchronized(methods) {
                    if (methods.size < 256) methods.add(method)
                    methods.size < 256
                }
            })
            addElements(methodName, methods)
            if (results.isNotEmpty()) return results
        }
        val exact = exactFilename(args, scope, max, checkCancelled)
        if (exact.isNotEmpty()) return exact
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

    private fun relativeLocation(path: String): String {
        val root = workingDirectory.replace('\\', '/').trimEnd('/') + "/"
        return if (path.startsWith(root)) path.removePrefix(root) else path.substringAfterLast('/')
    }

    private fun formatOutput(matches: List<SearchMatch>, args: Args): String {
        val outputMode = args.outputMode?.lowercase() ?: "content"

        val displayed = if (args.mode.lowercase() in setOf("map", "impact")) matches.map {
            it.copy(file = relativeLocation(it.file))
        } else matches
        return when (outputMode) {
            "files_with_matches" -> {
                val lines = displayed.map { it.file }.distinct()
                lines.joinToString("\n")
            }

            "count" -> {
                val fileCounts = displayed.groupBy { it.file }.mapValues { it.value.size }
                val lines = fileCounts.map { "${it.key}: ${it.value}" }
                lines.joinToString("\n")
            }

            "content" -> {
                val lines = displayed.map { match ->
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
                    val range = if (match.contextClipped && match.line != null && match.column != null)
                        " [clipped. Read(offset=${match.line}, limit=1, column=${match.column + 1})]" else ""
                    "$location: ${match.text}$context$range"
                }
                lines.joinToString("\n")
            }

            else -> displayed.joinToString("\n") { "${it.file}: ${it.text}" }
        }
    }

    override fun encodeResultToString(result: Result, serializer: JSONSerializer): String {
        when (result.status) {
            Status.TIMED_OUT -> return if (Limit.INDEXING in result.limits)
                "Search timed out. Index not ready. Match count unknown. Use text search or wait for indexing."
                else if (result.matches.isEmpty() && result.coverage != Coverage.PARTIAL) TIMEOUT_MESSAGE
                else result.output.truncate(MAX_OUTPUT_CHARS).truncateToolResult()
            Status.FAILED -> return result.output.truncateToolResult()
            Status.DENIED -> return if (result.output == PROTECTED_SCOPE) "Search denied. $PROTECTED_SCOPE"
                else "Search denied. No results were obtained. Respect the current permissions."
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
            if (result.coverage == Coverage.COMPLETE && result.evidence == Evidence.LITERAL &&
                result.limits.isEmpty() && !result.displayClipped) {
                appendLine("Total matches: ${result.totalMatches}")
            } else {
                appendLine("Returned matches: ${result.matches.size}. Coverage: ${result.coverage}. Evidence: ${result.evidence}.")
                if (result.limits.isNotEmpty()) appendLine("Limits: ${result.limits.joinToString()}.")
                if (result.displayClipped) appendLine("Display clipped.")
                if (result.matches.isEmpty()) appendLine("Absence is not established.")
            }
            if (result.matches.isNotEmpty()) {
                appendLine()
                appendLine(limitedOutput)
                if (truncatedInfo.isNotEmpty()) appendLine(truncatedInfo.trim())
            } else {
                appendLine(raw.ifBlank { if (result.definitiveEmpty()) "No matches found." else "No results returned." })
            }
        }.trimEnd()
        return s.truncateToolResult()
    }
}

private fun String.truncate(max: Int): String =
    if (length <= max) this else this.substring(0, max)

private fun String.condenseWhitespace(): String =
    this.replace("\r", " ").replace("\n", " ").replace(Regex("\\s+"), " ").trim()

internal class RankedSearchNames(private val limit: Int) {
    private val values = java.util.TreeSet(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

    @Synchronized
    fun offer(name: String, degree: Int) {
        values.add(name to degree)
        if (values.size > limit) values.pollLast()
    }

    @Synchronized
    fun names(): List<String> = values.map { it.first }
}
