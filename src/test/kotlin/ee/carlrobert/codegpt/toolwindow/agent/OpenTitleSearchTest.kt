package ee.carlrobert.codegpt.toolwindow.agent

import ee.carlrobert.codegpt.agent.history.AgentCheckpointHistoryService
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.conversations.message.Message
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OpenTitleSearchTest {
    private fun conversation(path: String?, heading: String?) = Conversation().apply {
        projectPath = path
        title = heading
        addMessage(Message("body-only"))
    }

    @Test
    fun chatMatchesOnlyExplicitTitlesForTheExactProject() {
        val rows = listOf(
            conversation("/sample/one", "Feature note"),
            conversation("/sample/one/nested", "Feature in child"),
            conversation("/sample/one", "Feature archive").apply { isArchived = true },
            conversation("/sample/one", "Feature temporary").apply { isTemporary = true },
            conversation("/sample/one", null),
            conversation("/sample/one", ""),
            conversation(null, "Feature without owner"),
            conversation("/sample/two", "Feature in other project")
        )
        assertEquals(listOf(LocalTitle("Chat", "Feature note")), OpenTitles.chat("/sample/one", "FEATURE", rows))
        assertTrue(OpenTitles.chat("/sample/one", "body-only", rows).isEmpty())
        assertTrue(OpenTitles.chat("/sample/one", " ", rows).isEmpty())
        assertTrue(OpenTitles.chat("", "feature", rows).isEmpty())
    }

    @Test
    fun agentUsesRenamedTitlesAndChecksOnlyMatchingSafeIds() = runBlocking {
        val titles = AgentCheckpointHistoryService.TabTitles().apply {
            automatic["renamed"] = "obsolete"
            automatic["temporary-01"] = "Feature temporary"
            automatic["unrelated"] = "Other title"
            automatic["archived"] = "Feature archived"
            automatic["../invalid"] = "Feature invalid"
            manual["renamed"] = "Feature reviewer"
            manual["unsafe"] = "Feature\nmore"
        }
        val checked = mutableListOf<String>()
        val matches = OpenTitles.agent("feature", titles) { id ->
            checked += id
            id != "archived"
        }
        assertEquals(listOf(LocalTitle("Agent", "Feature reviewer")), matches)
        assertEquals(setOf("renamed", "archived"), checked.toSet())
        assertTrue(OpenTitles.agent("obsolete", titles) { error("Missing title must skip lookup") }.isEmpty())
    }

    @Test
    fun boundsEverySourceAndPropagatesCancellation() = runBlocking {
        val titles = AgentCheckpointHistoryService.TabTitles()
        repeat(80) { titles.manual["id-$it"] = "Project $it" }
        val rows = List(80) { conversation("/example", "Project $it") }
        assertEquals(20, OpenTitles.agent("project", titles) { true }.size)
        assertEquals(20, OpenTitles.chat("/example", "project", rows).size)
        try {
            OpenTitles.agent("Project", titles) { throw CancellationException("Stopped") }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(80, titles.manual.size)
        }
    }
}