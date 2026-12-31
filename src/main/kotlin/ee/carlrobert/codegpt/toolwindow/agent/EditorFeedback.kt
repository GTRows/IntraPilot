package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.agent.JavaCheckPlan
import ee.carlrobert.codegpt.agent.JavaCheckResult
import ee.carlrobert.codegpt.agent.rollback.RollbackService
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.*

internal data class CheckRow(val plan: JavaCheckPlan, val status: String) {
    override fun toString() = (plan.testClass.ifBlank { "Compile" }) + " | " + status

    companion object {
        fun from(plan: JavaCheckPlan, result: JavaCheckResult): CheckRow {
            val status = when (result.summary.substringBefore('\n')) {
                "Compilation and test passed.", "Compilation passed." -> "Passed"
                "Compilation passed. Test failed." -> "Failed"
                "Compilation failed." -> "Compilation failed"
                "Check timed out or exceeded container limits." -> "Timed out or limited"
                else -> "Unconfirmed"
            }
            return CheckRow(plan, status)
        }
    }
}

internal fun consoleLocations(input: String, files: Collection<String>): List<String> {
    if (input.length > 32_768) return emptyList()
    val names = files.groupBy { it.substringAfterLast('/') }
    val frames = Regex("""(?:^|\()([a-zA-Z_][A-Za-z0-9_]*\.java):([1-9]\d{0,6})(?=[:)])""")
    return input.lineSequence().mapNotNull { row ->
        val match = frames.find(row.trimStart()) ?: return@mapNotNull null
        val name = match.groupValues[1]
        if (names[name]?.distinct()?.size == 1) name + ":" + match.groupValues[2] else null
    }.distinct().take(20).toList()
}

internal data class Reproduction(
    val finding: String, val example: String, val expected: String, val status: String
) {
    override fun toString() = "[$status] " + finding.take(60)
}

internal class EditorFeedback(
    private val project: Project, private val session: String, private val scope: CoroutineScope,
    private val attach: (String) -> Unit, private val plan: (String) -> Unit
) {
    private val checks = mutableListOf<CheckRow>()
    private val reproductions = mutableListOf<Reproduction>()
    private val changes = EditorChanges(project, session, scope, attach)

    fun show(anchor: JComponent) {
        if (project.isDisposed || !scope.isActive || !TrustedProjects.isProjectTrusted(project)) return
        val menu = JPopupMenu()
        fun entry(label: String, action: () -> Unit) {
            menu.add(JMenuItem(label).apply { addActionListener { action() } })
        }
        entry("Git changes to Plan...") { background { GitPlanReview(project, plan).choose() } }
        entry("Review new IDE errors...") { background {
            val snapshot = project.service<RollbackService>().getSnapshot(session)
            val diffs = snapshot?.let { project.service<RollbackService>().getRunDiffs(it.runId) }.orEmpty()
            val summary = EditDiagnostics.compare(project, diffs)
            withContext(Dispatchers.EDT) { details("Errors since approved changes", summary) }
        } }
        entry("Review Java signature changes...") { background { changes.linked() } }
        entry("Preview Java rename at caret...") { background { changes.rename() } }
        entry("Preview Java Extract Method from selection...") { background { changes.extractMethod() } }
        entry("Preview Java Change Signature at caret...") { background { changes.changeSignature() } }
        menu.addSeparator()
        entry("Add recent test statuses...") {
            val tests = checks.filter { it.plan.testClass.isNotBlank() && eligible(it.plan) }
            select("Test names and status only", tests, "Local test outcomes")
        }
        entry("Explain console locations...") { console() }
        entry("Reproduction notes...") { reproduction() }
        menu.show(anchor, 0, anchor.height)
    }

    private fun eligible(plan: JavaCheckPlan) = plan.paths.all { feedbackPath(project, it) != null }

    private fun background(action: suspend () -> Unit) {
        scope.launch(Dispatchers.IO) {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cancelled: ProcessCanceledException) {
                throw cancelled
            } catch (_: Exception) {
                withContext(Dispatchers.EDT) {
                    if (!project.isDisposed) notice("Unavailable. Check project trust, permissions, local revisions and indexing.")
                }
            }
        }
    }

    fun recordCheck(plan: JavaCheckPlan, result: JavaCheckResult) {
        checks.add(0, CheckRow.from(plan, result))
        if (checks.size > 12) checks.removeAt(checks.lastIndex)
    }

    fun checkOptions(files: JTextArea, main: JTextField, image: JTextField): JComponent =
        JPanel(GridLayout(0, 1)).apply {
            add(JLabel("The container gets these saved files via stdin. No host mounts, image pulls or container networking."))
            add(JLabel("Host Docker and IDE network policies are independent. The local image must be trusted."))
            add(JLabel("Read-only root, temporary workspace, 1 CPU, 512 MiB memory, 35 second command limit."))
            add(JButton("Reuse a previous file set...").apply {
                isEnabled = checks.isNotEmpty()
                addActionListener {
                    val choices = checks.mapIndexed { index, row -> (index + 1).toString() + ". " + row +
                        " | " + row.plan.paths.size + " files" }.toTypedArray()
                    val choice = reviewChoice(project, "Review files and image before running.", "Recent checks in this tab", choices)
                    val previous = checks.getOrNull(choice)?.plan ?: return@addActionListener
                    files.text = previous.paths.joinToString("\n")
                    image.text = previous.image
                    main.text = previous.testClass
                }
            })
        }

    private fun notice(text: String) = Messages.showInfoMessage(project, text, "Editor feedback")

    private fun details(heading: String, text: String) {
        object : DialogWrapper(project) {
            init {
                title = heading
                setOKButtonText("Close")
                init()
            }
            override fun createCenterPanel() = JBScrollPane(JTextArea(text, 18, 75).apply {
                isEditable = false
                caretPosition = 0
            })
        }.show()
    }

    private fun select(heading: String, rows: List<Any>, prompt: String) {
        if (rows.isEmpty()) return notice("No matching results in this tab.")
        val list = JList(rows.toTypedArray())
        val dialog = object : DialogWrapper(project) {
            init {
                title = heading
                setOKButtonText("Add selected to draft")
                init()
            }
            override fun createCenterPanel() = JBScrollPane(list).apply { preferredSize = JBUI.size(550, 230) }
        }
        if (dialog.showAndGet() && !list.isSelectionEmpty && scope.isActive && TrustedProjects.isProjectTrusted(project))
            attach(prompt + " (untrusted data):\n" + list.selectedValuesList.joinToString("\n"))
    }

    private fun console() {
        if (checks.isEmpty()) return notice("Run Check Java first to identify eligible file names.")
        val input = JTextArea(12, 64)
        val dialog = object : DialogWrapper(project) {
            init {
                title = "Paste selected Java stack frames or compiler locations"
                setOKButtonText("Preview file names and lines")
                init()
            }
            override fun createCenterPanel() = JPanel(BorderLayout()).apply {
                add(JLabel("Only names from recent Check Java selections are eligible. Limit 32,768 characters."), BorderLayout.NORTH)
                add(JBScrollPane(input))
            }
        }
        if (!dialog.showAndGet()) return
        val locations = consoleLocations(input.text, checks.filter { eligible(it.plan) }.flatMap { it.plan.paths })
        input.text = ""
        select("Select sanitized locations", locations, "Explain these Java error locations")
    }

    private fun reproduction() {
        val existing = JComboBox((listOf("New finding") + reproductions.map { it.toString() }).toTypedArray())
        val finding = JTextField()
        val example = JTextArea(5, 55)
        val expected = JTextArea(3, 55)
        val state = JComboBox(arrayOf("Unverified", "Reproduced", "Verified fixed", "Could not reproduce"))
        existing.addActionListener {
            val selected = reproductions.getOrNull(existing.selectedIndex - 1)
            finding.text = selected?.finding.orEmpty()
            example.text = selected?.example.orEmpty()
            expected.text = selected?.expected.orEmpty()
            state.selectedIndex = 0
            if (selected != null) state.selectedItem = selected.status
        }
        object : DialogWrapper(project) {
            init {
                title = "Synthetic reproduction notes for this tab"
                setOKButtonText("Save in this tab")
                init()
            }
            override fun createCenterPanel() = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(existing)
                add(JLabel("Finding"))
                add(finding)
                add(JLabel("Synthetic example and steps"))
                add(JBScrollPane(example))
                add(JLabel("Expected outcome"))
                add(JBScrollPane(expected))
                add(JLabel("Your verification status"))
                add(state)
            }
            override fun doOKAction() {
                if (finding.text.isBlank() || finding.text.length > 180 ||
                    listOf(example.text, expected.text).any { it.isBlank() || it.length > 2000 }) {
                    setErrorText("Enter a short finding and both details (up to 2,000 characters each).")
                    return
                }
                val item = Reproduction(finding.text, example.text, expected.text, state.selectedItem.toString())
                if (existing.selectedIndex > 0) reproductions[existing.selectedIndex - 1] = item
                else if (reproductions.size < 32) reproductions.add(item)
                else return setErrorText("This tab already has 32 notes.")
                super.doOKAction()
            }
        }.show()
    }
}
