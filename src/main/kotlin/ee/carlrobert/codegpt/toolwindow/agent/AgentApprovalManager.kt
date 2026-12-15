// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.diff.DiffManager
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.DiffUserDataKeysEx
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.CustomComponentAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil.convertLineSeparators
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.ui.WrapLayout
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.DiffViewAction
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.EditPayload
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.WritePayload
import ee.carlrobert.codegpt.agent.tools.EditTool
import ee.carlrobert.codegpt.agent.tools.WriteTool
import ee.carlrobert.codegpt.toolwindow.agent.ui.renderer.applyStringReplacement
import ee.carlrobert.codegpt.toolwindow.agent.ui.renderer.getFileContentWithFallback
import ee.carlrobert.codegpt.util.coroutines.DisposableCoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Insets
import java.awt.Point
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.nio.file.Paths
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Manages the approval workflow for agent tool calls, particularly for Write and Edit operations.
 * Handles diff display, approval dialogs, and popup management.
 */
class AgentApprovalManager(
    private val project: Project
) : Disposable {
    private val approvalPopups = ConcurrentHashMap<String, JBPopup>()
    private val backgroundScope = DisposableCoroutineScope(Dispatchers.IO)

    companion object {
        private val AGENT_DIFF_REQUEST_KEY: Key<String> = Key.create("agent.approval.diffRequest")
    }

    fun openWriteApprovalDiff(payload: WritePayload, decision: CompletableDeferred<Boolean>, sessionAction: Pair<String, () -> Unit>? = null) {
        openCapturedApprovalDiff("Write File", payload.filePath, payload.beforeContent, payload.content, decision, sessionAction, payload)
    }

    fun openEditApprovalDiff(payload: EditPayload, decision: CompletableDeferred<Boolean>, sessionAction: Pair<String, () -> Unit>? = null) {
        openCapturedApprovalDiff("Edit File", payload.filePath, payload.beforeContent, payload.proposedContent, decision, sessionAction)
    }

    private fun openCapturedApprovalDiff(
        title: String,
        filePath: String,
        before: String,
        after: String,
        decision: CompletableDeferred<Boolean>,
        sessionAction: Pair<String, () -> Unit>?,
        write: WritePayload? = null
    ) {
        runInEdt {
            if (project.isDisposed || decision.isCompleted) return@runInEdt
            val request = DiffViewAction.snapshotRequest(
                project, filePath, before, after, title, "Current", "Proposed"
            )
            attachApprovalActionsAndShowDiff(request, decision, sessionAction, write)
        }
    }

    private fun attachApprovalActionsAndShowDiff(
        request: SimpleDiffRequest,
        decision: CompletableDeferred<Boolean>,
        sessionAction: Pair<String, () -> Unit>?,
        write: WritePayload?
    ) {
        val diffId = UUID.randomUUID().toString()
        val applyText = CodeGPTBundle.get("shared.apply")
        val rejectText = CodeGPTBundle.get("toolwindow.chat.editor.action.autoApply.reject")

        fun resolveApproval(approved: Boolean) {
            if (!decision.isCompleted) decision.complete(approved)
            ApplicationManager.getApplication().invokeLater {
                closeDiffById(diffId)
            }
        }

        val applyTop = createApplyAction(applyText) { resolveApproval(true) }
        val rejectTop = createRejectAction(rejectText) { resolveApproval(false) }

        request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, listOf(applyTop, rejectTop))

        val bottomPanel = createBottomPanel(applyText, rejectText, sessionAction) { resolveApproval(it) }
        val panel = write?.folderPanel()?.let { folders ->
            JPanel(java.awt.BorderLayout()).apply {
                add(folders, java.awt.BorderLayout.CENTER)
                add(bottomPanel, java.awt.BorderLayout.SOUTH)
            }
        } ?: bottomPanel
        request.putUserData(DiffUserDataKeysEx.BOTTOM_PANEL, panel)
        request.putUserData(AGENT_DIFF_REQUEST_KEY, diffId)

        runInEdt { if (!project.isDisposed && !decision.isCompleted) DiffManager.getInstance().showDiff(project, request) }

        decision.invokeOnCompletion {
            ApplicationManager.getApplication().invokeLater {
                closeDiffById(diffId)
            }
        }

        showDiffTabApprovalPopup(diffId, decision)
    }

    private fun createApplyAction(text: String, onApply: () -> Unit): AnAction =
        object : AnAction(text, null, Icons.GreenCheckmark), CustomComponentAction {
            override fun actionPerformed(e: AnActionEvent) = onApply()

            override fun createCustomComponent(
                presentation: Presentation,
                place: String
            ): JComponent =
                JButton(text).apply {
                    icon = Icons.GreenCheckmark
                    isFocusable = false
                    isContentAreaFilled = true
                    isOpaque = true
                    margin = Insets(JBUI.scale(4), JBUI.scale(10), JBUI.scale(4), JBUI.scale(10))
                    addActionListener { onApply() }
                }
        }

    private fun createRejectAction(text: String, onReject: () -> Unit): AnAction =
        object : AnAction(text, null, AllIcons.Actions.Close), CustomComponentAction {
            override fun actionPerformed(e: AnActionEvent) = onReject()

            override fun createCustomComponent(
                presentation: Presentation,
                place: String
            ): JComponent =
                JButton(text).apply {
                    isFocusable = false
                    isContentAreaFilled = true
                    isOpaque = true
                    margin = Insets(JBUI.scale(4), JBUI.scale(10), JBUI.scale(4), JBUI.scale(10))
                    addActionListener { onReject() }
                }
        }

    private fun createBottomPanel(
        applyText: String,
        rejectText: String,
        sessionAction: Pair<String, () -> Unit>?,
        onDecision: (Boolean) -> Unit
    ): JPanel =
        JPanel(WrapLayout(FlowLayout.RIGHT, JBUI.scale(8), JBUI.scale(8))).apply {
            isOpaque = true
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
                JBUI.Borders.empty(8)
            )

            val applyBtn = JButton(applyText).apply {
                isFocusable = false
                isContentAreaFilled = true
                isOpaque = true
                margin = Insets(JBUI.scale(6), JBUI.scale(12), JBUI.scale(6), JBUI.scale(12))
                addActionListener { onDecision(true) }
            }

            val rejectBtn = JButton(rejectText).apply {
                isFocusable = false
                isContentAreaFilled = true
                isOpaque = true
                putClientProperty("JButton.buttonType", "roundRect")
                margin = Insets(JBUI.scale(6), JBUI.scale(12), JBUI.scale(6), JBUI.scale(12))
                addActionListener { onDecision(false) }
            }

            add(applyBtn)
            add(rejectBtn)
            sessionAction?.let { (text, accept) ->
                add(JButton(text).apply { addActionListener { accept() } })
            }
        }

    private fun closeDiffById(diffId: String) {
        val manager = FileEditorManager.getInstance(project)
        val diffFile = manager.openFiles.firstOrNull {
            it is ChainDiffVirtualFile && it.chain.requests
                .filterIsInstance<SimpleDiffRequestChain.DiffRequestProducerWrapper>()
                .any { wrapper ->
                    wrapper.request.getUserData(AGENT_DIFF_REQUEST_KEY) == diffId
                }
        }
        if (diffFile != null) manager.closeFile(diffFile)

        approvalPopups.remove(diffId)?.let { if (!it.isDisposed) it.cancel() }
    }

    private fun findDiffFileById(diffId: String): VirtualFile? {
        val manager = FileEditorManager.getInstance(project)
        return manager.openFiles.firstOrNull {
            it is ChainDiffVirtualFile && it.chain.requests
                .filterIsInstance<SimpleDiffRequestChain.DiffRequestProducerWrapper>()
                .any { wrapper ->
                    wrapper.request.getUserData(AGENT_DIFF_REQUEST_KEY) == diffId
                }
        }
    }

    private fun showDiffTabApprovalPopup(diffId: String, decision: CompletableDeferred<Boolean>) {
        val applyText = CodeGPTBundle.get("shared.apply")
        val rejectText = CodeGPTBundle.get("toolwindow.chat.editor.action.autoApply.reject")

        val panel = BorderLayoutPanel().apply {
            isOpaque = true
            background = JBUI.CurrentTheme.CustomFrameDecorations.paneBackground()
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 1),
                JBUI.Borders.empty(8, 12)
            )

            val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(8), 0)).apply {
                isOpaque = false
                val applyBtn = JButton(applyText).apply {
                    isContentAreaFilled = true
                    isOpaque = true
                    margin = Insets(JBUI.scale(6), JBUI.scale(12), JBUI.scale(6), JBUI.scale(12))
                    addActionListener {
                        decision.complete(true)
                        closeDiffById(diffId)
                    }
                }
                val rejectBtn = JButton(rejectText).apply {
                    isContentAreaFilled = true
                    isOpaque = true
                    margin = Insets(JBUI.scale(6), JBUI.scale(12), JBUI.scale(6), JBUI.scale(12))
                    addActionListener {
                        decision.complete(false)
                        closeDiffById(diffId)
                    }
                }
                add(applyBtn)
                add(rejectBtn)
            }
            add(buttons, BorderLayout.CENTER)
        }

        runInEdt {
            val diffFile = findDiffFileById(diffId) ?: return@runInEdt
            val manager = FileEditorManager.getInstance(project)
            val fileEditor = manager.getSelectedEditor(diffFile)
                ?: manager.getEditors(diffFile).firstOrNull()
            val target = fileEditor?.component ?: return@runInEdt
            if (!target.isShowing) return@runInEdt

            val popup = JBPopupFactory.getInstance()
                .createComponentPopupBuilder(panel, null)
                .setRequestFocus(false)
                .setFocusable(false)
                .setMovable(false)
                .setResizable(false)
                .setShowBorder(false)
                .setCancelOnClickOutside(false)
                .setCancelOnOtherWindowOpen(true)
                .createPopup()

            approvalPopups[diffId] = popup

            val margin = JBUI.scale(12)
            val size = panel.preferredSize
            val onScreen = target.locationOnScreen
            val x = onScreen.x + target.width - size.width - margin
            val y = onScreen.y + target.height - size.height - margin
            popup.showInScreenCoordinates(target, Point(x, y))

            val listener = object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent?) = relocate()
                override fun componentMoved(e: ComponentEvent?) = relocate()

                private fun relocate() {
                    if (popup.isDisposed) return
                    if (!target.isShowing) return
                    val loc = target.locationOnScreen
                    val nx = loc.x + target.width - size.width - margin
                    val ny = loc.y + target.height - size.height - margin
                    popup.setLocation(Point(nx, ny))
                }
            }
            target.addComponentListener(listener)
            Disposer.register(popup) {
                try {
                    target.removeComponentListener(listener)
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun dispose() {
        backgroundScope.dispose()
        runInEdt {
            approvalPopups.keys.toList().forEach(::closeDiffById)
        }
    }
}
