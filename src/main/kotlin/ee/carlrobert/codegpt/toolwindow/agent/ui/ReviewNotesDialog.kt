package ee.carlrobert.codegpt.toolwindow.agent.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.*

internal data class ReviewNote(val path: String, val change: ChangeExcerpt, val note: String = "")

internal fun reviewDraft(notes: List<ReviewNote>): String? {
    if (notes.size !in 1..20 || notes.any { it.note.isBlank() || it.note.length > 2000 }) return null
    val result = StringBuilder()
    for (item in notes) {
        val section = ChangeExcerpt.draft(item.path, listOf(item.change), item.note) ?: return null
        if (result.length + section.length + 1 > 24000) return null
        result.appendLine(section)
    }
    return result.toString()
}

internal class ReviewNotesDialog(project: Project, private val rows: List<ReviewNote>) : DialogWrapper(project) {
    private val notes = linkedMapOf<Int, String>()
    private val files = JComboBox(rows.map { "${it.path} ${it.change.heading}" }.toTypedArray())
    private val patch = JTextArea().apply { isEditable = false }
    private val comment = JTextArea(3, 40).apply { lineWrap = true }
    private val preview = JTextArea().apply { isEditable = false }
    private var updating = false

    init {
        title = "Review notes"
        setOKButtonText("Add reviewed notes to draft")
        init()
        files.addActionListener { refresh() }
        comment.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = update()
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = update()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = update()
            private fun update() {
                if (updating) return
                if (comment.text.isBlank()) notes.remove(files.selectedIndex)
                else notes[files.selectedIndex] = comment.text
                updatePreview()
            }
        })
        refresh()
    }

    fun selected() = notes.map { (i, note) -> rows[i].copy(note = note) }

    private fun refresh() {
        val i = files.selectedIndex
        if (i !in rows.indices) return
        updating = true
        patch.text = rows[i].change.patch
        patch.caretPosition = 0
        comment.text = notes[i].orEmpty()
        updating = false
        updatePreview()
    }

    private fun updatePreview() {
        val text = reviewDraft(selected())
        isOKActionEnabled = text != null
        preview.text = text ?: "Add up to 20 notes. Maximum 2,000 characters per note and 24,000 total."
        preview.caretPosition = 0
    }

    override fun createCenterPanel(): JComponent {
        val left = JPanel(BorderLayout()).apply {
            add(files, BorderLayout.NORTH)
            add(JScrollPane(patch))
            add(JScrollPane(comment), BorderLayout.SOUTH)
        }
        return JPanel(BorderLayout()).apply {
            preferredSize = JBUI.size(920, 500)
            add(JLabel("Choose a hunk and type a note. Clear to remove. Up to 100 hunks from 16 current files. Draft preview on right."), BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, JScrollPane(preview)).apply { dividerLocation = 450 })
        }
    }
}