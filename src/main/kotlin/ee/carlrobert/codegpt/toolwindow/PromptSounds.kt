package ee.carlrobert.codegpt.toolwindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.concurrency.AppExecutorUtil
import ee.carlrobert.codegpt.settings.GeneralSettings
import ee.carlrobert.codegpt.settings.GeneralSettingsState
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlin.math.PI
import kotlin.math.sin

enum class PromptSound(private vararg val notes: Int) {
    COMPLETE(523, 784),
    QUESTION(659, 0, 880, 988),
    APPROVAL(587, 587),
    FAILURE(440, 330);

    private val playing = AtomicBoolean()

    fun enabled(state: GeneralSettingsState): Boolean = when (this) {
        COMPLETE -> state.isCompletionSound
        QUESTION -> state.isQuestionSound
        APPROVAL -> state.isApprovalSound
        FAILURE -> state.isFailureSound
    }

    fun notifyUser() {
        val app = ApplicationManager.getApplication()
        if (app.isDisposed || app.isHeadlessEnvironment) return
        val settings = GeneralSettings.getCurrentState()
        if (settings.isDesktopAlerts && !app.isActive) app.invokeLater {
            if (!app.isDisposed && !app.isActive) {
                val title = when (this) {
                    COMPLETE -> "Prompt completed"
                    QUESTION -> "Question waiting"
                    APPROVAL -> "Approval waiting"
                    FAILURE -> "Prompt failed"
                }
                com.intellij.ui.SystemNotifications.getInstance().notify("IntraPilot", "IntraPilot", title)
            }
        }
        if (enabled(settings)) preview()
    }

    fun preview() {
        if (ApplicationManager.getApplication().isHeadlessEnvironment || !playing.compareAndSet(false, true)) return
        AppExecutorUtil.getAppExecutorService().execute {
            try {
                val bytes = samples()
                val format = AudioFormat(16000f, 16, 1, true, false)
                AudioSystem.getSourceDataLine(format).use { line ->
                    line.open(format)
                    line.start()
                    line.write(bytes, 0, bytes.size)
                    line.drain()
                }
            } catch (_: javax.sound.sampled.LineUnavailableException) {
                // A missing output device must not interrupt a conversation.
            } catch (_: IllegalArgumentException) {
                // No mixer supports this format.
            } catch (_: SecurityException) {
                // Audio output is restricted on this device.
            } finally {
                playing.set(false)
            }
        }
    }

    internal fun samples(): ByteArray {
        val frames = 1600
        val data = ByteArray(notes.size * frames * 2)
        notes.forEachIndexed { index, hz ->
            for (frame in 0 until frames) {
                val envelope = sin(PI * frame / (frames - 1))
                val sample = (4800 * envelope * sin(2 * PI * hz * frame / 16000)).toInt()
                val offset = (index * frames + frame) * 2
                data[offset] = sample.toByte()
                data[offset + 1] = (sample shr 8).toByte()
            }
        }
        return data
    }

    companion object {
        internal fun forAgentResult(answer: String, queued: Boolean): PromptSound? = when {
            answer.startsWith("Incomplete:") -> FAILURE
            queued -> null
            else -> COMPLETE
        }
    }
}
