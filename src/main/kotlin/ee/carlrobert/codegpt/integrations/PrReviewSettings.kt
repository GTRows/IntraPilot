package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.components.*
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.FormBuilder
import java.awt.FlowLayout
import javax.swing.*

internal enum class ReviewDepth { QUICK, STANDARD, DEEP, CUSTOM }

internal data class ReviewOptions(
    var depth: ReviewDepth = ReviewDepth.DEEP,
    var language: String = "English",
    var knowledge: String = "",
    var rules: String = "",
    var levels: List<String> = Severity.entries.map { it.name },
    var related: Boolean = true,
    var callers: Boolean = true,
    var tests: Boolean = true,
    var verify: Boolean = true,
    var inline: Boolean = true,
    var summary: Boolean = true,
    var commentFormat: String = "**[{severity}] {title}**\n\n**Impact** {impact}\n\n**Evidence** {evidence}\n\n**Suggestion** {fix}\n\n_{category}_",
    var summaryFormat: String = "## IntraPilot review\n\n{result}\n\n{coverage}\n\n{counts}\n\n{changes}\n\n{tests}",
    var ruleId: String = "review",
    var ruleVersion: String = "1",
    var ruleLanguage: String = "*",
    var mode: ReviewMode = ReviewMode.OFF,
    var exclusions: String = "",
    var highConfidence: Boolean = false,
    var crossRepo: Boolean = false,
    var jira: String = "",
    var jiraProject: String = "",
    var authorization: String = ""
) {
    fun ignored(path: String) = exclusions.split(',').any {
        val pattern = it.trim()
        when {
            pattern.startsWith("*.") -> path.endsWith(pattern.drop(1), true)
            pattern.endsWith("/") -> path.startsWith(pattern, true)
            else -> path.equals(pattern, true)
        }
    }

    fun validate() {
        require(mode != ReviewMode.FULL_AUTO || verify && (inline || summary))
        require(!highConfidence || verify)
        require(jira.isEmpty() && jiraProject.isEmpty() ||
            jira.isNotEmpty() && jiraProject.matches(Regex("[A-Z][A-Z0-9_]{1,25}")))
        require(exclusions.length <= 2048 && (exclusions.isBlank() || exclusions.split(',').all {
            val pattern = it.trim()
            pattern.isNotEmpty() && pattern.none { c -> c.isISOControl() || c in "\\?" } &&
                '*' !in pattern.removePrefix("*.")
        }))
        require(knowledge.isEmpty() || (knowledge.length <= 240 && knowledge.split('/').all {
            it.isNotBlank() && !it.startsWith('.') && it.none { c -> c in "\\:*?\"<>|" || c.isISOControl() }
        }))
        require(language.isNotBlank() && language.length <= 64 && rules.length <= 2000)
        val token = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,47}")
        require(token.matches(ruleId) && token.matches(ruleVersion))
        require(ruleLanguage == "*" || ruleLanguage.matches(Regex("[A-Za-z0-9]{1,16}")))
        require(depth != ReviewDepth.CUSTOM || rules.isNotBlank())
        require(levels.isNotEmpty() && levels.all { name -> Severity.entries.any { it.name == name } })
        require(commentFormat.length <= 2000 && "{title}" in commentFormat && "{evidence}" in commentFormat)
        require(summaryFormat.length <= 2000 && "{coverage}" in summaryFormat && "{result}" in summaryFormat)
    }
}

internal data class ReviewBaseline(
    var head: String = "",
    var issues: MutableList<SavedIssue> = mutableListOf(),
    var sent: MutableList<String> = mutableListOf(),
    var annotations: MutableList<ReviewAnnotation> = mutableListOf()
)

internal data class ReviewAnnotation(
    var fileKey: String = "", var readVersion: String = "",
    var noteVersion: String = "", var note: String = ""
)

internal data class SavedIssue(var key: String = "", var path: String = "", var line: Int = 0, var title: String = "")

@Service
@State(name = "IntraPilotReviewer", storages = [Storage("IntraPilotReviewer.xml", roamingType = RoamingType.DISABLED)])
internal class ReviewStore : SimplePersistentStateComponent<ReviewStore.Data>(Data()) {
    class Data : BaseState() {
        var settings by map<String, String>()
        var reviews by map<String, String>()
        var completed by map<String, String>()
        var retries by map<String, String>()
        var posted by map<String, String>()
        var ignored by map<String, String>()
    }

    @Synchronized fun completed(key: String) = state.completed[key]?.substringBefore('+')
    @Synchronized fun reviewed(key: String) = state.completed[key]?.endsWith("+reviewed") == true
    @Synchronized fun complete(key: String, stamp: String, reviewed: Boolean = false) {
        state.completed = state.completed.toMutableMap().apply { put(key, stamp + if (reviewed) "+reviewed" else "") }
    }

    @Synchronized fun retry(key: String, stamp: String) {
        state.retries = state.retries.toMutableMap().apply { put(key, stamp) }
    }

    @Synchronized fun retried(key: String, stamp: String) = state.retries[key] == stamp

    @Synchronized fun pending(identity: String) = state.posted.any { (id, status) ->
        id.startsWith(identity) && status == "pending"
    }

    @Synchronized fun reserve(key: String): Boolean {
        if (state.posted.containsKey(key)) return false
        state.posted = state.posted.toMutableMap().apply { put(key, "pending") }
        return true
    }

    @Synchronized fun delivered(key: String) {
        state.posted = state.posted.toMutableMap().apply { put(key, "sent") }
    }

    @Synchronized fun delivery(key: String) = state.posted[key]
    @Synchronized fun dismissed(key: String) = state.ignored.containsKey(key)
    @Synchronized fun dismiss(key: String, value: Boolean) {
        state.ignored = state.ignored.toMutableMap().apply { if (value) put(key, "yes") else remove(key) }
    }

    @Synchronized fun options(project: Project) = state.settings[project.locationHash]?.let {
        IntegrationPolicy.mapper.readValue(it, ReviewOptions::class.java)
    } ?: ReviewOptions()

    @Synchronized fun save(project: Project, options: ReviewOptions) {
        state.settings = state.settings.toMutableMap().apply {
            put(project.locationHash, IntegrationPolicy.mapper.writeValueAsString(options))
        }
    }

    @Synchronized fun baseline(key: String) = state.reviews[key]?.let {
        IntegrationPolicy.mapper.readValue(it, ReviewBaseline::class.java)
    } ?: ReviewBaseline()

    @Synchronized fun remember(key: String, baseline: ReviewBaseline) {
        state.reviews = state.reviews.toMutableMap().apply {
            put(key, IntegrationPolicy.mapper.writeValueAsString(baseline))
            if (size > 80) remove(keys.first { it != key })
        }
    }
}

class PrReviewConfigurable(private val project: Project) : Configurable {
    private val store get() = service<ReviewStore>()
    private val mode = ComboBox(ReviewMode.entries.toTypedArray())
    private val exclusions = JTextField()
    private val confidence = JBCheckBox("Show only findings confirmed on both passes")
    private val crossRepo = JBCheckBox("Include clean Java callers in other approved inbox repositories")
    private val jira = JTextField()
    private val jiraProject = JTextField()
    private val depth = ComboBox(ReviewDepth.entries.toTypedArray())
    private val language = JTextField()
    private val folder = JTextField()
    private val rules = JTextArea(3, 45)
    private val ruleId = JTextField()
    private val ruleVersion = JTextField()
    private val ruleLanguage = JTextField()
    private val levels = Severity.entries.associateWith { JBCheckBox(it.name) }
    private val related = JBCheckBox("Inspect related files and tests")
    private val callers = JBCheckBox("Trace Java callers in Deep and Custom reviews")
    private val tests = JBCheckBox("Suggest test cases")
    private val verify = JBCheckBox("Verify findings with a separate read-only model pass")
    private val inline = JBCheckBox("Prepare inline comments")
    private val summary = JBCheckBox("Prepare a final PR summary")
    private val comment = JTextArea(5, 45)
    private val report = JTextArea(4, 45)

    override fun getDisplayName() = "PR Reviewer"

    override fun createComponent(): JComponent {
        reset()
        return JBScrollPane(FormBuilder.createFormBuilder()
            .addComponent(JLabel("Bitbucket   /review-pr <URL>   /re-review <URL>"))
            .addLabeledComponent("Assigned PRs (every 5 minutes while open)", mode)
            .addComponent(JLabel("Full auto can post comments, approve clean PRs and request changes for verified High or Blocker defects."))
            .addComponent(JLabel("Requires managed Bitbucket reviewInbox access. Partial reviews stay local. Never merges."))
            .addLabeledComponent("Skip paths, folders or extensions (vendor/, *.lock)", exclusions)
            .addComponent(confidence).addComponent(crossRepo)
            .addLabeledComponent("Optional approved Jira app for assigned PRs", jira)
            .addLabeledComponent("Jira project key", jiraProject)
            .addLabeledComponent("Depth", depth)
            .addLabeledComponent("Response language", language)
            .addLabeledComponent("Knowledge folder (optional, relative to project root)", folder, true)
            .addComponent(JLabel("Use INDEX.md with relative Markdown links. Quick reviews use only the diff."))
            .addLabeledComponent("Rule ID", ruleId)
            .addLabeledComponent("Rule version", ruleVersion)
            .addLabeledComponent("Source language (file extension or * for all)", ruleLanguage)
            .addLabeledComponent("Review criteria (required for Custom)", JBScrollPane(rules), true)
            .addComponent(related).addComponent(callers).addComponent(tests).addComponent(verify)
            .addComponent(JLabel("Show findings at these levels"))
            .addComponent(JPanel(FlowLayout(FlowLayout.LEFT)).apply { levels.values.forEach { add(it) } })
            .addComponent(inline)
            .addLabeledComponent("Comment    {severity} {title} {impact} {evidence} {fix} {category} {location} {rule}", JBScrollPane(comment), true)
            .addComponent(summary)
            .addLabeledComponent("Summary    {result} {coverage} {counts} {changes} {tests}", JBScrollPane(report), true)
            .addComponent(JLabel("Manual reviews ask before posting. Quick works without checking out the PR. Deeper reviews need the PR checkout."))
            .addComponentFillVertically(JPanel(), 0).panel)
    }

    private fun value() = ReviewOptions(depth.selectedItem as ReviewDepth, language.text.trim(),
        folder.text.trim().replace('\\', '/').trimEnd('/'), rules.text.trim(),
        levels.filterValues { it.isSelected }.keys.map { it.name }, related.isSelected, callers.isSelected,
        tests.isSelected, verify.isSelected, inline.isSelected, summary.isSelected, comment.text, report.text,
        ruleId.text.trim(), ruleVersion.text.trim(), ruleLanguage.text.trim(), mode.selectedItem as ReviewMode,
        exclusions.text.trim(), confidence.isSelected, crossRepo.isSelected, jira.text.trim(), jiraProject.text.trim())

    override fun isModified() = store.options(project).copy(authorization = "") != value()
    override fun apply() {
        val options = value()
        try {
            options.validate()
        } catch (_: IllegalArgumentException) {
            throw ConfigurationException("Enable verification for corroborated findings and Full auto. Full auto also needs inline or summary comments. Check exclusions and the optional Jira project key. Use a simple rule ID and version, a file extension or *, a project-relative folder, a language, at least one level and criteria for Custom. Keep {title}, {evidence}, {result} and {coverage} in their templates.")
        }
        if (options.mode != ReviewMode.OFF) {
            val binding = try { reviewBinding(project, options) } catch (_: Exception) {
                throw ConfigurationException("Check managed reviewInbox scopes, Bitbucket Read and Diff, Agent model and optional Jira app.")
            }
            val message = "Review assigned PRs every five minutes using the configured internal Agent model.\n" +
                binding.description + "\n" + if (options.mode == ReviewMode.FULL_AUTO)
                "Allow automatic comments, approvals and requests for changes where authorized?" else
                "Allow automatic read-only reviews? Every write will require confirmation."
            if (!com.intellij.openapi.ui.Messages.showOkCancelDialog(project, message,
                    "Enable PR Reviews", "Enable", "Cancel", com.intellij.openapi.ui.Messages.getWarningIcon())
                    .let { it == com.intellij.openapi.ui.Messages.OK }) throw ConfigurationException("Review settings unchanged.")
            options.authorization = binding.digest
        }
        store.save(project, options)
        project.service<ReviewInboxService>().restart()
    }

    override fun reset() {
        val o = store.options(project)
        mode.selectedItem = o.mode
        exclusions.text = o.exclusions
        confidence.isSelected = o.highConfidence
        crossRepo.isSelected = o.crossRepo
        jira.text = o.jira
        jiraProject.text = o.jiraProject
        depth.selectedItem = o.depth
        language.text = o.language
        folder.text = o.knowledge
        rules.text = o.rules
        ruleId.text = o.ruleId
        ruleVersion.text = o.ruleVersion
        ruleLanguage.text = o.ruleLanguage
        levels.forEach { (level, box) -> box.isSelected = level.name in o.levels }
        related.isSelected = o.related
        callers.isSelected = o.callers
        tests.isSelected = o.tests
        verify.isSelected = o.verify
        inline.isSelected = o.inline
        summary.isSelected = o.summary
        comment.text = o.commentFormat
        report.text = o.summaryFormat
    }
}
