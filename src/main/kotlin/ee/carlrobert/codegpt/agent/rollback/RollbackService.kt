// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.rollback

import ee.carlrobert.codegpt.agent.tools.WriteTool
import ee.carlrobert.codegpt.settings.hooks.HookManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.PROJECT)
class RollbackService(private val project: Project) {
    private data class Redo(val run: Run, val files: Map<String, Change>, val baseline: Map<String, ProjectFileAccess.Revision>)
    private val redoBySession = ConcurrentHashMap<String, Redo>()
    private val activeRunsBySession = ConcurrentHashMap<String, Run>()
    private val snapshotsByRunId = ConcurrentHashMap<String, Run>()
    private val latestSnapshotRunIdBySession = ConcurrentHashMap<String, String>()

    fun startSession(sessionId: String): String {
        val run = Run(UUID.randomUUID().toString(), sessionId, Instant.now())
        redoBySession.remove(sessionId)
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
                applied = current.takeIf { continuous },
                localChanges = older?.localChanges ?: mutation.localChanges,
                interrupted = !continuous
            )
        }
    }

    internal fun activeRunId(sessionId: String): String? = activeRunsBySession[sessionId]?.id

    fun finishSession(sessionId: String): RollbackSnapshot? =
        activeRunsBySession[sessionId]?.let { finishRun(it.id) } ?: getSnapshot(sessionId)

    @Synchronized
    internal fun releaseSession(sessionId: String) {
        redoBySession.remove(sessionId)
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

    internal suspend fun currentForPrompt(sessionId: String, runId: String, path: String): RollbackDiffData? {
        if (project.isDisposed || !isDisplayable(path)) return null
        val run = snapshotForSession(sessionId)?.takeIf { it.id == runId } ?: return null
        val change = run.changes[path] ?: return null
        val settings = project.service<ProxyAISettingsService>()
        val access = ProjectFileAccess(project.basePath)
        val local = runCatching { access.resolve(path) }.getOrNull() ?: return null
        val resolved = runCatching { local.toRealPath().toString() }.getOrNull() ?: return null
        val decision = settings.permissionFor("Read", path, resolved)
        if (decision == ToolPermissionPolicy.Decision.DENY ||
            (settings.hasAllowRulesForTool("Read") && decision != ToolPermissionPolicy.Decision.ALLOW) ||
            AgentPreferences(project).choice(AgentOperation.READ) == AgentChoice.DENY) return null
        val revision = change.applied ?: return null
        if (!access.matches(local, revision)) return null
        val file = LocalFileSystem.getInstance().findFileByNioFile(local) ?: return null
        return com.intellij.openapi.application.readAction {
            val document = FileDocumentManager.getInstance().getCachedDocument(file)
            if (file.isValid && file.charset == revision.charset &&
                (document == null || document.immutableCharSequence.contentEquals(change.afterText)) &&
                snapshotForSession(sessionId) === run && run.changes[path] === change
            ) change.diff(path) else null
        }
    }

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

    internal suspend fun undoHunks(runId: String, selection: List<RollbackDiffData>, parts: Map<String, Set<Int>>): RollbackResult {
        val run = snapshotsByRunId[runId] ?: return noSnapshot()
        val expected = selection.associateBy { it.path }
        if (selection.size != expected.size || !expected.keys.containsAll(parts.keys)) return noSnapshot()
        return rollback(run, expected.keys.toList(), expected, parts)
    }

    internal suspend fun keepSelection(
        sessionId: String, runId: String, selection: List<RollbackDiffData>, parts: Map<String, Set<Int>> = emptyMap()
    ): RollbackResult {
        val run = snapshotForSession(sessionId)?.takeIf { it.id == runId } ?: return noSnapshot()
        val expected = selection.associateBy { it.path }
        if (selection.isEmpty() || selection.size != expected.size || !expected.keys.containsAll(parts.keys)) return noSnapshot()
        return rollback(run, expected.keys.toList(), expected, parts, keep = true)
    }

    internal fun redoDiffs(sessionId: String, runId: String): List<RollbackDiffData> =
        redoBySession[sessionId]?.takeIf { it.run.id == runId }?.files?.map { (path, file) -> file.diff(path) }.orEmpty()

    internal suspend fun redoSelection(sessionId: String, runId: String, selected: List<RollbackDiffData>): RollbackResult =
        withContext(Dispatchers.IO) {
            val redo = redoBySession[sessionId]?.takeIf { it.run.id == runId } ?: return@withContext noSnapshot()
            val paths = selected.map { it.path }
            val access = ProjectFileAccess(project.basePath)
            if (selected.isEmpty() || paths.distinct().size != selected.size ||
                selected.any { redo.files[it.path]?.diff(it.path) != it } ||
                activeRunsBySession.containsKey(sessionId) || project.isDisposed ||
                AgentPreferences(project).choice(AgentOperation.WRITE) == AgentChoice.DENY ||
                AgentPreferences(project).choice(AgentOperation.EDIT) == AgentChoice.DENY
            ) return@withContext noSnapshot()
            val token = UUID.randomUUID().toString()
            val writer = WriteTool(project, sessionId, HookManager(project), trackingId = token)
            val batch = try {
                selected.map { diff ->
                    val args = WriteTool.Args(diff.path, diff.afterText)
                    val plan = writer.prepareApproval(args)
                    require(plan.before == diff.beforeText && plan.parents?.missing.orEmpty().isEmpty() &&
                        access.matches(plan.path, redo.baseline.getValue(diff.path)))
                    args to plan
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withContext RollbackResult.Failure("Redo blocked. Recheck file contents, parent folders and permissions.")
            }
            if (redoBySession[sessionId] !== redo || batch.any { !access.unchanged(it.second) }) return@withContext noSnapshot()
            val trial = startSession(token)
            var complete = false
            try {
                for ((args, plan) in batch) {
                    if (redoBySession[sessionId] !== redo || activeRunsBySession.containsKey(sessionId) ||
                        writer.executeApproved(args, plan) !is WriteTool.Result.Success) break
                }
                val applied = activeRunsBySession[token]?.changes.orEmpty()
                if (applied.size != batch.size || applied.values.any { it.applied == null } ||
                    !(if (applied.size == redo.files.size) redoBySession.remove(sessionId, redo)
                      else redoBySession.replace(sessionId, redo,
                          redo.copy(files = redo.files - paths.toSet(), baseline = redo.baseline - paths.toSet())))) {
                    return@withContext RollbackResult.Failure("Redo interrupted. Check the selected files before retrying.")
                }
                for ((path, change) in applied) {
                    val retained = redo.run.changes[path]
                    redo.run.changes[path] = if (retained == null) change else change.copy(beforeText = retained.beforeText)
                }
                snapshotsByRunId[runId] = redo.run
                latestSnapshotRunIdBySession.putIfAbsent(sessionId, runId)
                complete = true
                RollbackResult.Success("Changes reapplied")
            } finally {
                finishRun(trial)
                try {
                    if (!complete) withContext(kotlinx.coroutines.NonCancellable) { rollbackRun(trial) }
                } finally {
                    releaseSession(token)
                }
            }
        }

    private suspend fun rollback(
        run: Run,
        paths: List<String>,
        expected: Map<String, RollbackDiffData>? = null,
        parts: Map<String, Set<Int>> = emptyMap(),
        keep: Boolean = false
    ): RollbackResult = withContext(Dispatchers.IO) {
        fun permitted(value: String): Boolean = runCatching {
            if (!com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project)) return@runCatching false
            val prefs = ee.carlrobert.codegpt.settings.agents.AgentPreferences(project)
            if (ee.carlrobert.codegpt.settings.agents.AgentOperation.entries.any {
                    it.mutates && prefs.choice(it) == ee.carlrobert.codegpt.settings.agents.AgentChoice.DENY
                }) return@runCatching false
            val path = java.nio.file.Path.of(value)
            val base = java.nio.file.Path.of(requireNotNull(project.basePath))
            ee.carlrobert.codegpt.agent.tools.SessionWriteScope.check(project, run.sessionId, path)
            val settings = project.service<ProxyAISettingsService>()
            !settings.isWritePathIgnored(path, base) && listOf("Write", "Edit").all {
                val result = settings.permissionFor(it, value, base.relativize(path).toString().replace('\\', '/'))
                result.name != "DENY" && (!settings.hasAllowRulesForTool(it) || result.name == "ALLOW")
            }
        }.getOrDefault(false)
        val changes = paths.associateWith { run.changes[it] ?: return@withContext noSnapshot() }
        if (changes.isEmpty()) return@withContext noSnapshot()
        if (expected != null && changes.any { (path, change) -> change.diff(path) != expected[path] }) {
            return@withContext RollbackResult.Failure("The selection changed. Open the preview again.")
        }
        val restores = changes.mapValues { (path, change) ->
            val indexes = parts[path] ?: return@mapValues change
            if (change.beforeText == null || change.interrupted || change.localChanges) return@withContext conflict(path)
            val excerpts = ee.carlrobert.codegpt.toolwindow.agent.ui.ChangeExcerpt
            val diff = change.diff(path)
            val target = (if (keep) excerpts.acceptedBaseline(diff, indexes) else excerpts.restore(diff, indexes))
                ?: return@withContext conflict(path)
            change.copy(beforeText = target)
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
            if (keep) {
                if (snapshotForSession(run.sessionId) !== run) return@onEdt noSnapshot()
                for ((path, change) in changes) {
                    if (run.changes[path] !== change || !permitted(path) || change.interrupted ||
                        !matches(access, files.getValue(path), change)) return@onEdt conflict(path)
                }
                for ((path, change) in changes) {
                    val baseline = restores.getValue(path)
                    if (path !in parts || baseline.beforeText == change.afterText) run.changes.remove(path, change)
                    else run.changes.replace(path, change, baseline)
                }
                redoBySession.remove(run.sessionId)
                if (run.changes.isEmpty()) {
                    snapshotsByRunId.remove(run.id, run)
                    latestSnapshotRunIdBySession.remove(run.sessionId, run.id)
                }
                return@onEdt RollbackResult.Success("Selected changes kept")
            }
            var result: RollbackResult = RollbackResult.Success("Rollback completed")
            WriteCommandAction.runWriteCommandAction(project) {
                val invalid = paths.firstOrNull { path ->
                    !permitted(path) || run.changes[path] !== changes.getValue(path) ||
                        !matches(access, files.getValue(path), changes.getValue(path))
                }
                if (invalid != null) {
                    result = conflict(invalid)
                    return@runWriteCommandAction
                }
                for ((path, change) in changes) {
                    val file = files.getValue(path)
                    if (!permitted(path) || !matches(access, file, change)) {
                        result = conflict(path)
                        break
                    }
                    val restored = runCatching {
                        val target = restores.getValue(path).beforeText
                        if (target == null) {
                            file.delete(this)
                        } else {
                            val manager = FileDocumentManager.getInstance()
                            val document = requireNotNull(manager.getDocument(file))
                            document.setText(target)
                            manager.saveDocument(document)
                        }
                    }.isSuccess
                    if (!restored) {
                        result = RollbackResult.Failure("Could not undo changes to $path")
                        break
                    }
                    val restoredText = restores.getValue(path).beforeText
                    if (restoredText != null && restoredText != change.beforeText) {
                        val current = runCatching {
                            access.revision(file.toNioPath(), requireNotNull(change.applied).charset).also {
                                check(FileDocumentManager.getInstance().getDocument(file)?.text == restoredText)
                            }
                        }.getOrNull()
                        run.changes.replace(path, change, change.copy(afterText = restoredText, applied = current,
                            interrupted = current == null))
                        if (current == null) {
                            result = conflict(path)
                            break
                        }
                    } else run.changes.remove(path, change)
                }
            }
            redoBySession.remove(run.sessionId)
            if (expected != null && result is RollbackResult.Success) {
                val revisions = runCatching {
                    changes.mapValues { (path, change) ->
                        access.revision(files.getValue(path).toNioPath(), requireNotNull(change.applied).charset)
                    }
                }.getOrNull()
                if (revisions != null) redoBySession[run.sessionId] = Redo(run, restores, revisions)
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
        RollbackResult.Failure("Cannot apply the review because the file changed or is unavailable: $path")

    private fun snapshotForSession(sessionId: String): Run? =
        latestSnapshotRunIdBySession[sessionId]?.let(snapshotsByRunId::get)

    private class Run(val id: String, val sessionId: String, val startedAt: Instant) {
        var completedAt = startedAt
        val changes = ConcurrentHashMap<String, Change>()

        fun snapshot(): RollbackSnapshot? {
            val files = changes.map { (path, change) ->
                FileChange(path, if (change.beforeText == null) ChangeKind.ADDED else ChangeKind.MODIFIED,
                    null, change.localChanges, change.interrupted)
            }.sortedBy { it.path }
            if (files.isEmpty()) return null
            return RollbackSnapshot(id, sessionId, "IntraPilot Agent run", startedAt, completedAt, files)
        }
    }

    private data class Change(
        val beforeText: String?,
        val afterText: String,
        val applied: ProjectFileAccess.Revision?,
        val localChanges: Boolean,
        val interrupted: Boolean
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
    val originalPath: String?,
    val localChanges: Boolean = false,
    val interrupted: Boolean = false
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
