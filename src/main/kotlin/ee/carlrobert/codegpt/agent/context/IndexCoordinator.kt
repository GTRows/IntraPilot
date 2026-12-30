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
        val catalog: DecisionCatalog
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
        if (contextPolicy(project) == null) return@checkContext emptyList<String>()
        val access = ProjectFileAccess(base)
        val settings = project.service<ProxyAISettingsService>()
        membership().roots.filter { name ->
            name == "." || checkContext {
                val path = access.resolve(name)
                directRelative(name) && Files.isDirectory(path, NOFOLLOW_LINKS) &&
                    !settings.isWritePathIgnored(path, Path.of(requireNotNull(base)))
            } == true
        }.sorted()
    }.orEmpty()

    private fun policy(): Any? = contextPolicy(project)?.let { it.ignore to it.permissions }

    fun activate(scope: ContextScope): Boolean {
        stop()
        val ticket = synchronized(lock) { serial }
        return checkContext {
            val choice = scope.copy(roots = scope.roots.toSet())
            val preferences = AgentPreferences(project)
            if (disposed || !choice.valid(roots().toSet()) || choice.warm &&
                preferences.choice(AgentOperation.SEARCH) != AgentChoice.ALLOW) return@checkContext false
            listeners
            val rules = policy() ?: return@checkContext false
            val profile = ContextProfile.inspect(project, choice.folder) ?: return@checkContext false
            if ((choice.recall || choice.background) && !profile.startsWith("03:")) return@checkContext false
            val state = Activation(choice, membership(), ticket, profile, preferences.revision,
                rules, project.service(), project.service())
            if (!state.available.containsAll(choice.roots)) return@checkContext false
            synchronized(lock) {
                if (disposed || serial != ticket || active != null || project.isDisposed) return@checkContext false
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
        val state = active ?: return@synchronized "Off. No background collection."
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
