package ee.carlrobert.codegpt.integrations

import ee.carlrobert.codegpt.ui.PilotIcon
import com.intellij.openapi.components.service
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.credentials.CredentialsStore
import java.time.ZonedDateTime
import java.util.UUID
import javax.swing.*

class WorkflowConfigurable(private val project: Project) : Configurable {
    private val store get() = service<LocalWorkflows>()
    private val ide = JCheckBox("Enable IDE navigation, Git, Shelf, changelists and debugger in Build")
    private val worktrees = JCheckBox("Manage isolated Git worktrees with approval")
    private val writers = JCheckBox("Include coding agents on separate files. Review each change in order.")
    private val readers = com.intellij.openapi.ui.ComboBox(arrayOf(1, 2, 3))
    private val background = JCheckBox("Allow background commands until stopped or the chat closes")
    private val terminal = JCheckBox("Offer shell commands with approval for every command")
    private val scheduling = JCheckBox("Run scheduled prompts while this project is open")
    private val apps = DefaultListModel<NamedApp>()
    private val jobs = DefaultListModel<ScheduledPrompt>()
    private val tokens = mutableMapOf<String, CharArray>()
    private var initial = WorkflowOptions()

    override fun getDisplayName() = "Workflows"

    override fun createComponent(): JComponent {
        reset()
        terminal.addActionListener {
            background.isEnabled = terminal.isSelected
            if (!terminal.isSelected) background.isSelected = false
        }
        val services = JBList(apps)
        val tasks = JBList(jobs)
        fun button(text: String, action: () -> Unit) = JButton(text, when (text) {
            "Edit" -> PilotIcon.EDIT
            "Remove" -> com.intellij.icons.AllIcons.General.Remove
            "Run now" -> PilotIcon.RUN
            else -> PilotIcon.NEW
        }).apply { addActionListener { action() } }
        fun bar(vararg buttons: JButton) = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEADING, 4, 0)).apply {
            buttons.forEach { add(it) }
        }
        return FormBuilder.createFormBuilder()
            .addComponent(JLabel("IntelliJ IDEA", com.intellij.icons.AllIcons.Actions.StartDebugger, SwingConstants.LEADING))
            .addComponent(ide)
            .addComponent(worktrees)
            .addLabeledComponent("Parallel subagents", readers)
            .addComponent(writers)
            .addComponent(JLabel("Set permissions in Agent. Running code can access the network."))
            .addSeparator()
            .addComponent(JLabel("Terminal", PilotIcon.RUN, SwingConstants.LEADING))
            .addComponent(terminal)
            .addComponent(background)
            .addComponent(JLabel("Commands can access files and networks outside approved apps."))
            .addSeparator()
            .addComponent(JLabel("Approved apps", PilotIcon.CATEGORY, SwingConstants.LEADING))
            .addComponent(JLabel("Private HTTPS APIs. Confirm each request. Managed policies apply."))
            .addComponent(JBScrollPane(services).apply { preferredSize = JBUI.size(460, 100) })
            .addComponent(bar(button("Add app") { editApp(-1) },
                button("Edit") { if (services.selectedIndex >= 0) editApp(services.selectedIndex) },
                button("Remove") { if (services.selectedIndex >= 0) {
                    tokens.remove(apps.remove(services.selectedIndex).id)?.fill(' ')
                } }))
            .addSeparator()
            .addComponent(JLabel("Scheduled prompts", PilotIcon.HISTORY, SwingConstants.LEADING))
            .addComponent(scheduling)
            .addComponent(JLabel("Missed runs wait for you. Run now starts one new turn."))
            .addComponent(JBScrollPane(tasks).apply { preferredSize = JBUI.size(460, 120) })
            .addComponent(bar(button("Add schedule") { editJob(-1) },
                button("Edit") { if (tasks.selectedIndex >= 0) editJob(tasks.selectedIndex) },
                button("Remove") { if (tasks.selectedIndex >= 0) jobs.remove(tasks.selectedIndex) },
                button("Run now") {
                    val job = tasks.selectedValue ?: return@button
                    if (isModified()) Messages.showInfoMessage(project, "Apply changes first.", displayName)
                    else if (Messages.showYesNoDialog(project, "Run the selected prompt once?", "Run Now",
                            Messages.getQuestionIcon()) == Messages.YES) {
                        if (!project.service<PromptScheduler>().launchTask(job, true))
                            Messages.showInfoMessage(project, "Check project trust, model, schedule and active runs.", displayName)
                        reset()
                    }
                }))
            .addComponentFillVertically(JPanel(), 0).panel.apply { border = JBUI.Borders.empty(8) }
    }

    private fun dialog(caption: String, content: JComponent, acceptDraft: () -> Unit) {
        object : DialogWrapper(project) {
            init { title = caption; init() }
            override fun createCenterPanel() = content
            override fun doOKAction() {
                try { acceptDraft() } catch (_: Exception) {
                    setErrorText("Check the required fields, format and unique name.")
                    return
                }
                super.doOKAction()
            }
        }.show()
    }

    private fun signIn(auth: AppAuthorization, destination: String): CharArray {
        val login = auth.Login()
        val link = JTextArea(login.link, 5, 46).apply { isEditable = false; lineWrap = true }
        val response = JBPasswordField()
        val panel = FormBuilder.createFormBuilder()
            .addLabeledComponent("Open this URL in your organization browser", JBScrollPane(link))
            .addLabeledComponent("Paste the complete callback URL", response)
            .addComponent(JLabel("Exchange code at " + auth.tokenUrl))
            .addComponent(JLabel("Authorize access to " + destination)).panel
        val accepted = object : DialogWrapper(project) {
            init { title = "Authorize with PKCE"; init() }
            override fun createCenterPanel() = panel
        }.showAndGet()
        require(accepted)
        val body = try { login.exchange(String(response.password)) } finally { response.text = "" }
        fun verify() {
            check(!project.isDisposed && com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project))
            check(WorkflowTool.unmanaged())
            val permission = project.service<ee.carlrobert.codegpt.settings.ProxyAISettingsService>()
            check(permission.permissionFor("Workflow", auth.tokenUrl) != ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision.DENY)
        }
        var result: CharArray? = null
        com.intellij.openapi.progress.ProgressManager.getInstance().runProcessWithProgressSynchronously(
            Runnable {
                result = runCatching {
                    kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                        kotlinx.coroutines.withTimeout(30000L) {
                            auth.grant(IntegrationReader.exchange(auth, body, null, ::verify)).store().toCharArray()
                        }
                    }
                }.getOrNull()
            }, "Authorizing Application", false, project)
        return requireNotNull(result)
    }

    private fun editApp(index: Int) {
        val old = if (index >= 0) apps[index] else null
        val name = JTextField(old?.name.orEmpty(), 34)
        val base = JTextField(old?.base.orEmpty())
        val description = JTextField(old?.description.orEmpty())
        val password = JBPasswordField()
        val mode = JComboBox(arrayOf("Bearer token", "OAuth client credentials", "OAuth authorization code (PKCE)"))
        mode.selectedIndex = when (old?.oauth?.interactive) { null -> 0; false -> 1; true -> 2 }
        val tokenUrl = JTextField(old?.oauth?.tokenUrl.orEmpty())
        val client = JTextField(old?.oauth?.client.orEmpty())
        val scope = JTextField(old?.oauth?.scope.orEmpty())
        val authorize = JTextField(old?.oauth?.authorizeUrl.orEmpty())
        val redirect = JTextField(old?.oauth?.redirect.orEmpty())
        val login = JCheckBox("Sign in again")
        fun fields() {
            listOf(tokenUrl, client, scope).forEach { it.isEnabled = mode.selectedIndex != 0 }
            listOf(authorize, redirect, login).forEach { it.isEnabled = mode.selectedIndex == 2 }
            password.isEnabled = mode.selectedIndex != 2
        }
        mode.addActionListener { fields() }
        fields()
        val write = JCheckBox("Allow POST with preview", old?.write == true)
        val update = JCheckBox("Allow PUT and PATCH with preview", old?.update == true)
        val enabled = JCheckBox("Enable this connection", old?.enabled ?: true)
        val panel = FormBuilder.createFormBuilder().addLabeledComponent("Name", name)
            .addLabeledComponent("HTTPS base URL", base).addLabeledComponent("Authentication", mode)
            .addLabeledComponent("Bearer token or client secret", password)
            .addTooltip("Leave blank to retain an unchanged credential.")
            .addLabeledComponent("OAuth token HTTPS URL", tokenUrl)
            .addLabeledComponent("Client ID", client).addLabeledComponent("Scopes", scope)
            .addLabeledComponent("Authorization HTTPS URL", authorize)
            .addLabeledComponent("Registered HTTPS callback", redirect).addComponent(login)
            .addLabeledComponent("API hint for the model", description)
            .addTooltip("Describe paths only. Never put credentials in the hint.")
            .addComponent(write).addComponent(update).addComponent(enabled).panel
        dialog("Approve App", panel) {
            val label = name.text.trim()
            require(label.matches(Regex("[a-zA-Z][a-zA-Z0-9_-]{0,39}")) &&
                (0 until apps.size()).none { it != index && apps[it].name.equals(label, true) })
            val url = IntegrationPolicy.parseBase(base.text.trim()).toASCIIString()
            val hint = description.text.trim()
            require(hint.length <= 240 && hint.none { it.isISOControl() })
            val auth = if (mode.selectedIndex == 0) null else AppAuthorization(tokenUrl.text.trim(),
                client.text.trim(), scope.text.trim(), if (authorize.isEnabled) authorize.text.trim() else "",
                if (redirect.isEnabled) redirect.text.trim() else "").also { it.validate() }
            val unchanged = old != null && old.base == url && old.name == label && old.oauth == auth
            val secret = if (auth?.interactive == true) {
                if (unchanged && !login.isSelected) charArrayOf() else signIn(auth, url)
            } else password.password.also { value ->
                require(value.isEmpty() && unchanged || value.size in 8..4096 && value.all { it in '!'..'~' })
            }
            val id = if (unchanged) requireNotNull(old).id else UUID.randomUUID().toString()
            if (secret.isNotEmpty()) {
                require(!hint.contains(String(secret)) && !label.contains(String(secret)) && !url.contains(String(secret)))
                tokens.put(id, secret)?.fill(' ')
            }
            val app = NamedApp(label, url, id, old?.binding.orEmpty(), write.isSelected, enabled.isSelected, hint, update.isSelected, auth)
            if (index == -1) apps.addElement(app) else apps.set(index, app)
        }
        password.text = ""
    }

    private fun editJob(index: Int) {
        val old = if (index >= 0) jobs[index] else null
        val name = JTextField(old?.name.orEmpty(), 35)
        val cron = JTextField(old?.cron ?: "0 23 * * *")
        val category = JTextField(old?.category.orEmpty())
        val prompt = JTextArea(old?.prompt.orEmpty(), 6, 36).apply { lineWrap = true; wrapStyleWord = true }
        val enabled = JCheckBox("Enabled", old?.enabled ?: true)
        val now = ZonedDateTime.now()
        val panel = FormBuilder.createFormBuilder().addLabeledComponent("Name", name)
            .addLabeledComponent("Cron", cron).addTooltip("Minute hour day month weekday (0 = Sunday). " + now.zone)
            .addLabeledComponent("Category", category).addLabeledComponent("Prompt", JBScrollPane(prompt))
            .addTooltip("Stored locally. No credentials. App requests still need approval.")
            .addComponent(enabled).panel
        dialog("Schedule Prompt", panel) {
            val label = name.text.trim()
            require((0 until jobs.size()).none { it != index && jobs[it].name == label })
            val task = ScheduledPrompt(label, cron.text.trim(), prompt.text.trim(), category.text.trim(),
                now.zone.id, CronRule(cron.text.trim()).next(ZonedDateTime.now(now.zone)), old?.missed ?: 0, enabled.isSelected)
            task.validate()
            if (index == -1) jobs.addElement(task) else jobs.set(index, task)
        }
    }

    private fun <T> DefaultListModel<T>.items() = (0 until size()).map { get(it) }
    override fun isModified() = worktrees.isSelected != initial.worktrees || background.isSelected != initial.background ||
        writers.isSelected != initial.parallelWriters || readers.selectedItem != initial.parallelReaders || ide.isSelected != initial.ide || terminal.isSelected != initial.terminal || scheduling.isSelected != initial.scheduling ||
        apps.items() != initial.apps || jobs.items() != initial.jobs || tokens.isNotEmpty()

    override fun apply() {
        if (!isModified()) return
        val current = store.forProject(project)
        if (initial != current) throw ConfigurationException("Workflow state changed. Reset to reload it.")
        val approved = apps.items().map { app ->
            val secret = tokens[app.id] ?: return@map app
            CredentialsStore.setCredential(app.credential, String(secret))
            app.copy(binding = CredentialsStore.bindingId(app.credential) ?: throw ConfigurationException("Token unavailable."))
        }
        store.update(project) {
            if (it != current) throw ConfigurationException("Workflow state changed. Reset to reload it.")
            WorkflowOptions(terminal.isSelected, scheduling.isSelected, approved, jobs.items(), ide.isSelected,
                worktrees.isSelected, terminal.isSelected && background.isSelected, readers.selectedItem as Int, writers.isSelected)
        }
        if (!terminal.isSelected || !background.isSelected) project.getServiceIfCreated(TerminalJobs::class.java)?.stopAll()
        current.apps.filter { previous -> approved.none { it.id == previous.id } }.forEach {
            CredentialsStore.setCredential(it.credential, null)
        }
        reset()
    }

    override fun reset() {
        disposeUIResources()
        initial = store.forProject(project)
        ide.isSelected = initial.ide
        worktrees.isSelected = initial.worktrees
        writers.isSelected = initial.parallelWriters
        readers.selectedItem = initial.parallelReaders.coerceIn(1, 3)
        background.isSelected = initial.background && initial.terminal
        background.isEnabled = initial.terminal
        terminal.isSelected = initial.terminal
        scheduling.isSelected = initial.scheduling
        apps.clear()
        apps.addAll(initial.apps)
        jobs.clear()
        jobs.addAll(initial.jobs)
    }

    override fun disposeUIResources() {
        tokens.values.forEach { it.fill(' ') }
        tokens.clear()
    }
}
