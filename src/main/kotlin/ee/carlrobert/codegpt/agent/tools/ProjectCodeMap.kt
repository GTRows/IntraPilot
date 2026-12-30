package ee.carlrobert.codegpt.agent.tools

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.*
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiShortNamesCache
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import ee.carlrobert.codegpt.agent.context.IndexCoordinator
import ee.carlrobert.codegpt.agent.context.ProjectFactStore
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Args
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Limit
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.SearchMatch
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

internal class SearchScopeAccess(project: Project, private val args: Args, private val scope: GlobalSearchScope) {
    private val index = ProjectFileIndex.getInstance(project)
    private val visible = project.service<ProxyAISettingsService>().searchVisibility()
    private val access = ProjectFileAccess(project.basePath)

    fun includesFolder(file: VirtualFile): Boolean =
        file.isValid && file.isInLocalFileSystem && file.isDirectory && scope.contains(file) &&
            index.isInContent(file) && visible(file) && runCatching { access.resolve(file.path) }.isSuccess

    fun accepts(file: VirtualFile): Boolean {
        if (!file.isValid || !file.isInLocalFileSystem || file.isDirectory || !scope.contains(file) ||
            !index.isInContent(file) || !visible(file) || !args.fileType.isNullOrBlank() &&
            !file.extension.equals(args.fileType.trim().removePrefix("."), true)) return false
        return runCatching { access.resolve(file.path) }.isSuccess
    }
}

internal fun searchVariants(text: String, query: String, caseSensitive: Boolean): List<String> {
    val line = text.take(8192).lineSequence().take(100).firstOrNull {
        '=' in it && it.substringBefore('=').trim().equals(query, !caseSensitive)
    } ?: return emptyList()
    return line.substringAfter('=').split(',').map(String::trim)
        .filter { it.length in 1..80 && it.none(Char::isISOControl) && !it.equals(query, !caseSensitive) }
        .distinctBy { if (caseSensitive) it else it.lowercase() }.take(2)
}

@Service(Service.Level.PROJECT)
internal class ProjectCodeMap(private val project: Project) {
    private val dictionaryKey = "intrapilot.search.dictionary"
    fun dictionary(): String = PropertiesComponent.getInstance(project).getValue(dictionaryKey).orEmpty()
    fun setDictionary(text: String) {
        PropertiesComponent.getInstance(project).setValue(dictionaryKey, text.take(8192).ifBlank { null })
        project.getServiceIfCreated(IndexCoordinator::class.java)?.stop()
    }

    private data class Call(val name: String, val offset: Int, val line: Int)
    private class Symbol(
        val label: String, val line: Int, val name: String,
        val offset: Int? = null, val sites: List<Call> = emptyList()
    )
    private data class Edge(val line: Int, val target: Symbol, val file: VirtualFile)
    private class Graph {
        val outgoing = mutableMapOf<Symbol, MutableList<Edge>>()
        val incoming = mutableMapOf<Symbol, Int>()
        var attempts = 0
        var capped = false
    }
    private data class Entry(
        val file: VirtualFile,
        val stamp: Long,
        val documentStamp: Long?,
        val symbols: List<Symbol>,
        val limits: Set<Limit>
    )
    private val entries = ProjectFactStore<Entry>()
    @Volatile private var report = "Project map has not been requested yet."
    fun status(): String = report

    fun invalidate(path: String) = entries.discard(path)
    fun resetFacts() {
        entries.clear()
        report = "Project map is cold."
    }
    fun factUsage(): Pair<Int, Long> = entries.usage()

    private fun install(entry: Entry, warm: Boolean): Boolean {
        val path = entry.file.path
        val weight = 256L + path.length * 2 + entry.symbols.sumOf { symbol ->
            160L + (symbol.name.length + symbol.label.length) * 2 +
                symbol.sites.sumOf { 80L + it.name.length * 2 }
        }
        return entries.put(path, entry, weight, warm)
    }

    // Extract in a cancellable smart read, then let the coordinator recheck the disk and scope outside it.
    internal fun prepareWarm(file: VirtualFile, check: () -> Unit): (() -> Boolean)? {
        val stamp = file.modificationStamp
        val limits = linkedSetOf<Limit>()
        val symbols = extract(file, check, limits)
        check()
        if (Limit.DOCUMENT in limits || Limit.UNSUPPORTED in limits || !file.isValid ||
            file.modificationStamp != stamp || FileDocumentManager.getInstance().isFileModified(file)) return null
        val entry = Entry(file, stamp, null, symbols, limits)
        return { install(entry, true) }
    }

    private fun extract(file: VirtualFile, check: () -> Unit, limits: MutableSet<Limit>): List<Symbol> {
        fun unavailable(reason: Limit): List<Symbol> {
            limits += reason
            return emptyList()
        }
        if (!file.extension.equals("java", true)) return unavailable(Limit.UNSUPPORTED)
        val psi = PsiManager.getInstance(project).findFile(file) as? PsiJavaFile ?: return unavailable(Limit.UNSUPPORTED)
        val document = PsiDocumentManager.getInstance(project).getDocument(psi) ?: return unavailable(Limit.DOCUMENT)
        if (!PsiDocumentManager.getInstance(project).isCommitted(document)) return unavailable(Limit.DOCUMENT)
        if (psi.classes.size > 10) limits += Limit.TRAVERSAL
        val items = mutableListOf<Symbol>()
        var visited = 0
        for (owner in psi.classes.take(10)) {
            check()
            val qualified = owner.qualifiedName ?: continue
            items += Symbol(qualified.take(140), document.getLineNumber(owner.textOffset) + 1,
                owner.name.orEmpty().take(80))
            for (method in owner.methods) {
                if (items.size >= 48) {
                    limits += Limit.TRAVERSAL
                    return items
                }
                check()
                val calls = mutableListOf<Call>()
                method.body?.accept(object : JavaRecursiveElementWalkingVisitor() {
                    override fun visitElement(element: PsiElement) {
                        if (++visited > 4096 || calls.size >= 24) {
                            limits += Limit.TRAVERSAL
                            return
                        }
                        if (visited % 64 == 0) check()
                        if (element is PsiMethodCallExpression) {
                            val reference = element.methodExpression
                            val name = reference.referenceName
                            val token = reference.referenceNameElement
                            if (name != null && token != null && name.length <= 80) {
                                val offset = token.textOffset
                                calls += Call(name, offset, document.getLineNumber(offset) + 1)
                            }
                        }
                        super.visitElement(element)
                    }
                })
                val params = method.parameterList.parameters.take(8).joinToString(",") {
                    it.typeElement?.text?.take(32) ?: "?"
                }
                val signature = "$qualified#${method.name}($params)".take(160)
                items += Symbol(signature, document.getLineNumber(method.textOffset) + 1, method.name.take(80), method.textOffset, calls)
            }
        }
        return items
    }

    // Cache lexical facts only. IntelliJ owns resolution and its invalidation. Rejoin against the
    // current selection so a renamed, uncommitted or excluded target cannot survive via a warm caller.
    private fun resolveGraph(
        nodes: Map<VirtualFile, List<Symbol>>, query: String, check: () -> Unit
    ): Graph {
        val graph = Graph()
        val methods = mutableMapOf<VirtualFile, Map<Int, Symbol>>()
        val names = mutableSetOf<String>()
        val relevant = mutableSetOf<String>()
        for ((file, symbols) in nodes) {
            check()
            val declarations = mutableMapOf<Int, Symbol>()
            for (symbol in symbols) {
                val offset = symbol.offset ?: continue
                declarations[offset] = symbol
                names.add(symbol.name)
                if (query != "*" && symbol.label.contains(query, true)) relevant.add(symbol.name)
            }
            if (declarations.isNotEmpty()) methods[file] = declarations
        }
        val manager = PsiManager.getInstance(project)
        // Prioritize candidate callers of the queried method before sampling unrelated dependencies.
        for (priority in if (query == "*") listOf(false) else listOf(true, false)) {
            for ((source, symbols) in nodes) {
                check()
                var psi: PsiJavaFile? = null
                for (symbol in symbols) {
                    var tried = 0
                    for (site in symbol.sites) {
                        if (site.name !in names) continue
                        val preferred = query != "*" && (site.name in relevant || symbol.label.contains(query, true))
                        if (priority != preferred) continue
                        if (++tried > 3) {
                            graph.capped = true
                            break
                        }
                        if (graph.attempts >= 64) {
                            graph.capped = true
                            return graph
                        }
                        graph.attempts++
                        check()
                        if (psi == null) psi = manager.findFile(source) as? PsiJavaFile
                        val leaf = psi?.findElementAt(site.offset) ?: continue
                        val call = PsiTreeUtil.getParentOfType(leaf, PsiMethodCallExpression::class.java) ?: continue
                        if (call.methodExpression.referenceNameElement?.textOffset != site.offset ||
                            PsiTreeUtil.getParentOfType(call, PsiMethod::class.java)?.textOffset != symbol.offset) continue
                        val resolution = call.resolveMethodGenerics()
                        if (!resolution.isValidResult) continue
                        val declaration = resolution.element as? PsiMethod ?: continue
                        val file = declaration.containingFile?.virtualFile ?: continue
                        val target = methods[file]?.get(declaration.textOffset) ?: continue
                        if (target.name != site.name) continue
                        val edges = graph.outgoing.getOrPut(symbol) { mutableListOf() }
                        if (edges.any { it.target === target }) continue
                        edges += Edge(site.line, target, file)
                        graph.incoming[target] = (graph.incoming[target] ?: 0) + 1
                    }
                }
            }
        }
        return graph
    }

    internal fun collect(args: Args, target: VirtualFile?, scope: GlobalSearchScope, limit: Int,
                         check: () -> Unit, limits: MutableSet<Limit>): Pair<List<SearchMatch>, String> {
        val index = ProjectFileIndex.getInstance(project)
        val access = SearchScopeAccess(project, args, scope)
        val nodes = linkedMapOf<VirtualFile, List<Symbol>>()
        val seen = mutableSetOf<String>()
        val partialFolders = linkedSetOf<String>()
        val rootPrefix = requireNotNull(project.basePath).trimEnd('/') + "/"
        fun skippedIn(folder: VirtualFile?) {
            if (folder != null && partialFolders.size < 4 && folder.path.startsWith(rootPrefix) &&
                folder.path.removePrefix(rootPrefix) !in partialFolders &&
                access.includesFolder(folder)) partialFolders.add(folder.path.removePrefix(rootPrefix).take(90))
        }
        val query = args.pattern.trim()
        var refreshed = 0
        var skipped = 0
        var capped = false
        var visited = 0
        fun visit(file: VirtualFile): Boolean {
            check()
            if (++visited > 5000 || nodes.size >= 128) {
                skippedIn(file.parent)
                capped = true
                return false
            }
            if (file.isDirectory || !seen.add(file.path)) return true
            if (!access.accepts(file) || file.fileType.isBinary || file.length > ProjectFileAccess.MAX_BYTES) {
                skippedIn(file.parent)
                skipped++
                return true
            }
            val docs = FileDocumentManager.getInstance()
            val doc = docs.getCachedDocument(file)
            if (doc != null && (doc.textLength > ProjectFileAccess.MAX_BYTES ||
                    !PsiDocumentManager.getInstance(project).isCommitted(doc))) {
                skippedIn(file.parent)
                limits += Limit.DOCUMENT
                skipped++
                return true
            }
            val stamp = doc?.takeIf { docs.isDocumentUnsaved(it) }?.modificationStamp
            val prior = entries.find(file.path)
            val entry = if (prior != null && prior.file == file && prior.file.isValid &&
                prior.stamp == file.modificationStamp && prior.documentStamp == stamp) {
                prior
            } else {
                val fileLimits = linkedSetOf<Limit>()
                val fresh = Entry(file, file.modificationStamp, stamp, extract(file, check, fileLimits), fileLimits)
                install(fresh, false)
                refreshed++
                fresh
            }
            limits += entry.limits
            nodes[file] = entry.symbols
            return true
        }
        if (target?.isDirectory != false && query != "*") {
            val names = PsiShortNamesCache.getInstance(project)
            val exact = linkedSetOf<VirtualFile>()
            fun candidate(file: VirtualFile?): Boolean {
                check()
                if (file != null && exact.size < 32) exact += file
                return exact.size < 32
            }
            FilenameIndex.processFilesByName(query, true, scope, Processor<VirtualFile> { candidate(it) })
            if (exact.size < 32) names.processClassesWithName(query, Processor<PsiClass> {
                candidate(it.containingFile?.virtualFile)
            }, scope, null)
            if (exact.size < 32) names.processMethodsWithName(query, scope, Processor<PsiMethod> {
                candidate(it.containingFile?.virtualFile)
            })
            for (file in exact) if (!visit(file)) break
            // Reserve room for direct callees before unrelated files fill the bounded map.
            val called = nodes.values.asSequence().flatten().filter { it.name == query }
                .flatMap { it.sites.asSequence() }.map { it.name }.distinct().take(8).toList()
            for (name in called) {
                check()
                var remaining = 4
                val candidates = linkedSetOf<VirtualFile>()
                names.processMethodsWithName(name, scope, Processor<PsiMethod> {
                    check()
                    it.containingFile?.virtualFile?.let(candidates::add)
                    remaining -= 1
                    remaining > 0
                })
                for (file in candidates) if (!visit(file)) break
            }
        }
        when {
            target == null -> index.iterateContent(::visit)
            target.isDirectory -> index.iterateContentUnderDirectory(target, ::visit)
            else -> visit(target)
        }

        val graph = resolveGraph(nodes, query, check)
        val visibleMethods = nodes.values.asSequence().flatten().filter { it.offset != null }.map { it.name }.toSet()
        val ranked = mutableListOf<Pair<Int, SearchMatch>>()
        for ((file, symbols) in nodes) {
            check()
            val module = index.getModuleForFile(file)?.name?.take(64) ?: "project"
            val fileHit = query == "*" || file.name.contains(query, true) || module.contains(query, true)
            if (symbols.isEmpty() && fileHit) {
                ranked += 1 to SearchMatch(file.path, 1, 0, file.name, "Module $module")
            }
            for (symbol in symbols) {
                val exact = symbol.name.equals(query, true)
                val candidates = symbol.sites.map { it.name }.filter { it in visibleMethods }.distinct()
                val related = candidates.any { it.equals(query, true) }
                val edges = graph.outgoing[symbol].orEmpty()
                val direct = edges.firstOrNull { it.target.label.contains(query, true) }
                if (!fileHit && !exact && !related && direct == null && !symbol.label.contains(query, true)) continue
                val score = when {
                    exact -> 120
                    direct != null -> 75
                    related -> 35
                    else -> 2
                } + (graph.incoming[symbol] ?: 0).coerceAtMost(20) + edges.size * 3
                val evidence = direct ?: edges.firstOrNull()
                val context = buildString {
                    append("Module $module")
                    if (evidence != null) {
                        val destination = index.getModuleForFile(evidence.file)?.name?.take(64) ?: "project"
                        val path = java.nio.file.Path.of(rootPrefix).relativize(evidence.file.toNioPath()).joinToString("/")
                        append(" | resolved L${evidence.line} -> $path:${evidence.target.line}")
                        if (destination != module) append(" [$destination]")
                        append(" ${evidence.target.label}")
                        if (edges.size > 1) append(" (+${edges.size - 1} more)")
                    }
                    if (candidates.isNotEmpty()) {
                        val hints = candidates.sortedByDescending { it.equals(query, true) }.take(3)
                        append(" | inferred calls by name: ${hints.joinToString()}")
                    }
                }
                ranked += score to SearchMatch(file.path, symbol.line, null, symbol.label, context)
            }
        }
        if (capped) limits += Limit.TRAVERSAL
        if (skipped > 0) limits += Limit.UNSUPPORTED
        if (graph.capped) limits += Limit.RESOLUTION
        val coverage = buildString {
            append("Bounded map of ${nodes.size} files in requested scope. ")
            if (capped) append("File or traversal budget reached. ")
            append("$skipped skipped. Excludes ignored, protected, unindexed, binary, oversized and uncommitted files. ")
            append("${graph.incoming.values.sum()} resolved Java edges. ")
            if (graph.capped) append("Resolution budget reached. ")
            append("Name hints are heuristic. Use impact for caller chains.")
        }
        val matches = ranked.sortedByDescending { it.first }.take(limit).map { it.second }
        check()
        val folders = if (partialFolders.isEmpty()) "" else " Partial folders include ${partialFolders.joinToString()}."
        report = "${LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS)}. $refreshed refreshed. $coverage$folders"
        return matches to coverage
    }
}


