// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.textarea

import com.intellij.codeInsight.lookup.LookupEvent
import com.intellij.codeInsight.lookup.LookupListener
import com.intellij.codeInsight.lookup.impl.LookupImpl
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.runUndoTransparentWriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.actionSystem.EditorActionHandler
import com.intellij.openapi.editor.actionSystem.EditorActionManager
import com.intellij.openapi.editor.actionSystem.TypedAction
import com.intellij.openapi.editor.actionSystem.TypedActionHandler
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.*
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.InputValidator
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorTextField
import com.intellij.ui.JBColor
import com.intellij.util.IncorrectOperationException
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.CodeGPTKeys.IS_PROMPT_TEXT_FIELD_DOCUMENT
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.skills.SkillDiscoveryService
import ee.carlrobert.codegpt.ui.dnd.FileDragAndDrop
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagManager
import ee.carlrobert.codegpt.ui.textarea.lookup.*
import kotlinx.coroutines.*
import java.awt.Cursor
import java.awt.Dimension
import java.awt.datatransfer.DataFlavor
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import java.awt.event.MouseMotionAdapter
import java.util.*
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.TransferHandler
import kotlin.time.Duration.Companion.milliseconds

private enum class LookupDisplayMode {
    GROUPS,
    GROUP_RESULTS,
    GLOBAL_SEARCH
}

private data class PendingLookupSearch(
    val generation: Long,
    val mode: LookupDisplayMode,
    val searchText: String,
    val group: LookupGroupItem? = null
)

class PromptTextField(
    private val project: Project,
    tagManager: TagManager,
    private val onTextChanged: (String) -> Unit,
    private val onBackSpace: () -> Unit,
    private val onLookupAdded: (LookupActionItem) -> Unit,
    private val onLookupSearchLoadingChanged: (Boolean) -> Unit = {},
    private val onSubmit: (String) -> Unit,
    private val onFilesDropped: (List<VirtualFile>) -> Unit = {},
    private val featureType: FeatureType? = null,
    document: Document = EditorFactory.getInstance().createDocument("").apply {
        IS_PROMPT_TEXT_FIELD_DOCUMENT.set(this, true)
    },
) : EditorTextField(document, project, FileTypes.PLAIN_TEXT, false, false), Disposable {

    internal var onImage: ((java.awt.Image) -> Unit)? = null

    private fun pasteImage(source: java.awt.datatransfer.Transferable?): Boolean {
        val accept = onImage ?: return false
        if (source == null || !source.isDataFlavorSupported(DataFlavor.imageFlavor)) return false
        val image = runCatching { source.getTransferData(DataFlavor.imageFlavor) as? java.awt.Image }.getOrNull()
            ?: return false
        accept(image)
        return true
    }

    private val coroutineScope = CoroutineScope(Dispatchers.EDT + SupervisorJob())
    private val lookupManager = PromptTextFieldLookupManager(project, onLookupAdded)
    private val searchManager = SearchManager(project, tagManager, featureType)

    @Volatile
    private var isFieldDisposed = false

    private var mouseClickListener: MouseAdapter? = null
    private var mouseMotionListener: MouseMotionAdapter? = null

    private var bulkRefreshJob: Job? = null
    private var heightJob: Job? = null
    private var showSuggestionsJob: Job? = null
    private var searchState = SearchState()
    private var activeLookupGroup: LookupGroupItem? = null
    private var lookupMode: LookupDisplayMode? = null
    private var lookupSearchText: String? = null
    private var lookupSearchLoading = false
    private var lookupSearchLoadingGeneration = 0L
    private var lookupSearchLoadingShownAt: Long? = null
    private var lookupSearchLoadingJob: Job? = null
    private var pendingLookupSearch: PendingLookupSearch? = null
    private var lastVisibleLookupItems: List<LookupItem> = emptyList()
    private var lastVisibleLookupItemsSearchText: String? = null
    private var lastVisibleLookupItemsMode: LookupDisplayMode? = null
    private var lastVisibleLookupItemsGroup: LookupGroupItem? = null
    private val globalSearchTextProvider: () -> String = { lookupSearchText.orEmpty() }

    val dispatcherId: UUID = UUID.randomUUID()
    var lookup: LookupImpl? = null
    internal val slashMenu = if (featureType == FeatureType.AGENT || featureType == FeatureType.CHAT) {
        SlashCommandMenu(::chooseSlashCommand, ::dismissSlashCommands)
    } else null
    private var slashEntries: List<SlashCommandMenu.Entry>? = null
    private var slashLookupJob: Job? = null
    private var slashPrefix = ""
    private var commandExpansionJob: Job? = null
    private val submittedPrompts = kotlin.collections.ArrayDeque<String>()
    private var historyIndex = -1
    private var recallingPrompt = false
    private var insertingProjectCommandDraft = false
    internal val isExpandingProjectCommand: Boolean
        get() = commandExpansionJob?.isActive == true

    init {
        isOneLineMode = false
        document.putUserData(PROMPT_FIELD_KEY, this)
        setPlaceholder(CodeGPTBundle.get("toolwindow.chat.textArea.emptyText"))

        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                (editor as? EditorEx)?.let(::scheduleHeight)
            }
        })
        installEditorInputHandlers()
    }

    private var dispatcherInstalled = false

    private fun installDispatcher() {
        if (dispatcherInstalled) return
        dispatcherInstalled = true
        if (featureType == FeatureType.AGENT || featureType == FeatureType.CHAT) {
            installEnterShortcut()
            installHistoryShortcut(KeyEvent.VK_UP)
            installHistoryShortcut(KeyEvent.VK_DOWN)
        }
        val dispatcher = PromptTextFieldEventDispatcher(dispatcherId, onBackSpace, slashMenu, ::handleEnter)
        val manager = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val handler = java.awt.KeyEventDispatcher { !it.isConsumed && dispatcher.dispatch(it) }
        manager.addKeyEventDispatcher(handler)
        com.intellij.openapi.util.Disposer.register(this) { manager.removeKeyEventDispatcher(handler) }
    }

    internal fun rememberPrompt(prompt: String) {
        if (isFieldDisposed || prompt.isBlank()) return
        historyIndex = -1
        val value = com.intellij.openapi.util.text.StringUtil.convertLineSeparators(prompt)
        if (submittedPrompts.firstOrNull() == value) return
        submittedPrompts.addFirst(value)
        while (submittedPrompts.size > 50 ||
            submittedPrompts.size > 1 && submittedPrompts.sumOf { it.length } > 256 * 1024) {
            submittedPrompts.removeLast()
        }
    }

    private fun installHistoryShortcut(code: Int) {
        val shortcut = KeyboardShortcut(KeyStroke.getKeyStroke(code, 0), null)
        object : DumbAwareAction() {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = canBrowsePrompts(code)
            }

            override fun actionPerformed(e: AnActionEvent) {
                (e.inputEvent as? KeyEvent)?.let(::handleHistoryKey)
            }
        }.registerCustomShortcutSet(CustomShortcutSet(shortcut), this, this)
    }

    private fun canBrowsePrompts(code: Int): Boolean {
        if (isFieldDisposed || project.isDisposed || submittedPrompts.isEmpty() ||
            isExpandingProjectCommand || hasActiveLookup() || slashMenu?.isVisible == true) return false
        val current = editor ?: return false
        if (current.isDisposed || current.selectionModel.hasSelection() || current.caretModel.caretCount != 1 ||
            current.caretModel.offset != document.textLength) return false
        if (document.textLength == 0) return code == KeyEvent.VK_UP
        return historyIndex >= 0 && submittedPrompts[historyIndex].contentEquals(document.charsSequence)
    }

    internal fun handleHistoryKey(event: KeyEvent) {
        if (event.modifiersEx != 0 || !canBrowsePrompts(event.keyCode)) return
        val current = editor ?: return
        event.consume()
        val index = if (document.textLength == 0) -1 else historyIndex
        val next = if (event.keyCode == KeyEvent.VK_UP) index + 1 else index - 1
        if (next > submittedPrompts.lastIndex) return
        recallingPrompt = true
        try {
            clearPlaceholders()
            val value = submittedPrompts.getOrNull(next).orEmpty()
            runUndoTransparentWriteAction { document.setText(value) }
            current.caretModel.moveToOffset(document.textLength)
            current.scrollingModel.scrollToCaret(com.intellij.openapi.editor.ScrollType.MAKE_VISIBLE)
            historyIndex = next
        } finally {
            recallingPrompt = false
        }
    }

    private fun installEnterShortcut() {
        // IntelliJ can dispatch EditorEnter before AWT keyboard focus dispatchers run.
        val modifiers = listOf(InputEvent.CTRL_DOWN_MASK, InputEvent.ALT_DOWN_MASK, InputEvent.SHIFT_DOWN_MASK)
        val masks = modifiers.fold(listOf(0)) { masks, bit -> masks + masks.map { it or bit } }
        val shortcuts = masks.map { KeyboardShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, it), null) }
        object : DumbAwareAction() {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = !isFieldDisposed && !hasActiveLookup()
            }

            override fun actionPerformed(e: AnActionEvent) {
                val key = e.inputEvent as? KeyEvent ?: return
                if (slashMenu?.handleKey(key) != true) handleEnter(key)
            }
        }.registerCustomShortcutSet(CustomShortcutSet(*shortcuts.toTypedArray()), this, this)
    }

    private fun hasActiveLookup() = lookup?.let { !it.isLookupDisposed && it.isShown } == true

    private fun handleEnter(event: KeyEvent) {
        if (isFieldDisposed || hasActiveLookup()) return
        val settings = ConfigurationSettings.getState().chatCompletionSettings
        event.consume()
        if (event.isControlDown == settings.sendWithCtrlEnter &&
            event.isAltDown == settings.sendWithAltEnter &&
            event.isShiftDown == settings.sendWithShiftEnter
        ) {
            onSubmit(getExpandedText())
        } else {
            val editor = editor as? EditorEx ?: return
            runUndoTransparentWriteAction { replaceSelectionOrInsert(editor, "\n") }
        }
    }

    private fun installPromptInput(editor: Editor) {
        installDispatcher()
        val highlightTarget = (parent as? JComponent) ?: this

        val contentComponent = editor.contentComponent
        if (slashMenu != null) contentComponent.addFocusListener(object : FocusAdapter() {
            override fun focusLost(event: FocusEvent) {
                if (this@PromptTextField.editor === editor) dismissSlashCommands()
            }
        })
        val previousHandler = contentComponent.transferHandler
        contentComponent.transferHandler = object : TransferHandler() {
            override fun canImport(support: TransferSupport): Boolean {
                return (onImage != null && support.isDataFlavorSupported(DataFlavor.imageFlavor)) ||
                        (support.isDrop && FileDragAndDrop.canImport(support.dataFlavors)) ||
                        support.isDataFlavorSupported(DataFlavor.stringFlavor) ||
                        (previousHandler?.canImport(support) == true)
            }

            override fun importData(support: TransferSupport): Boolean {
                if (pasteImage(support.transferable)) return true
                if (support.isDrop && FileDragAndDrop.isFileDrop(support.transferable)) {
                    val files = FileDragAndDrop.extractVirtualFiles(project, support.transferable)
                    if (files.isEmpty()) return false
                    onFilesDropped(files)
                    return true
                }
                if (!support.isDrop && support.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                    val pasted = try {
                        support.transferable.getTransferData(DataFlavor.stringFlavor) as? String
                    } catch (_: Exception) {
                        null
                    }
                    if (!pasted.isNullOrEmpty()) {
                        insertPlaceholderFor(pasted)
                        return true
                    }
                    return true
                }
                return previousHandler?.importData(support) == true
            }
        }

        FileDragAndDrop.install(project, contentComponent, highlightTarget, onFilesDropped)

        val clickListener = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val editor = this@PromptTextField.editor as? EditorEx ?: return
                val offset = editor.logicalPositionToOffset(editor.xyToLogicalPosition(e.point))
                val placeholder = findPlaceholderAtOffset(offset) ?: return
                val start = placeholder.highlighter.startOffset
                val end = placeholder.highlighter.endOffset
                runUndoTransparentWriteAction {
                    editor.document.replaceString(start, end, placeholder.content)
                    editor.caretModel.moveToOffset(start + placeholder.content.length)
                }
                removePlaceholder(placeholder)
            }
        }
        mouseClickListener = clickListener
        editor.contentComponent.addMouseListener(clickListener)

        val motionListener = object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val editor = this@PromptTextField.editor as? EditorEx ?: return
                val offset = editor.logicalPositionToOffset(editor.xyToLogicalPosition(e.point))
                val inside = findPlaceholderAtOffset(offset) != null
                val component = editor.contentComponent
                component.cursor =
                    if (inside) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    else Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
                component.toolTipText = if (inside) "Click to edit" else null
            }
        }
        mouseMotionListener = motionListener
        editor.contentComponent.addMouseMotionListener(motionListener)
    }

    internal fun dismissContextLookup() {
        dismissSlashCommands()
        showSuggestionsJob?.cancel()
        stopLookupSearchLoading()
        searchState = SearchState()
        activeLookupGroup = null
        hideLookupIfShown()
    }

    internal fun removeContextToken(token: AtLookupToken) {
        val editor = editor ?: return
        if (AtLookupToken.from(editor) != token) return
        dismissContextLookup()
        runUndoTransparentWriteAction {
            editor.document.deleteString(token.startOffset, token.endOffset)
            editor.caretModel.moveToOffset(token.startOffset)
        }
    }

    fun clear() {
        runInEdt {
            text = ""
            clearPlaceholders()
        }
    }

    fun setTextAndFocus(text: String) {
        runInEdt {
            this.text = text
            requestFocusInWindow()
        }
    }

    private fun currentToken(editor: Editor): AtLookupToken? {
        if (isFieldDisposed || project.isDisposed || this.editor !== editor) return null
        return AtLookupToken.from(editor)
    }

    suspend fun showGroupLookup() {
        val lookupItems = withContext(Dispatchers.Default) {
            searchManager.getDefaultGroups().map { it.createLookupElement() }.toTypedArray()
        }

        withContext(Dispatchers.EDT) {
            editor?.let { editor ->
                if (currentToken(editor)?.searchText != "") return@withContext
                hideLookupIfShown()
                lookup = lookupManager.showGroupLookup(
                    editor = editor,
                    lookupElements = lookupItems,
                    onGroupSelected = { group ->
                        handleGroupSelected(group)
                    },

                    onCodeAnalyzeSelected = { codeAnalyzeAction ->
                        onLookupAdded(codeAnalyzeAction)
                    }
                )
                lookupMode = LookupDisplayMode.GROUPS
                lookupSearchText = null
            }
        }
    }

    private fun showGlobalSearchResults(
        results: List<LookupActionItem>,
        searchText: String,
        isCalculating: Boolean = false,
        generation: Long? = null,
        showEmptyStatus: Boolean = true
    ) {
        editor?.let { editor ->
            try {
                if (generation != null && generation != lookupSearchLoadingGeneration) {
                    return
                }
                val token = currentToken(editor) ?: return
                if (searchState.isInGroupLookupContext || token.searchText != searchText) return

                val existingLookup = lookup
                val canReuseGlobalLookup = lookupMode == LookupDisplayMode.GLOBAL_SEARCH &&
                        existingLookup != null &&
                        existingLookup.isShown &&
                        !existingLookup.isLookupDisposed

                val previousItems = getRelatedVisibleLookupItems(
                    LookupDisplayMode.GLOBAL_SEARCH,
                    searchText,
                    group = null
                )
                val lookupItems = toSearchLookupItems(
                    results,
                    searchText,
                    isCalculating,
                    previousItems,
                    showEmptyStatus
                )

                if (canReuseGlobalLookup) {
                    lookupSearchText = searchText
                    lookupManager.updateSearchResultsLookup(
                        existingLookup,
                        lookupItems,
                        searchText,
                        isCalculating,
                        globalSearchTextProvider,
                        matcherPrefix = token.prefix
                    )
                    searchManager.cacheSearchResults(searchText, results)
                    rememberVisibleLookupItems(
                        LookupDisplayMode.GLOBAL_SEARCH,
                        searchText,
                        group = null,
                        lookupItems
                    )
                    return
                }

                if (lookupItems.isEmpty() && existingLookup != null) {
                    return
                }

                run {
                    val previouslySelectedKey = existingLookup
                        ?.takeIf { it.isShown && !it.isLookupDisposed }
                        ?.let(lookupManager::getSelectedLookupItemKey)
                    hideLookupIfShown()
                    lookupSearchText = searchText
                    lookup = lookupManager.showSearchResultsLookup(
                        editor,
                        lookupItems,
                        searchText,
                        isCalculating,
                        globalSearchTextProvider,
                        lookupPrefix = token.prefix
                    )
                    lookupMode = LookupDisplayMode.GLOBAL_SEARCH
                    lookup?.let {
                        lookupManager.restoreSelectedLookupItem(
                            it,
                            previouslySelectedKey
                        )
                        addLookupCleanupListener(it)
                    }
                }

                searchManager.cacheSearchResults(searchText, results)
                rememberVisibleLookupItems(
                    LookupDisplayMode.GLOBAL_SEARCH,
                    searchText,
                    group = null,
                    lookupItems
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                logger.error("Error showing lookup", e)
            }
        }
    }

    private fun handleGroupSelected(group: LookupGroupItem) {
        activeLookupGroup = group
        searchManager.clearSearchResultsCache()
        clearVisibleLookupItems()
        searchState = searchState.copy(
            isInSearchContext = true,
            isInGroupLookupContext = true,
            lastSearchText = ""
        )
        showSuggestionsJob?.cancel()
        showSuggestionsJob = coroutineScope.launch {
            showGroupSuggestions(group)
        }
    }

    private suspend fun showGroupSuggestions(
        group: LookupGroupItem,
        searchText: String = ""
    ) {
        val suggestions = group.getLookupItems(searchText)
        if (suggestions.isEmpty()) {
            return
        }

        withContext(Dispatchers.EDT) {
            if (activeLookupGroup != group) return@withContext
            showSuggestionLookup(suggestions, searchText)
        }
    }

    private fun showSuggestionLookup(
        lookupItems: List<LookupItem>,
        searchText: String = ""
    ) {
        editor?.let { editor ->
            val token = currentToken(editor) ?: return
            val group = activeLookupGroup ?: return
            if (getEffectiveGroupSearchText(group, token.searchText) != searchText) return
            searchState = searchState.copy(isInGroupLookupContext = true)

            lookup = lookupManager.showSuggestionLookup(
                editor = editor,
                lookupItems = lookupItems,
                searchText = searchText,
                lookupPrefix = token.prefix,
            )
            lookupMode = LookupDisplayMode.GROUP_RESULTS
            lookupSearchText = null
            rememberVisibleLookupItems(
                LookupDisplayMode.GROUP_RESULTS,
                searchText,
                activeLookupGroup,
                lookupItems
            )

            lookup?.addLookupListener(object : LookupListener {
                override fun lookupCanceled(event: LookupEvent) {
                    searchState = searchState.copy(isInGroupLookupContext = false)
                    lookupMode = null
                    lookupSearchText = null
                    clearVisibleLookupItems()
                }

                override fun itemSelected(event: LookupEvent) {
                    searchState = searchState.copy(isInGroupLookupContext = false)
                    lookupMode = null
                    lookupSearchText = null
                    clearVisibleLookupItems()
                }
            })
        }
    }

    override fun createEditor(): EditorEx {
        val editorEx = super.createEditor()
        if (isFieldDisposed) {
            return editorEx
        }
        editorEx.settings.isUseSoftWraps = true
        editorEx.backgroundColor = service<EditorColorsManager>().globalScheme.defaultBackground
        installPromptInput(editorEx)
        setupDocumentListener(editorEx)
        adjustHeight(editorEx)
        return editorEx
    }

    override fun updateBorder(editor: EditorEx) {
        editor.setBorder(
            JBUI.Borders.empty(
                PromptTextFieldConstants.BORDER_PADDING,
                PromptTextFieldConstants.BORDER_SIDE_PADDING
            )
        )
    }

    override fun dispose() {
        isFieldDisposed = true
        submittedPrompts.clear()
        coroutineScope.cancel()
        hideLookupIfShown()
        dismissSlashCommands()
        commandExpansionJob?.cancel()
        stopLookupSearchLoading()
        lookupSearchLoadingJob?.cancel()
        clearPlaceholders()
        val ed = this.editor
        mouseClickListener?.let { l -> ed?.contentComponent?.removeMouseListener(l) }
        mouseMotionListener?.let { l -> ed?.contentComponent?.removeMouseMotionListener(l) }
    }

    fun insertPlaceholderFor(pastedText: String) {
        val editor = editor as? EditorEx ?: return
        if (pastedText.isEmpty()) return

        val singleAgentLink = featureType == FeatureType.AGENT && pastedText.length <= 1024 &&
            pastedText.startsWith("https://", ignoreCase = true) && pastedText.none { it.isWhitespace() }
        if (singleAgentLink || pastedText.length <= PromptTextFieldConstants.PASTE_PLACEHOLDER_MIN_LENGTH) {
            runUndoTransparentWriteAction { replaceSelectionOrInsert(editor, pastedText) }
            return
        }

        val placeholderLabel = " Pasted Content ${pastedText.length} chars "
        runUndoTransparentWriteAction {
            val (start, end) = replaceSelectionOrInsert(editor, placeholderLabel)
            addPastePlaceholder(editor, start, end, placeholderLabel, pastedText)
        }
    }

    private fun replaceSelectionOrInsert(editor: EditorEx, text: String): Pair<Int, Int> {
        val document = editor.document
        val caret = editor.caretModel
        val selectionModel = editor.selectionModel
        val start: Int
        if (selectionModel.hasSelection()) {
            val selectionStart = selectionModel.selectionStart
            val selectionEnd = selectionModel.selectionEnd
            document.replaceString(selectionStart, selectionEnd, text)
            selectionModel.removeSelection()
            start = selectionStart
        } else {
            start = caret.offset
            document.insertString(start, text)
        }
        val end = start + text.length
        caret.moveToOffset(end)
        return start to end
    }

    private fun addPastePlaceholder(
        editor: EditorEx,
        start: Int,
        end: Int,
        label: String,
        content: String
    ) {
        val attrs = TextAttributes().apply {
            backgroundColor = JBColor(0xF2F4F7, 0x2B2D30)
            effectType = EffectType.ROUNDED_BOX
            effectColor = JBColor(0xC4C9D0, 0x44484F)
        }
        val highlighter = editor.filteredDocumentMarkupModel.addRangeHighlighter(
            start,
            end,
            HighlighterLayer.ADDITIONAL_SYNTAX,
            attrs,
            HighlighterTargetArea.EXACT_RANGE
        )
        highlighter.isGreedyToLeft = false
        highlighter.isGreedyToRight = false
        placeholders.add(PastePlaceholder(highlighter, label, content))
    }

    private data class PastePlaceholder(
        val highlighter: RangeHighlighter,
        val label: String,
        var content: String
    )

    private val placeholders: MutableList<PastePlaceholder> = mutableListOf()

    fun getExpandedText(): String {
        val text = document.text
        if (placeholders.isEmpty()) return text
        val validPlaceholders =
            placeholders.filter { it.highlighter.isValid }.sortedBy { it.highlighter.startOffset }
        if (validPlaceholders.isEmpty()) return text
        val result = StringBuilder()
        var cursor = 0
        for (placeholder in validPlaceholders) {
            val start = placeholder.highlighter.startOffset
            val end = placeholder.highlighter.endOffset
            if (start < cursor || start > text.length || end > text.length) continue
            if (cursor < start) result.append(text, cursor, start)
            val span = text.substring(start, end)
            if (span == placeholder.label) result.append(placeholder.content) else result.append(
                span
            )
            cursor = end
        }
        if (cursor < text.length) result.append(text.substring(cursor))
        return result.toString()
    }

    private fun findPlaceholderAtOffset(offset: Int): PastePlaceholder? {
        return placeholders.firstOrNull { ph ->
            ph.highlighter.isValid && offset >= ph.highlighter.startOffset && offset < ph.highlighter.endOffset
        }
    }

    private fun findPlaceholdersIntersecting(start: Int, end: Int): List<PastePlaceholder> {
        return placeholders.filter { ph ->
            ph.highlighter.isValid && ph.highlighter.startOffset < end && ph.highlighter.endOffset > start
        }
    }

    private fun removePlaceholder(placeholder: PastePlaceholder) {
        if (placeholders.remove(placeholder)) placeholder.highlighter.dispose()
    }

    private fun clearPlaceholders() {
        placeholders.forEach { it.highlighter.dispose() }
        placeholders.clear()
    }

    fun handlePlaceholderDelete(isBackspace: Boolean): Boolean {
        val editor = editor as? EditorEx ?: return false
        val document = editor.document
        val caret = editor.caretModel
        val selectionModel = editor.selectionModel

        if (selectionModel.hasSelection()) {
            val selStart = selectionModel.selectionStart
            val selEnd = selectionModel.selectionEnd
            val intersecting = findPlaceholdersIntersecting(selStart, selEnd)
            if (intersecting.isNotEmpty()) {
                val newStart = minOf(selStart, intersecting.minOf { it.highlighter.startOffset })
                val newEnd = maxOf(selEnd, intersecting.maxOf { it.highlighter.endOffset })
                runUndoTransparentWriteAction {
                    document.deleteString(newStart, newEnd)
                    caret.moveToOffset(newStart)
                }
                intersecting.forEach(::removePlaceholder)
                selectionModel.removeSelection()
                return true
            }
            return false
        }

        val offset = caret.offset
        val target = if (isBackspace) (if (offset > 0) offset - 1 else offset) else offset
        val placeholder = findPlaceholderAtOffset(target) ?: return false
        val start = placeholder.highlighter.startOffset
        val end = placeholder.highlighter.endOffset
        runUndoTransparentWriteAction {
            document.deleteString(start, end)
            caret.moveToOffset(start)
        }
        removePlaceholder(placeholder)
        return true
    }

    private fun setupDocumentListener(editor: EditorEx) {
        if (isFieldDisposed) {
            return
        }

        try {
            editor.document.addDocumentListener(object : DocumentListener {
                override fun bulkUpdateStarting(document: Document) {
                    if (isFieldDisposed || editor.isDisposed) return
                    bulkRefreshJob?.cancel()
                    heightJob?.cancel()
                    showSuggestionsJob?.cancel()
                    stopLookupSearchLoading()
                }

                override fun bulkUpdateFinished(document: Document) {
                    if (isFieldDisposed || project.isDisposed || editor.isDisposed) return
                    val stamp = document.modificationStamp
                    bulkRefreshJob = coroutineScope.launch {
                        if (isFieldDisposed || project.isDisposed || editor.isDisposed ||
                            this@PromptTextField.editor !== editor || document.isInBulkUpdate ||
                            document.modificationStamp != stamp) return@launch
                        adjustHeight(editor)
                        onTextChanged(document.text)
                        dismissContextLookup()
                        if (slashMenu != null && SLASH_COMMAND.matches(document.text)) {
                            showSlashCommands(document.text)
                        } else {
                            handleTextChange(document.text, editor.caretModel.offset)
                        }
                    }
                }

                override fun documentChanged(event: DocumentEvent) {
                    if (isFieldDisposed || project.isDisposed || editor.isDisposed) return
                    historyIndex = -1
                    if (event.document.isInBulkUpdate) {
                        prunePlaceholders(event)
                        return
                    }
                    bulkRefreshJob?.cancel()
                    scheduleHeight(editor)
                    onTextChanged(event.document.text)
                    handleDocumentChange(event)
                }
            }, this)
        } catch (e: IncorrectOperationException) {
            if (!isFieldDisposed) {
                throw e
            }
            logger.debug("Skipping document listener registration for disposed PromptTextField", e)
        }
    }

    private fun handleDocumentChange(event: DocumentEvent) {
        prunePlaceholders(event)
        if (insertingProjectCommandDraft || recallingPrompt) return
        val text = event.document.text
        val caretOffset = event.offset + event.newLength

        if (slashMenu != null && SLASH_COMMAND.matches(text)) {
            showSlashCommands(text)
            return
        }
        dismissSlashCommands()
        when {
            isAtSymbolTyped(event) -> handleAtSymbolTyped()
            caretOffset < text.length && AtLookupToken.from(text, caretOffset) != null -> {
                // A replacement event may omit an unchanged suffix. Wait for the final caret.
                val document = event.document
                val stamp = document.modificationStamp
                showSuggestionsJob?.cancel()
                stopLookupSearchLoading()
                searchState = SearchState()
                showSuggestionsJob = coroutineScope.launch {
                    val active = editor ?: return@launch
                    if (active.document !== document || document.modificationStamp != stamp) return@launch
                    val token = currentToken(active)
                    if (token == null) dismissContextLookup()
                    else handleTextChange(document.text, token.endOffset)
                }
            }
            else -> handleTextChange(text, caretOffset)
        }
    }

    private fun projectCommands(): ProjectPromptCommands? =
        project.basePath?.let { root ->
            ProjectPromptCommands(Path.of(root)) { path -> ModelFileAccess.requireAllowed(path.toString()) }
        }

    private fun dismissSlashCommands() {
        slashLookupJob?.cancel()
        slashLookupJob = null
        slashEntries = null
        slashMenu?.dismiss()
    }

    private fun showSlashCommands(text: String) {
        val menu = slashMenu ?: return
        val chat = featureType == FeatureType.CHAT
        slashPrefix = text.drop(1)
        menu.showMatches(slashEntries, slashPrefix, chat)
        if (slashEntries != null || slashLookupJob?.isActive == true) return
        showSuggestionsJob?.cancel()
        hideLookupIfShown()
        slashLookupJob = coroutineScope.launch(Dispatchers.EDT) {
            val entries = withContext(Dispatchers.IO) {
                val catalog = projectCommands()
                val commands = catalog?.names("").orEmpty().mapIndexed { index, name ->
                    val command = if (index < 24) catalog?.load(name) as? ProjectPromptCommands.Command else null
                    SlashCommandMenu.Entry(name, parameters = command?.parameters.orEmpty())
                }
                val skills = if (chat) emptyList() else {
                    project.service<SkillDiscoveryService>().slashCommands("").map {
                        SlashCommandMenu.Entry(it.name, it.description.take(160), manualOnly = it.manualOnly)
                    }
                }
                if (chat) commands else (commands + skills).filterNot { it.name in setOf("review-pr", "re-review") } + listOf(
                    SlashCommandMenu.Entry("review-pr", "Review a Bitbucket PR by URL", builtIn = true),
                    SlashCommandMenu.Entry("re-review", "Check earlier findings against the current PR", builtIn = true)
                )
            }
            if (isFieldDisposed || project.isDisposed || !menu.isVisible) return@launch
            slashEntries = entries
            menu.showMatches(entries, slashPrefix, chat)
        }
    }

    private fun chooseSlashCommand(entry: SlashCommandMenu.Entry) {
        val activeEditor = editor ?: return
        if (isFieldDisposed || project.isDisposed || activeEditor.isDisposed || slashMenu?.isVisible != true) return
        val document = activeEditor.document
        val text = ee.carlrobert.codegpt.util.readNow { document.text }
        if (!SLASH_COMMAND.matches(text) || !entry.name.startsWith(text.drop(1), ignoreCase = true)) return
        dismissSlashCommands()
        if (entry.skillDescription == null || entry.manualOnly) {
            expandProjectCommand(activeEditor, entry.name, document.modificationStamp, entry.manualOnly)
        } else {
            val command = "/" + entry.name + " "
            runUndoTransparentWriteAction {
                document.replaceString(0, document.textLength, command)
                activeEditor.caretModel.moveToOffset(command.length)
            }
        }
    }

    private fun expandProjectCommand(activeEditor: Editor, name: String, stamp: Long, manualOnly: Boolean) {
        val document = activeEditor.document
        fun canReplace() = !project.isDisposed && !isFieldDisposed && !activeEditor.isDisposed &&
            ee.carlrobert.codegpt.util.readNow { document.modificationStamp == stamp }

        commandExpansionJob?.cancel()
        commandExpansionJob = coroutineScope.launch(Dispatchers.EDT) {
            val result = if (manualOnly) {
                val draft = ee.carlrobert.codegpt.agent.ProjectGuidance.manualDraft(project, name, ::canReplace)
                    ?: return@launch
                ProjectPromptCommands.Command(draft)
            } else withContext(Dispatchers.IO) {
                projectCommands()?.load(name) ?: ProjectPromptCommands.Failure.NO_PROJECT
            }
            if (!canReplace()) return@launch
            val command = when (result) {
                is ProjectPromptCommands.Command -> result
                is ProjectPromptCommands.Failure -> {
                    Messages.showWarningDialog(project, CodeGPTBundle.get(result.messageKey), "/$name")
                    return@launch
                }
            }
            if (!manualOnly && command.parameters.size > 8) {
                Messages.showWarningDialog(project, "Use at most eight named parameters.", "/$name")
                return@launch
            }
            val values = linkedMapOf<String, String>()
            if (!manualOnly) for (key in command.parameters) {
                if (!canReplace()) return@launch
                val label = CodeGPTBundle.get("ui.command.arguments", key)
                values[key] = Messages.showInputDialog(
                    project, label, "/$name", Messages.getQuestionIcon(), "", object : InputValidator {
                        override fun checkInput(inputString: String?) = inputString?.let(command::validArgument) == true
                        override fun canClose(inputString: String?) = checkInput(inputString)
                    }
                ) ?: return@launch
            }
            val draft = if (manualOnly) command.template else command.expandNamed(values) ?: run {
                Messages.showWarningDialog(project, "The draft exceeds 32 KiB. Use shorter values.", "/$name")
                return@launch
            }
            if (draft.isBlank()) {
                Messages.showWarningDialog(project, CodeGPTBundle.get("ui.command.emptyDraft"), "/$name")
                return@launch
            }
            if (canReplace()) runUndoTransparentWriteAction {
                insertingProjectCommandDraft = true
                try {
                    document.replaceString(0, document.textLength, draft)
                    activeEditor.caretModel.moveToOffset(draft.length)
                } finally {
                    insertingProjectCommandDraft = false
                }
            }
        }
    }

    private fun prunePlaceholders(event: DocumentEvent) {
        if (placeholders.isEmpty()) return

        val document = event.document
        val textLength = document.textLength
        val placeholdersToRemove = mutableListOf<PastePlaceholder>()
        for (placeholder in placeholders) {
            val highlighter = placeholder.highlighter
            if (!highlighter.isValid) {
                placeholdersToRemove.add(placeholder)
                continue
            }
            val start = highlighter.startOffset
            val end = highlighter.endOffset
            if (start < 0 || end > textLength || start >= end) {
                placeholdersToRemove.add(placeholder)
                continue
            }
            val span = try {
                document.charsSequence.subSequence(start, end).toString()
            } catch (_: Exception) {
                null
            }
            if (span == null || span != placeholder.label) {
                placeholdersToRemove.add(placeholder)
            }
        }
        placeholdersToRemove.forEach(::removePlaceholder)
    }

    private fun isAtSymbolTyped(event: DocumentEvent): Boolean {
        return PromptTextFieldConstants.AT_SYMBOL == event.newFragment.toString()
    }

    private fun handleAtSymbolTyped() {
        activeLookupGroup = null
        searchManager.clearSearchResultsCache()
        stopLookupSearchLoading()
        clearVisibleLookupItems()
        searchState = searchState.copy(
            isInSearchContext = true,
            lastSearchText = ""
        )

        showSuggestionsJob?.cancel()
        showSuggestionsJob = coroutineScope.launch {
            showGroupLookup()
        }
    }

    private fun handleTextChange(text: String, caretOffset: Int) {
        val searchText = searchManager.getSearchTextAfterAt(text, caretOffset)
        when {
            searchText != null && activeLookupGroup != null -> handleActiveGroupSearch(searchText)
            searchText != null && searchText.isEmpty() -> handleEmptySearch()
            !searchText.isNullOrEmpty() -> handleNonEmptySearch(searchText)
            searchText == null && !searchState.isInGroupLookupContext -> handleNoSearch()
        }
    }

    private fun handleActiveGroupSearch(searchText: String) {
        val group = activeLookupGroup ?: return
        if (!searchState.isInSearchContext ||
            !searchState.isInGroupLookupContext ||
            searchState.lastSearchText != searchText
        ) {
            searchState = searchState.copy(
                isInSearchContext = true,
                isInGroupLookupContext = true,
                lastSearchText = searchText
            )

            scheduleGroupLookupRefresh(group, searchText)
        }
    }

    private fun scheduleGroupLookupRefresh(
        group: LookupGroupItem,
        searchText: String
    ) {
        val effectiveSearchText = getEffectiveGroupSearchText(group, searchText)
        showSuggestionsJob?.cancel()
        val loadingGeneration = if (effectiveSearchText.isNotEmpty()) {
            beginLookupSearchLoading(
                LookupDisplayMode.GROUP_RESULTS,
                effectiveSearchText,
                group
            )
        } else {
            null
        }
        showSuggestionsJob = coroutineScope.launch {
            try {
                if (effectiveSearchText.isNotEmpty()) {
                    delay(PromptTextFieldConstants.SEARCH_DELAY_MS.milliseconds)
                }
                updateLookupWithGroupResults(group, effectiveSearchText, loadingGeneration)
            } finally {
                loadingGeneration?.let(::finishLookupSearchLoading)
            }
        }
    }

    private fun getEffectiveGroupSearchText(
        group: LookupGroupItem,
        searchText: String
    ): String {
        return if (
            group is DynamicLookupGroupItem &&
            searchText.length < group.minimumSearchTextLength
        ) {
            ""
        } else {
            searchText
        }
    }

    private fun handleEmptySearch() {
        if (!searchState.isInSearchContext || searchState.lastSearchText != "") {
            searchState = searchState.copy(
                isInSearchContext = true,
                lastSearchText = "",
                isInGroupLookupContext = false
            )

            showSuggestionsJob?.cancel()
            stopLookupSearchLoading()
            showSuggestionsJob = coroutineScope.launch {
                updateLookupWithGroups()
            }
        }
    }

    private fun handleNonEmptySearch(searchText: String) {
        if (!searchState.isInGroupLookupContext) {
            if (!searchManager.matchesAnyDefaultGroup(searchText)) {
                if (!searchState.isInSearchContext || searchState.lastSearchText != searchText) {
                    searchState = searchState.copy(
                        isInSearchContext = true,
                        lastSearchText = searchText,
                        isInGroupLookupContext = false
                    )

                    showSuggestionsJob?.cancel()
                    val loadingGeneration = beginLookupSearchLoading(
                        LookupDisplayMode.GLOBAL_SEARCH,
                        searchText
                    )
                    showSuggestionsJob = coroutineScope.launch {
                        try {
                            val optimisticResults =
                                searchManager.getOptimisticSearchResults(searchText)
                            withContext(Dispatchers.EDT) {
                                showGlobalSearchResults(
                                    optimisticResults,
                                    searchText,
                                    isCalculating = isLookupSearchLoadingVisible(loadingGeneration),
                                    generation = loadingGeneration,
                                    showEmptyStatus = false
                                )
                            }
                            updateLookupWithSearchResults(
                                searchText,
                                optimisticResults,
                                loadingGeneration
                            )
                        } finally {
                            finishLookupSearchLoading(loadingGeneration)
                        }
                    }
                }
            }
        }
    }

    private fun handleNoSearch() {
        if (searchState.isInSearchContext || lookup != null || showSuggestionsJob?.isActive == true) {
            searchState = SearchState()
            activeLookupGroup = null
            showSuggestionsJob?.cancel()
            searchManager.clearSearchResultsCache()
            stopLookupSearchLoading()
            hideLookupIfShown()
        }
    }

    private fun beginLookupSearchLoading(
        mode: LookupDisplayMode,
        searchText: String,
        group: LookupGroupItem? = null
    ): Long {
        lookupSearchLoadingGeneration += 1
        val generation = lookupSearchLoadingGeneration
        val pendingSearch = PendingLookupSearch(generation, mode, searchText, group)
        pendingLookupSearch = pendingSearch
        lookupSearchLoadingJob?.cancel()
        lookupSearchLoadingJob = coroutineScope.launch {
            delay(PromptTextFieldConstants.LOOKUP_LOADING_REVEAL_MS.milliseconds)
            if (!isCurrentLookupSearch(pendingSearch)) {
                return@launch
            }
            setLookupSearchLoading(true)
            refreshLookupLoadingState(pendingSearch, isCalculating = true)
        }
        return generation
    }

    private fun finishLookupSearchLoading(generation: Long) {
        if (!isFieldDisposed && !project.isDisposed && lookupSearchLoadingGeneration == generation) {
            lookupSearchLoadingJob?.cancel()
            lookupSearchLoadingJob = coroutineScope.launch {
                val shownAt = lookupSearchLoadingShownAt
                if (lookupSearchLoading && shownAt != null) {
                    val elapsedMs = System.currentTimeMillis() - shownAt
                    val remainingMs =
                        PromptTextFieldConstants.LOOKUP_LOADING_MIN_VISIBLE_MS - elapsedMs
                    if (remainingMs > 0) {
                        delay(remainingMs.milliseconds)
                    }
                }
                if (lookupSearchLoadingGeneration == generation) {
                    val completedSearch = pendingLookupSearch
                    pendingLookupSearch = null
                    setLookupSearchLoading(false)
                    completedSearch?.let {
                        refreshLookupLoadingState(it, isCalculating = false)
                    }
                }
            }
        }
    }

    private fun stopLookupSearchLoading() {
        lookupSearchLoadingGeneration += 1
        lookupSearchLoadingJob?.cancel()
        pendingLookupSearch = null
        setLookupSearchLoading(false)
    }

    private fun setLookupSearchLoading(loading: Boolean) {
        if (lookupSearchLoading == loading) {
            return
        }
        lookupSearchLoading = loading
        lookupSearchLoadingShownAt = if (loading) System.currentTimeMillis() else null
        runInEdt {
            if (!isFieldDisposed) {
                onLookupSearchLoadingChanged(loading)
            }
        }
    }

    private fun isLookupSearchLoadingVisible(generation: Long?): Boolean {
        return generation != null &&
                lookupSearchLoading &&
                lookupSearchLoadingGeneration == generation
    }

    private fun isCurrentLookupSearch(search: PendingLookupSearch): Boolean {
        if (isFieldDisposed || lookupSearchLoadingGeneration != search.generation) {
            return false
        }
        val editor = editor ?: return false
        val currentSearchText = currentToken(editor)?.searchText ?: return false

        return when (search.mode) {
            LookupDisplayMode.GLOBAL_SEARCH ->
                !searchState.isInGroupLookupContext && currentSearchText == search.searchText

            LookupDisplayMode.GROUP_RESULTS ->
                activeLookupGroup == search.group &&
                        search.group != null &&
                        getEffectiveGroupSearchText(search.group, currentSearchText) ==
                        search.searchText

            LookupDisplayMode.GROUPS -> false
        }
    }

    private fun refreshLookupLoadingState(
        search: PendingLookupSearch,
        isCalculating: Boolean
    ) {
        if (!isCurrentLookupSearch(search)) {
            return
        }
        when (search.mode) {
            LookupDisplayMode.GLOBAL_SEARCH -> {
                val cachedResults = if (isCalculating) {
                    emptyList()
                } else {
                    getRelatedVisibleLookupItems(
                        LookupDisplayMode.GLOBAL_SEARCH,
                        search.searchText,
                        group = null
                    ).filterIsInstance<LookupActionItem>()
                }
                showGlobalSearchResults(
                    cachedResults,
                    search.searchText,
                    isCalculating,
                    search.generation
                )
            }

            LookupDisplayMode.GROUP_RESULTS -> showGroupLookupLoadingState(search, isCalculating)
            LookupDisplayMode.GROUPS -> Unit
        }
    }

    private fun showGroupLookupLoadingState(
        search: PendingLookupSearch,
        isCalculating: Boolean
    ) {
        val group = search.group ?: return
        val editor = editor ?: return
        val token = currentToken(editor) ?: return
        val previousItems = getRelatedVisibleLookupItems(
            LookupDisplayMode.GROUP_RESULTS,
            search.searchText,
            group
        )
        val lookupItems = toLookupItemsWithLoading(
            previousItems,
            search.searchText,
            isCalculating
        )
        val existingLookup = lookup
        if (lookupMode == LookupDisplayMode.GROUP_RESULTS &&
            existingLookup != null &&
            existingLookup.isShown &&
            !existingLookup.isLookupDisposed
        ) {
            lookupManager.updateSuggestionLookup(
                existingLookup,
                lookupItems,
                search.searchText,
                isCalculating,
                matcherPrefix = token.prefix
            )
        } else {
            showSuggestionLookup(lookupItems, search.searchText)
        }
        rememberVisibleLookupItems(
            LookupDisplayMode.GROUP_RESULTS,
            search.searchText,
            group,
            lookupItems
        )
    }

    private fun getRelatedVisibleLookupItems(
        mode: LookupDisplayMode,
        searchText: String,
        group: LookupGroupItem?
    ): List<LookupItem> {
        val cachedSearchText = lastVisibleLookupItemsSearchText ?: return emptyList()
        if (lastVisibleLookupItemsMode != mode || lastVisibleLookupItemsGroup != group) {
            return emptyList()
        }
        if (!areRelatedLookupSearches(cachedSearchText, searchText)) {
            return emptyList()
        }
        return lastVisibleLookupItems
    }

    private fun rememberVisibleLookupItems(
        mode: LookupDisplayMode,
        searchText: String,
        group: LookupGroupItem?,
        lookupItems: List<LookupItem>
    ) {
        val reusableItems = lookupItems
            .filterNot { it is LoadingLookupItem || it is StatusLookupItem }
            .take(PromptTextFieldConstants.MAX_SEARCH_RESULTS)
        if (reusableItems.isEmpty()) {
            if (!lookupSearchLoading) {
                clearVisibleLookupItems()
            }
            return
        }
        lastVisibleLookupItems = reusableItems
        lastVisibleLookupItemsSearchText = searchText
        lastVisibleLookupItemsMode = mode
        lastVisibleLookupItemsGroup = group
    }

    private fun clearVisibleLookupItems() {
        lastVisibleLookupItems = emptyList()
        lastVisibleLookupItemsSearchText = null
        lastVisibleLookupItemsMode = null
        lastVisibleLookupItemsGroup = null
    }

    private fun areRelatedLookupSearches(
        previousSearchText: String,
        currentSearchText: String
    ): Boolean {
        return currentSearchText.startsWith(previousSearchText, ignoreCase = true) ||
                previousSearchText.startsWith(currentSearchText, ignoreCase = true)
    }

    private fun addLookupCleanupListener(lookup: LookupImpl) {
        lookup.addLookupListener(object : LookupListener {
            override fun lookupCanceled(event: LookupEvent) {
                if (this@PromptTextField.lookup !== lookup) return
                this@PromptTextField.lookup = null
                if (event.isCanceledExplicitly) {
                    showSuggestionsJob?.cancel()
                    stopLookupSearchLoading()
                    searchState = SearchState()
                }
                clearVisibleLookupItems()
                lookupMode = null
                lookupSearchText = null
            }

            override fun itemSelected(event: LookupEvent) {
                if (this@PromptTextField.lookup !== lookup) return
                this@PromptTextField.lookup = null
                clearVisibleLookupItems()
                lookupMode = null
                lookupSearchText = null
            }
        })
    }

    private fun hideLookupIfShown() {
        val previous = lookup
        lookup = null
        previous?.let { existingLookup ->
            if (!existingLookup.isLookupDisposed && existingLookup.isShown) {
                runInEdt { existingLookup.hide() }
            }
        }
        lookupMode = null
        lookupSearchText = null
        clearVisibleLookupItems()
    }

    private fun runGuardedLookupDocumentChange(
        documentChange: () -> Unit
    ) {
        val currentLookup = lookup
        if (currentLookup != null &&
            currentLookup.isShown &&
            !currentLookup.isLookupDisposed &&
            isCaretInsideAtLookupToken(currentLookup.editor)
        ) {
            currentLookup.performGuardedChange {
                documentChange()
            }
            return
        }

        documentChange()
    }

    private fun isCaretInsideAtLookupToken(editor: Editor): Boolean {
        return AtLookupToken.from(editor) != null
    }

    private suspend fun updateLookupWithGroups() {
        activeLookupGroup = null
        searchManager.clearSearchResultsCache()
        clearVisibleLookupItems()
        showGroupLookup()
    }

    private suspend fun updateLookupWithSearchResults(
        searchText: String,
        optimisticResults: List<LookupActionItem> = emptyList(),
        generation: Long? = null
    ) {
        delay(PromptTextFieldConstants.SEARCH_DELAY_MS.milliseconds)
        val instantResults = searchManager.performInstantSearch(searchText)
        val initialResults =
            searchManager.mergeResults(optimisticResults, instantResults, searchText)
        withContext(Dispatchers.EDT) {
            showGlobalSearchResults(
                initialResults,
                searchText,
                isCalculating = isLookupSearchLoadingVisible(generation),
                generation = generation,
                showEmptyStatus = false
            )
        }

        val symbolResults = searchManager.searchSymbols(searchText)
        val indexedResults = searchManager.mergeResults(initialResults, symbolResults, searchText)
        if (symbolResults.isNotEmpty()) {
            withContext(Dispatchers.EDT) {
                showGlobalSearchResults(indexedResults, searchText, true, generation, showEmptyStatus = false)
            }
        }
        val fileResults = searchManager.performFileSearch(searchText)
        val earlyResults = searchManager.mergeResults(fileResults, indexedResults, searchText)
        withContext(Dispatchers.EDT) {
            showGlobalSearchResults(
                earlyResults,
                searchText,
                isCalculating = isLookupSearchLoadingVisible(generation),
                generation = generation,
                showEmptyStatus = false
            )
        }

        val deferredHeavyResults = searchManager.performDeferredHeavySearch(searchText)
        val allResults =
            searchManager.mergeResults(earlyResults, deferredHeavyResults, searchText)
        withContext(Dispatchers.EDT) {
            showGlobalSearchResults(
                allResults,
                searchText,
                isCalculating = isLookupSearchLoadingVisible(generation),
                generation = generation
            )
        }
    }

    private suspend fun updateLookupWithGroupResults(
        group: LookupGroupItem,
        searchText: String,
        generation: Long? = null
    ) {
        val suggestions = group.getLookupItems(searchText)
        val previousItems = getRelatedVisibleLookupItems(
            LookupDisplayMode.GROUP_RESULTS,
            searchText,
            group
        )
        val lookupItems = toLookupItemsWithLoading(
            suggestions,
            searchText,
            isLookupSearchLoadingVisible(generation),
            previousItems
        )

        withContext(Dispatchers.EDT) {
            if (generation != null && generation != lookupSearchLoadingGeneration) {
                return@withContext
            }
            val editor = editor ?: return@withContext
            val token = currentToken(editor) ?: return@withContext
            val currentSearchText = token.searchText
            if (activeLookupGroup != group ||
                getEffectiveGroupSearchText(group, currentSearchText) != searchText
            ) {
                return@withContext
            }

            val existingLookup = lookup
            if (lookupMode == LookupDisplayMode.GROUP_RESULTS &&
                existingLookup != null &&
                existingLookup.isShown &&
                !existingLookup.isLookupDisposed
            ) {
                lookupManager.updateSuggestionLookup(
                    existingLookup,
                    lookupItems,
                    searchText,
                    isCalculating = isLookupSearchLoadingVisible(generation),
                    matcherPrefix = token.prefix
                )
                rememberVisibleLookupItems(
                    LookupDisplayMode.GROUP_RESULTS,
                    searchText,
                    group,
                    lookupItems
                )
                return@withContext
            }

            showSuggestionLookup(lookupItems, searchText)
        }
    }

    private fun scheduleHeight(editor: EditorEx) {
        if (heightJob?.isActive == true) return
        heightJob = coroutineScope.launch {
            if (this@PromptTextField.editor === editor) adjustHeight(editor)
        }
    }

    private fun adjustHeight(editor: EditorEx) {
        if (isFieldDisposed || project.isDisposed || editor.isDisposed || editor.document.isInBulkUpdate) return
        val length = editor.document.textLength
        val lines = if (length == 0) 1 else editor.offsetToVisualPosition(length).line + 1
        val padding = JBUI.scale(PromptTextFieldConstants.BORDER_PADDING * 2)
        val limit = PromptTextFieldConstants.MAX_VISIBLE_LINES
        val newHeight = editor.lineHeight * minOf(lines, limit) + padding
        if (!isPreferredSizeSet || preferredSize.height != newHeight) {
            preferredSize = Dimension(width, newHeight)
            parent?.revalidate()
        }
        editor.setVerticalScrollbarVisible(lines > limit)
    }

    companion object {
        private val SLASH_COMMAND = Regex("^/[A-Za-z0-9_-]*$")
        private val logger = thisLogger()
        private val PROMPT_FIELD_KEY: Key<PromptTextField> =
            Key.create("codegpt.promptTextField.instance")

        private var editorInputHandlersInstalled = false

        internal fun toSearchLookupItems(
            results: List<LookupActionItem>,
            searchText: String,
            isCalculating: Boolean,
            previousVisibleLookupItems: List<LookupItem> = emptyList(),
            showEmptyStatus: Boolean = true
        ): List<LookupItem> {
            return toLookupItemsWithLoading(
                results,
                searchText,
                isCalculating,
                previousVisibleLookupItems,
                showEmptyStatus
            )
        }

        internal fun toLookupItemsWithLoading(
            results: List<LookupItem>,
            searchText: String,
            isCalculating: Boolean,
            previousVisibleLookupItems: List<LookupItem> = emptyList(),
            showEmptyStatus: Boolean = true
        ): List<LookupItem> {
            val baseItems = when {
                results.isNotEmpty() -> results
                isCalculating -> previousVisibleLookupItems
                !showEmptyStatus -> emptyList()
                else -> listOf(
                    StatusLookupItem(
                        displayName = PromptTextFieldLookupManager.EMPTY_RESULTS_TEXT,
                        lookupString = searchText
                    )
                )
            }

            return if (isCalculating) {
                baseItems.filterNot { it is LoadingLookupItem || it is StatusLookupItem } +
                        LoadingLookupItem(searchText)
            } else {
                baseItems
            }
        }

        private fun installEditorInputHandlers() {
            if (editorInputHandlersInstalled) return
            synchronized(PromptTextField::class.java) {
                if (editorInputHandlersInstalled) return
                val manager = EditorActionManager.getInstance()
                installTypedHandler()
                installGuardedEditorActionHandler(manager, IdeActions.ACTION_EDITOR_BACKSPACE)
                installGuardedEditorActionHandler(manager, IdeActions.ACTION_EDITOR_DELETE)
                installPasteHandler(manager)
                editorInputHandlersInstalled = true
            }
        }

        private fun installTypedHandler() {
            val typedAction = TypedAction.getInstance()
            val existing = typedAction.rawHandler
            typedAction.setupRawHandler(object : TypedActionHandler {
                override fun execute(
                    editor: Editor,
                    charTyped: Char,
                    dataContext: DataContext
                ) {
                    val field = editor.document.getUserData(PROMPT_FIELD_KEY)
                    if (field == null) {
                        existing.execute(editor, charTyped, dataContext)
                        return
                    }

                    field.runGuardedLookupDocumentChange {
                        existing.execute(editor, charTyped, dataContext)
                    }
                }
            })
        }

        private fun installGuardedEditorActionHandler(
            manager: EditorActionManager,
            actionId: String,
        ) {
            val existing = manager.getActionHandler(actionId)
            manager.setActionHandler(
                actionId,
                object : EditorActionHandler() {
                    override fun doExecute(
                        editor: Editor,
                        caret: Caret?,
                        dataContext: DataContext
                    ) {
                        val field = editor.document.getUserData(PROMPT_FIELD_KEY)
                        if (field == null) {
                            existing.execute(editor, caret, dataContext)
                            return
                        }

                        field.runGuardedLookupDocumentChange {
                            existing.execute(editor, caret, dataContext)
                        }
                    }
                })
        }

        private fun installPasteHandler(manager: EditorActionManager) {
            val existing = manager.getActionHandler(IdeActions.ACTION_EDITOR_PASTE)
            manager.setActionHandler(
                IdeActions.ACTION_EDITOR_PASTE,
                object : EditorActionHandler() {
                    override fun doExecute(
                        editor: Editor,
                        caret: Caret?,
                        dataContext: DataContext
                    ) {
                        val field = editor.document.getUserData(PROMPT_FIELD_KEY)
                        if (field != null) {
                            if (field.pasteImage(CopyPasteManager.getInstance().contents)) return
                            val pasted = try {
                                CopyPasteManager.getInstance()
                                    .getContents(DataFlavor.stringFlavor) as? String
                            } catch (_: Exception) {
                                null
                            }
                            if (!pasted.isNullOrEmpty()) {
                                field.runGuardedLookupDocumentChange {
                                    field.insertPlaceholderFor(pasted)
                                }
                                return
                            }
                        }

                        existing.execute(editor, caret, dataContext)
                    }
                })
        }
    }
}
