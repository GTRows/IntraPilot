package ee.carlrobert.codegpt.agent.context

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.settings.IgnoreMatcher
import ee.carlrobert.codegpt.settings.ProxyAISettings
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ProxyAISettingsStore
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import kotlinx.coroutines.CancellationException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal data class ContextScope(
    val folder: String,
    val roots: Set<String>,
    val warm: Boolean,
    val catalog: Boolean,
    val serve: Boolean,
    val learn: Boolean,
    val recall: Boolean = false,
    val background: Boolean = false,
    val continuous: Boolean = false,
    val modelRank: Boolean = false,
    val semantic: Boolean = false,
    val evidence: Boolean = false
) {
    val index get() = "$folder/knowledge/INDEX.md"

    fun valid(available: Set<String>): Boolean =
        folder.matches(Regex("[a-z][a-z0-9-]{0,47}-local")) &&
            (!evidence || semantic) && (!(modelRank || semantic) || continuous) && (!continuous || learn && !background && roots.isNotEmpty()) &&
            (!recall || serve) && (!background || learn) && (warm || catalog) && (!serve && !learn || catalog) &&
            (!warm && !learn && !serve || roots.isNotEmpty()) && available.containsAll(roots)

    fun owner(path: String, available: Set<String>): String? {
        if (!directRelative(path) || path.startsWith("$folder/", true)) return null
        val owner = available.asSequence().filter { it == "." || path.startsWith("$it/") }
            .maxByOrNull { if (it == ".") 0 else it.length } ?: return null
        if (owner !in roots || available.any { it != "." && path.startsWith("$it/", true) && !path.startsWith("$it/") })
            return null
        return owner
    }
}

internal fun directRelative(path: String): Boolean = path.isNotBlank() && path.length <= 4096 &&
    path.none { it.code < 32 || it in "\\:*?<>\"|" } &&
    path.split('/').none { it.isEmpty() || it.endsWith('.') || it.endsWith(' ') }

internal inline fun <T> checkContext(action: () -> T): T? = try {
    action()
} catch (e: ProcessCanceledException) {
    throw e
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

// An invalid existing policy cannot silently fall back to permissive defaults.
internal fun contextPolicy(project: Project): ProxyAISettings? {
    if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return null
    val root = Path.of(project.basePath ?: return null)
    val preferences = AgentPreferences(project)
    if (preferences.choice(AgentOperation.READ) != AgentChoice.ALLOW) return null
    val source = listOf(".intrapilot/settings.json", ".proxyai/settings.json").map(root::resolve)
        .firstOrNull { !Files.notExists(it, LinkOption.NOFOLLOW_LINKS) }
    if (source == null) return ProxyAISettings()
    ModelFileAccess.requireAllowed(source.toString())
    if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) > 1_048_576) return null
    val policy = ProxyAISettingsStore(root).load() ?: return null
    policy.hooks?.let { hooks ->
        if ((hooks.beforeReadFile + hooks.beforeToolUse + hooks.afterToolUse).any { it.enabled }) return null
    }
    return policy
}

internal class ContextReadGate private constructor(private val project: Project, policy: ProxyAISettings) {
    private val root = Path.of(requireNotNull(project.basePath))
    private val settings = project.service<ProxyAISettingsService>()
    private val rules = policy.permissions.let { ToolPermissionPolicy.PermissionLists(it.allow, it.ask, it.deny) }
    private val ignore = IgnoreMatcher.from(policy.ignore, System.getProperty("os.name").startsWith("Windows", true))

    companion object {
        fun create(project: Project): ContextReadGate? = contextPolicy(project)?.let { ContextReadGate(project, it) }
    }

    fun allows(relativePath: String, search: Boolean = false): Boolean {
        if (project.isDisposed || !TrustedProjects.isProjectTrusted(project) || !directRelative(relativePath)) return false
        val path = root.resolve(relativePath)
        ModelFileAccess.requireAllowed(path.toString())
        val base = root.toString().replace('\\', '/')
        if (ignore.matches(relativePath, base) || generateSequence(path) { it.parent }.takeWhile { it != root }.any {
                ignore.matches(it.toString(), base) || ignore.matches(root.relativize(it).toString(), "")
            }) return false
        val targets = (settings.permissionTargets(relativePath) + settings.permissionTargets(path.toString())).distinct()
        fun allowed(operation: AgentOperation): Boolean {
            if (AgentPreferences(project).choice(operation) != AgentChoice.ALLOW) return false
            return when (ToolPermissionPolicy.evaluate(rules, operation.tool, targets)) {
                ToolPermissionPolicy.Decision.DENY, ToolPermissionPolicy.Decision.ASK -> false
                ToolPermissionPolicy.Decision.NONE -> rules.allow.none {
                    it.trim() == operation.tool || it.trim().startsWith(operation.tool + "(")
                }
                ToolPermissionPolicy.Decision.ALLOW -> true
            }
        }
        return allowed(AgentOperation.READ) && (!search || allowed(AgentOperation.SEARCH))
    }
}

internal fun unattended(project: Project, relativePath: String, search: Boolean = false): Boolean =
    checkContext { ContextReadGate.create(project)?.allows(relativePath, search) } == true
