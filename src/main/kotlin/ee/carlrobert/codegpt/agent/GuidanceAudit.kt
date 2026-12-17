package ee.carlrobert.codegpt.agent

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.agent.tools.SessionWriteScope
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision
import ee.carlrobert.codegpt.settings.agents.*
import ee.carlrobert.codegpt.settings.skills.SkillDiscoveryService
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType
import ee.carlrobert.codegpt.ui.textarea.ProjectPromptCommands
import java.nio.file.Files
import java.nio.file.Path

internal object GuidanceAudit {
    private val directive = Regex("""(?i)^\s*(?:[-*]\s+)?(always|never|must not|must)\s+(.{1,200})$""")
    private val localLink = Regex("""\]\(([^)#\s]{1,240})(?:#[^)]*)?\)""")

    fun inspect(documents: List<Pair<String, String>>, exists: (String, String) -> Boolean): List<String> {
        val rules = mutableMapOf<String, Pair<Boolean, String>>()
        val problems = mutableListOf<String>()
        var links = 0
        for ((name, text) in documents) {
            for ((index, line) in text.take(32768).lineSequence().withIndex()) {
                if (problems.size >= 40) return problems
                val location = "$name:${index + 1}"
                directive.matchEntire(line)?.let {
                    val positive = it.groupValues[1].lowercase() in setOf("always", "must")
                    val subject = it.groupValues[2].trimEnd(' ', '.').lowercase()
                    val previous = rules.put(subject, positive to location)
                    if (previous != null && previous.first != positive)
                        problems += "Possible conflicting directives: ${previous.second} and $location"
                }
                for (link in localLink.findAll(line)) {
                    if (links >= 64) break
                    val path = link.groupValues[1]
                    if (':' in path || path.startsWith("//")) continue
                    links++
                    if (!exists(name, path)) problems += "Missing or restricted local link at $location"
                }
            }
        }
        return problems
    }

    fun check(project: Project, id: String): String {
        if (!TrustedProjects.isProjectTrusted(project)) return "Trust this project to inspect guidance."
        val base = Path.of(requireNotNull(project.basePath))
        val catalog = ProjectPromptCommands(base) { ModelFileAccess.requireAllowed(it.toString()) }
        val commands = catalog.names("").take(16).mapNotNull { name ->
            (catalog.load(name) as? ProjectPromptCommands.Command)?.let {
                ".intrapilot/commands/$name.md" to it.template
            }
        }
        val skills = project.service<SkillDiscoveryService>().listAvailableSkills()
            .filter { it.relativePath.startsWith('.') }.take(16).map { it.relativePath to it.content }
        val rules = ProjectGuidance.preview(project, id).included.filter { it.first.endsWith("AGENTS.md") }
        val documents = rules + commands + skills
        val warnings = inspect(documents) { name, target ->
            runCatching {
                val relative = Path.of(target)
                if (relative.isAbsolute || target.startsWith('\\')) return@runCatching false
                val path = base.resolve(name).parent.resolve(relative).normalize()
                if (!path.startsWith(base) || path == base) return@runCatching false
                ModelFileAccess.requireAllowed(path.toString())
                !project.service<ProxyAISettingsService>().isWritePathIgnored(path, base) && Files.exists(path)
            }.getOrDefault(false)
        }
        return "Checked ${documents.size} sources. Sample of 16 commands and 16 skills, 32 KiB per source, " +
            "64 local links. Checks literal Always/Never and Must/Must not conflicts.\n\n" +
            warnings.joinToString("\n").ifEmpty { "No issues found in this sample." }
    }

    fun permission(project: Project, id: String, op: AgentOperation, value: String): String {
        if (!TrustedProjects.isProjectTrusted(project)) return "Unavailable in an untrusted project."
        val tab = project.getServiceIfCreated(AgentToolWindowContentManager::class.java)?.getSession(id)
        if (tab != null) {
            if (!tab.mode.allowsTool(op.tool)) return "Denied by read-only Plan mode."
            val policy = tab.delegation
            val primaryTools = policy.tools()
            if (primaryTools != null && primaryTools.none { it == SubagentTool.fromString(op.tool) })
                return "Denied by this tab's primary profile."
            if (op == AgentOperation.TASK && !policy.permits(value))
                return "Denied by this tab's permitted helpers."
        }
        val settings = project.service<ProxyAISettingsService>()
        val fileTool = op.mutates || op == AgentOperation.READ || op == AgentOperation.DIAGNOSTICS
        val path = if (fileTool) {
            runCatching {
                val access = ProjectFileAccess(project.basePath)
                if (op == AgentOperation.WRITE) access.resolveWriteTarget(value) else access.resolve(value)
            }.getOrNull()?.takeUnless { Files.isDirectory(it) }
                ?: return "Denied by file boundary. Check target existence, links and protected paths."
        } else null
        val base = Path.of(requireNotNull(project.basePath))
        if (path != null && (settings.isPathIgnored(value) || settings.isWritePathIgnored(path, base)))
            return "Denied by project ignore rules."
        if (op.mutates) {
            if (runCatching { SessionWriteScope.check(project, id, requireNotNull(path)) }.isFailure)
                return "Denied by this session's selected files."
        }
        val resolved = path?.toString() ?: value
        val target = if (op.mutates) resolved else value
        val alias = when {
            op.mutates -> base.relativize(requireNotNull(path)).joinToString("/")
            op == AgentOperation.DIAGNOSTICS -> value
            else -> resolved
        }
        val policy = settings.permissionFor(op.tool, target, alias)
        val lists = settings.getSettings().permissions
        val candidates = when (policy) {
            Decision.DENY -> lists.deny
            Decision.ASK -> lists.ask
            Decision.ALLOW -> lists.allow
            Decision.NONE -> emptyList()
        }
        val targets = settings.permissionTargets(target) + settings.permissionTargets(alias)
        val position = candidates.indexOfFirst {
            ToolPermissionPolicy.evaluate(ToolPermissionPolicy.PermissionLists(allow = listOf(it)),
                op.tool, targets) == Decision.ALLOW
        }
        val source = if (position >= 0) ".intrapilot/settings.json permissions.${policy.name.lowercase()} #${position + 1}"
            else "No matching project rule"
        val preference = AgentPreferences(project).choice(op)
        val request = ToolApprovalRequest(ToolApprovalType.GENERIC, op.label, "", operation = op, target = target)
        request.policy = policy
        val result = when {
            fileTool && settings.hasAllowRulesForTool(op.tool) && policy != Decision.ALLOW ->
                "Denied by .intrapilot/settings.json permissions.allow"
            preference == AgentChoice.DENY -> "Denied by IDE Agent preferences"
            policy == Decision.DENY -> "Denied by project permissions"
            op == AgentOperation.WRITE && path != null && !Files.isDirectory(path.parent) ->
                "Ask for directory creation"
            else -> ChatPermissions(project).decide(request).toString()
        }
        return "$result\n$source\nIDE Agent preference: $preference\n" +
            "Dry run only. Ignores temporary grants. Runtime approvals and endpoint restrictions still apply."
    }
}
