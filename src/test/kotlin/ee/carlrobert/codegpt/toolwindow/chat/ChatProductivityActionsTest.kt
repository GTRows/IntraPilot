package ee.carlrobert.codegpt.toolwindow.chat

import com.intellij.analysis.problemsView.FileProblem
import com.intellij.analysis.problemsView.ProblemsProvider
import com.intellij.analysis.problemsView.toolWindow.Node
import com.intellij.analysis.problemsView.toolWindow.ProblemNode
import com.intellij.ide.projectView.PresentationData
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.actionSystem.impl.ActionToolbarImpl
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.ex.EditorSettingsExternalizable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.TempDirTestFixture
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.ui.ComponentUtil
import com.intellij.ui.tree.LeafState
import com.intellij.util.xmlb.XmlSerializer
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.conversations.message.Message
import ee.carlrobert.codegpt.settings.GeneralSettings
import ee.carlrobert.codegpt.settings.GeneralSettingsState
import ee.carlrobert.codegpt.toolwindow.ProxyAIToolWindowFactory
import ee.carlrobert.codegpt.toolwindow.ToolWindowInitialState
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowPanel
import ee.carlrobert.codegpt.ui.textarea.header.tag.SelectedProblemTagDetails
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagPanel
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JScrollPane
import javax.swing.JTextPane
import javax.swing.SwingUtilities

class ChatProductivityActionsTest : BasePlatformTestCase() {
    private var createdToolWindow = false

    override fun createTempDirTestFixture(): TempDirTestFixture = TempDirTestFixtureImpl()

    override fun tearDown() {
        try {
            if (createdToolWindow) ToolWindowManager.getInstance(project).unregisterToolWindow("ProxyAI")
        } finally {
            super.tearDown()
        }
    }

    fun testFocusActionsAreAvailableInKeymapWithoutDefaultShortcuts() {
        for (id in listOf("IntraPilot.FocusAgentInput", "IntraPilot.FocusChatInput")) {
            val action = ActionManager.getInstance().getAction(id)
            assertNotNull(id, action)
            assertEmpty(action.shortcutSet.shortcuts.toList())
        }
    }

    fun testFocusActionsSelectTheRequestedComposer() {
        val manager = windowContent()
        val chat = manager.contents.single { it.component is ChatToolWindowPanel }
        val agent = manager.contents.single { it.component is AgentToolWindowPanel }
        runAction("IntraPilot.FocusChatInput")
        assertSame(chat, manager.selectedContent)
        assertEquals(0, (chat.component as ChatToolWindowPanel).chatTabbedPane.tabCount)
        runAction("IntraPilot.FocusAgentInput")
        assertSame(agent, manager.selectedContent)
        assertEquals(0, (agent.component as AgentToolWindowPanel).getTabbedPane().tabCount)
        runAction("IntraPilot.FocusChatInput")
        assertSame(chat, manager.selectedContent)
    }

    fun testChatContentRoutingUsesThePanelInsteadOfItsDisplayName() {
        val manager = windowContent()
        val content = manager.contents.single { it.component is ChatToolWindowPanel }
        val panel = content.component as ChatToolWindowPanel
        content.tabName = "Localized conversation tab"
        val service = project.service<ChatToolWindowContentManager>()
        val tab = service.createNewTabPanel()
        assertSame(content, manager.selectedContent)
        assertSame(panel, service.tryFindChatToolWindowPanel().orElseThrow())
        assertSame(tab, service.tryFindActiveChatTabPanel().orElseThrow())
    }

    fun testSelectedProblemActionIsRegistered() {
        val actions = ActionManager.getInstance()
        val action = actions.getAction("IntraPilot.AddProblemToChat")
        assertNotNull(action)
        val menu = actions.getAction("ProblemsView.ToolWindow.TreePopup") as ActionGroup
        assertContainsElements(menu.getChildren(null).toList(), action)
    }

    fun testSelectedProblemIsAddedToChatDraftWithoutAddingTheSourceFile() {
        val manager = windowContent()
        val source = addProjectFile("src/Example.java", "class UnsentSource {}")
        val row = problemRow(source, "<b>Selected warning</b>")
        runAction("IntraPilot.AddProblemToChat", row)

        val chatContent = manager.contents.single { it.component is ChatToolWindowPanel }
        assertSame(chatContent, manager.selectedContent)
        val chat = chatContent.component as ChatToolWindowPanel
        assertEquals(0, chat.chatTabbedPane.tabCount)
        val tag = ComponentUtil.findComponentsOfType(chat, TagPanel::class.java)
            .map { it.tagDetails }.filterIsInstance<SelectedProblemTagDetails>().single()
        assertEquals("Selected warning", tag.description)
        val message = ChatContextSupport.buildMessage(project, "Explain this", listOf(tag))
        val relativePath = Path.of(requireNotNull(project.basePath)).relativize(Path.of(source.path)).joinToString("/")
        assertTrue(message.prompt.contains("Location: $relativePath:3:4"))
        assertFalse(message.prompt.contains(project.basePath!!))
        assertTrue(message.prompt.contains("Message: Selected warning"))
        assertFalse(message.prompt.contains("UnsentSource"))
        assertTrue(message.referencedFilePaths.isNullOrEmpty())
        assertEquals("Explain this", ChatContextSupport.buildMessage(
            project, "Explain this", listOf(tag.copy(relativePath = "src/former-location.java"))
        ).prompt)
    }

    fun testMultipleRowsAndProtectedFileAreNeverAttached() {
        val manager = windowContent()
        val chat = manager.contents.single { it.component is ChatToolWindowPanel }.component as ChatToolWindowPanel
        val file = addProjectFile("Example.java", "class Example {}")
        val protectedFile = addProjectFile(".intrapilot/Local.txt", "Sensitive fixture")
        val first = problemRow(file, "First warning")
        val second = problemRow(file, "Second warning")
        runAction("IntraPilot.AddProblemToChat", first, second)
        runAction("IntraPilot.AddProblemToChat", problemRow(protectedFile, "Protected row"))
        assertEmpty(ComponentUtil.findComponentsOfType(chat, TagPanel::class.java)
            .map { it.tagDetails }.filterIsInstance<SelectedProblemTagDetails>())
    }

    fun testChatToolbarOmitsSeparateFontSizeControls() {
        val labels = toolbarActions(createChatPanel()).map { it.templatePresentation.text }
        assertFalse(labels.any { it == "Decrease Chat Font Size" || it == "Increase Chat Font Size" })
    }

    fun testChatWheelZoomHonorsEditorPreferenceAndRefreshesExistingAndNewTabs() {
        val settings = GeneralSettings.getCurrentState()
        val editorSettings = EditorSettingsExternalizable.getInstance()
        val savedWheelZoom = editorSettings.isWheelFontChangeEnabled
        val saved = settings.chatFontSizeOffset
        try {
            settings.chatFontSizeOffset = 0
            val panel = createChatPanel()
            val existing = openChatWithText(panel)
            assertEquals(2, existing.size)
            val originalSizes = existing.map { it.font.size2D }
            val transcript = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, existing.first()) as JScrollPane
            val zoomModifier = if (SystemInfo.isMac) InputEvent.META_DOWN_MASK else InputEvent.CTRL_DOWN_MASK

            editorSettings.isWheelFontChangeEnabled = false
            rotateWheel(transcript, zoomModifier, -1)
            assertEquals(originalSizes, existing.map { it.font.size2D })
            editorSettings.isWheelFontChangeEnabled = true
            rotateWheel(transcript, 0, -1)
            assertEquals(originalSizes, existing.map { it.font.size2D })
            assertTrue(rotateWheel(transcript, zoomModifier, -1).isConsumed)
            assertEquals(originalSizes.map { it + 1 }, existing.map { it.font.size2D })
            assertEquals(originalSizes.map { it + 1 }, openChatWithText(panel).map { it.font.size2D })

            val restored = XmlSerializer.deserialize(XmlSerializer.serialize(settings), GeneralSettingsState::class.java)
            assertEquals(1, restored.chatFontSizeOffset)
            assertEquals(0, GeneralSettingsState().chatFontSizeOffset)
            rotateWheel(transcript, zoomModifier, 1)
            assertEquals(originalSizes, existing.map { it.font.size2D })

            settings.chatFontSizeOffset = Int.MAX_VALUE
            rotateWheel(transcript, zoomModifier, -1)
            assertEquals(8, settings.chatFontSizeOffset)
            settings.chatFontSizeOffset = Int.MIN_VALUE
            rotateWheel(transcript, zoomModifier, 1)
            assertEquals(-4, settings.chatFontSizeOffset)
        } finally {
            settings.chatFontSizeOffset = saved
            editorSettings.isWheelFontChangeEnabled = savedWheelZoom
        }
    }

    private fun rotateWheel(pane: JScrollPane, modifiers: Int, rotation: Int): MouseWheelEvent =
        MouseWheelEvent(pane, MouseEvent.MOUSE_WHEEL, 0L, modifiers, 1, 1, 0, false,
            MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, rotation).also(pane::dispatchEvent)

    private fun createChatPanel(): ChatToolWindowPanel {
        val disposable = Disposer.newDisposable(testRootDisposable, "Chat toolbar")
        return ChatToolWindowPanel(project, disposable).also {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        }
    }

    private fun toolbarActions(panel: ChatToolWindowPanel): List<AnAction> =
        ComponentUtil.findComponentsOfType(panel, ActionToolbarImpl::class.java)
            .flatMap { it.actionGroup.getChildren(null).toList() }

    private fun openChatWithText(panel: ChatToolWindowPanel): List<JTextPane> {
        val conversation = Conversation().apply { addMessage(Message("Sample prompt", "Sample response")) }
        val tab = panel.createAndSelectConversationTab(ToolWindowInitialState(conversation))
        return ComponentUtil.findComponentsOfType(tab.content, JTextPane::class.java)
            .filter { "Sample prompt" in it.text || "Sample response" in it.text }
    }

    private fun windowContent() =
        project.service<ChatToolWindowContentManager>().let { service ->
            createdToolWindow = ToolWindowManager.getInstance(project).getToolWindow("ProxyAI") == null
            val window = service.getToolWindow()
            window.contentManager.also {
                if (it.contentCount == 0) ProxyAIToolWindowFactory().createToolWindowContent(project, window)
            }
        }

    private fun runAction(id: String, vararg rows: ProblemNode) {
        perform(ActionManager.getInstance().getAction(id), *rows)
    }

    private fun perform(action: AnAction, vararg rows: ProblemNode) {
        val context = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(PlatformCoreDataKeys.SELECTED_ITEMS, arrayOf<Any>(*rows))
            .build()
        action.actionPerformed(AnActionEvent.createFromAnAction(action, null, "Test", context))
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    private fun problemRow(file: VirtualFile, message: String): ProblemNode {
        val fixtureProblem = object : FileProblem {
            override val provider = object : ProblemsProvider {
                override val project = this@ChatProductivityActionsTest.project
            }
            override val text = message
            override val file = file
            override val line = 2
            override val column = 3
        }
        val parent = object : Node(project) {
            override fun getName() = "Problems fixture"
            override fun getLeafState() = LeafState.NEVER
            override fun update(project: Project, presentation: PresentationData) = Unit
        }
        return ProblemNode(parent, file, fixtureProblem)
    }

    private fun addProjectFile(relativePath: String, content: String): VirtualFile {
        val path = Path.of(requireNotNull(project.basePath)).resolve(relativePath)
        Files.createDirectories(path.parent)
        Files.writeString(path, content)
        return requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
    }
}
