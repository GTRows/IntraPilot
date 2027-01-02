package ee.carlrobert.codegpt.agent.context

import ee.carlrobert.codegpt.util.readNow
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal data class PairRevision(val index: String, val note: String?, val indexId: String? = null, val noteId: String? = null)
internal data class LessonTarget(val index: String, val slug: String, val key: DecisionKey, val trigger: String) {
    val note = index.substringBeforeLast('/') + "/$slug.md"

    fun permitsRow(before: String, after: String): Boolean {
        val rows = ContextSelector.parse(before) ?: return false
        val next = ContextSelector.parse(after) ?: return false
        val row = next.singleOrNull { it.slug == slug } ?: return false
        if (row.key != key || !row.trigger.equals(trigger, true)) return false
        fun otherLines(text: String) = text.trimEnd().lines().filterNot { line ->
            line.startsWith('|') && line.split('|').getOrNull(2)?.trim()?.endsWith("]($slug.md)") == true
        }
        return rows.filterNot { it.slug == slug } == next.filterNot { it.slug == slug } &&
            otherLines(before) == otherLines(after)
    }
}

internal class PromotionStep(
    val target: LessonTarget, val epoch: Long, var expected: PairRevision, rowOnly: Boolean,
    val sources: Map<String, String> = emptyMap()
) {
    enum class State { NOTE, ROW, VERIFY, STOPPED, UNINDEXED, MISMATCHED }
    val started = System.nanoTime()
    var state = if (rowOnly) State.ROW else State.NOTE
        private set
    var submitted = false
    var busy = false
    val next get() = when (state) {
        State.NOTE -> target.note
        State.ROW -> target.index
        else -> null
    }

    fun saved(revision: PairRevision) {
        state = when (state) {
            State.NOTE -> State.ROW
            State.ROW -> State.VERIFY
            else -> return
        }
        expected = revision
    }

    fun stop() {
        state = when (state) {
            State.NOTE -> State.STOPPED
            State.ROW -> if (amendment) State.MISMATCHED else State.UNINDEXED
            else -> state
        }
    }

    private val amendment = expected.note != null && !rowOnly
}

internal fun normalized(value: String) = ProjectFileAccess.normalizeText(value).removePrefix("\uFEFF")

// Only the explicitly reviewed pair. Missing, ambiguous or dirty files cannot stand in for a revision.
internal fun pairRevision(project: Project, target: LessonTarget): PairRevision? = checkContext {
    val access = ProjectFileAccess(project.basePath)
    fun digest(name: String, required: Boolean): Pair<String, String>? {
        require(unattended(project, name))
        val path = access.resolve(name, !required)
        val sameName = Files.newDirectoryStream(path.parent).use { stream ->
            val files = stream.asSequence().take(513).toList()
            require(files.size <= 512)
            files.filter { it.fileName.toString().equals(path.fileName.toString(), true) }
        }
        if (sameName.isEmpty() && !required && Files.notExists(path)) return null
        require(sameName.single().fileName.toString() == path.fileName.toString())
        val vf = LocalFileSystem.getInstance().findFileByNioFile(path)
        require(vf == null || readNow { !FileDocumentManager.getInstance().isFileModified(vf) })
        val fileId = access.fileIdentity(path)
        val revision = access.revision(path)
        require(revision.exists && revision.bytes.size <= 65536)
        val text = normalized(access.decode(revision.bytes))
        require(text.isNotBlank())
        require(access.fileIdentity(path) == fileId)
        val identity = contextDigest(fileId.toString() + "/" + revision.modified)
        return contextDigest(text) to identity
    }
    val index = requireNotNull(digest(target.index, true))
    val note = digest(target.note, false)
    PairRevision(index.first, note?.first, index.second, note?.second)
}

internal fun sourceStamps(project: Project, names: Collection<String>, epoch: Long): Map<String, String>? = checkContext {
    val coordinator = project.service<IndexCoordinator>()
    val access = ProjectFileAccess(project.basePath)
    require(names.size in 1..6)
    names.associateWith { name ->
        require(coordinator.acceptsEvidence(name, epoch))
        val path = access.resolve(name)
        val fileId = access.fileIdentity(path)
        val attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS)
        val stamp = readNow {
            val file = requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(path))
            require(file.isValid && !file.isDirectory && !FileDocumentManager.getInstance().isFileModified(file))
            file.modificationStamp
        }
        require(coordinator.acceptsEvidence(name, epoch))
        // The same physical file can be represented by different VirtualFile instances.
        require(access.fileIdentity(path) == fileId)
        contextDigest(listOf(fileId, attrs.creationTime(), attrs.lastModifiedTime(),
            attrs.size(), stamp).joinToString("/"))
    }
}

@Service(Service.Level.PROJECT)
internal class LessonPromotion(private val project: Project) {
    // A revoked tab keeps only a deny-all restriction until the user resets its scope.
    private class Guard(val step: PromotionStep?)
    private val sessions = ConcurrentHashMap<String, Guard>()

    fun arm(session: String, step: PromotionStep) {
        sessions[session] = Guard(step)
        project.service<DecisionCatalog>().withhold(step.target.key)
    }

    fun reset(session: String) { sessions.remove(session) }

    fun revoke() { sessions.replaceAll { _, _ -> Guard(null) } }

    fun submitted(session: String) {
        sessions[session]?.step?.let { step ->
            synchronized(step) {
                if (step.submitted) step.stop()
                step.submitted = true
            }
        }
    }

    fun restriction(session: String): Set<String>? {
        val guard = sessions[session] ?: return null
        val step = guard.step ?: return emptySet()
        val base = Path.of(project.basePath ?: return emptySet())
        return synchronized(step) {
            listOfNotNull(step.next).mapTo(linkedSetOf()) { base.resolve(it).toString() }
        }
    }

    fun status(session: String): String = sessions[session]?.let { guard ->
        val step = guard.step ?: return@let "Review revoked. Reset write scope explicitly to leave this review."
        synchronized(step) { "Promotion: " + step.state.name + ". Reset write scope explicitly to leave this review." }
    } ?: "No native promotion."

    fun active(session: String) = session in sessions.keys

    fun stop(session: String) {
        sessions[session]?.step?.let { synchronized(it) { it.stop() } }
    }

    fun permits(session: String, path: Path): Boolean {
        val guard = sessions[session] ?: return true
        val step = guard.step ?: return false
        val epoch = project.service<IndexCoordinator>().learningEpoch()
        return synchronized(step) {
            sessions[session] === guard && step.submitted && epoch == step.epoch && System.nanoTime() - step.started < TimeUnit.MINUTES.toNanos(30) &&
                step.next?.let { Path.of(requireNotNull(project.basePath)).resolve(it) == path } == true
        }
    }

    suspend fun <T> applyApproved(
        session: String, change: ProjectFileAccess.Mutation, refused: T, success: (T) -> Boolean, execute: suspend () -> T
    ): T {
        val guard = sessions[session] ?: return execute()
        val step = guard.step ?: return refused
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val row = synchronized(step) {
                if (step.busy || step.next == null) return@withContext refused
                step.busy = true
                step.state == PromotionStep.State.ROW
            }
            var done = false
            try {
                if (!permits(session, change.path) || sessions[session] !== guard ||
                    sourceStamps(project, step.sources.keys, step.epoch) != step.sources ||
                    pairRevision(project, step.target) != step.expected ||
                    row && !step.target.permitsRow(change.before, change.after)) return@withContext refused
                val result = execute()
                if (success(result)) {
                    val after = pairRevision(project, step.target)
                    val hash = contextDigest(normalized(change.after))
                    val expected = if (row) step.expected.copy(index = hash, indexId = after?.indexId)
                        else step.expected.copy(note = hash, noteId = after?.noteId)
                    synchronized(step) {
                        if (after == expected && sessions[session] === guard) {
                            step.saved(expected)
                            done = true
                        }
                    }
                }
                if (!done && success(result)) refused else result
            } finally {
                synchronized(step) {
                    step.busy = false
                    if (!done) step.stop()
                }
            }
        }
    }
}
