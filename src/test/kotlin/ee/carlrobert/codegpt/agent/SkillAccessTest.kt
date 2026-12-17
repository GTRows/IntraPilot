package ee.carlrobert.codegpt.agent

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.tools.LoadSkillTool
import ee.carlrobert.codegpt.settings.ProxyAISubagent
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.settings.skills.SkillDiscoveryService
import ee.carlrobert.codegpt.settings.skills.SkillPromptFormatter
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

class SkillAccessTest : BasePlatformTestCase() {
    private val root get() = Path.of(requireNotNull(project.basePath))

    private val originals = linkedMapOf<Path, ByteArray?>()

    override fun tearDown() {
        try {
            for ((file, original) in originals) {
                if (original == null) Files.deleteIfExists(file) else Files.write(file, original)
            }
        } finally {
            super.tearDown()
        }
    }

    private fun write(path: String, text: String) {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        if (file !in originals) originals[file] = if (Files.exists(file)) Files.readAllBytes(file) else null
        Files.writeString(file, text)
    }

    private fun skill(prefix: String, name: String, controls: String = "") {
        write("$prefix/skills/$name/SKILL.md",
            "---\nname: $name\ndescription: Test skill\n$controls\n---\nExample content")
    }

    fun testIgnoredAndDeniedSkillsAreNeitherAdvertisedNorLoaded() {
        skill(".agents", "hidden")
        skill(".intrapilot", "restricted")
        skill(".agents", "ordinary")
        write(".intrapilot/settings.json", """{"ignore":[".agents/skills/hidden/"],
            "permissions":{"deny":["LoadSkill(.intrapilot/skills/restricted/SKILL.md)"]}}""")
        val catalog = project.service<SkillDiscoveryService>()
        val prompt = SkillPromptFormatter.formatForSystemPrompt(catalog.listAvailableSkills())
        assertTrue(prompt.contains("ordinary"))
        assertFalse(prompt.contains("hidden"))
        assertFalse(prompt.contains("restricted"))
        val tool = LoadSkillTool(project, "ineligible", HookManager(project)) { _, _ ->
            error("Unavailable skills must not ask for approval")
        }
        val result = runBlocking { tool.execute(LoadSkillTool.Args("restricted")) }
        assertTrue(result is LoadSkillTool.Result.Error)
        assertFalse((result as LoadSkillTool.Result.Error).message.contains("hidden"))
    }

    fun testRevocationWhileAwaitingApprovalBlocksDelivery() {
        skill(".agents", "permitted")
        val session = "fixture"
        var asked = false
        val tool = LoadSkillTool(project, session, HookManager(project)) { _, _ ->
            asked = true
            write(".intrapilot/settings.json", """{"permissions":{"allow":["LoadSkill(other)"]}}""")
            true
        }
        val result = runBlocking { tool.execute(LoadSkillTool.Args("permitted")) }
        assertTrue(asked)
        assertTrue(result is LoadSkillTool.Result.Error)
        assertTrue(project.service<AgentService>().getPendingMessages(session).isEmpty())
    }

    fun testAmbiguousControlsDoNotEnableAutomaticInvocation() {
        skill(".intrapilot", "ambiguous", "manual-only: true\nmanual-only: false")
        skill(".agents", "empty-control", "disable-model-invocation:")
        skill(".agents", "manual", "disable-model-invocation: true")
        val catalog = project.service<SkillDiscoveryService>().listAvailableSkills()
        assertTrue(catalog.none { it.name == "ambiguous" || it.name == "empty-control" })
        assertTrue(catalog.single { it.name == "manual" }.manualOnly)
    }

    fun testPermissionPreviewReflectsTabProfileAndHelperAllowlist() {
        val manager = project.service<AgentToolWindowContentManager>()
        val session = manager.createNewAgentTab().getAgentSession()
        try {
            session.delegation = Delegation(primary = ProxyAISubagent(1001, "audit", "Look", listOf("read")))
            assertTrue(GuidanceAudit.permission(project, session.sessionId, AgentOperation.WRITE, "example.md")
                .contains("primary profile"))
            session.delegation = Delegation(allowed = setOf("explore"))
            assertTrue(GuidanceAudit.permission(project, session.sessionId, AgentOperation.TASK, "general-purpose")
                .contains("permitted helpers"))
        } finally {
            manager.getTabbedPane().closeSession(session.sessionId)
        }
    }
}
