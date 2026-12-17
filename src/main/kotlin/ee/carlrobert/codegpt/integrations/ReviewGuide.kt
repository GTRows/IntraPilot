package ee.carlrobert.codegpt.integrations

import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.CardLayout
import javax.swing.*

internal typealias SaveAnnotation = (ReviewFile, Boolean, String, Boolean) -> ReviewAnnotation?

internal fun acceptanceGuide(snapshot: PrSnapshot, criteria: List<RequirementEvidence>): JComponent {
    if (criteria.isEmpty()) return JBScrollPane(reviewText(
        "No acceptance items detected. Use Markdown task lines (- [ ] item) in the PR description or specification, " +
            "or a numbered list under Acceptance criteria.", false))
    val rows = JList(criteria.mapIndexed { index, item ->
        "${index + 1}. ${item.status} | ${item.requirement}"
    }.toTypedArray())
    val evidence = reviewText("", false)
    val diff = reviewText("", false).apply { lineWrap = false }
    rows.selectionMode = ListSelectionModel.SINGLE_SELECTION
    rows.addListSelectionListener {
        val item = criteria.getOrNull(rows.selectedIndex) ?: return@addListSelectionListener
        evidence.text = item.requirement + "\n" + item.status + " | " +
            item.anchor?.label.orEmpty() + "\n" + item.reason
        evidence.caretPosition = 0
        val excerpt = item.anchor?.let(snapshot::patchFor)
        diff.text = excerpt?.first.orEmpty()
        val start = excerpt?.second ?: 0
        diff.select(start, diff.text.indexOf('\n', start).let { end -> if (end < 0) diff.text.length else end })
    }
    rows.selectedIndex = 0
    return JPanel(BorderLayout()).apply {
        add(JLabel("Model assessments for this revision. Select an item to inspect its changed line."), BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(rows),
            JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(evidence), JBScrollPane(diff)).apply {
                dividerLocation = JBUI.scale(110)
            }).apply { dividerLocation = JBUI.scale(140) })
    }
}

internal fun readingGuide(
    files: List<ReviewFile>, baseline: ReviewBaseline, save: SaveAnnotation?
): JComponent {
    val rows = DefaultListModel<String>()
    val list = JList(rows).apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
    val layout = CardLayout()
    val cards = JPanel(layout)
    files.forEachIndexed { index, file ->
        var previous = baseline.annotations.singleOrNull { it.fileKey == file.key }
        rows.addElement(file.label(previous))
        val read = JBCheckBox("Read", previous?.readVersion == file.version)
        val note = reviewText(previous?.note.orEmpty(), true)
        var stale = previous?.let { it.note.isNotBlank() && it.noteVersion != file.version } == true
        val state = JLabel(if (stale) "Stale note from a different file revision" else "Personal note (local only)")
        val commit = JButton("Save locally").apply {
            addActionListener {
                if (note.text.length > 1000) {
                    state.text = "Limit the note to 1,000 characters."
                    return@addActionListener
                }
                val changed = note.text.trim() != previous?.note.orEmpty()
                val stored = save?.invoke(file, read.isSelected, note.text, changed)
                if (stored == null) {
                    state.text = "Review no longer active"
                    return@addActionListener
                }
                previous = stored
                if (changed) stale = false
                rows.set(index, file.label(stored))
                state.text = if (stale) "Read state saved. Note still stale." else "Saved locally"
            }
        }
        val editor = JPanel(BorderLayout()).apply {
            add(JPanel().apply { add(read); add(state); add(commit) }, BorderLayout.NORTH)
            add(JBScrollPane(note))
        }
        val text = reviewText(file.parts.joinToString("\n") { it.patch }, false).apply { lineWrap = false }
        cards.add(JPanel(BorderLayout()).apply {
            add(JLabel("Inferred by filename | " + file.attention.joinToString(" | ").ifBlank { "Check behavior and tests" }),
                BorderLayout.NORTH)
            add(if (save == null) JBScrollPane(text) else
                JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(text), editor).apply {
                    resizeWeight = 0.75
                    dividerLocation = JBUI.scale(300)
                })
        }, index.toString())
    }
    list.addListSelectionListener { layout.show(cards, list.selectedIndex.toString()) }
    if (files.isNotEmpty()) list.selectedIndex = 0
    return JPanel(BorderLayout()).apply {
        add(JLabel("Grouped by shared filename stem, then entry, behavior and tests. " +
            if (save == null) "Temporary review." else "Save read marks and notes explicitly."), BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JBScrollPane(list), cards).apply {
            dividerLocation = JBUI.scale(365)
        })
    }
}
