package ee.carlrobert.codegpt.toolwindow.agent

import java.util.concurrent.TimeUnit

internal class AgentRunActivity(private val clock: () -> Long = System::nanoTime) {
    private val tools = mutableMapOf<String, Long>()
    private var start = 0L
    private var end: Long? = null
    private var firstOutput: Long? = null
    private var elapsedTools = 0L
    private var calls = 0
    private var children = 0
    private var state = "Idle"

    private var requests = 0
    private var modelNanos = 0L
    private var requestStart: Long? = null
    private var requestEnd: Long? = null
    private var firstDelta: Long? = null
    private var lastDelta: Long? = null
    private var reported: Int? = null
    private var completed = false

    @Synchronized fun modelStart() {
        if (state != "Running") return
        requests++
        requestStart = clock()
        requestEnd = null
        firstDelta = null
        lastDelta = null
        reported = null
        completed = false
    }

    @Synchronized fun modelDelta() {
        if (requestStart == null || requestEnd != null) return
        val now = clock()
        if (firstDelta == null) firstDelta = now
        lastDelta = now
    }

    @Synchronized fun modelEnd(tokens: Int?, success: Boolean) {
        val from = requestStart ?: return
        if (requestEnd != null) return
        val now = clock()
        requestEnd = now
        modelNanos += now - from
        completed = success
        reported = tokens?.takeIf { success && it > 0 }
    }

    @Synchronized fun modelSummary(): String? {
        val from = requestStart ?: return null
        val until = requestEnd ?: clock()
        val total = modelNanos + if (requestEnd == null) until - from else 0L
        val first = firstDelta
        val last = lastDelta
        val tokens = reported
        val latency = if (first != null) millis(first - from) else unavailable()
        val rate = if (first != null && last != null && tokens != null && tokens > 1 && last > first) {
            java.lang.String.format(java.util.Locale.ROOT, "%.1f tokens/s", (tokens - 1) * 1e9 / (last - first))
        } else unavailable()
        val status = if (requestEnd == null) "active" else if (completed) "last" else "interrupted"
        return "Model #$requests ($status) " + millis(until - from) + "  |  First delta $latency" +
            "  |  Output $rate  |  Model total " + millis(total)
    }

    private fun unavailable() = if (requestEnd == null) "pending" else "n/a"
    private fun millis(nanos: Long) = TimeUnit.NANOSECONDS.toMillis(nanos).toString() + " ms"

    @Synchronized fun begin() {
        requestStart = null
        requests = 0
        modelNanos = 0L
        tools.clear()
        start = clock()
        end = null
        firstOutput = null
        elapsedTools = 0L
        calls = 0
        children = 0
        state = "Running"
    }

    @Synchronized fun output(length: Int) {
        if (state != "Running" || length <= 0) return
        if (firstOutput == null) firstOutput = clock()
    }

    @Synchronized fun tool(id: String) {
        if (state == "Running" && tools.size < 128) tools.putIfAbsent(id, clock())
    }

    @Synchronized fun result(id: String?) {
        val from = tools.remove(id ?: return) ?: return
        elapsedTools += clock() - from
        calls++
    }

    @Synchronized fun child() { if (state == "Running") children++ }

    @Synchronized fun finish(status: String) {
        if (state != "Running") return
        modelEnd(null, false)
        end = clock()
        state = status
        tools.clear()
    }

    @Synchronized fun summary(waiting: String?, context: Long): String {
        if (state == "Idle") return state
        val elapsed = TimeUnit.NANOSECONDS.toMillis((end ?: clock()) - start)
        val latency = firstOutput?.let { TimeUnit.NANOSECONDS.toMillis(it - start).toString() + " ms" } ?: "pending"
        return listOf(waiting ?: state, "$elapsed ms total", "First text $latency",
            "$context context tokens", "$calls tools (${TimeUnit.NANOSECONDS.toMillis(elapsedTools)} ms)",
            "$children subagents started").joinToString("  |  ")
    }
}
