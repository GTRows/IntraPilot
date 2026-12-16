// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.chat.ui.textarea

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.EncodingManager
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.psistructure.ClassStructureSerializer
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.settings.prompts.PromptsSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.toolwindow.chat.structure.data.PsiStructureRepository
import ee.carlrobert.codegpt.tokens.TokenComputationService
import ee.carlrobert.codegpt.util.coroutines.CoroutineDispatchers
import ee.carlrobert.codegpt.util.coroutines.DisposableCoroutineScope
import ee.carlrobert.codegpt.util.coroutines.withEdt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.LinkedHashMap
import java.util.stream.Collectors
import javax.swing.Box
import javax.swing.JPanel

private const val LARGE_SELECTION_THRESHOLD_CHARS = 32_768

private const val COUNT_DELAY_MS = 120L

@Service(Service.Level.PROJECT)
internal class SelectionTokenTracker(private val project: Project) : Disposable, SelectionListener {
    private val panels = mutableSetOf<TotalTokensPanel>()
    private val scope = DisposableCoroutineScope(CoroutineDispatchers().edtDefault())
    private var pending: Job? = null

    init {
        EditorFactory.getInstance().eventMulticaster.addSelectionListener(this, this)
    }

    fun subscribe(panel: TotalTokensPanel, parent: Disposable) {
        panels.add(panel)
        Disposer.register(parent) {
            panels.remove(panel)
            if (panels.isEmpty()) pending?.cancel()
        }
    }

    override fun selectionChanged(e: SelectionEvent) {
        val editor = e.editor
        if (panels.isEmpty() || editor.editorKind != EditorKind.MAIN_EDITOR || editor.project !== project) return
        pending?.cancel()
        val range = e.newRange
        val stamp = editor.document.modificationStamp
        pending = scope.launch {
            if (!range.isEmpty) delay(COUNT_DELAY_MS)
            if (project.isDisposed || editor.isDisposed || editor.document.modificationStamp != stamp) return@launch
            val tokens = TokenComputationService.getInstance()
            val count = when {
                range.isEmpty -> 0
                range.length > LARGE_SELECTION_THRESHOLD_CHARS -> tokens.estimateTokensByLength(range.length)
                else -> {
                    val text = editor.document.getText(range)
                    withContext(Dispatchers.Default) { tokens.countTextTokens(text) }
                }
            }
            if (!editor.isDisposed && editor.document.modificationStamp == stamp) {
                panels.forEach { it.updateHighlightedTokens(count) }
            }
        }
    }

    override fun dispose() {
        scope.dispose()
        panels.clear()
    }
}

class TotalTokensPanel(
    conversation: Conversation,
    highlightedText: String?,
    parentDisposable: Disposable,
    psiStructureRepository: PsiStructureRepository
) : JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)) {

    private val tokenService = TokenComputationService.getInstance()
    private val encodingManager = EncodingManager.getInstance()
    private val totalTokensDetails = createTokenDetails(conversation, highlightedText)
    private val label = JBLabel(getLabelHtml(totalTokensDetails.total))
    private val totalTokensListeners = mutableListOf<(Int) -> Unit>()
    private val dispatchers = CoroutineDispatchers()
    private val scope = DisposableCoroutineScope(dispatchers.default())

    init {
        PsiStructureTotalTokenProvider(
            parentDisposable,
            ClassStructureSerializer,
            encodingManager,
            CoroutineDispatchers(),
            psiStructureRepository
        ) { psiTokens ->
            if (ConfigurationSettings.getState().chatCompletionSettings.psiStructureEnabled) {
                updatePsiTokenCount(psiTokens)
            } else {
                updatePsiTokenCount(0)
            }
        }

        border = JBUI.Borders.empty()
        isOpaque = false
        add(JBLabel(AllIcons.General.ContextHelp).apply {
            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    toolTipText = getIconToolTipText(buildToolTipHtml(totalTokensDetails))
                }
            })
        })
        add(Box.createHorizontalStrut(4))
        add(label)
        psiStructureRepository.project.service<SelectionTokenTracker>().subscribe(this, parentDisposable)
        Disposer.register(parentDisposable, scope)
    }

    private var promptCountJob: Job? = null

    fun getTokenDetails(): TotalTokensDetails = totalTokensDetails

    fun addTotalTokensListener(listener: (Int) -> Unit) {
        totalTokensListeners += listener
        listener(totalTokensDetails.total)
    }

    fun update() = update(totalTokensDetails.total)

    fun update(total: Int) {
        scope.launch {
            withEdt {
                label.text = getLabelHtml(total)
                totalTokensListeners.forEach { it(total) }
            }
        }
    }

    fun updatePsiTokenCount(psiTokenCount: Int) {
        scope.launch {
            totalTokensDetails.psiTokens = psiTokenCount
            update()
        }
    }

    fun updateConversationTokens(conversation: Conversation) {
        scope.launch {
            totalTokensDetails.conversationTokens = encodingManager.countConversationTokens(conversation)
            update()
        }
    }

    fun updateUserPromptTokens(userPrompt: String) {
        schedulePromptCount { userPrompt }
    }

    internal fun schedulePromptCount(snapshot: () -> String) {
        promptCountJob?.cancel()
        promptCountJob = scope.launch {
            delay(COUNT_DELAY_MS)
            val prompt = withEdt { snapshot() }
            val count = tokenService.countTextTokens(prompt)
            withEdt {
                if (totalTokensDetails.userPromptTokens != count) {
                    totalTokensDetails.userPromptTokens = count
                    update()
                }
            }
        }
    }

    internal fun updateHighlightedTokens(tokenCount: Int) {
        if (totalTokensDetails.highlightedTokens != tokenCount) {
            totalTokensDetails.highlightedTokens = tokenCount
            update()
        }
    }

    fun updateReferencedFilesTokens(totalTokens: Int) {
        totalTokensDetails.referencedFilesTokens = totalTokens
        update()
    }

    fun updateReferencedFilesTokens(includedFileContents: List<String>) {
        scope.launch {
            var total = 0
            includedFileContents.forEach { if (it.isNotEmpty()) total += tokenService.countTextTokens(it) }
            totalTokensDetails.referencedFilesTokens = total
            update()
        }
    }

    private fun createTokenDetails(conversation: Conversation, highlightedText: String?): TotalTokensDetails {
        val tokenDetails = TotalTokensDetails(tokenService.countTextTokens(PromptsSettings.getSelectedPersonaSystemPrompt()))
        tokenDetails.conversationTokens = encodingManager.countConversationTokens(conversation)


        if (highlightedText != null) {
            tokenDetails.highlightedTokens = tokenService.countTextTokens(highlightedText)
        }
        return tokenDetails
    }

    private fun buildToolTipHtml(details: TotalTokensDetails): String {
        val items = LinkedHashMap(mapOf(
            "System Prompt" to details.systemPromptTokens,
            "Conversation Tokens" to details.conversationTokens,
            "Input Tokens" to details.userPromptTokens,
            "Highlighted Tokens" to details.highlightedTokens,
            "Referenced Files Tokens" to details.referencedFilesTokens,
            "Dependency Structure Tokens" to details.psiTokens,
        ))
        return items.entries.stream()
            .map { (k, v) -> "<p style=\"margin: 0; padding: 0;\"><small>$k: <strong>$v</strong></small></p>" }
            .collect(Collectors.joining())
    }

    private fun getIconToolTipText(html:String):String {
        return "<html><body>$html<p>Token encoding can differ from the configured model.</p></body></html>"
    }


    private fun getLabelHtml(total: Int): String = "<html><small>Tokens: <strong>$total</strong></small></html>"
}
