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

internal class PromptAudio(val bytes: ByteArray, val format: AudioFormat)

private enum class HerdrCue(val file: String, val sampleRate: Float, val size: Int) {
    DONE("done", 48000f, 207360),
    REQUEST("request", 44100f, 258048);

    val playing = AtomicBoolean()
    val audio: PromptAudio? by lazy {
        val bytes = HerdrCue::class.java.getResourceAsStream("/sounds/herdr/$file.pcm")
            ?.use { it.readNBytes(size + 1) } ?: return@lazy null
        if (bytes.size != size) return@lazy null
        PromptAudio(bytes, AudioFormat(sampleRate, 16, 2, true, false))
    }
}

enum class PromptSound(private vararg val notes: Int) {
    COMPLETE(523, 784),
    QUESTION(659, 0, 880, 988),
    APPROVAL(587, 587),
    FAILURE(440, 330);

    private val classicPlaying = AtomicBoolean()
    private val cue get() = if (this == COMPLETE) HerdrCue.DONE else HerdrCue.REQUEST
    private val classicAudio by lazy { PromptAudio(classicSamples(), AudioFormat(16000f, 16, 1, true, false)) }

    internal fun audio(classic: Boolean): PromptAudio? = if (classic) classicAudio else cue.audio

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
        if (enabled(settings)) preview(settings.isClassicSounds)
    }

    fun preview(classic: Boolean) {
        val app = ApplicationManager.getApplication()
        val playing = if (classic) classicPlaying else cue.playing
        if (app.isDisposed || app.isHeadlessEnvironment || !playing.compareAndSet(false, true)) return
        AppExecutorUtil.getAppExecutorService().execute {
            try {
                val sound = audio(classic) ?: return@execute
                val bytes = sound.bytes
                val format = sound.format
                AudioSystem.getSourceDataLine(format).use { line ->
                    line.open(format)
                    line.start()
                    line.write(bytes, 0, bytes.size)
                    line.drain()
                }
            } catch (_: java.io.IOException) {
                // The packaged cue could not be read.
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

    private fun classicSamples(): ByteArray {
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
