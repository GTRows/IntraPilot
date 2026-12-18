package ee.carlrobert.codegpt.ui

import com.intellij.ui.components.JBLabel
import ee.carlrobert.codegpt.CodeGPTBundle
import java.awt.event.HierarchyEvent
import java.util.concurrent.TimeUnit
import javax.swing.Icon
import javax.swing.SwingConstants
import javax.swing.Timer

class RequestProgressLabel @JvmOverloads constructor(
    icon: Icon? = null,
    private val clock: () -> Long = System::nanoTime
) : JBLabel("", icon, SwingConstants.LEADING) {
    private var startedAt: Long? = null
    private var stage = ""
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
        startedAt = null
        stage = ""
        text = ""
        isVisible = false
    }

    private fun refreshText() {
        val start = startedAt ?: return
        val elapsed = TimeUnit.NANOSECONDS.toSeconds(clock() - start)
        text = formatRequestStage(stage, elapsed)
    }
}

internal fun formatRequestStage(stage: String, elapsedSeconds: Long): String =
    if (elapsedSeconds < 5) stage else CodeGPTBundle.get("requestProgress.elapsed", stage, elapsedSeconds)
