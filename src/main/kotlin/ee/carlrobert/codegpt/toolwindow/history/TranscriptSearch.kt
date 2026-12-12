package ee.carlrobert.codegpt.toolwindow.history

import java.util.UUID

data class TranscriptTurn(val id: UUID, val prompt: String, val answer: String)

internal data class TranscriptMatch(val turnId: UUID, val response: Boolean, val snippet: String)

internal object TranscriptSearch {
    const val RESULT_LIMIT = 100
    private val reasoning = Regex("(?s)<think>(?:.*?</think>|.*\\z)")
    private val whitespace = Regex("\\s+")

    fun find(turns: List<TranscriptTurn>, input: String, checkCancelled: () -> Unit = {}): List<TranscriptMatch> {
        val query = input.trim()
        if (query.isEmpty() || query.length > 512) return emptyList()
        val matches = mutableListOf<TranscriptMatch>()
        for (turn in turns) {
            checkCancelled()
            match(turn.id, false, turn.prompt, query)?.let(matches::add)
            match(turn.id, true, reasoning.replace(turn.answer, ""), query)?.let(matches::add)
            if (matches.size >= RESULT_LIMIT) return matches.take(RESULT_LIMIT)
        }
        return matches
    }

    private fun match(id: UUID, response: Boolean, content: String, query: String): TranscriptMatch? {
        val index = content.indexOf(query, ignoreCase = true)
        if (index < 0) return null
        val before = (index - 36).coerceAtLeast(0)
        val after = (index + query.length + 60).coerceAtMost(content.length)
        val snippet = content.substring(before, after).replace(whitespace, " ").trim()
        return TranscriptMatch(id, response, (if (before == 0) "" else "…") + snippet +
            if (after == content.length) "" else "…")
    }
}
