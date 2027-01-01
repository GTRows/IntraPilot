package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.agent.history.AgentCheckpointHistoryService
import ee.carlrobert.codegpt.conversations.Conversation
import java.util.UUID

class AgentPromptTitleTest : BasePlatformTestCase() {
    fun testConciseTitleFromVisibleTask() {
        assertEquals("repair checkout retry", AgentPromptTitle.from("Hello, could you please repair checkout retry? More details."))
        assertEquals("Fix retry timeout", AgentPromptTitle.from("# Fix retry timeout\nMore context here"))
        assertEquals("Inspect Account.java", AgentPromptTitle.from("Inspect Account.java. Check tests."))
        assertEquals("Review pull request", AgentPromptTitle.from("/review-pr https://fixture.invalid/redacted"))
        val title = AgentPromptTitle.from("Inspect duplicate checkout submissions across browser tabs and retries")
        assertEquals("Inspect duplicate checkout submissions", title)
        assertTrue(title.length <= 44)
        assertEquals("one two three four five six seven", AgentPromptTitle.from("one two three four five six seven eight"))
    }

    fun testNoRawLinksSecretsOrFencedContentInTitle() {
        assertEquals("Audit login", AgentPromptTitle.from("Audit login https://fixture.invalid/hidden?x=y token=fixture"))
        assertEquals("Review linked content", AgentPromptTitle.from("https://fixture.invalid/hidden"))
        assertEquals("Repair retry logic", AgentPromptTitle.from("~~~\ninternal text\n~~~\nRepair retry logic"))
        assertEquals("Review submitted content", AgentPromptTitle.from("Authorization: Bearer fixture"))
        assertEquals("Audit login", AgentPromptTitle.from("<html>Audit login</html>"))
    }

    fun testFirstPromptNamesOnlyItsTabAndSurvivesHistoryReload() {
        val manager = project.service<AgentToolWindowContentManager>()
        val tabs = manager.getTabbedPane()
        val history = project.service<AgentCheckpointHistoryService>()
        val saved = history.getState()
        val first = manager.createNewAgentTab().getAgentSession()
        val second = manager.createNewAgentTab().getAgentSession()
        val id = UUID.randomUUID().toString()
        try {
            val original = first.displayName
            manager.nameFromFirstPrompt(first, MessageWithContext("hidden context", uiVisible = false))
            assertEquals(original, first.displayName)
            val message = MessageWithContext("Internal instructions", uiText = "Fix checkout timeout")
            manager.nameFromFirstPrompt(first, message)
            assertEquals("Fix checkout timeout", tabs.tryFindTabTitle(first.sessionId).get())
            assertEquals(first.displayName, manager.pendingHistory().single { it.agentId == "draft:" + first.sessionId }.title)
            assertSame(second, tabs.tryFindActiveTabPanel().get().getAgentSession())
            manager.nameFromFirstPrompt(second, message)
            assertEquals("Fix checkout timeout (2)", second.displayName)
            manager.setAgentId(first.sessionId, id)
            manager.nameFromFirstPrompt(first, MessageWithContext("Follow-up request"))
            project.messageBus.syncPublisher(AgentTabTitleNotifier.AGENT_TAB_TITLE_TOPIC)
                .updateTabTitle(first.sessionId, "Working on tests")
            assertEquals("Fix checkout timeout", history.tabTitle(id))
            val restored = AgentCheckpointHistoryService(project)
            restored.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(history.getState()),
                AgentCheckpointHistoryService.TabTitles::class.java))
            assertEquals("Fix checkout timeout", restored.tabTitle(id))
            assertFalse(restored.manuallyNamed(id))
        } finally {
            tabs.closeSession(first.sessionId)
            tabs.closeSession(second.sessionId)
            history.loadState(saved)
        }
    }

    fun testExplicitNamesAndTemporaryHistory() {
        val manager = project.service<AgentToolWindowContentManager>()
        val tabs = manager.getTabbedPane()
        val manual = manager.createNewAgentTab().getAgentSession()
        val message = MessageWithContext("Fix checkout timeout")
        try {
            tabs.renameTab(tabs.selectedIndex, "Release audit")
            manager.nameFromFirstPrompt(manual, message)
            assertEquals("Release audit", manual.displayName)
        } finally {
            tabs.closeSession(manual.sessionId)
        }
        val temporary = manager.createNewAgentTab(temporary = true).getAgentSession()
        try {
            manager.nameFromFirstPrompt(temporary, message)
            val id = requireNotNull(temporary.temporaryAgentId)
            manager.setAgentId(temporary.sessionId, id)
            assertEquals("Fix checkout timeout", temporary.displayName)
            assertNull(project.service<AgentCheckpointHistoryService>().tabTitle(id))
        } finally {
            tabs.closeSession(temporary.sessionId)
        }
        val named = AgentSession(UUID.randomUUID().toString(), Conversation(), displayName = "Existing review")
        manager.createNewAgentTab(named)
        try {
            manager.nameFromFirstPrompt(named, message)
            assertEquals("Existing review", named.displayName)
        } finally {
            tabs.closeSession(named.sessionId)
        }
    }
}
