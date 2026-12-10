package ee.carlrobert.codegpt.agent.history

import ai.koog.agents.snapshot.feature.AgentCheckpointData
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.serialization.JSONObject
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.time.Clock

class WorkflowHistoryRegressionTest : BasePlatformTestCase() {
    fun testTemporaryAgentHasFollowUpCheckpointWithoutDiskHistory() {
        val manager = project.service<AgentToolWindowContentManager>()
        val panel = manager.createNewAgentTab(temporary = true)
        val session = checkNotNull(manager.getSession(panel.getSessionId()))
        val id = checkNotNull(session.temporaryAgentId)
        val history = project.service<AgentCheckpointHistoryService>()
        try {
            runBlocking {
                checkNotNull(session.temporaryCheckpointStorage).saveCheckpoint(id, checkpoint(id))
                assertNotNull(history.loadLatestResumeCheckpoint(id))
                val projectKey = MessageDigest.getInstance("SHA-256")
                    .digest(checkNotNull(project.basePath).toByteArray()).joinToString("") { "%02x".format(it) }
                val diskDirectory = Path.of(PathManager.getSystemPath(), "intrapilot", "agent-history", projectKey, "checkpoints", id)
                assertFalse("Temporary Agent must not create a checkpoint directory", Files.exists(diskDirectory))
                assertFalse(history.listThreads().any { it.agentId == id })
            }
        } finally {
            manager.getTabbedPane().closeSession(session.sessionId)
        }
        runBlocking { assertNull(history.loadLatestResumeCheckpoint(id)) }
    }

    fun testArchiveRestoreAndDeleteRemoveOnlySelectedAgentAndChildToolIndex() = runBlocking {
        val history = project.service<AgentCheckpointHistoryService>()
        for (id in listOf("selected-agent", "kept-agent")) {
            history.checkpointStorage.saveCheckpoint(id, checkpoint(id))
        }
        try {
            history.recordChildTools("selected-agent", "call-id", listOf("Read", "IntelliJSearch"))
            history.setPinned("selected-agent", true)
            assertEquals("selected-agent", history.listThreads().first().agentId)
            history.setArchived("selected-agent", true)
            assertFalse(history.isActive("selected-agent"))
            assertEquals(listOf("selected-agent"), history.listThreads(archived = true).map { it.agentId })
            history.setArchived("selected-agent", false)
            assertTrue(history.isActive("selected-agent"))
            assertEquals(listOf("Read", "IntelliJSearch"), history.loadChildTools("selected-agent", listOf("call-id"))["call-id"])
            history.permanentlyDelete("selected-agent")
            assertNull(history.loadLatestResumeCheckpoint("selected-agent"))
            assertTrue(history.loadChildTools("selected-agent", listOf("call-id")).isEmpty())
            assertEquals(listOf("kept-agent"), history.listThreads().map { it.agentId })
        } finally {
            history.permanentlyDelete("selected-agent")
            history.permanentlyDelete("kept-agent")
        }
    }

    private fun checkpoint(id: String) = AgentCheckpointData(
        checkpointId = "first",
        createdAt = Clock.System.now(),
        nodePath = "$id/single_run/nodeExecuteTool",
        lastOutput = JSONObject(emptyMap()),
        messageHistory = listOf(Message.User("SYNTHETIC", RequestMetaInfo.Empty)),
        version = 0
    )
}
