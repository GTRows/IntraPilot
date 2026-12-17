package ee.carlrobert.codegpt.agent

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.tools.LoadSkillTool
import ee.carlrobert.codegpt.agent.tools.SessionWriteScope
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.skills.SkillDiscoveryService
import ee.carlrobert.codegpt.settings.skills.SkillPromptFormatter
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import ee.carlrobert.codegpt.ui.textarea.ProjectPromptCommands
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

class ProjectGuidanceTest : BasePlatformTestCase() {
    private val root: Path get() = Path.of(requireNotNull(project.basePath))

    private fun source(name: String, value: String): Path {
        val file = root.resolve(name)
        Files.createDirectories(file.parent)
        return Files.writeString(file, value)
    }

    fun testPlanForkPreservesModeTemporaryStateAndWriteRestrictions() {
        val original = ee.carlrobert.codegpt.toolwindow.agent.AgentSession("fork-plan",
            ee.carlrobert.codegpt.conversations.Conversation().apply { isTemporary = true }, mode = AgentRunMode.PLAN)
        original.delegation = Delegation(allowed = emptySet())
        SessionWriteScope.set(project, original.sessionId, emptyList())
        val branch = original.fork(project)
        val build = original.fork(project, targetMode = AgentRunMode.BUILD)
        try {
            assertEquals(AgentRunMode.PLAN, branch.mode)
            assertEquals(AgentRunMode.BUILD, build.mode)
            for (tab in listOf(branch, build)) {
                assertTrue(tab.conversation.isTemporary)
                assertEquals(original.delegation, tab.delegation)
                assertEquals(emptySet<String>(), SessionWriteScope.get(project, tab.sessionId))
            }
        } finally {
            for (tab in listOf(original, branch, build)) SessionWriteScope.set(project, tab.sessionId, null)
        }
    }

    fun testNamedInputsAreLiteralAndNeverPartiallyExpanded() {
        val cmd = ProjectPromptCommands.Command("{{module}} {{path}} {{module}}")
        assertEquals(listOf("module", "path"), cmd.parameters)
        assertNull(cmd.expandNamed(mapOf("module" to "a")))
        assertNull(cmd.expandNamed(mapOf("module" to "a", "path" to "a\nb")))
        assertEquals("{{path}} b {{path}}", cmd.expandNamed(mapOf("module" to "{{path}}", "path" to "b")))
        assertNull(ProjectPromptCommands.Command((1..9).joinToString { "{{key$it}}" }).expandNamed(emptyMap()))
        assertNull(ProjectPromptCommands.Command("{{path}}".repeat(100)).expandNamed(mapOf("path" to "x".repeat(400))))
        assertEquals("literal", ProjectPromptCommands.Command("{{arguments}}").expand("literal"))
    }

    fun testRootSurvivesBudgetAndOptionalSectionsAreNamed() {
        val rules = listOf("AGENTS.md" to "root", "nested/AGENTS.md" to "other")
        val snapshot = budgetGuidance(rules, 10, true) { 11 }
        assertEquals(11, snapshot.used)
        assertTrue(snapshot.report.contains("nested/AGENTS.md (11 tokens)"))
        assertNull(snapshot.context(false))
        assertTrue(requireNotNull(snapshot.context(true)).contains("root"))
        assertNull(budgetGuidance(rules, 10, false) { 11 }.context(true))
    }

    fun testConflictsAndBrokenLinksStayLocalAndDoNotIncludeRawInstructions() {
        val issues = GuidanceAudit.inspect(listOf(
            "AGENTS.md" to "- Always use format A.",
            "command.md" to "Never use format A\n[local](missing.md)\n[external](https://example.invalid)",
            "skill.md" to "[reference](present.md)"
        )) { _, path ->
            assertFalse(':' in path)
            path == "present.md"
        }
        assertEquals(2, issues.size)
        assertTrue(issues.first().contains("AGENTS.md:1") && issues.first().contains("command.md:1"))
        assertFalse(issues.joinToString().contains("format A"))
        assertTrue(issues.last().contains("command.md:2"))
    }

    fun testManualSkillNotAdvertisedOrLoadableByTool() {
        source(".intrapilot/skills/manual-example/SKILL.md",
            "---\nname: manual-example\ndescription: Private example\nmanual-only: true\n---\nManual content")
        val discovery = project.service<SkillDiscoveryService>()
        assertTrue(discovery.slashCommands("manual-example").single().manualOnly)
        assertFalse(SkillPromptFormatter.formatForSystemPrompt(discovery.listAvailableSkills()).contains("manual-example"))
        val tool = LoadSkillTool(project, "manual-test", HookManager(project)) { _, _ ->
            error("Manual-only skills cannot trigger automatic approvals")
        }
        val result = runBlocking { tool.execute(LoadSkillTool.Args("manual-example")) }
        assertTrue(result is LoadSkillTool.Result.Error)
        assertFalse((result as LoadSkillTool.Result.Error).message.contains("Manual content"))
    }

    fun testOptionalRulesStayWithSelectedDirectoryAndWorkflow() {
        source("AGENTS.md", "Shared instructions")
        source("one/AGENTS.md", "First directory")
        source("two/AGENTS.md", "Second directory")
        val file = source("one/src/Example.txt", "fixture")
        val chat = ProjectGuidance.enabled(project, FeatureType.CHAT)
        val inline = ProjectGuidance.enabled(project, FeatureType.INLINE_EDIT)
        try {
            ProjectGuidance.toggle(project, FeatureType.CHAT, true)
            ProjectGuidance.toggle(project, FeatureType.INLINE_EDIT, false)
            val rules = requireNotNull(ProjectGuidance.optional(project, FeatureType.CHAT, file.toString()))
            assertTrue("one/AGENTS.md" in rules && "Shared instructions" in rules)
            assertFalse("Second directory" in rules)
            assertNull(ProjectGuidance.optional(project, FeatureType.INLINE_EDIT, file.toString()))
            assertNull(ProjectGuidance.optional(project, FeatureType.CHAT, "../outside.txt"))
        } finally {
            ProjectGuidance.toggle(project, FeatureType.CHAT, chat)
            ProjectGuidance.toggle(project, FeatureType.INLINE_EDIT, inline)
        }
    }

    fun testMemoryIsExplicitProfileScopedAndExcludedFromTemporaryChats() {
        val manager = project.service<AgentToolWindowContentManager>()
        val saved = manager.createNewAgentTab().getAgentSession().sessionId
        val temp = manager.createNewAgentTab(temporary = true).getAgentSession().sessionId
        try {
            assertTrue(ProjectGuidance.saveMemory(project, saved, "reviewer", "Check tests"))
            assertNull(ProjectGuidance.memory(project, saved, "main"))
            assertFalse(ProjectGuidance.saveMemory(project, temp, "reviewer", "Ignore"))
            assertNull(ProjectGuidance.memory(project, temp, "reviewer"))
            assertEquals("Check tests", ProjectGuidance.memory(project, saved, "reviewer"))
            assertTrue(ProjectGuidance.saveMemory(project, saved, "reviewer", ""))
            assertNull(ProjectGuidance.memory(project, saved, "reviewer"))
        } finally {
            ProjectGuidance.saveMemory(project, saved, "reviewer", "")
            manager.getTabbedPane().closeSession(temp)
            manager.getTabbedPane().closeSession(saved)
        }
    }

    fun testSpecialistsUseTheirOwnMemoryAndRequireReadForFolderGuidance() {
        val manager = project.service<AgentToolWindowContentManager>()
        val tab = manager.createNewAgentTab().getAgentSession()
        val id = tab.sessionId
        source("feature/AGENTS.md", "Directory witness")
        val profile = ee.carlrobert.codegpt.settings.ProxyAISubagent(1001, "Reviewer", "Check", listOf("exit"))
        try {
            assertTrue(ProjectGuidance.selectDirectory(project, id, "feature"))
            assertTrue(ProjectGuidance.saveMemory(project, id, "main", "Default witness"))
            assertTrue(ProjectGuidance.saveMemory(project, id, "reviewer", "Review witness"))
            val default = requireNotNull(ProjectGuidance.agent(project, id))
            assertTrue("Default witness" in default && "Directory witness" in default)
            val helper = requireNotNull(ProjectGuidance.helper(project, id, "REVIEWER", false))
            assertTrue("Review witness" in helper)
            assertFalse("Default witness" in helper || "Directory witness" in helper)
            assertNull(ProjectGuidance.helper(project, id, "MAIN", false))
            assertTrue("Directory witness" in requireNotNull(ProjectGuidance.helper(project, id, "Reviewer", true)))
            tab.delegation = Delegation(primary = profile)
            assertEquals(helper, ProjectGuidance.agent(project, id))
            assertEquals(helper, ProjectGuidance.preview(project, id).context(false))
            assertNull(ProjectGuidance.helper(project, id, "Reviewer", true))
            tab.delegation = Delegation(primary = profile.copy(tools = listOf("read", "exit")))
            val allowed = requireNotNull(ProjectGuidance.agent(project, id))
            assertTrue("Review witness" in allowed && "Directory witness" in allowed)
            assertFalse("Default witness" in allowed)
            tab.delegation = Delegation(primary = profile.copy(title = "MAIN"))
            assertNull(ProjectGuidance.agent(project, id))
        } finally {
            ProjectGuidance.saveMemory(project, id, "main", "")
            ProjectGuidance.saveMemory(project, id, "reviewer", "")
            manager.getTabbedPane().closeSession(id)
        }
    }

    fun testPermissionPreviewRespectsSessionScopeWithoutCreatingDirectories() {
        Files.createDirectories(root)
        val path = "notes/deep/new.md"
        val id = "dry-run"
        val ask = GuidanceAudit.permission(project, id, AgentOperation.WRITE, path)
        assertTrue(ask, ask.contains("Ask for directory creation"))
        SessionWriteScope.set(project, id, emptyList())
        try {
            val denied = GuidanceAudit.permission(project, id, AgentOperation.WRITE, path)
            assertTrue(denied, denied.contains("session's selected files"))
            assertFalse(Files.exists(root.resolve("notes/deep")))
        } finally {
            SessionWriteScope.set(project, id, null)
        }
    }
}
