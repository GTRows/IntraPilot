package ee.carlrobert.codegpt.toolwindow.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class TranscriptSearchTest {
    @Test
    fun `finds messages after the fifth turn and identifies the matching side`() {
        val turns = (1..6).map { i ->
            TranscriptTurn(UUID.randomUUID(), "Question $i", "Answer $i")
        }

        val result = TranscriptSearch.find(turns, "answer 6")

        assertEquals(turns.last().id, result.single().turnId)
        assertTrue(result.single().response)
    }

    @Test
    fun `does not find hidden reasoning or text after an unfinished reasoning block`() {
        val turns = listOf(TranscriptTurn(UUID.randomUUID(), "Question", "<think>private</think> Visible <think>secret"))

        assertTrue(TranscriptSearch.find(turns, "private").isEmpty())
        assertTrue(TranscriptSearch.find(turns, "secret").isEmpty())
        assertEquals("Visible", TranscriptSearch.find(turns, "visible").single().snippet)
    }
}
