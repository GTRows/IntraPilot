// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent

import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.feature.handler.tool.ToolCallCompletedContext
import ai.koog.agents.core.feature.handler.tool.ToolCallStartingContext
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.clients.CustomOpenAILLMClient
import ee.carlrobert.codegpt.agent.tools.LoadSkillTool
import ee.carlrobert.codegpt.agent.tools.TaskTool
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.hooks.HookConfig
import ee.carlrobert.codegpt.settings.hooks.HookConfiguration
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.skills.SkillDiscoveryService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

class SkillsTest : BasePlatformTestCase() {

    fun testDiscoversSkillFromFilesystemAndLoadsIt() {
        clearSkillsDirectory()
        writeSkillFile(
            folder = "kotlin-test-writer",
            content = """
                ---
                name: kotlin-test-writer
                title: Kotlin Test Writer
                description: Write focused Kotlin tests.
                ---
                
                # Kotlin Test Writer
                
                Always assert behavior and edge cases.
            """.trimIndent()
        )
        val discovered = project
            .service<SkillDiscoveryService>()
            .listSkills()
        assertThat(discovered).hasSize(1)
        assertThat(discovered.first())
            .extracting("name", "title", "description")
            .contains("kotlin-test-writer", "Kotlin Test Writer", "Write focused Kotlin tests.")
        project.service<AgentService>().clearPendingMessages("skills-session")

        val result = runBlocking {
            LoadSkillTool(project, "skills-session", HookManager(project)) { _, _ -> true }
                .execute(LoadSkillTool.Args("kotlin-test-writer"))
        }

        assertThat(result).isInstanceOf(LoadSkillTool.Result.Success::class.java)
        val queued = project.service<AgentService>().getPendingMessages("skills-session")
        assertThat(queued).hasSize(1)
        assertThat(queued.first().text).isEqualTo(
            """
            <loaded_skill>
            name: kotlin-test-writer
            title: Kotlin Test Writer
            description: Write focused Kotlin tests.
            source: .proxyai/skills/kotlin-test-writer/SKILL.md

            # Kotlin Test Writer

            Always assert behavior and edge cases.
            </loaded_skill>
        """.trimIndent()
        )
    }

    fun testSkillContentStaysBoundToApproval() {
        clearSkillsDirectory()
        val file = writeSkillFile(
            folder = "approved-fixture",
            content = """
                ---
                name: approved-fixture
                description: Describe an approved fixture.
                ---
                Approved witness.
            """.trimIndent()
        )
        val sessionId = "approved-snapshot-test"
        val agent = project.service<AgentService>()
        agent.clearPendingMessages(sessionId)
        val tool = LoadSkillTool(project, sessionId, HookManager(project)) { _, _ ->
            file.writeText(file.readText().replace("Approved witness.", "Replacement witness."))
            true
        }

        val result = runBlocking { tool.execute(LoadSkillTool.Args("approved-fixture")) }

        assertThat((result as LoadSkillTool.Result.Success).loadedContent).isEqualTo("Approved witness.")
        assertThat(agent.getPendingMessages(sessionId).single().text)
            .contains("Approved witness.")
            .doesNotContain("Replacement witness.")
    }

    fun testLoadSkillReturnsErrorForUnknownSkill() {
        clearSkillsDirectory()
        writeSkillFile(
            folder = "style-guide",
            content = """
                ---
                name: style-guide
                description: Formatting rules.
                ---
                
                # Style Guide
                
                Prefer concise naming.
            """.trimIndent()
        )

        val result = runBlocking {
            LoadSkillTool(project, "skills-session", HookManager(project)) { _, _ -> true }
                .execute(LoadSkillTool.Args("missing-skill"))
        }

        assertThat(result).isInstanceOf(LoadSkillTool.Result.Error::class.java)
        val message = (result as LoadSkillTool.Result.Error).message
        assertThat(message).isEqualTo("Skill 'missing-skill' not found. Available skills: style-guide (Style Guide)")
    }

    fun testChildSkillReturnDoesNotQueueContentInTheParentSession() {
        clearSkillsDirectory()
        writeSkillFile(
            "child-skill",
            "---\nname: child-skill\ndescription: Child recipe fixture.\n---\nChild-only witness."
        )
        val sessionId = "child-skill-test"
        val agent = project.service<AgentService>()
        agent.clearPendingMessages(sessionId)
        val tool = LoadSkillTool(project, sessionId, HookManager(project), enqueueInMainConversation = false) { _, _ -> true }

        val result = runBlocking { tool.execute(LoadSkillTool.Args("child-skill")) }

        assertThat(result).isInstanceOf(LoadSkillTool.Result.Success::class.java)
        assertThat((result as LoadSkillTool.Result.Success).loadedContent).isEqualTo("Child-only witness.")
        assertThat(result.queued).isFalse()
        assertThat(agent.getPendingMessages(sessionId)).isEmpty()
    }

    fun testLoadSkillRequiresApprovalAndCanBeRejected() {
        clearSkillsDirectory()
        writeSkillFile(
            folder = "docs-style",
            content = """
                ---
                name: docs-style
                description: Documentation style rules.
                ---
                
                # Docs Style
                
                Keep examples concise.
            """.trimIndent()
        )
        project.service<AgentService>().clearPendingMessages("skills-session")
        val tool = LoadSkillTool(project, "skills-session", HookManager(project)) { _, _ -> false }

        val result = runBlocking {
            tool.execute(LoadSkillTool.Args("docs-style"))
        }

        assertThat(result).isInstanceOf(LoadSkillTool.Result.Error::class.java)
        val error = result as LoadSkillTool.Result.Error
        assertThat(error.message).isEqualTo("User rejected loading skill 'docs-style'")
        val queued = project.service<AgentService>().getPendingMessages("skills-session")
        assertThat(queued).isEmpty()
    }

    fun testLoadSkillApprovalUsesSkillNameAndDescription() {
        clearSkillsDirectory()
        writeSkillFile(
            folder = "humanizer",
            content = """
                ---
                name: humanizer
                description: Remove signs of AI-generated writing.
                ---
                
                # Humanizer
                
                Rewrite text to sound natural.
            """.trimIndent()
        )
        var capturedTitle: String? = null
        var capturedDetails: String? = null
        val tool = LoadSkillTool(project, "skills-session", HookManager(project)) { title, details ->
            capturedTitle = title
            capturedDetails = details
            false
        }

        runBlocking {
            tool.execute(LoadSkillTool.Args("humanizer"))
        }

        assertThat(capturedTitle).isEqualTo("Load skill humanizer into context")
        assertThat(capturedDetails).isEqualTo("Remove signs of AI-generated writing.")
    }

    fun testSkillDiscoveryParsesMultilineFrontmatterDescription() {
        clearSkillsDirectory()
        writeSkillFile(
            folder = "multiline",
            content = """
                ---
                name: multiline
                description: |
                  First line.
                  Second line.
                ---
                
                # Multi
                
                Body.
            """.trimIndent()
        )

        val skill = project.service<SkillDiscoveryService>()
            .listSkills()
            .firstOrNull { it.name == "multiline" }

        assertThat(skill).isNotNull
        assertThat(skill!!.description).isEqualTo("First line.\nSecond line.")
    }

    fun testUnconfinedHooksBlockMatchingSkillAndSubagentActions() {
        writeSkillFile(
            "hook-guard-fixture",
            "---\nname: hook-guard-fixture\ndescription: Synthetic hook fixture.\n---\nHook guard fixture."
        )
        val settings = project.service<ProxyAISettingsService>()
        val original = settings.getSettings().hooks
        val agentService = project.service<AgentService>()
        val hookManager = HookManager(project)
        val sentinel = File(requireNotNull(project.basePath), "unexpected-hook-run.txt")
        val command = "cmd.exe /d /c type nul > \"$sentinel\""
        val session = "hook-skill-subagent-fixture"
        var approvals = 0
        val skill = LoadSkillTool(project, session, hookManager) { _, _ ->
            approvals++
            true
        }
        try {
            assertThat(sentinel).doesNotExist()
            settings.saveHooks(HookConfiguration(beforeToolUse = mutableListOf(
                HookConfig(command, matcher = "^Write$"),
                HookConfig(command, matcher = "^LoadSkill$", enabled = false)
            )))
            val allowed = runBlocking { skill.execute(LoadSkillTool.Args("hook-guard-fixture")) }
            assertThat(allowed).isInstanceOf(LoadSkillTool.Result.Success::class.java)
            assertThat(approvals).isEqualTo(1)
            agentService.clearPendingMessages(session)

            settings.saveHooks(HookConfiguration(
                beforeToolUse = mutableListOf(HookConfig(command, matcher = "^LoadSkill$")),
                subagentStart = mutableListOf(HookConfig(command, matcher = "^explore$"))
            ))
            assertThatThrownBy { runBlocking { skill.execute(LoadSkillTool.Args("hook-guard-fixture")) } }
                .isInstanceOf(IllegalStateException::class.java).hasMessageContaining("confined process runner")
            assertThat(approvals).isEqualTo(1)
            assertThat(agentService.getPendingMessages(session)).isEmpty()

            val task = TaskTool(project, session, ModelSelection(
                ServiceType.CUSTOM_OPENAI, fixtureModel(), "Test", serviceId = "synthetic"
            ), object : AgentEvents {
                override fun onQueuedMessagesResolved(message: MessageWithContext?) = Unit
            }, hookManager)
            assertThatThrownBy {
                runBlocking {
                    ToolRunContext.set(session, "fixture-parent-call")
                    task.execute(TaskTool.Args("Inspect fixture", "Read the fixture", "explore"))
                }
            }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("confined process runner")
            assertThat(sentinel).doesNotExist()
        } finally {
            settings.saveHooks(original)
            agentService.clearPendingMessages(session)
            ToolRunContext.cleanupSession(session)
        }
    }

    fun testExplorerUsesReadAndApprovedSkillAndReportsBothChildResults() {
        assertExplorerReportsReadAndSkillResults(
            Message.Assistant("Explorer completed both checks.", ResponseMetaInfo.Empty)
        )
    }

    fun testExplorerFinishesWhenTheModelCallsExitAfterItsTools() {
        assertExplorerReportsReadAndSkillResults(
            Message.Tool.Call(
                "fixture-exit",
                "__exit__",
                """{"message":"Explorer completed both checks."}""",
                ResponseMetaInfo.Empty
            )
        )
    }

    private fun assertExplorerReportsReadAndSkillResults(finalResponse: Message.Response) {
        val skillName = "explorer-fixture"
        val skillWitness = "Validated skill instructions."
        val fileWitness = "Validated project file."
        writeSkillFile(skillName, "---\nname: $skillName\ndescription: Synthetic child task.\n---\n$skillWitness")
        val file = File(requireNotNull(project.basePath), "ExplorerEvidence.txt").apply { writeText(fileWitness) }
        val session = "explorer-tool-fixture"
        val parent = "fixture-parent-task"
        val completed = ConcurrentLinkedQueue<Triple<String, String?, String>>()
        val events = object : AgentEvents {
            override fun onQueuedMessagesResolved(message: MessageWithContext?) = Unit

            override fun onSubAgentToolStarting(parentId: String, toolName: String, args: Any?): String =
                "child-$toolName"

            override fun onSubAgentToolCompleted(parentId: String, childId: String?, toolName: String, result: Any?) {
                completed.add(Triple(parentId, childId, toolName))
            }
        }
        val approvals = ConcurrentLinkedQueue<String>()
        val model = fixtureModel()
        val executor = object : PromptExecutor() {
            var calls = 0

            override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): List<Message.Response> {
                assertThat(model.id).isEqualTo("fixture-model")
                assertThat(tools.map { it.name }).contains("Read", "LoadSkill").doesNotContain("Write", "Edit", "Bash")
                return when (++calls) {
                    1 -> listOf(
                        Message.Tool.Call("fixture-read", "Read", """{"file_path":${JsonPrimitive(file.path)}}""", ResponseMetaInfo.Empty),
                        Message.Tool.Call("fixture-skill", "LoadSkill", """{"skill_name":"$skillName"}""", ResponseMetaInfo.Empty)
                    )
                    2 -> {
                        val results = prompt.messages.filterIsInstance<Message.Tool.Result>().associate { it.id to it.content }
                        assertThat(results["fixture-read"]).contains(fileWitness)
                        assertThat(results["fixture-skill"]).contains(skillWitness)
                        listOf(finalResponse)
                    }
                    else -> error("Unexpected scripted model turn")
                }
            }

            override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
                error("Unexpected streaming request")

            override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
                error("Unexpected moderation request")

            override fun close() = Unit
        }
        val bridgeClass = Class.forName("ee.carlrobert.codegpt.agent.tools.SubagentToolCallBridge")
        val bridge = bridgeClass.getDeclaredConstructor(AgentEvents::class.java, String::class.java, String::class.java)
            .apply { isAccessible = true }.newInstance(events, parent, session)
        val start = bridgeClass.getDeclaredMethod("onToolCallStarting", ToolCallStartingContext::class.java)
            .apply { isAccessible = true }
        val finish = bridgeClass.getDeclaredMethod("onToolCallCompleted", ToolCallCompletedContext::class.java)
            .apply { isAccessible = true }
        val onStart: (ToolCallStartingContext) -> Unit = { start.invoke(bridge, it) }
        val onFinish: (ToolCallCompletedContext) -> Unit = { finish.invoke(bridge, it) }
        val installHandler = AgentFactory::class.java.declaredMethods.single { it.name == "buildUsageAwareInstallHandler" }
            .apply { isAccessible = true }.invoke(AgentFactory, ServiceType.CUSTOM_OPENAI, session, onStart, onFinish)
        val approveSkill: suspend (String, String) -> Boolean = { title, _ ->
            approvals.add(title)
            true
        }
        // Use the real Explorer strategy and child event bridge with a local scripted executor.
        val child = AgentFactory::class.java.declaredMethods.single { it.name == "createExploreAgent" }
            .apply { isAccessible = true }
            .invoke(AgentFactory, project, session, approveSkill, installHandler, null,
                setOf(SubagentTool.READ, SubagentTool.LOAD_SKILL, SubagentTool.WRITE, SubagentTool.EDIT),
                executor, model, null, HookManager(project)) as GraphAIAgent<String, String>
        bridgeClass.getDeclaredMethod("setToolRegistry", ToolRegistry::class.java)
            .apply { isAccessible = true }.invoke(bridge, child.toolRegistry)
        try {
            assertThat(runBlocking { withTimeout(10_000) { child.run("Check the file and skill.") } })
                .isEqualTo("Explorer completed both checks.")
            assertThat(executor.calls).isEqualTo(2)
            assertThat(approvals).containsExactly("Load skill $skillName into context")
            assertThat(completed).containsExactlyInAnyOrder(
                Triple(parent, "child-Read", "Read"), Triple(parent, "child-LoadSkill", "LoadSkill")
            )
            assertThat(project.service<AgentService>().getPendingMessages(session)).isEmpty()
            assertThat(file.readText()).isEqualTo(fileWitness)
        } finally {
            runBlocking { child.close() }
            ToolRunContext.cleanupSession(session)
        }
    }

    private fun fixtureModel() = LLModel(
        id = "fixture-model",
        provider = CustomOpenAILLMClient.CustomOpenAI,
        capabilities = emptyList(),
        contextLength = 4096
    )

    private fun clearSkillsDirectory() {
        val skillsDir = File(requireNotNull(project.basePath), ".proxyai/skills")
        if (skillsDir.exists()) {
            skillsDir.deleteRecursively()
        }
    }

    private fun writeSkillFile(folder: String, content: String): File {
        val skillFile = File(requireNotNull(project.basePath), ".proxyai/skills/$folder/SKILL.md")
        skillFile.parentFile.mkdirs()
        skillFile.writeText(content)
        return skillFile
    }
}
