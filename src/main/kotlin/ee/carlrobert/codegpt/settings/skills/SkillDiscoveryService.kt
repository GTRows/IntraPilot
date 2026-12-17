// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.skills

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import java.nio.ByteBuffer
import java.nio.file.LinkOption
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.relativeToOrNull

@Service(Service.Level.PROJECT)
class SkillDiscoveryService(private val project: Project) {

    companion object {
        internal const val SKILLS_DIRECTORY = ".intrapilot/skills"
        private const val SKILL_FILE_NAME = "SKILL.md"
        private const val BUNDLED_SOURCE = "IntraPilot built-in"
        private val projectSkillDirectories = listOf(SKILLS_DIRECTORY, ".agents/skills")
        private val builtInSkills = listOf(
            SkillDescriptor("project-overview", "Project overview", "Explain the project with source evidence.",
                "Read the README and relevant build manifests. Explain what the project does, its framework and entry points. Cite the files inspected.", BUNDLED_SOURCE),
            SkillDescriptor("find-callers", "Find method callers", "Find resolved references to a named Java method.",
                "Search the exact method name, read its declaration, and use IntelliJSearch in callers mode. Give file and line locations for resolved references.", BUNDLED_SOURCE),
            SkillDescriptor("review-changes", "Review code changes", "Review an attached or selected diff.",
                "Review the supplied diff for correctness, regressions, security issues, and missing tests. Report actionable findings with locations. Ask the user to attach the diff if it is missing.", BUNDLED_SOURCE)
        )
    }

    private val logger = thisLogger()

    fun listSkills(): List<SkillDescriptor> = listProjectSkills(listOf(SKILLS_DIRECTORY))

    fun listAvailableSkills(): List<SkillDescriptor> {
        if (project.isDisposed || !TrustedProjects.isProjectTrusted(project) ||
            AgentPreferences(project).choice(AgentOperation.SKILL) == AgentChoice.DENY) return emptyList()
        return (listProjectSkills(projectSkillDirectories) + builtInSkills)
            .distinctBy { it.name.lowercase(Locale.ROOT) }
            .filter { approval(it) != null }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    internal data class Approval(val target: String, val decision: Decision, val preference: AgentChoice)

    internal fun approval(skill: SkillDescriptor): Approval? {
        if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return null
        val preference = AgentPreferences(project).choice(AgentOperation.SKILL)
        if (preference == AgentChoice.DENY) return null
        val settings = project.service<ProxyAISettingsService>()
        val path = if (skill.relativePath == BUNDLED_SOURCE) skill.relativePath else {
            val root = Path.of(project.basePath ?: return null)
            val file = root.resolve(skill.relativePath)
            if (file.normalize() != file || !file.startsWith(root) ||
                projectSkillDirectories.none { file.startsWith(root.resolve(it)) } ||
                !runCatching { ModelFileAccess.requireAllowed(file.toString()) }.isSuccess ||
                !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
                settings.isWritePathIgnored(file, root)) return null
            file.toString().replace('\\', '/')
        }
        val tool = AgentOperation.SKILL.tool
        val decision = settings.permissionFor(tool, skill.name, path)
        if (decision == Decision.DENY || settings.hasAllowRulesForTool(tool) && decision != Decision.ALLOW)
            return null
        val target = if (decision == Decision.ASK && settings.permissionFor(tool, path) == Decision.ASK) path else skill.name
        return Approval(target, decision, preference)
    }

    internal fun slashCommands(prefix: String): List<SkillDescriptor> = listAvailableSkills().filter {
        it.name.matches(Regex("[A-Za-z0-9_-]+")) && it.name.startsWith(prefix, ignoreCase = true)
    }

    private fun listProjectSkills(directories: List<String>): List<SkillDescriptor> {
        val root = project.basePath?.let { Path.of(it) } ?: return emptyList()
        fun isLocal(path: Path): Boolean = runCatching { ModelFileAccess.requireAllowed(path.toString()) }.isSuccess

        fun discover(directory: Path): List<SkillDescriptor> {
            if (!isLocal(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return emptyList()
            val children = try {
                Files.list(directory).use { stream -> stream.sorted().toList() }
            } catch (_: java.io.IOException) {
                return emptyList()
            }
            return children.flatMap { path ->
                if (!isLocal(path)) return@flatMap emptyList()
                when {
                    Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> discover(path)
                    path.fileName.toString().equals(SKILL_FILE_NAME, ignoreCase = true) &&
                        Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> listOfNotNull(parseSkillFile(path, root))
                    else -> emptyList()
                }
            }
        }

        return directories.flatMap { directory -> discover(root.resolve(directory)) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    private fun parseSkillFile(skillFile: Path, projectRoot: Path): SkillDescriptor? {
        return try {
            ModelFileAccess.requireAllowed(skillFile.toString())
            val bytes = Files.newInputStream(skillFile, LinkOption.NOFOLLOW_LINKS).use {
                it.readNBytes(ProjectFileAccess.MAX_BYTES + 1)
            }
            require(bytes.size <= ProjectFileAccess.MAX_BYTES) { "Skill file is too large" }
            ModelFileAccess.requireAllowed(skillFile.toString())
            val raw = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            val (frontmatter, body) = extractFrontmatter(raw)
            val name = frontmatter["name"]?.takeIf { it.isNotBlank() } ?: run {
                logger.warn("Skipping skill without required name")
                return null
            }
            val description = frontmatter["description"]?.takeIf { it.isNotBlank() } ?: run {
                logger.warn("Skipping skill without required description")
                return null
            }
            val title = frontmatter["title"]?.takeIf { it.isNotBlank() }
                ?: extractTitleFromBody(body)
                ?: name
            val relativePath = skillFile.relativeToOrNull(projectRoot)?.invariantSeparatorsPathString ?: skillFile.name
            SkillDescriptor(
                name = name,
                title = title,
                description = description,
                content = body.trim(),
                relativePath = relativePath,
                manualOnly = frontmatter["manual-only"]?.equals("false", true) == false ||
                    frontmatter["disable-model-invocation"]?.equals("false", true) == false
            )
        } catch (e: Exception) {
            logger.warn("Failed to parse skill file: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun extractFrontmatter(markdown: String): Pair<Map<String, String>, String> {
        val lines = markdown.lines()
        if (lines.firstOrNull()?.trim() != "---") {
            return emptyMap<String, String>() to markdown
        }

        val endIndex = lines.drop(1).indexOfFirst { it.trim() == "---" }
        if (endIndex == -1) {
            return emptyMap<String, String>() to markdown
        }

        val frontmatterLines = lines.subList(1, endIndex + 1)
        val metadata = parseFrontmatterLines(frontmatterLines)
        val body = lines.drop(endIndex + 2).joinToString("\n")

        return metadata to body
    }

    private fun parseFrontmatterLines(lines: List<String>): Map<String, String> {
        val metadata = mutableMapOf<String, String>()
        var index = 0

        while (index < lines.size) {
            val line = lines[index]
            val parsed = parseKeyValue(line)

            if (parsed == null) {
                index++
                continue
            }

            val (key, rawValue) = parsed

            if (key == "manual-only" || key == "disable-model-invocation") {
                val flag = rawValue.trim('"', '\'').lowercase(Locale.ROOT)
                require(key !in metadata && flag in setOf("true", "false"))
                metadata[key] = flag
                index++
                continue
            }
            if (rawValue == "|" || rawValue == ">") {
                val (value, consumed) = parseMultilineValue(lines, index + 1, folded = rawValue == ">")
                if (value.isNotBlank()) {
                    metadata[key] = value
                }
                index += consumed + 1
            } else {
                val value = rawValue.trim('"', '\'')
                if (value.isNotBlank()) {
                    metadata[key] = value
                }
                index++
            }
        }

        return metadata
    }

    private fun parseKeyValue(line: String): Pair<String, String>? {
        val colonIndex = line.indexOf(':')
        if (colonIndex <= 0) return null

        val key = line.substring(0, colonIndex).trim().lowercase(Locale.ROOT)
        if (key.isBlank()) return null

        val value = line.substring(colonIndex + 1).trim()
        return key to value
    }

    private fun parseMultilineValue(lines: List<String>, startIndex: Int, folded: Boolean): Pair<String, Int> {
        val blockLines = lines
            .drop(startIndex)
            .takeWhile { it.startsWith(" ") || it.startsWith("\t") }
            .map { it.trimStart() }

        val separator = if (folded) " " else "\n"
        val value = blockLines.joinToString(separator).trim()

        return value to blockLines.size
    }

    private fun extractTitleFromBody(body: String): String? {
        return body.lines()
            .firstOrNull { it.trim().startsWith("# ") }
            ?.removePrefix("# ")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }
}
