// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.ui

import com.intellij.icons.AllIcons
import com.intellij.icons.AllIcons.Actions
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.JBColor
import com.intellij.ui.RoundedIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.application
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.conversations.message.Message
import ee.carlrobert.codegpt.settings.GeneralSettings
import ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowContentManager
import ee.carlrobert.codegpt.toolwindow.chat.ui.ChatMessageResponseBody
import ee.carlrobert.codegpt.toolwindow.chat.ui.ImageAccordion
import ee.carlrobert.codegpt.toolwindow.chat.ui.SelectedFilesAccordion
import ee.carlrobert.codegpt.ui.IconActionButton
import ee.carlrobert.codegpt.ui.textarea.ConversationTagProcessor
import ee.carlrobert.codegpt.ui.textarea.ConversationTagProcessor.Companion.formatConversation
import ee.carlrobert.codegpt.ui.textarea.lookup.action.HistoryActionItem
import ee.carlrobert.codegpt.util.MarkdownUtil
import java.awt.Image
import java.awt.event.ActionEvent
import java.awt.event.ActionListener
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.util.*
import java.util.function.BooleanSupplier
import javax.swing.*

class UserMessagePanel @JvmOverloads constructor(
    private val project: Project,
    private val message: Message,
    private val parentDisposable: Disposable,
    private val useChatFontSize: Boolean = false,
    private val textOnlyCode: Boolean = false
) : BaseMessagePanel() {

    fun getTranscriptPrompt(): String = message.prompt.orEmpty()

    private val promptCards = JPanel(java.awt.CardLayout()).apply { isOpaque = false }
    private var editing = false

    init {
        border = JBUI.Borders.customLine(JBColor.border(), 1, 0, 1, 0)
        background = JBColor.namedColor("IntraPilot.UserMessage.background", JBColor(0xF4F6F8, 0x313438))

        setupAdditionalContext()
        setupResponseBody()
    }

    private fun getUserIcon(): Icon {
        try {
            val avatarBase64 = GeneralSettings.getCurrentState().avatarBase64
            return if (avatarBase64.isNullOrEmpty()) {
                Icons.User
            } else {
                val originalIcon = ImageIcon(Base64.getDecoder().decode(avatarBase64))
                val resizedImage = originalIcon.image.getScaledInstance(
                    24,
                    24,
                    Image.SCALE_SMOOTH
                )
                RoundedIcon(resizedImage, 1.0)
            }
        } catch (ex: Exception) {
            return Icons.User
        }
    }

    override fun createDisplayNameLabel(): JBLabel {
        return JBLabel(
            GeneralSettings.getCurrentState().displayName,
            getUserIcon(),
            SwingConstants.LEADING
        )
            .setAllowAutoWrapping(true)
            .withFont(JBFont.label().asBold())
            .apply {
                iconTextGap = 6
            }
    }

    fun addReloadAction(onReload: Runnable) {
        addIconActionButton(
            IconActionButton(
                object : AnAction(
                    CodeGPTBundle.get("shared.reload"),
                    CodeGPTBundle.get("shared.reloadDescription"),
                    Actions.Refresh
                ) {
                    override fun actionPerformed(e: AnActionEvent) {
                        onReload.run()
                    }
                },
                "RELOAD"
            )
        )
    }

    fun addEditPromptAction(edit: Runnable) {
        addHeaderRightComponent(JButton(Actions.Edit).apply {
            toolTipText = CodeGPTBundle.get("ui.agent.editPrompt")
            accessibleContext.accessibleName = toolTipText
            border = JBUI.Borders.empty(1)
            isContentAreaFilled = false
            addActionListener { edit.run() }
        })
    }

    fun addBranchAction(onBranch: Runnable, canBranch: BooleanSupplier) {
        addHeaderRightComponent(JButton(Actions.Copy).apply {
            toolTipText = CodeGPTBundle.get("ui.agent.branchInNewChat")
            accessibleContext.accessibleName = toolTipText
            border = JBUI.Borders.empty(1)
            isContentAreaFilled = false
            addActionListener {
                if (canBranch.asBoolean) onBranch.run()
            }
        })
    }

    fun addDeleteAction(onDelete: Runnable) {
        addIconActionButton(
            IconActionButton(
                object : AnAction(
                    CodeGPTBundle.get("shared.delete"),
                    CodeGPTBundle.get("shared.deleteDescription"),
                    Actions.GC
                ) {
                    override fun actionPerformed(e: AnActionEvent) {
                        onDelete.run()
                    }
                },
                "DELETE"
            )
        )
    }

    private fun setupAdditionalContext() {
        val additionalContextPanel = getAdditionalContextPanel(project, message)
        if (additionalContextPanel != null) {
            body.addToTop(additionalContextPanel)
        }
    }


    fun editHere(original: String, submit: java.util.function.Consumer<String>) {
        if (editing) return
        editing = true
        val input = JTextArea(original, original.lines().size.coerceIn(3, 12), 24).apply {
            lineWrap = true
            wrapStyleWord = true
        }
        val editor = JPanel(java.awt.BorderLayout())
        val cards = promptCards.layout as java.awt.CardLayout
        fun closeEditor() {
            cards.show(promptCards, "message")
            promptCards.remove(editor)
            editing = false
            promptCards.revalidate()
            promptCards.repaint()
        }
        editor.add(JLabel("Continue here with prior messages only. Check attachments before sending."), java.awt.BorderLayout.NORTH)
        editor.add(com.intellij.ui.components.JBScrollPane(input), java.awt.BorderLayout.CENTER)
        editor.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT)).apply {
            add(JButton("Cancel").apply { addActionListener { closeEditor() } })
            add(JButton("Send edit").apply {
                addActionListener {
                    val revised = input.text
                    if (revised.isNotBlank() && editing) {
                        closeEditor()
                        submit.accept(revised)
                    }
                }
            })
        }, java.awt.BorderLayout.SOUTH)
        promptCards.add(editor, "editor")
        cards.show(promptCards, "editor")
        promptCards.revalidate()
        input.requestFocusInWindow()
    }

    private fun setupResponseBody() {
        val responseBody = ChatMessageResponseBody(
            project, true, false, false, false, false, parentDisposable, textOnlyCode
        )
        if (useChatFontSize) responseBody.withChatFontSize()
        promptCards.add(responseBody.withResponse(message.prompt), "message")
        addContent(promptCards)
    }

    private fun getAdditionalContextPanel(project: Project, message: Message): JPanel? {
        val referencedFilePaths = message.referencedFilePaths ?: emptyList()
        if (referencedFilePaths.isEmpty() && message.personaName.isNullOrEmpty()) {
            return null
        }

        return BorderLayoutPanel().apply {
            isOpaque = false

            val additionalContextPanel = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                isOpaque = false
            }
            addToTop(additionalContextPanel)

            message.personaName?.let {
                additionalContextPanel.add(
                    createAdditionalContextPanel(
                        CodeGPTBundle.get("userMessagePanel.persona.title"),
                        BorderLayoutPanel()
                            .addToTop(JBLabel(it, AllIcons.General.User, SwingUtilities.LEADING))
                            .withBorder(JBUI.Borders.emptyBottom(8))
                            .andTransparent()
                    )
                )
            }

            message.conversationsHistoryIds?.let { ids ->
                additionalContextPanel.add(JPanel().apply {
                    layout = BoxLayout(this, BoxLayout.Y_AXIS)
                    isOpaque = false
                    ids.forEach {
                        ConversationTagProcessor.getConversation(it)?.let { conversation ->
                            val title = HistoryActionItem.getConversationTitle(conversation)
                            val titleLink = ActionLink(title) {
                                project.service<ChatToolWindowContentManager>()
                                    .displayConversation(conversation)
                            }.apply {
                                icon = AllIcons.General.Balloon
                                toolTipText =
                                    MarkdownUtil.convertMdToHtml(
                                        formatConversation(conversation)
                                    )
                            }
                            add(BorderLayoutPanel().addToLeft(titleLink).andTransparent())
                        }
                    }
                })
            }

            if (referencedFilePaths.isNotEmpty()) {
                application.executeOnPooledThread {
                    val links = referencedFilePaths
                        .mapNotNull {
                            LocalFileSystem.getInstance().findFileByPath(it)
                        }
                        .map {
                            val actionLink = ActionLink(
                                Paths.get(it.path).fileName.toString(),
                                ActionListener { _: ActionEvent ->
                                    FileEditorManager.getInstance(project)
                                        .openFile(Objects.requireNonNull(it), true)
                                })
                            actionLink.icon =
                                if (it.isDirectory) AllIcons.Nodes.Folder else it.fileType.icon
                            actionLink.toolTipText = it.path
                            actionLink
                        }
                        .toList()
                    runInEdt {
                        additionalContextPanel.add(SelectedFilesAccordion(links))
                    }
                }
            }

            message.imageFilePath?.let { imageFilePath ->
                if (imageFilePath.isNotEmpty()) {
                    try {
                        val path = Paths.get(imageFilePath)
                        additionalContextPanel.add(
                            ImageAccordion(path.fileName.toString(), Files.readAllBytes(path))
                        )
                    } catch (e: IOException) {
                        additionalContextPanel.add(
                            JBLabel(
                                "<html><small>Unable to load image $imageFilePath</small></html>",
                                AllIcons.General.Error,
                                SwingConstants.LEFT
                            )
                        )
                    }
                }
            }
        }
    }

    private fun createAdditionalContextPanel(title: String, component: JComponent): JPanel {
        return BorderLayoutPanel().apply {
            isOpaque = false
            addToTop(BorderLayoutPanel().apply {
                isOpaque = false
                border = JBUI.Borders.empty(8, 0)
                addToLeft(JBLabel(title).withFont(JBUI.Fonts.miniFont()))
            })
            addToCenter(BorderLayoutPanel().apply {
                isOpaque = false
                addToLeft(component)
            })
        }
    }
}
