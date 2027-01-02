package ee.carlrobert.codegpt.integrations

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class NoteIssue { EMPTY, THINKING_ONLY, TOO_LONG, TIMEOUT, TRANSIENT, CONTEXT, LIMIT, UNKNOWN }
internal class SectionProblem(val issue: NoteIssue) : Exception()

internal fun sectionFailure(failure: Exception): Exception {
    val chain = generateSequence<Throwable>(failure) { it.cause }.take(10).toList()
    chain.filterIsInstance<Exception>().firstOrNull {
        it is kotlinx.coroutines.CancellationException || it is com.intellij.openapi.progress.ProcessCanceledException ||
            it is SectionProblem || it is WikiScopeProblem || it is SecurityException
    }?.let { return it }
    val http = chain.filterIsInstance<ai.koog.http.client.KoogHttpClientException>().firstOrNull { it.statusCode != null }
    if (http?.statusCode in setOf(401, 403)) return WikiScopeProblem(
        "Model authorization failed during section analysis. Stop. No page denial inferred.", WikiGap.AUTH)
    return SectionProblem(when {
        http?.statusCode in setOf(408, 504) ||
            chain.any { it is java.net.SocketTimeoutException || it is java.util.concurrent.TimeoutException } -> NoteIssue.TIMEOUT
        http?.statusCode in setOf(429, 500, 502, 503) -> NoteIssue.TRANSIENT
        ee.carlrobert.codegpt.agent.clients.RequestRejection.fromFailure(failure) ==
            ee.carlrobert.codegpt.agent.clients.RequestRejection.CONTEXT -> NoteIssue.CONTEXT
        http == null && chain.any { it is java.io.IOException && it !is javax.net.ssl.SSLException } -> NoteIssue.TRANSIENT
        else -> NoteIssue.UNKNOWN
    })
}

internal class WikiSectionNotes(
    private val progress: (String) -> Unit,
    private val delivery: WikiDelivery?,
    private val consume: suspend (String, String) -> String
) {
    var calls = 0
        private set
    var accepted = 0
        private set
    var failed = 0
        private set
    var latest = ""
        private set
    private val reasons = linkedSetOf<NoteIssue>()
    private val gaps = mutableListOf<String>()
    private var retried = 0

    fun report() = "noteRequests=$calls acknowledged=$accepted missingNotes=$failed retries=$retried" +
        if (failed == 0) "" else " reasons=$reasons open=${gaps.joinToString()} " +
            "(first ${gaps.size} of $failed ranges in the section input, not access denials)"

    suspend fun submit(text: String, source: String, start: Int = 0, depth: Int = 0,
                       key: String = "", receipts: MutableSet<String>? = null, persist: () -> Unit = {}): Boolean {
        currentCoroutineContext().ensureActive()
        if (receipts?.contains(key) == true) return true
        suspend fun split(): Boolean {
            var cut = text.length / 2
            if (text[cut - 1].isHighSurrogate()) cut--
            val left = submit(text.substring(0, cut), source, start, depth + 1, key + "L", receipts, persist)
            val right = submit(text.substring(cut), source, start + cut, depth + 1, key + "R", receipts, persist)
            return left && right
        }
        if (depth < 2 && text.length >= 512 && receipts?.any { it.startsWith(key) } == true)
            return split()
        val location = "$source inputChars=${start + 1}-${start + text.length}"
        var issue: NoteIssue
        var retry = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (calls >= 1024 || delivery?.notesFull() == true) {
                issue = NoteIssue.LIMIT
                break
            }
            calls++
            issue = try {
                delivery?.activeSource = location
                val answer = consume(latest, text)
                currentCoroutineContext().ensureActive()
                val visible = answer.substringBeforeLast("<think>", answer).let {
                    if (answer.lastIndexOf("<think>") > answer.lastIndexOf("</think>")) it else answer
                }.replace(THINKING, "").trim()
                when {
                    answer.isBlank() -> NoteIssue.EMPTY
                    visible.isBlank() -> NoteIssue.THINKING_ONLY
                    visible.length > 4000 -> NoteIssue.TOO_LONG
                    else -> {
                        if (depth > 0 && receipts != null && receipts.size < 1024) {
                            receipts.add(key)
                            persist()
                        }
                        latest = visible
                        delivery?.note(location, visible)
                        accepted++
                        progress("Section acknowledged by the selected model ($location).")
                        return true
                    }
                }
            } catch (failure: SectionProblem) {
                failure.issue
            } catch (_: java.net.SocketTimeoutException) {
                NoteIssue.TIMEOUT
            } catch (_: java.io.IOException) {
                NoteIssue.TRANSIENT
            }
            progress("Section notes stage=model reason=$issue $location")
            if (retry || depth != 0 || retried >= 32 || issue !in setOf(NoteIssue.EMPTY,
                    NoteIssue.THINKING_ONLY, NoteIssue.TRANSIENT, NoteIssue.TIMEOUT)) break
            retry = true
            retried++
        }
        if (depth < 2 && text.length >= 512 && issue in setOf(NoteIssue.CONTEXT,
                NoteIssue.TOO_LONG, NoteIssue.EMPTY, NoteIssue.THINKING_ONLY)) return split()
        failed++
        reasons.add(issue)
        if (gaps.size < 6) gaps.add("$location:$issue")
        progress("PARTIAL stage=notes reason=$issue $location. Keep this range open.")
        return false
    }

    private companion object {
        val THINKING = Regex("(?s)<think>.*?</think>")
    }
}
