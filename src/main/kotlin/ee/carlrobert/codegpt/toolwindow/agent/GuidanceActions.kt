package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import ee.carlrobert.codegpt.agent.GuidanceAudit
import ee.carlrobert.codegpt.agent.ProjectGuidance
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.DiffViewAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path
import javax.swing.*

internal class GuidanceActions(
    private val project: Project,
    private val sessionId: String,
    private val scope: CoroutineScope,
    private val temporary: Boolean,
    private val selected: () -> List<String>,
    private val append: (String) -> Unit
) {
    private fun available() = !project.isDisposed && project.basePath != null && TrustedProjects.isProjectTrusted(project)

    fun addTo(menu: JPopupMenu) {
        val group = JMenu("Project guidance")
        menu.add(group)
        fun action(label: String, block: () -> Unit) {
            group.add(JMenuItem(label).apply { addActionListener { if (available()) block() } })
        }
        action("Choose rule directory for this tab...") { directory() }
        action("View sources and token budget...") {
            inspect({
                val snapshot = ProjectGuidance.preview(project, sessionId)
                snapshot.report + "\n" + snapshot.context(true).orEmpty()
            }) { text("Project guidance", it, false) }
        }
        action("Check conflicts and local links...") {
            inspect({ GuidanceAudit.check(project, sessionId) }) { text("Guidance checks", it, false) }
        }
        action("Test a permission without running a tool...") { permission() }
        if (temporary) {
            group.add(JMenuItem("Memory unavailable in temporary chats").apply { isEnabled = false })
            return
        }
        group.addSeparator()
        for ((feature, label) in listOf(FeatureType.CHAT to "Chat", FeatureType.INLINE_EDIT to "Inline Edit")) {
            val item = JCheckBoxMenuItem("Include approved project rules in $label", ProjectGuidance.enabled(project, feature))
            item.addActionListener { if (available()) ProjectGuidance.toggle(project, feature, item.isSelected) }
            group.add(item)
        }
        action("Edit or clear local memory...") { memory() }
        action("Preview an AGENTS.md addition...") { propose() }
    }

    private fun <T> inspect(operation: () -> T, display: (T) -> Unit) {
        scope.launch(Dispatchers.IO) {
            if (!available()) return@launch
            val result = operation()
            withContext(Dispatchers.EDT) {
                ensureActive()
                if (available()) display(result)
            }
        }
    }

    private fun directory() {
        val initial = ProjectGuidance.directory(project, sessionId) ?: selected().singleOrNull()?.let {
            val base = Path.of(requireNotNull(project.basePath))
            val folder = Path.of(it).parent ?: return@let null
            if (folder.startsWith(base)) base.relativize(folder).joinToString("/") else null
        }.orEmpty()
        val value = Messages.showInputDialog(project,
            "Relative directory for additional AGENTS.md files. Clear to use the root only.",
            "Directory Rules", null, initial, null)?.trim() ?: return
        inspect({
            if (ProjectGuidance.selectDirectory(project, sessionId, value))
                ProjectGuidance.preview(project, sessionId).report else "Directory missing, excluded or too deep."
        }) { text("Directory rules for new requests", it, false) }
    }

    private fun permission() {
        val tools = JComboBox(AgentOperation.entries.toTypedArray())
        val target = JTextField(34)
        val dialog = object : DialogWrapper(project) {
            init {
                title = "Test Permission"
                setOKButtonText("Check")
                init()
            }

            override fun createCenterPanel() = JPanel(java.awt.GridLayout(0, 1)).apply {
                add(tools)
                add(JLabel("Sample project path or tool target"))
                add(target)
            }
        }
        if (!dialog.showAndGet()) return
        val tool = tools.selectedItem as? AgentOperation ?: return
        val input = target.text.trim()
        if (input.isBlank() || input.length > 512) return
        inspect({ GuidanceAudit.permission(project, sessionId, tool, input) }) {
            text("Permission for ${tool.tool}", it, false)
        }
    }

    private fun memory() {
        val profile = Messages.showInputDialog(project,
            "Agent profile name. Use main for the primary agent.", "Local Memory", null, "main", null)
            ?.trim() ?: return
        val current = ProjectGuidance.memory(project, sessionId, profile).orEmpty()
        val value = text("Approved notes for $profile - included in future requests. Clear to forget.",
            current, true, "Save locally") ?: return
        if (!ProjectGuidance.saveMemory(project, sessionId, profile, value))
            Messages.showWarningDialog(project, "Use a valid profile and up to 4096 characters in an active saved chat.", "Local Memory")
    }

    private fun propose() {
        val addition = text("Paste a selected chat passage or type a rule", "", true, "Preview")
            ?.trim()?.takeIf { it.length in 1..4096 } ?: return
        inspect({ ProjectGuidance.read(project, "AGENTS.md", preserve = true) }) { before ->
            if (before == null) {
                Messages.showInfoMessage(project, "A readable, existing AGENTS.md is required.", "Rule Proposal")
                return@inspect
            }
            val after = before + (if (before.endsWith('\n')) "" else "\n") + addition + "\n"
            val review = object : DialogWrapper(project) {
                init {
                    title = "Review AGENTS.md proposal"
                    setOKButtonText("Add request to draft")
                    init()
                }

                override fun createCenterPanel(): JComponent {
                    val panel = com.intellij.diff.DiffManager.getInstance().createRequestPanel(project, disposable, null)
                    panel.setRequest(DiffViewAction.snapshotRequest(project, "AGENTS.md", before, after, "AGENTS.md"))
                    return panel.component.apply { preferredSize = com.intellij.util.ui.JBUI.size(800, 480) }
                }
            }
            if (review.showAndGet() && available()) {
                append("\nPropose this addition at the end of AGENTS.md. Check the current file and request exact approval.\n$addition\n")
            }
        }
    }

    private fun text(heading: String, initial: String, editable: Boolean, ok: String = "Close"): String? {
        val area = JTextArea(initial, 18, 72).apply {
            isEditable = editable
            caretPosition = 0
            lineWrap = true
            wrapStyleWord = true
        }
        val dialog = object : DialogWrapper(project) {
            init {
                title = heading
                setOKButtonText(ok)
                init()
            }

            override fun createCenterPanel() = JScrollPane(area)
        }
        return if (dialog.showAndGet() && available()) area.text else null
    }
}