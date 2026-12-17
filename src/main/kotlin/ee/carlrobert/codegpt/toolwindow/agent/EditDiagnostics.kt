package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerEx
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import ee.carlrobert.codegpt.agent.rollback.RollbackDiffData
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision
import ee.carlrobert.codegpt.settings.agents.*
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CancellationException

internal fun feedbackPath(
    project: Project, path: String, operation: AgentOperation = AgentOperation.READ, historical: Boolean = false
): Path? {
    if (project.isDisposed || !TrustedProjects.isProjectTrusted(project) ||
        AgentPreferences(project).choice(operation) != AgentChoice.ALLOW) return null
    val root = project.basePath ?: return null
    val file = try {
        val access = ProjectFileAccess(root)
        if (historical) access.resolveHistorical(path) else access.resolve(path)
    } catch (_: IllegalArgumentException) {
        return null
    } catch (_: java.io.IOException) {
        return null
    }
    val settings = project.service<ProxyAISettingsService>()
    val relative = Path.of(root).relativize(file).joinToString("/")
    val full = file.toString().replace('\\', '/')
    if (settings.isPathIgnored(relative) || settings.isPathIgnored(full)) return null
    val decision = settings.permissionFor(operation.tool, relative, full)
    if (decision == Decision.ASK || decision == Decision.DENY ||
        settings.hasAllowRulesForTool(operation.tool) && decision != Decision.ALLOW) return null
    return file
}

internal data class EditorProblem(val line: Int, val message: String)

internal fun introducedErrors(before: List<EditorProblem>, after: List<EditorProblem>): List<EditorProblem> {
    val counts = before.groupingBy { it.message }.eachCount().toMutableMap()
    return after.filter {
        val remaining = counts.getOrDefault(it.message, 0)
        if (remaining > 0) counts[it.message] = remaining - 1
        remaining == 0
    }
}

@Service(Service.Level.PROJECT)
internal class EditDiagnostics {
    private val snapshots = linkedMapOf<Pair<Path, String>, List<String>>()

    @Synchronized private fun remember(path: Path, text: String, entries: List<EditorProblem>?) {
        val key = path to digest(text)
        snapshots.remove(key)
        if (entries != null) snapshots[key] = entries.map { digest(it.message) }
        while (snapshots.size > 64) snapshots.remove(snapshots.keys.first())
    }

    @Synchronized private fun prior(path: Path, text: String) =
        snapshots[path to digest(text)]?.map { EditorProblem(0, it) }

    companion object {
        private fun digest(value: String) = java.util.Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

        fun capture(project: Project, path: Path, document: Document, before: String) {
            try {
                if (feedbackPath(project, path.toString(), AgentOperation.DIAGNOSTICS) != path ||
                    feedbackPath(project, path.toString()) != path) return
                val entries = runReadAction { errors(project, document, before) }
                project.service<EditDiagnostics>().remember(path, before, entries)
            } catch (stop: ProcessCanceledException) {
                throw stop
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                // Optional analysis cannot block an otherwise valid mutation.
            }
        }

        private fun errors(project: Project, document: Document, expected: String): List<EditorProblem>? {
            if (DumbService.isDumb(project) || document.text != expected) return null
            val manager = PsiDocumentManager.getInstance(project)
            if (!manager.isCommitted(document)) return null
            val psi = manager.getPsiFile(document) ?: return null
            val daemon = DaemonCodeAnalyzerEx.getInstanceEx(project)
            if (!daemon.isHighlightingAvailable(psi) || !daemon.isErrorAnalyzingFinished(psi)) return null
            val entries = mutableListOf<EditorProblem>()
            val complete = DaemonCodeAnalyzerEx.processHighlights(document, project, HighlightSeverity.ERROR,
                0, document.textLength) { info ->
                val message = info.description?.trim()
                if (info.severity == HighlightSeverity.ERROR && !message.isNullOrEmpty()) {
                    val line = document.getLineNumber(info.startOffset.coerceIn(0, document.textLength)) + 1
                    entries.add(EditorProblem(line, message.take(400)))
                }
                entries.size <= 200
            }
            return entries.takeIf { complete }
        }

        fun compare(project: Project, changes: List<RollbackDiffData>): String = buildString {
            appendLine("New IDE errors by message count. Moved messages are treated as existing.")
            if (changes.isEmpty()) appendLine("No completed change set in this tab.")
            for (change in changes.take(16)) {
                val file = feedbackPath(project, change.path, AgentOperation.DIAGNOSTICS)
                if (file == null || feedbackPath(project, change.path) != file) {
                    appendLine("Excluded or unavailable file.")
                    continue
                }
                val before = project.service<EditDiagnostics>().prior(file, change.beforeText)
                val after = runReadAction {
                    val vf = LocalFileSystem.getInstance().findFileByNioFile(file) ?: return@runReadAction null
                    val document = FileDocumentManager.getInstance().getCachedDocument(vf) ?: return@runReadAction null
                    errors(project, document, change.afterText)
                }
                appendLine(Path.of(requireNotNull(project.basePath)).relativize(file))
                if (before == null || after == null) {
                    appendLine("  Unverified. Requires matching, analyzed editor revisions before and after the change.")
                    continue
                }
                val current = after.map { EditorProblem(it.line, digest(it.message)) }
                val added = introducedErrors(before, current)
                if (added.isEmpty()) appendLine("  No additional error messages.")
                for (issue in added.take(20)) {
                    appendLine("  Line " + issue.line + " | " + after[current.indexOf(issue)].message)
                }
                if (added.size > 20) appendLine("  Only the first 20 additional errors are shown.")
            }
            if (changes.size > 16) appendLine("Only the first 16 files were checked.")
        }
    }
}
