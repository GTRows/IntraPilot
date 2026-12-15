package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Font
import javax.swing.*
import javax.swing.text.DefaultHighlighter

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

private fun reviewText(value: String, writable: Boolean) = JTextArea(value).apply {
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
    project: Project, private val snapshot: PrSnapshot, private val report: ReviewReport,
    private val options: ReviewOptions, private val baseline: ReviewBaseline, private val canPost: Boolean
) : DialogWrapper(project) {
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

    private fun buildReviewPanel(): JComponent {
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
            labels.add("$state | " + issue.level.name + " | " + issue.anchor.label)
            val (patch, offset) = snapshot.patchFor(issue.anchor)
            val viewer = reviewText(patch, false).apply {
                font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
                lineWrap = false
                val end = patch.indexOf('\n', offset).let { if (it < 0) patch.length else it }
                val color = if (issue.anchor.added) JBColor(Color(194, 235, 199), Color(39, 89, 61))
                    else JBColor(Color(250, 204, 204), Color(107, 51, 51))
                highlighter.addHighlight(offset, end, DefaultHighlighter.DefaultHighlightPainter(color))
                caretPosition = offset
            }
            content.add(JPanel(BorderLayout()).apply {
                val dismiss = dismissControls.getValue(issue).apply {
                    addActionListener {
                        val previous = report.summary(snapshot, options, visible.filterNot { it in dismissed })
                        if (isSelected) {
                            dismissed.add(issue)
                            include.isSelected = false
                        } else {
                            dismissed.remove(issue)
                        }
                        include.isEnabled = !isSelected && canPost && options.inline && issue.postKey() !in baseline.sent
                        if (summary.text == previous) {
                            summary.text = report.summary(snapshot, options, visible.filterNot { it in dismissed })
                            summary.caretPosition = 0
                        } else {
                            includeSummary.isSelected = false
                        }
                    }
                }
                add(JPanel().apply { add(include); add(dismiss) }, BorderLayout.NORTH)
                add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(viewer), JBScrollPane(body)).apply {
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
        val list = JList(labels.toTypedArray()).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            addListSelectionListener { cards.show(content, selectedIndex.toString()) }
            selectedIndex = if (visible.isEmpty()) labels.lastIndex else 0
        }
        return JPanel(BorderLayout(8, 6)).apply {
            preferredSize = JBUI.size(920, 520)
            add(JLabel(if (canPost) "Edit drafts here. Confirm each post separately, summary last."
                else "Preview only. Posting requires a regular Agent tab and Bitbucket comment permission."), BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JBScrollPane(list), content).apply {
                dividerLocation = JBUI.scale(300)
            })
        }
    }

    fun drafts(): List<CommentDraft> = buildList {
        if (!canPost) return@buildList
        for ((issue, field) in fields) {
            if (field.first.isSelected && issue !in dismissed) add(CommentDraft(issue.postKey(), issue.anchor, field.second.text))
        }
        if (includeSummary.isSelected) add(CommentDraft(summaryKey, null, summary.text))
    }

    override fun doValidate(): ValidationInfo? =
        if (drafts().any { it.text.isBlank() || it.text.length > 8000 })
            ValidationInfo("Each selected comment must contain 1 to 8000 characters.") else null
}
