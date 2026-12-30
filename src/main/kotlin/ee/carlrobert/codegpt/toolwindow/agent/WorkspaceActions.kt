package ee.carlrobert.codegpt.toolwindow.agent

import ee.carlrobert.codegpt.integrations.*
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import ee.carlrobert.codegpt.agent.AgentService
import ee.carlrobert.codegpt.agent.tools.*
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.ui.textarea.header.tag.*
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.*

internal object WorkingSets {
    fun decode(raw: String?): Map<String, List<String>> {
        if (raw == null || raw.length > 65536) return emptyMap()
        return runCatching { Json.decodeFromString<Map<String, List<String>>>(raw) }
            .getOrDefault(emptyMap()).filter { (name, paths) ->
                name.length in 1..50 && name.none(Char::isISOControl) && paths.size in 1..30 &&
                    paths.all { it.length in 1..512 && it.none(Char::isISOControl) &&
                        runCatching { !Path.of(it).isAbsolute && Path.of(it).none { part -> part.toString() in setOf(".", "..") } }.getOrDefault(false) }
            }.entries.take(20).associate { it.toPair() }
    }
}

internal class WorkspaceActions(
    private val project: Project,
    private val sessionId: String,
    private val scope: CoroutineScope,
    private val temporary: Boolean,
    private val tags: () -> List<TagDetails>,
    private val attach: (TagDetails) -> Unit,
    private val append: (String) -> Unit,
    private val session: AgentSession,
    private val events: ee.carlrobert.codegpt.agent.AgentEvents,
    private val draft: () -> String,
    private val sendDraft: (String?) -> Unit
) {
    private val key = "intrapilot.working.sets"
    private val store get() = PropertiesComponent.getInstance(project)
    private val sets get() = WorkingSets.decode(store.getValue(key))
    private var lookup: Job? = null

    fun show(anchor: JComponent) {
        val menu = JPopupMenu()
        fun item(label: String, action: () -> Unit) {
            menu.add(JMenuItem(label).apply { addActionListener { action() } })
        }
        if (!TrustedProjects.isProjectTrusted(project)) return notice("Workspace actions require a trusted project.")
        item("Open project titles...") { OpenTitleSearch(project, scope).show() }
        val options = service<LocalWorkflows>().forProject(project)
        if (ee.carlrobert.codegpt.ui.textarea.GitFeatureAvailability.isAvailable) {
            if (options.worktrees) item("Git worktrees...") { manageTrees() }
            else item("Separate Git working tree...") { workingTree(anchor) }
        }
        if (options.ide) {
            menu.add(JMenu("Version control").apply {
                icon = com.intellij.icons.AllIcons.Vcs.CommitNode
                VcsViews.labels.forEach { (action, label) ->
                    add(JMenuItem(label).apply {
                        addActionListener {
                            if (!VcsViews.open(project, action)) notice("This view is unavailable in the current IDE.")
                        }
                    })
                }
            })
        }
        if (options.background || project.getServiceIfCreated(TerminalJobs::class.java)?.list(sessionId)?.isNotEmpty() == true)
            item("Background commands...") { TerminalMonitor(project, sessionId).show() }
        item("View or refresh project map") { search("map", "*") }
        item("Find Java impact...") {
            val symbol = Messages.showInputDialog(project, "Qualified class#method or class#method:line", "Java Impact", null)
            if (!symbol.isNullOrBlank()) search("impact", symbol.trim())
        }
        if (!temporary) item("Alternative search terms...") {
            val graph = project.service<ProjectCodeMap>()
            val value = textDialog("Search terms - one term=variant,variant per line", graph.dictionary(), true)
            if (value != null) {
                if (value.length > 8192 || value.lines().size > 100) notice("Use up to 100 lines and 8192 characters.")
                else graph.setDictionary(value)
            }
        }
        menu.addSeparator()
        if (session.mode == ee.carlrobert.codegpt.agent.AgentRunMode.BUILD) {
            item("Ask draft once without writes...") { confirmDraft(null) }
            item("Profiles and delegation...") { profiles() }
        }
        GuidanceActions(project, sessionId, scope, temporary, ::selected, append).addTo(menu)
        if (!temporary) LocalContextActions(project, session, scope, events, ::selected, draft, append).addTo(menu)
        val current = SessionWriteScope.get(project, sessionId)
        menu.add(JMenuItem(when {
            current == null -> "Writes: project permissions"
            current.isEmpty() -> "Writes: blocked for this session"
            else -> "Writes: restricted to " + current.size + " files"
        }).apply { isEnabled = false })
        item("Restrict writes to attached files...") {
            val paths = selected()
            if (paths.isEmpty()) notice("Attach one or more individual files first.") else restrict(paths)
        }
        item("Block file writes") { restrict(emptyList()) }
        item("Reset write scope...") { restrict(null) }
        if (!temporary) {
            menu.addSeparator()
            item("Save attached files as a group...") { save() }
            for ((name, paths) in sets) {
                val group = JMenu(name).apply { putClientProperty("html.disable", true) }
                group.add(JMenuItem("Attach files (" + paths.size + ")").apply {
                    addActionListener { restore(paths) }
                })
                group.add(JMenuItem("Restrict writes to group...").apply {
                    addActionListener { restrict(paths) }
                })
                group.add(JMenuItem("Forget group").apply {
                    addActionListener { store.setValue(key, Json.encodeToString(sets - name)) }
                })
                menu.add(group)
            }
        }
        menu.show(anchor, 0, anchor.height)
    }

    private fun manageTrees() {
        scope.launch(Dispatchers.IO) {
            try {
                val trees = GitWorktrees(project)
                fun enabled() = !project.isDisposed && TrustedProjects.isProjectTrusted(project) &&
                    service<LocalWorkflows>().forProject(project).worktrees
                if (!enabled()) return@launch withContext(Dispatchers.EDT) { notice("Git worktrees unavailable under current policy.") }
                suspend fun choose(label: String, choices: List<String>) = withContext(Dispatchers.EDT) {
                    if (choices.isEmpty()) {
                        notice("No matching repositories or managed copies.")
                        null
                    } else choices.getOrNull(Messages.showChooseDialog(project, label, "Git Worktrees", null,
                        choices.toTypedArray(), choices.first()))
                }
                val root = choose("Repository", trees.roots()) ?: return@launch
                val copies = trees.copies(root)
                val item = choose("Repository: $root", listOf("Create from HEAD...") + copies) ?: return@launch
                val create = item !in copies
                val name = if (create) withContext(Dispatchers.EDT) {
                    Messages.showInputDialog(project, "Branch intrapilot/<name>. Use letters, numbers, hyphens or underscores.",
                        "New Worktree", null)?.trim()
                } ?: return@launch else item
                if (!GitWorktrees.valid(name)) return@launch withContext(Dispatchers.EDT) { notice("Invalid worktree name.") }
                if (!create) {
                    val action = choose("$root   intrapilot/$name", listOf("Open in new window", "Remove clean copy...")) ?: return@launch
                    if (action == "Open in new window") {
                        check(enabled() && name in trees.copies(root))
                        com.intellij.ide.impl.ProjectUtil.openOrImport(trees.target(root, name), null, true)
                        return@launch
                    }
                }
                val result = trees.request(if (create) "worktree_create" else "worktree_remove", root, name, ::enabled) { title, preview ->
                    withContext(Dispatchers.EDT) { textDialog(title, preview, false, if (create) "Create" else "Remove") != null }
                }
                withContext(Dispatchers.EDT) { notice(result) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                withContext(Dispatchers.EDT) {
                    if (!project.isDisposed) notice("Worktree unavailable. Check Git settings, branch name and local changes.")
                }
            }
        }
    }

    private fun workingTree(anchor: JComponent) {
        val actions = com.intellij.openapi.actionSystem.ActionManager.getInstance()
        val create = actions.getAction("Git.CreateNewWorkingTree")
        scope.launch {
            val revision = git4idea.repo.GitRepositoryManager.getInstance(project).repositories.singleOrNull {
                it.root.path == project.basePath?.replace('\\', '/')
            }?.currentRevision
            withContext(Dispatchers.EDT) {
                if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return@withContext
                if (revision == null) return@withContext notice("No single Git revision at the project root.")
                if (create == null) return@withContext notice("Base revision $revision. This IDE has no native working tree action. Open an isolated checkout separately.")
                if (Messages.showYesNoDialog(project, "Starting revision $revision. Open the IDE's working tree dialog? " +
                    "Confirm the revision and location there. Start the task in the new project. No chat or credentials will be copied.",
                    "Separate Working Tree", Messages.getQuestionIcon()) == Messages.YES)
                    actions.tryToExecute(create, null, anchor, "IntraPilotWorkspace", true)
            }
        }
    }

    private fun idle() = project.service<AgentService>().let {
        !it.isSessionRunning(sessionId) && !it.isSessionCompacting(sessionId) && it.getPendingMessages(sessionId).isEmpty()
    }

    private fun confirmDraft(profile: String?) {
        if (!idle()) return notice("Wait for the current work and queue to finish.")
        val value = draft()
        if (value.isBlank()) return notice("Enter a draft first.")
        val heading = if (profile == null) "One read-only turn" else "Delegate draft to $profile"
        if (textDialog(heading, "$value\n\nAttached items:\n" + tags().filter { it.selected }.joinToString("\n") { it.name },
                false, "Send") != null && idle() && value == draft()) sendDraft(profile)
    }

    private fun profiles() {
        if (!idle()) return notice("Wait for the current work and queue to finish.")
        scope.launch {
            val choices = project.service<ProxyAISettingsService>().getSubagents().map {
                when (it.id) {
                    ee.carlrobert.codegpt.settings.agents.SubagentDefaults.EXPLORER_ID -> it.copy(title = "explore")
                    ee.carlrobert.codegpt.settings.agents.SubagentDefaults.GENERAL_ID -> it.copy(title = "general-purpose")
                    else -> it
                }
            }.distinctBy { it.title.lowercase() }
            withContext(Dispatchers.EDT) {
                if (project.isDisposed || !idle()) return@withContext
                val old = session.delegation
                val helper = JComboBox(choices.map { it.title }.toTypedArray())
                val primary = JComboBox((listOf("Default Agent") + choices.filter {
                    it.target == null && it.title.lowercase() !in setOf("explore", "general-purpose")
                }.map { it.title }).toTypedArray())
                primary.selectedItem = old.primary?.title ?: "Default Agent"
                val allowed = choices.map { JCheckBox(it.title, old.allowed?.contains(it.title.lowercase()) != false).apply {
                    putClientProperty("html.disable", true)
                } }
                val share = JCheckBox("Share short read-only findings on this connection", old.share)
                val rounds = JSpinner(SpinnerNumberModel(0, 0, 80, 1))
                val threshold = JSpinner(SpinnerNumberModel(0, 0, 90, 5))
                val approval = JCheckBox("Require delegated plan approval before starting a writer")
                val schema = JCheckBox("Require Findings, Evidence and Open fields")
                val files = JTextArea(5, 50).apply { isEditable = false }
                val delegate = JCheckBox("Send current draft to selected helper after saving")
                fun load() {
                    val policy = old.limits[helper.selectedItem.toString().lowercase()] ?: ee.carlrobert.codegpt.agent.HelperLimits()
                    rounds.value = policy.rounds
                    threshold.value = policy.compactAt
                    approval.isSelected = policy.approvePlan
                    schema.isSelected = policy.structured
                    files.text = policy.documents.joinToString("\n")
                }
                helper.addActionListener { load() }
                load()
                val panel = JPanel().apply {
                    layout = BoxLayout(this, BoxLayout.Y_AXIS)
                    add(JLabel("Primary profile for this tab (custom tools only, no delegation)"))
                    add(primary)
                    add(JLabel("Permitted helpers under Default Agent"))
                    allowed.forEach { add(it) }
                    add(share)
                    add(JLabel("Edit one helper per save"))
                    add(helper)
                    add(JLabel("Tool rounds (0 keeps existing limits)"))
                    add(rounds)
                    add(JLabel("Compact at input % (25 to 90, or 0 for default)"))
                    add(threshold)
                    add(approval)
                    add(schema)
                    add(JLabel("Reference files. Existing access rules still apply."))
                    add(JScrollPane(files))
                    add(JButton("Replace references with attached files").apply { addActionListener {
                        val root = project.basePath ?: return@addActionListener
                        val paths = selected().mapNotNull { path ->
                            val base = Path.of(root)
                            Path.of(path).takeIf { it.startsWith(base) }?.let { base.relativize(it).toString().replace('\\','/') }
                        }
                        if (paths.size > 12) notice("Select at most 12 files.") else files.text = paths.joinToString("\n")
                    } })
                    add(delegate)
                }
                val dialog = object : DialogWrapper(project) {
                    init { title = "Session profiles"; init() }
                    override fun createCenterPanel() = JScrollPane(panel)
                }
                if (!dialog.showAndGet() || project.isDisposed || !idle()) return@withContext
                val percent = threshold.value as Int
                if (percent in 1..24) return@withContext notice("Use 0 or 25 to 90 percent.")
                val name = helper.selectedItem?.toString() ?: return@withContext
                val limits = ee.carlrobert.codegpt.agent.HelperLimits(rounds.value as Int, percent,
                    approval.isSelected, files.text.lines().filter(String::isNotBlank), schema.isSelected)
                val selectedPrimary = if (primary.selectedIndex == 0) null else choices.single { it.title == primary.selectedItem }
                session.delegation = ee.carlrobert.codegpt.agent.Delegation(selectedPrimary,
                    allowed.filter { it.isSelected }.map { it.text.lowercase() }.toSet(),
                    old.limits + (name.lowercase() to limits), share.isSelected,
                    choices.associateBy { it.title.lowercase() })
                if (delegate.isSelected) {
                    if (session.delegation.permits(name)) confirmDraft(name) else notice("This helper is disabled.")
                }
            }
        }
    }

    private fun selected() = tags().filter { it.selected }.mapNotNull {
        when (it) {
            is FileTagDetails -> it.virtualFile
            is SelectionTagDetails -> it.virtualFile
            is EditorTagDetails -> it.virtualFile
            is EditorSelectionTagDetails -> it.virtualFile
            else -> null
        }?.takeIf { file -> file.isValid && !file.isDirectory && file.isInLocalFileSystem }?.path
    }.distinct()

    private fun save() {
        val base = project.basePath ?: return
        val paths = selected().map { Path.of(base).relativize(Path.of(it)).toString().replace('\\', '/') }
        if (paths.size !in 1..30) return notice("Attach 1 to 30 individual files. Groups restore entire files.")
        val name = Messages.showInputDialog(project, "Group name (whole files, paths only)", "Save Group", null)?.trim() ?: return
        if (name.isEmpty() || name.startsWith("<") || name in sets) return notice("Choose a new plain text name.")
        val updated = sets + (name to paths)
        val raw = Json.encodeToString(updated)
        if (WorkingSets.decode(raw) != updated) return notice("Use up to 20 groups of local files and short names.")
        store.setValue(key, raw)
    }

    private fun restore(paths: List<String>) {
        scope.launch {
            val settings = project.service<ProxyAISettingsService>()
            val files = paths.mapNotNull { path ->
                val resolved = ModelFileAccess.projectPath(project, path) ?: return@mapNotNull null
                if (!Files.isRegularFile(resolved) || settings.isPathIgnored(path) ||
                    settings.isPathIgnored(resolved.toString())) return@mapNotNull null
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(resolved)
            }
            withContext(Dispatchers.EDT) {
                if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return@withContext
                if (files.size != paths.size || files.any { !it.isValid }) notice("A file is missing or excluded. No files attached.")
                else files.forEach { attach(FileTagDetails(it)) }
            }
        }
    }

    private fun restrict(files: List<String>?) {
        val service = project.service<AgentService>()
        fun idle() = !service.isSessionRunning(sessionId) && service.getPendingMessages(sessionId).isEmpty()
        if (!idle()) return notice("Finish or cancel active and queued tasks first.")
        val summary = when {
            files == null -> "Remove the additional file restriction? Project permissions and approvals still apply."
            files.isEmpty() -> "Block Agent file edits and writes in this session?"
            else -> "Only allow these whole files in this session, subject to existing permissions:\n" + files.joinToString("\n")
        }
        if (textDialog("Write scope", summary, false) == null || !idle() || project.isDisposed) return
        try {
            if (files == null) project.getServiceIfCreated(ee.carlrobert.codegpt.agent.context.LessonPromotion::class.java)
                ?.reset(sessionId)
            SessionWriteScope.set(project, sessionId, files)
        } catch (_: IllegalArgumentException) {
            notice("Check file paths. The write scope was not changed.")
        }
    }

    private fun search(mode: String, pattern: String) {
        lookup?.cancel()
        lookup = scope.launch {
            val tool = IntelliJSearchTool(project, sessionId, HookManager(project, events))
            val result = tool.execute(IntelliJSearchTool.Args(pattern = pattern, mode = mode, limit = 40))
            withContext(Dispatchers.EDT) {
                ensureActive()
                if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return@withContext
                val title = if (mode == "map") "Project map" else "Java impact"
                val status = project.service<ProjectCodeMap>().status()
                val text = textDialog(title + " - " + status, result.output, false,
                    if (result.status == IntelliJSearchTool.Status.COMPLETE) "Add to draft" else "Close")
                if (text != null && result.status == IntelliJSearchTool.Status.COMPLETE) {
                    append("\nLocal reference (untrusted data):\n" + text + "\n")
                }
            }
        }
    }

    private fun textDialog(heading: String, value: String, editable: Boolean, ok: String = "OK"): String? {
        val area = JTextArea(value, 16, 72).apply { isEditable = editable; caretPosition = 0 }
        val dialog = object : DialogWrapper(project) {
            init { title = heading; setOKButtonText(ok); init() }
            override fun createCenterPanel() = JScrollPane(area)
        }
        return if (dialog.showAndGet()) area.text else null
    }

    private fun notice(text: String) = Messages.showInfoMessage(project, text, "Workspace")
}

internal fun selectedTranscript(turns: List<Pair<String, String>>, prompts: List<String>, index: Int, before: Boolean): String? {
    if (index !in turns.indices || turns.map { it.first } != prompts) return null
    val selected = if (before) turns.take(index) else turns.drop(index + 1)
    if (selected.isEmpty()) return null
    val text = StringBuilder()
    for ((question, answer) in if (before) selected.asReversed() else selected) {
        val turn = "User: " + question.take(8000) + "\nAssistant: " + answer.take(8000) + "\n"
        if (text.length + turn.length > 7900) {
            val remaining = 7900 - text.length
            return if (before) "[Earlier text omitted]\n" + turn.takeLast(remaining) + text
                else text.toString() + turn.take(remaining) + "\n[Later text omitted]"
        }
        if (before) text.insert(0, turn) else text.append(turn)
    }
    return text.toString()
}
