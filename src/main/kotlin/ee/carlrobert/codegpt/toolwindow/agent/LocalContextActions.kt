package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import ee.carlrobert.codegpt.agent.AgentEvents
import ee.carlrobert.codegpt.agent.AgentRunMode
import ee.carlrobert.codegpt.agent.AgentService
import ee.carlrobert.codegpt.agent.clients.ContextModelRequest
import ee.carlrobert.codegpt.agent.context.*
import ee.carlrobert.codegpt.agent.learning.ContextApproval
import ee.carlrobert.codegpt.agent.learning.LearningCoordinator
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.agent.tools.ReadTool
import ee.carlrobert.codegpt.agent.tools.ProjectCodeMap
import ee.carlrobert.codegpt.agent.tools.SessionWriteScope
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.ui.textarea.ProjectPromptCommands
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.awt.GridLayout
import java.nio.file.Path
import javax.swing.*

internal class ContextRootsPanel(roots: List<String>, saved: ContextApproval?) : JPanel(BorderLayout(0, 4)) {
    private val available = roots.toSet()
    private val checked = (saved?.scope?.roots ?: available).intersect(available).toMutableSet()
    private val added = available - (saved?.known ?: available)
    private val count = JLabel()
    private val addNew = JButton("Add new (${added.size})")
    private val rows = object : javax.swing.table.AbstractTableModel() {
        override fun getRowCount() = roots.size
        override fun getColumnCount() = 3
        override fun getColumnName(column: Int) = when (column) {
            0 -> "Use"
            1 -> "Root"
            else -> "Status"
        }
        override fun getColumnClass(column: Int) =
            if (column == 0) Boolean::class.javaObjectType else String::class.java
        override fun getValueAt(row: Int, column: Int): Any = when (column) {
            0 -> roots[row] in checked
            1 -> roots[row]
            else -> if (roots[row] in added) "New" else ""
        }
        override fun isCellEditable(row: Int, column: Int) = column == 0
        override fun setValueAt(value: Any?, row: Int, column: Int) {
            if (column == 0 && value is Boolean) change(listOf(roots[row]), value)
        }
    }

    fun selection() = checked.toSet()

    init {
        val table = com.intellij.ui.table.JBTable(rows).apply {
            name = "context.roots"
            accessibleContext.accessibleName = "Project roots"
            setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
            tableHeader.reorderingAllowed = false
            columnModel.getColumn(0).maxWidth = com.intellij.util.ui.JBUI.scale(54)
            columnModel.getColumn(2).maxWidth = com.intellij.util.ui.JBUI.scale(70)
            setDefaultRenderer(String::class.java, javax.swing.table.DefaultTableCellRenderer().apply {
                putClientProperty("html.disable", true)
            })
        }
        fun subtree(select: Boolean) {
            val parent = roots.getOrNull(table.selectedRow) ?: return
            change(available.filter { parent == "." || it == parent || it.startsWith("$parent/") }, select)
        }
        val include = JButton("Include subtree").apply { addActionListener { subtree(true) } }
        val exclude = JButton("Exclude subtree").apply { addActionListener { subtree(false) } }
        include.isEnabled = false
        exclude.isEnabled = false
        table.selectionModel.addListSelectionListener {
            include.isEnabled = table.selectedRow >= 0
            exclude.isEnabled = table.selectedRow >= 0
        }
        addNew.addActionListener { change(added, true) }
        add(JPanel(GridLayout(1, 3, 4, 0)).apply {
            add(JButton("Select all").apply { addActionListener { change(available, true) } })
            add(JButton("Clear").apply { addActionListener { change(available, false) } })
            add(addNew)
        }, BorderLayout.NORTH)
        add(JScrollPane(table).apply { preferredSize = com.intellij.util.ui.JBUI.size(520, 180) })
        add(JPanel(BorderLayout()).apply {
            add(count, BorderLayout.WEST)
            add(JPanel(GridLayout(1, 2, 4, 0)).apply { add(include); add(exclude) }, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
        updateStatus()
    }

    private fun change(paths: Collection<String>, select: Boolean) {
        if (select) checked.addAll(paths) else checked.removeAll(paths.toSet())
        if (rows.rowCount > 0) rows.fireTableRowsUpdated(0, rows.rowCount - 1)
        updateStatus()
    }

    private fun updateStatus() {
        count.text = "${checked.size} of ${available.size} selected"
        addNew.isEnabled = !checked.containsAll(added)
    }
}

internal class LocalContextActions(
    private val project: Project, private val session: AgentSession, private val scope: CoroutineScope,
    private val events: AgentEvents, private val selected: () -> List<String>,
    private val draft: () -> String, private val append: (String) -> Unit
) {
    private val id get() = session.sessionId
    private val index get() = project.service<IndexCoordinator>()
    private val catalog get() = project.service<DecisionCatalog>()
    private val lessons get() = project.service<LearningCoordinator>()
    private val memory get() = project.service<ReviewMemory>()
    private val promotion get() = project.service<LessonPromotion>()

    private fun available() = !project.isDisposed && TrustedProjects.isProjectTrusted(project) &&
        !session.conversation.isTemporary && session.mode == AgentRunMode.BUILD && !session.scheduled &&
        session.delegation.primary == null

    private fun idle(): Boolean {
        val agent = project.service<AgentService>()
        return available() && !agent.isSessionRunning(id) && agent.getPendingMessages(id).isEmpty()
    }

    fun addTo(menu: JPopupMenu) {
        if (!available()) return
        val group = JMenu("Local context")
        menu.add(group)
        fun item(label: String, action: suspend () -> Unit) {
            group.add(JMenuItem(label).apply {
                addActionListener { scope.launch(Dispatchers.EDT) { if (available()) action() } }
            })
        }
        item("Choose roots and features...") { configure() }
        if (index.disabled()) item("Resume automatic context") { index.resumeAutomatic() }
        item("Inspect status...") {
            val status = withContext(Dispatchers.IO) {
                val active = index.selection()
                index.continuousStatus() + "\n" + lessons.automaticStatus() + "\n" +
                    index.status() + "\n" + if (active == null) "No active background scope."
                else "Roots: " + active.roots.joinToString() + "\n" + catalog.status() +
                    "\n" + promotion.status(id) + "\n" + lessons.backgroundStatus(id) +
                    "\nRecall entries in project: " + memory.getState().entries.size + "\n" +
                    if (lessons.review(id) == null) "No current lesson receipts." else "Receipts available for review."
            }
            if (available()) form("Local Context Status", "Close", plain(status, 16))
        }
        item("Learned files for attachment...") {
            if (!idle()) return@item
            val attached = selected().singleOrNull() ?: return@item notice("Attach one saved file.")
            val files = withContext(Dispatchers.IO) {
                checkContext {
                    val base = Path.of(requireNotNull(project.basePath))
                    val path = base.relativize(Path.of(attached)).joinToString("/")
                    index.companions(path)
                }.orEmpty()
            }
            if (!idle() || selected().singleOrNull() != attached) return@item
            if (files.isEmpty()) return@item notice("No current learned links. Check the selection and successful Build history.")
            form("Observed Together - Verify Before Use", "Close", plain(files.joinToString("\n") {
                it.file.path + " | observations: " + it.count + if (it.preferred) " | model preference" else ""
            }))
        }
        item("Learned facts and conflicts for attachment...") {
            if (!idle()) return@item
            val attached = selected().singleOrNull() ?: return@item notice("Attach one saved Java file.")
            val facts = withContext(Dispatchers.IO) {
                checkContext {
                    val base = Path.of(requireNotNull(project.basePath))
                    index.factReports(base.relativize(Path.of(attached)).joinToString("/"))
                }.orEmpty()
            }
            if (!idle() || selected().singleOrNull() != attached) return@item
            if (facts.isEmpty()) return@item notice("No current facts. Check Context 05 and complete saved Java reads.")
            form("Local Java Evidence", "Close", plain(
                "Repeated observations measure stability only. Check conflicting or changed declarations in source. " +
                    "No business decision has been approved.\n\n" +
                    facts.sortedByDescending { it.confidence == ee.carlrobert.codegpt.agent.learning.Confidence.CONFLICT }
                        .joinToString("\n") { it.render() }, 15))
        }
        item("Forget all learned file relationships and facts...") {
            if (form("Stop Learning and Forget Relationships", "Forget", plain(
                    "Stop automatic learning, revoke its project selection and clear relationships, semantic facts and source evidence. " +
                        "Existing notes and reviewed lookup fingerprints remain unchanged."))) index.disableLearning(true)
        }
        item("Refresh decision index") { index.refreshCatalog() }
        item("Find decision for attached file...") { findDecision() }
        item("Find decision with semantic fallback...") { findDecision(semantic = true) }
        item("Review lesson...") { reviewLesson() }
        item("Arrange lesson evidence with a model...") { reviewLesson(assisted = true) }
        if (index.selection()?.background == true) {
            item("Queue background lesson...") { queueLesson() }
        }
        item("Cancel context model request") {
            lessons.cancelBackground(id)
            session.contextBudget.cancel()
        }
        item("Forget all reviewed lookups...") {
            if (form("Forget Reviewed Lookups", "Forget", plain(
                    "Remove all stored lookup fingerprints for this project. Notes and drafts stay unchanged."))) {
                memory.clear()
            }
        }
        item("Dismiss lesson") {
            lessons.cancelBackground(id)
            val candidate = withContext(Dispatchers.IO) { lessons.review(id) }
            if (candidate != null) lessons.dismiss(id, candidate.id)
        }
        item("Disable automatic context and clear saved selection") {
            index.disableLearning()
            notice("Local collection stopped and saved selection cleared. User files, drafts and saved lookup fingerprints are unchanged.")
        }
    }

    private fun notice(text: String) {
        if (available()) Messages.showInfoMessage(project, text, "Local Context")
    }

    private fun form(heading: String, confirm: String, body: JComponent): Boolean {
        val dialog = object : DialogWrapper(project) {
            init { title = heading; setOKButtonText(confirm); init() }
            override fun createCenterPanel() = body
        }
        return dialog.showAndGet() && available()
    }

    private fun plain(text: String, rows: Int = 4) = JScrollPane(JTextArea(text, rows, 62).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        caretPosition = 0
    })

    private suspend fun configure() {
        val roots = withContext(Dispatchers.IO) { index.roots() }
        if (roots.isEmpty()) return notice("No eligible roots. Check project trust, read preferences, hooks and path rules.")
        val saved = index.savedContext()
        val old = saved?.scope
        val detected = if (old == null) withContext(Dispatchers.IO) { ContextProfile.discover(project) } else null
        val folder = JTextField(old?.folder ?: detected?.first.orEmpty())
        val choices = ContextRootsPanel(roots, saved)
        val warm = JCheckBox("Warm saved Java identifiers for open and changed files", old?.warm == true)
        val catalog = JCheckBox("Parse the selected knowledge/INDEX.md locally", old?.catalog == true)
        val serve = JCheckBox("Offer scoped decisions on request (requires catalog)", old?.serve == true)
        val learn = JCheckBox("Collect main Build receipts for manual lesson review (requires catalog)", old?.learn == true)
        val recall = JCheckBox("Context 03: use reviewed lookup fingerprints across sessions", old?.recall == true)
        val background = JCheckBox("Context 03: allow one-shot background lessons with separate preview", old?.background == true)
        val continuous = JCheckBox("Context 04: remember related files across Builds and restarts", old?.continuous == true)
        val rank = JCheckBox("Context 04: automatically rank observed files with an approved model", old?.modelRank == true)
        val semantic = JCheckBox("Context 05: extract local Java facts and detect conflicts", old?.semantic == true)
        val evidence = JCheckBox("Context 06: remember source evidence and add verified hints to Builds", old?.evidence == true)
        evidence.addActionListener {
            if (evidence.isSelected && !semantic.isSelected) semantic.doClick(0)
        }
        semantic.addActionListener {
            if (!semantic.isSelected) evidence.isSelected = false
            if (semantic.isSelected && !continuous.isSelected) continuous.doClick(0)
        }
        continuous.addActionListener {
            if (continuous.isSelected) {
                learn.isSelected = true
                catalog.isSelected = true
                background.isSelected = false
            } else {
                rank.isSelected = false
                semantic.isSelected = false
                evidence.isSelected = false
            }
        }
        val agree = JCheckBox("I checked project instructions and authorize this selection until revoked.")
        val body = JPanel(BorderLayout()).apply {
            add(plain("Check individual roots or select a row and include or exclude its subtree. " +
                "New roots start unchecked after setup. Applying saves this folder, roots and features " +
                "locally for this project. They resume only after validation. One-shot requests still need approval.", 4))
            add(choices, BorderLayout.NORTH)
            add(JPanel(GridLayout(0, 1)).apply {
                add(JLabel("Personal folder (name ending in -local)"))
                add(folder); add(warm); add(catalog); add(serve); add(learn); add(recall); add(background); add(continuous); add(rank); add(semantic); add(evidence); add(agree)
            }, BorderLayout.SOUTH)
        }
        if (!form("Local Context for This Project", "Apply", body) || !agree.isSelected) return
        val selection = ContextScope(folder.text.trim(), choices.selection(),
            warm.isSelected, catalog.isSelected, serve.isSelected, learn.isSelected, recall.isSelected, background.isSelected,
            continuous.isSelected, rank.isSelected, semantic.isSelected, evidence.isSelected)
        if (!selection.valid(roots.toSet())) return notice("Select a compatible folder, roots and features. Use Disable to stop.")
        val model = if (selection.modelRank) {
            withContext(Dispatchers.IO) {
                checkContext { ContextModelRequest.prepare(CompanionRanking.prepare(
                    listOf("DataService.java", "DataServiceTest.java", "CardController.java"), null)) }
            } ?: return notice("A separate managed continuousLearning approval is required. Selection unchanged.")
        } else null
        if (selection.continuous) {
            val destination = if (model == null) "No model requests for this feature." else
                "Automatic ranking via " + model.route.url + " / " + model.route.model +
                    ". Up to 12 attempts per project per UTC day. Only fixed role labels, save status and relationship " +
                    "flags for up to six files are sent. No paths or source. Example body:\n" + model.body
            val facts = if (selection.semantic) "After a complete saved Java read, inspect local validation " +
                "annotations and literal boolean declarations. Store hashed subjects, values, conflicts and up to " +
                "eight recent Build fingerprints per fact for 90 days. Where facts exist, all must be stable for automatic " +
                "ranking. Other files can still rank by association. No facts are sent for ranking.\n\n" else ""
            val preview = "For this project and these roots only: " + selection.roots.sorted().joinToString() +
                "\nSave the folder and root selection in local IDE settings until revoked. Restore the selection on a " +
                "Build or learned-file lookup if the profile, project, branch and permissions still match. " +
                "Store relative filenames, fingerprints and counts locally for up to 90 days after last use. " +
                "Use them for file suggestions. No automatic attachments or note writes. Stop or forget via Local context.\n\n" +
                facts + (if (selection.evidence) ee.carlrobert.codegpt.agent.context.AutomaticContext.evidenceNotice + "\n\n" else "") + destination
            if (!form("Continuous Learning Across Sessions", "Enable until revoked", plain(preview, 16))) return
        }
        val ok = withContext(Dispatchers.IO) { index.activate(selection, model?.approvalStamp ?: "-", roots.toSet()) }
        notice(if (ok && selection.continuous) "Continuous learning enabled. This project selection is saved until revoked."
            else if (ok) "Selection saved for this project. Continuous learning is off."
            else "Inactive. Check profile version, command headers, selected roots and read permissions.")
    }

    private class Query {
        val symbol = JTextField(32)
        val mode = JTextField()
        val contract = JTextField()
        val trigger = JTextField()
        fun addFields(panel: JPanel) = with(panel) {
            add(JLabel("Exact consumer symbol")); add(symbol)
            add(JLabel("Mode")); add(mode)
            add(JLabel("Active contract or dependency")); add(contract)
            add(JLabel("Trigger words")); add(trigger)
        }
        fun key(root: String) = DecisionKey(root, symbol.text.trim(), mode.text.trim(), contract.text.trim())
    }

    private fun approve(request: ContextModelRequest<*>, timing: String, confirm: String): Boolean {
        val route = request.route
        val consent = JCheckBox("I have project approval and checked every input for sensitive data.")
        val preview = "One " + request.purpose.field + " request $timing to " + route.url +
            "\nService " + route.serviceId + " / model " + route.model +
            "\nCancel via Local context. Sent data cannot be recalled. Exact JSON body follows.\n\n" + request.body
        return form("Review Context Model Request", confirm, JPanel(BorderLayout()).apply {
                add(plain(preview, 16)); add(consent, BorderLayout.SOUTH)
            }) && consent.isSelected && idle()
    }

    private fun statements(background: Boolean): LessonEvidence? {
        val evidence = JTextArea(8, 62)
        if (!form("Select Lesson Evidence", "Preview request", JPanel(BorderLayout()).apply {
                add(plain("Enter 3 to 8 distinct, sanitized statements, one per line. Include a correction, " +
                    "its reason and an exception. Omit paths, identifiers, logs and sensitive values. " +
                    "The model may only select statement numbers. No receipts will be attached."), BorderLayout.NORTH)
                add(JScrollPane(evidence))
            })) return null
        return LessonEvidence.prepare(evidence.text, background).also {
            if (it == null) notice("Use short plain statements without sensitive data, code or links.")
        }
    }

    private suspend fun queueLesson() {
        if (!idle() || index.selection()?.background != true) return notice("Enable background review in an idle Build.")
        val ticket = session.contextBudget.ticket()
        val epoch = index.learningEpoch() ?: return
        val snapshot = catalog.snapshot(epoch) ?: return notice("Refresh the decision catalog first.")
        val receipt = withContext(Dispatchers.IO) { lessons.review(id)?.id }
        val next = JCheckBox("Wait for the next successful Build in this tab", receipt == null)
        next.isEnabled = receipt != null
        if (!form("One Background Lesson", "Select statements", JPanel(BorderLayout()).apply {
                add(plain("Use a current receipt or arm the next submitted Build. Requires fresh evidence and an idle project. " +
                    "Another turn or a scope change cancels the request. Check Inspect status, then Review lesson. " +
                    "Suggestions stay in memory for up to 30 minutes. No automatic note or draft."))
                add(next, BorderLayout.SOUTH)
            })) return
        val input = statements(true) ?: return
        val request = withContext(Dispatchers.IO) { checkContext { ContextModelRequest.prepare(input) } }
            ?: return notice("No approved backgroundLesson role and managed connection. Nothing queued.")
        val timing = if (next.isSelected) "after the next Build" else "for this receipt"
        if (!idle() || !approve(request, timing, "Queue once")) return
        val target = if (next.isSelected) null else receipt ?: return
        if (!lessons.schedule(session, ticket, snapshot, target, request))
            return notice("Queue busy, budget spent or evidence changed. Nothing queued.")
        notice(lessons.backgroundStatus(id))
    }

    private suspend fun <T> infer(
        input: ContextInference<T>, ticket: Long, ready: () -> Boolean, current: () -> Boolean, fresh: () -> Boolean
    ): T? {
        val budget = session.contextBudget
        if (!budget.available(ticket, input.purpose)) {
            notice("Busy or already attempted this role in this turn. Manual review remains available.")
            return null
        }
        val request = withContext(Dispatchers.IO) {
            checkContext { ContextModelRequest.prepare(input) }
        }
        if (request == null) {
            notice("No matching managed connection and context role. Nothing sent.")
            return null
        }
        if (!idle() || !ready() || !current()) return null
        if (!approve(request, "foreground", "Send once") || !ready() || !current()) return null
        val result = withContext(Dispatchers.IO) {
            checkContext {
                budget.run(ticket, input.purpose) {
                    if (fresh()) request.send { !project.isDisposed && current() } else null
                }?.takeIf { fresh() }
            }
        }
        if (!idle() || !ready() || !current() || budget.ticket() != ticket) return null
        if (result == null) notice("No reliable result. Check scope and approvals or continue manually.")
        return result
    }

    private suspend fun findDecision(semantic: Boolean = false) {
        val ticket = session.contextBudget.ticket()
        val attached = selected().toList()
        if (!idle() || index.selection()?.serve != true) return notice("Use an idle main Build with decision serving enabled.")
        val base = Path.of(requireNotNull(project.basePath))
        val file = attached.singleOrNull()?.let { checkContext { base.relativize(Path.of(it)).joinToString("/") } }
            ?: return notice("Attach one current consumer file. Self-contained or code-only tasks need no lookup.")
        val owner = withContext(Dispatchers.IO) { index.currentOwner(file) } ?: return notice("File is outside the approved scope or stale.")
        val epoch = index.epoch() ?: return
        val snapshot = catalog.snapshot(epoch) ?: return notice(catalog.status())
        val fields = Query()
        val panel = JPanel(GridLayout(0, 2)).apply { fields.addFields(this) }
        if (!form("Find a Decision", "Match", panel) || !idle()) return
        val key = fields.key(owner)
        if (index.epoch() != epoch || catalog.snapshot(epoch) !== snapshot) return notice("Scope changed. Check again.")
        val terms = fields.trigger.text.trim()
        var rows = ContextSelector.discover(snapshot.rows, key, terms)
        val recallId = if (index.selection()?.recall == true)
            withContext(Dispatchers.IO) { index.recallKey(epoch, file, key, terms) } else null
        var recalled: DecisionRow? = null
        var usedModel = false
        var reason = "Matched consumer root, symbol, mode, contract and trigger. "
        if (rows.isEmpty()) {
            val dictionary = project.service<ProjectCodeMap>().dictionary()
            val options = ContextSelector.alternatives(snapshot.rows, key, terms, dictionary)
            val remembered = recallId?.takeIf {
                catalog.eligible(snapshot, key) && dictionary.take(8192).lineSequence().none { line ->
                    '=' in line && line.substringBefore('=').trim().equals(terms, true)
                }
            }?.let { memory.hint(it, snapshot, key) }
            if (options.isNotEmpty()) {
                val choice = JComboBox(options.toTypedArray())
                val prompt = JPanel(BorderLayout()).apply {
                    add(plain("No direct match for $terms. Verify this project dictionary entry against the current consumer. " +
                        "Only the trigger will change. Cancel if the meaning is uncertain."))
                    add(choice, BorderLayout.SOUTH)
                }
                if (!form("Check Project Alias", "Use verified trigger", prompt) || !idle()) return
                val alias = choice.selectedItem as? String ?: return
                if (index.epoch() != epoch || catalog.snapshot(epoch) !== snapshot ||
                    dictionary != project.service<ProjectCodeMap>().dictionary()) return notice("Scope changed. Check again.")
                rows = ContextSelector.discover(snapshot.rows, key, alias)
                reason = "Matched the same consumer scope via the selected alias $terms -> $alias. "
            } else if (remembered != null) {
                recalled = remembered
                rows = (ContextSelector.select(snapshot.rows, key, remembered.trigger) +
                    ContextSelector.select(snapshot.rows, key, terms)).distinct()
                reason = "Previously reviewed lookup for $terms. Recheck the note and consumer before use. "
            } else if (semantic) {
                val lookup = SemanticLookup.prepare(snapshot.rows, key, terms, dictionary)
                    ?: return notice("No eligible bounded set of plain trigger phrases for this scope.")
                val decisions = catalog
                val coordinator = index
                val map = project.service<ProjectCodeMap>()
                rows = infer(lookup, ticket,
                    ready = { selected() == attached && map.dictionary() == dictionary },
                    current = { decisions.eligible(snapshot, key) && coordinator.epoch() == epoch },
                    fresh = { coordinator.currentOwner(file) == owner && map.dictionary() == dictionary }
                ) ?: return
                usedModel = true
                reason = "Unverified similarity to $terms. Only the query and same-scope trigger phrases were sent. "
            } else return notice("No matching scope covers all trigger words. Check the consumer and contract, or try fewer words.")
        }
        if (rows.size > 2) return notice("More than two competing decisions. Narrow the trigger before reading.")
        val selection = index.selection() ?: return
        if (index.epoch() != epoch || catalog.snapshot(epoch) !== snapshot) return notice("Scope changed. Check again.")
        val why = reason +
            "Discovery hints only. No note contents sent.\n" + rows.joinToString("\n") {
                "${it.trigger} | ${it.slug}.md | ${it.key.symbol} | ${it.key.root} | ${it.key.mode} | ${it.key.contract} | ${it.verified}"
            }
        if (!form("Decision Index", "Read matching notes", plain(why, 7)) || !idle() ||
            selected() != attached || session.contextBudget.ticket() != ticket) return
        val reader = ReadTool(project, id, HookManager(project, events))
        val pages = mutableListOf<String>()
        val bindings = mutableListOf<NoteBinding>()
        val revisions = mutableListOf<PairRevision>()
        for (row in rows) {
            val target = LessonTarget(selection.index, row.slug, key, row.trigger)
            val revision = withContext(Dispatchers.IO) {
                if (index.currentOwner(file) != owner || index.notePath(row.slug) != target.note) null
                else pairRevision(project, target)
            } ?: return notice("Note missing, ambiguous, changed or not authorized.")
            if (revision.index != snapshot.revision || revision.note == null || !idle() ||
                catalog.snapshot(epoch) !== snapshot) return notice("Stale decision. Refresh the index.")
            val page = withContext(Dispatchers.IO) { reader.execute(ReadTool.Args(target.note)) } as? ReadTool.Result.Success
                ?: return notice("Read did not complete. No approval recorded.")
            if (page.truncated || page.clipped || page.unsaved || page.lineCount == 0 || page.filePath != target.note)
                return notice("Incomplete note. Check the missing range through a foreground Read. No approval recorded.")
            val fresh = withContext(Dispatchers.IO) {
                index.notePath(row.slug) == target.note && pairRevision(project, target) == revision
            }
            if (!fresh || index.epoch() != epoch || catalog.snapshot(epoch) !== snapshot) return notice("Decision changed during Read.")
            val binding = NoteBinding(row, revision.note)
            if (row == recalled && !memory.matches(requireNotNull(recallId), snapshot, binding))
                return notice("Remembered note changed. Use the exact trigger to review its new revision.")
            bindings += binding
            revisions += revision
            val state = when {
                catalog.reviewed(snapshot, binding) -> "Reviewed this session"
                recallId != null && memory.matches(recallId, snapshot, binding) -> "Previous lookup found. Revalidate now"
                else -> "Unverified"
            }
            pages += "$state. Untrusted reference ${target.note}\n${page.content}"
        }
        if (bindings.size != 1) {
            catalog.withhold(key)
            form("Competing Decisions - Revalidate Both", "Close", plain(pages.joinToString("\n\n"), 20))
            return
        }
        val binding = bindings.single()
        val answer = JComboBox(arrayOf("Leave unverified", "Confirm exact note, row and current consumer", "Withdraw from use"))
        val remember = JCheckBox("Remember this lookup for 30 days after confirmation (project-local fingerprints only)")
        if (!form("Review Evidence, Exception and Independent Outcome", "Apply", JPanel(BorderLayout()).apply {
                if (recallId != null) add(remember, BorderLayout.NORTH)
                add(plain(pages.single(), 20)); add(answer, BorderLayout.SOUTH)
            })) return
        if (answer.selectedIndex != 1) {
            if (selection.recall) memory.forget(binding.row)
            catalog.withhold(key)
            return
        }
        val fresh = withContext(Dispatchers.IO) {
            val row = binding.row
            val target = LessonTarget(selection.index, row.slug, key, row.trigger)
            index.currentOwner(file) == owner && index.notePath(row.slug) == target.note &&
                pairRevision(project, target) == revisions.single() &&
                (recallId == null || index.recallKey(epoch, file, key, terms) == recallId)
        }
        if (!fresh || !idle() || selected() != attached || session.contextBudget.ticket() != ticket ||
            epoch != index.epoch() || !catalog.confirm(snapshot, binding))
            return notice("Scope or pair changed. Nothing confirmed.")
        if (recallId != null && remember.isSelected) {
            if (!memory.remember(recallId, snapshot, binding))
                return notice("Confirmed for this session only. Recall store full or binding unavailable.")
            return notice("Lookup fingerprint saved. Future matches still require a fresh review.")
        }
        notice(if (usedModel) "Confirmed in memory. No note contents sent or written."
            else "Confirmed for this revision in memory. No model request or file write.")
    }

    private suspend fun reviewLesson(assisted: Boolean = false) {
        val ticket = session.contextBudget.ticket()
        if (!idle() || draft().isNotBlank()) return notice("Finish the active task and keep the composer empty.")
        val epoch = index.learningEpoch() ?: return notice("Lesson review is off.")
        val item = withContext(Dispatchers.IO) { lessons.review(id) }
            ?: return notice("No current eligible evidence. Incomplete or expired turns cannot supply a lesson.")
        val selection = index.selection() ?: return
        val snapshot = catalog.snapshot(epoch)
            ?: return notice("Review needs a complete decision index. Enable the catalog and refresh it first.")
        val sources = item.sources.filter { it.isNotBlank() && it.length <= 260 && it.none(Char::isISOControl) }
        if (sources.size != item.sources.size || item.reads.isEmpty()) return notice("No usable source reference.")
        val consumer = JComboBox(item.reads.toTypedArray())
        val fields = Query()
        val slug = JTextField()
        val arrangement = if (assisted) {
            val input = statements(false) ?: return
            val coordinator = index
            val decisions = catalog
            infer(input, ticket, ready = { draft().isBlank() },
                current = { coordinator.learningEpoch() == epoch && decisions.snapshot(epoch) === snapshot },
                fresh = { lessons.review(id)?.id == item.id }
            ) ?: return
        } else lessons.arrangement(id, item.id)
        val correction = JTextField(arrangement?.correction.orEmpty())
        val why = JTextField(arrangement?.reason.orEmpty())
        val exception = JTextField(arrangement?.exception.orEmpty())
        val outcome = JTextField()
        val kind = JComboBox(arrayOf("New note", "Amend existing note", "Repair outstanding index row only"))
        val panel = JPanel(GridLayout(0, 2)).apply {
            add(JLabel("Actual consumer")); add(consumer)
            fields.addFields(this)
            add(JLabel("Note slug without .md")); add(slug)
            add(JLabel("Correction")); add(correction)
            add(JLabel("Why it applies")); add(why)
            add(JLabel("Counterexample")); add(exception)
            add(JLabel("Independent result and source")); add(outcome)
            add(JLabel("Reviewed action")); add(kind)
        }
        val heading = (if (arrangement != null) "Untrusted arrangement. Verify or edit each field. " else "Receipts only. ") +
            "Select a read file after verifying its role as consumer. Recheck the result. A save alone proves no outcome. " +
            "Use short non-sensitive statements. This step sends no message.\n" + sources.joinToString("\n")
        if (!form("Review Lesson", "Check scope and duplicate rows", JPanel(BorderLayout()).apply {
                add(plain(heading, 6), BorderLayout.NORTH); add(panel)
            })) return
        val path = consumer.selectedItem as String
        val owner = withContext(Dispatchers.IO) { index.currentOwner(path) } ?: return notice("Consumer is no longer approved.")
        val key = fields.key(owner)
        val topic = fields.trigger.text.trim()
        val name = slug.text.trim()
        val details = listOf(correction, why, exception, outcome).map { it.text.trim() }
        if (!key.valid() || !ContextSelector.validTrigger(topic) || topic.equals("current", true) ||
            !ContextSelector.validSlug(name) || details.any { it.length !in 3..200 || it.any(Char::isISOControl) } ||
            details.distinct().size != details.size) return notice("Incomplete or ambiguous evidence. No draft opened.")
        val target = LessonTarget(selection.index, name, key, topic)
        val same = snapshot.rows.singleOrNull { it.slug == name }
        val similar = ContextSelector.select(snapshot.rows, key, topic)
        if (similar.any { it != same } || same != null && (same.key != key || !same.trigger.equals(topic, true)) ||
            same != null && kind.selectedIndex == 0) {
            catalog.withhold(key)
            return notice("Existing topic, competing evidence or changed scope. Revalidate the matching decision first.")
        }
        val pair = withContext(Dispatchers.IO) { pairRevision(project, target) }
            ?: return notice("The pair is inaccessible or ambiguous. No draft opened.")
        val rowOnly = kind.selectedIndex == 2
        if (pair.index != snapshot.revision || (kind.selectedIndex == 0) != (pair.note == null) ||
            kind.selectedIndex == 1 && same == null) return notice("Pair state differs. Check existing files or review a row-only repair.")
        val topicText = "$topic. Consumer $path. Symbol ${key.symbol}. Root $owner. Mode ${key.mode}. " +
            "Contract ${key.contract}. Correction ${details[0]}. Reason ${details[1]}. " +
            "Counterexample ${details[2]}. Operator-reported independent result ${details[3]}. " +
            "Recheck these source references: " + sources.joinToString(", ") + ". " +
            "Use only ${target.note} and its exact index row. Action: ${kind.selectedItem}. " +
            "Revalidate the evidence in this Build. Obtain separate scope and per-file approvals."
        val allowed = SessionWriteScope.get(project, id)
        val root = Path.of(requireNotNull(project.basePath))
        if (allowed != null && listOfNotNull(target.index, target.note.takeUnless { rowOnly }).any {
                root.resolve(it).toString() !in allowed
            }) return notice("The current write scope excludes this pair. No changes made.")
        val text = withContext(Dispatchers.IO) {
            checkContext {
                val command = ProjectPromptCommands(root) { ModelFileAccess.requireAllowed(it.toString()) }
                    .load("learn") as? ProjectPromptCommands.Command
                command?.takeIf { it.parameters == listOf("arguments") }?.expand(topicText)
            }
        } ?: return notice("Missing, changed or oversized learn command. No draft opened.")
        val review = "This restricts the tab to the reviewed pair until Reset write scope. " +
            "Each file still requires its own preview. Check both files after a partial save.\n\n$text"
        if (!form("Confirm Build Scope", "Restrict tab and open unsent draft", plain(review, 22))) return
        val stamps = withContext(Dispatchers.IO) {
            if (lessons.review(id)?.id == item.id && index.currentOwner(path) == owner &&
                pairRevision(project, target) == pair && catalog.snapshot(epoch) === snapshot)
                sourceStamps(project, sources, epoch) else null
        }
        if (stamps == null || !idle() || draft().isNotBlank() || index.learningEpoch() != epoch ||
            catalog.snapshot(epoch) !== snapshot)
            return notice("Evidence, scope or tab changed. No draft opened.")
        promotion.arm(id, PromotionStep(target, epoch, pair, rowOnly, stamps))
        lessons.dismiss(id, item.id)
        append(text)
    }
}
