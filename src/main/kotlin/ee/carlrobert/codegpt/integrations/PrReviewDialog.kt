package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.EditorTextField
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ScrollType
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.*

internal class ReviewConfirmation(project: Project, heading: String, private val text: String) : DialogWrapper(project) {
    init {
        title = heading
        setOKButtonText("Accept")
        setCancelButtonText("Reject")
        init()
    }
    override fun createCenterPanel() = JBScrollPane(reviewText(text, false)).apply {
        preferredSize = JBUI.size(610, 300)
    }
}

internal fun reviewText(value: String, writable: Boolean) = JTextArea(value).apply {
    lineWrap = true
    wrapStyleWord = true
    isEditable = writable
    border = JBUI.Borders.empty(8)
    caretPosition = 0
}

internal data class CommentDraft(val key: String, val line: ChangeLine?, val text: String)

internal fun Issue.postKey() = prior.ifBlank { key }

internal fun PrSnapshot.patchFor(anchor: ChangeLine): Pair<String, Int> {
    val part = patch.parts.first { anchor in it.lines.values }
    val id = part.lines.entries.first { it.value == anchor }.key
    return part.patch to ("\n" + part.patch).indexOf("\n[$id] ").also { require(it >= 0) }
}

internal class PrReviewDialog(
    private val reviewProject: Project, private val snapshot: PrSnapshot, private val report: ReviewReport,
    private val options: ReviewOptions, private val baseline: ReviewBaseline, private val canPost: Boolean,
    private val save: SaveAnnotation? = null
) : DialogWrapper(reviewProject) {
    var buildDraft: String? = null
        private set
    private var strength: EvidenceStrength? = null
    private fun matches(issue: Issue) = strength == null || strength == issue.strength
    private val files = snapshot.patch.readingOrder()
    private val visible = report.findings.filter { it.level.name in options.levels }
    private val summaryKey = fingerprint("summary\n" + snapshot.head + "\n" + snapshot.target)
    private val summary = reviewText(report.summary(snapshot, options, visible), true)
    private val includeSummary = JBCheckBox("Include final summary", options.summary && canPost && summaryKey !in baseline.sent)
    private val fields = visible.associateWith { issue ->
        val allowed = options.inline && canPost && issue.postKey() !in baseline.sent
        JBCheckBox("Include inline comment", allowed).apply { isEnabled = allowed } to
            reviewText(issue.render(options.commentFormat), true)
    }
    private val dismissed = mutableSetOf<Issue>()
    private val details = reviewText(buildString {
        appendLine("Current head: " + snapshot.head)
        if (baseline.head.isNotBlank()) appendLine("Previous head: " + baseline.head)
        appendLine("Findings: " + visible.size + " shown of " + report.findings.size)
        report.notes.forEach { appendLine(it) }
        report.fixed.forEach { (key, reason) ->
            appendLine("Likely resolved: " + baseline.issues.find { it.key == key }?.title + "\n" + reason)
        }
        report.unresolved.forEach { appendLine("Not verified: " + it.path + ":" + it.line + " " + it.title) }
        appendLine("\nLocal context files")
        report.files.forEach { appendLine(it) }
    }, false)

    internal val dismissControls = visible.associateWith { JBCheckBox("Dismiss finding") }
    internal val reviewPanel by lazy { buildReviewPanel() }

    init {
        title = "Bitbucket PR #" + snapshot.number + " | " + snapshot.scope
        setOKButtonText(if (canPost) "Preview selected comments" else "Close")
        setCancelButtonText("Cancel")
        includeSummary.isEnabled = includeSummary.isSelected
        init()
    }

    override fun createCenterPanel(): JComponent = reviewPanel

    private fun buildReviewPanel(): JComponent = JTabbedPane().apply {
        addTab("Findings and posts", findingsPanel())
        addTab("Reading order | " + files.count { it.attention.isNotEmpty() } + " for human review",
            readingGuide(files, baseline, save))
        addTab("Acceptance (" + report.criteria.size + ")", acceptanceGuide(snapshot, report.criteria))
    }

    private fun updateSummary(previous: String) {
        if (summary.text == previous) {
            summary.text = currentSummary()
            summary.caretPosition = 0
        } else includeSummary.isSelected = false
    }

    private fun currentSummary() = report.summary(snapshot, options, visible.filter { it !in dismissed && matches(it) })

    private fun changedLine(issue: Issue): EditorTextField {
        val (patch, offset) = snapshot.patchFor(issue.anchor)
        val document = EditorFactory.getInstance().createDocument(patch.replace('\r', ' '))
        return EditorTextField(document, reviewProject, FileTypes.PLAIN_TEXT, true, false).apply {
            addSettingsProvider { editor ->
                editor.setVerticalScrollbarVisible(true)
                editor.setHorizontalScrollbarVisible(true)
                editor.caretModel.moveToOffset(offset)
                editor.selectionModel.setSelection(offset, patch.indexOf('\n', offset).let {
                    if (it < 0) patch.length else it
                })
                editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            }
        }
    }

    private fun findingsPanel(): JComponent {
        val viewers = mutableListOf<JPanel>()
        val list = JList<String>().apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
        var selected = emptyList<Int>()
        fun step(delta: Int) {
            if (selected.isEmpty()) return
            val current = list.selectedIndex
            val next = if (current in selected.indices) Math.floorMod(current + delta, selected.size)
                else if (delta > 0) 0 else selected.lastIndex
            list.selectedIndex = next
            list.ensureIndexIsVisible(next)
        }
        val cards = java.awt.CardLayout()
        val content = JPanel(cards)
        val labels = mutableListOf<String>()
        visible.forEachIndexed { index, issue ->
            val (include, body) = fields.getValue(issue)
            val state = when {
                issue.postKey() in baseline.sent -> "Sent or pending"
                issue.prior.isNotBlank() || baseline.issues.any { it.key == issue.key } -> "Still open"
                else -> "New"
            }
            labels.add("$state | " + issue.level.name + " | " + issue.strength.label + " | " + issue.anchor.label)
            val viewer = JPanel(BorderLayout())
            viewers.add(viewer)
            content.add(JPanel(BorderLayout()).apply {
                val dismiss = dismissControls.getValue(issue).apply {
                    addActionListener {
                        val previous = currentSummary()
                        if (isSelected) {
                            dismissed.add(issue)
                            include.isSelected = false
                        } else {
                            dismissed.remove(issue)
                        }
                        include.isEnabled = !isSelected && canPost && options.inline && issue.postKey() !in baseline.sent
                        updateSummary(previous)
                    }
                }
                add(JPanel(BorderLayout()).apply {
                    add(JLabel("Evidence: " + issue.strength.label + " | Rule: " + (issue.rule ?: "General review")),
                        BorderLayout.NORTH)
                    add(JPanel().apply {
                        add(include)
                        add(dismiss)
                        add(JButton("Open Build draft").apply {
                            toolTipText = "Close this preview without posting and open an editable draft."
                            addActionListener {
                                buildDraft = issue.fixDraft(snapshot)
                                close(CANCEL_EXIT_CODE)
                            }
                        })
                    })
                }, BorderLayout.NORTH)
                add(JSplitPane(JSplitPane.VERTICAL_SPLIT, viewer, JBScrollPane(body)).apply {
                    resizeWeight = 0.5
                    dividerLocation = JBUI.scale(230)
                })
            }, index.toString())
        }
        labels.add("Coverage and previous findings")
        content.add(JBScrollPane(details), visible.size.toString())
        labels.add("Final summary")
        content.add(JPanel(BorderLayout()).apply {
            add(includeSummary, BorderLayout.NORTH)
            add(JBScrollPane(summary))
        }, labels.lastIndex.toString())
        var currentViewer: JPanel? = null
        list.addListSelectionListener {
            if (it.valueIsAdjusting || list.selectedIndex < 0) return@addListSelectionListener
            val index = selected.getOrNull(list.selectedIndex) ?: (visible.size + list.selectedIndex - selected.size)
            currentViewer?.removeAll()
            currentViewer = viewers.getOrNull(index)?.apply { add(changedLine(visible[index])) }
            cards.show(content, index.toString())
            content.revalidate()
            content.repaint()
        }
        fun refresh() {
            list.clearSelection()
            selected = visible.indices.filter { matches(visible[it]) }
            list.setListData((selected.map { labels[it] } + labels.takeLast(2)).toTypedArray())
            list.selectedIndex = if (selected.isEmpty()) 1 else 0
        }
        refresh()
        val controls = JPanel().apply {
            add(JComboBox((listOf("All evidence") + EvidenceStrength.entries.map { it.label }).toTypedArray()).apply {
                addActionListener {
                    val previous = currentSummary()
                    strength = EvidenceStrength.entries.getOrNull(selectedIndex - 1)
                    updateSummary(previous)
                    refresh()
                }
            })
            add(JButton("Previous finding").apply { addActionListener { step(-1) } })
            add(JButton("Next finding").apply { addActionListener { step(1) } })
        }
        return JPanel(BorderLayout(8, 6)).apply {
            preferredSize = JBUI.size(920, 520)
            add(JLabel(if (canPost) "Only visible, selected comments will be previewed. Confirm every post separately."
                else "Preview only. Posting requires a regular Agent tab and Bitbucket comment permission."), BorderLayout.NORTH)
            add(controls, BorderLayout.SOUTH)
            add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JBScrollPane(list), content).apply {
                dividerLocation = JBUI.scale(300)
            })
        }
    }

    fun drafts(): List<CommentDraft> = buildList {
        if (!canPost || buildDraft != null) return@buildList
        for ((issue, field) in fields) {
            if (field.first.isSelected && matches(issue) && issue !in dismissed) add(CommentDraft(issue.postKey(), issue.anchor, field.second.text))
        }
        if (includeSummary.isSelected) add(CommentDraft(summaryKey, null, summary.text))
    }

    override fun doValidate(): ValidationInfo? =
        if (drafts().any { it.text.isBlank() || it.text.length > 8000 })
            ValidationInfo("Each selected comment must contain 1 to 8000 characters.") else null
}
