// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.inlineedit

import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.CodeGPTKeys
import ee.carlrobert.codegpt.ReferencedFile
import ee.carlrobert.codegpt.codecompletions.CompletionProgressNotifier
import ee.carlrobert.codegpt.completions.*
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.conversations.message.Message
import ee.carlrobert.codegpt.settings.configuration.ChatMode
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.ui.OverlayUtil
import java.util.concurrent.atomic.AtomicReference

class InlineEditSubmissionHandler(
    private val editor: Editor,
    private val observableProperties: ObservableProperties,
    private val sessionConversation: Conversation,
) {

    private val previousSourceRef = AtomicReference<String?>(null)
    private val previousPromptRef = AtomicReference<String?>(null)
    private val currentRequestRef = AtomicReference<CancellableRequest?>(null)
    private val logger = Logger.getInstance(InlineEditSubmissionHandler::class.java)

    fun getSessionConversation(): Conversation = sessionConversation

    fun handleSubmit(
        requestId: Long,
        userPrompt: String,
        referencedFiles: List<ReferencedFile>? = null,
        gitDiff: String? = null,
        conversationHistory: List<Conversation>? = null,
        diagnosticsInfo: String? = null,
        forceApply: Boolean = false,
        selectionRange: TextRange? = null,
        selectionStamp: Long? = null
    ) {
        val file = FileDocumentManager.getInstance().getFile(editor.document)
        val editorEx = editor as? EditorEx ?: return
        val inlay = editorEx.getUserData(InlineEditInlay.INLAY_KEY) ?: return
        if (!isCurrentRequest(requestId)) return
        val (range, selectedText) = runReadAction {
            require(selectionStamp == null || editor.document.modificationStamp == selectionStamp) {
                CodeGPTBundle.get("configurationConfigurable.inlineHelp.selectionChanged")
            }
            val range = selectionRange ?: TextRange(editor.selectionModel.selectionStart, editor.selectionModel.selectionEnd)
            range to editor.document.getText(range).takeIf { it.isNotBlank() }
        }
        prepareSubmission(userPrompt)

        runInEdt {
            if (isCurrentRequest(requestId)) {
                inlay.setThinkingVisible(true, CodeGPTBundle.get("requestProgress.waiting"))
            }
        }
        val selectedService =
            ModelSettings.getInstance().getServiceForFeature(FeatureType.INLINE_EDIT)

        if (!forceApply && inlay.isQuickQuestionEnabled()) {
            handleAskSubmission(
                requestId,
                userPrompt,
                referencedFiles,
                conversationHistory,
                inlay,
                file,
                selectedService,
                selectedText
            )
            return
        }

        handleInlineEditSubmission(
            requestId,
            userPrompt,
            referencedFiles,
            gitDiff,
            conversationHistory,
            diagnosticsInfo,
            editorEx,
            inlay,
            file,
            range,
            selectedText
        )
    }

    private fun prepareSubmission(userPrompt: String) {
        ModelFileAccess.requireAllowed(editor.document)
        editor.project?.let { CompletionProgressNotifier.update(it, true) }
        observableProperties.loading.set(true)
        observableProperties.submitted.set(true)
        previousPromptRef.getAndSet(userPrompt)
        previousSourceRef.getAndSet(editor.document.text)
        runInEdt { editor.selectionModel.removeSelection() }
    }

    private fun handleAskSubmission(
        requestId: Long,
        userPrompt: String,
        referencedFiles: List<ReferencedFile>?,
        conversationHistory: List<Conversation>?,
        inlay: InlineEditInlay,
        file: VirtualFile?,
        selectedService: ServiceType,
        selectedText: String?
    ) {
        ModelFileAccess.requireAllowed(editor.document)
        val prompt = selectedText?.let {
            val code = CompletionRequestUtil.formatCodeWithLanguage(it, file?.extension ?: "text")
            "$userPrompt\n\nSelected code:\n$code"
        } ?: userPrompt
        val message = Message(prompt)
        sessionConversation.addMessage(message)

        inlay.resetAskContainer()

        val files = if (selectedText == null) buildReferencedFilesWithCurrent(file, referencedFiles) else referencedFiles

        val params = ChatCompletionParameters
            .builder(editor.project!!, sessionConversation, message)
            .referencedFiles(files)
            .history(conversationHistory)
            .chatMode(ChatMode.ASK)
            .featureType(FeatureType.INLINE_EDIT)
            .build()

        sendAskRequest(requestId, inlay, selectedService, params)
    }

    private fun buildReferencedFilesWithCurrent(
        file: VirtualFile?,
        referencedFiles: List<ReferencedFile>?
    ): List<ReferencedFile> {
        val list = referencedFiles?.toMutableList() ?: mutableListOf()
        file?.let { vf ->
            val currentRef = ReferencedFile.from(vf)
            if (list.none { it.filePath == currentRef.filePath }) {
                list.add(currentRef)
            }
        }
        return list.toList()
    }

    private fun sendAskRequest(
        requestId: Long,
        inlay: InlineEditInlay,
        selectedService: ServiceType,
        params: ChatCompletionParameters
    ) {
        try {
            if (!isCurrentRequest(requestId)) return

            val project = editor.project ?: return
            val prompt = CompletionRequestFactory.getFactory(selectedService)
                .createInlineEditQuestionPrompt(params)
            val modelSelection = ModelSettings.getInstance()
                .getModelSelectionForFeature(FeatureType.INLINE_EDIT)
            val listener = ChatCompletionEventListener(
                project,
                params,
                InlineAskResponseListener(project, inlay) { isCurrentRequest(requestId) }
            )

            val request = CompletionRequestService.getChatCompletionAsync(
                project = project,
                serviceType = selectedService,
                prompt = prompt,
                modelSelection = modelSelection,
                callParameters = params,
                eventListener = listener
            )
            trackRequest(requestId, request)
        } catch (ex: Exception) {
            logger.warn("InlineAsk: request dispatch failed", ex)
            runInEdt {
                if (!isCurrentRequest(requestId)) return@runInEdt
                OverlayUtil.showNotification(
                    ex.message ?: CodeGPTBundle.get("error.askRequestFailed"),
                    NotificationType.ERROR
                )
                observableProperties.loading.set(false)
                inlay.onCompletionFinished()
                editor.project?.let { CompletionProgressNotifier.update(it, false) }
            }
        }
    }

    private fun handleInlineEditSubmission(
        requestId: Long,
        userPrompt: String,
        referencedFiles: List<ReferencedFile>?,
        gitDiff: String?,
        conversationHistory: List<Conversation>?,
        diagnosticsInfo: String?,
        editorEx: EditorEx,
        inlay: InlineEditInlay,
        file: VirtualFile?,
        range: TextRange,
        selectedText: String?
    ) {
        sessionConversation.addMessage(Message(userPrompt))

        ModelFileAccess.requireAllowed(editor.document)
        val parameters = InlineEditCompletionParameters(
            selectedText,
            file?.path,
            file?.extension,
            editor.project?.basePath,
            referencedFiles,
            gitDiff,
            sessionConversation,
            conversationHistory,
            diagnosticsInfo,
            runReadAction { editor.caretModel.offset },
            project = editor.project
        )

        val listener = InlineEditSearchReplaceListener(
            editorEx,
            observableProperties,
            range,
            requestId,
            sessionConversation
        )

        editorEx.putUserData(InlineEditSearchReplaceListener.LISTENER_KEY, listener)

        runInEdt { if (isCurrentRequest(requestId)) inlay.setInlineEditControlsVisible(false) }

        sendInlineEditRequest(requestId, inlay, parameters, listener)
    }

    private fun sendInlineEditRequest(
        requestId: Long,
        inlay: InlineEditInlay,
        parameters: InlineEditCompletionParameters,
        listener: InlineEditSearchReplaceListener
    ) {
        try {
            if (!isCurrentRequest(requestId)) return

            val request = service<CompletionService>().getInlineEditCompletion(
                parameters,
                listener
            )
            trackRequest(requestId, request)
        } catch (ex: Exception) {
            logger.warn("InlineEdit: request dispatch failed", ex)
            runInEdt {
                if (!isCurrentRequest(requestId)) return@runInEdt
                OverlayUtil.showNotification(
                    ex.message ?: CodeGPTBundle.get("error.inlineEditRequestFailed"),
                    NotificationType.ERROR
                )
                observableProperties.loading.set(false)
                inlay.onCompletionFinished()
                editor.project?.let { CompletionProgressNotifier.update(it, false) }
            }
        }
    }

    fun handleStop() {
        cancelActiveRequest()
        val editorEx = editor as? EditorEx ?: return

        runInEdt {
            editorEx.getUserData(InlineEditInlay.INLAY_KEY)?.setThinkingVisible(false)

            val existingListener =
                editorEx.getUserData(InlineEditSearchReplaceListener.LISTENER_KEY)
            existingListener?.stopGenerating()

            val session = editorEx.getUserData(CodeGPTKeys.EDITOR_INLINE_EDIT_SESSION)
            if (session != null && session.hasPendingHunks()) {
                editorEx.getUserData(InlineEditInlay.INLAY_KEY)?.setInlineEditControlsVisible(true)
            } else {
                editorEx.getUserData(InlineEditInlay.INLAY_KEY)?.setInlineEditControlsVisible(false)
            }

            observableProperties.loading.set(false)
            observableProperties.submitted.set(false)
            editor.project?.let { project ->
                CompletionProgressNotifier.update(project, false)
            }
            editorEx.getUserData(InlineEditInlay.INLAY_KEY)?.onCompletionFinished()
        }
    }

    fun handleReject(restorePrompt: Boolean = true) {
        cancelActiveRequest()
        (editor as? EditorEx)?.getUserData(InlineEditInlay.INLAY_KEY)?.setThinkingVisible(false)
        val prevSource = previousSourceRef.get()
        if (!observableProperties.accepted.get() && prevSource != null) {
            revertAllChanges(prevSource)
        }

        if (restorePrompt) restorePreviousPrompt()
        runInEdt {
            val editorEx = editor as? EditorEx
            val existingListener =
                editorEx?.getUserData(InlineEditSearchReplaceListener.LISTENER_KEY)
            existingListener?.dispose()
            editorEx?.getUserData(CodeGPTKeys.EDITOR_INLINE_EDIT_SESSION)?.dispose()
            editorEx?.putUserData(CodeGPTKeys.EDITOR_INLINE_EDIT_SESSION, null)
            editorEx?.getUserData(CodeGPTKeys.EDITOR_INLINE_EDIT_RENDERER)?.dispose()
            editorEx?.putUserData(CodeGPTKeys.EDITOR_INLINE_EDIT_RENDERER, null)
            editorEx?.putUserData(InlineEditSearchReplaceListener.LISTENER_KEY, null)

            observableProperties.loading.set(false)
            observableProperties.submitted.set(false)
            editor.project?.let { project ->
                CompletionProgressNotifier.update(project, false)
            }
            editorEx?.getUserData(InlineEditInlay.INLAY_KEY)?.onCompletionFinished()
        }
    }

    private fun cancelActiveRequest() {
        val editorEx = editor as? EditorEx
        val newRequestId = System.nanoTime()
        editorEx?.putUserData(InlineEditSearchReplaceListener.REQUEST_ID_KEY, newRequestId)

        currentRequestRef.getAndSet(null)?.cancel()
    }

    internal fun dispose() {
        cancelActiveRequest()
        if (observableProperties.loading.get()) {
            editor.project?.let { CompletionProgressNotifier.update(it, false) }
        }
    }

    private fun isCurrentRequest(requestId: Long): Boolean =
        !editor.isDisposed && editor.getUserData(InlineEditSearchReplaceListener.REQUEST_ID_KEY) == requestId

    internal fun trackRequest(requestId: Long, request: CancellableRequest) {
        if (!isCurrentRequest(requestId)) {
            request.cancel()
            return
        }
        currentRequestRef.getAndSet(request)?.cancel()
        if (!isCurrentRequest(requestId) && currentRequestRef.compareAndSet(request, null)) request.cancel()
    }

    private fun revertAllChanges(prevSource: String) {
        editor.project?.let { project ->
            runInEdt {
                WriteCommandAction.runWriteCommandAction(project) {
                    ModelFileAccess.requireAllowed(editor.document)
                    editor.document.replaceString(
                        0,
                        editor.document.textLength,
                        StringUtil.convertLineSeparators(prevSource)
                    )
                }
            }
        }
    }

    fun restorePreviousPrompt() {
        val prevPrompt = previousPromptRef.get()
        if (prevPrompt != null) {
            (editor as? EditorEx)
                ?.getUserData(InlineEditInlay.INLAY_KEY)
                ?.restorePromptAndFocus(prevPrompt)
        }
    }

}
