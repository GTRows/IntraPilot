// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.diff.DiffManager
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.agent.AgentRunMode
import ee.carlrobert.codegpt.agent.AgentService
import ee.carlrobert.codegpt.agent.rollback.*
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.agent.tools.SessionWriteScope
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.DiffViewAction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.awt.BorderLayout
import java.nio.file.Path
import javax.swing.*

internal data class TimelineDelta(
    val turn: Int, val runId: String, val file: FileChange, val diff: RollbackDiffData, val relative: String
)

internal data class TimelineReview(
    val changes: List<TimelineDelta>,
    val blocked: Set<String>,
    val skipped: Int
) {
    fun reversible(change: TimelineDelta) = change in changes && change.diff.path !in blocked &&
        changes.count { it.diff.path == change.diff.path } == 1 && !change.file.localChanges &&
        !change.file.interrupted && change.file.kind in setOf(ChangeKind.MODIFIED, ChangeKind.ADDED)
}

internal class AgentSessionTimelineHistoricalRollbackSupport(
    private val project: Project, private val session: AgentSession
) {
    private val ledger = RollbackService.getInstance(project)
    private val id get() = session.sessionId

    fun idle(): Boolean {
        if (project.isDisposed || !TrustedProjects.isProjectTrusted(project) || project.basePath == null ||
            session.mode != AgentRunMode.BUILD) return false
        val service = project.service<AgentService>()
        return !service.isSessionRunning(id) && service.getPendingMessages(id).isEmpty()
    }

    private fun permitted(path: Path, op: AgentOperation): Boolean {
        val settings = project.service<ProxyAISettingsService>()
        val root = Path.of(requireNotNull(project.basePath))
        if (settings.isWritePathIgnored(path, root) || AgentPreferences(project).choice(op) == AgentChoice.DENY)
            return false
        val rule = settings.permissionFor(op.tool, path.toString(), root.relativize(path).joinToString("/"))
        return rule != Decision.DENY && (!settings.hasAllowRulesForTool(op.tool) || rule == Decision.ALLOW)
    }

    private suspend fun current(delta: TimelineDelta): Boolean {
        val access = ProjectFileAccess(project.basePath)
        val path = access.resolve(delta.file.path)
        SessionWriteScope.check(project, id, path)
        if (!permitted(path, AgentOperation.EDIT) || !permitted(path, AgentOperation.WRITE)) return false
        val vf = LocalFileSystem.getInstance().findFileByNioFile(path) ?: return false
        val disk = access.revision(path, ProjectFileAccess.fileCharset(project, vf))
        if (!disk.exists || ProjectFileAccess.normalizeText(access.decode(disk.bytes, disk.charset))
                .removePrefix("\uFEFF") != delta.diff.afterText.removePrefix("\uFEFF")) return false
        return readAction {
            val doc = FileDocumentManager.getInstance().getCachedDocument(vf)
            vf.isValid && (doc == null || doc.text == delta.diff.afterText)
        }
    }

    suspend fun review(turns: Map<Int, String>, restore: Boolean): TimelineReview {
        val entries = mutableListOf<TimelineDelta>()
        val blocked = mutableSetOf<String>()
        var skipped = 0
        val root = Path.of(requireNotNull(project.basePath))
        val access = ProjectFileAccess(project.basePath)
        var chars = 0
        for ((turn, runId) in turns) {
            currentCoroutineContext().ensureActive()
            val snapshot = ledger.getRunSnapshot(runId)?.takeIf { it.sessionId == id } ?: continue
            val changes = snapshot.changes.associateBy { it.path }
            for (diff in ledger.getRunDiffs(runId)) {
                currentCoroutineContext().ensureActive()
                val file = changes[diff.path]
                val path = runCatching { access.resolve(diff.path) }.getOrNull()
                if (file == null || path == null || file.interrupted || !permitted(path, AgentOperation.READ) ||
                    entries.size >= 24 || chars + diff.beforeText.length + diff.afterText.length > 2_000_000) {
                    blocked += diff.path
                    skipped++
                    continue
                }
                val delta = TimelineDelta(turn, runId, file, diff, root.relativize(path).joinToString("/"))
                entries += delta
                chars += diff.beforeText.length + diff.afterText.length
                if (restore && !runCatching { current(delta) }.getOrDefault(false)) blocked += diff.path
            }
        }
        currentCoroutineContext().ensureActive()
        return TimelineReview(entries, blocked, skipped)
    }

    suspend fun apply(selected: List<TimelineDelta>, turns: Map<Int, String>): Boolean {
        if (!idle()) return false
        if (selected.isEmpty()) return true
        val fresh = review(turns, true)
        if (selected.any { !fresh.reversible(it) }) return false
        val groups = selected.groupBy { it.runId }
        for ((run, changes) in groups.entries.reversed()) {
            currentCoroutineContext().ensureActive()
            if (!idle() || ledger.getRunSnapshot(run)?.sessionId != id) return false
            if (ledger.rollbackSelection(run, changes.map { it.diff }) !is RollbackResult.Success) return false
        }
        return true
    }

    fun show(review: TimelineReview, messages: String?, heading: String): List<TimelineDelta>? {
        val boxes = linkedMapOf<TimelineDelta, JCheckBox>()
        val rewind = messages != null
        val dialog = object : DialogWrapper(project) {
            init {
                title = heading
                setOKButtonText(if (rewind) "Rewind messages and undo checked files" else "Close")
                init()
            }
            override fun createCenterPanel(): JComponent {
                val tabs = JTabbedPane()
                if (messages != null) tabs.addTab("Conversation", JScrollPane(JTextArea(messages).apply {
                    isEditable = false
                    caretPosition = 0
                    lineWrap = true
                    wrapStyleWord = true
                }))
                val viewer = DiffManager.getInstance().createRequestPanel(project, disposable, null)
                val choices = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
                fun display(change: TimelineDelta) {
                    val diff = change.diff
                    viewer.setRequest(DiffViewAction.snapshotRequest(project, diff.path,
                        if (rewind) diff.afterText else diff.beforeText,
                        if (rewind) diff.beforeText else diff.afterText, change.relative,
                        if (rewind) "Recorded result" else "Before turn", if (rewind) "Restore" else "After turn"))
                }
                for (change in review.changes) {
                    val label = "Turn ${change.turn} - ${change.relative}"
                    val row = JPanel(BorderLayout())
                    if (rewind) {
                        val box = JCheckBox().apply {
                            isEnabled = review.reversible(change)
                            addActionListener { display(change) }
                        }
                        boxes[change] = box
                        row.add(box, BorderLayout.WEST)
                    }
                    val action = when {
                        !rewind -> ""
                        !review.reversible(change) -> " (compare only)"
                        change.file.kind == ChangeKind.ADDED -> " (delete new file)"
                        else -> " (restore)"
                    }
                    row.add(JButton(label + action).apply { addActionListener { display(change) } })
                    row.maximumSize = row.preferredSize
                    choices.add(row)
                }
                review.changes.firstOrNull()?.let(::display)
                tabs.addTab("Recorded changes (${review.changes.size})",
                    JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JScrollPane(choices), viewer.component).apply {
                        dividerLocation = 320
                    })
                return JPanel(BorderLayout()).apply {
                    preferredSize = JBUI.size(960, 570)
                    add(JLabel("Recorded changes only. ${review.skipped} omitted. Missing snapshots cannot be reconstructed."), BorderLayout.NORTH)
                    add(tabs)
                    if (rewind) add(JLabel("Unchecked files stay unchanged. Conflicts, local edits and repeated paths are compare only."), BorderLayout.SOUTH)
                }
            }
        }
        return if (dialog.showAndGet()) boxes.filterValues { it.isEnabled && it.isSelected }.keys.toList() else null
    }
}
