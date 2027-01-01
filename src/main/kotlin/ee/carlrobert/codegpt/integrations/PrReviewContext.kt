package ee.carlrobert.codegpt.integrations

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiReference
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.MethodReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision
import ee.carlrobert.codegpt.settings.agents.*
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.*
import java.nio.file.Path

internal fun knowledgeLinks(index: String, input: String): List<String> {
    fun words(text: String) = text.replace(Regex("([a-z])([A-Z])"), "$1 $2").lowercase()
        .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 && it !in setOf("the", "and", "for", "java", "src") }.toSet()
    val terms = words(input.take(10000))
    val link = Regex("""\[([^]\n]{1,150})]\((?:\./)?([\w./-]{1,200}\.md)(?:#[\w-]+)?\)""", RegexOption.IGNORE_CASE)
    return link.findAll(index.take(24000)).take(150).mapNotNull {
        val file = it.groupValues[2]
        if (file.split('/').any { part -> part.isEmpty() || part.startsWith('.') }) return@mapNotNull null
        val score = words(it.groupValues[1] + " " + file).intersect(terms).size
        if (score == 0) null else file to score
    }.sortedByDescending { it.second }.map { it.first }.distinct().take(3).toList()
}

internal class ReviewAccess(private val project: Project, private val ask: suspend (String, String) -> Boolean) {
    private val preferences = AgentPreferences(project)
    private val settings = project.service<ProxyAISettingsService>()

    fun trusted() {
        if (project.isDisposed || !TrustedProjects.isProjectTrusted(project))
            throw ReviewProblem("PR Reviewer requires a trusted project.")
    }

    fun checkPublish(path: String, manual: Boolean) {
        if (!manual) return background(AgentOperation.REVIEW, path)
        recheck(AgentOperation.REVIEW, path)
    }

    fun recheck(op: AgentOperation, path: String) {
        trusted()
        val decision = settings.permissionFor(op.tool, path, path)
        check(preferences.choice(op) != AgentChoice.DENY && decision != Decision.DENY &&
            (!settings.hasAllowRulesForTool(op.tool) || decision == Decision.ALLOW))
    }

    fun background(op: AgentOperation, path: String) {
        trusted()
        val decision = settings.permissionFor(op.tool, path, path)
        val choice = preferences.choice(op)
        check(choice != AgentChoice.DENY && (op == AgentOperation.REVIEW || choice != AgentChoice.ASK) &&
            decision != Decision.DENY && decision != Decision.ASK &&
            (!settings.hasAllowRulesForTool(op.tool) || decision == Decision.ALLOW))
    }

    suspend fun allows(op: AgentOperation, path: String, resolved: String = path): Boolean {
        currentCoroutineContext().ensureActive()
        trusted()
        val decision = settings.permissionFor(op.tool, path, resolved)
        val choice = preferences.choice(op)
        if (choice == AgentChoice.DENY || decision == Decision.DENY ||
            (settings.hasAllowRulesForTool(op.tool) && decision != Decision.ALLOW)) return false
        if (op == AgentOperation.READ && settings.isPathIgnored(resolved)) return false
        return op == AgentOperation.REVIEW || (choice != AgentChoice.ASK && decision != Decision.ASK) ||
            ask(op.label, path)
    }
}

internal class PrReviewContext(
    private val project: Project, private val snapshot: PrSnapshot,
    private val options: ReviewOptions, private val access: ReviewAccess,
    private val otherScopes: Set<String> = emptySet()
) {
    private val base = Path.of(requireNotNull(project.basePath)).normalize()
    private val files = ProjectFileAccess(project.basePath)
    private val repository: GitRepository? by lazy {
        val server = IntegrationPolicy.parseBase(snapshot.connection.baseUrl)
        project.service<GitRepositoryManager>().repositories.singleOrNull { repo ->
            repo.root.toNioPath().startsWith(base) && repo.currentRevision == snapshot.head &&
                repo.remotes.flatMap { it.urls }.any {
                    IntegrationReader.remoteRepository(server, it)?.equals(snapshot.scope, true) == true
                }
        }
    }
    private val siblings by lazy {
        val server = IntegrationPolicy.parseBase(snapshot.connection.baseUrl)
        project.service<GitRepositoryManager>().repositories.mapNotNull { repo ->
            if (!options.crossRepo || repo == repository || !repo.root.toNioPath().startsWith(base)) return@mapNotNull null
            val remote = repo.remotes.flatMap { it.urls }.map {
                IntegrationReader.remoteRepository(server, it)
            }.distinct().singleOrNull() ?: return@mapNotNull null
            if (remote !in otherScopes || remote == snapshot.scope) return@mapNotNull null
            repo to (repo.currentRevision ?: return@mapNotNull null)
        }.toMap()
    }
    val notes = linkedSetOf<String>()
    val inspected = linkedSetOf<String>()
    private val cache = mutableMapOf<Path, String?>()

    private suspend fun load(path: Path, code: Boolean): String? {
        if (!path.startsWith(base)) return null
        val key = base.relativize(path).joinToString("/")
        if (options.ignored(key) || !access.allows(AgentOperation.READ, key, path.toString())) return null
        if (code && repository?.currentRevision != snapshot.head) return null
        if (path in cache) return cache[path]
        currentCoroutineContext().ensureActive()
        val result = try {
            val checked = files.resolve(key)
            val file = LocalFileSystem.getInstance().findFileByNioFile(checked)
            if (code && (file == null || !readAction {
                    !FileDocumentManager.getInstance().isFileModified(file) &&
                        FileStatusManager.getInstance(project).getStatus(file) == FileStatus.NOT_CHANGED &&
                        project.service<GitRepositoryManager>().getRepositoryForFileQuick(file)?.let { owner ->
                            !options.ignored(owner.root.toNioPath().relativize(path).joinToString("/")) &&
                                (owner == repository || owner in siblings && siblings[owner] == owner.currentRevision)
                        } == true
                })) return null
            val charset = ProjectFileAccess.fileCharset(project, file)
            files.decode(files.revision(checked, charset).bytes, charset).replace("\r\n", "\n")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.io.IOException) {
            null
        }
        if (result != null) inspected.add(key)
        if (cache.size < 18 && (result?.length ?: 0) < 100000) cache[path] = result
        return result
    }

    suspend fun collect(part: ReviewPart): String {
        if (options.depth == ReviewDepth.QUICK) return ""
        val context = StringBuilder()
        val folder = options.knowledge
        if (folder.isNotEmpty()) {
            val root = base.resolve(folder)
            val index = load(root.resolve("INDEX.md"), false)
            if (index == null) notes.add("Knowledge index unavailable or excluded.")
            else {
                context.appendLine("Project knowledge index:\n" + index.take(1200))
                for (link in knowledgeLinks(index, part.path + "\n" + part.patch)) {
                    val text = load(root.resolve(link), false)
                    if (text == null) notes.add("Some knowledge pages were unavailable.")
                    else context.appendLine("$link\n" + text.take(1800))
                }
            }
        }
        val repo = repository
        if (repo == null || repo.currentRevision != snapshot.head) {
            notes.add("Local source skipped. Check out the PR head in one matching repository.")
            return context.toString()
        }
        val path = repo.root.toNioPath().resolve(part.path)
        val source = load(path, true)
        if (source == null) {
            notes.add("Some source files were removed, modified or excluded.")
            return context.toString()
        }
        val changed = part.lines.values.filter { it.added }.map { it.line - 1 }.distinct()
        val lines = source.lines()
        if (changed.any { it !in lines.indices }) {
            notes.add("Source line mapping unavailable.")
            return context.toString()
        }
        val focus = changed.firstOrNull() ?: (part.lines.values.first().line - 1).coerceIn(lines.indices)
        context.appendLine("Local PR head: " + part.path)
        context.appendLine(excerpt(lines, focus, 40, 4200))
        if (!options.related && (!options.callers || options.depth == ReviewDepth.STANDARD)) return context.toString()
        if (DumbService.isDumb(project) || !access.allows(AgentOperation.SEARCH, part.path, path.toString())) {
            notes.add("IDE reference lookup unavailable or denied.")
            return context.toString()
        }
        val nearby = excerpt(lines, focus, 20, 3000)
        val targets = withTimeoutOrNull(5000) { references(path, changed, nearby) }
        if (targets == null) notes.add("Reference lookup timed out.")
        for ((other, line) in targets.orEmpty()) {
            val text = load(other, true)
            if (text == null) {
                notes.add("Some related files were modified or excluded.")
                continue
            }
            val all = text.lines()
            val center = line ?: all.indexOfFirst { part.path.substringAfterLast('/').substringBefore('.') in it }.coerceAtLeast(0)
            context.appendLine((if (other.startsWith(repo.root.toNioPath())) "Related: " else "Other checkout caller (local hint): ") + base.relativize(other).joinToString("/"))
            context.appendLine(excerpt(all, center, 10, 1300))
        }
        if (repo.currentRevision != snapshot.head) throw ReviewProblem("Checkout changed. Review again.")
        return context.toString()
    }

    private fun excerpt(lines: List<String>, focus: Int, radius: Int, limit: Int): String {
        val start = (focus - radius).coerceAtLeast(0)
        val end = (focus + radius).coerceAtMost(lines.lastIndex)
        val rows = (start..end).sortedBy { kotlin.math.abs(it - focus) }
        var remaining = limit
        return rows.mapNotNull { index ->
            if (remaining <= 0) return@mapNotNull null
            val row = ((index + 1).toString() + " " + lines[index]).take(minOf(remaining, 450))
            remaining -= row.length + 1
            index to row
        }.sortedBy { it.first }.joinToString("\n") { it.second }
    }

    private suspend fun references(path: Path, changed: List<Int>, nearby: String): Map<Path, Int?> {
        val job = currentCoroutineContext()
        val repo = requireNotNull(repository)
        val file = LocalFileSystem.getInstance().findFileByNioFile(path) ?: return emptyMap()
        return readAction {
            val scope = GlobalSearchScope.projectScope(project)
            val targets = linkedMapOf<Path, Int?>()
            fun add(other: VirtualFile?, line: Int?) {
                if (other == null || !other.isInLocalFileSystem || other == file || targets.size >= 6) return
                val candidate = other.toNioPath()
                if (candidate.startsWith(repo.root.toNioPath()) ||
                    line != null && options.crossRepo && project.service<GitRepositoryManager>().getRepositoryForFileQuick(other) in siblings) targets.putIfAbsent(candidate, line)
            }
            if (options.callers && options.depth != ReviewDepth.STANDARD && file.extension == "java") {
                val psi = PsiManager.getInstance(project).findFile(file)
                val doc = psi?.viewProvider?.document
                if (psi != null && doc != null) changed.filter { it < doc.lineCount }.mapNotNull {
                    PsiTreeUtil.getParentOfType(psi.findElementAt(doc.getLineStartOffset(it)), PsiMethod::class.java)
                }.distinct().take(3).forEach { method ->
                    MethodReferencesSearch.search(method, scope, true).forEach(Processor<PsiReference> { ref ->
                        job.ensureActive()
                        val caller = ref.element.containingFile
                        add(caller?.virtualFile, caller?.viewProvider?.document?.getLineNumber(ref.element.textOffset))
                        targets.size < 3
                    })
                }
            }
            if (options.related) {
                val stem = file.nameWithoutExtension
                val names = mutableSetOf(stem + "Test.java", stem + "Test.kt")
                Regex("""\b[A-Z]\w{2,80}\b""").findAll(nearby).map { it.value }.distinct().take(10)
                    .forEach { names.add("$it.java"); names.add("$it.kt") }
                Regex("""[\w-]{1,80}\.(?:js|ts|jsp|html|xml)\b""").findAll(nearby).take(8).forEach { names.add(it.value) }
                for (name in names) {
                    job.ensureActive()
                    if (targets.size >= 6) break
                    FilenameIndex.getVirtualFilesByName(name, scope).singleOrNull()?.let { add(it, null) }
                }
            }
            targets
        }
    }
}
