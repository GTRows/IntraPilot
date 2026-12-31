package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.ui.PilotIcon
import ee.carlrobert.codegpt.agent.AgentService
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.integrations.GitWorktrees
import ee.carlrobert.codegpt.integrations.LocalWorkflows
import ee.carlrobert.codegpt.integrations.TerminalJobs
import ee.carlrobert.codegpt.integrations.TerminalMonitor
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.nio.file.Path
import javax.swing.*
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import ee.carlrobert.codegpt.toolwindow.agent.ui.RunEntry

internal class TaskCenter(private val owner: Project, private val scope: CoroutineScope) : DialogWrapper(owner) {
    internal data class Assignment(val root: String, val name: String, val goal: String)
    companion object {
        internal fun taskTree(title: String, nodes: List<Node>): DefaultMutableTreeNode {
            val root = DefaultMutableTreeNode(title)
            val branches = mutableMapOf<String, DefaultMutableTreeNode>()
            val unique = nodes.filter { it.group == "Agents" && it.id.isNotEmpty() }
                .groupBy { it.id }.mapNotNull { (id, rows) -> rows.singleOrNull()?.let { id to DefaultMutableTreeNode(it) } }.toMap()
            for (item in nodes) {
                val child = unique[item.id]?.takeIf { it.userObject === item } ?: DefaultMutableTreeNode(item)
                val parent = item.parent?.let(unique::get)?.takeIf { !it.isNodeAncestor(child) }
                val branch = parent ?: branches.getOrPut(item.group) {
                    DefaultMutableTreeNode(item.group).also(root::add)
                }
                branch.add(child)
            }
            return root
        }

        internal fun parse(input: String): List<Assignment> {
            val tasks = input.lines().filter(String::isNotBlank).map {
                val parts = it.split('|', limit = 3).map(String::trim)
                require(parts.size == 3 && parts[0].isNotBlank() && GitWorktrees.valid(parts[1]) && parts[2].length in 1..4000)
                Assignment(parts[0], parts[1], parts[2])
            }
            require(tasks.size in 1..3 && tasks.distinctBy { it.root to it.name.lowercase() }.size == tasks.size)
            return tasks
        }
    }

    private data class Row(val project: Project, val panel: AgentToolWindowTabPanel, val title: String,
                           val running: Boolean, val details: String) {
        override fun toString() = title
    }
    private val list = JBList<Row>().apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int,
                                                      selected: Boolean, focus: Boolean): java.awt.Component {
                super.getListCellRendererComponent(list, value, index, selected, focus)
                icon = if ((value as? Row)?.running == true) PilotIcon.RUN else PilotIcon.CHAT
                border = JBUI.Borders.empty(9, 10)
                return this
            }
        }
    }
    private val heading = JLabel().apply {
        font = font.deriveFont(java.awt.Font.BOLD, font.size2D + 2f)
        border = JBUI.Borders.empty(6, 8)
        icon = PilotIcon.AGENT
        putClientProperty("html.disable", true)
    }
    private val summary = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = UIManager.getFont("Label.font")
        border = JBUI.Borders.empty(12)
    }
    internal data class Node(
        val label: String, val id: String = "", val job: Boolean = false,
        val parent: String? = null, val group: String = "Plan", val active: Boolean = false
    ) {
        override fun toString() = label
    }

    private val tree = JTree(DefaultTreeModel(DefaultMutableTreeNode())).apply {
        isRootVisible = true
        showsRootHandles = true
        accessibleContext.accessibleName = "Task progress"
    }
    private val treePane = JBScrollPane(tree)
    private var shown = emptyList<Node>()
    private var shownPanel: AgentToolWindowTabPanel? = null
    private var shownTitle = ""

    private fun updateTree(row: Row?) {
        val panel = row?.panel
        val nodes = buildList {
            if (panel == null) return@buildList
            if (panel.awaitingReview()) add(Node("Open chat to answer the pending request", group = "Approval"))
            val queue = row.project.service<AgentService>().getPendingMessages(panel.getSessionId())
            if (queue.isNotEmpty()) add(Node(queue.size.toString() + " queued messages", group = "Queue"))
            panel.taskItems().forEach { add(Node(it.status.name.lowercase() + "  " + it.content.take(180))) }
            val model = panel.childTasks()
            model?.items?.filterIsInstance<RunEntry.TaskEntry>()?.forEach {
                add(Node(it.status.label + "  " + it.args?.description.orEmpty().take(120), it.id,
                    parent = it.parentId, group = "Agents", active = it.status.isActive))
            }
            row.project.getServiceIfCreated(TerminalJobs::class.java)?.list(panel.getSessionId())?.forEach {
                add(Node(it.toString(), it.id, true, group = "Commands", active = it.worker.isActive))
            }
        }
        tree.isVisible = row != null
        treePane.isVisible = tree.isVisible
        val title = row?.title.orEmpty()
        if (nodes == shown && panel === shownPanel && title == shownTitle) return
        shownTitle = title
        val selected = selectedNode().takeIf { panel === shownPanel }
        shown = nodes
        shownPanel = panel
        val collapsed = (0 until tree.rowCount).mapNotNull { index ->
            tree.getPathForRow(index)?.takeIf { tree.isCollapsed(it) && !tree.model.isLeaf(it.lastPathComponent) }
                ?.lastPathComponent?.toString()
        }.toSet()
        tree.model = DefaultTreeModel(taskTree(title, nodes))
        var index = 0
        while (index < tree.rowCount) {
            val item = (tree.getPathForRow(index).lastPathComponent as DefaultMutableTreeNode).userObject
            if (item.toString() !in collapsed) tree.expandRow(index)
            if (selected != null && item is Node && (item == selected ||
                    selected.id.isNotEmpty() && selected.group == item.group && selected.id == item.id)) {
                tree.setSelectionRow(index)
            }
            index++
        }
    }

    private fun selectedNode() = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Node

    private val draft = JBTextArea(4, 30).apply { lineWrap = true; wrapStyleWord = true }
    private val status = JLabel("Press Enter on a task to open its chat or command monitor.")
    private val stopSelected = JButton("Stop selected")
    private val stopRun = JButton("Stop run", PilotIcon.STOP)
    private val send = JButton("Send", PilotIcon.SEND)
    private var refreshing = false

    private fun updateActions() {
        val row = list.selectedValue
        stopRun.isEnabled = row?.running == true
        stopSelected.isEnabled = row != null && row.panel === shownPanel &&
            selectedNode()?.let { it.active && it.id.isNotEmpty() } == true
        send.isEnabled = row != null && !row.panel.getAgentSession().scheduled && draft.text.isNotBlank()
    }

    private val launch = JButton("New worktree tasks", PilotIcon.NEW)
    private val timer = Timer(1000) { refresh() }

    init {
        title = "Task center"
        setOKButtonText("Close")
        setModal(false)
        init()
        list.addListSelectionListener { if (!refreshing && !it.valueIsAdjusting) details() }
        tree.addTreeSelectionListener { updateActions() }
        draft.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = updateActions()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = updateActions()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = updateActions()
        })
        launch.addActionListener { newTasks() }
        tree.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(event: java.awt.event.MouseEvent) {
                if (event.clickCount == 2 && SwingUtilities.isLeftMouseButton(event) &&
                    tree.getPathForLocation(event.x, event.y) != null && selectedNode() != null) openSelection()
            }
        })
        tree.registerKeyboardAction({ openSelection() }, KeyStroke.getKeyStroke("ENTER"), JComponent.WHEN_FOCUSED)
        refresh()
        timer.start()
    }

    private fun trusted(project: Project) = !project.isDisposed && TrustedProjects.isProjectTrusted(project)
    private fun details() {
        heading.text = list.selectedValue?.panel?.getAgentSession()?.displayName?.ifBlank { "New task" } ?: "Select a task"
        val row = list.selectedValue
        updateTree(row)
        updateActions()
        val body = if (row == null) "No open tasks" else row.panel.taskProgress() + "\n" + row.details
        if (body != summary.text) { summary.text = body; summary.caretPosition = 0 }
    }
    private fun projects(): List<Project> {
        if (!trusted(owner)) return emptyList()
        val home = Path.of(owner.basePath ?: return listOf(owner)).resolve(".intrapilot/worktrees")
        return listOf(owner) + ProjectManager.getInstance().openProjects.filter {
            it !== owner && trusted(it) && it.basePath?.let { path -> Path.of(path).startsWith(home) } == true
        }
    }
    private fun refresh() {
        val selected = list.selectedValue?.panel
        val rows = projects().flatMap { project ->
            val manager = project.getServiceIfCreated(AgentToolWindowContentManager::class.java)
            manager?.taskPanels().orEmpty().map { panel ->
                val session = panel.getAgentSession()
                val agent = project.service<AgentService>()
                val running = agent.isSessionRunning(session.sessionId)
                val pending = agent.getPendingMessages(session.sessionId).size
                val jobs = project.getServiceIfCreated(TerminalJobs::class.java)?.list(session.sessionId).orEmpty()
                val title = session.displayName.ifBlank { "New task" }
                val state = when {
                    panel.awaitingReview() -> "Review"
                    running -> "Running"
                    jobs.any { it.worker.isActive } -> "Background"
                    pending > 0 -> "Queued"
                    else -> "Idle"
                }
                Row(project, panel, "$state   " + project.name + " / $title", running,
                    listOfNotNull(project.name + "    /    " + session.mode + "    /    $state    /    $pending queued",
                        session.taskGoal?.takeIf { it.isNotBlank() }?.let { "Goal\n$it" },
                        session.verification.takeIf { it.isNotBlank() },
                        jobs.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "Background commands\n"),
                        session.compactReason.takeUnless { it == "No compaction in this tab." },
                        "Workspace\n" + project.basePath).joinToString("\n\n"))
            }
        }
        if (rows != (0 until list.model.size).map { list.model.getElementAt(it) }) {
            refreshing = true
            try {
                list.setListData(rows.toTypedArray())
                list.selectedIndex = rows.indexOfFirst { it.panel === selected }.takeIf { it >= 0 }
                    ?: if (selected == null && draft.text.isBlank() && rows.isNotEmpty()) 0 else -1
            } finally {
                refreshing = false
            }
        }
        details()
    }
    private fun active(action: (Row) -> Unit) {
        val row = list.selectedValue ?: return
        if (row.project in projects() && row.panel in row.project.service<AgentToolWindowContentManager>().taskPanels()) action(row)
    }

    private fun openSelection() = active { row ->
        row.project.service<AgentToolWindowContentManager>().focusTask(row.panel)
        if (selectedNode()?.job == true) TerminalMonitor(row.project, row.panel.getSessionId()).show()
    }

    override fun createCenterPanel(): JComponent {
        val right = JPanel(BorderLayout(0, 8))
        right.add(heading, BorderLayout.NORTH)
        right.add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(summary), treePane).apply {
            resizeWeight = 0.45
            dividerLocation = JBUI.scale(125)
        })
        right.add(JPanel(BorderLayout()).apply {
            add(JLabel("Follow-up for the selected chat"), BorderLayout.NORTH)
            add(JBScrollPane(draft))
            add(JPanel(FlowLayout(FlowLayout.TRAILING)).apply {
                add(JButton("Open", PilotIcon.WINDOW).apply { addActionListener { openSelection() } })
                add(JButton("Commands", PilotIcon.RUN).apply { addActionListener { active {
                    TerminalMonitor(it.project, it.panel.getSessionId()).show()
                } } })
                add(stopSelected.apply { addActionListener { active { row ->
                    val node = selectedNode()
                    if (row.panel === shownPanel && node != null && node.active && node.id.isNotEmpty()) {
                        if (node.job) row.project.getServiceIfCreated(TerminalJobs::class.java)
                            ?.find(row.panel.getSessionId(), node.id)?.worker?.cancel()
                        else row.panel.childTasks()?.stop(node.id)
                    } else status.text = "Select a running agent or command first."
                } } })
                add(stopRun.apply { addActionListener { active {
                    if (it.running) it.project.service<AgentService>().cancelCurrentRun(it.panel.getSessionId())
                } } })
                add(send.apply { addActionListener { active {
                    val message = draft.text.trim()
                    if (message.isNotEmpty() && !it.panel.getAgentSession().scheduled && JOptionPane.showConfirmDialog(
                            this, "Send to " + it.title + "?", "Follow-up", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
                        val target = it
                        active { current ->
                            if (current.panel === target.panel) {
                                current.panel.submitMessage(MessageWithContext(message))
                                draft.text = ""
                            }
                        }
                    }
                } } })
            }, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
        return JPanel(BorderLayout(8, 8)).apply {
            preferredSize = JBUI.size(880, 520)
            add(JPanel(BorderLayout()).apply {
                add(JLabel("Open chats and worktrees", PilotIcon.TASKS, SwingConstants.LEADING))
                add(launch, BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JBScrollPane(list), right).apply {
                resizeWeight = 0.35
                dividerLocation = JBUI.scale(300)
            })
            add(status, BorderLayout.SOUTH)
        }
    }

    private fun newTasks() {
        fun enabled() = trusted(owner) && service<LocalWorkflows>().forProject(owner).let { it.worktrees && it.isolated }
        if (!enabled() || !ee.carlrobert.codegpt.ui.textarea.GitFeatureAvailability.isAvailable) {
            status.text = "Enable Git worktrees and independent tasks in IntraPilot Workflows."
            return
        }
        val input = JBTextArea(6, 55)
        val form = JPanel(BorderLayout(4, 8)).apply {
            add(JLabel("Up to three lines, each with repository root | new name | task"), BorderLayout.NORTH)
            add(JBScrollPane(input))
            add(JLabel("Each task runs separately in an opened project with its own permissions."), BorderLayout.SOUTH)
        }
        if (JOptionPane.showConfirmDialog(launch, form, "Independent tasks", JOptionPane.OK_CANCEL_OPTION) !=
            JOptionPane.OK_OPTION) return
        val tasks = runCatching { parse(input.text) }.getOrNull()
        if (tasks == null) {
            status.text = "Use distinct names. Example   . | tests | Add unit tests"
            return
        }
        launch.isEnabled = false
        scope.launch(Dispatchers.EDT) {
            var submitted = 0
            try {
                val trees = GitWorktrees(owner)
                val roots = withContext(Dispatchers.IO) { trees.roots() }
                require(tasks.all { it.root in roots })
                for (task in tasks) {
                    status.text = "Preparing " + task.name
                    val result = withContext(Dispatchers.IO) {
                        trees.request("worktree_create", task.root, task.name, ::enabled) { _, preview ->
                            withContext(Dispatchers.EDT) {
                                val text = JBTextArea(preview + "\n\nOpen this copy and submit the task to its configured model?\n" +
                                    task.goal, 15, 60).apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
                                JOptionPane.showConfirmDialog(launch, JBScrollPane(text), "Review independent task",
                                    JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION
                            }
                        }
                    }
                    if (!result.startsWith("Created ")) break
                    val path = trees.target(task.root, task.name)
                    check(enabled())
                    val copy = withContext(Dispatchers.IO) { com.intellij.ide.impl.ProjectUtil.openOrImport(path, null, true) }
                    requireNotNull(copy)
                    check(copy !== owner && copy.basePath?.let { Path.of(it) } == path && trusted(copy) && enabled())
                    val window = requireNotNull(com.intellij.openapi.wm.ToolWindowManager.getInstance(copy).getToolWindow("ProxyAI"))
                    window.show()
                    val manager = copy.service<AgentToolWindowContentManager>()
                    val panel = manager.createNewAgentTab()
                    manager.focusTask(panel)
                    manager.updateTitle(panel.getAgentSession(), task.name, true)
                    check(trusted(copy) && enabled() && withContext(Dispatchers.IO) { task.name in trees.copies(task.root) })
                    panel.submitMessage(MessageWithContext(task.goal))
                    submitted++
                }
                status.text = "Submitted $submitted of " + tasks.size + ". Check each project for model selection and approvals."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status.text = "Stopped after $submitted submissions. Inspect Git worktrees and project trust before retrying."
            } finally {
                launch.isEnabled = true
            }
        }
    }

    override fun createActions(): Array<Action> = arrayOf(okAction)
    override fun dispose() {
        timer.stop()
        super.dispose()
    }
}
