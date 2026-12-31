package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.*

internal class ReviewInboxPanel(private val project: Project) : JPanel(BorderLayout(0, JBUI.scale(6))) {
    private val inbox get() = project.service<ReviewInboxService>()
    private val status = reviewText("", false).apply { isOpaque = false }
    private val list = JBList<ReviewRow>()
    private val timer = Timer(500) { render() }
    private var shown = emptyList<ReviewRow>()
    private val open = JButton("Open review").apply { addActionListener { list.selectedValue?.let { inbox.open(it) } } }
    private val again = JButton("Re-review").apply { addActionListener { list.selectedValue?.let { inbox.refresh(it.id) } } }
    private val approve = JButton("Approve...").apply { addActionListener { list.selectedValue?.let { inbox.open(it, "APPROVED") } } }
    private val request = JButton("Request changes...").apply { addActionListener { list.selectedValue?.let { inbox.open(it, "NEEDS_WORK") } } }

    init {
        border = JBUI.Borders.empty(8)
        list.emptyText.text = "No assigned pull requests"
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.addListSelectionListener { buttons() }
        list.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(event: java.awt.event.MouseEvent) {
                if (event.clickCount == 2 && open.isEnabled) open.doClick()
            }
        })
        add(JPanel(BorderLayout()).apply {
            add(JPanel(GridLayout(1, 3, 4, 0)).apply {
                add(JButton("Refresh").apply { addActionListener { inbox.refresh() } })
                add(JButton("Pause").apply { addActionListener { inbox.stop(); render() } })
                add(JButton("Settings").apply { addActionListener {
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, PrReviewConfigurable::class.java)
                } })
            }, BorderLayout.NORTH)
            add(status)
        }, BorderLayout.NORTH)
        add(JBScrollPane(list))
        add(JPanel(GridLayout(2, 2, 4, 4)).apply {
            add(open)
            add(again)
            add(approve)
            add(request)
        }, BorderLayout.SOUTH)
    }

    private fun buttons() {
        val row = list.selectedValue
        again.isEnabled = row != null && !inbox.busy
        open.isEnabled = again.isEnabled && row?.result != null
        approve.isEnabled = open.isEnabled && row?.mayVote == true
        request.isEnabled = approve.isEnabled
    }

    private fun render() {
        if (project.isDisposed) return
        if (status.text != inbox.message) status.text = inbox.message
        if (shown !== inbox.rows) {
            val id = list.selectedValue?.id
            shown = inbox.rows
            list.setListData(shown.sortedBy { it.group }.toTypedArray())
            if (shown.isNotEmpty()) list.selectedIndex = (0 until list.model.size)
                .firstOrNull { list.model.getElementAt(it).id == id } ?: 0
        }
        buttons()
    }

    override fun addNotify() {
        super.addNotify()
        render()
        timer.start()
    }

    override fun removeNotify() {
        timer.stop()
        super.removeNotify()
    }
}
