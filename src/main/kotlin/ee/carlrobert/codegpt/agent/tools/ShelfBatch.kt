package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.diff.impl.patch.PatchLine
import com.intellij.openapi.diff.impl.patch.TextFilePatch
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.*
import com.intellij.openapi.vcs.changes.shelf.*
import com.intellij.openapi.vfs.LocalFileSystem
import ee.carlrobert.codegpt.agent.context.IndexCoordinator
import ee.carlrobert.codegpt.agent.context.LessonPromotion
import ee.carlrobert.codegpt.integrations.GitWorktrees
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal class ShelfEntry(val before: String?, val after: String?, val patch: TextFilePatch? = null,
                          val binary: Binary? = null) {
    data class Binary(val index: Int, val stored: String?)

    val paths = listOfNotNull(before, after).distinct()
    val label = (if (binary != null) "Binary " else "") + when {
        before == null -> "Add $after"
        after == null -> "Delete $before"
        before != after -> "Rename $before -> $after"
        else -> "Modify $before"
    }

    init {
        require(paths.isNotEmpty() && paths.all { path ->
            '\\' !in path && ':' !in path && path.none { it.isISOControl() || it.category == CharCategory.FORMAT } &&
                path.split('/').none { it.isBlank() || it == "." || it == ".." }
        })
    }

    fun preview() = buildString {
        appendLine(label)
        for (hunk in patch?.hunks.orEmpty()) {
            appendLine("@@ -" + (hunk.startLineBefore + 1) + " +" + (hunk.startLineAfter + 1) + " @@")
            for (line in hunk.lines) {
                append(when (line.type) {
                    PatchLine.Type.REMOVE -> '-'
                    PatchLine.Type.ADD -> '+'
                    else -> ' '
                })
                appendLine(line.text)
                if (line.isSuppressNewLine) appendLine("\\ No newline at end of file")
                if (length > 11800) {
                    setLength(11800)
                    appendLine("\n[diff clipped]")
                    return@buildString
                }
            }
        }
    }

    companion object {
        fun text(patch: TextFilePatch): ShelfEntry {
            if (patch.isNewFile || patch.isDeletedFile)
                require(patch.beforeName == null || patch.afterName == null || patch.beforeName == patch.afterName)
            return ShelfEntry(patch.beforeName.takeUnless { patch.isNewFile },
                patch.afterName.takeUnless { patch.isDeletedFile }, patch)
        }
        fun binaries(list: ShelvedChangeList): List<ShelfEntry> {
            val count = list.binaryFiles.size
            if (count == 0) return emptyList()
            require(count <= 200)
            val shelf = org.jdom.Element("changelist")
            ShelvedChangeList.writeExternal(list, shelf, null)
            val files = shelf.getChildren("binary")
            require(files.size == count)
            return files.mapIndexed { index, file ->
                val options = file.getChildren("option")
                val paths = options.associate { requireNotNull(it.getAttributeValue("name")) to
                    requireNotNull(it.getAttributeValue("value")) }
                require(paths.size == options.size && paths.keys.all { it in setOf("BEFORE_PATH", "AFTER_PATH", "SHELVED_PATH") })
                require(("AFTER_PATH" in paths) == ("SHELVED_PATH" in paths))
                ShelfEntry(paths["BEFORE_PATH"], paths["AFTER_PATH"], binary = Binary(index, paths["SHELVED_PATH"]))
            }
        }

        fun selection(list: ShelvedChangeList, chosen: List<ShelfEntry>): Set<Int> {
            val current = binaries(list)
            val selected = mutableSetOf<Int>()
            for (entry in chosen) {
                val binary = entry.binary ?: continue
                val live = current.getOrNull(binary.index)
                require(live != null && live.binary == binary && live.before == entry.before && live.after == entry.after)
                require(selected.add(binary.index))
            }
            return selected
        }

        fun validate(entries: List<ShelfEntry>): List<String> {
            require(entries.size in 1..200)
            val paths = entries.flatMap { it.paths }
            require(paths.distinctBy { it.lowercase() }.size == paths.size)
            return paths.sorted()
        }

        fun blob(bytes: ByteArray, length: Int): String {
            val digest = MessageDigest.getInstance(if (length == 40) "SHA-1" else "SHA-256")
            digest.update(("blob " + bytes.size + "\u0000").toByteArray())
            return HexFormat.of().formatHex(digest.digest(bytes))
        }
    }
}

internal class ShelfBatch(
    private val project: Project,
    private val session: String,
    private val writer: WriteTool,
    private val visible: (String) -> String?,
    private val storage: () -> Path,
    private val select: (String) -> ShelvedChangeList,
    private val entries: (ShelvedChangeList) -> List<ShelfEntry>,
    private val id: (ShelvedChangeList) -> String
) {
    private val manager = ChangeListManager.getInstance(project)
    private val shelf = ShelveChangesManager.getInstance(project)
    private val git = GitWorktrees(project)
    private val base = Path.of(requireNotNull(project.basePath))
    private val access = ProjectFileAccess(project.basePath)
    private val fs = LocalFileSystem.getInstance()

    private fun checked(name: String): Path {
        require(visible(name) == name)
        val path = access.resolveHistorical(name)
        writer.checkTarget(path)
        val file = fs.findFileByNioFile(path)
        require(file == null || runReadAction { !FileDocumentManager.getInstance().isFileModified(file) })
        return path
    }

    private fun content(path: Path): ByteArray {
        require(Files.isRegularFile(path, NOFOLLOW_LINKS))
        ModelFileAccess.requireAllowed(path.toString())
        ModelFileAccess.requireSingleLink(path)
        val limit = 16 * 1024 * 1024
        require(Files.size(path) <= limit)
        return Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }.also { require(it.size <= limit) }
    }

    private fun binary(list: ShelvedChangeList, entry: ShelfEntry): ByteArray? {
        val stored = requireNotNull(entry.binary).stored
        if (stored == null) {
            require(entry.after == null)
            return null
        }
        val path = Path.of(stored)
        require(entry.after != null && path == path.normalize() && path.parent == list.path?.parent &&
            path.startsWith(storage()) && path != list.path)
        return content(path)
    }

    private fun stamp(bytes: ByteArray?) = if (bytes == null) "absent" else
        bytes.size.toString() + " bytes SHA-256 " + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun local(change: Change): ShelfEntry {
        fun name(rev: ContentRevision?) = rev?.file?.ioFile?.toPath()?.let { base.relativize(it).joinToString("/") }
        return ShelfEntry(name(change.beforeRevision), name(change.afterRevision))
    }

    private data class Plan(val target: LocalChangeList, val list: ShelvedChangeList?, val items: List<ShelfEntry>,
                            val roots: List<GitWorktrees.ShelfRoot>, val stamps: Map<String, String>,
                            val conflicts: List<ShelfEntry>, val review: String)

    private suspend fun prepare(args: IdeTool.Args): Plan {
        storage()
        require(manager.areChangeListsEnabled() && manager.isFreezed == null)
        require(project.getServiceIfCreated(LessonPromotion::class.java)?.active(session) != true)
        val list = if (args.action == "unshelve") select(args.shelf) else null
        val target = if (list != null && args.changelist.isEmpty()) manager.defaultChangeList
            else manager.changeLists.single { it.id == args.changelist }
        require(!target.isReadOnly)
        val items = (if (list != null) entries(list) else target.changes.map {
            require(manager.getChangeLists(it).single().id == target.id)
            local(it)
        }).sortedBy { it.paths.first() }
        val names = ShelfEntry.validate(items)
        val paths = names.associateWith(::checked)
        val roots = git.shelfRoots(names)
        val stamps = mutableMapOf<String, String>()
        val conflicts = mutableListOf<ShelfEntry>()
        val review = StringBuilder()
        val details = StringBuilder()
        val nameLabel = target.name.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        review.appendLine(if (list != null) "Restore to $nameLabel and retain the shelf."
            else if (args.action == "shelf_copy") "Copy $nameLabel to " + args.name + " and keep local changes."
            else "Shelve $nameLabel as " + args.name + ". Reset listed files and Git index entries to HEAD.")
        details.appendLine("Changelist " + target.id)
        if (list != null) details.appendLine("Shelf " + args.shelf + " " + stamp(content(requireNotNull(list.path))))
        val local = if (list == null) target.changes.associateBy { local(it).paths } else emptyMap()
        for (entry in items) {
            val root = roots.single { it.paths.values.containsAll(entry.paths) }
            var conflict = false
            details.appendLine(entry.label)
            for (name in entry.paths) {
                val path = paths.getValue(name)
                val bytes = if (Files.notExists(path, NOFOLLOW_LINKS)) null else content(path)
                val disk = bytes?.let { ShelfEntry.blob(it, root.head.length) }
                val head = root.blobs[name]
                val index = root.staged[name]
                stamps[name] = stamp(bytes)
                details.appendLine("  $name " + stamps[name])
                if (list == null) {
                    require((entry.before == name) == (head != null) && (entry.after == name) == (disk != null))
                    require(index == head || index?.substringAfter(':') == disk)
                    require(index == null || head == null || index.substringBefore(':') == head.substringBefore(':'))
                } else {
                    if (index != head || disk != head?.substringAfter(':') || (entry.before == name) != (head != null))
                        conflict = true
                }
            }
            if (list == null) {
                val change = local.getValue(entry.paths)
                val revision = change.afterRevision ?: change.beforeRevision
                if (revision?.file?.fileType?.isBinary == true || revision is BinaryContentRevision) {
                    details.appendLine("  Binary file")
                } else {
                    val from = change.beforeRevision?.let { requireNotNull(it.content) }.orEmpty()
                    val to = entry.after?.let { content(paths.getValue(it)).decodeToString(throwOnInvalidSequence = true) }.orEmpty()
                    val diff = ShelfText.diff(entry.label, from, to.replace("\r\n", "\n"))
                    details.appendLine(diff.take(12000))
                    if (diff.length > 12000) details.appendLine("[diff clipped]")
                }
            } else if (entry.patch != null) details.appendLine(entry.preview())
            if (entry.binary != null) details.appendLine("  Shelf " + stamp(binary(requireNotNull(list), entry)))
            require(details.length <= 512000)
            if (conflict) conflicts.add(entry)
        }
        review.appendLine(items.size.toString() + " changes, " + conflicts.size + " conflicts")
        for (item in conflicts + (items - conflicts.toSet())) {
            if (item in conflicts) review.append(if (args.resolution == "merge") "Merge in IntelliJ: " else "Keep local: ")
            review.appendLine(item.label)
        }
        review.appendLine().append(details)
        return Plan(target, list, items, roots, stamps, conflicts, review.toString())
    }

    private fun verifyCopy(plan: Plan, list: ShelvedChangeList) {
        val stored = entries(list)
        require(ShelfEntry.validate(stored) == plan.stamps.keys.sorted())
        for (change in plan.target.changes) {
            val pair = local(change)
            val entry = stored.single { it.before == pair.before && it.after == pair.after }
            if (entry.binary != null) {
                val saved = binary(list, entry)
                if (entry.after != null) require(stamp(saved) == plan.stamps[entry.after])
            } else {
                val before = change.beforeRevision?.let { requireNotNull(it.content) }.orEmpty()
                val saved = ShelfText.replay(requireNotNull(entry.patch), before)
                if (entry.after != null) {
                    val bytes = content(checked(entry.after))
                    require(bytes.decodeToString(throwOnInvalidSequence = true).replace("\r\n", "\n") == saved)
                }
            }
        }
    }

    private fun refresh(paths: Set<String>) {
        val files = paths.map { base.resolve(it).toFile() }
        fs.refreshIoFiles(files, false, false, null)
        VcsDirtyScopeManager.getInstance(project).filesDirty(files.mapNotNull { fs.findFileByIoFile(it) },
            files.mapNotNull { fs.findFileByIoFile(it.parentFile) }.distinct())
        project.getServiceIfCreated(IndexCoordinator::class.java)?.shelfChanged(paths)
    }

    private fun <T> subset(items: List<T>, indices: Set<Int>) = items.filterIndexed { index, _ -> index in indices }

    private fun restore(args: IdeTool.Args, plan: Plan): String {
        val list = requireNotNull(plan.list)
        val chosen = if (args.resolution == "keep_local") plan.items - plan.conflicts.toSet() else plan.items
        if (chosen.isEmpty()) return "All conflicts kept local. Shelf retained."
        list.loadChangesIfNeeded(project)
        val changes = requireNotNull(list.changes)
        val text = chosen.mapNotNull { it.patch }.map { patch ->
            changes.single { change -> change.beforePath == patch.beforeName && change.afterPath == patch.afterName }
        }
        val snapshot = list.binaryFiles.toList()
        val indices = ShelfEntry.selection(list, chosen)
        require(snapshot == list.binaryFiles)
        val status = shelf.unshelveChangeList(list, text, subset(snapshot, indices), plan.target,
            false, false, false, "Local changes", "Shelf", false, true)
        val kept = plan.items.size - chosen.size
        return "IntelliJ unshelve: $status. Kept local: $kept. Shelf retained. Inspect changes before retrying."
    }

    suspend fun execute(args: IdeTool.Args, live: () -> Unit, ask: ReviewVcs): String {
        val restore = args.action == "unshelve"
        require(args.root.isEmpty())
        if (restore) require(args.name.isEmpty() && args.resolution in setOf("", "merge", "keep_local"))
        else require(args.resolution.isEmpty() && args.shelf.isEmpty() && ShelfText.name(args.name))
        val preview = prepare(args)
        if (preview.conflicts.isNotEmpty() && (args.resolution.isEmpty() || args.resolution == "merge" &&
                preview.conflicts.any { it.binary != null || it.before != it.after })) {
            return "Conflicts. No changes applied. Choose keep_local or merge for text edits: " +
                preview.conflicts.joinToString { it.label }.take(10000)
        }
        live()
        if (!ask("Review IntelliJ Shelf changes", preview.review, null)) return "Declined. Do not retry."
        suspend fun recheck(): Plan {
            currentCoroutineContext().ensureActive()
            live()
            val updated = prepare(args)
            require(updated.review == preview.review && updated.roots == preview.roots)
            currentCoroutineContext().ensureActive()
            live()
            return updated
        }
        val plan = recheck()
        if (restore) return try { restore(args, plan) } finally { refresh(plan.stamps.keys) }
        val list = shelf.shelveChanges(plan.target.changes, args.name, false, false, false)
        val saved = "Created shelf " + id(list) + ". "
        var resetting = false
        try {
            verifyCopy(plan, list)
            if (args.action == "shelf_copy") return saved + "Local changes retained."
            recheck()
            for (root in plan.roots) {
                live()
                require(git.shelfRoots(root.paths.values).single() == root)
                for (name in root.paths.values) {
                    val path = checked(name)
                    val bytes = if (Files.notExists(path, NOFOLLOW_LINKS)) null else content(path)
                    require(stamp(bytes) == plan.stamps[name])
                }
                currentCoroutineContext().ensureActive()
                live()
                resetting = true
                git.restoreShelfRoot(root)
            }
            return saved + "Returned " + plan.items.size + " changes to HEAD."
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (cancelled: com.intellij.openapi.progress.ProcessCanceledException) {
            throw cancelled
        } catch (_: Exception) {
            return saved + (if (resetting) "Reset may be partial. Inspect each root. Do not retry automatically."
                else "Verification failed or selection changed. Local changes retained.")
        } finally {
            if (resetting) refresh(plan.stamps.keys)
        }
    }
}
