package ee.carlrobert.codegpt.agent.context

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.DialogWrapper
import javax.swing.JScrollPane
import javax.swing.JTextArea
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiReference
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiShortNamesCache
import com.intellij.psi.search.searches.MethodReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.agent.ProjectGuidance
import ee.carlrobert.codegpt.agent.learning.TurnEvidence
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import ee.carlrobert.codegpt.toolwindow.agent.AgentSession
import ee.carlrobert.codegpt.ui.OverlayUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class ForegroundScope(
    val selection: ContextScope, val available: Set<String>, val epoch: Long?,
    val profile: Pair<String, String>?, val current: () -> Boolean
)

internal object AutomaticContext {
    private val identifier = Regex("[A-Za-z_$][A-Za-z0-9_$]{2,79}")
    private val focus = Regex("(?i)\\b(this|current|open|active|here|bu|burada|a\u00e7\u0131k|dosyada|se\u00e7ili)\\b")

    const val evidenceNotice = "Remember Java source evidence from normal Builds on this device for up to 90 days. " +
        "Save relative paths, relationships and fingerprints. Check Java sources again before adding relevant " +
        "symbol and status hints to future Build prompts for the approved model. No separate model requests, " +
        "project edits or business decisions. Disable or forget via Local context."

    suspend fun requestEvidence(project: Project, session: AgentSession, message: MessageWithContext): Boolean {
        if (!TurnEvidence.eligible(session, message) || message.text.isBlank() ||
            message.uiText != message.text || message.submittedLinks.isNotEmpty() || project.isDisposed) return false
        return checkContext {
            project.service<IndexCoordinator>().offerEvidence { folder, roots ->
                withContext(Dispatchers.EDT) {
                    if (project.isDisposed) return@withContext false
                    object : DialogWrapper(project) {
                        init {
                            title = "Remember Source Evidence for This Project?"
                            setOKButtonText("Enable for these roots")
                            setCancelButtonText("No thanks")
                            init()
                        }
                        override fun createCenterPanel() = JScrollPane(JTextArea(
                            evidenceNotice + "\n\n$folder on the current branch\n" + roots.sorted().joinToString("\n"), 14, 58
                        ).apply {
                            isEditable = false
                            lineWrap = true
                            wrapStyleWord = true
                            caretPosition = 0
                        })
                    }.showAndGet()
                }
            }
        } == true
    }

    suspend fun prepare(project: Project, session: AgentSession, message: MessageWithContext): String? {
        if (!TurnEvidence.eligible(session, message) || message.text.isBlank() ||
            message.uiText != message.text || message.submittedLinks.isNotEmpty() || project.isDisposed) return null
        return withContext(Dispatchers.IO) {
            checkContext { collect(project, session, message) }
        }
    }

    private suspend fun collect(project: Project, session: AgentSession, message: MessageWithContext): String? {
        val index = project.service<IndexCoordinator>()
        val scope = index.foreground() ?: return null
        offer(project, index, scope)
        val gate = ContextReadGate.create(project) ?: return null
        val root = Path.of(project.basePath ?: return null)
        val access = ProjectFileAccess(project.basePath)
        val task = message.text.take(4096)
        val tokens = identifier.findAll(task).map { it.value }.distinct().take(48).toList()
        val symbols = tokens.filter { word ->
            word.drop(1).any(Char::isUpperCase) && word.any(Char::isLowerCase) ||
                "$word.java" in task || "$word(" in task || "`$word`" in task
        }.take(4)
        fun allowed(file: VirtualFile, search: Boolean): String? = checkContext {
            if (!file.isValid || !file.isInLocalFileSystem || file.isDirectory || file.fileType.isBinary ||
                !ProjectFileIndex.getInstance(project).isInContent(file) ||
                FileDocumentManager.getInstance().isFileModified(file)) return@checkContext null
            val path = file.toNioPath()
            if (!path.startsWith(root)) return@checkContext null
            val relative = root.relativize(path).joinToString("/")
            val owner = scope.selection.owner(relative, scope.available) ?: return@checkContext null
            if (relative.substringBefore('/').endsWith("-local", true) ||
                !gate.allows(relative, search) || access.resolve(relative) != path ||
                !ProjectGuidance.allowed(project, relative, path)) return@checkContext null
            val boundary = if (owner == ".") root else root.resolve(owner)
            var cursor = path.parent
            while (cursor != boundary) {
                if (cursor == null || !cursor.startsWith(boundary) ||
                    !Files.notExists(cursor.resolve(".git"), NOFOLLOW_LINKS)) return@checkContext null
                cursor = cursor.parent
            }
            relative
        }

        val matches = linkedMapOf<String, String>()
        val open = withContext(Dispatchers.EDT) {
            if (project.isDisposed) null else FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        }
        if (open != null && (focus.containsMatchIn(task) || open.nameWithoutExtension in tokens)) {
            runReadAction { allowed(open, false) }?.let { matches[it] = "Active editor" }
        }
        if (symbols.isNotEmpty() && AgentPreferences(project).choice(AgentOperation.SEARCH) == AgentChoice.ALLOW) {
            withTimeoutOrNull(2200) {
                val found = smartReadAction(project) {
                    checkContext { resolve(project, symbols) { allowed(it, true) } }
                }
                found?.forEach { (path, label) ->
                    matches[path] = if (path in matches) "Active editor, $label" else label
                }
            }
        }
        val hints = mutableListOf<String>()
        for ((path, label) in matches.entries.take(6)) {
            hints += "$label: $path"
        }
        val primary = matches.keys.firstOrNull()
        if (primary != null) {
            val rules = generateSequence(root.resolve(primary).parent) { it.parent }
                .takeWhile { it != root }.take(6).map { root.relativize(it).joinToString("/") + "/AGENTS.md" }
            for (rule in rules) {
                if (scope.selection.owner(rule, scope.available) == null || !gate.allows(rule)) continue
                val text = ProjectGuidance.read(project, rule) ?: continue
                if (text.length <= 900) hints += "Directory rules ($rule): $text"
                break
            }
            reviewed(project, index, scope, primary, task)?.let(hints::add)
        }
        if (scope.selection.evidence && scope.epoch != null) {
            index.awaitEvidence(scope.epoch)
            val evidence = checkContext { index.evidenceHints(scope.epoch, task, primary) }.orEmpty()
            if (evidence.isNotEmpty() && evidence.sumOf { it.length + 1 } <= 1100) hints.addAll(0, evidence)
        }
        if (hints.isEmpty() || !TurnEvidence.eligible(session, message) || !scope.current()) return null
        return "Local task leads. Verify current files before acting.\n" + hints.joinToString("\n").take(2400)
    }

    private fun resolve(project: Project, names: List<String>, path: (VirtualFile) -> String?): Map<String, String> {
        val found = linkedMapOf<String, String>()
        val projectScope = GlobalSearchScope.projectScope(project)
        val search = object : com.intellij.psi.search.DelegatingGlobalSearchScope(projectScope) {
            override fun contains(file: VirtualFile) = projectScope.contains(file) && (file.isDirectory || path(file) != null)
        }
        val cache = PsiShortNamesCache.getInstance(project)
        for (name in names) {
            if (found.size >= 6) break
            if (name.first().isUpperCase()) {
                for (type in cache.getClassesByName(name, search).take(3)) {
                    val file = type.containingFile?.virtualFile ?: continue
                    val source = path(file) ?: continue
                    found[source] = "Class $name"
                }
            }
            val methods = cache.getMethodsByName(name, search).take(8)
            for (method in methods) {
                val source = method.containingFile?.virtualFile?.let(path) ?: continue
                found[source] = "Method $name"
                if (methods.size > 3) continue
                MethodReferencesSearch.search(method, search, true).forEach(Processor<PsiReference> { reference ->
                    val element = reference.element
                    val file = element.containingFile?.virtualFile ?: return@Processor true
                    val relative = path(file) ?: return@Processor true
                    val call = PsiTreeUtil.getParentOfType(element, PsiMethodCallExpression::class.java)
                    val caller = PsiTreeUtil.getParentOfType(element, PsiMethod::class.java)
                    if (caller != null && call?.resolveMethod() == method) {
                        found[relative] = "Resolved caller ${caller.name} of $name"
                    }
                    found.size < 6
                })
                if (found.size >= 6) break
            }
        }
        return found
    }

    private fun reviewed(project: Project, index: IndexCoordinator, scope: ForegroundScope,
                         file: String, task: String): String? {
        val epoch = scope.epoch ?: return null
        if (!scope.selection.serve) return null
        val owner = index.currentOwner(file) ?: return null
        val catalog = project.service<DecisionCatalog>()
        val snapshot = catalog.snapshot(epoch) ?: return null
        val words = task.split(Regex("[^A-Za-z0-9_.#-]+")).toSet()
        val row = snapshot.rows.singleOrNull {
            it.key.root == owner && it.key.symbol in words && it.key.mode in words &&
                it.key.contract in words && Regex("(?<![\\p{L}\\p{N}_.-])" + Regex.escape(it.trigger) +
                    "(?![\\p{L}\\p{N}_.-])", RegexOption.IGNORE_CASE).containsMatchIn(task)
        } ?: return null
        val target = LessonTarget(scope.selection.index, row.slug, row.key, row.trigger)
        if (index.notePath(row.slug) != target.note) return null
        val revision = pairRevision(project, target) ?: return null
        val binding = NoteBinding(row, revision.note ?: return null)
        if (revision.index != snapshot.revision || !catalog.reviewed(snapshot, binding)) return null
        return "Reviewed decision for ${row.key.symbol} (${row.key.mode}, ${row.key.contract}): ${target.note}"
    }

    private suspend fun offer(project: Project, index: IndexCoordinator, scope: ForegroundScope) {
        val (folder, profile) = scope.profile ?: return
        if (!profile.startsWith("04:") && !profile.startsWith("05:")) return
        if (scope.selection.roots != index.roots().toSet() || !index.offerLearning()) return
        withContext(Dispatchers.EDT) {
            if (index.disabled() || index.savedContext() != null) return@withContext
            val roots = scope.selection.roots
            val notification = OverlayUtil.getDefaultNotification(
                "Task context works without saving it. Remember related files across Builds on this device?",
                NotificationType.INFORMATION)
            notification.addAction(NotificationAction.createSimpleExpiring("Review and enable") {
                if (index.disabled() || index.savedContext() != null) return@createSimpleExpiring
                val preview = object : DialogWrapper(project) {
                    init {
                        title = "Remember Related Files"
                        setOKButtonText("Enable until revoked")
                        setCancelButtonText("No thanks")
                        init()
                    }
                    override fun createCenterPanel() = JScrollPane(JTextArea(
                        "Save the selection for $folder and these roots on this device until revoked. " +
                            "Collect main Build receipts and parse the local decision catalog. " +
                            "Keep related file paths, fingerprints and counts for up to 90 days after use. " +
                            "No automatic model calls, attachments or note edits. " +
                            "Disable or forget via Local context.\n\n" + roots.sorted().joinToString("\n"), 15, 58
                    ).apply {
                        isEditable = false
                        lineWrap = true
                        wrapStyleWord = true
                        caretPosition = 0
                    })
                }
                if (preview.showAndGet()) index.enableLearning(scope) else index.declineLearning()
            })
            notification.addAction(NotificationAction.createSimpleExpiring("No thanks") { index.declineLearning() })
            notification.notify(project)
        }
    }
}
