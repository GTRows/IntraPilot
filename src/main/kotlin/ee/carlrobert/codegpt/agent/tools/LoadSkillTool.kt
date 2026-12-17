// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.AgentService
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.settings.skills.SkillDescriptor
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType
import ee.carlrobert.codegpt.settings.skills.SkillDiscoveryService
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

class LoadSkillTool(
    private val project: Project,
    private val sessionId: String,
    private val hookManager: HookManager,
    private val enqueueInMainConversation: Boolean = true,
    private val approve: suspend (name: String, details: String) -> Boolean,
) : BaseTool<LoadSkillTool.Args, LoadSkillTool.Result>(
    workingDirectory = project.basePath ?: System.getProperty("user.dir"),
    name = NAME,
    description = """
        Load an approved skill into the current conversation
        
        When users ask you to perform tasks, check if any of the available skills match. Skills provide specialized capabilities and domain knowledge.
        
        A slash command selects a skill only if its name appears in the available skills list.
        A subagent name, including general-purpose, is not a skill.
        
        How to invoke:
        - Set `skill_name` to the name or title listed for the skill
        - Example: `{"skill_name": "pdf"}`
          
        Important:
        - Available built-in and project skills are listed in the prompt. Use the listed name exactly.
        - Use the exact name of a directly relevant listed skill. If no listed skill matches, continue with the available project tools.
        - NEVER mention a skill without actually calling this tool
        - Do not invoke a skill that is already running
        - Do not use this tool for built-in CLI commands (like /help, /clear, etc.)
        - If you see a <command-name> tag in the current conversation turn, the skill has ALREADY been loaded - follow the instructions directly instead of calling this tool again.
        """.trimIndent(),
    argsClass = Args::class,
    resultClass = Result::class,
    hookManager = hookManager,
    sessionId = sessionId
) {
    @Serializable
    data class Args(
        @property:LLMDescription("Name or title of the skill to load.")
        @SerialName("skill_name")
        val skillName: String
    )

    @Serializable
    sealed class Result {
        @Serializable
        data class Success(
            val name: String,
            val title: String,
            val description: String,
            val sourcePath: String,
            val loadedContent: String,
            val queued: Boolean = true
        ) : Result()

        @Serializable
        data class Error(
            val message: String
        ) : Result()
    }

    override suspend fun doExecute(args: Args): Result {
        val discovery = project.service<SkillDiscoveryService>()
        val skills = discovery.listAvailableSkills().filterNot { it.manualOnly }
        val requested = args.skillName.trim()
        val skill = skills.firstOrNull {
            it.name.equals(requested, ignoreCase = true) || it.title.equals(
                requested,
                ignoreCase = true
            )
        }
        if (skill == null) {
            val available = skills.map { "${it.name} (${it.title})" }.sorted()
            return Result.Error("Skill '$requested' not found. Available skills: ${available.joinToString(", ")}")
        }

        val approval = discovery.approval(skill) ?: return Result.Error("Skill is no longer available.")
        val title = "Load skill ${skill.name} into context"
        val details = "Source: ${skill.relativePath}\n${skill.description}"
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256")
            .digest(buildLoadedSkillMessage(skill).toByteArray()).let { java.util.HexFormat.of().formatHex(it) }
        val allowed = hookManager.agentEvents?.checkToolAccess(
            ToolApprovalRequest(ToolApprovalType.GENERIC, title, details, operation = AgentOperation.SKILL,
                target = approval.target, scope = skill.relativePath + ":" + fingerprint)
        ) ?: approve(title, details)
        if (!allowed) {
            return Result.Error("User rejected loading skill '${skill.name}'")
        }
        currentCoroutineContext().ensureActive()

        val current = discovery.listAvailableSkills().firstOrNull { it.name == skill.name }
        if (current == null || current.manualOnly || current.relativePath != skill.relativePath ||
            discovery.approval(current) != approval)
            return Result.Error("Skill changed or requires manual selection.")
        currentCoroutineContext().ensureActive()

        if (enqueueInMainConversation) {
            project.service<AgentService>().addToQueue(
                MessageWithContext(
                    text = buildLoadedSkillMessage(skill),
                    tags = emptyList(),
                    uiVisible = false,
                    uiText = "Skill '${skill.name}' loaded into context"
                ),
                sessionId
            )
        }

        return Result.Success(
            name = skill.name,
            title = skill.title,
            description = skill.description,
            sourcePath = skill.relativePath,
            loadedContent = skill.content,
            queued = enqueueInMainConversation
        )
    }

    override fun createDeniedResult(
        originalArgs: Args,
        deniedReason: String
    ): Result {
        return Result.Error(deniedReason)
    }

    companion object {
        const val NAME = "LoadSkill"

        internal fun buildLoadedSkillMessage(skill: SkillDescriptor): String {
            return buildString {
                appendLine("<loaded_skill>")
                appendLine("name: ${skill.name}")
                appendLine("title: ${skill.title}")
                appendLine("description: ${skill.description}")
                appendLine("source: ${skill.relativePath}")
                appendLine()
                appendLine(skill.content.trim())
                appendLine("</loaded_skill>")
            }.trim()
        }
    }
}
