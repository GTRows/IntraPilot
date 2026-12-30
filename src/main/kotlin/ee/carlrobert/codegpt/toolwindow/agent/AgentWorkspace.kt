package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.editor.SelectionModel
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.toolwindow.ui.WelcomeActionButton
import ee.carlrobert.codegpt.ui.PilotIcon
import ee.carlrobert.codegpt.ui.components.TokenUsageCounterPanel
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagDetails
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagManager
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagManagerListener
import java.awt.*
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.*

internal fun readingColumn(body: JComponent): JPanel = object : JPanel(null) {
    init { add(body) }
    override fun getPreferredSize() = body.preferredSize
    override fun doLayout() {
        val column = minOf(width, JBUI.scale(840))
        body.setBounds((width - column) / 2, 0, column, height)
    }
}

private fun label(key: String) = CodeGPTBundle.get("ui.layout.$key")

internal fun welcomeView(insert: (String) -> Unit): JComponent {
    val choices = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
    }
    fun caption(text: String, size: Int, bold: Boolean) {
        choices.add(JBLabel(text).apply {
            alignmentX = Component.CENTER_ALIGNMENT
            font = font.deriveFont(if (bold) Font.BOLD else Font.PLAIN, font.size2D + size)
            if (!bold) foreground = UIUtil.getContextHelpForeground()
        })
    }
    choices.add(JBLabel(PilotIcon.AGENT).apply {
        alignmentX = Component.CENTER_ALIGNMENT
        border = JBUI.Borders.emptyBottom(12)
    })
    caption(CodeGPTBundle.get("ui.agent.start"), 6, true)
    choices.add(Box.createVerticalStrut(JBUI.scale(6)))
    caption(label("hint"), 0, false)
    choices.add(Box.createVerticalStrut(JBUI.scale(20)))
    for ((key, symbol) in listOf("explain" to PilotIcon.FOLDER, "review" to PilotIcon.SEARCH, "test" to PilotIcon.RUN)) {
        choices.add(WelcomeActionButton(label(key), symbol).apply {
            toolTipText = label("$key.draft")
            addActionListener { insert(label("$key.draft")) }
        })
        choices.add(Box.createVerticalStrut(JBUI.scale(6)))
    }
    val canvas = JPanel(GridBagLayout()).apply {
        name = "agent.welcome"
        add(choices)
    }
    return JBScrollPane(canvas).apply {
        border = null
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
    }
}

internal fun sessionDetails(
    project: Project, session: AgentSession, tags: TagManager, activity: BorderLayoutPanel,
    usage: TokenUsageCounterPanel, inspect: () -> Unit, tasks: (JComponent) -> Unit, owner: Disposable
): JComponent {
    val rows = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    fun row(item: JComponent) {
        item.alignmentX = Component.LEFT_ALIGNMENT
        rows.add(item)
    }
    fun section(key: String, symbol: PilotIcon) {
        row(JBLabel(label(key), symbol, SwingConstants.LEADING).apply {
            font = font.deriveFont(Font.BOLD)
            iconTextGap = JBUI.scale(7)
            border = JBUI.Borders.empty(20, 0, 8, 0)
        })
    }
    fun secondary(text: String) = JBLabel(text).apply {
        foreground = UIUtil.getContextHelpForeground()
        minimumSize = Dimension(0, preferredSize.height)
        border = JBUI.Borders.empty(0, 0, 6, 0)
    }
    section("workspace", PilotIcon.FOLDER)
    row(secondary(project.name).apply {
        putClientProperty("html.disable", true)
        toolTipText = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(project.name)
    })
    row(secondary(session.mode.name.lowercase().replaceFirstChar { it.uppercase() }))
    section("activity", PilotIcon.TASKS)
    val placeholder = secondary(label("noActivity"))
    row(placeholder)
    val holder = BorderLayoutPanel()
    row(holder)
    row(ActionLink(label("tasks")) { tasks(it.source as JComponent) })
    fun syncActivity() { placeholder.isVisible = activity.components.none { it.isVisible } }
    val observer = object : ComponentAdapter() {
        override fun componentShown(e: ComponentEvent) = syncActivity()
        override fun componentHidden(e: ComponentEvent) = syncActivity()
    }
    activity.components.forEach { it.addComponentListener(observer) }
    syncActivity()
    section("context", PilotIcon.CATEGORY)
    val context = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    row(context)
    row(ActionLink(label("inspect")) { inspect() })
    var listening = true
    fun syncContext() = runInEdt {
        if (project.isDisposed || !listening) return@runInEdt
        context.removeAll()
        val included = tags.getEffectiveTags().filter { it.selected }
        if (included.isEmpty()) context.add(secondary(label("noContext")))
        for (tag in included) {
            context.add(secondary(tag.name).apply {
                putClientProperty("html.disable", true)
                toolTipText = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(tag.name)
                icon = tag.icon
            })
        }
        context.revalidate()
        context.repaint()
    }
    val listener = object : TagManagerListener {
        override fun onTagAdded(tag: TagDetails) { syncContext() }
        override fun onTagUpdated(tag: TagDetails) { syncContext() }
        override fun onTagRemoved(tag: TagDetails) { syncContext() }
        override fun onTagSelectionChanged(tag: TagDetails, selectionModel: SelectionModel) { syncContext() }
    }
    tags.addListener(listener)
    Disposer.register(owner, Disposable {
        listening = false
        tags.removeListener(listener)
    })
    syncContext()
    section("usage", PilotIcon.HISTORY)
    val counter = secondary(usage.text.takeIf { usage.hasReportedUsage() } ?: label("noUsage"))
    row(counter)
    usage.addPropertyChangeListener("text") { counter.text = usage.text }
    rows.border = JBUI.Borders.empty(0, 16, 20, 12)
    val content = object : JPanel(), Scrollable {
        init {
            layout = BorderLayout()
            add(rows, BorderLayout.NORTH)
        }
        override fun getPreferredScrollableViewportSize() = preferredSize
        override fun getScrollableUnitIncrement(rect: Rectangle, orientation: Int, direction: Int) = JBUI.scale(18)
        override fun getScrollableBlockIncrement(rect: Rectangle, orientation: Int, direction: Int) = rect.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }
    return JBScrollPane(content).apply {
        name = "agent.details"
        border = JBUI.Borders.customLine(JBColor.border(), 0, 1, 0, 0)
        putClientProperty("activityHost", holder)
    }
}
