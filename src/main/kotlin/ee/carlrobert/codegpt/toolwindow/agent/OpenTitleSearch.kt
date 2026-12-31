package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.wm.WindowManager
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.agent.history.AgentCheckpointHistoryService
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.conversations.ConversationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

internal data class LocalTitle(val source: String, val text: String)

internal object OpenTitles {
    const val PER_SOURCE = 20

    private fun match(title: String?, query: String): String? {
        val text = title?.take(240)?.trim() ?: return null
        if (query.isBlank() || query.length > 100 || text.isEmpty() ||
            text.any { it.isISOControl() || it.category == CharCategory.FORMAT }) return null
        return text.takeIf { it.contains(query, ignoreCase = true) }
    }

    fun chat(path: String, query: String, rows: List<Conversation>): List<LocalTitle> {
        if (path.isBlank()) return emptyList()
        return rows.asSequence()
            .filter { it.projectPath == path && !it.isTemporary && !it.isArchived }
            .mapNotNull { match(it.title, query) }
            .take(PER_SOURCE)
            .map { LocalTitle("Chat", it) }
            .toList()
    }

    suspend fun agent(
        query: String, titles: AgentCheckpointHistoryService.TabTitles,
        active: suspend (String) -> Boolean
    ): List<LocalTitle> {
        val found = mutableListOf<LocalTitle>()
        var checked = 0
        for ((id, title) in titles.automatic + titles.manual) {
            currentCoroutineContext().ensureActive()
            if (id.startsWith(AgentSession.TEMPORARY_AGENT_PREFIX) || id.isBlank() || id in setOf(".", "..") ||
                id.length > 192 || id.any { !it.isLetterOrDigit() && it !in "-_." }) continue
            val text = match(title, query) ?: continue
            if (++checked > 200) break
            if (active(id)) found += LocalTitle("Agent", text)
            if (found.size == PER_SOURCE) break
        }
        return found
    }
}

internal class OpenTitleSearch(private val project: Project, private val scope: CoroutineScope) {
    private fun eligible(owner: Project) = !owner.isDisposed && !owner.isDefault &&
        !owner.basePath.isNullOrBlank() && ProjectManager.getInstance().openProjects.any { it === owner } &&
        TrustedProjects.isProjectTrusted(owner)

    fun show() {
        if (!eligible(project)) return
        val projects = ProjectManager.getInstance().openProjects.filter(::eligible)
        val paths = projects.associateWith { it.basePath }
        fun stillOpen(owner: Project) = eligible(owner) && paths[owner] == owner.basePath
        val query = JTextField(30)
        val search = JButton("Search")
        val status = JLabel("Choose up to five trusted open projects and enter a title fragment.")
        val choices = projects.associateWith { owner ->
            JCheckBox().apply {
                putClientProperty("html.disable", true)
                text = owner.basePath
            }
        }
        data class Hit(val owner: Project, val title: LocalTitle)
        val model = DefaultListModel<Hit>()
        val hits = JList(model).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = ListCellRenderer<Hit> { list, hit, _, selected, _ ->
                JLabel().apply {
                    putClientProperty("html.disable", true)
                    text = "[${hit.title.source}]  ${paths[hit.owner]}    ${hit.title.text}"
                    isOpaque = true
                    foreground = if (selected) list.selectionForeground else list.foreground
                    background = if (selected) list.selectionBackground else list.background
                    border = JBUI.Borders.empty(4, 6)
                }
            }
        }

        var job: Job? = null
        var revision = 0
        var destination: Project? = null
        val dialog = object : DialogWrapper(project) {
            init {
                title = "Search saved titles in open projects"
                setOKButtonText("Focus project")
                setCancelButtonText("Close")
                init()
                isOKActionEnabled = false
                rootPane?.defaultButton = search
                hits.addListSelectionListener {
                    isOKActionEnabled = hits.selectedValue?.let { choices[it.owner]?.isSelected == true && stillOpen(it.owner) } == true
                }
            }

            override fun createCenterPanel() = JPanel(BorderLayout(8, 8)).apply {
                preferredSize = JBUI.size(780, 460)
                val selectors = JPanel(GridLayout(0, 1)).apply {
                    choices.values.forEach { add(it) }
                }
                add(JPanel(BorderLayout(6, 6)).apply {
                    add(JScrollPane(selectors).apply { preferredSize = JBUI.size(720, 104) })
                    add(JPanel(BorderLayout(8, 0)).apply {
                        add(query)
                        add(search, BorderLayout.EAST)
                    }, BorderLayout.SOUTH)
                }, BorderLayout.NORTH)
                add(JScrollPane(hits))
                add(status, BorderLayout.SOUTH)
            }

            override fun getPreferredFocusedComponent() = query

            override fun doOKAction() {
                val hit = hits.selectedValue ?: return
                if (!stillOpen(project) || !stillOpen(hit.owner) || choices[hit.owner]?.isSelected != true) return
                destination = hit.owner
                super.doOKAction()
            }
        }

        fun clear() {
            job?.cancel()
            revision++
            model.clear()
            val count = choices.values.count { it.isSelected }
            val valid = count in 1..5 && query.text.trim().length in 1..100
            search.isEnabled = valid
            status.text = if (valid) "Search saved titles only. No message text or temporary chats."
                else "Select one to five projects and enter 1 to 100 characters."
        }
        choices.values.forEach { it.addActionListener { clear() } }
        query.document.addDocumentListener(object : DocumentListener {
            override fun changedUpdate(e: DocumentEvent) = clear()
            override fun insertUpdate(e: DocumentEvent) = clear()
            override fun removeUpdate(e: DocumentEvent) = clear()
        })
        query.addActionListener { if (search.isEnabled) search.doClick() }
        search.addActionListener {
            clear()
            val selected = choices.filterValues { it.isSelected }.keys
            if (!search.isEnabled || !stillOpen(project) || !selected.all(::stillOpen)) return@addActionListener
            val token = revision
            val fragment = query.text.trim()
            status.text = "Searching local title metadata..."
            job = scope.launch(Dispatchers.IO) {
                val result = try {
                    if (!stillOpen(project) || !selected.all(::stillOpen)) return@launch
                    val rows = mutableListOf<Hit>()
                    for (owner in selected) {
                        ensureActive()
                        if (!stillOpen(project) || !stillOpen(owner)) return@launch
                        val chats = ConversationService.getInstance().listForProject(owner, false)
                        OpenTitles.chat(requireNotNull(owner.basePath), fragment, chats).forEach { rows += Hit(owner, it) }
                        val history = owner.service<AgentCheckpointHistoryService>()
                        OpenTitles.agent(fragment, history.getState()) { id ->
                            stillOpen(owner) && history.isActive(id)
                        }.forEach { rows += Hit(owner, it) }
                    }
                    rows
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                withContext(Dispatchers.EDT) {
                    ensureActive()
                    if (revision != token || !dialog.isShowing || !stillOpen(project) || !selected.all(::stillOpen))
                        return@withContext
                    result?.forEach { model.addElement(it) }
                    status.text = if (result == null) "Title metadata unavailable. Check selected projects."
                        else "${result.size} results. Up to 20 per source and project. Focus switches windows only."
                }
            }
        }
        clear()
        val timer = Timer(500) {
            if (!stillOpen(project)) dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
            else for ((owner, box) in choices) {
                if (box.isEnabled && !stillOpen(owner)) {
                    box.isEnabled = false
                    box.isSelected = false
                    clear()
                }
            }
        }
        try {
            timer.start()
            dialog.show()
        } finally {
            timer.stop()
            clear()
        }
        destination?.takeIf { stillOpen(project) && stillOpen(it) }?.let {
            WindowManager.getInstance().getFrame(it)?.toFront()
        }
    }
}