package ee.carlrobert.codegpt.toolwindow.agent

import java.util.concurrent.TimeUnit

internal class AgentRunActivity(private val clock: () -> Long = System::nanoTime) {
    private val tools = mutableMapOf<String, Long>()
    private var start = 0L
    private var end: Long? = null
    private var firstOutput: Long? = null
    private var textLength = 0L
    private var elapsedTools = 0L
    private var calls = 0
    private var children = 0
    private var state = "Idle"

    @Synchronized fun begin() {
        tools.clear()
        start = clock()
        end = null
        firstOutput = null
        textLength = 0L
        elapsedTools = 0L
        calls = 0
        children = 0
        state = "Running"
    }

    @Synchronized fun output(length: Int) {
        if (state != "Running" || length <= 0) return
        if (firstOutput == null) firstOutput = clock()
        textLength += length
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
        end = clock()
        state = status
        tools.clear()
    }

    @Synchronized fun summary(waiting: String?, context: Long): String {
        if (state == "Idle") return state
        val elapsed = TimeUnit.NANOSECONDS.toMillis((end ?: clock()) - start)
        val latency = firstOutput?.let { TimeUnit.NANOSECONDS.toMillis(it - start).toString() + " ms" } ?: "pending"
        val speed = (textLength * 250 / elapsed.coerceAtLeast(1))
        return listOf(waiting ?: state, "$elapsed ms", "First text $latency", "Approx. $speed tokens/s overall",
            "$context context tokens", "$calls tools (${TimeUnit.NANOSECONDS.toMillis(elapsedTools)} ms)",
            "$children subagents started").joinToString("  |  ")
    }
}
