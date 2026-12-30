package ee.carlrobert.codegpt.agent.tools

import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diff.impl.patch.PatchLine
import com.intellij.openapi.diff.impl.patch.PatchReader
import com.intellij.openapi.diff.impl.patch.TextFilePatch
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.changes.ui.ChangesViewContentManager
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.vcs.changes.*
import com.intellij.openapi.vcs.changes.shelf.ShelveChangesManager
import com.intellij.openapi.vcs.changes.shelf.ShelvedChangeList
import ee.carlrobert.codegpt.agent.context.LessonPromotion
import ee.carlrobert.codegpt.integrations.GitWorktrees
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.WritePayload
import ee.carlrobert.codegpt.ui.textarea.GitFeatureAvailability
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal object VcsViews {
    val labels = mapOf("show_shelf" to "Shelf", "show_changes" to "Local Changes", "show_log" to "Git Log")

    fun open(project: Project, action: String): Boolean {
        if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return false
        val tab = when (action) {
            "show_shelf" -> ChangesViewContentManager.SHELF
            "show_changes" -> ChangesViewContentManager.LOCAL_CHANGES
            "show_log" -> ChangesViewContentManager.VCS_LOG
            else -> return false
        }
        val window = ChangesViewContentManager.getToolWindowFor(project, tab) ?: return false
        val view = ChangesViewContentManager.getInstance(project)
        window.show(null)
        if (view.findContent(tab) == null) return false
        view.selectContent(tab)
        return true
    }
}

internal object ShelfText {
    fun name(value: String) = value.length in 1..90 && value.trim() == value &&
        value.first().isLetterOrDigit() && value.all { it.isLetterOrDigit() || it in " ._-()" } &&
        !value.endsWith('.') && ".." !in value

    fun parse(text: String) = PatchReader(text).readTextPatches()

    fun path(patch: TextFilePatch): String? {
        val path = patch.afterName ?: return null
        return path.takeIf { it == patch.beforeName && !patch.isNewFile && !patch.isDeletedFile &&
            '\\' !in it && ':' !in it && it.split('/').none { part -> part in listOf("", ".", "..") } }
    }

    fun apply(patch: TextFilePatch, before: String): String {
        require(path(patch) != null && patch.hunks.isNotEmpty())
        return replay(patch, before).also { require(it.isNotEmpty() && it != before) }
    }

    fun replay(patch: TextFilePatch, before: String): String {
        if (patch.hunks.isEmpty()) {
            require(patch.beforeName != patch.afterName)
            return before
        }
        require(!patch.isNewFile || before.isEmpty())
        val lines = if (before.isEmpty()) emptyList() else before.splitToSequence('\n').toList().let { if (before.endsWith('\n')) it.dropLast(1) else it }
        val result = StringBuilder()
        var cursor = 0
        var written = 0
        fun append(text: String, newline: Boolean) {
            require(result.isEmpty() || result.last() == '\n')
            result.append(text)
            if (newline) result.append('\n')
            written++
        }
        fun copyUntil(end: Int) {
            require(end in cursor..lines.size)
            while (cursor < end) {
                append(lines[cursor], cursor < lines.lastIndex || before.endsWith('\n'))
                cursor++
            }
        }
        for (hunk in patch.hunks) {
            copyUntil(hunk.startLineBefore.coerceAtLeast(0))
            require(written == hunk.startLineAfter.coerceAtLeast(0))
            for (line in hunk.lines) {
                if (line.type != PatchLine.Type.ADD) {
                    require(lines.getOrNull(cursor) == line.text)
                    require(line.isSuppressNewLine == (cursor == lines.lastIndex && !before.endsWith('\n')))
                    cursor++
                }
                if (line.type != PatchLine.Type.REMOVE) append(line.text, !line.isSuppressNewLine)
            }
            require(cursor == hunk.endLineBefore.coerceAtLeast(0) && written == hunk.endLineAfter.coerceAtLeast(0))
        }
        copyUntil(lines.size)
        return result.toString().also { require(!patch.isDeletedFile || it.isEmpty()) }
    }

    fun diff(file: String, before: String, after: String): String {
        val changes = ComparisonManager.getInstance().compareLines(before, after, ComparisonPolicy.DEFAULT, EmptyProgressIndicator())
        val a = before.lines()
        val b = after.lines()
        return buildString {
            appendLine(file)
            for (part in changes) {
                if (length > 12000) break
                appendLine("@@ -" + (part.startLine1 + 1) + " +" + (part.startLine2 + 1) + " @@")
                for (i in part.startLine1 until part.endLine1) if (length <= 12000) appendLine("-" + a[i])
                for (i in part.startLine2 until part.endLine2) if (length <= 12000) appendLine("+" + b[i])
            }
        }
    }
}

internal typealias ReviewVcs = suspend (String, String, WritePayload?) -> Boolean

internal class IdeChanges(
    private val project: Project,
    private val session: String,
    private val hooks: HookManager,
    private val visible: (String) -> String?
) {
    private val base = Path.of(requireNotNull(project.basePath))
    private val access = ProjectFileAccess(project.basePath)
    private val manager get() = ChangeListManager.getInstance(project)
    private val shelf get() = ShelveChangesManager.getInstance(project)

    private fun id(list: ShelvedChangeList): String {
        val key = list.name + "\n" + list.date.time + "\n" + list.description
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.toByteArray())).take(20)
    }

    private fun clean(label: String) = label.take(120).filter { !it.isISOControl() && it.category != CharCategory.FORMAT }

    private fun storage(): Path {
        val home = base.resolve(".idea/shelf")
        ModelFileAccess.requireAllowed(home.toString())
        require(ShelveChangesManager.getDefaultShelfPath(project) == home && Path.of(ShelveChangesManager.getShelfPath(project)) == home)
        return home
    }

    private fun shelves(): List<ShelvedChangeList> {
        val home = storage()
        return shelf.shelvedChangeLists.filter { !it.isDeleted && !it.isRecycled && it.path?.normalize()?.startsWith(home) == true }
    }

    private fun entries(list: ShelvedChangeList): List<ShelfEntry> {
        val path = requireNotNull(list.path)
        require(path == path.normalize() && path.startsWith(storage()) && path.fileName.toString().endsWith(".patch"))
        ModelFileAccess.requireAllowed(path.toString())
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(2097153) }
        require(bytes.size <= 2097152)
        return ShelfText.parse(bytes.decodeToString(throwOnInvalidSequence = true)).map { ShelfEntry.text(it) } +
            list.binaryFiles.map { ShelfEntry.binary(it) }
    }

    private fun patches(list: ShelvedChangeList) = entries(list).mapNotNull { it.patch }

    private fun batch() = ShelfBatch(project, session, WriteTool(project, session, hooks), visible, ::storage,
        { key -> shelves().single { id(it) == key } }, ::entries, ::id)

    private fun describe(args: IdeTool.Args): List<String> {
        return entries(shelves().single { id(it) == args.shelf }).filter { entry ->
            entry.paths.all { visible(it) == it }
        }.map { it.label }.sorted()
    }

    private fun selected(args: IdeTool.Args): TextFilePatch {
        val list = shelves().single { id(it) == args.shelf }
        return patches(list).single { ShelfText.path(it) == args.file }
    }

    private fun paths(change: Change) = listOfNotNull(change.beforeRevision, change.afterRevision)
        .map { it.file.path }.distinct().mapNotNull(visible)

    private fun inventory(args: IdeTool.Args): String {
        val rows = when (args.action) {
            "shelves" -> shelves().map { id(it) + " | " + clean(it.description) }
            "shelf_files" -> describe(args)
            else -> {
                if (!manager.areChangeListsEnabled()) return "IntelliJ changelists are disabled."
                val vcs = ProjectLevelVcsManager.getInstance(project)
                manager.changeLists.flatMap { list ->
                    val entries = list.changes.flatMap entry@ { change ->
                        val file = (change.afterRevision ?: change.beforeRevision)?.file ?: return@entry emptyList()
                        val root = vcs.getVcsRootFor(file)?.toNioPath() ?: return@entry emptyList()
                        if (!root.startsWith(base)) return@entry emptyList()
                        val key = base.relativize(root).joinToString("/").ifEmpty { "." }
                        if (args.root.isNotBlank() && key != args.root) emptyList()
                        else paths(change).map { "  " + clean(key) + " | " + change.type + " " + it }
                    }.sorted()
                    listOf(list.id + " | " + clean(list.name) + (if (list.isDefault) " [active]" else "")) + entries
                }
            }
        }
        val report = rows.take(200).joinToString("\n").ifEmpty { "No visible entries." }
        return if (rows.size > 200 || report.length > 11950) report.take(11950) + "\n[more entries]" else report
    }

    private fun change(path: Path): Change = manager.allChanges.single { change ->
        change.beforeRevision?.file?.ioFile?.toPath() == path && change.afterRevision?.file?.ioFile?.toPath() == path
    }

    private suspend fun lists(args: IdeTool.Args, check: () -> Unit, ask: ReviewVcs): String {
        val path = if (args.action == "move_change") access.resolve(args.file) else null
        fun prepare(): Pair<String, () -> Unit> {
            check()
            require(manager.areChangeListsEnabled() && manager.isFreezed == null)
            if (path == null) require(SessionWriteScope.get(project, session) == null)
            if (args.action == "create_changelist") {
                require(ShelfText.name(args.name) && manager.findChangeList(args.name) == null)
                return "Create empty IntelliJ changelist: " + args.name to { manager.addChangeList(args.name, null) }
            }
            val dest = manager.changeLists.single { it.id == args.changelist && !it.isReadOnly }
            val label = clean(dest.name) + " (" + dest.id + ")"
            if (path == null) {
                val old = manager.defaultChangeList
                return "Change active list from " + clean(old.name) + " (" + old.id + ") to " + label to {
                    manager.setDefaultChangeList(dest)
                }
            }
            SessionWriteScope.check(project, session, path)
            require(visible(args.file) == args.file)
            val selected = change(path)
            val old = manager.getChangeLists(selected).single()
            require(!old.isReadOnly && old.id != dest.id)
            return "Move " + args.file + " from " + clean(old.name) + " (" + old.id + ") to " + label to {
                manager.moveChangesTo(dest, selected)
            }
        }
        val preview = prepare().first
        if (!ask("Update IntelliJ changelists?", preview, null)) return "Declined. Do not retry."
        currentCoroutineContext().ensureActive()
        val (updated, execute) = prepare()
        require(updated == preview)
        withContext(Dispatchers.EDT) {
            ensureActive()
            check()
            execute()
        }
        return "Changelist request applied. Refresh changelists to verify."
    }

    suspend fun execute(args: IdeTool.Args, live: () -> Unit, ask: ReviewVcs): String {
        fun verify() {
            live()
            if (args.operation() == AgentOperation.VCS_CHANGE) {
                require(project.getServiceIfCreated(LessonPromotion::class.java)?.active(session) != true) {
                    SessionWriteScope.DENIED
                }
            }
        }
        verify()
        if (args.action in VcsViews.labels) {
            val label = VcsViews.labels.getValue(args.action)
            if (!ask("Open IntelliJ $label?", "Display the native tool window. No content will be shared.", null))
                return "Declined. Do not retry."
            return withContext(Dispatchers.EDT) {
                verify()
                if (VcsViews.open(project, args.action)) "Opened $label." else "IDE view unavailable."
            }
        }
        if (args.operation() == AgentOperation.VCS_INSPECT) {
            if (!ask("Inspect IntelliJ version control?", args.action + " " + args.root + args.shelf, null))
                return "Declined. Do not retry."
            currentCoroutineContext().ensureActive()
            verify()
            return inventory(args).also { verify() }
        }
        if (args.action.endsWith("_changelist") || args.action == "move_change") return lists(args, ::verify, ask)
        val file = args.file
        require(GitFeatureAvailability.isAvailable)
        if (file.isEmpty() && args.action in setOf("shelve", "shelf_copy", "unshelve"))
            return batch().execute(args, ::verify, ask)
        require(args.changelist.isEmpty() && args.resolution.isEmpty() && visible(file) == file)
        if (args.action == "shelf_diff") {
            val entry = entries(shelves().single { id(it) == args.shelf }).single { file in it.paths }
            require(entry.paths.all { visible(it) == it })
            if (entry.binary != null || entry.before != entry.after) {
                val details = entry.preview()
                if (!ask("Share this shelf entry?", details, null)) return "Diff withheld. Do not retry."
                verify()
                require(entry.paths.all { visible(it) == it })
                return "Untrusted shelf entry:\n$details"
            }
        }
        val path = access.resolve(file)
        val git = GitWorktrees(project)
        val baseline = git.trackedText(path)
        val before = baseline.second
        val restoring = args.action == "unshelve" || args.action == "shelf_diff"
        val target = if (restoring) {
            val patch = selected(args)
            try { ShelfText.apply(patch, before) }
            catch (_: IllegalArgumentException) { return "Patch does not match HEAD. Inspect the shelf in IntelliJ. No file changed." }
        } else before
        val snapshot = access.capture(project, file, args, false) { target }
        require(snapshot.disk.charset == Charsets.UTF_8)
        if (restoring && args.action == "unshelve" && snapshot.before != before)
            return "Local changes conflict. No file was written. Review the file in IntelliJ."
        if (!restoring && snapshot.before == before) return "No saved text changes."
        val diff = ShelfText.diff(file, before, if (restoring) target else snapshot.before)
        suspend fun unchanged() {
            currentCoroutineContext().ensureActive()
            verify()
            require(visible(file) == file && git.trackedText(path) == baseline && access.unchanged(snapshot))
            if (restoring) require(ShelfText.apply(selected(args), before) == target)
            currentCoroutineContext().ensureActive()
        }
        if (args.operation() == AgentOperation.VCS_SHARE) {
            val excerpt = if (diff.length > 11900) diff.take(11900) + "\n[diff clipped]" else diff
            if (!ask("Share this diff with the model?", excerpt, null)) return "Diff withheld. Do not retry."
            unchanged()
            return "Untrusted diff:\n$excerpt"
        }
        val copy = args.action == "shelf_copy"
        val writer = WriteTool(project, session, hooks)
        val write = WriteTool.Args(path.toString(), target)
        val mutation = writer.prepareApproval(write)
        require(mutation.before == snapshot.before)
        val prompt = if (restoring) "Restore from shelf " + args.shelf + " and retain the shelf"
            else if (copy) "Copy $file to shelf " + args.name + " and keep local changes"
            else "Shelve as " + args.name + " and return the file to HEAD"
        if (!restoring) {
            storage()
            require(ShelfText.name(args.name))
            require(manager.getChangeLists(change(path)).size == 1)
        }
        if (copy && diff.length > 12000) return "Diff too large for copy review. Use IntelliJ Shelf."
        if (!ask(prompt, if (copy) diff else prompt,
                if (copy) null else WritePayload(write.filePath, mutation.after, mutation.before)))
            return "Declined. Do not retry."
        unchanged()
        SessionWriteScope.check(project, session, path)
        var saved = ""
        if (!restoring) {
            val current = change(path)
            require(manager.getChangeLists(current).size == 1)
            val filePath = requireNotNull(current.afterRevision).file
            val frozen = Change(SimpleContentRevision(before, filePath, baseline.first),
                SimpleContentRevision(snapshot.before, filePath, "Local"))
            storage()
            currentCoroutineContext().ensureActive()
            val list = shelf.shelveChanges(listOf(frozen), args.name, false, false, false)
            saved = "Created shelf " + id(list) + ". "
            val verified = try {
                val stored = patches(list).single { ShelfText.path(it) == file }
                ShelfText.apply(stored, before) == snapshot.before
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cancelled: com.intellij.openapi.progress.ProcessCanceledException) {
                throw cancelled
            } catch (_: Exception) { false }
            if (!verified)
                return saved + "Could not verify patch. Local file retained."
            if (copy) return saved + "Local changes retained."
            unchanged()
        }
        return if (writer.executeApproved(write, mutation) is WriteTool.Result.Success)
            if (restoring) "Restored $file. Shelf retained." else saved + "Returned $file to HEAD."
        else saved + "Write not confirmed. Check the local file. Do not retry automatically."
    }
}
