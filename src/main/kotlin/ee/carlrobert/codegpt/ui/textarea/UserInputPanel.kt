// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.textarea

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.invokeLater
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.application.runUndoTransparentWriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.SelectionModel
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.observable.properties.AtomicBooleanProperty
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.IconUtil
import com.intellij.util.ui.AsyncProcessIcon
import com.intellij.util.ui.JBUI
import ai.koog.prompt.llm.LLMCapability
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.ui.RequestProgressLabel
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.agent.PromptEnhancer
import ee.carlrobert.codegpt.agent.NextPrompt
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.integrations.reviewIntegrationLinks
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.configuration.ChatMode
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.models.SessionModelChoice
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.toolwindow.chat.ui.textarea.ModelComboBoxAction
import ee.carlrobert.codegpt.toolwindow.chat.ui.textarea.TotalTokensPanel
import ee.carlrobert.codegpt.ui.IconActionButton
import ee.carlrobert.codegpt.ui.OverlayUtil
import ee.carlrobert.codegpt.ui.WrapLayout
import ee.carlrobert.codegpt.ui.components.BadgeChip
import ee.carlrobert.codegpt.ui.components.InlineEditChips
import ee.carlrobert.codegpt.ui.components.TokenUsageCounterPanel
import ee.carlrobert.codegpt.ui.dnd.FileDragAndDrop
import ee.carlrobert.codegpt.ui.textarea.header.UserInputHeaderPanel
import ee.carlrobert.codegpt.ui.textarea.header.tag.*
import ee.carlrobert.codegpt.ui.textarea.lookup.LookupActionItem
import ee.carlrobert.codegpt.util.EditorUtil
import ee.carlrobert.codegpt.util.coroutines.DisposableCoroutineScope
import ee.carlrobert.codegpt.util.coroutines.EdtDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Area
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import java.util.*
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

class UserInputPanel @JvmOverloads constructor(
    private val project: Project,
    private val totalTokensPanel: TotalTokensPanel,
    private val parentDisposable: Disposable,
    private val featureType: FeatureType,
    val tagManager: TagManager,
    private val onSubmit: (String) -> Unit,
    private val onStop: () -> Unit,
    withRemovableSelectedEditorTag: Boolean = true,
    private val onAcceptAll: (() -> Unit)? = null,
    private val onRejectAll: (() -> Unit)? = null,
    onApply: (() -> Unit)? = null,
    getMarkdownContent: (() -> String)? = null,
    private val agentTokenCounterPanel: JComponent? = null,
    private val agentTokenCounterVisibilityProvider: (() -> Boolean)? = null,
    private val sessionIdProvider: (() -> String?)? = null,
    private val conversationIdProvider: (() -> UUID?)? = null,
    private val onStartSessionTimeline: (() -> Unit)? = null,
    private val modelSelectorComponentFactory: ((UserInputPanel) -> JComponent)? = null,
    private val secondaryFooterComponentFactory: ((UserInputPanel) -> JComponent)? = null,
    private val secondaryFooterComponentVisibilityProvider: (() -> Boolean)? = null,
    private val promptEnhancerVisibilityProvider: (() -> Boolean)? = null,
    private val sessionTimelineVisibilityProvider: (() -> Boolean)? = null,
    private val pinnedContextPreviewProvider: (suspend () -> String)? = null,
    private val modelSelectionIdProvider: (() -> String?)? = null,
) : BorderLayoutPanel() {

    companion object {
        private const val CORNER_RADIUS = 16
    }

    private val quickQuestionCheckbox =
        JBCheckBox(CodeGPTBundle.get("userInput.quickQuestion"), true).apply {
            isOpaque = false
        }
    private val editModeCheckbox = JBCheckBox("Edit mode", false).apply {
        isOpaque = false
        border = JBUI.Borders.emptyLeft(6)
        addActionListener { setChatMode(if (isSelected) ChatMode.EDIT else ChatMode.ASK) }
    }
    private var chatMode: ChatMode = ChatMode.ASK
    private val chatModelChoice = if (featureType == FeatureType.CHAT) SessionModelChoice() else null
    private val disposableCoroutineScope = DisposableCoroutineScope()
    private val attachmentsEnabled = featureType == FeatureType.AGENT || featureType == FeatureType.CHAT
    private var pendingImage: ee.carlrobert.codegpt.completions.ImageDetails? = null
    private var imageTarget: Pair<String,String>? = null
    private var loadingImage = false
    private var excerpt = ""
    private val imageChip = javax.swing.JButton().apply {
        toolTipText = "Remove image"
        isVisible = false
        addActionListener { clearImage() }
    }
    private val siteChip = javax.swing.JButton("Remove site excerpt").apply {
        isVisible = false
        addActionListener { excerpt = ""; isVisible = false }
    }

    fun submittedImage() = pendingImage

    private fun clearImage() {
        imageChip.isVisible = false
        imageChip.icon = null
        pendingImage = null
        imageTarget = null
    }

    private fun visionTarget() = ModelSettings.getInstance().getTabModelSelection(featureType, getTabModelSelectionId())
        ?.takeIf { it.llmModel.supports(LLMCapability.Vision.Image) }?.let { it.selectionId to it.modelId }

    private fun loadImage(read: () -> ee.carlrobert.codegpt.completions.ImageDetails) {
        if (loadingImage || pendingImage != null) {
            OverlayUtil.showNotification("One image per prompt. Remove the current image first.", NotificationType.WARNING)
            return
        }
        val target = visionTarget()
        if (target == null) {
            OverlayUtil.showNotification("Image input is off. Select an approved vision model and enable image input in Connections.", NotificationType.WARNING)
            return
        }
        loadingImage = true
        disposableCoroutineScope.launch(EdtDispatchers.Current) {
            try {
                val (image, icon) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val result = read()
                    val preview = javax.swing.ImageIcon(result.data).image
                    result to javax.swing.ImageIcon(preview.getScaledInstance(34, 26, java.awt.Image.SCALE_SMOOTH))
                }
                if (project.isDisposed) return@launch
                pendingImage = image
                imageTarget = target
                imageChip.icon = icon
                imageChip.isVisible = true
                imageChip.text = "Remove"
            } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
            catch (_: Exception) {
                OverlayUtil.showNotification("Use a local PNG or JPEG up to 6 MiB, 4096 px per side, 6 MP and 4 MiB encoded.", NotificationType.WARNING)
            } finally { loadingImage = false }
        }
    }

    private fun chooseImage() {
        val descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptor(true,false,false,false,false,false)
            .withFileFilter { it.extension?.lowercase() in setOf("png","jpg","jpeg") }
        com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor,project,null) { file ->
            loadImage { require(file.isInLocalFileSystem); ComposerImage.file(file.toNioPath()) }
        }
    }

    private fun attachmentButton(title: String, icon: javax.swing.Icon, action: () -> Unit) =
        IconActionButton(object : AnAction(title,title,icon) {
            override fun actionPerformed(e: AnActionEvent) = action()
        }, "PROMPT_ATTACHMENT").apply { toolTipText = title }

    private val promptTextField =
        PromptTextField(
            project = project,
            tagManager = tagManager,
            onTextChanged = ::updateUserTokens,
            onBackSpace = ::handleBackSpace,
            onLookupAdded = ::handleLookupAdded,
            onLookupSearchLoadingChanged = ::setLookupSearchVisible,
            onSubmit = ::handleSubmit,
            onFilesDropped = { files ->
                val images = files.filter { it.extension?.lowercase() in setOf("png","jpg","jpeg") }
                if (attachmentsEnabled && images.isNotEmpty()) {
                    if (images.size == 1) loadImage {
                        val file = images.single()
                        require(file.isInLocalFileSystem)
                        ComposerImage.file(file.toNioPath())
                    } else OverlayUtil.showNotification("Drop one image at a time.", NotificationType.WARNING)
                    includeFiles((files - images.toSet()).toMutableList())
                } else includeFiles(files.toMutableList())
            },
            featureType = featureType,
        )
    private val contextPreviewButton = if (featureType == FeatureType.AGENT || featureType == FeatureType.CHAT) {
        IconActionButton(object : AnAction(
            CodeGPTBundle.get("ui.context.preview"),
            CodeGPTBundle.get("ui.context.previewScope"),
            AllIcons.Actions.Show
        ) {
            override fun actionPerformed(e: AnActionEvent) = showContextPreview()
        }, "REVIEW_CONTEXT").apply {
            toolTipText = CodeGPTBundle.get("ui.context.preview")
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
    } else null

    private val userInputHeaderPanel =
        UserInputHeaderPanel(
            project,
            tagManager,
            totalTokensPanel,
            promptTextField,
            withRemovableSelectedEditorTag,
            onApply,
            getMarkdownContent,
            featureType,
            contextPreviewButton,
            if (featureType == FeatureType.CHAT || featureType == FeatureType.AGENT) ::selectJavaSymbol else null,
            ::schedulePreferredSizeUpdate
        )

    private var footerPanelRef: JPanel? = null
    private var modelSelectorComponentRef: JComponent? = null
    private var secondaryFooterComponentRef: JComponent? = null
    private var secondaryFooterSeparatorRef: JComponent? = null
    private val tokenUsageCounterPanel = agentTokenCounterPanel as? TokenUsageCounterPanel

    private val applyChip =
        onApply?.let { BadgeChip(CodeGPTBundle.get("shared.apply"), InlineEditChips.GREEN, it) }
            ?.apply {
                isVisible = false
            }
    private val acceptChip =
        InlineEditChips.acceptAll { onAcceptAll?.invoke() }.apply { isVisible = false }
    private val rejectChip =
        InlineEditChips.rejectAll { onRejectAll?.invoke() }.apply { isVisible = false }
    private var inlineEditControls: List<JComponent> = listOf(acceptChip, rejectChip)

    private val lookupSearchIcon = AsyncProcessIcon("lookup-search").apply {
        isVisible = false
        toolTipText = "Searching..."
    }
    private val lookupSearchPanel =
        JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            add(lookupSearchIcon)
            val iconSize = lookupSearchIcon.preferredSize
            minimumSize = iconSize
            preferredSize = iconSize
            maximumSize = iconSize
            toolTipText = "Searching..."
            isVisible = true
        }
    private val thinkingIcon = AsyncProcessIcon("inline-edit-thinking").apply { isVisible = false }
    private val thinkingLabel = RequestProgressLabel().apply {
        foreground = service<EditorColorsManager>().globalScheme.defaultForeground
    }
    private val thinkingPanel =
        JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            isOpaque = false
            add(thinkingIcon)
            add(thinkingLabel)
            isVisible = false
        }

    private val submitButton = IconActionButton(
        object : AnAction(
            CodeGPTBundle.get("smartTextPane.submitButton.title"),
            CodeGPTBundle.get("smartTextPane.submitButton.description"),
            ee.carlrobert.codegpt.ui.PilotIcon.SEND
        ) {
            override fun actionPerformed(e: AnActionEvent) {
                handleSubmit(promptTextField.getExpandedText())
            }
        },
        "SUBMIT"
    ).apply {
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }
    private val stopButton = IconActionButton(
        object : AnAction(
            CodeGPTBundle.get("smartTextPane.stopButton.title"),
            CodeGPTBundle.get("smartTextPane.stopButton.description"),
            ee.carlrobert.codegpt.ui.PilotIcon.STOP
        ) {
            override fun actionPerformed(e: AnActionEvent) {
                onStop()
            }
        },
        "STOP"
    ).apply {
        isVisible = false
        isEnabled = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }
    private val promptEnhancer = if (featureType == FeatureType.AGENT) {
        PromptEnhancer(project)
    } else {
        null
    }
    private val promptEnhancerButton = if (featureType == FeatureType.AGENT) {
        IconActionButton(
            object : AnAction(
                CodeGPTBundle.get("smartTextPane.promptEnhancer.title"),
                CodeGPTBundle.get("smartTextPane.promptEnhancer.description"),
                IconUtil.scale(Icons.Sparkle, null, 0.85f)
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    handlePromptEnhancer()
                }
            },
            "PROMPT_ENHANCER"
        ).apply {
            isEnabled = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
    } else {
        null
    }
    internal var suggestionHistory: (() -> List<NextPrompt.Turn>)? = null
    private var suggestionJob: kotlinx.coroutines.Job? = null
    private val suggestButton = if (featureType == FeatureType.AGENT || featureType == FeatureType.CHAT) {
        IconActionButton(object : AnAction(
            CodeGPTBundle.get("smartTextPane.suggest.title"),
            CodeGPTBundle.get("smartTextPane.suggest.description"),
            AllIcons.Actions.IntentionBulb
        ) {
            override fun actionPerformed(e: AnActionEvent) = suggestNextPrompt()
        }, "SUGGEST_NEXT_PROMPT").apply {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            isVisible = false
        }
    } else null

    fun bindChatSuggestions(conversation: Conversation) {
        suggestionHistory = { NextPrompt.history(conversation) }
        suggestButton?.isVisible = true
    }

    internal fun bindAgentSuggestions(history: () -> List<NextPrompt.Turn>) {
        suggestionHistory = history
        suggestButton?.isVisible = true
    }

    private val sessionTimelineButton = if (featureType == FeatureType.AGENT) {
        IconActionButton(
            object : AnAction(
                "Timeline",
                "Choose a timeline point from this session",
                AllIcons.Vcs.History
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    onStartSessionTimeline?.invoke()
                }
            },
            "SESSION_TIMELINE"
        ).apply {
            isVisible = onStartSessionTimeline != null
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
    } else {
        null
    }
    private val sessionTimelineSeparator = if (featureType == FeatureType.AGENT) {
        createActionSeparator()
    } else {
        null
    }
    private val imageActionSupported = AtomicBooleanProperty(isImageActionSupported())

    private var separatorRef: JPanel? = null
    private var isPromptEnhancing: Boolean = false

    val text: String
        get() = promptTextField.text

    fun isQuickQuestionEnabled(): Boolean = quickQuestionCheckbox.isSelected
    fun getChatMode(): ChatMode = chatMode
    fun setChatMode(mode: ChatMode) {
        chatMode = mode
        editModeCheckbox.isSelected = mode == ChatMode.EDIT
    }

    init {
        setupDisposables(parentDisposable)
        setupLayout(featureType)
        if (featureType == FeatureType.CHAT) {
            setChatMode(
                if (ConfigurationSettings.getState().chatCompletionSettings.chatEditModeByDefault) {
                    ChatMode.EDIT
                } else {
                    ChatMode.ASK
                }
            )
        }
        bindTokenCounterToInputTokens()
        addSelectedEditorContent()
        if (featureType == FeatureType.INLINE_EDIT) {
            setupTextChangeListener()
        }
        FileDragAndDrop.install(project, this) { files ->
            includeFiles(files.toMutableList())
        }
    }

    private fun setupDisposables(parentDisposable: Disposable) {
        Disposer.register(parentDisposable, disposableCoroutineScope)
        if (attachmentsEnabled) {
            promptTextField.onImage = { image -> loadImage { ComposerImage.clipboard(image) } }
            Disposer.register(parentDisposable) { clearImage(); excerpt = "" }
        }
        Disposer.register(parentDisposable, promptTextField)
    }

    private fun setupLayout(featureType: FeatureType) {
        background = JBColor.lazy { service<EditorColorsManager>().globalScheme.defaultBackground }
        isFocusable = true
        cursor = Cursor.getDefaultCursor()

        val menu = promptTextField.slashMenu
        if (menu == null) {
            addToTop(userInputHeaderPanel)
        } else {
            addToTop(BorderLayoutPanel().apply {
                isOpaque = false
                addToTop(menu)
                addToCenter(userInputHeaderPanel)
            })
            menu.addPropertyChangeListener("preferredSize") { schedulePreferredSizeUpdate() }
        }
        addToCenter(promptTextField)
        addToBottom(createToolbarSeparator().also { separatorRef = it })
        addToBottom(createFooterPanel(featureType).also { footerPanelRef = it })

        promptTextField.addPropertyChangeListener("preferredSize") { _ ->
            schedulePreferredSizeUpdate()
        }

        schedulePreferredSizeUpdate()

        if (featureType == FeatureType.INLINE_EDIT) {
            invokeLater { updatePreferredSizeFromChildren() }
            minimumSize = Dimension(JBUI.scale(600), JBUI.scale(80))

            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent?) {
                    promptTextField.requestFocusInWindow()
                }
            })
        }
    }

    private fun setupTextChangeListener() {
        userInputHeaderPanel.addPropertyChangeListener("preferredSize") { _ ->
            schedulePreferredSizeUpdate()
        }
        footerPanelRef?.addPropertyChangeListener("preferredSize") { _ ->
            schedulePreferredSizeUpdate()
        }
    }

    private fun schedulePreferredSizeUpdate() {
        invokeLater {
            if (disposableCoroutineScope.isActive) {
                updatePreferredSizeFromChildren()
            }
        }
    }

    private fun bindTokenCounterToInputTokens() {
        val tokenCounter = tokenUsageCounterPanel ?: return
        totalTokensPanel.addTotalTokensListener { total ->
            tokenCounter.updateFromTotalTokens(total.toLong())
        }
    }

    private fun addSelectedEditorContent() {
        runInEdt {
            EditorUtil.getSelectedEditor(project)?.let { editor ->
                if (EditorUtil.hasSelection(editor)) {
                    editor.virtualFile?.let { virtualFile ->
                        addTag(EditorSelectionTagDetails(virtualFile, editor.selectionModel))
                    }
                }
            }
        }
    }

    fun getSelectedTags(): List<TagDetails> {
        return userInputHeaderPanel.getSelectedTags()
    }

    fun getConversationId(): UUID? = conversationIdProvider?.invoke()

    fun setSubmitEnabled(enabled: Boolean) {
        submitButton.isEnabled = enabled
    }

    internal fun isStopActive() = stopButton.isEnabled

    fun submitEditedPrompt(text: String) {
        setTextAndFocus(text)
        handleSubmit(text)
    }

    internal fun hasAttachments() = pendingImage != null || loadingImage || excerpt.isNotEmpty()

    fun hasDraftOrRun() = stopButton.isEnabled || hasAttachments() || currentPromptText().isNotBlank()

    fun setStopEnabled(enabled: Boolean) {
        if (enabled) cancelSuggestions()
        suggestButton?.isEnabled = !enabled
        stopButton.isEnabled = enabled
        stopButton.isVisible = enabled
    }

    fun addSelection(editorFile: VirtualFile, selectionModel: SelectionModel) {
        addTag(SelectionTagDetails(editorFile, selectionModel))
        promptTextField.requestFocusInWindow()
        selectionModel.removeSelection()
    }

    fun addCommitReferences(gitCommits: List<GitCommitTagDetails>) {
        runInEdt {
            setCommitPromptIfEmpty(gitCommits)
            addCommitTags(gitCommits)
            focusOnPromptEnd()
        }
    }

    private fun setCommitPromptIfEmpty(gitCommits: List<GitCommitTagDetails>) {
        if (promptTextField.text.isEmpty()) {
            promptTextField.text = buildCommitPrompt(gitCommits)
        }
    }

    private fun buildCommitPrompt(gitCommits: List<GitCommitTagDetails>): String {
        return if (gitCommits.size == 1) {
            "Explain the commit `${gitCommits[0].commitHash.take(7)}`"
        } else {
            "Explain the commits ${
                gitCommits.joinToString(", ") { "`${it.commitHash.take(7)}`" }
            }"
        }
    }

    private fun addCommitTags(gitCommits: List<GitCommitTagDetails>) {
        gitCommits.forEach { addTag(it) }
    }

    private fun focusOnPromptEnd() {
        promptTextField.requestFocusInWindow()
        promptTextField.editor?.caretModel?.moveToOffset(promptTextField.text.length)
    }

    fun addTag(tagDetails: TagDetails) {
        addContextTag(tagDetails)
        removeTrailingAtSymbol()
    }

    fun addContextTag(tagDetails: TagDetails) {
        userInputHeaderPanel.addTag(tagDetails)
    }

    private fun removeTrailingAtSymbol() {
        val text = promptTextField.text
        if (text.endsWith('@')) {
            promptTextField.text = text.dropLast(1)
        }
    }

    fun includeFiles(referencedFiles: MutableList<VirtualFile>) {
        val settingsService = project.service<ProxyAISettingsService>()
        referencedFiles.forEach { vf ->
            if (!settingsService.isVirtualFileVisible(vf)) {
                return@forEach
            }
            if (vf.isDirectory) {
                userInputHeaderPanel.addTag(FolderTagDetails(vf))
            } else {
                userInputHeaderPanel.addTag(FileTagDetails(vf))
            }
        }
    }

    override fun requestFocus() {
        invokeLater {
            promptTextField.requestFocusInWindow()
        }
    }

    override fun requestFocusInWindow(): Boolean {
        return promptTextField.requestFocusInWindow()
    }

    fun setTextAndFocus(text: String) {
        promptTextField.setTextAndFocus(text)
    }

    internal var rememberSubmissions = true

    fun rememberPrompt(text: String) = promptTextField.rememberPrompt(text)

    internal fun currentPromptText(): String = promptTextField.getExpandedText()

    internal fun quotePrompt(prompt: String) {
        val quote = prompt.lineSequence().joinToString("\n") { "> $it" }
        setTextAndFocus("$quote\n\n" + currentPromptText())
    }

    internal fun attachIntegrationReference(reference: String) = appendDraftReference(reference)

    internal fun appendDraftReference(reference: String) {
        if (project.isDisposed || !disposableCoroutineScope.isActive) return
        val text = "\n\n$reference\n"
        val editor = promptTextField.editor
        if (editor == null) {
            val document = promptTextField.document
            runUndoTransparentWriteAction { document.insertString(document.textLength, text) }
        } else {
            editor.selectionModel.removeSelection()
            editor.caretModel.moveToOffset(editor.document.textLength)
            promptTextField.insertPlaceholderFor(text)
        }
        requestFocus()
    }

    fun clearText() {
        promptTextField.clear()
    }

    override fun isFocusable(): Boolean = true

    fun getPreferredFocusedComponent(): JComponent = promptTextField

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            setupGraphics(g2)
            drawRoundedBackground(g2)
            super.paintComponent(g2)
        } finally {
            g2.dispose()
        }
    }

    private fun setupGraphics(g2: Graphics2D) {
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    }

    private fun drawRoundedBackground(g2: Graphics2D) {
        val area = createRoundedArea()
        g2.clip = area
        g2.color = background
        g2.fill(area)
    }

    private fun createRoundedArea(): Area {
        val bounds = Rectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat())
        val roundedRect = RoundRectangle2D.Float(
            0f, 0f, width.toFloat(), height.toFloat(),
            CORNER_RADIUS.toFloat(), CORNER_RADIUS.toFloat()
        )
        val area = Area(bounds)
        area.intersect(Area(roundedRect))
        return area
    }

    override fun paintBorder(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            setupGraphics(g2)
            drawRoundedBorder(g2)
        } finally {
            g2.dispose()
        }
    }

    private fun drawRoundedBorder(g2: Graphics2D) {
        g2.color = JBUI.CurrentTheme.Focus.defaultButtonColor()
        if (promptTextField.isFocusOwner || dragActive) {
            g2.stroke = BasicStroke(1.5F)
        }
        g2.drawRoundRect(0, 0, width - 1, height - 1, CORNER_RADIUS, CORNER_RADIUS)
    }

    private var dragActive: Boolean = false

    fun setDragActive(active: Boolean) {
        dragActive = active
        repaint()
    }

    override fun getInsets(): Insets = JBUI.insets(4)

    private fun selectJavaSymbol() {
        val lookupToken = promptTextField.editor?.let { AtLookupToken.from(it) }
        promptTextField.dismissContextLookup()
        val dialog = JavaSymbolPickerDialog(project, lookupToken?.searchText.orEmpty())
        if (!dialog.showAndGet()) return
        val selected = dialog.selectedSymbol ?: return
        lookupToken?.let(promptTextField::removeContextToken)
        selected.execute(project, this)
        dialog.attachSelectedFiles(project, this)
    }

    private fun showContextPreview() {
        val text = currentPromptText()
        val tags = getSelectedTags()
        val link = contextPreviewButton ?: return
        link.isEnabled = false
        disposableCoroutineScope.launch {
            try {
                val pinned = pinnedContextPreviewProvider?.invoke().orEmpty()
                val content = previewContextFor(text, tags, pinned)
                if (project.isDisposed || text != currentPromptText() || tags != getSelectedTags()) return@launch
                val selection = tags.map { tag -> JBCheckBox(tag.name, true) }
                val ranges = tags.map { if (it is FileTagDetails) javax.swing.JTextField(10) else null }
                val list = JPanel().apply {
                    layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
                    selection.forEachIndexed { index, box ->
                        val range = ranges[index]
                        if (range == null) add(box) else add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT)).apply {
                            add(box)
                            add(JLabel("Lines (e.g. 10-30)"))
                            add(range)
                        })
                    }
                }
                val display = com.intellij.ui.components.JBTextArea(
                    content,
                    16, 65
                ).apply {
                    isEditable = false
                    lineWrap = true
                    wrapStyleWord = true
                    caretPosition = 0
                }
                val dialog = object : com.intellij.openapi.ui.DialogWrapper(project) {
                    init {
                        title = CodeGPTBundle.get("ui.context.previewTitle")
                        setOKButtonText(CodeGPTBundle.get("ui.context.applySelection"))
                        init()
                    }

                    fun enableApply(value: Boolean) { isOKActionEnabled = value }
                    override fun createCenterPanel(): JComponent = BorderLayoutPanel()
                        .addToTop(JLabel(CodeGPTBundle.get("ui.context.previewScope")))
                        .addToCenter(com.intellij.ui.components.JBScrollPane(display))
                        .addToBottom(com.intellij.ui.components.JBScrollPane(list).apply {
                            preferredSize = JBUI.size(500, minOf(100, maxOf(25, selection.size * 24)))
                        })
                }
                var refresh: kotlinx.coroutines.Job? = null
                var approved = tags
                fun reload() {
                    refresh?.cancel()
                    dialog.enableApply(false)
                    val requested = ranges.map { it?.text?.trim().orEmpty() }
                    val enabled = selection.map { it.isSelected }
                    refresh = CoroutineScope(disposableCoroutineScope.coroutineContext + EdtDispatchers.Current).launch {
                        try {
                            kotlinx.coroutines.delay(160)
                            val chosen = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                tags.mapIndexedNotNull { i, tag ->
                                    if (!enabled[i]) return@mapIndexedNotNull null
                                    val value = requested[i]
                                    if (value.isEmpty()) return@mapIndexedNotNull tag
                                    val span = value.split('-', limit = 2)
                                    explicitLines(project, (tag as FileTagDetails).virtualFile,
                                        span.first().toInt()..span.last().toInt())
                                }
                            }
                            val preview = previewContextFor(text, chosen, pinned)
                            if (!isActive) return@launch
                            display.text = preview
                            display.caretPosition = 0
                            approved = chosen
                            dialog.enableApply(true)
                        } catch (canceled: kotlinx.coroutines.CancellationException) {
                            throw canceled
                        } catch (_: Exception) {
                            display.text = "Check the file and range. Use 1-500 lines and at most 24,000 characters."
                        }
                    }
                }
                selection.forEach { it.addActionListener { reload() } }
                ranges.filterNotNull().forEach { field ->
                    field.document.addDocumentListener(object : javax.swing.event.DocumentListener {
                        override fun insertUpdate(e: javax.swing.event.DocumentEvent) = reload()
                        override fun removeUpdate(e: javax.swing.event.DocumentEvent) = reload()
                        override fun changedUpdate(e: javax.swing.event.DocumentEvent) = reload()
                    })
                }
                try {
                    if (dialog.showAndGet() && tags == getSelectedTags()) {
                        tags.filterNot(approved::contains).forEach(tagManager::remove)
                        approved.filterNot(tags::contains).forEach(::addContextTag)
                    }
                } finally {
                    refresh?.cancel()
                }
            } catch (canceled: kotlinx.coroutines.CancellationException) {
                throw canceled
            } catch (_: Exception) {
                OverlayUtil.showNotification(CodeGPTBundle.get("ui.context.previewUnavailable"), NotificationType.WARNING)
            } finally {
                link.isEnabled = true
            }
        }
    }

    private suspend fun previewContextFor(text: String, tags: List<TagDetails>, pinned: String): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val content = if (featureType == FeatureType.AGENT) {
                val attachment = ee.carlrobert.codegpt.agent.strategy.buildTagContext(project, tags)
                listOf(pinned, attachment, text).filter(String::isNotBlank).joinToString("\n\n")
            } else {
                val support = ee.carlrobert.codegpt.toolwindow.chat.ChatContextSupport
                val message = support.buildMessage(project, text, tags)
                val files = support.getReferencedFiles(project, tags)
                if (files.isEmpty()) message.prompt.orEmpty() else {
                    ee.carlrobert.codegpt.completions.CompletionRequestUtil.getPromptWithContext(files, message.prompt, null)
                }
            }
            if (content.length <= 64_000) content
            else content.take(64_000) + "\n\n" + CodeGPTBundle.get("ui.context.previewTruncated")
        }

    private fun handleSubmit(text: String) {
        if (text.isNotEmpty() && submitButton.isEnabled && !promptTextField.isExpandingProjectCommand) {
            if (featureType == FeatureType.AGENT &&
                ModelSettings.getInstance().getTabModelSelection(featureType, getTabModelSelectionId()) == null
            ) {
                OverlayUtil.showNotification(CodeGPTBundle.get("ui.agent.chooseAnInternalModelInSettings"), NotificationType.ERROR)
                return
            }
            if (getSelectedTags().filterIsInstance<SelectionTagDetails>().any { tag ->
                    if (!tag.exactRange || !tag.selected) return@any false
                    val lines = tag.lines ?: return@any true
                    if (!tag.virtualFile.isValid) return@any true
                    val doc = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
                        .getCachedDocument(tag.virtualFile) ?: return@any false
                    if (lines.first < 1 || lines.isEmpty() || lines.last > doc.lineCount) return@any true
                    val from = doc.getLineStartOffset(lines.first - 1)
                    val to = doc.getLineEndOffset(lines.last - 1)
                    to - from != tag.selectedText?.length ||
                        doc.getText(com.intellij.openapi.util.TextRange(from, to)) != tag.selectedText
                }) {
                OverlayUtil.showNotification("Selected lines changed. Select them again.", NotificationType.WARNING)
                return
            }
            val prompt = if (featureType == FeatureType.CHAT) {
                reviewIntegrationLinks(project, text) ?: return
            } else text
            if (project.isDisposed || !submitButton.isEnabled || text != currentPromptText()) return
            if (loadingImage || pendingImage != null && (imageTarget != visionTarget() ||
                    isStopActive() || text.trimStart().startsWith("/") ||
                    featureType == FeatureType.AGENT && ee.carlrobert.codegpt.integrations.IntegrationReader.agentLinks(text).isNotEmpty())) {
                OverlayUtil.showNotification("Wait for the image and active turn, use the original vision model and send a plain prompt without commands or integration links.", NotificationType.WARNING)
                return
            }
            onSubmit(if (excerpt.isEmpty()) prompt else "$prompt\n\n$excerpt")
            if (rememberSubmissions && (featureType == FeatureType.AGENT || featureType == FeatureType.CHAT)) {
                rememberPrompt(text)
            }
            clearImage()
            excerpt = ""
            siteChip.isVisible = false
            promptTextField.clear()
        }
    }

    private fun updateUserTokens(text: String) {
        updatePromptEnhancerState(text)
        totalTokensPanel.schedulePromptCount { promptTextField.getExpandedText() }
    }

    private fun handleBackSpace() {
        if (text.isEmpty()) {
            userInputHeaderPanel.getLastTag()?.let { last ->
                if (last.isRemovable) {
                    tagManager.remove(last)
                }
            }
        }
    }

    private fun handleLookupAdded(item: LookupActionItem) {
        item.execute(project, this)
    }

    private fun cancelSuggestions() {
        val job = suggestionJob ?: return
        suggestionJob = null
        job.cancel()
        setThinkingVisible(false)
        updatePromptEnhancerState(currentPromptText())
    }

    private fun suggestNextPrompt() {
        val button = suggestButton ?: return
        if (suggestionJob != null) {
            cancelSuggestions()
            return
        }
        if (isPromptEnhancing || stopButton.isEnabled || project.isDisposed || !disposableCoroutineScope.isActive) return
        val history = suggestionHistory?.invoke().orEmpty()
        if (history.isEmpty()) {
            OverlayUtil.showNotification(CodeGPTBundle.get("smartTextPane.suggest.empty"), NotificationType.INFORMATION)
            return
        }
        fun selected() = ModelSettings.getInstance().getTabModelSelection(featureType, getTabModelSelectionId())
        val model = selected()
        if (model == null) {
            OverlayUtil.showNotification(CodeGPTBundle.get("ui.agent.chooseAnInternalModelInSettings"), NotificationType.WARNING)
            return
        }
        fun current() = !project.isDisposed && disposableCoroutineScope.isActive && !stopButton.isEnabled &&
            button.isShowing && selected()?.let { it.selectionId == model.selectionId && it.modelId == model.modelId } == true &&
            suggestionHistory?.invoke() == history
        promptEnhancerButton?.isEnabled = false
        setThinkingVisible(true, CodeGPTBundle.get("smartTextPane.suggest.wait"))
        var choices = emptyList<String>()
        val task = disposableCoroutineScope.launch {
            try {
                choices = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    NextPrompt.suggest(history, featureType, model)
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                choices = emptyList()
            }
        }
        suggestionJob = task
        task.invokeOnCompletion {
            ApplicationManager.getApplication().invokeLater {
                if (suggestionJob !== task || !disposableCoroutineScope.isActive || project.isDisposed) return@invokeLater
                suggestionJob = null
                setThinkingVisible(false)
                updatePromptEnhancerState(currentPromptText())
                if (task.isCancelled || !current()) return@invokeLater
                if (choices.isEmpty()) {
                    OverlayUtil.showNotification(CodeGPTBundle.get("smartTextPane.suggest.failed"), NotificationType.WARNING)
                    return@invokeLater
                }
                val menu = suggestionMenu(choices, ::current)
                menu.show(button, 0, -menu.preferredSize.height)
            }
        }
    }

    internal fun suggestionMenu(choices: List<String>, current: () -> Boolean): javax.swing.JPopupMenu {
        val menu = javax.swing.JPopupMenu()
        choices.forEachIndexed { index, text ->
            val label = (index + 1).toString() + ". " + text
            menu.add(javax.swing.JMenuItem(if (label.length > 98) label.take(95) + "..." else label).apply {
                toolTipText = label
                addActionListener {
                    if (!current() || project.isDisposed || !disposableCoroutineScope.isActive) return@addActionListener
                    val document = promptTextField.document
                    com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                        document.insertString(document.textLength, (if (document.textLength == 0) "" else "\n\n") + text)
                    }
                    promptTextField.editor?.caretModel?.moveToOffset(document.textLength)
                    promptTextField.requestFocusInWindow()
                }
            })
        }
        return menu
    }

    private fun handlePromptEnhancer() {
        val enhancer = promptEnhancer ?: return
        val sourceText = promptTextField.getExpandedText().trim()
        if (sourceText.isBlank() || isPromptEnhancing || suggestionJob != null) return
        val tags = getSelectedTags()
        val sessionId = sessionIdProvider?.invoke()

        isPromptEnhancing = true
        promptEnhancerButton?.isEnabled = false
        setThinkingVisible(true, CodeGPTBundle.get("requestProgress.enhance"))

        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { enhancer.enhancePrompt(sourceText, tags, sessionId) }
                .onSuccess { result ->
                    runInEdt {
                        if (!disposableCoroutineScope.isActive) return@runInEdt
                        if (promptTextField.getExpandedText().trim() == sourceText) {
                            promptTextField.text = result.prompt
                        }
                        finishPromptEnhancement()
                    }
                }
                .onFailure { ex ->
                    runInEdt {
                        if (!disposableCoroutineScope.isActive) return@runInEdt
                        finishPromptEnhancement()
                        OverlayUtil.showNotification(
                            ex.message ?: CodeGPTBundle.get("error.promptEnhancerFailed"),
                            NotificationType.ERROR
                        )
                    }
                }
        }
    }

    private fun finishPromptEnhancement() {
        isPromptEnhancing = false
        setThinkingVisible(false)
        updatePromptEnhancerState(promptTextField.getExpandedText())
    }

    private fun updatePromptEnhancerState(text: String) {
        promptEnhancerButton?.isEnabled = !isPromptEnhancing && suggestionJob == null && text.isNotBlank()
    }

    private fun createToolbarSeparator(): JPanel = createSeparator()

    private fun createActionSeparator(height: Int = 16): JPanel = createSeparator(height)

    private fun createSeparator(height: Int = 16): JPanel {
        val scaledHeight = JBUI.scale(height)
        return JPanel().apply {
            isOpaque = true
            background = JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground()
            preferredSize = Dimension(1, scaledHeight)
            minimumSize = Dimension(1, scaledHeight)
            maximumSize = Dimension(1, scaledHeight)
        }
    }

    private fun createFooterPanel(featureType: FeatureType): JPanel {
        val modelSettings = ModelSettings.getInstance()
        val modelComboBox = modelSelectorComponentFactory?.invoke(this) ?: run {
            val currentService = modelSettings.getServiceForFeature(featureType)
            val availableProviders = modelSettings.getAvailableProviders(featureType)
            ModelComboBoxAction(
                { imageActionSupported.set(isImageActionSupported()) },
                currentService,
                availableProviders,
                true,
                featureType,
                chatModelChoice,
                parentDisposable
            ).createCustomComponent(ActionPlaces.UNKNOWN)
        }.apply {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
        modelSelectorComponentRef = modelComboBox
        val secondaryFooterComponent = secondaryFooterComponentFactory?.invoke(this)?.apply {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
        val secondaryFooterSeparator = if (secondaryFooterComponent != null) {
            createActionSeparator()
        } else {
            null
        }
        secondaryFooterComponentRef = secondaryFooterComponent
        secondaryFooterSeparatorRef = secondaryFooterSeparator
        val isSecondaryFooterVisible = secondaryFooterComponentVisibilityProvider?.invoke() ?: true
        secondaryFooterComponent?.isVisible = isSecondaryFooterVisible
        secondaryFooterSeparator?.isVisible = isSecondaryFooterVisible
        agentTokenCounterPanel?.isVisible = agentTokenCounterVisibilityProvider?.invoke() ?: true
        promptEnhancerButton?.isVisible = promptEnhancerVisibilityProvider?.invoke() ?: true
        val isSessionTimelineVisible = sessionTimelineVisibilityProvider?.invoke()
            ?: (onStartSessionTimeline != null)
        sessionTimelineButton?.isVisible = isSessionTimelineVisible
        sessionTimelineSeparator?.isVisible = isSessionTimelineVisible

        val spacing = JBUI.scale(4)
        val modes = JPanel(WrapLayout(FlowLayout.LEADING, spacing, 0)).apply {
            isOpaque = false
            if (attachmentsEnabled) {
                add(imageChip)
                add(siteChip)
                add(attachmentButton("Attach image", AllIcons.FileTypes.Image, ::chooseImage))
                add(attachmentButton("Read approved site", AllIcons.General.Web) {
                    if (project.getService(ee.carlrobert.codegpt.integrations.ReadSites::class.java).sites().isEmpty()) {
                        OverlayUtil.showNotification("Add a site in Connections > Internal Integrations > Other.", NotificationType.INFORMATION)
                    } else {
                        val dialog = ee.carlrobert.codegpt.integrations.SitePreview(project)
                        if (dialog.showAndGet()) {
                            excerpt = dialog.reference
                            siteChip.isVisible = excerpt.isNotEmpty()
                        }
                    }
                })
            }
            add(modelComboBox)
            secondaryFooterSeparator?.let { add(it) }
            secondaryFooterComponent?.let { add(it) }
            agentTokenCounterPanel?.let { add(it) }
            add(lookupSearchPanel)
            add(thinkingPanel)
            add(acceptChip)
            add(rejectChip)
            if (featureType == FeatureType.CHAT) {
                add(createActionSeparator())
                add(editModeCheckbox)
            }
            if (featureType == FeatureType.INLINE_EDIT) add(quickQuestionCheckbox)
        }
        val actions = JPanel(FlowLayout(FlowLayout.TRAILING, spacing, 0)).apply {
            isOpaque = false
            applyChip?.let { add(it) }
            promptEnhancerButton?.let { add(it) }
            suggestButton?.let { add(it) }
            sessionTimelineButton?.let { add(it) }
            sessionTimelineSeparator?.let { add(it) }
            add(submitButton)
            add(stopButton)
        }
        return object : JPanel(BorderLayout()) {
            private var layoutHeight = -1

            init {
                isOpaque = false
                add(modes, BorderLayout.CENTER)
                add(actions, BorderLayout.LINE_END)
            }

            override fun doLayout() {
                super.doLayout()
                val newHeight = preferredSize.height
                if (layoutHeight != newHeight) {
                    layoutHeight = newHeight
                    schedulePreferredSizeUpdate()
                }
            }
        }
    }

    private fun setLookupSearchVisible(visible: Boolean) {
        lookupSearchIcon.isVisible = visible
        revalidate()
        repaint()
    }

    fun setInlineEditControlsVisible(visible: Boolean) {
        inlineEditControls.forEach { it.isVisible = visible }
        revalidate()
        repaint()
        schedulePreferredSizeUpdate()
    }

    fun setThinkingVisible(visible: Boolean, text: String = CodeGPTBundle.get("shared.thinking")) {
        if (visible) thinkingLabel.showStage(text) else thinkingLabel.clearStage()
        thinkingIcon.isVisible = visible
        thinkingPanel.isVisible = visible
        revalidate()
        repaint()
        schedulePreferredSizeUpdate()
    }

    fun getTabModelSelectionId(): String? = modelSelectionIdProvider?.invoke() ?: chatModelChoice?.selectionId

    fun setTabModelSelectionId(selectionId: String) {
        chatModelChoice?.selectionId = selectionId
        refreshModelDependentState()
    }

    private fun isImageActionSupported(): Boolean =
        ModelSettings.getInstance().getTabModelSelection(featureType, getTabModelSelectionId())
            ?.llmModel?.supports(LLMCapability.Vision.Image) == true


    fun refreshModelDependentState() {
        imageActionSupported.set(isImageActionSupported())
        agentTokenCounterPanel?.isVisible = agentTokenCounterVisibilityProvider?.invoke() ?: true
        val isSecondaryFooterVisible = secondaryFooterComponentVisibilityProvider?.invoke() ?: true
        secondaryFooterComponentRef?.isVisible = isSecondaryFooterVisible
        secondaryFooterSeparatorRef?.isVisible = isSecondaryFooterVisible
        promptEnhancerButton?.isVisible = promptEnhancerVisibilityProvider?.invoke() ?: true
        val isSessionTimelineVisible = sessionTimelineVisibilityProvider?.invoke()
            ?: (onStartSessionTimeline != null)
        sessionTimelineButton?.isVisible = isSessionTimelineVisible
        sessionTimelineSeparator?.isVisible = isSessionTimelineVisible
        (modelSelectorComponentRef?.getClientProperty("proxyai.refreshPresentation") as? Runnable)?.run()
        (secondaryFooterComponentRef?.getClientProperty("proxyai.refreshPresentation") as? Runnable)?.run()
        footerPanelRef?.revalidate()
        footerPanelRef?.repaint()
        updatePreferredSizeFromChildren()
    }

    private fun updatePreferredSizeFromChildren() {
        val menuHeight = promptTextField.slashMenu?.takeIf { it.isVisible }?.preferredSize?.height ?: 0
        val headerHeight = userInputHeaderPanel.preferredSize?.height ?: 0
        val textFieldHeight = promptTextField.preferredSize?.height ?: 0
        val footerHeight = footerPanelRef?.preferredSize?.height ?: 0
        val desiredHeight =
            menuHeight + headerHeight + textFieldHeight + footerHeight + insets.top + insets.bottom

        val oldSize = preferredSize
        val newSize = Dimension(JBUI.scale(600), desiredHeight.coerceAtLeast(JBUI.scale(80)))
        if (oldSize != newSize) {
            preferredSize = newSize
            revalidate()
            repaint()
            firePropertyChange("preferredSize", oldSize, newSize)
        }
    }
}
