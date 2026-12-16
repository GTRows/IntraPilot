// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.rollback

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.PROJECT)
class RollbackService(private val project: Project) {
    private val activeRunsBySession = ConcurrentHashMap<String, Run>()
    private val snapshotsByRunId = ConcurrentHashMap<String, Run>()
    private val latestSnapshotRunIdBySession = ConcurrentHashMap<String, String>()

    fun startSession(sessionId: String): String {
        val run = Run(UUID.randomUUID().toString(), sessionId, Instant.now())
        activeRunsBySession[sessionId] = run
        latestSnapshotRunIdBySession.remove(sessionId)
        return run.id
    }

    internal fun recordAppliedMutation(
        sessionId: String,
        access: ProjectFileAccess,
        mutation: ProjectFileAccess.Mutation
    ) {
        val run = activeRunsBySession[sessionId] ?: return
        val current = runCatching {
            access.revision(mutation.path, mutation.disk.charset).takeIf { revision ->
                val diskText = ProjectFileAccess.normalizeText(access.decode(revision.bytes, revision.charset)).removePrefix("\uFEFF")
                revision.exists && diskText == mutation.after.removePrefix("\uFEFF") &&
                    (mutation.document?.text ?: mutation.after) == mutation.after
            }
        }.getOrNull()
        val path = mutation.path.toString().replace('\\', '/')
        run.changes.compute(path) { _, older ->
            val continuous = older == null || (older.applied?.let { applied ->
                applied.key == mutation.disk.key && applied.charset == mutation.disk.charset &&
                    applied.modified == mutation.disk.modified &&
                    applied.bytes.contentEquals(mutation.disk.bytes) &&
                    older.afterText == mutation.before
            } == true)
            Change(
                beforeText = if (older != null) older.beforeText else mutation.before.takeIf { mutation.disk.exists },
                afterText = mutation.after,
                applied = current.takeIf { continuous }
            )
        }
    }

    fun finishSession(sessionId: String): RollbackSnapshot? =
        activeRunsBySession[sessionId]?.let { finishRun(it.id) } ?: getSnapshot(sessionId)

    @Synchronized
    internal fun releaseSession(sessionId: String) {
        activeRunsBySession.remove(sessionId)
        latestSnapshotRunIdBySession.remove(sessionId)
        snapshotsByRunId.entries.removeIf { it.value.sessionId == sessionId }
    }

    @Synchronized
    fun finishRun(runId: String): RollbackSnapshot? {
        val run = activeRunsBySession.values.firstOrNull { it.id == runId } ?: return getRunSnapshot(runId)
        if (!activeRunsBySession.remove(run.sessionId, run)) return getRunSnapshot(runId)
        run.completedAt = Instant.now()
        if (run.changes.isEmpty()) return null
        snapshotsByRunId[run.id] = run
        latestSnapshotRunIdBySession[run.sessionId] = run.id
        return run.snapshot()
    }

    fun getSnapshot(sessionId: String): RollbackSnapshot? = snapshotForSession(sessionId)?.snapshot()

    fun getRunSnapshot(runId: String): RollbackSnapshot? = snapshotsByRunId[runId]?.snapshot()

    fun clearSnapshot(sessionId: String) {
        val runId = latestSnapshotRunIdBySession.remove(sessionId) ?: return
        snapshotsByRunId.remove(runId)
    }

    fun getDiffData(sessionId: String, path: String): RollbackDiffData? =
        snapshotForSession(sessionId)?.changes?.get(path)?.diff(path)

    internal fun getRunDiffs(runId: String): List<RollbackDiffData> =
        snapshotsByRunId[runId]?.changes?.entries
            ?.sortedBy { it.key }
            ?.map { (path, change) -> change.diff(path) }
            .orEmpty()

    fun isRollbackAvailable(sessionId: String): Boolean =
        getSnapshot(sessionId) != null && !activeRunsBySession.containsKey(sessionId)

    fun isDisplayable(path: String): Boolean = runCatching {
        ProjectFileAccess(project.basePath).resolve(path)
        !project.service<ProxyAISettingsService>().isPathIgnored(path)
    }.getOrDefault(false)

    suspend fun rollbackFile(sessionId: String, path: String): RollbackResult {
        val run = snapshotForSession(sessionId) ?: return noSnapshot()
        return rollback(run, listOf(path))
    }

    suspend fun rollbackSession(sessionId: String): RollbackResult =
        snapshotForSession(sessionId)?.let { rollback(it, it.changes.keys.sorted()) } ?: noSnapshot()

    suspend fun rollbackRun(runId: String): RollbackResult =
        snapshotsByRunId[runId]?.let { rollback(it, it.changes.keys.sorted()) } ?: noSnapshot()

    internal suspend fun rollbackSelection(runId: String, selection: List<RollbackDiffData>): RollbackResult {
        val run = snapshotsByRunId[runId] ?: return noSnapshot()
        val expected = selection.associateBy { it.path }
        if (selection.isEmpty() || expected.size != selection.size) return noSnapshot()
        return rollback(run, expected.keys.toList(), expected)
    }

    private suspend fun rollback(
        run: Run,
        paths: List<String>,
        expected: Map<String, RollbackDiffData>? = null
    ): RollbackResult = withContext(Dispatchers.IO) {
        val changes = paths.associateWith { run.changes[it] ?: return@withContext noSnapshot() }
        if (changes.isEmpty()) return@withContext noSnapshot()
        if (expected != null && changes.any { (path, change) -> change.diff(path) != expected[path] }) {
            return@withContext RollbackResult.Failure("The selection changed. Open the preview again.")
        }
        val access = ProjectFileAccess(project.basePath)
        val files = paths.associateWith { value ->
            if (!isDisplayable(value)) return@withContext conflict(value)
            val path = runCatching { access.resolve(value) }.getOrNull() ?: return@withContext conflict(value)
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                ?: return@withContext conflict(value)
        }
        ProjectFileAccess.onEdt {
            if (project.isDisposed || snapshotsByRunId[run.id] !== run || activeRunsBySession.containsKey(run.sessionId)) {
                return@onEdt RollbackResult.Failure("Wait for the Agent run to finish.")
            }
            var result: RollbackResult = RollbackResult.Success("Rollback completed")
            WriteCommandAction.runWriteCommandAction(project) {
                val invalid = paths.firstOrNull { path ->
                    run.changes[path] !== changes.getValue(path) ||
                        !matches(access, files.getValue(path), changes.getValue(path))
                }
                if (invalid != null) {
                    result = conflict(invalid)
                    return@runWriteCommandAction
                }
                for ((path, change) in changes) {
                    val file = files.getValue(path)
                    if (!matches(access, file, change)) {
                        result = conflict(path)
                        break
                    }
                    val restored = runCatching {
                        if (change.beforeText == null) {
                            file.delete(this)
                        } else {
                            val manager = FileDocumentManager.getInstance()
                            val document = requireNotNull(manager.getDocument(file))
                            document.setText(change.beforeText)
                            manager.saveDocument(document)
                        }
                    }.isSuccess
                    if (!restored) {
                        result = RollbackResult.Failure("Could not undo changes to $path")
                        break
                    }
                    run.changes.remove(path, change)
                }
            }
            if (run.changes.isEmpty()) {
                snapshotsByRunId.remove(run.id, run)
                latestSnapshotRunIdBySession.remove(run.sessionId, run.id)
            }
            result
        }
    }

    private fun matches(access: ProjectFileAccess, file: VirtualFile, change: Change): Boolean {
        val revision = change.applied ?: return false
        return file.isValid && file.charset == revision.charset && access.matches(file.toNioPath(), revision) &&
            FileDocumentManager.getInstance().getDocument(file)?.text == change.afterText
    }

    private fun noSnapshot() = RollbackResult.Failure("No rollback snapshot available")

    private fun conflict(path: String) =
        RollbackResult.Failure("Cannot undo because the file changed or is unavailable: $path")

    private fun snapshotForSession(sessionId: String): Run? =
        latestSnapshotRunIdBySession[sessionId]?.let(snapshotsByRunId::get)

    private class Run(val id: String, val sessionId: String, val startedAt: Instant) {
        var completedAt = startedAt
        val changes = ConcurrentHashMap<String, Change>()

        fun snapshot(): RollbackSnapshot? {
            val files = changes.map { (path, change) ->
                FileChange(path, if (change.beforeText == null) ChangeKind.ADDED else ChangeKind.MODIFIED, null)
            }.sortedBy { it.path }
            if (files.isEmpty()) return null
            return RollbackSnapshot(id, sessionId, "IntraPilot Agent run", startedAt, completedAt, files)
        }
    }

    private data class Change(
        val beforeText: String?,
        val afterText: String,
        val applied: ProjectFileAccess.Revision?
    ) {
        fun diff(path: String) = RollbackDiffData(path, beforeText.orEmpty(), afterText)
    }

    companion object {
        fun getInstance(project: Project): RollbackService = project.service()
    }
}

data class RollbackSnapshot(
    val runId: String,
    val sessionId: String,
    val label: String,
    val startedAt: Instant,
    val completedAt: Instant,
    val changes: List<FileChange>
)

data class FileChange(
    val path: String,
    val kind: ChangeKind,
    val originalPath: String?
)

data class RollbackDiffData(
    val path: String,
    val beforeText: String,
    val afterText: String
)

enum class ChangeKind {
    ADDED,
    MODIFIED,
    DELETED,
    MOVED
}

sealed class RollbackResult {
    data class Success(val message: String) : RollbackResult()
    data class Failure(val message: String) : RollbackResult()
}
