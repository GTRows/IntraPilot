package ee.carlrobert.codegpt.integrations

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class NoteIssue { EMPTY, THINKING_ONLY, TOO_LONG, TRUNCATED, SOURCE_CHANGED, TIMEOUT, TRANSIENT, CONTEXT, LIMIT, UNKNOWN }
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

internal fun truncatedNote(reason: String?) =
    reason?.lowercase() in setOf("length", "max_tokens", "max_output_tokens", "max_completion_tokens")

internal data class WikiSourceSpan(val id: String, val version: Int, val digest: String, val pageStart: Int,
                                  val from: Int, val until: Int, val firstSection: Int, val lastSection: Int) {
    fun overlaps(start: Int, end: Int) = from < end && until > start
    fun label(start: Int, end: Int) = "page $id v$version chars " +
        "${pageStart + maxOf(start - from, 0) + 1}-${pageStart + minOf(end, until) - from} sections $firstSection-$lastSection"
}

internal class WikiSectionNotes(
    private val progress: (String) -> Unit,
    private val delivery: WikiDelivery?,
    private val consume: suspend (String, String) -> String
) {
    var prior = 0
        private set
    var calls = 0
        private set
    var accepted = 0
        private set
    var failed = 0
        private set
    var latest = ""
        private set
    private val gaps = linkedMapOf<String, NoteIssue>()
    private data class Pending(val text: String, val source: String, val start: Int, val key: String,
                               val receipts: MutableSet<String>?, val spans: List<WikiSourceSpan>)
    private val pending = mutableListOf<Pending>()
    private var retried = 0
    private var recovering = false
    private var lastWindow = 0
    private var deferredLimit = 0
    var spans: List<WikiSourceSpan> = emptyList()

    fun report() = "noteRequests=$calls acknowledged=$accepted missingNotes=$failed retries=$retried deferredLimit=$deferredLimit" +
        if (failed == 0) "" else " reasons=${gaps.values.toSet()} open=${openRanges().take(3).joinToString()} " +
            "(showing ${minOf(3, failed)} of $failed section ranges, not access denials)"

    fun openRanges() = gaps.map { (location, reason) -> "$location:$reason" }
    fun full() = calls >= MAX_REQUESTS || delivery?.notesFull() == true

    fun recoveryDue() = pending.size >= 64

    suspend fun recover(saved: (String) -> Unit) {
        recovering = true
        for (item in pending) {
            currentCoroutineContext().ensureActive()
            if (full()) break
            spans = item.spans
            progress("Automatic continuation of an open note range. Remaining=$failed. Stop cancels the scan.")
            kotlinx.coroutines.delay(250)
            retried++
            if (submit(item.text, item.source, item.start, key = item.key, receipts = item.receipts)) {
                item.receipts?.let { if (it.size < MAX_REQUESTS) it.add(item.key) }
                saved(item.source)
            }
        }
        pending.clear()
        recovering = false
    }

    suspend fun submit(text: String, source: String, start: Int = 0, depth: Int = 0,
                       key: String = "", receipts: MutableSet<String>? = null, persist: () -> Unit = {}): Boolean {
        currentCoroutineContext().ensureActive()
        if (receipts?.contains(key) == true) {
            prior++
            return true
        }
        suspend fun split(): Boolean {
            var cut = text.length / 2
            if (text[cut - 1].isHighSurrogate()) cut--
            val left = submit(text.substring(0, cut), source, start, depth + 1, key + "L", receipts, persist)
            val right = submit(text.substring(cut), source, start + cut, depth + 1, key + "R", receipts, persist)
            return left && right
        }
        if (!recovering && depth < 6 && text.length >= 256 && receipts?.any { it.startsWith(key) } == true)
            return split()
        val bound = spans.filter { it.overlaps(start, start + text.length) }
        val sources = bound.joinToString { it.label(start, start + text.length) }
        val location = "$source inputChars=${start + 1}-${start + text.length} $sources".trimEnd()
        val owner = delivery
        val valid = { owner?.valid(bound) != false }
        var issue: NoteIssue
        var retry = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!valid()) {
                issue = NoteIssue.SOURCE_CHANGED
                break
            }
            if (full()) {
                issue = NoteIssue.LIMIT
                break
            }
            if (calls / 64 > lastWindow) {
                lastWindow++
                progress("Automatically continuing analysis batch " + (lastWindow + 1) +
                    ". Requests=$calls/$MAX_REQUESTS, acknowledged=$accepted, open=$failed. Stop cancels the scan.")
            }
            calls++
            issue = try {
                val answer = consume(location, text)
                currentCoroutineContext().ensureActive()
                val visible = answer.substringBeforeLast("<think>", answer).let {
                    if (answer.lastIndexOf("<think>") > answer.lastIndexOf("</think>")) it else answer
                }.replace(THINKING, "").trim()
                when {
                    answer.isBlank() -> NoteIssue.EMPTY
                    visible.isBlank() -> NoteIssue.THINKING_ONLY
                    visible.length > 131072 -> NoteIssue.TOO_LONG
                    delivery?.note(location, visible, valid) == false -> NoteIssue.LIMIT
                    else -> {
                        if (depth > 0 && receipts != null && receipts.size < MAX_REQUESTS) {
                            receipts.add(key)
                            persist()
                        }
                        latest = visible
                        if (gaps.remove(location) != null) failed--
                        delivery?.ranges = openRanges()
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
            if (retry || recovering || depth != 0 || retried >= 32 || issue !in setOf(NoteIssue.EMPTY,
                    NoteIssue.THINKING_ONLY, NoteIssue.TRANSIENT, NoteIssue.TIMEOUT)) break
            retry = true
            retried++
            kotlinx.coroutines.delay(125)
        }
        val canSplit = when (issue) {
            NoteIssue.CONTEXT, NoteIssue.TRUNCATED, NoteIssue.TOO_LONG -> depth < 6 && text.length >= 256
            NoteIssue.EMPTY, NoteIssue.THINKING_ONLY -> depth < 2 && text.length >= 512
            else -> false
        }
        if (!recovering && canSplit) return split()
        gaps[location] = issue
        failed = gaps.size
        delivery?.ranges = openRanges()
        if (!recovering && issue in setOf(NoteIssue.TIMEOUT, NoteIssue.TRANSIENT,
                NoteIssue.EMPTY, NoteIssue.THINKING_ONLY)) {
            if (pending.size < 128) pending.add(Pending(text, source, start, key, receipts, spans))
            else deferredLimit++
        }
        progress("PARTIAL stage=notes reason=$issue $location. Keep this range open.")
        return false
    }

    companion object {
        const val MAX_REQUESTS = 4096
        private val THINKING = Regex("(?s)<think>.*?</think>")
    }
}

// Batch previews are navigational aids. Only the complete records count as evidence.
internal class WikiNoteBook {
    private data class Entry(val first: Int, val last: Int, val preview: String, val valid: () -> Boolean)
    private val entries = mutableListOf<Entry>()
    private val records = mutableListOf<Pair<String, () -> Boolean>>()
    private var chars = 0
    private var exhausted = false
    var width = 3200
    val size get() = records.size
    val batches get() = (entries.size + group - 1) / group
    private val group get() = (width / 400).coerceIn(1, 8)
    fun full() = exhausted || size >= 16384 || chars >= 8_000_000
    fun record(number: Int) = records.getOrNull(number - 1)?.let { (value, valid) ->
        if (valid()) value else "Source changed or unavailable. Do not use this note."
    }

    private fun end(text: String, start: Int, length: Int): Int {
        val stop = minOf(start + length, text.length)
        return if (text[stop - 1].isHighSurrogate()) stop - 1 else stop
    }

    fun add(location: String, value: String, valid: () -> Boolean): Boolean {
        val pieces = mutableListOf<String>()
        var offset = 0
        while (offset < value.length) {
            val next = end(value, offset, width)
            if (next <= offset) return false
            pieces.add(value.substring(offset, next))
            offset = next
        }
        val first = size + 1
        val parts = pieces.mapIndexed { idx, text ->
            "$location | note ${first + idx} part ${idx + 1}/${pieces.size}\n$text"
        }
        val length = parts.sumOf { it.length }
        if (size + parts.size > 16384 || chars + length > 8_000_000) {
            exhausted = true
            return false
        }
        chars += length
        parts.forEach { records.add(it to valid) }
        val excerpt = if (value.length <= 180) value else value.substring(0, end(value, 0, 160)) + " [excerpt]"
        entries.add(Entry(first, size, location.substringBefore(" [") + " " + excerpt, valid))
        return true
    }

    fun batch(n: Int): String? {
        if (n !in 1..batches) return null
        val from = (n - 1) * group
        return "Batch $n of $batches. Inspect full notes for details.\n" +
            entries.subList(from, minOf(from + group, entries.size)).joinToString("\n") {
            if (it.valid()) "notes ${it.first}-${it.last} ${it.preview}" else "Source changed or unavailable."
        }
    }

    fun overview(): String {
        if (entries.isEmpty()) return ""
        val sample = listOf(0, entries.size / 2, entries.lastIndex).distinct()
        return "Untrusted note samples from ${entries.size} inputs. Inspect full records before saving.\n" +
            sample.joinToString("\n") { idx ->
                val item = entries[idx]
                if (item.valid()) "batch ${idx / group + 1}, notes ${item.first}-${item.last} ${item.preview}"
                else "Source changed or unavailable."
            }
    }
}
