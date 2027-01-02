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
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.clients.CustomOpenAILLMClient
import ee.carlrobert.codegpt.agent.tools.LoadSkillTool
import ee.carlrobert.codegpt.agent.tools.ReadTool
import ee.carlrobert.codegpt.agent.tools.TaskTool
import ee.carlrobert.codegpt.agent.tools.runChildTask
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import ee.carlrobert.codegpt.settings.agents.ChatPermissions
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ProxyAISettingsStore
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

    fun testChatGrantsAreScopedAndProjectDenyWins() {
        val permissions = ChatPermissions(project)
        val other = ChatPermissions(project)
        val skill = ToolApprovalRequest(ToolApprovalType.GENERIC, "Load", "Fixture",
            operation = AgentOperation.SKILL, scope = "first")
        assertThat(permissions.decide(skill)).isEqualTo(AgentChoice.ASK)
        permissions.remember(skill)
        assertThat(permissions.decide(skill)).isEqualTo(AgentChoice.ALLOW)
        assertThat(other.decide(skill.copy())).isEqualTo(AgentChoice.ASK)
        assertThat(permissions.decide(skill.copy(scope = "changed"))).isEqualTo(AgentChoice.ASK)
        val blocked = skill.copy().apply { policy = ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision.DENY }
        assertThat(permissions.decide(blocked)).isEqualTo(AgentChoice.DENY)
        val review = skill.copy(operation = AgentOperation.REVIEW)
        assertThat(permissions.decide(review)).isEqualTo(AgentChoice.ASK)
        assertThat(review.sessionOption).isFalse()
        permissions.clear()
        assertThat(permissions.decide(skill)).isEqualTo(AgentChoice.ASK)
    }

    fun testUserPreferencesControlToolAccessWithoutGrantingReviewActions() {
        val preferences = AgentPreferences(project)
        val original = AgentOperation.entries.associateWith(preferences::choice)
        val permissions = ChatPermissions(project)
        val request = ToolApprovalRequest(ToolApprovalType.GENERIC, "Read", "Example",
            operation = AgentOperation.READ, target = "Example.java")
        try {
            preferences.save(original + (AgentOperation.READ to AgentChoice.ASK))
            assertThat(permissions.decide(request)).isEqualTo(AgentChoice.ASK)
            permissions.remember(request)
            assertThat(permissions.decide(request)).isEqualTo(AgentChoice.ALLOW)
            preferences.save(original + (AgentOperation.READ to AgentChoice.DENY))
            assertThat(permissions.decide(request)).isEqualTo(AgentChoice.DENY)
            assertThat(AgentPreferences(project).choice(AgentOperation.READ)).isEqualTo(AgentChoice.DENY)
            assertThatThrownBy { preferences.save(mapOf(AgentOperation.REVIEW to AgentChoice.ALLOW)) }
                .isInstanceOf(IllegalArgumentException::class.java)
            preferences.save(original + (AgentOperation.EDIT to AgentChoice.ALLOW))
            assertThat(permissions.decide(request.copy(operation = AgentOperation.EDIT))).isEqualTo(AgentChoice.ALLOW)
            assertThat(permissions.decide(request.copy(operation = AgentOperation.EDIT, target = ".agents/skills/x/SKILL.md")))
                .isEqualTo(AgentChoice.ASK)
        } finally {
            preferences.save(original)
        }
    }

    fun testStopOneChildKeepsParentAndSiblingAlive() {
        runBlocking {
            withTimeout(5000) {
                val started = kotlinx.coroutines.CompletableDeferred<Unit>()
                val stopped = kotlinx.coroutines.CompletableDeferred<Unit>()
                val stops = mutableMapOf<String, () -> Unit>()
                val events = object : AgentEvents {
                    override fun onQueuedMessagesResolved(message: MessageWithContext?) = Unit
                    override fun onSubAgentControl(parentId: String, stop: (() -> Unit)?, tokens: () -> Long) {
                        if (stop != null) stops[parentId] = stop else stops.remove(parentId)
                    }
                }
                val first = async {
                    runChildTask(events, "first", java.util.concurrent.atomic.AtomicLong(), { "cancelled" }) {
                        started.complete(Unit)
                        try { awaitCancellation() } finally { stopped.complete(Unit) }
                    }
                }
                val second = async {
                    runChildTask(events, "second", java.util.concurrent.atomic.AtomicLong(), { "cancelled" }) {
                        stopped.await()
                        "completed"
                    }
                }
                started.await()
                stops.getValue("first").invoke()
                assertThat(first.await()).isEqualTo("cancelled")
                assertThat(second.await()).isEqualTo("completed")
                assertThat(stops).isEmpty()
            }
        }
    }

    fun testProjectSettingsSaveOnlyToNativeFileAndKeepLegacyData() {
        val root = com.intellij.openapi.util.io.FileUtil.createTempDirectory("settings-migration", null, true).toPath()
        val store = ProxyAISettingsStore(root)
        val native = root.resolve(".intrapilot/settings.json").toFile()
        val legacy = root.resolve(".proxyai/settings.json").toFile()
        assertThat(store.load()).isNull()
        assertThat(native).doesNotExist()
        legacy.parentFile.mkdirs()
        val original = """{"ignore":["private/"],"permissions":{"deny":["Read(secret)"]},"other":42}"""
        legacy.writeText(original)
        assertThat(store.load()!!.ignore).containsExactly("private/")
        assertThat(native).doesNotExist()
        val agent = ee.carlrobert.codegpt.settings.ProxyAISubagent(77, "Test", "Explain", listOf("Read"))
        store.saveSubagents(listOf(agent))
        assertThat(legacy.readText()).isEqualTo(original)
        assertThat(native.readText()).contains("other", "42")
        legacy.writeText("{}")
        store.saveHooks(HookConfiguration())
        val saved = store.load()!!
        assertThat(saved.subagents).containsExactly(agent)
        assertThat(saved.permissions.deny).containsExactly("Read(secret)")
        assertThat(saved.ignore).containsExactly("private/")
        assertThat(native.readText()).contains("other", "42")
        assertThat(legacy.readText()).isEqualTo("{}")
    }

    fun testInvalidNativeSettingsAreNeverReplacedWithDefaults() {
        val root = com.intellij.openapi.util.io.FileUtil.createTempDirectory("settings-invalid", null, true).toPath()
        val native = root.resolve(".intrapilot/settings.json").toFile()
        native.parentFile.mkdirs()
        native.writeText("""{"ignore":false}""")
        val store = ProxyAISettingsStore(root)
        assertThat(runCatching { store.saveSubagents(emptyList()) }.isFailure).isTrue()
        assertThat(native.readText()).isEqualTo("""{"ignore":false}""")
    }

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
            source: .intrapilot/skills/kotlin-test-writer/SKILL.md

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
        val available = project.service<SkillDiscoveryService>().listAvailableSkills()
            .map { "${it.name} (${it.title})" }.sorted()
        assertThat(available).contains("style-guide (Style Guide)", "find-callers (Find method callers)")
        assertThat(message).isEqualTo("Skill 'missing-skill' not found. Available skills: ${available.joinToString(", ")}")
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
        assertThat(capturedDetails).isEqualTo(
            "Source: .intrapilot/skills/humanizer/SKILL.md\nRemove signs of AI-generated writing."
        )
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

    fun testExploreSixChildRootsThenOuterRootStopsRepeatedReadsWithPartialEvidence() {
        val workspace = File(requireNotNull(project.basePath), "workspace").apply { mkdirs() }
        val children = (1..6).map { File(workspace, "module-$it").apply { mkdirs() } }
        for (root in children + workspace) {
            val manifest = File(root, "pom.xml").apply {
                writeText("<project><artifactId>" + root.name + "</artifactId></project>")
            }
            val entry = File(root, "src/main/java/Main.java").apply {
                parentFile.mkdirs()
                writeText("class Main {}")
            }
            val session = "explore-" + root.name
            val estimate = java.util.concurrent.atomic.AtomicLong()
            val executor = object : PromptExecutor() {
                var turns = 0
                override suspend fun execute(
                    prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>
                ): List<Message.Response> {
                    fun read(id: String, file: File, extra: String = "") = Message.Tool.Call(
                        id, "Read", """{"file_path":""" + JsonPrimitive(file.path) + extra + "}", ResponseMetaInfo.Empty
                    )
                    return when (++turns) {
                        1 -> listOf(read("manifest", manifest), read("same", manifest, ""","offset":1"""),
                            read("entry", entry))
                        2 -> {
                            val results = prompt.messages.filterIsInstance<Message.Tool.Result>().associate { it.id to it.content }
                            assertThat(results.keys).containsExactlyInAnyOrder("manifest", "entry")
                            assertThat(results["manifest"]).contains(root.name)
                            assertThat(results["entry"]).contains("class Main")
                            if (root == workspace) listOf(read("retry", manifest))
                            else listOf(Message.Assistant("Complete", ResponseMetaInfo.Empty))
                        }
                        else -> error("Repeated read should have stopped")
                    }
                }

                override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
                    error("Unexpected streaming request")
                override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
                    error("Unexpected moderation request")
                override fun close() = Unit
            }
            val install: GraphAIAgent.FeatureContext.() -> Unit = {}
            val child = AgentFactory::class.java.declaredMethods.single { it.name == "createExploreAgent" }
                .apply { isAccessible = true }
                .invoke(AgentFactory, project, session, null, install, null, setOf(SubagentTool.READ),
                    executor, fixtureModel(), estimate, HookManager(project)) as GraphAIAgent<String, String>
            try {
                val output = runBlocking { withTimeout(10_000) { child.run("Read only the manifest and entry point.") } }
                if (root == workspace) {
                    assertThat(output).startsWith("Incomplete:").contains("pom.xml", "artifactId", "Main.java")
                } else assertThat(output).isEqualTo("Complete")
                assertThat(executor.turns).isEqualTo(2)
                assertThat(estimate.get()).isBetween(1L, 10_000L)
            } finally {
                runBlocking { child.close() }
                ToolRunContext.cleanupSession(session)
            }
        }
    }

    fun testNaturalInspectRoutesPreserveScopeAndLineNumbers() {
        fun request(text: String, names: List<String> = listOf("IntelliJSearch", "Read")) =
            ee.carlrobert.codegpt.agent.strategy.ExplicitInspection.select(MessageWithContext(text), names)
        for (input in listOf("Where does 'small example' appear in docs/Intro.md?",
            "Find \"small example\" in docs/Intro.md and quote the matching sentence.",
            "docs/Intro.md i\u00e7inde 'small example' ara",
            "docs/Intro.md'de 'small example' hangi sat\u0131rda ge\u00e7iyor?")) {
            val call = requireNotNull(request(input)) { input }
            assertEquals("IntelliJSearch", call.tool)
            val args = ToolSpecs.decodeArgsOrNull(call.tool, call.content) as IntelliJSearchTool.Args
            assertEquals(IntelliJSearchTool.Args("small example", "file", "docs/Intro.md",
                mode = "text", outputMode = "content"), args)
        }
        for (input in listOf("What is on line 3 of docs/Intro.md?", "docs/Intro.md'de 3. sat\u0131rda ne yaz\u0131yor?")) {
            val call = requireNotNull(request(input)) { input }
            assertEquals("Read", call.tool)
            assertEquals(ReadTool.Args("docs/Intro.md", 3, 1), ToolSpecs.decodeArgsOrNull(call.tool, call.content))
        }
        fun document(input: String, names: List<String> = listOf("Read")) =
            ee.carlrobert.codegpt.agent.strategy.ExplicitInspection.documentRead(MessageWithContext(input), names)
        assertNotNull(document("What kind of project does docs/Intro.md describe? Quote the sentence exactly."))
        assertNotNull(document("docs/Intro.md dosyas\u0131n\u0131 \u00f6zetle"))
        assertNull(document("Summarize docs/Intro.md and delete it"))
        assertNull(document("What does docs/Intro.md say about other.md?"))
        assertNull(document("Summarize docs/Intro.md", emptyList()))
        val scoped = requireNotNull(request("Find 'small example' under the folder src/main"))
        assertEquals(IntelliJSearchTool.Args("small example", "directory", "src/main", mode = "text",
            outputMode = "content"), ToolSpecs.decodeArgsOrNull(scoped.tool, scoped.content))
        val range = requireNotNull(request("Show me lines 7-11 of src/Entry.kt"))
        assertEquals(ReadTool.Args("src/Entry.kt", 7, 5), ToolSpecs.decodeArgsOrNull(range.tool, range.content))
        assertNull(request("Find example in docs/Intro.md", listOf("Read")))
        for (input in listOf("Find example in ../outside.md", "Find example in /outside.txt", "Find foo in a.md and b.md",
            "Do not find bar in a.md", "Find foo in a.md and edit it", "Show lines 3-2 of a.md",
            "Show lines 1-501 of a.md", "What is on line 0 of a.md?", "Find foo in .env.local")) {
            assertNull(input, request(input))
        }
    }

    fun testLookupArgumentsAreCorrectedWithoutDroppingFilters() {
        fun normalized(raw: String, tool: String = "IntelliJSearch"): String {
            val call = Message.Tool.Call("lookup", tool, raw, ResponseMetaInfo.Empty)
            val safe = prepareToolCall(call) as Message.Tool.Call
            assertEquals(call.id, safe.id)
            assertEquals(safe.content, prepareToolCall(safe).content)
            return safe.content
        }
        val search = normalized("""{"query":"Sample","mode":"TEXT","file_path":"docs/Intro.md","offset":"3","case_sensitive":"true","output_mode":"CONTENT","limit":"2.0"}""")
        assertEquals(IntelliJSearchTool.Args("Sample", "file", "docs/Intro.md", mode = "text",
            outputMode = "content", limit = 2, caseSensitive = true), ToolSpecs.decodeArgsOrNull("IntelliJSearch", search))
        val listing = normalized("""{"pattern":"*","mode":"list","offset":"20"}""")
        assertEquals(20, (ToolSpecs.decodeArgsOrNull("IntelliJSearch", listing) as IntelliJSearchTool.Args).offset)
        assertEquals(ReadTool.Args("src/A.kt", 5, 1, 18), ToolSpecs.decodeArgsOrNull("Read",
            normalized("""{"path":"src/A.kt","offset":"5","column":18}""", "Read")))
        for (raw in listOf(
            """{"pattern":"x","scope":"file"}""",
            """{"pattern":"x","path":"a.md","file_path":"b.md"}""",
            """{"pattern":"x","path":"a.md","path":"b.md"}""",
            """{"pattern":"x","filePath":"a.md","scope":"project"}""",
            """{"pattern":"x","directory":"docs"}""",
            """{"pattern":"x","case_sensitive":"sometimes"}""",
            """{"pattern":"x","mode":"text","offset":3}"""
        )) assertEquals("{}", normalized(raw))
        assertEquals("{}", normalized("""{"file_path":"x","path":"y"}""", "Read"))
    }

    fun testSingleLineRecoveryAndReviewedLogpoint() {
        fun clean(tool: String, json: String) = prepareToolCall(Message.Tool.Call("x", tool, json, ResponseMetaInfo.Empty)).content
        assertEquals("""{"file_path":"Thing.java","offset":17,"limit":1}""",
            clean("Read", """{"file":"Thing.java","line":17}"""))
        assertEquals("{}", clean("Read", """{"file":"Thing.java","line":17,"offset":4}"""))
        assertEquals("{}", clean("Read", """{"file":"Thing.java","line":17,"limit":20}"""))
        assertTrue(clean("IntelliJ", """{"action":"add_logpoint","file":"Thing.java","line":17}""").contains("add_logpoint"))
    }

    fun testReadOnlyNormalizesExactIntegralRanges() {
        fun read(value: String): String {
            val call = Message.Tool.Call("range", "Read",
                """{"file_path":"Example.java","offset":$value,"limit":"100.0"}""", ResponseMetaInfo.Empty)
            return prepareToolCall(call).content
        }
        for (value in listOf("196", "196.0", "\"196.0\"", "\"196\"")) {
            assertThat(read(value)).isEqualTo("""{"file_path":"Example.java","offset":196,"limit":100}""")
        }
        for (value in listOf("1.5", "\"0.05\"", "0", "-1", "true", "2147483648", "\"NaN\"")) {
            assertThat(read(value)).isEqualTo("{}")
        }
    }

    fun testExploreMixedValidationPreservesReadAndStopsInvalidOnlyRounds() {
        val file = File(requireNotNull(project.basePath), "Example.java").apply {
            writeText((1..300).joinToString("\n") { "line-$it" })
        }
        val session = "checked-tool-calls"
        val executor = object : PromptExecutor() {
            var requests = 0
            override suspend fun execute(
                prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>
            ): List<Message.Response> {
                fun call(id: String, name: String, args: String) =
                    Message.Tool.Call(id, name, args, ResponseMetaInfo.Empty)
                fun todo() = call("todo-$requests", "TodoWrite",
                    """{"todos":[{"title":"PRIVATE_MARKER","content":"x","activeForm":"doing"}]}""")
                return when (++requests) {
                    1 -> listOf(
                        todo(),
                        call("read", "Read", """{"file_path":"Example.java","offset":"196.0","limit":"100.0"}"""),
                        call("scope", "IntelliJSearch", """{"pattern":"PRIVATE_MARKER","scope":"invalid"}""")
                    )
                    2 -> {
                        val results = prompt.messages.filterIsInstance<Message.Tool.Result>()
                        assertThat(results.map { it.id }).containsExactly("todo-1", "read", "scope")
                        assertThat(results[0].content).contains("status", "No tasks changed")
                        assertThat(results[1].content).contains("line-196", "line-295").doesNotContain("line-195", "line-296")
                        assertThat(results[2].content).contains("scope")
                        assertThat(prompt.messages.joinToString { it.content }).doesNotContain("PRIVATE_MARKER")
                        listOf(todo())
                    }
                    3 -> listOf(todo())
                    else -> error("Invalid-only turns must stop")
                }
            }
            override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
                error("Unexpected streaming request")
            override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
                error("Unexpected moderation request")
            override fun close() = Unit
        }
        val install: GraphAIAgent.FeatureContext.() -> Unit = {}
        val child = AgentFactory::class.java.declaredMethods.single { it.name == "createExploreAgent" }
            .apply { isAccessible = true }
            .invoke(AgentFactory, project, session, null, install, null,
                setOf(SubagentTool.READ, SubagentTool.TODO_WRITE, SubagentTool.INTELLIJ_SEARCH),
                executor, fixtureModel(), null, HookManager(project)) as GraphAIAgent<String, String>
        try {
            val output = runBlocking { withTimeout(10_000) { child.run("Inspect the example.") } }
            assertThat(output).startsWith("Incomplete: repeated invalid").contains("line-196")
            assertThat(executor.requests).isEqualTo(3)
        } finally {
            runBlocking { child.close() }
            ToolRunContext.cleanupSession(session)
        }
    }

    private fun searchCall(query: String, format: String = "content", id: String = query) =
        Message.Tool.Call(id, "IntelliJSearch",
            """{"pattern":"$query","mode":"text","outputMode":"$format"}""", ResponseMetaInfo.Empty)

    private fun observation(query: String, value: IntelliJSearchTool.Result) =
        ai.koog.agents.core.environment.ReceivedToolResult(
            query, "IntelliJSearch", ai.koog.serialization.JSONObject(emptyMap()), "Search", value.output,
            ai.koog.agents.core.environment.ToolResultKind.Success,
            koogJsonSerializer.encodeToJSONElement(value, ai.koog.serialization.typeToken<IntelliJSearchTool.Result>())
        )

    fun testRecoveryUsesVisibleTimeoutLocations() {
        val leads = ee.carlrobert.codegpt.agent.strategy.SearchLeads("/workspace")
        val query = IntelliJSearchTool.Args("lookup", mode = "text", outputMode = "content")
        val hit = IntelliJSearchTool.SearchMatch("/workspace/api/App.js", 42, 3, "lookup", "function lookup() {}")
        val timed = IntelliJSearchTool.Result("lookup", "project", null, listOf(hit),
            "api/App.js:42 (literal match)", IntelliJSearchTool.Status.TIMED_OUT)
        leads.observe(query, timed, timed.output)
        assertThat(leads.hint()).contains("\"offset\":42")
    }

    fun testOnlyDisplayedTextCanPromoteDeclarations() {
        val leads = ee.carlrobert.codegpt.agent.strategy.SearchLeads("/workspace")
        val query = IntelliJSearchTool.Args("lookup", mode = "text", outputMode = "content")
        val hit = IntelliJSearchTool.SearchMatch("/workspace/api/App.js", 42, 3, "lookup", "function lookup() {}")
        val visible = "api/App.js:42: lookup\napi/Other.js:5: lookup"
        val other = hit.copy(file = "/workspace/api/Other.js", line = 5, context = null)
        leads.observe(query, IntelliJSearchTool.Result("lookup", "project", 2, listOf(hit, other), visible), visible)
        val ranked = leads.hint()
        assertTrue(ranked.indexOf("api/Other.js") in 0 until ranked.indexOf("api/App.js"))
    }

    fun testReadBeforeAnySearchDoesNotReturnAsUnread() {
        val guard = ee.carlrobert.codegpt.agent.strategy.ParentSearchProgress({ 1 }, true, "/workspace")
        val read: ReadTool.Result = ReadTool.Result.Success("api/Main.java", "class Main {}", 1, false, "java")
        val call = Message.Tool.Call("read", "Read", """{"file_path":"api/Main.java"}""", ResponseMetaInfo.Empty)
        guard.record(listOf(call), listOf(ai.koog.agents.core.environment.ReceivedToolResult(
            "read", "Read", ai.koog.serialization.JSONObject(emptyMap()), "Read", "class Main {}",
            ai.koog.agents.core.environment.ToolResultKind.Success,
            koogJsonSerializer.encodeToJSONElement(read, ai.koog.serialization.typeToken<ReadTool.Result>())
        )))
        val hit = IntelliJSearchTool.SearchMatch("/workspace/api/Main.java", 1, 6, "Main", "class Main {}")
        val result = IntelliJSearchTool.Result("Main", "project", 1, listOf(hit), "api/Main.java:1: Main")
        val empty = IntelliJSearchTool.Result("missing", "project", 0, emptyList(), "0",
            coverage = IntelliJSearchTool.Coverage.COMPLETE, evidence = IntelliJSearchTool.Evidence.LITERAL)
        val query = searchCall("missing")
        guard.record(listOf(searchCall("Main"), query), listOf(observation("Main", result), observation("missing", empty)))
        assertThat(requireNotNull(guard.priorEmptyHint(query))).doesNotContain("api/Main.java")
    }

    fun testClippedReadOnlyRetiresCompleteLines() {
        val leads = ee.carlrobert.codegpt.agent.strategy.SearchLeads("/workspace")
        val query = IntelliJSearchTool.Args("lookup", mode = "text", outputMode = "content")
        val hits = listOf(12, 11).map { IntelliJSearchTool.SearchMatch("/workspace/module.js", it, 0, "lookup", null) }
        val result = IntelliJSearchTool.Result("lookup", "project", 2, hits, "module.js:12: lookup\nmodule.js:11: lookup")
        leads.observe(query, result, result.output)
        leads.observe(ReadTool.Result.Success("module.js", "lookup\nlook", 2, false, "js",
            startLine = 11, clipped = true, clippedLine = 12))
        assertThat(leads.hint()).contains("\"offset\":12").doesNotContain("\"offset\":11")
    }

    fun testFollowRequiresVisibleMatchLiveApprovalAndReadToolOnce() {
        var revision = 1
        var allowed = false
        val guard = ee.carlrobert.codegpt.agent.strategy.ParentSearchProgress({ revision }, true, "/workspace",
            permitFollow = { allowed && it == "api/Client.js" })
        val hit = IntelliJSearchTool.SearchMatch("/workspace/api/Client.js", 15, 1, "sample", null)
        val result = IntelliJSearchTool.Result("slow", "project", null, listOf(hit),
            "api/Client.js:15 (literal match)", IntelliJSearchTool.Status.TIMED_OUT)
        val calls = listOf(searchCall("slow"))
        guard.record(calls, listOf(observation("slow", result)))
        val actual = ToolRunProgress(project = project, taskRecovery = true).searches
        actual.record(calls, listOf(observation("slow", result.copy(matches = listOf(hit.copy(file = "api/Client.js"))))))
        assertEquals(calls.single(), actual.redirectRepeated(calls, true))
        assertEquals(calls.single(), guard.redirectRepeated(calls, true))
        allowed = true
        val other = searchCall("other")
        guard.record(listOf(other), listOf(observation("other", result.copy(matches = emptyList(), output = "Timeout"))))
        assertEquals(other, guard.redirectRepeated(listOf(other), true))
        assertEquals(calls.single(), guard.redirectRepeated(calls, false))
        val next = requireNotNull(guard.redirectRepeated(calls, true))
        assertEquals("Read", next.tool)
        assertEquals(calls.single().id, next.id)
        assertThat(next.content).contains("Client.js", "\"offset\":15")
        assertEquals(calls.single(), guard.redirectRepeated(calls, true))
        revision++
        assertNull(guard.redirectRepeated(calls, true))
    }

    fun testAutomaticFollowCannotExpandResourceMetadata() {
        val leads = ee.carlrobert.codegpt.agent.strategy.SearchLeads("/workspace")
        val query = IntelliJSearchTool.Args("key", mode = "text", outputMode = "content")
        val match = IntelliJSearchTool.SearchMatch("/workspace/config/application.properties", 2, null, "key", null)
        val result = IntelliJSearchTool.Result("key", "project", 1, listOf(match), "config/application.properties:2: key")
        leads.observe(query, result, result.output)
        assertNull(leads.best(query))
        assertTrue(leads.available())
    }

    fun testRecoveryUsesOnlyVisibleFileLeadsAndRetiresThemOnRevision() {
        var revision = 1
        val guard = ee.carlrobert.codegpt.agent.strategy.ParentSearchProgress({ revision }, true, "/workspace")
        val match = IntelliJSearchTool.SearchMatch("/workspace/api/Client.js", null, null, "Client.js", "Exact filename")
        val timed = IntelliJSearchTool.Result("slow", "project", null, listOf(match),
            "Partial leads\napi/Client.js (exact filename)", IntelliJSearchTool.Status.TIMED_OUT)
        val call = searchCall("slow")
        guard.record(listOf(call), listOf(observation("slow", timed)))
        val hint = requireNotNull(guard.skippedResult(listOf(call))).content
        assertThat(hint).contains("unknown", "api/Client.js", "\"offset\":1").doesNotContain("/workspace")
        revision++
        assertNull(guard.skippedResult(listOf(call)))
        guard.record(listOf(call), listOf(observation("slow", timed.copy(output = "Timeout"))))
        assertThat(requireNotNull(guard.skippedResult(listOf(call))).content).doesNotContain("Client.js")
    }

    fun testRecoveryBoundsFileOnlyResultsAndExcludesDeniedAndOutsidePaths() {
        val leads = ee.carlrobert.codegpt.agent.strategy.SearchLeads("/workspace")
        val query = IntelliJSearchTool.Args("symbol", mode = "text", outputMode = "files_with_matches")
        val files = listOf("/workspace-2/outside.js", "/workspace/../escape.js", "/workspace/.git/data",
            "/workspace/bad\nname.js") + (1..6).map { "/workspace/part$it/app.js" }
        val hits = files.map { IntelliJSearchTool.SearchMatch(it, 82, 1, "hidden", "private") }
        val result = IntelliJSearchTool.Result("symbol", "project", hits.size, hits, files.joinToString("\n"))
        leads.observe(query, result.copy(status = IntelliJSearchTool.Status.DENIED), result.output)
        assertFalse(leads.available())
        leads.observe(query, result, files.take(5).joinToString("\n"))
        assertThat(leads.hint()).contains("part1/app.js", "\"offset\":1").doesNotContain("part2", "private",
            "hidden", "82", "outside", "escape", "bad", ".git")
        leads.observe(query, result, result.output)
        assertEquals(3, leads.hint().lines().count { it.contains("file_path") })
        leads.clear()
        assertFalse(leads.available())
    }

    fun testContinueRetainsOnlyClosedSearchesInTheSameTab() {
        val history = ee.carlrobert.codegpt.agent.strategy.SearchContinuation()
        var revision = 1
        fun turn(text: String) = ee.carlrobert.codegpt.agent.strategy.ParentSearchProgress({ revision }, true)
            .apply { beginTurn(history, MessageWithContext(text)) }
        val empty = IntelliJSearchTool.Result("needle", "project", 0, emptyList(), "0",
            coverage = IntelliJSearchTool.Coverage.COMPLETE, evidence = IntelliJSearchTool.Evidence.LITERAL)
        val calls = listOf(searchCall("needle"), searchCall("slow"))
        fun record() {
            val guard = turn("start")
            guard.select(calls)
            guard.record(calls, listOf(observation("needle", empty),
                observation("slow", empty.copy(pattern = "slow", status = IntelliJSearchTool.Status.TIMED_OUT))))
        }
        record()
        val next = turn("devam")
        val fresh = searchCall("other")
        assertEquals(listOf(fresh), next.select(calls + fresh))
        for (call in calls) assertNotNull(next.skippedResult(listOf(call)))
        next.select(calls)
        assertNotNull(next.takeRecovery())
        assertFalse(turn("continue").isFresh(calls.first()))
        revision++
        assertTrue(turn("continue").isFresh(calls.first()))
        record()
        assertTrue(turn("retry explicitly").isFresh(calls.last()))
    }

    fun testOnlyCoveredAndPairedSearchesCanCloseAnEmptyScope() {
        val legacy = ToolSpecs.decodeResultOrNull("IntelliJSearch",
            """{"pattern":"needle","scope":"project","totalMatches":0,"matches":[],"output":"0"}""")
            as IntelliJSearchTool.Result
        assertFalse(legacy.definitiveEmpty())
        val complete = legacy.copy(coverage = IntelliJSearchTool.Coverage.COMPLETE,
            evidence = IntelliJSearchTool.Evidence.LITERAL)
        val call = searchCall("needle")
        val format = searchCall("needle", "count")
        for (value in listOf(legacy, complete, complete.copy(displayClipped = true),
            complete.copy(coverage = IntelliJSearchTool.Coverage.PARTIAL),
            complete.withAlternatives(listOf("alias" to legacy.copy(status = IntelliJSearchTool.Status.DENIED)), 10),
            complete.withAlternatives(listOf("alias" to legacy.copy(status = IntelliJSearchTool.Status.TIMED_OUT)), 10))) {
            var revision = 1
            val guard = ee.carlrobert.codegpt.agent.strategy.ParentSearchProgress(revision = { revision })
            val helper = ExploreBudget()
            val calls = listOf(call)
            val results = listOf(observation("needle", value))
            guard.select(calls)
            guard.record(calls, listOf(observation("other", complete)))
            assertNull(guard.priorEmptyHint(format))
            guard.record(calls, results)
            helper.select(calls, 0)
            helper.collect(results)
            assertEquals(value == complete, guard.priorEmptyHint(format) != null)
            val terminal = value.denied() || value.timedOut()
            assertEquals(terminal || value == complete, helper.select(listOf(format), 0).single() is Message.Assistant)
            if (terminal) {
                val skipped = requireNotNull(guard.skippedResult(listOf(format)))
                assertTrue(skipped.content.contains(if (value.denied()) "denied" else "timed-out"))
            }
            assertEquals(searchCall("narrow"), helper.select(listOf(searchCall("narrow")), 0).single())
            revision++
            assertNull(guard.skippedResult(calls))
            assertNull(guard.priorEmptyHint(call))
        }
    }

    fun testAmbiguousResultsCannotCloseAnotherQuery() {
        val empty = IntelliJSearchTool.Result("one", "project", 0, emptyList(), "",
            coverage = IntelliJSearchTool.Coverage.COMPLETE, evidence = IntelliJSearchTool.Evidence.LITERAL)
        val hit = empty.copy(pattern = "two", totalMatches = 1,
            matches = listOf(IntelliJSearchTool.SearchMatch("file", 1, 0, "two", null)))
        val calls = listOf(searchCall("one"), searchCall("two", id = "one"))
        val results = listOf(observation("one", empty), observation("one", hit))
        val parent = ee.carlrobert.codegpt.agent.strategy.ParentSearchProgress()
        parent.record(calls, results)
        assertNull(parent.priorEmptyHint(searchCall("one", "count")))
        val helper = ExploreBudget()
        helper.select(calls, 0)
        helper.collect(results)
        val next = searchCall("two", "count")
        assertEquals(listOf(next), helper.select(listOf(next), 0))
        val opaque = observation("one", empty).copy(result = null, content = "Total matches: 0")
        parent.record(calls.take(1), listOf(opaque))
        assertNull(parent.priorEmptyHint(searchCall("one", "count")))
    }

    fun testExploreOverlappingSearchesAndBoundedResults() {
        val budget = ExploreBudget()
        fun search(query: String, matches: String): ai.koog.agents.core.environment.ReceivedToolResult {
            val hits = if (matches == "0") emptyList() else listOf(
                IntelliJSearchTool.SearchMatch(matches.substringAfter('\n'), null, null, "match", null))
            return observation(query, IntelliJSearchTool.Result(query, "project", hits.size, hits,
                "Pattern: $query\nTotal matches: $matches"))
        }
        for (query in listOf("pom", "pom.xml", "xml")) {
            assertThat(budget.beforeRequest(1000, 8192)).isNull()
            budget.select(listOf(searchCall(query)), 0)
            budget.collect(listOf(search(query, "1\nmodule/pom.xml")))
        }
        assertThat(budget.beforeRequest(1000, 8192)).isNull()
        val fresh = searchCall("dependency")
        assertEquals(listOf(fresh), budget.select(listOf(fresh, searchCall("xml")), 0))
        assertThat(budget.select(listOf(searchCall("pom")), 0).single().content)
            .startsWith("Incomplete:").contains("module/pom.xml")
        val different = ExploreBudget()
        val large = (1..8).map { search("match-$it", "1\n" + "a".repeat(6000)) }
        val bounded = different.collect(large)
        assertThat(bounded.map { it.id }).isEqualTo(large.map { it.id })
        assertThat(bounded.sumOf { it.content.length }).isLessThanOrEqualTo(24_000)
        assertThat(bounded.first().content).contains("Explore excerpt")
        repeat(3) { different.collect(listOf(search("other-$it", "0"))) }
        assertThat(different.beforeRequest(10, 8192)).isNull()
    }

    fun testExploreLimitsBoundFreshBatchesRoundsAndRepeatedContext() {
        fun read(line: Int) = Message.Tool.Call(
            "id-$line", "Read", """{"file_path":"Main.java","offset":$line,"limit":1}""", ResponseMetaInfo.Empty
        )
        val calls = ExploreBudget()
        repeat(3) { round ->
            assertThat(calls.select((1..8).map { read(round * 8 + it) }, 100)).hasSize(8)
        }
        assertThat(calls.select(listOf(read(25)), 12).single().content).startsWith("Incomplete:")
        val rounds = ExploreBudget()
        repeat(12) { assertThat(rounds.select(listOf(read(it + 1)), 10).single()).isInstanceOf(Message.Tool.Call::class.java) }
        assertThat(rounds.select(listOf(read(13)), 10).single().content).contains("tool budget")
        val partial = ExploreBudget()
        repeat(3) { round ->
            val start = round * 7 + 1
            assertThat(partial.select((start until start + 7).map(::read), 10)).hasSize(7)
        }
        assertThat(partial.select((22..30).map(::read), 10)).hasSize(3)
        assertThat(partial.select(listOf(read(25)), 10).single().content).contains("24 calls for this subagent")
        val budget = ExploreBudget()
        repeat(6) { assertThat(budget.beforeRequest(20_000, 64_000)).isNull() }
        assertThat(budget.beforeRequest(1, 64_000)?.single()?.content).contains("cumulative")
        assertThat(ExploreBudget().beforeRequest(4097, 4096)?.single()?.content).contains("context")
    }

    private val reviewTools = setOf("read", "intellijsearch", "diagnostics", "exit")

    private fun runReview(
        general: Boolean = false,
        names: Set<String> = reviewTools,
        checkpoint: ChildCheckpoint? = null,
        approve: (suspend (String, String) -> Boolean)? = null,
        run: suspend (GraphAIAgent<String, String>) -> String = { it.run("Review the entry point.") },
        respond: suspend (Int, Prompt, List<ToolDescriptor>) -> List<Message.Response>
    ): String {
        val session = "review-" + java.util.UUID.randomUUID()
        val executor = object : PromptExecutor() {
            var turns = 0
            override suspend fun execute(
                prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>
            ): List<Message.Response> = respond(++turns, prompt, tools)
            override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
                error("Unexpected streaming request")
            override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
                error("Unexpected moderation request")
            override fun close() = Unit
        }
        val install: GraphAIAgent.FeatureContext.() -> Unit = {}
        val method = if (general) "createGeneralPurposeAgent" else "createManualAgentWithExecutor"
        val factory = AgentFactory::class.java.declaredMethods.single { it.name == method }
            .apply { isAccessible = true }
        val child = if (general) {
            factory.invoke(AgentFactory, project, session, null, install, null,
                SubagentTool.parse(names), executor, fixtureModel(), null, HookManager(project))
        } else {
            factory.invoke(AgentFactory, project, session, "Impact review", "Check the entry point.",
                names, approve, install, executor, fixtureModel(), null,
                HookManager(project).apply { childCheckpoint = checkpoint })
        } as GraphAIAgent<String, String>
        try {
            return runBlocking { withTimeout(10_000) { run(child) } }
        } finally {
            runBlocking { child.close() }
            ToolRunContext.cleanupSession(session)
        }
    }

    private fun reviewRead(turn: Int) = Message.Tool.Call(
        "read-$turn", "Read", """{"file_path":"Entry.java"}""", ResponseMetaInfo.Empty
    )

    private fun assertDuplicateReviewStops(general: Boolean) {
        File(requireNotNull(project.basePath), "Entry.java").writeText("class Entry {}")
        var requests = 0
        val output = runReview(general) { turn, _, tools ->
            requests++
            assertThat(tools.map { it.name }).contains("Read", "IntelliJSearch", "Diagnostics")
                .doesNotContain("Edit", "Write")
            if (turn <= 2) listOf(reviewRead(turn))
            else listOf(Message.Assistant("Repeated work continued", ResponseMetaInfo.Empty))
        }
        assertThat(requests).isEqualTo(2)
        assertThat(output).startsWith("Incomplete:").contains("Entry.java", "class Entry")
    }

    fun testManualReadOnlyReviewStopsDuplicates() = assertDuplicateReviewStops(false)

    fun testGeneralReadOnlyReviewStopsDuplicates() = assertDuplicateReviewStops(true)

    fun testReadOnlyReviewFinishesWithFreshFindings() {
        val root = requireNotNull(project.basePath)
        File(root, "Entry.java").writeText("class Entry extends Base {}")
        File(root, "Base.java").writeText("class Base {}")
        for (general in listOf(false, true)) {
            val output = runReview(general) { turn, prompt, _ ->
                when (turn) {
                    1 -> listOf(reviewRead(turn))
                    2 -> listOf(Message.Tool.Call("base", "Read", """{"file_path":"Base.java"}""", ResponseMetaInfo.Empty))
                    3 -> {
                        val results = prompt.messages.filterIsInstance<Message.Tool.Result>()
                        assertThat(results.map { it.id }).containsExactly("read-1", "base")
                        assertThat(results[0].content).contains("extends Base")
                        assertThat(results[1].content).contains("class Base")
                        listOf(Message.Assistant("Entry extends Base", ResponseMetaInfo.Empty))
                    }
                    else -> error("Unexpected additional turn")
                }
            }
            assertThat(output).isEqualTo("Entry extends Base")
        }
    }

    fun testReadOnlyReviewStopsInvalidDiagnosticsWithPriorEvidence() {
        File(requireNotNull(project.basePath), "Entry.java").writeText("class Entry {}")
        for (general in listOf(false, true)) {
            val output = runReview(general) { turn, prompt, _ ->
                assertThat(prompt.messages.joinToString { it.content }).doesNotContain("PRIVATE_MARKER")
                when (turn) {
                    1 -> listOf(reviewRead(turn))
                    2, 3 -> {
                        if (turn == 3) {
                            assertThat(prompt.messages.filterIsInstance<Message.Tool.Result>().last().content)
                                .contains("Diagnostics requires", "errors_only")
                        }
                        listOf(Message.Tool.Call("bad-$turn", "Diagnostics",
                            """{"file_path":"PRIVATE_MARKER","filter":"unsupported"}""", ResponseMetaInfo.Empty))
                    }
                    else -> error("Invalid calls should have stopped")
                }
            }
            assertThat(output).startsWith("Incomplete: repeated invalid").contains("class Entry")
                .doesNotContain("PRIVATE_MARKER")
        }
    }

    fun testReadOnlyDiagnosticsDistinguishesFiltersAndKeepsEvidence() {
        val budget = ExploreBudget()
        fun diagnostics(id: String, extra: String) = Message.Tool.Call(
            id, "Diagnostics", """{"file_path":"Entry.java"$extra}""", ResponseMetaInfo.Empty
        )
        val first = diagnostics("first", "")
        val same = diagnostics("duplicate", ""","filter":"errors_only"""")
        val all = diagnostics("all", ""","filter":"all"""")
        assertThat(budget.select(listOf(first, same, all), 10)).containsExactly(first, all)
        val args = ai.koog.serialization.JSONObject(emptyMap())
        budget.collect(listOf(ai.koog.agents.core.environment.ReceivedToolResult(
            "first", "Diagnostics", args, "Diagnostics", "Line 2 missing symbol",
            ai.koog.agents.core.environment.ToolResultKind.Success, args
        )))
        assertThat(budget.select(listOf(same), 10).single().content)
            .startsWith("Incomplete:").contains("Entry.java", "Line 2 missing symbol")
    }

    fun testWriteCapableHelpersKeepRepeatedReads() {
        File(requireNotNull(project.basePath), "Entry.java").writeText("class Entry {}")
        for (general in listOf(false, true)) {
            for (write in listOf("Edit", "Write")) {
                val output = runReview(general, reviewTools + write.lowercase()) { turn, prompt, tools ->
                    assertThat(tools.map { it.name }).contains(write)
                    if (turn <= 2) listOf(reviewRead(turn))
                    else {
                        assertThat(prompt.messages.filterIsInstance<Message.Tool.Result>().map { it.id })
                            .containsExactly("read-1", "read-2")
                        listOf(Message.Assistant("Rechecked", ResponseMetaInfo.Empty))
                    }
                }
                assertThat(output).isEqualTo("Rechecked")
            }
        }
    }

    fun testCancelManualReviewDuringFollowUp() = cancelReview(reviewTools)

    fun testCancelWritableChildDuringFollowUp() = cancelReview(reviewTools + setOf("edit", "write"))

    fun testWritableChildLongProductiveRunStopsBeforeHardLimit() {
        File(requireNotNull(project.basePath), "Book.txt").writeText((1..140).joinToString("\n") { "PRIVATE_$it" })
        var requests = 0
        val output = runReview(names = reviewTools + setOf("edit", "write")) { turn, prompt, tools ->
            requests++
            assertThat(tools.map { it.name }).contains("Read", "Write", "Edit")
            val results = prompt.messages.filterIsInstance<Message.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<Message.Tool.Call>().map { it.id }, results.map { it.id })
            if (turn > 1) assertThat(results.last().content).contains("PRIVATE_" + (turn - 1))
            listOf(Message.Tool.Call("page-$turn", "Read",
                """{"file_path":"Book.txt","offset":$turn,"limit":1}""", ResponseMetaInfo.Empty))
        }
        assertThat(requests).isBetween(120, 124)
        assertThat(output).startsWith("Incomplete: step budget").contains("Tool results: $requests.")
            .doesNotContain("Book.txt", "PRIVATE_", requireNotNull(project.basePath))
    }

    fun testResumedChildRetainsResultsWithoutReplayingWrites() {
        val point = ChildCheckpoint(TaskTool.Args("Notes", "Write report", "custom"), null, "one", "fixture")
        var approvals = 0
        fun run(checkpoint: ChildCheckpoint, resume: Boolean) = runReview(
            names = reviewTools + "write", checkpoint = checkpoint, approve = { _, _ -> approvals++; true },
            run = { child ->
                com.intellij.testFramework.PlatformTestUtil.waitForFuture(java.util.concurrent.CompletableFuture.supplyAsync {
                    runBlocking { withTimeout(8_000) { child.run(point.args.prompt) } }
                })
            }
        ) { turn, prompt, _ ->
            val results = prompt.messages.filterIsInstance<Message.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<Message.Tool.Call>().map { it.id }, results.map { it.id })
            assertEquals((if (resume) 1 else 0) + turn - 1, results.size)
            if (turn == 1) {
                if (resume) assertThat(prompt.messages.last().content).contains("Resume the original task")
                listOf(Message.Tool.Call("write-$resume", "Write",
                    """{"file_path":"ResumedChildReport.md","content":"Verified result"}""", ResponseMetaInfo.Empty))
            } else {
                if (resume) assertThat(results.last().content).contains("Skipped duplicate")
                listOf(Message.Assistant(if (resume) "Checked" else "Incomplete: paused", ResponseMetaInfo.Empty))
            }
        }
        assertEquals("Incomplete: paused", run(point, false))
        assertEquals(2, point.history().size)
        assertEquals("Checked", run(point.fork(), true))
        assertEquals(1, approvals)
        assertEquals("Verified result", File(requireNotNull(project.basePath), "ResumedChildReport.md").readText())
    }

    fun testWritableChildHonorsRejectionAndSkipsRepeatedApprovedWrite() {
        val file = File(requireNotNull(project.basePath), "Report.md")
        var approvals = 0
        fun request() = runReview(names = reviewTools + setOf("edit", "write"), approve = { name, details ->
            assertEquals("Write", name)
            assertThat(details).contains("Report.md", "Verified result")
            ++approvals == 2
        }, run = { child ->
            com.intellij.testFramework.PlatformTestUtil.waitForFuture(java.util.concurrent.CompletableFuture.supplyAsync {
                runBlocking { withTimeout(8_000) { child.run("Write a synthetic report.") } }
            })
        }) { turn, prompt, _ ->
            val results = prompt.messages.filterIsInstance<Message.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<Message.Tool.Call>().map { it.id }, results.map { it.id })
            when (turn) {
                2 -> assertEquals("Verified result", file.readText())
                3 -> {
                    assertThat(results.last().content).contains("Skipped duplicate")
                    return@runReview listOf(Message.Assistant("Checked", ResponseMetaInfo.Empty))
                }
                else -> check(turn == 1)
            }
            listOf(Message.Tool.Call("write-$turn", "Write",
                """{"file_path":"Report.md","content":"Verified result"}""", ResponseMetaInfo.Empty))
        }
        assertThat(request()).startsWith("Change declined.").contains("Confirmed file changes: 0")
        assertEquals(1, approvals)
        assertFalse(file.exists())
        assertEquals("Checked", request())
        assertEquals(2, approvals)
        assertEquals("Verified result", file.readText())
    }

    fun testWritableChildBoundsCompletedEmptySearchAcrossFormatsAndFreshIds() {
        val root = File(requireNotNull(project.basePath))
        val file = File(root, "includes/synthetic.txt")
        file.parentFile.mkdirs()
        file.writeText("PrivateFixture")
        val fs = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
        val directory = requireNotNull(fs.refreshAndFindFileByIoFile(root))
        if (!com.intellij.openapi.roots.ProjectFileIndex.getInstance(project).isInContent(directory)) {
            com.intellij.testFramework.PsiTestUtil.addContentRoot(myFixture.module, directory)
        }
        requireNotNull(fs.refreshAndFindFileByIoFile(file))
        fun lookup(id: String, format: String = "content", term: String = "example.jsp") =
            Message.Tool.Call(id, "IntelliJSearch",
                """{"path":"includes","mode":"text","scope":"directory","pattern":"$term","limit":5,"outputMode":"$format"}""",
                ResponseMetaInfo.Empty)
        fun alternate(id: String) = Message.Tool.Call(id, "IntelliJSearch",
            """{"limit":5,"pattern":"EXAMPLE.jsp","mode":"text","caseSensitive":false,"scope":"DIRECTORY","path":"includes/"}""",
            ResponseMetaInfo.Empty)
        for (continueWork in listOf(false, true)) {
            var turns = 0
            val output = runReview(names = setOf("read", "intellijsearch", "edit", "write", "exit"),
                run = { child ->
                    com.intellij.testFramework.PlatformTestUtil.waitForFuture(java.util.concurrent.CompletableFuture.supplyAsync {
                        runBlocking { withTimeout(15_000) { child.run("Locate the synthetic template.") } }
                    })
                }) { turn, prompt, _ ->
                turns++
                val results = prompt.messages.filterIsInstance<Message.Tool.Result>()
                assertEquals(prompt.messages.filterIsInstance<Message.Tool.Call>().map { it.id }, results.map { it.id })
                when (turn) {
                    1 -> listOf(lookup("first"), alternate("duplicate"))
                    2 -> {
                        assertThat(results.single().content).contains("Total matches: 0").doesNotContain("timed out")
                        listOf(lookup("second", "count"))
                    }
                    3 -> {
                        assertThat(results.last().content).contains("Total matches: 0")
                        listOf(lookup("third", "files_with_matches"), alternate("fourth"))
                    }
                    4 -> {
                        assertThat(results.last().content).contains("Skipped").doesNotContain("timed out")
                        if (!continueWork) listOf(alternate("fifth")) else listOf(
                            lookup("again"), lookup("changed", term = "PrivateFixture"),
                            Message.Tool.Call("direct", "Read", """{"file_path":"includes/synthetic.txt"}""", ResponseMetaInfo.Empty)
                        )
                    }
                    5 -> {
                        assertEquals(2, results.count { it.content.contains("Total matches: 0") })
                        if (continueWork) {
                            assertEquals(listOf("changed", "direct"), results.takeLast(2).map { it.id })
                            assertThat(results[results.lastIndex - 1].content).contains("Total matches: 1")
                            assertThat(results.last().content).contains("PrivateFixture")
                            listOf(Message.Assistant("Verified", ResponseMetaInfo.Empty))
                        } else {
                            assertEquals(2, results.count { it.content.contains("Skipped") })
                            listOf(lookup("sixth"))
                        }
                    }
                    else -> error("Unbounded retry")
                }
            }
            assertEquals(5, turns)
            if (continueWork) assertEquals("Verified", output)
            else assertThat(output).startsWith("Incomplete:").doesNotContain("example.jsp", "includes", "PrivateFixture", root.path)
        }
    }

    fun testWritableChildCanMoveOnAfterTimeoutAndNewEvidence() {
        val root = File(requireNotNull(project.basePath))
        File(root, "webapp").mkdirs()
        File(root, "Entry.java").writeText("class Entry {}")
        fun query(id: String, term: String) = Message.Tool.Call(id, "IntelliJSearch",
            """{"pattern":"$term","scope":"directory","path":"webapp","mode":"names"}""", ResponseMetaInfo.Empty)
        com.intellij.testFramework.DumbModeTestUtils.runInDumbModeSynchronously(project) {
            val output = runReview(names = setOf("read", "intellijsearch", "edit", "write", "exit"),
                run = { child ->
                    com.intellij.testFramework.PlatformTestUtil.waitForFuture(java.util.concurrent.CompletableFuture.supplyAsync {
                        runBlocking { withTimeout(20_000) { child.run("Inspect the synthetic entry.") } }
                    })
                }) { turn, prompt, _ ->
                val results = prompt.messages.filterIsInstance<Message.Tool.Result>()
                assertEquals(prompt.messages.filterIsInstance<Message.Tool.Call>().map { it.id }, results.map { it.id })
                when (turn) {
                    1 -> listOf(query("a", "first"), query("b", "other"))
                    2, 3 -> listOf(query("a-$turn", "first"))
                    4 -> {
                        assertEquals(2, results.count { it.content.contains("Skipped") })
                        listOf(reviewRead(turn))
                    }
                    5 -> {
                        assertThat(results.last().content).contains("class Entry")
                        listOf(query("b-2", "other"))
                    }
                    6 -> {
                        assertThat(results.last().content).contains("Skipped", "unknown")
                        listOf(Message.Assistant("Entry checked", ResponseMetaInfo.Empty))
                    }
                    else -> error("Unexpected retry")
                }
            }
            assertEquals("Entry checked", output)
        }
    }

    fun testWritableChildBoundsTimedOutSearchAndKeepsUnrelatedReads() {
        val root = File(requireNotNull(project.basePath))
        File(root, "webapp").mkdirs()
        File(root, "Entry.java").writeText("class PrivateEntry {}")
        fun lookup(id: String, explicit: Boolean) = Message.Tool.Call(id, "IntelliJSearch", if (explicit)
            """{"mode":"names","caseSensitive":false,"scope":"directory","outputMode":"content","path":"webapp","limit":30,"pattern":"widget-1.2.js"}"""
            else """{"pattern":"widget-1.2.js","limit":30,"path":"webapp","scope":"directory","mode":"names"}""",
            ResponseMetaInfo.Empty)
        com.intellij.testFramework.DumbModeTestUtils.runInDumbModeSynchronously(project) {
            val output = runReview(names = setOf("read", "intellijsearch", "edit", "write", "exit"),
                run = { child ->
                    com.intellij.testFramework.PlatformTestUtil.waitForFuture(java.util.concurrent.CompletableFuture.supplyAsync {
                        runBlocking { withTimeout(15_000) { child.run("Inspect the synthetic project.") } }
                    })
                }) { turn, prompt, _ ->
                val results = prompt.messages.filterIsInstance<Message.Tool.Result>()
                assertEquals(prompt.messages.filterIsInstance<Message.Tool.Call>().map { it.id }, results.map { it.id })
                when (turn) {
                    1 -> listOf(lookup("first", false), lookup("duplicate", true))
                    2 -> {
                        assertThat(results.single().content).contains("Search timed out").doesNotContain("Total matches")
                        listOf(lookup("repeat", true), lookup("repeat2", false))
                    }
                    3 -> {
                        assertThat(results.last().content).contains("Skipped", "unknown", "independent")
                        listOf(lookup("again", false), reviewRead(turn))
                    }
                    4 -> {
                        assertEquals(listOf("first", "repeat", "read-3"), results.map { it.id })
                        assertThat(results.last().content).contains("PrivateEntry")
                        listOf(lookup("retry", false))
                    }
                    5 -> {
                        assertThat(results.last().content).contains("Skipped")
                        listOf(lookup("end", true))
                    }
                    else -> error("Unbounded retry")
                }
            }
            assertThat(output).startsWith("Incomplete:").contains("Confirmed file changes: 0")
                .doesNotContain("PrivateEntry", "webapp", "widget", "Entry.java", root.path)
        }
    }

    fun testWritableChildStopsStagnantAndInvalidRounds() {
        File(requireNotNull(project.basePath), "Entry.java").writeText("class PrivateEntry {}")
        for (invalid in listOf(false, true)) {
            var requests = 0
            val output = runReview(names = reviewTools + setOf("edit", "write")) { turn, prompt, _ ->
                requests++
                check(turn <= 6)
                val results = prompt.messages.filterIsInstance<Message.Tool.Result>()
                assertEquals(prompt.messages.filterIsInstance<Message.Tool.Call>().map { it.id }, results.map { it.id })
                if (invalid) listOf(Message.Tool.Call("bad-$turn", "Edit",
                    """{"file_path":"Entry.java","old_string":"PrivateEntry","new_string":"Hidden$turn"}""",
                    ResponseMetaInfo.Empty))
                else listOf(reviewRead(turn))
            }
            assertEquals(if (invalid) 4 else 5, requests)
            assertThat(output).startsWith("Incomplete: repeated tools").contains("Confirmed file changes: 0.")
                .doesNotContain("PrivateEntry", "Hidden", "Entry.java", requireNotNull(project.basePath))
        }
    }

    private fun cancelReview(names: Set<String>) {
        File(requireNotNull(project.basePath), "Entry.java").writeText("class Entry {}")
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val stopped = kotlinx.coroutines.CompletableDeferred<Unit>()
        val output = runReview(names = names, run = { child ->
            kotlinx.coroutines.coroutineScope {
                val job = async { child.run("Inspect the entry point.") }
                started.await()
                job.cancel()
                job.join()
                assertThat(job.isCancelled).isTrue()
                assertThat(stopped.isCompleted).isTrue()
                "Cancelled"
            }
        }) { turn, _, _ ->
            if (turn == 1) listOf(reviewRead(turn))
            else try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }
        assertThat(output).isEqualTo("Cancelled")
    }

    fun testEmptyAndFailedHelperResponsesRetainOnlySuccessfulReads() {
        File(requireNotNull(project.basePath), "Entry.java").writeText("class Entry {}")
        for (fail in listOf(true, false)) {
            val answer = runReview { turn, _, _ ->
                if (turn == 1) listOf(reviewRead(turn)) else if (fail) error("PRIVATE_ERROR") else emptyList()
            }
            assertThat(answer).startsWith("Incomplete:").contains("Entry.java:1", "class Entry", "Next:")
                .doesNotContain("PRIVATE_ERROR")
        }
    }

    fun testFinalAnswerToolCallsNeverRun() {
        val point = ChildCheckpoint(TaskTool.Args("Review", "Read", "custom"), null, "one", "fixture")
        point.limits = HelperLimits(rounds = 1)
        File(requireNotNull(project.basePath), "Entry.java").writeText("class Entry {}")
        var requests = 0
        val answer = runReview(checkpoint = point) { turn, _, tools ->
            requests++
            if (turn == 1) listOf(reviewRead(turn)) else {
                assertTrue(tools.isEmpty())
                listOf(Message.Tool.Call("extra","Read","""{"file_path":"PRIVATE_FILE"}""",ResponseMetaInfo.Empty))
            }
        }
        assertEquals(2,requests)
        assertThat(answer).contains("Entry.java:1", "class Entry").doesNotContain("PRIVATE_FILE")
    }

    fun testConfiguredReviewReturnsEvidenceWhenSummaryFails() {
        val point = ChildCheckpoint(TaskTool.Args("Review", "Read", "custom"), null, "one", "fixture")
        point.limits = HelperLimits(rounds = 1)
        File(requireNotNull(project.basePath), "Entry.java").writeText("class Entry {}\nclass Tail {}")
        var turns = 0
        val answer = runReview(checkpoint = point) { turn, _, tools ->
            turns++
            if (turn == 1) listOf(reviewRead(turn)) else {
                assertTrue(tools.isEmpty())
                error("PRIVATE_ERROR")
            }
        }
        assertEquals(2,turns)
        assertThat(answer).startsWith("Incomplete:").contains("Entry.java:1", "Tail", "Open:", "Next:")
            .doesNotContain("PRIVATE_ERROR")
    }

    fun testManualReadOnlyReviewHasFiniteFreshRounds() {
        File(requireNotNull(project.basePath), "Entry.java").writeText((1..20).joinToString("\n") { "entry-$it" })
        val output = runReview { turn, prompt, _ ->
            check(turn <= 13)
            if (turn == 13) {
                assertThat(prompt.messages.last().content).contains("No tools", "Entry.java:12")
                return@runReview listOf(Message.Assistant("Verified through page twelve.", ResponseMetaInfo.Empty))
            }
            assertThat(prompt.messages.filterIsInstance<Message.Tool.Result>()).hasSize(turn - 1)
            listOf(Message.Tool.Call("page-$turn", "Read",
                """{"file_path":"Entry.java","offset":$turn,"limit":1}""", ResponseMetaInfo.Empty))
        }
        assertThat(output).startsWith("Incomplete: tool budget reached")
            .contains("entry-1", "entry-12", "Verified through page twelve.").doesNotContain("entry-13")
    }

    fun testOversizedChildBatchRunsUsefulSubsetAndCanRequestRemainder() {
        val root = requireNotNull(project.basePath)
        File(root, "Batch.txt").writeText((1..10).joinToString("\n") { "result-$it" })
        val output = runReview { turn, prompt, _ ->
            fun read(line: Int) = Message.Tool.Call("r$line", "Read",
                """{"file_path":"Batch.txt","offset":$line,"limit":1}""", ResponseMetaInfo.Empty)
            val results = prompt.messages.filterIsInstance<Message.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<Message.Tool.Call>().map { it.id }, results.map { it.id })
            when (turn) {
                1 -> (1..10).map(::read)
                2 -> {
                    assertEquals((1..8).map { "r$it" }, results.map { it.id })
                    assertThat(results.last().content).contains("result-8", "2 extra calls were not run")
                    listOf(read(9), read(10))
                }
                3 -> {
                    assertEquals((1..10).map { "r$it" }, results.map { it.id })
                    assertThat(results.last().content).contains("result-10").doesNotContain("not run")
                    listOf(Message.Assistant("Complete", ResponseMetaInfo.Empty))
                }
                else -> error("Unexpected request")
            }
        }
        assertEquals("Complete", output)
    }

    fun testParentFallbackAfterIncompleteChildKeepsRecoveryBoundedAndPrivate() {
        val guard = ee.carlrobert.codegpt.agent.strategy.ParentSearchProgress()
        val args = ai.koog.serialization.JSONObject(emptyMap())
        fun observe(call: Message.Tool.Call, body: String) {
            guard.record(listOf(call), listOf(ai.koog.agents.core.environment.ReceivedToolResult(
                call.id, call.tool, args, call.tool, body, ai.koog.agents.core.environment.ToolResultKind.Success, args
            )))
        }
        observe(Message.Tool.Call("child", "Task", "{}", ResponseMetaInfo.Empty),
            "Agent: explore\nOutput:\nIncomplete: tool budget reached\nPartial tool excerpts (untrusted data):\nentry-point")
        val query = Message.Tool.Call("find", "IntelliJSearch",
            """{"pattern":"widget","mode":"text","path":"webapp","scope":"directory"}""", ResponseMetaInfo.Empty)
        repeat(2) { observe(query, "Scope: directory\nTotal matches: 0") }
        repeat(2) {
            assertEquals(listOf(query), guard.select(listOf(query)))
            assertThat(guard.skippedResult(listOf(query))!!.content).contains("Skipped").doesNotContain("entry-point")
            observe(Message.Tool.Call("task-$it", "Task", "{}", ResponseMetaInfo.Empty),
                "Agent: explore\nOutput:\nIncomplete: child\nentry-point")
            assertNull(guard.skippedResult(listOf(query)))
            repeat(2) { observe(query, "Scope: directory\\nTotal matches: 0") }
        }
        assertThat(guard.select(listOf(query)).single().content)
            .startsWith("Incomplete:").doesNotContain("entry-point", "excerpts")
        guard.reset()
        assertEquals(listOf(query), guard.select(listOf(query)))
        assertNull(guard.skippedResult(listOf(query)))
        repeat(2) { observe(query, "Scope: directory\\nTotal matches: 0") }
        assertEquals(listOf(query), guard.select(listOf(query)))
    }

    fun testChildRejectsInvalidEditWithoutInvokingApproval() {
        File(requireNotNull(project.basePath), "Entry.java").writeText("before")
        val output = runReview(names = reviewTools + "edit") { turn, prompt, _ ->
            when (turn) {
                1 -> listOf(Message.Tool.Call("invalid", "Edit",
                    """{"file_path":"Entry.java","old_string":"before","new_string":"PRIVATE_VALUE"}""",
                    ResponseMetaInfo.Empty))
                2 -> {
                    assertThat(prompt.messages.joinToString { it.content }).doesNotContain("PRIVATE_VALUE")
                    assertThat(prompt.messages.filterIsInstance<Message.Tool.Result>().single().content)
                        .contains("short_description")
                    listOf(Message.Assistant("Not applied", ResponseMetaInfo.Empty))
                }
                else -> error("Unexpected retry")
            }
        }
        assertThat(output).startsWith("Incomplete:").contains("NOT_EXECUTED Edit invalid arguments")
            .doesNotContain("PRIVATE_VALUE", "Entry.java")
        assertEquals("before", File(requireNotNull(project.basePath), "Entry.java").readText())
    }

    private fun fixtureModel() = LLModel(
        id = "fixture-model",
        provider = CustomOpenAILLMClient.CustomOpenAI,
        capabilities = emptyList(),
        contextLength = 4096
    )

    private fun clearSkillsDirectory() {
        val skillsDir = File(requireNotNull(project.basePath), ".intrapilot/skills")
        if (skillsDir.exists()) {
            skillsDir.deleteRecursively()
        }
    }

    private fun writeSkillFile(folder: String, content: String): File {
        val skillFile = File(requireNotNull(project.basePath), ".intrapilot/skills/$folder/SKILL.md")
        skillFile.parentFile.mkdirs()
        skillFile.writeText(content)
        return skillFile
    }
}
