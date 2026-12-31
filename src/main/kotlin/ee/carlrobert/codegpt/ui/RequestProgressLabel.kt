package ee.carlrobert.codegpt.ui

import com.intellij.ui.components.JBLabel
import ee.carlrobert.codegpt.CodeGPTBundle
import java.awt.event.HierarchyEvent
import java.util.concurrent.TimeUnit
import java.util.function.Consumer
import javax.swing.Icon
import javax.swing.SwingConstants
import javax.swing.Timer

class RequestProgressLabel @JvmOverloads constructor(
    icon: Icon? = null,
    private val clock: () -> Long = System::nanoTime
) : JBLabel("", icon, SwingConstants.LEADING) {
    private var promptStartedAt: Long? = null
    private var onPromptFinished: Consumer<String>? = null
    private var startedAt: Long? = null
    private var stage = ""
    internal var progressDetails: (() -> String)? = null
    private val timer = Timer(1000) { refreshText() }

    init {
        putClientProperty("html.disable", true)
        isVisible = false
        addHierarchyListener { event ->
            if ((event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong()) != 0L) {
                if (isShowing && startedAt != null) {
                    refreshText()
                    timer.start()
                } else {
                    timer.stop()
                }
            }
        }
    }

    fun startPrompt(text: String, onDuration: Consumer<String>) {
        clearStage()
        onDuration.accept("")
        startedAt = clock()
        promptStartedAt = startedAt
        onPromptFinished = onDuration
        showStage(text)
    }

    internal fun showAgentStage(text: String, restart: Boolean = false) {
        if (restart || stage != text) startedAt = null
        showStage(text)
    }

    fun showStage(text: String) {
        if (startedAt == null) startedAt = clock()
        stage = text
        refreshText()
        isVisible = true
        if (isShowing) timer.start()
    }

    fun clearStage() {
        timer.stop()
        val finished = onPromptFinished
        val total = promptStartedAt?.let { promptDuration(clock() - it, true) }
        onPromptFinished = null
        promptStartedAt = null
        startedAt = null
        stage = ""
        if (progressDetails != null) toolTipText = null
        text = ""
        isVisible = false
        if (total != null) finished?.accept(total)
    }

    private fun promptDuration(nanos: Long, finished: Boolean): String {
        val seconds = TimeUnit.NANOSECONDS.toSeconds(nanos)
        return CodeGPTBundle.get("requestProgress.total", if (finished && seconds == 0L) "<1" else seconds.toString())
    }

    private fun refreshText() {
        val start = startedAt ?: return
        val now = clock()
        val elapsed = TimeUnit.NANOSECONDS.toSeconds(now - start)
        val promptStart = promptStartedAt
        val currentStage = if (promptStart == null) {
            formatRequestStage(stage, elapsed)
        } else {
            val current = if (start == promptStart) stage else formatRequestStage(stage, elapsed)
            promptDuration(now - promptStart, false) + "  |  " + current
        }
        val details = progressDetails?.invoke().orEmpty()
        val full = if (details.isBlank()) currentStage else "$currentStage  |  $details"
        text = if (details.isNotBlank() && width > 0 && getFontMetrics(font).stringWidth(full) > width) {
            if (elapsed % 6 >= 4) details else currentStage
        } else full
        if (progressDetails != null) toolTipText = full
    }
}

internal fun formatRequestStage(stage: String, elapsedSeconds: Long): String =
    if (elapsedSeconds < 5) stage else CodeGPTBundle.get("requestProgress.elapsed", stage, elapsedSeconds)
