package ee.carlrobert.codegpt.agent.context

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiDocumentManager
import ee.carlrobert.codegpt.agent.AgentService
import ee.carlrobert.codegpt.agent.learning.Confidence
import ee.carlrobert.codegpt.agent.learning.FactReport
import ee.carlrobert.codegpt.agent.learning.JavaEvidence
import ee.carlrobert.codegpt.agent.learning.LearnedFile
import ee.carlrobert.codegpt.agent.clients.ContextModelRequest
import ee.carlrobert.codegpt.agent.learning.ContextApproval
import ee.carlrobert.codegpt.agent.learning.ContinuousMemory
import ee.carlrobert.codegpt.agent.learning.LearningGrant
import ee.carlrobert.codegpt.agent.learning.ObservedFile
import ee.carlrobert.codegpt.agent.tools.ProjectCodeMap
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import ee.carlrobert.codegpt.util.GitUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class WorkingSet {
    private val paths = linkedSetOf<String>()
    val size get() = paths.size
    var revision = 0L
        private set

    fun change(path: String, enqueue: Boolean): Boolean {
        revision++
        paths.remove(path)
        if (!enqueue) return true
        if (size >= 256) {
            reset()
            return false
        }
        paths += path
        return true
    }

    fun reset() {
        paths.clear()
        revision++
    }

    fun take(): List<String> = paths.take(16).also { paths.removeAll(it.toSet()) }
}

@Service(Service.Level.PROJECT)
internal class IndexCoordinator(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private companion object {
        val background = Mutex()
        val controls = setOf("pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
            "gradle.properties", "libs.versions.toml", "package.json", "package-lock.json", "tsconfig.json")
    }

    private data class Membership(val roots: Set<String>, val heads: Map<String, Pair<String?, String?>>)

    private class Activation(
        val selection: ContextScope,
        val membership: Membership,
        val epoch: Long,
        val profile: String,
        val preferences: String,
        val policy: Any,
        val map: ProjectCodeMap,
        val catalog: DecisionCatalog,
        val grant: LearningGrant?,
        val directoryKeys: Map<String, Any>
    ) {
        val available get() = membership.roots
        val queue = WorkingSet()
        val wake = Channel<Unit>(Channel.CONFLATED)
        var worker: Job? = null
        var warmed = 0L
        var stale = 0L
        var omitted = 0L
        var paused = false
        var cold = false
    }

    private val base = project.basePath?.replace('\\', '/')?.trimEnd('/')
    private val ranking = Mutex()
    private val lock = Any()
    private var serial = 0L
    @Volatile private var active: Activation? = null
    @Volatile private var disposed = false

    private val listeners by lazy {
        val connection = project.messageBus.connect(this)
        connection.subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) = stop()
        })
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
                active?.let { state -> opened(state, file.path) }
            }
        })
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun before(events: List<VFileEvent>) = filesChanged(events, false)
                override fun after(events: List<VFileEvent>) = filesChanged(events, true)
            })
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun beforeDocumentChange(event: DocumentEvent) {
                val state = active ?: return
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                changed(state, file.path, false, false)
            }
        }, this)
    }

    private fun relative(path: String): String? {
        val prefix = (base ?: return null) + "/"
        return path.takeIf { it.startsWith(prefix) }?.substring(prefix.length)
    }

    private fun filesChanged(events: List<VFileEvent>, after: Boolean) {
        val state = active ?: return
        var count = 0
        for (event in events) {
            val path = event.file?.path ?: event.path
            if (path == base) { stop(); return }
            if (relative(path) == null) continue
            if (++count > 256) {
                synchronized(lock) {
                    if (active === state) stop()
                }
                return
            }
            changed(state, path, after && event.file?.isValid != false, event.file?.isDirectory == true)
            if (active !== state) return
        }
    }

    fun shelfChanged(paths: Collection<String>) {
        val state = active ?: return
        for (path in paths) {
            if (active !== state) return
            changed(state, "$base/$path", true, false)
        }
    }

    private fun opened(state: Activation, path: String) {
        val relative = relative(path) ?: return
        if (!state.selection.warm || !relative.endsWith(".java", true) ||
            state.selection.owner(relative, state.available) == null) return
        synchronized(lock) {
            if (active === state) enqueue(state, relative, true)
        }
    }

    private fun changed(state: Activation, path: String, saved: Boolean, directory: Boolean) {
        val relative = relative(path) ?: return
        val selection = state.selection
        val lower = relative.lowercase()
        if (lower == "agents.md" || lower == selection.folder + "/profile.md" ||
            lower.startsWith(".intrapilot/commands/") || lower == ".intrapilot/commands" ||
            lower == ".intrapilot/settings.json" || lower == ".proxyai/settings.json" ||
            lower == ".intrapilot" || lower == ".proxyai" || lower == selection.folder ||
            lower == ".git" || lower.endsWith("/.git") || lower == ".git/head" || lower.endsWith("/.git/head") ||
            lower.substringAfterLast('/') in controls) {
            synchronized(lock) { if (active === state) stop() }
            return
        }
        val knowledge = lower == selection.folder + "/knowledge" || lower.startsWith(selection.folder + "/knowledge/")
        if (!knowledge && selection.owner(relative, state.available) == null) return
        synchronized(lock) {
            if (active !== state) return
            if (directory) {
                flush(state)
                return
            }
            state.map.invalidate(path)
            state.stale++
            val index = relative.equals(selection.index, true)
            if (!knowledge) project.getServiceIfCreated(LessonPromotion::class.java)?.revoke()
            state.catalog.invalidate()
            if (index) state.catalog.dropRows()
            enqueue(state, relative, saved && (index && selection.catalog ||
                !knowledge && selection.warm && lower.endsWith(".java")))
        }
    }

    private fun flush(state: Activation) {
        state.queue.reset()
        state.map.resetFacts()
        project.getServiceIfCreated(LessonPromotion::class.java)?.revoke()
        state.catalog.invalidate()
        state.catalog.dropRows()
        state.cold = true
        state.omitted++
    }

    private fun enqueue(state: Activation, relative: String, add: Boolean) {
        if (!state.queue.change(relative, add)) flush(state)
        state.wake.trySend(Unit)
    }

    fun refreshCatalog() = synchronized(lock) {
        active?.takeIf { it.selection.catalog }?.let {
            it.catalog.dropRows()
            enqueue(it, it.selection.index, true)
        }
        Unit
    }

    private fun membership(): Membership {
        val roots = linkedSetOf(".")
        runReadAction {
            ProjectRootManager.getInstance(project).contentRoots.mapNotNullTo(roots) { relative(it.path)?.ifEmpty { null } }
        }
        val heads = GitUtil.roots(project).mapValues { (_, repo) -> repo.currentBranchName to repo.currentRevision }
        roots += heads.keys
        return Membership(roots, heads)
    }

    fun roots(): List<String> = checkContext {
        if (contextPolicy(project) == null) emptyList() else eligibleRoots(membership())
    }.orEmpty()

    private fun eligibleRoots(members: Membership): List<String> = checkContext {
        if (contextPolicy(project) == null) return@checkContext emptyList<String>()
        val access = ProjectFileAccess(base)
        val settings = project.service<ProxyAISettingsService>()
        members.roots.filter { name ->
            name == "." || checkContext {
                val path = access.resolve(name)
                directRelative(name) && Files.isDirectory(path, NOFOLLOW_LINKS) &&
                    !settings.isWritePathIgnored(path, Path.of(requireNotNull(base)))
            } == true
        }.sorted()
    }.orEmpty()

    private fun policy(): Any? = contextPolicy(project)?.let { it.ignore to it.permissions }

    private val storage get() = service<ContinuousMemory>()
    private val projectId get() = contextDigest(requireNotNull(base))

    fun savedContext() = if (base == null || disposed || project.isDisposed) null else storage.saved(projectId)
    fun savedGrant() = savedContext()?.learning

    private val preferences get() = com.intellij.ide.util.PropertiesComponent.getInstance()
    private val disabledKey get() = "intrapilot.context.disabled.$projectId"
    private val declinedKey get() = "intrapilot.context.declined.$projectId"
    private var initialRoots: Set<String>? = null
    private var offered = false

    fun disabled() = base == null || disposed || project.isDisposed || preferences.getBoolean(disabledKey, false)

    fun resumeAutomatic() {
        if (base != null && !disposed && !project.isDisposed) preferences.unsetValue(disabledKey)
    }

    fun declineLearning() {
        if (base != null) preferences.setValue(declinedKey, true)
    }

    fun offerLearning(): Boolean = synchronized(lock) {
        if (disabled() || offered || savedContext() != null || preferences.getBoolean(declinedKey, false)) return false
        offered = true
        true
    }

    fun foreground(): ForegroundScope? {
        if (disabled() || contextPolicy(project) == null || storage.invalid(projectId)) return null
        val saved = savedContext()
        if (saved != null) {
            if (selection() == null && !restore()) return null
            val state = active ?: return null
            if (state.selection != saved.scope || !valid(state)) return null
            return ForegroundScope(state.selection, state.available, state.epoch, null) {
                !disabled() && active === state && savedContext() == saved && valid(state)
            }
        }
        val members = membership()
        val allowed = eligibleRoots(members).toSet()
        if (allowed.isEmpty()) return null
        val initial = synchronized(lock) { initialRoots ?: allowed.also { initialRoots = it } }
        val profile = ContextProfile.discover(project)
        val local = ContextScope(profile?.first.orEmpty(), allowed.intersect(initial),
            warm = false, catalog = false, serve = false, learn = false)
        val revision = AgentPreferences(project).revision
        val rules = policy() ?: return null
        return ForegroundScope(local, members.roots, null, profile) {
            !disabled() && savedContext() == null && membership() == members &&
                AgentPreferences(project).revision == revision && policy() == rules
        }
    }

    fun enableLearning(reviewed: ForegroundScope) {
        val (folder, profile) = reviewed.profile ?: return
        scope.launch(Dispatchers.IO) {
            val roots = reviewed.selection.roots
            if (!reviewed.current() || ContextProfile.inspect(project, folder) != profile) return@launch
            val choice = ContextScope(folder, roots, false, true, false, true, continuous = true)
            activateScope(choice, "-", null, roots, reviewed)
        }
    }

    fun restoreOnOpen() {
        if (disabled() || savedContext() == null) return
        DumbService.getInstance(project).runWhenSmart {
            if (!disposed && !project.isDisposed) scope.launch(Dispatchers.IO) { restore() }
        }
    }

    fun disableLearning(forget: Boolean = false) {
        synchronized(lock) {
            if (base != null) {
                preferences.setValue(disabledKey, true)
                if (forget) storage.forget(projectId) else storage.disable(projectId)
            }
            stop()
        }
    }

    fun restore(): Boolean {
        if (disabled()) return false
        val saved = savedContext() ?: return false
        return activateScope(saved.scope, saved.model, saved, null)
    }

    fun activate(scope: ContextScope, model: String = "-", reviewedRoots: Set<String>? = null): Boolean {
        stop()
        return activateScope(scope, model, null, reviewedRoots)
    }

    private fun activateScope(
        scope: ContextScope, model: String, restoring: ContextApproval?, reviewedRoots: Set<String>?,
        offeredScope: ForegroundScope? = null
    ): Boolean {
        val ticket = synchronized(lock) { if (active != null) return false else serial }
        return checkContext {
            val choice = scope.copy(roots = scope.roots.toSet())
            val preferences = AgentPreferences(project)
            if (disposed || project.isDisposed || base == null) return@checkContext false
            listeners
            val members = membership()
            val eligible = eligibleRoots(members).toSet()
            if (eligible.isEmpty() || reviewedRoots != null && reviewedRoots != eligible ||
                !choice.valid(eligible) || choice.warm && preferences.choice(AgentOperation.SEARCH) != AgentChoice.ALLOW)
                return@checkContext false
            val rules = policy() ?: return@checkContext false
            val profile = ContextProfile.inspect(project, choice.folder) ?: return@checkContext false
            if (offeredScope != null && (profile != offeredScope.profile?.second || !offeredScope.current())) return@checkContext false
            if ((choice.recall || choice.background) && profile.startsWith("02:")) return@checkContext false
            if (choice.continuous && !profile.startsWith("04:") && !profile.startsWith("05:") ||
                choice.semantic && !profile.startsWith("05:") || choice.modelRank != (model != "-")) return@checkContext false
            if (choice.modelRank && ContextModelRequest.prepare(CompanionRanking.prepare(
                    listOf("DataService.java", "DataServiceTest.java", "CardController.java"), null)
                ).approvalStamp != model) return@checkContext false
            val revision = preferences.revision
            val parts = mutableListOf(profile, revision, rules.toString())
            val access = ProjectFileAccess(base)
            val directoryKeys = mutableMapOf<String, Any>()
            for (root in members.roots.sorted()) {
                val head = members.heads[root]
                val ref = when {
                    head == null -> "local"
                    head.first != null -> "branch/" + head.first
                    else -> "detached/" + requireNotNull(head.second)
                }
                val key = access.directoryIdentity(root)
                directoryKeys[root] = key
                parts += listOf(root, key.toString(), ref)
            }
            val approval = ContextApproval(projectId, choice, restoring?.known ?: eligible, ReviewMemory.key(parts), model)
            if (restoring != null && approval != restoring || members != membership() ||
                rules != policy() || revision != preferences.revision) return@checkContext false
            val state = Activation(choice, members, ticket, profile, revision,
                rules, project.service(), project.service(), approval.learning, directoryKeys)
            if (!state.available.containsAll(choice.roots)) return@checkContext false
            synchronized(lock) {
                if (disposed || serial != ticket || active != null || project.isDisposed) return@checkContext false
                if (offeredScope != null && (disabled() || savedContext() != null)) return@checkContext false
                if (restoring != null) {
                    if (savedContext() != restoring || disabled()) return@checkContext false
                    if (restoring.known == choice.roots && eligible != choice.roots &&
                        !storage.save(approval.copy(known = eligible))) return@checkContext false
                } else if (!storage.save(approval)) return@checkContext false
                if (restoring == null) this.preferences.unsetValue(disabledKey)
                active = state
                if (choice.catalog) enqueue(state, choice.index, true)
                state.worker = this.scope.launch(Dispatchers.IO) { maintain(state) }
            }
            true
        } == true
    }

    fun stop() = synchronized(lock) {
        serial++
        val state = active ?: return@synchronized
        active = null
        state.worker?.cancel()
        state.wake.close()
        state.queue.reset()
        state.map.resetFacts()
        state.catalog.clear()
    }

    override fun dispose() {
        disposed = true
        stop()
    }

    fun selection(): ContextScope? = active?.takeIf { compatible(it) }?.selection
    fun epoch(): Long? = active?.takeIf { compatible(it) }?.epoch
    fun learningEpoch(): Long? = active?.takeIf { it.selection.learn && compatible(it) }?.epoch

    private fun compatible(state: Activation): Boolean {
        if (active !== state || disposed || project.isDisposed) return false
        if (TrustedProjects.isProjectTrusted(project) && AgentPreferences(project).revision == state.preferences) return true
        synchronized(lock) { if (active === state) stop() }
        return false
    }

    private fun valid(state: Activation): Boolean {
        if (!compatible(state)) return false
        val same = checkContext {
            state.policy == policy() && membership() == state.membership &&
                ContextProfile.inspect(project, state.selection.folder) == state.profile
        } == true
        if (!same) synchronized(lock) { if (active === state) stop() }
        return same && compatible(state)
    }

    fun status(): String = synchronized(lock) {
        val state = active ?: return@synchronized when {
            disabled() -> "Automatic context is disabled for this project."
            storage.invalid(projectId) -> "Invalid saved selection. Review the scope before resuming."
            savedContext() != null -> "Saved selection inactive. Check the profile, roots, branch and permissions."
            else -> "Automatic context for eligible Build tasks. No background collection."
        }
        val (count, bytes) = state.map.factUsage()
        val mode = when {
            state.paused -> "Paused"
            state.cold || state.omitted > 0 -> "Partial"
            state.queue.size > 0 -> "Pending"
            else -> "Ready"
        }
        "$mode. Selected roots: " + state.selection.roots.size + ". Queued: " + state.queue.size +
            ". Warmed: " + state.warmed + ". Stale events: " + state.stale + ". Omitted: " + state.omitted +
            ". Cached files: $count (~$bytes bytes). Java lexical facts only. Cold misses use foreground search."
    }

    private fun owner(state: Activation, relative: String): String? {
        val owner = if (relative.startsWith(state.selection.folder + "/knowledge/") && state.selection.catalog) {
            if (state.available.any { it != "." && relative.startsWith("$it/", true) }) return null
            "."
        } else state.selection.owner(relative, state.available) ?: return null
        val path = ProjectFileAccess(base).resolve(relative)
        val root = Path.of(requireNotNull(base))
        val boundary = if (owner == ".") root else root.resolve(owner)
        var current = path.parent
        while (current != boundary) {
            if (current == null || !current.startsWith(boundary) ||
                !Files.notExists(current.resolve(".git"), NOFOLLOW_LINKS)) return null
            current = current.parent
        }
        return owner
    }

    private fun checkedFile(relative: String, search: Boolean): VirtualFile? {
        if (!unattended(project, relative, search)) return null
        val path = ProjectFileAccess(base).resolve(relative)
        if (path.toRealPath().toString() != path.toString()) return null
        return runReadAction {
            val file = LocalFileSystem.getInstance().findFileByNioFile(path) ?: return@runReadAction null
            val manager = FileDocumentManager.getInstance()
            val doc = manager.getCachedDocument(file)
            file.takeIf {
                file.isValid && file.isInLocalFileSystem && !file.isDirectory && !file.fileType.isBinary &&
                    file.length <= ProjectFileAccess.MAX_BYTES && ProjectFileIndex.getInstance(project).isInContent(file) &&
                    !manager.isFileModified(file) && (doc == null || PsiDocumentManager.getInstance(project).isCommitted(doc))
            }
        }
    }

    fun currentOwner(relativePath: String): String? = checkContext {
        val state = active ?: return@checkContext null
        if (relativePath.startsWith(state.selection.folder + "/", true) || !valid(state)) return@checkContext null
        val root = owner(state, relativePath) ?: return@checkContext null
        val access = ProjectFileAccess(base)
        if (access.directoryIdentity(".") != state.directoryKeys["."] ||
            root != "." && access.directoryIdentity(root) != state.directoryKeys[root]) return@checkContext null
        root.takeIf { checkedFile(relativePath, false) != null && compatible(state) }
    }

    fun acceptsEvidence(relativePath: String, epoch: Long): Boolean =
        learningEpoch() == epoch && currentOwner(relativePath) != null && learningEpoch() == epoch

    fun notePath(slug: String): String? = checkContext {
        val state = active ?: return@checkContext null
        if (!state.selection.serve || !slug.matches(Regex("[a-z][a-z0-9-]{0,47}")) || slug == "index" ||
            !valid(state)) return@checkContext null
        val relative = state.selection.folder + "/knowledge/$slug.md"
        if (owner(state, relative) == null) return@checkContext null
        val note = checkedFile(relative, false) ?: return@checkContext null
        val unique = Files.newDirectoryStream(note.toNioPath().parent).use { directory ->
            val names = directory.asSequence().take(513).map { it.fileName.toString() }.toList()
            names.size <= 512 && names.filter { it.equals(note.name, true) } == listOf(note.name)
        }
        relative.takeIf { unique && compatible(state) }
    }

    fun continuousGrant(epoch: Long): LearningGrant? {
        val state = active ?: return null
        return state.grant?.takeIf { state.epoch == epoch && compatible(state) && it == savedGrant() }
    }

    fun continuousIdle(epoch: Long) = continuousGrant(epoch) != null && !busy()

    fun observation(
        epoch: Long, relative: String, owner: String, expectedRead: String? = null, display: Boolean = false
    ): ObservedFile? = checkContext {
        val grant = continuousGrant(epoch) ?: return@checkContext null
        if (!directRelative(relative) || currentOwner(relative) != owner) return@checkContext null
        val access = ProjectFileAccess(base)
        val path = access.resolve(relative)
        val identity = access.fileIdentity(path)
        require(Files.size(path) in 1L..1048576L)
        val file = checkedFile(relative, false) ?: return@checkContext null
        val charset = runReadAction { ProjectFileAccess.fileCharset(project, file) }
        val revision = access.observationRevision(path, charset)
        require(revision.exists && revision.bytes.size in 1..1048576 && access.matchesObservation(path, revision))
        val facts = if ((display || expectedRead != null) && grant.semantic &&
            relative.endsWith(".java") && revision.bytes.size <= 65536) {
            val text = access.decodeObservation(revision.bytes, charset).removePrefix("\uFEFF")
            if (expectedRead != null && JavaEvidence.sourceDigest(text) != expectedRead) return@checkContext null
            JavaEvidence.read(project, text).also {
                require(access.matchesObservation(path, revision))
            }
        } else null
        require(access.fileIdentity(path) == identity && currentOwner(relative) == owner && continuousGrant(epoch) == grant)
        val contents = java.util.HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256").digest(revision.bytes))
        require(runReadAction { file.isValid && ProjectFileAccess.fileCharset(project, file) == charset })
        val fields = listOf(grant.id, owner, relative, identity.toString(), contents)
        val stamp = ReviewMemory.key(if (charset == Charsets.UTF_8) fields else fields + charset.name())
        ObservedFile(relative, stamp, facts)
    }

    private fun lookupEpoch(): Long? {
        if (active == null && !restore()) return null
        return learningEpoch()
    }

    fun factReports(relative: String): List<FactReport> {
        val epoch = lookupEpoch() ?: return emptyList()
        val grant = continuousGrant(epoch)?.takeIf { it.semantic } ?: return emptyList()
        val owner = currentOwner(relative) ?: return emptyList()
        val fresh = observation(epoch, relative, owner) ?: return emptyList()
        if (!storage.hasFacts(grant, fresh)) return emptyList()
        val source = observation(epoch, relative, owner, display = true) ?: return emptyList()
        if (source.stamp != fresh.stamp) return emptyList()
        return storage.reports(grant, source).takeIf {
            continuousGrant(epoch) == grant && observation(epoch, relative, owner) == source.copy(facts = null)
        }.orEmpty()
    }

    private fun reliable(
        epoch: Long, grant: LearningGrant, owner: String, fresh: ObservedFile, current: () -> Boolean
    ): Boolean {
        if (!grant.semantic || !fresh.path.endsWith(".java")) return true
        if (!storage.hasFacts(grant, fresh)) return !storage.hasFacts(grant, fresh, anyRevision = true)
        if (!current()) return false
        val source = observation(epoch, fresh.path, owner, display = true) ?: return false
        if (source.stamp != fresh.stamp) return false
        val facts = source.facts ?: return false
        val reports = storage.reports(grant, source)
        return reports.isNotEmpty() && reports.size == facts.size && reports.all { it.confidence == Confidence.STABLE }
    }

    fun companions(relative: String): List<LearnedFile> {
        val epoch = lookupEpoch() ?: return emptyList()
        val grant = continuousGrant(epoch) ?: return emptyList()
        val owner = currentOwner(relative) ?: return emptyList()
        val anchor = observation(epoch, relative, owner) ?: return emptyList()
        val matches = storage.related(grant, anchor).filter { observation(epoch, it.file.path, owner) == it.file }
        return if (matches.isNotEmpty() && observation(epoch, relative, owner) == anchor)
            matches.take(3) else emptyList()
    }

    // The picker only awaits this project-owned task. A blocked disk read must not hold its caller.
    suspend fun boundedRanking(rank: (current: () -> Boolean) -> List<String>): List<String> {
        val started = System.nanoTime()
        fun inTime() = System.nanoTime() - started < 500_000_000L && !disposed && !project.isDisposed
        val task = scope.async(Dispatchers.IO) {
            val worker = currentCoroutineContext()
            fun current() = worker.isActive && inTime()
            if (!current() || !ranking.tryLock()) return@async emptyList<String>()
            try {
                checkContext { rank(::current) }.orEmpty()
            } finally {
                ranking.unlock()
            }
        }
        return try {
            withTimeoutOrNull(500L) { task.await() }?.takeIf { inTime() }.orEmpty()
        } finally {
            task.cancel()
        }
    }

    fun rankReferences(
        relative: String, candidates: List<String>, current: () -> Boolean = { true }
    ): List<String> {
        if (!current() || candidates.size !in 1..5) return emptyList()
        val epoch = lookupEpoch() ?: return emptyList()
        val grant = continuousGrant(epoch) ?: return emptyList()
        val owner = currentOwner(relative) ?: return emptyList()
        if (!current()) return emptyList()
        val anchor = observation(epoch, relative, owner) ?: return emptyList()
        fun verified(file: ObservedFile) = current() && observation(epoch, file.path, owner) == file
        fun allowed(file: ObservedFile) = current() && reliable(epoch, grant, owner, file, current)
        fun finish(paths: List<String>) = paths.takeIf {
            it.isNotEmpty() && verified(anchor) && continuousGrant(epoch) == grant && current()
        }.orEmpty()

        if (!allowed(anchor)) return emptyList()
        val direct = storage.related(grant, anchor, candidates.toSet()).filter { verified(it.file) }
        if (direct.isNotEmpty()) {
            return finish(direct.filter { allowed(it.file) }.take(3).map { it.file.path })
        }
        if (!current()) return emptyList()
        val examples = storage.pattern(grant, relative, candidates)
        if (examples.isEmpty()) return emptyList()
        for ((source, target) in examples) {
            if (!verified(source) || !verified(target) || !allowed(source) || !allowed(target)) return emptyList()
        }
        val role = CompanionRanking.role(examples.first().second.path)
        return finish(candidates.filter { path ->
            if (!current() || CompanionRanking.role(path) != role) return@filter false
            val file = observation(epoch, path, owner) ?: return@filter false
            allowed(file)
        })
    }

    fun continuousStatus(): String {
        if (base == null) return "No project scope."
        val mode = when {
            active?.grant != null -> "Continuous learning active"
            savedGrant() != null -> "Saved selection. Revalidation required on the next eligible Build or learned-file lookup"
            else -> "Continuous learning off"
        }
        return "$mode. Stored relationships: " + storage.count(projectId) + ". Stored facts: " + storage.factCount(projectId)
    }

    fun backgroundReady(epoch: Long): Boolean {
        val state = active ?: return false
        return state.epoch == epoch && state.selection.background && !busy() && compatible(state)
    }

    fun recallKey(epoch: Long, file: String, key: DecisionKey, query: String): String? = checkContext {
        val state = active ?: return@checkContext null
        if (!state.selection.recall || state.epoch != epoch || currentOwner(file) != key.root ||
            !key.valid() || !ContextSelector.validTrigger(query)) return@checkContext null
        val access = ProjectFileAccess(base)
        val path = access.resolve(file)
        val identity = access.fileIdentity(path)
        require(Files.size(path) <= 1024 * 1024)
        val revision = access.revision(path)
        require(revision.exists && revision.bytes.size <= 1024 * 1024 && access.matches(path, revision))
        require(access.fileIdentity(path) == identity && currentOwner(file) == key.root && active === state)
        val contents = java.util.HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256").digest(revision.bytes))
        ReviewMemory.key(listOf(base.toString(), state.profile, state.selection.roots.sorted().toString(),
            state.membership.heads[key.root]?.first.orEmpty(), file, identity.toString(), contents,
            key.root, key.symbol, key.mode, key.contract, query.lowercase()))
    }

    private fun busy(): Boolean = DumbService.isDumb(project) ||
        project.getServiceIfCreated(AgentService::class.java)?.foregroundBusy() == true

    private suspend fun maintain(state: Activation) {
        try {
            if (state.selection.warm) {
                val open = readAction { FileEditorManager.getInstance(project).openFiles.map { it.path } }
                open.forEach { opened(state, it) }
            }
            while (currentCoroutineContext().isActive && compatible(state)) {
                if (synchronized(lock) { state.queue.size == 0 }) {
                    if (withTimeoutOrNull(5000) { state.wake.receiveCatching() } == null && !valid(state)) return
                    continue
                }
                val revision = synchronized(lock) { state.queue.revision }
                delay(750)
                if (synchronized(lock) { state.queue.revision != revision }) continue
                val defer = busy()
                synchronized(lock) { state.paused = defer }
                if (defer) continue
                background.withLock {
                    if (!valid(state)) return
                    val batch = synchronized(lock) {
                        if (state.queue.revision != revision) return@withLock
                        state.queue.take()
                    }
                    for (path in batch) {
                        currentCoroutineContext().ensureActive()
                        if (!compatible(state)) return
                        if (busy() || synchronized(lock) { state.queue.revision != revision }) {
                            synchronized(lock) { state.omitted++ }
                            continue
                        }
                        val installed = checkContext { process(state, revision, path) } == true
                        synchronized(lock) {
                            if (!installed) state.omitted++
                            else if (path != state.selection.index) state.warmed++
                        }
                    }
                }
            }
        } finally {
            synchronized(lock) { if (active === state) stop() }
        }
    }

    private suspend fun process(state: Activation, revision: Long, relative: String): Boolean {
        val index = relative == state.selection.index
        val context = currentCoroutineContext()
        fun current(): Boolean = context.isActive && compatible(state) && !busy() &&
            synchronized(lock) { state.queue.revision == revision }
        if (!current() || !valid(state)) return false
        val root = owner(state, relative) ?: return false
        val file = checkedFile(relative, !index) ?: return false
        val access = ProjectFileAccess(base)
        val path = access.resolve(relative)
        if (index && (file.length > 65536 || Files.size(path) > 65536)) return false
        val stamp = file.modificationStamp
        val charset = readAction { ProjectFileAccess.fileCharset(project, file) }
        if (!current()) return false
        val disk = access.revision(path, charset)
        if (index && disk.bytes.size > 65536) return false
        val text = ProjectFileAccess.normalizeText(access.decode(disk.bytes, charset)).removePrefix("\uFEFF")
        fun stable() = current() && file.isValid && file.modificationStamp == stamp &&
            !FileDocumentManager.getInstance().isFileModified(file)
        val publish = readAction<(() -> Boolean)?> {
            if (!stable()) return@readAction null
            val document = FileDocumentManager.getInstance().getDocument(file) ?: return@readAction null
            if (document.text != text || !PsiDocumentManager.getInstance(project).isCommitted(document))
                return@readAction null
            if (index) return@readAction {
                state.catalog.load(text, state.epoch)
                true
            }
            state.map.prepareWarm(file) {
                context.ensureActive()
                ProgressManager.checkCanceled()
                check(current())
            }
        } ?: return false
        if (!current() || !valid(state) || owner(state, relative) != root ||
            checkedFile(relative, !index) != file || !access.matches(path, disk)) return false
        return runReadAction {
            synchronized(lock) { stable() && publish() }
        }
    }
}
