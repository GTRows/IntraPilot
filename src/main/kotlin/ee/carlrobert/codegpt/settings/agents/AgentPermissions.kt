package ee.carlrobert.codegpt.settings.agents

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest
import java.util.concurrent.ConcurrentHashMap

enum class AgentChoice(private val label: String) {
    ASK("Ask"), ALLOW("Always allow"), DENY("Always deny");
    override fun toString() = label
}

enum class AgentOperation(val tool: String, val label: String, val default: AgentChoice = AgentChoice.ALLOW) {
    READ("Read", "Read project files"),
    SEARCH("IntelliJSearch", "Search project code"),
    DIAGNOSTICS("Diagnostics", "Inspect diagnostics"),
    INTERNAL_SEARCH("SearchInternal", "Search internal documentation and repositories", AgentChoice.ASK),
    LINKS("ReadInternalLinks", "Read submitted internal links"),
    TASK("Task", "Start subagents"),
    SKILL("LoadSkill", "Load skills", AgentChoice.ASK),
    EDIT("Edit", "Edit project files", AgentChoice.ASK),
    WRITE("Write", "Create or replace files", AgentChoice.ASK),
    IDE_INSPECT("IdeInspect", "Inspect IDE, debug and Git state", AgentChoice.ASK),
    IDE_NAVIGATE("IdeNavigate", "Navigate to source and VCS views", AgentChoice.ASK),
    VCS_INSPECT("VcsInspect", "List shelves and changelists", AgentChoice.ASK),
    VCS_SHARE("VcsShare", "Share a VCS diff with the model", AgentChoice.ASK),
    VCS_CHANGE("VcsChange", "Change shelves and changelists", AgentChoice.ASK),
    REFACTOR("Refactor", "Open native refactoring actions", AgentChoice.ASK),
    BREAKPOINT("Breakpoint", "Change line breakpoints", AgentChoice.ASK),
    LAUNCH("Launch", "Run or debug an IDE configuration", AgentChoice.ASK),
    DEBUG("Debug", "Control a debug session", AgentChoice.ASK),
    EVALUATE("Evaluate", "Evaluate code and share results", AgentChoice.ASK),
    REVIEW("PullRequest", "Post reviews and PRs", AgentChoice.ASK);

    val reusable get() = this !in setOf(REVIEW, REFACTOR, BREAKPOINT, LAUNCH, DEBUG, EVALUATE, VCS_CHANGE, VCS_SHARE)
    val mutates get() = this == EDIT || this == WRITE
}

// Preferences belong to the IDE user. A checked-in file cannot opt a user into automatic edits.
internal class AgentPreferences(project: Project) {
    private val key = "intrapilot.agent.permissions." + project.locationHash
    private val properties get() = PropertiesComponent.getInstance()
    val revision get() = properties.getValue(key).orEmpty()

    fun choice(operation: AgentOperation): AgentChoice {
        val raw = revision.split(',').firstOrNull { it.substringBefore('=') == operation.name }
            ?.substringAfter('=') ?: return operation.default
        val mode = AgentChoice.entries.firstOrNull { it.name == raw } ?: AgentChoice.ASK
        return if (!operation.reusable && mode == AgentChoice.ALLOW) AgentChoice.ASK else mode
    }

    fun save(choices: Map<AgentOperation, AgentChoice>) {
        val saved = AgentOperation.entries.joinToString(",") { op ->
            val choice = choices[op] ?: op.default
            require(op.reusable || choice != AgentChoice.ALLOW)
            op.name + "=" + choice.name
        }
        properties.setValue(key, saved)
    }
}

internal class ChatPermissions(private val project: Project) {
    private val preferences = AgentPreferences(project)
    private val grants = ConcurrentHashMap.newKeySet<Pair<AgentOperation, String>>()
    private var revision = preferences.revision

    fun clear() = grants.clear()

    fun remember(request: ToolApprovalRequest) {
        val op = request.operation ?: return
        if (request.sessionOption && op.reusable && !project.isDisposed &&
            TrustedProjects.isProjectTrusted(project) && revision == preferences.revision) {
            grants.add(op to request.scope)
        }
    }

    // Evaluated on the UI thread when a request reaches the front of the queue.
    fun decide(request: ToolApprovalRequest): AgentChoice {
        request.sessionOption = false
        if (project.isDisposed) return AgentChoice.DENY
        val operation = request.operation ?: return AgentChoice.ASK
        if (revision != preferences.revision) {
            clear()
            revision = preferences.revision
        }
        val preference = preferences.choice(operation)
        if (preference == AgentChoice.DENY || request.policy == Decision.DENY) return AgentChoice.DENY
        if (!operation.reusable) return AgentChoice.ASK
        val trusted = TrustedProjects.isProjectTrusted(project)
        if (!trusted) clear()
        val target = request.target
        val policy = request.policy
        val write = request.payload as? ee.carlrobert.codegpt.toolwindow.agent.ui.approval.WritePayload
        if (write != null && write.newDirectoryCount > 0) return AgentChoice.ASK
        val edit = request.payload as? ee.carlrobert.codegpt.toolwindow.agent.ui.approval.EditPayload
        if (edit?.adjusted == true) return AgentChoice.ASK
        val sensitive = operation.mutates && target.replace('\\', '/').split('/').any {
            it.equals("AGENTS.md", true) || it.startsWith('.') || it.equals("gradlew", true) ||
                it.equals("gradlew.bat", true)
        }
        if (policy == Decision.ASK || sensitive) return AgentChoice.ASK
        if (!trusted) return if (operation.default == AgentChoice.ASK) AgentChoice.ASK else preference
        request.sessionOption = true
        return if (operation to request.scope in grants) AgentChoice.ALLOW else preference
    }
}
