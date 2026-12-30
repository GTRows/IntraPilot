package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.util.UUID
import javax.swing.*

@Service(Service.Level.PROJECT)
internal class TerminalJobs(private val scope: CoroutineScope) {
    internal class Entry(val session: String, val command: String) {
        val id = UUID.randomUUID().toString().take(12)
        private val tail = StringBuilder()
        private var shortened = false
        @Volatile var state = "Starting"
        lateinit var worker: Job
        @Synchronized fun append(value: String) {
            tail.append(value.filter { (!it.isISOControl() || it in "\n\t") && it.category != CharCategory.FORMAT })
            if (tail.length > 16384) {
                tail.delete(0, tail.length - 16384)
                shortened = true
            }
        }
        @Synchronized fun output() = (if (shortened) "[Earlier output omitted]\n" else "") + tail.toString()
        override fun toString() = "$id   $state"
    }

    private val jobs = mutableListOf<Entry>()

    @Synchronized fun list(session: String) = jobs.filter { it.session == session }

    fun find(session: String, id: String) = list(session).singleOrNull { it.id == id }

    @Synchronized fun close(session: String) {
        jobs.removeIf {
            if (it.session != session) false else {
                it.worker.cancel()
                true
            }
        }
    }

    @Synchronized fun stopAll(session: String? = null) {
        jobs.filter { session == null || it.session == session }.forEach { it.worker.cancel() }
    }

    @Synchronized fun start(session: String, command: String, folder: String, enabled: () -> Boolean): String {
        if (jobs.count { !it.worker.isCompleted } >= 4) return "Four jobs are active. Stop one before starting another."
        if (jobs.size >= 24) jobs.removeAt(jobs.indexOfFirst { it.worker.isCompleted })
        val entry = Entry(session, command)
        entry.worker = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                ensureActive()
                if (!enabled()) {
                    entry.state = "Permission revoked"
                    return@launch
                }
                val process = WorkflowTool.process(command, folder)
                try {
                    process.outputStream.close()
                    entry.state = "Running"
                    val stream = process.inputStream
                    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
                    val buffer = java.nio.ByteBuffer.allocate(4096)
                    val chars = java.nio.CharBuffer.allocate(4096)
                    var lastCheck = System.nanoTime()
                    val done = withTimeoutOrNull(3_600_000) {
                        while (true) {
                            ensureActive()
                            val now = System.nanoTime()
                            if (now - lastCheck > 1_000_000_000) {
                                lastCheck = now
                                if (!enabled()) {
                                    entry.state = "Permission revoked"
                                    return@withTimeoutOrNull true
                                }
                            }
                            val available = stream.available()
                            if (available > 0) {
                                val count = stream.read(buffer.array(), buffer.position(), minOf(available, buffer.remaining()))
                                if (count > 0) buffer.position(buffer.position() + count)
                                buffer.flip()
                                decoder.decode(buffer, chars, false)
                                entry.append(chars.flip().toString())
                                chars.clear()
                                buffer.compact()
                            } else if (!process.isAlive) {
                                decoder.decode(buffer.flip(), chars, true)
                                entry.append(chars.flip().toString())
                                break
                            } else delay(40)
                        }
                        entry.state = "Exit code " + process.exitValue()
                        true
                    }
                    if (done == null) entry.state = "Timed out"
                } finally {
                    if (process.isAlive) {
                        try {
                            process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                        } finally { process.destroyForcibly() }
                    }
                    process.inputStream.close()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                entry.state = "Failed"
            }
        }
        entry.worker.invokeOnCompletion { if (it is CancellationException) entry.state = "Stopped" }
        jobs.add(entry)
        entry.worker.start()
        return "Background job " + entry.id + " submitted. Use jobs to check status."
    }
}

internal class TerminalMonitor(project: Project, private val session: String) : DialogWrapper(project) {
    private val jobs = project.service<TerminalJobs>()
    private val list = JBList<TerminalJobs.Entry>()
    private val text = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        font = java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, JBUI.scale(12))
    }
    private val stop = JButton("Stop job", ee.carlrobert.codegpt.ui.PilotIcon.STOP)
    private val follow = JCheckBox("Follow output", true)
    private val find = JTextField(18).apply { toolTipText = "Find in the current log and press Enter" }
    private val timer = Timer(500) { refresh() }

    init {
        title = "Background commands"
        setModal(false)
        init()
        list.addListSelectionListener { if (!it.valueIsAdjusting) updateDetails() }
        find.addActionListener {
            val needle = find.text
            if (needle.isNotEmpty()) {
                val start = text.text.indexOf(needle, text.selectionEnd, true).takeIf { it >= 0 }
                    ?: text.text.indexOf(needle, ignoreCase = true)
                if (start >= 0) {
                    follow.isSelected = false
                    text.requestFocusInWindow()
                    text.select(start, start + needle.length)
                }
            }
        }
        stop.addActionListener { list.selectedValue?.worker?.cancel(); updateDetails() }
        refresh()
        timer.start()
    }

    private fun refresh() {
        val entries = jobs.list(session)
        if (entries.size != list.model.size || entries.lastOrNull() !== list.model.getElementAtOrNull()) {
            val id = list.selectedValue?.id
            list.setListData(entries.toTypedArray())
            list.selectedIndex = entries.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: entries.lastIndex
        }
        list.repaint()
        updateDetails()
    }

    private fun ListModel<TerminalJobs.Entry>.getElementAtOrNull() = if (size > 0) getElementAt(size - 1) else null

    private fun updateDetails() {
        val entry = list.selectedValue
        stop.isEnabled = entry?.worker?.isActive == true
        val body = if (entry == null) "No jobs in this chat." else entry.command + "\n\n" + entry.output()
        if (text.text != body) {
            val position = text.caretPosition
            text.text = body
            text.caretPosition = if (follow.isSelected) text.document.length else minOf(position, text.document.length)
        }
    }

    override fun createCenterPanel() = JPanel(BorderLayout(8, 8)).apply {
        preferredSize = JBUI.size(680, 360)
        add(JBScrollPane(list).apply { preferredSize = JBUI.size(235, 320) }, BorderLayout.WEST)
        add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEADING)).apply {
            add(JLabel("Find"))
            add(find)
            add(follow)
            add(JButton("Stop all in chat").apply {
                addActionListener {
                    if (JOptionPane.showConfirmDialog(this, "Stop all commands in this chat?", "Background commands",
                            JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) jobs.stopAll(session)
                }
            })
        }, BorderLayout.NORTH)
        add(JBScrollPane(text), BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(JLabel("Local output only. Closing this window keeps jobs running."))
            add(stop, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
    }

    override fun createActions(): Array<Action> = arrayOf(okAction)
    override fun dispose() {
        timer.stop()
        super.dispose()
    }
}
