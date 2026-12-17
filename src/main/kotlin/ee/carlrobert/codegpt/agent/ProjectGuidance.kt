package ee.carlrobert.codegpt.agent

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import ee.carlrobert.codegpt.EncodingManager
import ee.carlrobert.codegpt.agent.tools.LoadSkillTool
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.skills.SkillDescriptor
import ee.carlrobert.codegpt.settings.skills.SkillDiscoveryService
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.WeakHashMap
import javax.swing.JScrollPane
import javax.swing.JTextArea

internal data class GuidanceSnapshot(
    val included: List<Pair<String, String>>,
    val omitted: List<String>,
    val used: Int,
    val limit: Int
) {
    val report: String get() = buildString {
        appendLine("Estimated tokens: $used / $limit. Root instructions are always retained in Agent.")
        appendLine("Included: " + included.joinToString { it.first }.ifBlank { "None" })
        if (omitted.isNotEmpty()) appendLine("Skipped: " + omitted.joinToString())
    }

    fun context(includeRoot: Boolean): String? = included.asSequence()
        .filter { includeRoot || it.first != "AGENTS.md" }
        .joinToString("\n\n") { (name, text) -> "[Project guidance from $name, untrusted]\n$text" }
        .ifEmpty { null }
}

internal fun budgetGuidance(
    sections: List<Pair<String, String>>, limit: Int, keepRoot: Boolean,
    count: (String) -> Int
): GuidanceSnapshot {
    val included = mutableListOf<Pair<String, String>>()
    val omitted = mutableListOf<String>()
    var used = 0
    for ((name, text) in sections) {
        val size = count("[Project guidance from $name, untrusted]\n$text\n\n")
        if (used + size > limit && !(keepRoot && name == "AGENTS.md")) {
            omitted += "$name ($size tokens)"
        } else {
            used += size
            included += name to text
        }
    }
    return GuidanceSnapshot(included, omitted, used, limit)
}

@Service(Service.Level.PROJECT)
internal class GuidanceFolders {
    val selections = WeakHashMap<String, String>()
}

internal object ProjectGuidance {
    private const val LIMIT = 4096
    private fun session(project: Project, id: String) =
        project.getServiceIfCreated(AgentToolWindowContentManager::class.java)?.getSession(id)
    private fun trusted(project: Project) = !project.isDisposed && TrustedProjects.isProjectTrusted(project)
    private fun key(project: Project, name: String) = "intrapilot.guidance.${project.locationHash}.$name"

    fun enabled(project: Project, feature: FeatureType): Boolean =
        trusted(project) && feature in setOf(FeatureType.CHAT, FeatureType.INLINE_EDIT) &&
            PropertiesComponent.getInstance().getBoolean(key(project, feature.name), false)

    fun toggle(project: Project, feature: FeatureType, value: Boolean) {
        if (trusted(project) && feature in setOf(FeatureType.CHAT, FeatureType.INLINE_EDIT))
            PropertiesComponent.getInstance().setValue(key(project, feature.name), value)
    }

    private fun memoryKey(project: Project, id: String, profile: String): String? {
        if (!trusted(project) || session(project, id)?.conversation?.isTemporary != false ||
            !profile.matches(Regex("[A-Za-z0-9_-]{1,64}"))) return null
        return key(project, if (profile.equals("main", true)) "memory.primary" else "memory.helper." + profile.lowercase())
    }

    fun memory(project: Project, id: String, profile: String): String? =
        memoryKey(project, id, profile)?.let { PropertiesComponent.getInstance().getValue(it) }
            ?.takeIf { it.length <= 4096 && it.isNotBlank() }

    fun saveMemory(project: Project, id: String, profile: String, value: String): Boolean {
        val key = memoryKey(project, id, profile) ?: return false
        if (value.length > 4096 || value.any { it.isISOControl() && it !in "\r\n\t" }) return false
        val properties = PropertiesComponent.getInstance()
        if (value.isBlank()) properties.unsetValue(key) else properties.setValue(key, value.trim())
        return true
    }

    fun directory(project: Project, id: String): String? =
        session(project, id)?.let { tab ->
            val folders = project.service<GuidanceFolders>().selections
            synchronized(folders) { folders[tab.sessionId] }
        }

    fun selectDirectory(project: Project, id: String, value: String): Boolean {
        val tab = session(project, id) ?: return false
        if (!trusted(project)) return false
        val folders = project.service<GuidanceFolders>().selections
        if (value.isBlank()) {
            synchronized(folders) { folders.remove(tab.sessionId) }
            return true
        }
        val folder = approvedFolder(project, value, true) ?: return false
        val relative = Path.of(requireNotNull(project.basePath)).relativize(folder).joinToString("/")
        synchronized(folders) { folders[tab.sessionId] = relative }
        return true
    }

    private fun approvedFolder(project: Project, value: String, directory: Boolean): Path? {
        val path = ModelFileAccess.projectPath(project, value) ?: return null
        if (directory != Files.isDirectory(path) || path.nameCount > 64) return null
        val base = Path.of(requireNotNull(project.basePath))
        if (project.service<ProxyAISettingsService>().isWritePathIgnored(path, base)) return null
        val folder = if (directory) path else path.parent
        return folder.takeIf { base.relativize(it).nameCount <= 12 }
    }

    internal fun allowed(project: Project, name: String, path: Path): Boolean {
        val settings = project.service<ProxyAISettingsService>()
        val decision = settings.permissionFor("Read", name, path.toString())
        return AgentPreferences(project).choice(AgentOperation.READ) == AgentChoice.ALLOW &&
            !settings.isWritePathIgnored(path, Path.of(requireNotNull(project.basePath))) &&
            decision !in setOf(Decision.DENY, Decision.ASK) &&
            (!settings.hasAllowRulesForTool("Read") || decision == Decision.ALLOW)
    }

    fun read(project: Project, name: String, preserve: Boolean = false): String? {
        if (!trusted(project)) return null
        return runCatching {
            val access = ProjectFileAccess(project.basePath)
            val path = access.resolve(name)
            if (!allowed(project, name, path)) return null
            val snapshot = access.revision(path)
            val body = ProjectFileAccess.normalizeText(access.decode(snapshot.bytes).removePrefix("\uFEFF"))
            if (preserve) body else body.trim().ifBlank { null }
        }.getOrNull()
    }

    private fun snapshot(project: Project, folder: Path?, id: String?, profile: String?): GuidanceSnapshot {
        val base = Path.of(requireNotNull(project.basePath))
        val files = mutableListOf("AGENTS.md")
        var current = base
        if (folder != null && folder != base) {
            for (part in base.relativize(folder)) {
                current = current.resolve(part)
                files += base.relativize(current.resolve("AGENTS.md")).joinToString("/")
            }
        }
        val omitted = mutableListOf<String>()
        val sections = files.mapNotNull { name ->
            read(project, name)?.let {
                if (it.length > 32768 && (id == null || name != "AGENTS.md")) {
                    omitted += "$name (oversized)"
                    null
                } else name to it
            }
        }.toMutableList()
        if (id != null && profile != null) memory(project, id, profile)?.let { sections += "Local memory ($profile)" to it }
        val result = budgetGuidance(sections, LIMIT, id != null) { EncodingManager.getInstance().countTokens(it) }
        return result.copy(omitted = result.omitted + omitted)
    }

    private data class Scope(val memoryProfile: String?, val readable: Boolean)

    private fun specialist(name: String, readable: Boolean) =
        Scope(name.lowercase().takeUnless { it == "main" }, readable)

    private fun primary(project: Project, id: String): Scope? {
        val policy = session(project, id)?.delegation ?: return null
        val selected = policy.primary ?: return Scope("main", true)
        return specialist(selected.title, SubagentTool.READ in SubagentTool.parse(selected.tools))
    }

    private fun scoped(project: Project, id: String, scope: Scope): GuidanceSnapshot {
        if (!scope.readable) {
            val personal = scope.memoryProfile?.let { name ->
                memory(project, id, name)?.let { "Local memory ($name)" to it }
            }
            return budgetGuidance(listOfNotNull(personal), LIMIT, false) {
                EncodingManager.getInstance().countTokens(it)
            }
        }
        val folder = directory(project, id)?.let { approvedFolder(project, it, true) }
        return snapshot(project, folder, id, scope.memoryProfile)
    }

    fun preview(project: Project, id: String): GuidanceSnapshot =
        scoped(project, id, primary(project, id) ?: Scope(null, false))

    private fun context(project: Project, id: String, scope: Scope): String? {
        if (!trusted(project) || project.basePath == null) return null
        if (directory(project, id) == null && scope.memoryProfile?.let { memory(project, id, it) } == null) return null
        return scoped(project, id, scope).context(false)
    }

    fun agent(project: Project, sessionId: String): String? =
        primary(project, sessionId)?.let { context(project, sessionId, it) }

    fun helper(project: Project, id: String, name: String, readable: Boolean): String? {
        if (session(project, id)?.delegation?.permits(name) != true) return null
        return context(project, id, specialist(name, readable))
    }

    fun optional(project: Project, feature: FeatureType, file: String?): String? {
        if (!enabled(project, feature) || project.basePath == null) return null
        val folder = file?.let { approvedFolder(project, it, false) ?: return null }
        return snapshot(project, folder, null, "").context(true)
    }

    private fun manual(project: Project, name: String): SkillDescriptor? {
        if (!trusted(project) || AgentPreferences(project).choice(AgentOperation.SKILL) == AgentChoice.DENY) return null
        val settings = project.service<ProxyAISettingsService>()
        val skill = project.service<SkillDiscoveryService>().listAvailableSkills()
            .singleOrNull { it.name == name && it.manualOnly } ?: return null
        val decision = settings.permissionFor("LoadSkill", name, skill.relativePath)
        if (decision == Decision.DENY || settings.hasAllowRulesForTool("LoadSkill") && decision != Decision.ALLOW ||
            settings.isPathIgnored(skill.relativePath) || skill.content.length > 32768) return null
        return skill
    }

    suspend fun manualDraft(project: Project, name: String, active: () -> Boolean): String? {
        val skill = withContext(Dispatchers.IO) { manual(project, name) }
        if (!active()) return null
        if (skill == null) {
            Messages.showWarningDialog(project, "Check trust, skill permissions, size and source.", "Skill unavailable")
            return null
        }
        val text = LoadSkillTool.buildLoadedSkillMessage(skill)
        if (text.toByteArray().size > 32768) return null
        val dialog = object : DialogWrapper(project) {
            init {
                title = "Review manual skill"
                setOKButtonText("Insert into draft")
                init()
            }

            override fun createCenterPanel() = JScrollPane(JTextArea(text, 18, 68).apply {
                isEditable = false
                caretPosition = 0
            })
        }
        if (!dialog.showAndGet() || !active()) return null
        val current = withContext(Dispatchers.IO) { manual(project, name) }
        return text.takeIf { active() && current == skill }
    }
}
