// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui

import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.icons.AllIcons
import com.intellij.ide.actions.OpenFileAction
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.agent.rollback.*
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.DiffViewAction
import ee.carlrobert.codegpt.toolwindow.agent.ui.renderer.ChangeColors
import ee.carlrobert.codegpt.toolwindow.agent.ui.renderer.diffBadgeText
import ee.carlrobert.codegpt.toolwindow.agent.ui.renderer.drawCenteredText
import ee.carlrobert.codegpt.toolwindow.agent.ui.renderer.lineDiffStats
import ee.carlrobert.codegpt.ui.IconActionButton
import ee.carlrobert.codegpt.ui.components.LeftEllipsisLabel
import ee.carlrobert.codegpt.util.coroutines.DisposableCoroutineScope
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*

class RollbackPanel(
    private val project: Project,
    private val sessionId: String,
    private val onAttach: ((String) -> Unit)? = null,
    private val onRollbackComplete: () -> Unit
) : BorderLayoutPanel(), Disposable {
    private val rollbackService = RollbackService.getInstance(project)
    private val actionLinksPanel = JPanel(ee.carlrobert.codegpt.ui.WrapLayout(FlowLayout.LEADING, 6, 2))
    private var compact = false
    private var displayed = emptyList<FileChange>()
    internal var onReview: ((String, Boolean) -> Unit)? = null
    private var reviewed = emptyList<RollbackDiffData>()
    private val timeLabel = JBLabel()
    private val changesPanel = JPanel()
    private val scrollPane = JScrollPane(changesPanel)
    private val titleLabel = ActionLink("Changes") { setExpanded(!scrollPane.isVisible) }
    private val rollbackAllLink = createRollbackAllLink()
    private val keepAllLink = createKeepAllLink()
    private var diffStatsCache = emptyMap<String, Triple<Int, Int, Int>>()
    private var lastSnapshotRunId: String? = null
    private var refreshJob: Job? = null
    private var excerptJob: Job? = null
    private val backgroundScope = DisposableCoroutineScope(Dispatchers.IO)

    init {
        setupUI()
    }

    private fun setupUI() {
        isVisible = false
        rollbackAllLink.isVisible = false
        keepAllLink.isVisible = false

        val headerPanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply {
            isOpaque = false
            add(titleLabel.apply {
                font = font.deriveFont(java.awt.Font.BOLD)
            })
            add(timeLabel.apply {
                foreground = JBUI.CurrentTheme.Label.disabledForeground()
            })
        }

        val topPanel = BorderLayoutPanel().apply {
            addToTop(headerPanel)
            actionLinksPanel.apply {
                isOpaque = false
                if (onAttach != null) {
                    add(ActionLink("Review notes") { attachNotes() })
                }
                add(keepAllLink)
                add(rollbackAllLink)
            }
            addToCenter(actionLinksPanel)
            border = JBUI.Borders.empty(6, 0)
        }

        changesPanel.apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent?) {
                    revalidate()
                    repaint()
                }
            })
        }

        scrollPane.apply {
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED
            border = null
            viewportBorder = null
            viewport.isOpaque = false
            isOpaque = false
        }

        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                val next = width in 1 until JBUI.scale(520)
                if (next == compact) return
                compact = next
                timeLabel.isVisible = !compact
                if (displayed.isNotEmpty()) rebuildRows(displayed)
            }
        })
        addToTop(topPanel)
        addToCenter(scrollPane)
        border = JBUI.Borders.compound(
            JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
            JBUI.Borders.empty(0, 0, 8, 0)
        )

        setExpanded(true)
        refreshOperations()
    }

    private fun setExpanded(expanded: Boolean) {
        scrollPane.isVisible = expanded
        actionLinksPanel.isVisible = expanded
        titleLabel.icon = UIManager.getIcon(if (expanded) "Tree.expandedIcon" else "Tree.collapsedIcon")
        titleLabel.toolTipText = CodeGPTBundle.get(
            if (expanded) "toolwindow.chat.editor.action.collapse" else "toolwindow.chat.editor.action.expand"
        )
        revalidate()
        repaint()
    }

    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

    fun refreshOperations() {
        refreshOperationsAsync()
    }

    private fun refreshOperationsAsync() {
        refreshJob?.cancel()
        refreshJob = backgroundScope.launch {
            val snapshot = rollbackService.getSnapshot(sessionId)
            val diffs = snapshot?.let { rollbackService.getRunDiffs(it.runId) }.orEmpty()
                .filter { ensureActive(); rollbackService.isDisplayable(it.path) }
            val stats = diffs.associate { it.path to lineDiffStats(it.beforeText, it.afterText) }
            val changes = snapshot?.changes.orEmpty().filter { it.path in stats }
            withContext(Dispatchers.EDT) {
                if (project.isDisposed || snapshot?.runId != rollbackService.getSnapshot(sessionId)?.runId) return@withContext
                reviewed = diffs
                diffStatsCache = stats
                refreshOperationsUI(changes, snapshot?.completedAt, snapshot?.runId)
            }
        }
    }

    private fun refreshOperationsUI(
        changes: List<FileChange>,
        completedAt: Instant?,
        snapshotRunId: String?
    ) {
        displayed = changes
        lastSnapshotRunId = snapshotRunId
        isVisible = changes.isNotEmpty()
        if (changes.isEmpty()) {
            titleLabel.text = "Changes"
            timeLabel.text = ""
            changesPanel.removeAll()
            rollbackAllLink.isVisible = false
            keepAllLink.isVisible = false
            revalidate()
            repaint()
            return
        }

        val timeText = completedAt?.let { formatTime(it) } ?: ""
        titleLabel.text = "Changes (${changes.size})"
        timeLabel.text = if (timeText.isNotBlank()) "• $timeText" else ""

        rebuildRows(changes)
        rollbackAllLink.isVisible = true
        keepAllLink.isVisible = true
    }

    private fun rebuildRows(changes: List<FileChange>) {
        changesPanel.removeAll()
        changes.forEachIndexed { index, change ->
            if (index > 0) changesPanel.add(Box.createVerticalStrut(4))
            changesPanel.add(createChangeRow(change))
        }
        updateScrollPaneSizing()

        revalidate()
        repaint()
    }

    private fun handleRollback(keep: Boolean = false) {
        val id = lastSnapshotRunId ?: return
        onReview?.let { it(id, keep); return }
        val selection = reviewed
        backgroundScope.launch {
            val result = if (keep) rollbackService.keepSelection(sessionId, id, selection)
                else rollbackService.rollbackSelection(id, selection)

            withContext(Dispatchers.EDT) {
                when (result) {
                    is RollbackResult.Success -> {
                        refreshOperations()
                        onRollbackComplete()
                    }

                    is RollbackResult.Failure -> {
                        Messages.showErrorDialog(project, result.message, "Rollback Failed")
                    }
                }
            }
        }
    }

    private fun createChangeRow(change: FileChange): JComponent {
        val leftFixed = JPanel(GridBagLayout()).apply {
            isOpaque = false
        }
        run {
            val gbc = GridBagConstraints().apply {
                gridx = 0
                gridy = 0
                anchor = GridBagConstraints.CENTER
                insets = Insets(0, 0, 0, 6)
            }
            leftFixed.add(changeLabel(change), gbc)
            gbc.gridx = 1
            gbc.insets = Insets(0, 0, 0, 0)
            if (compact) {
                gbc.weightx = 1.0
                gbc.fill = GridBagConstraints.HORIZONTAL
            }
            leftFixed.add(fileNameComponent(change).apply {
                minimumSize = Dimension(0, preferredSize.height)
                toolTipText = change.path
            }, gbc)
            if (change.localChanges || change.interrupted) {
                if (compact) {
                    gbc.gridx = 1
                    gbc.gridy = 1
                } else gbc.gridx = 2
                gbc.insets = Insets(0, 6, 0, 0)
                leftFixed.add(JBLabel(if (change.interrupted) "Mixed changes" else "Prior changes").apply {
                    toolTipText = if (change.interrupted)
                        "The file changed between Agent edits. Automatic undo is blocked."
                    else "IntelliJ reported local changes before the first Agent edit. Undo preserves that starting text."
                }, gbc)
            }
        }

        val actions = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            isOpaque = false
        }
        if (onAttach != null) {
            actions.add(ActionLink("Ask") { attachChange(change.path) }.apply {
                toolTipText = "Select changed lines and add a note to the draft"
            })
        }
        openDiffAction(change).let { actions.add(it) }
        actions.add(rollbackAction(change))

        val description = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(filePathLabel(change), BorderLayout.CENTER)
        }

        val stats = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            isOpaque = false
        }
        addDiffStats(change, stats)

        val rightFixed = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            isOpaque = false
            add(stats)
            add(actions)
        }

        val row = JPanel(BorderLayout(8, 0)).apply {
            isOpaque = true
            background = JBUI.CurrentTheme.List.background(false, false)
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 1),
                JBUI.Borders.empty(4, 8)
            )

            if (compact) {
                add(leftFixed, BorderLayout.NORTH)
                add(description, BorderLayout.CENTER)
                add(BorderLayoutPanel().apply {
                    isOpaque = false
                    if (stats.componentCount > 0) addToTop(stats)
                    addToCenter(actions)
                }, BorderLayout.SOUTH)
            } else {
                add(leftFixed, BorderLayout.WEST)
                add(description, BorderLayout.CENTER)
                add(rightFixed, BorderLayout.EAST)
            }

            alignmentX = LEFT_ALIGNMENT
        }

        description.minimumSize = Dimension(0, description.minimumSize.height)
        description.maximumSize = Dimension(Int.MAX_VALUE, description.maximumSize.height)
        description.preferredSize = Dimension(0, description.preferredSize.height)

        row.minimumSize = Dimension(0, row.minimumSize.height)
        row.maximumSize = Dimension(Int.MAX_VALUE, row.preferredSize.height)
        row.preferredSize = Dimension(0, row.preferredSize.height)

        return row
    }

    private fun changeLabel(change: FileChange): JComponent {
        val (text, color) = when (change.kind) {
            ChangeKind.ADDED -> "+" to ChangeColors.inserted
            ChangeKind.DELETED -> "-" to ChangeColors.deleted
            ChangeKind.MODIFIED -> "~" to ChangeColors.modified
            ChangeKind.MOVED -> "~" to ChangeColors.modified
        }
        return object : JComponent() {
            init {
                isOpaque = false
                foreground = color
                font = JBUI.Fonts.smallFont()
                val metrics = getFontMetrics(font)
                val symbolWidth = listOf("+", "-", "~").maxOf { metrics.stringWidth(it) }
                val size = Dimension(
                    symbolWidth + JBUI.scale(4),
                    metrics.height + JBUI.scale(2)
                )
                preferredSize = size
                minimumSize = size
                maximumSize = size
            }

            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.color = foreground
                    g2.font = font
                    drawCenteredText(g2, text, width, height)
                } finally {
                    g2.dispose()
                }
            }
        }
    }

    private fun fileNameComponent(change: FileChange): JComponent {
        val display = displayFileName(change.path)
        val file = LocalFileSystem.getInstance().findFileByPath(change.path)
        return if (file != null && change.kind != ChangeKind.DELETED) {
            ActionLink(display) {
                OpenFileAction.openFile(file, project)
            }.apply {
                font = JBUI.Fonts.label().asBold()
            }
        } else {
            JBLabel(display).apply {
                font = JBUI.Fonts.label().asBold()
            }
        }
    }

    private fun filePathLabel(change: FileChange): JBLabel {
        val display = displayPath(change.path, change)
        return LeftEllipsisLabel(display).apply {
            foreground = JBUI.CurrentTheme.Label.disabledForeground()
            font = JBUI.Fonts.smallFont()
        }
    }

    private fun openDiffAction(change: FileChange): JComponent {
        return IconActionButton(
            object : AnAction("Open Diff", "Open diff view", AllIcons.Actions.Diff) {
                override fun actionPerformed(e: AnActionEvent) {
                    openDiffForPath(change.path)
                }
            },
            "OPEN_DIFF"
        )
    }

    private fun rollbackAction(change: FileChange): JComponent {
        return IconActionButton(
            object : AnAction("Rollback File", "Rollback this file", AllIcons.Actions.Undo) {
                override fun actionPerformed(e: AnActionEvent) {
                    rollbackFile(change.path)
                }
            },
            "ROLLBACK_FILE"
        )
    }

    private fun displayPath(path: String, change: FileChange): String {
        val originalPath = change.originalPath?.let { toRelativePath(it) }
        val truncatedPath = truncatePath(toRelativePath(path))
        val truncatedOriginal = originalPath?.let { truncatePath(it) }

        return if (change.kind == ChangeKind.MOVED && originalPath != null) {
            "$truncatedPath (renamed from $truncatedOriginal)"
        } else {
            truncatedPath
        }
    }

    private fun toRelativePath(path: String): String {
        val base = project.basePath?.replace("\\", "/")
        val normalized = path.replace("\\", "/")
        return if (base != null && normalized.startsWith(base)) {
            normalized.removePrefix(base).trimStart('/')
        } else {
            normalized
        }
    }

    private fun truncatePath(path: String, maxLength: Int = 80): String {
        return if (path.length > maxLength) {
            "..." + path.takeLast(maxLength)
        } else {
            path
        }
    }

    private fun displayFileName(path: String): String {
        val normalized = path.replace("\\", "/")
        return normalized.substringAfterLast('/')
    }

    private fun addDiffStats(change: FileChange, container: JPanel) {
        val stats = diffStatsCache[change.path] ?: return
        val (ins, del, mod) = stats
        val texts = diffBadgeText(ins, del, mod)
        container.add(colorLabel(texts.inserted, ChangeColors.inserted))
        container.add(colorLabel(texts.deleted, ChangeColors.deleted))
        container.add(colorLabel(texts.changed, ChangeColors.modified))
    }

    private fun colorLabel(text: String, color: JBColor): JBLabel =
        JBLabel(text).apply {
            foreground = color
            font = JBUI.Fonts.smallFont()
        }

    private fun formatTime(instant: Instant): String {
        val formatter = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())
        return "Last run at ${formatter.format(instant)}"
    }

    private fun updateScrollPaneSizing() {
        val maxVisibleItems = if (compact) 2 else 5
        val componentList = changesPanel.components.toList()
        var visibleRows = 0
        var height = 0
        componentList.forEach { component ->
            if (visibleRows >= maxVisibleItems) return@forEach
            height += component.preferredSize.height
            if (component is JComponent && component !is Box.Filler) {
                visibleRows += 1
            }
        }
        if (height == 0) {
            scrollPane.preferredSize = Dimension(0, 0)
            return
        }
        scrollPane.preferredSize = Dimension(0, height)
        scrollPane.maximumSize = Dimension(Int.MAX_VALUE, height)
    }

    private fun createRollbackAllLink(): JComponent {
        return ActionLink(CodeGPTBundle.get("ui.agent.rollbackAll")) { handleRollback() }
    }

    private fun createKeepAllLink(): JComponent {
        return ActionLink("Review and keep") { handleRollback(keep = true) }
    }

    private fun rollbackFile(path: String) {
        val id = lastSnapshotRunId ?: return
        val selection = reviewed.filter { it.path == path }
        backgroundScope.launch {
            val result = rollbackService.rollbackSelection(id, selection)
            withContext(Dispatchers.EDT) {
                when (result) {
                    is RollbackResult.Success -> {
                        refreshOperations()
                        onRollbackComplete()
                    }

                    is RollbackResult.Failure -> {
                        Messages.showErrorDialog(project, result.message, "Rollback Failed")
                    }
                }
            }
        }
    }

    private fun attachNotes() {
        val attach = onAttach ?: return
        val id = lastSnapshotRunId ?: return
        val base = project.basePath?.replace('\\', '/')?.trimEnd('/') ?: return
        fun active() = !project.isDisposed && id == lastSnapshotRunId &&
            com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project)
        if (!active() || excerptJob?.isActive == true) return
        excerptJob = backgroundScope.launch {
            val snapshot = rollbackService.getSnapshot(sessionId)?.takeIf { it.runId == id } ?: return@launch
            val originals = linkedMapOf<String, RollbackDiffData>()
            val rows = mutableListOf<ReviewNote>()
            var size = 0
            for (file in snapshot.changes.take(16)) {
                ensureActive()
                if (file.interrupted || !file.path.startsWith("$base/")) continue
                val diff = rollbackService.currentForPrompt(sessionId, id, file.path) ?: continue
                if (size + diff.beforeText.length + diff.afterText.length > 1_000_000) break
                val relative = file.path.removePrefix("$base/")
                originals[relative] = diff
                size += diff.beforeText.length + diff.afterText.length
                try {
                    for (part in ChangeExcerpt.split(diff)) {
                        if (rows.size >= 100) break
                        rows += ReviewNote(relative, part)
                    }
                } catch (_: com.intellij.diff.comparison.DiffTooBigException) {
                    continue
                }
            }
            val selected = withContext(Dispatchers.EDT) {
                if (!active()) return@withContext null
                if (rows.isEmpty()) {
                    Messages.showInfoMessage(project, "No current, readable changes available.", "Review notes")
                    return@withContext null
                }
                val dialog = ReviewNotesDialog(project, rows)
                if (dialog.showAndGet()) dialog.selected() else null
            } ?: return@launch
            val draft = reviewDraft(selected) ?: return@launch
            val valid = selected.map { it.path }.distinct().all {
                val diff = originals.getValue(it)
                rollbackService.currentForPrompt(sessionId, id, diff.path) == diff
            }
            withContext(Dispatchers.EDT) {
                if (!active()) return@withContext
                if (valid) attach(draft)
                else Messages.showWarningDialog(project, "A selected file changed or is no longer readable. Nothing added.", "Review notes")
            }
        }
    }

    private fun attachChange(path: String) {
        val attach = onAttach ?: return
        val runId = lastSnapshotRunId ?: return
        val base = project.basePath?.replace('\\', '/')?.trimEnd('/') ?: return
        if (!path.startsWith("$base/") || excerptJob?.isActive == true) return
        excerptJob = backgroundScope.launch {
            val diff = rollbackService.currentForPrompt(sessionId, runId, path)
            val excerpts = try {
                diff?.let { ChangeExcerpt.split(it) }.orEmpty()
            } catch (_: com.intellij.diff.comparison.DiffTooBigException) {
                emptyList()
            }
            val draft = withContext(Dispatchers.EDT) {
                if (project.isDisposed || runId != lastSnapshotRunId) return@withContext null
                if (diff == null || excerpts.isEmpty()) {
                    Messages.showWarningDialog(project,
                        if (diff == null) "The file changed or is no longer available for reading."
                        else "No selectable changes. Use Open Diff for large files.",
                        "Add Changes to Prompt")
                    return@withContext null
                }
                val dialog = ChangeExcerptDialog(project, path.removePrefix("$base/"), excerpts)
                if (dialog.showAndGet()) dialog.draft() else null
            } ?: return@launch
            val current = rollbackService.currentForPrompt(sessionId, runId, path)
            withContext(Dispatchers.EDT) {
                if (project.isDisposed) return@withContext
                if (current != null && current == diff && runId == lastSnapshotRunId) attach(draft)
                else Messages.showWarningDialog(project, "The file changed or is no longer available. Nothing was added.", "Add Changes to Prompt")
            }
        }
    }

    private fun openDiffForPath(path: String) {
        val runId = lastSnapshotRunId ?: return
        backgroundScope.launch {
            if (!rollbackService.isDisplayable(path)) return@launch
            val diffData = rollbackService.getDiffData(sessionId, path) ?: return@launch
            withContext(Dispatchers.EDT) {
                if (!project.isDisposed && runId == lastSnapshotRunId) openDiff(diffData)
            }
        }
    }

    private fun openDiff(diffData: RollbackDiffData) {
        DiffViewAction.showDiff(
            diffData.path, diffData.beforeText, diffData.afterText,
            "Agent change: ${displayFileName(diffData.path)}", project
        )
    }

    override fun dispose() {
        backgroundScope.dispose()
        diffStatsCache = emptyMap()
    }
}
