package ee.carlrobert.codegpt.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunModeTest {
    @Test
    fun `plan only admits the exact read and question tool names`() {
        listOf("Read", "IntelliJSearch", "Diagnostics", "AskUserQuestion", "__exit__").forEach {
            assertTrue(it, AgentRunMode.PLAN.allowsTool(it))
        }
        listOf("Edit", "Write", "Task", "LoadSkill", "TodoWrite", "Bash", "ReadFile", "Unknown").forEach {
            assertFalse(it, AgentRunMode.PLAN.allowsTool(it))
        }
    }

    @Test
    fun `build leaves tool admission to the ordinary registry and approval`() {
        assertTrue(AgentRunMode.BUILD.allowsTool("Edit"))
        assertTrue(AgentRunMode.BUILD.allowsTool("Task"))
    }
}
