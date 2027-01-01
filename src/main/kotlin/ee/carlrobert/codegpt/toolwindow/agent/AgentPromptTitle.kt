package ee.carlrobert.codegpt.toolwindow.agent

internal object AgentPromptTitle {
    private const val LIMIT = 44
    private val url = Regex("""(?i)\b(?:https?|file)://\S+""")
    private val credentials = Regex(
        """(?i)\b(?:authorization|bearer|password|passwd|api[_-]?key|access[_-]?token|token|secret)\b(?:\s*[:=]|\s+(?=\S{12}))"""
    )
    private val opaque = Regex("""[@=\\/]|[A-Za-z0-9_-]{32}""")
    private val markup = Regex("""<[^>]*>|[\p{Cc}\p{Cf}]+""")
    private val spaces = Regex("""\s+""")
    private val intro = Regex(
        """(?i)^(?:(?:hi|hello|hey)\b[,! ]*)?(?:(?:can|could|would) you )?(?:please )?(?:(?:goal|task|request|title)\s*:\s*)?"""
    )
    private val sentence = Regex("""[.!?;](?:\s|$)""")

    fun from(prompt: String): String {
        val sample = prompt.take(2048)
        when (sample.trimStart().substringBefore(' ')) {
            "/review-pr" -> return "Review pull request"
            "/re-review" -> return "Recheck pull request"
        }
        var inCode = false
        var short: String? = null
        for (raw in sample.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("```") || line.startsWith("~~~")) {
                inCode = !inCode
                continue
            }
            if (inCode || line.isBlank() || line.startsWith('>')) continue
            val withoutLinks = url.replace(line, " ")
            val safe = withoutLinks.take(credentials.find(withoutLinks)?.range?.first ?: withoutLinks.length)
            val plain = markup.replace(safe, " ")
                .replace('`', ' ').replace('*', ' ').trimStart(' ', '#', '-')
                .split(spaces).filterNot { opaque.containsMatchIn(it) }.joinToString(" ")
                .trim().replaceFirst(intro, "")
            val phrase = plain.take(sentence.find(plain)?.range?.first ?: plain.length)
                .trim(' ', '.', ',', ':', '-', '!', '?')
            if (phrase.none { it.isLetterOrDigit() }) continue
            val title = phrase.split(' ').take(7).joinToString(" ").let { words ->
                if (words.length <= LIMIT) words
                else {
                    val prefix = words.take(LIMIT)
                    if (' ' in prefix) prefix.substringBeforeLast(' ')
                    else prefix.dropLast(1).trimEnd { it.isHighSurrogate() } + "…"
                }
            }.trimEnd(' ', ',', ':', '-')
            if (' ' in title || line.startsWith('#')) return title
            if (short == null) short = title
        }
        return short ?: if (url.containsMatchIn(sample)) "Review linked content" else "Review submitted content"
    }
}
