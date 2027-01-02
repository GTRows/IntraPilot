package ee.carlrobert.codegpt

import ai.koog.http.client.KoogHttpClientException
import ai.koog.agents.core.agent.AIAgentService
import ai.koog.agents.core.agent.context.RollbackStrategy
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.features.tokenizer.feature.MessageTokenizer
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.RequestMetaInfo
import ee.carlrobert.codegpt.toolwindow.agent.TaskCenter
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.message.Message as PromptMessage
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.tokenizer.Tokenizer
import com.intellij.codeInsight.inline.completion.InlineCompletionEvent
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionElement
import com.intellij.codeInsight.inline.completion.TypingEvent
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.ide.DataManager
import com.intellij.ide.impl.HeadlessDataManager
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.UpdateSession
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.ex.EditorEx
import ee.carlrobert.codegpt.toolwindow.chat.editor.actions.AutoApplyAction
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurableGroup
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBTextField
import com.intellij.util.xmlb.XmlSerializer
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.util.DiffUtil
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.psi.JavaTokenType
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.DiffViewAction
import ee.carlrobert.codegpt.toolwindow.agent.ui.ApprovalLinks
import ee.carlrobert.codegpt.toolwindow.agent.ui.RollbackPanel
import ee.carlrobert.codegpt.toolwindow.agent.ui.ChangeExcerpt
import ee.carlrobert.codegpt.agent.rollback.RollbackDiffData
import ee.carlrobert.codegpt.toolwindow.agent.ui.SimpleAgentApprovalPanel
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.EditPayload
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.WritePayload
import ee.carlrobert.codegpt.agent.tools.WriteTool
import ee.carlrobert.codegpt.agent.tools.SessionWriteScope
import ee.carlrobert.codegpt.agent.tools.AskUserQuestionTool
import ee.carlrobert.codegpt.toolwindow.chat.editor.ResponseEditorPanel
import ee.carlrobert.codegpt.toolwindow.chat.editor.factory.EditorFactory as ChatEditorFactory
import com.intellij.psi.PsiJavaFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.TempDirTestFixture
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import ee.carlrobert.codegpt.agent.tools.DiagnosticsTool
import ee.carlrobert.codegpt.agent.tools.ChildTaskExecution
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool
import ee.carlrobert.codegpt.agent.clients.CustomOpenAILLMClient
import ee.carlrobert.codegpt.agent.ProxyAIAgent
import ee.carlrobert.codegpt.agent.AgentService
import ee.carlrobert.codegpt.agent.AgentEvents
import ee.carlrobert.codegpt.agent.ChildCheckpoint
import ee.carlrobert.codegpt.agent.ChildCheckpoints
import ee.carlrobert.codegpt.agent.JavaCheckPlan
import ee.carlrobert.codegpt.agent.LocalJavaCheck
import ee.carlrobert.codegpt.agent.NextPrompt
import ee.carlrobert.codegpt.agent.strategy.HistoryCompressionConfig
import ee.carlrobert.codegpt.agent.strategy.SingleRunStrategyProvider
import ee.carlrobert.codegpt.agent.strategy.codeAgentCompression
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.agent.PendingRunContinuation
import ee.carlrobert.codegpt.agent.PendingRunContinuationFeature
import ee.carlrobert.codegpt.agent.tools.SearchInternalTool
import ee.carlrobert.codegpt.agent.tools.ReadInternalLinksTool
import ee.carlrobert.codegpt.integrations.IntegrationConnection
import ee.carlrobert.codegpt.integrations.IntegrationPolicy
import ee.carlrobert.codegpt.integrations.IntegrationProvider
import ee.carlrobert.codegpt.integrations.IntegrationReader
import ee.carlrobert.codegpt.integrations.prepareIntegrationSubmission
import ee.carlrobert.codegpt.agent.ToolSpecs
import ee.carlrobert.codegpt.agent.rollback.ChangeKind
import ee.carlrobert.codegpt.agent.rollback.FileChange
import ee.carlrobert.codegpt.agent.rollback.RollbackResult
import ee.carlrobert.codegpt.agent.rollback.RollbackService
import ee.carlrobert.codegpt.agent.tools.EditTool
import ee.carlrobert.codegpt.agent.koogJsonSerializer
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.agent.tools.TodoWriteTool
import ee.carlrobert.codegpt.agent.tools.ReadTool
import ee.carlrobert.codegpt.agent.tools.TaskTool
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallDescriptorFactory
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallView
import ee.carlrobert.codegpt.codecompletions.psi.JavaContextFinder
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.conversations.ConversationService
import ee.carlrobert.codegpt.conversations.ConversationsState
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.settings.agents.ResolvedSubagentRuntime
import ee.carlrobert.codegpt.settings.agents.SubagentRuntimeResolver
import ee.carlrobert.codegpt.settings.GeneralSettingsConfigurable
import ee.carlrobert.codegpt.toolwindow.PromptSound
import ee.carlrobert.codegpt.agent.history.AgentCheckpointHistoryService
import ee.carlrobert.codegpt.agent.history.AgentHistoryThreadSummary
import ee.carlrobert.codegpt.toolwindow.agent.history.AgentHistoryListPanel
import ee.carlrobert.codegpt.toolwindow.history.ChatHistoryListPanel
import ee.carlrobert.codegpt.toolwindow.history.HistoryFolders
import ee.carlrobert.codegpt.integrations.CronRule
import ee.carlrobert.codegpt.agent.AgentRunMode
import ee.carlrobert.codegpt.integrations.WorkflowOptions
import ee.carlrobert.codegpt.integrations.LocalWorkflows
import ee.carlrobert.codegpt.integrations.NamedApp
import ee.carlrobert.codegpt.integrations.ScheduledPrompt
import ee.carlrobert.codegpt.integrations.WorkflowTool
import ee.carlrobert.codegpt.toolwindow.history.ChatHistoryItemPanel
import ee.carlrobert.codegpt.settings.agents.AgentConfigurable
import ee.carlrobert.codegpt.settings.configuration.ChatCompletionConfigurationForm
import ee.carlrobert.codegpt.settings.configuration.ConfigurationConfigurable
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettingsState
import ee.carlrobert.codegpt.settings.configuration.InlineHelpTrigger
import ee.carlrobert.codegpt.settings.configuration.ChatCompletionSettingsState
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.models.ModelSettingsForm
import ee.carlrobert.codegpt.settings.models.ModelSettingsState
import ee.carlrobert.codegpt.settings.models.SettingsModelComboBoxAction
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.skills.SkillDiscoveryService
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceConfigurable
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceSettingsState
import ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings
import ee.carlrobert.codegpt.settings.prompts.form.details.AbstractEditorPromptPanel
import ee.carlrobert.codegpt.settings.prompts.form.details.CoreActionPromptDetails
import ee.carlrobert.codegpt.agent.clients.withStreamingUsage
import ee.carlrobert.codegpt.agent.clients.withTokenDetails
import ee.carlrobert.codegpt.settings.usage.UsageConfigurable
import ee.carlrobert.codegpt.settings.usage.UsageHistory
import ee.carlrobert.codegpt.settings.usage.UsageHistoryState
import ee.carlrobert.codegpt.settings.usage.UsagePeriod
import ee.carlrobert.codegpt.settings.usage.UsagePlot
import ee.carlrobert.codegpt.toolwindow.agent.AgentEventHandler
import ee.carlrobert.codegpt.agent.history.AgentCheckpointConversationMapper
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import ee.carlrobert.codegpt.toolwindow.agent.historyThroughPrompts
import ee.carlrobert.codegpt.toolwindow.agent.AgentSession
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowTabPanel
import ee.carlrobert.codegpt.toolwindow.agent.ui.TodoListPanel
import ee.carlrobert.codegpt.toolwindow.agent.ui.AgentModelComboBoxAction
import ee.carlrobert.codegpt.toolwindow.chat.ui.ChatMessageResponseBody
import ee.carlrobert.codegpt.toolwindow.chat.ui.textarea.ModelComboBoxAction
import ee.carlrobert.codegpt.ui.ThoughtProcessPanel
import ee.carlrobert.codegpt.ui.IconActionButton
import ee.carlrobert.codegpt.ui.textarea.UserInputPanel
import ee.carlrobert.codegpt.ui.textarea.PromptTextField
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagManager
import java.awt.event.KeyEvent
import ee.carlrobert.codegpt.ui.textarea.TagProcessorFactory
import ee.carlrobert.codegpt.ui.textarea.header.tag.EditorSelectionTagDetails
import ee.carlrobert.codegpt.ui.textarea.header.tag.SelectionTagDetails
import ee.carlrobert.codegpt.ui.textarea.header.tag.SelectionTagPanel
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagPanel
import ee.carlrobert.codegpt.ui.textarea.isHiddenFileOrInHiddenDirectory
import ee.carlrobert.codegpt.ui.textarea.FileSearchCandidate
import ee.carlrobert.codegpt.ui.textarea.FileSearchProvider
import ee.carlrobert.codegpt.ui.textarea.FileSearchSource
import ee.carlrobert.codegpt.ui.textarea.lookup.group.FilesGroupItem
import ee.carlrobert.codegpt.ui.textarea.lookup.action.FolderActionItem
import ee.carlrobert.codegpt.ui.textarea.lookup.action.files.FileActionItem
import ee.carlrobert.codegpt.util.GitUtil
import kotlinx.coroutines.runBlocking
import ee.carlrobert.codegpt.agent.tools.IdeTool
import ee.carlrobert.codegpt.agent.tools.ShelfEntry
import ee.carlrobert.codegpt.agent.tools.ShelfText
import ee.carlrobert.codegpt.agent.tools.IdeEvaluation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.SendChannel
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.util.ArrayDeque
import org.assertj.core.api.Assertions.assertThat
import org.jetbrains.concurrency.AsyncPromise
import org.assertj.core.api.Assertions.assertThatThrownBy
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Date
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.awt.Component
import java.awt.Container
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.JTable
import javax.swing.JToggleButton

class FunctionalEdgeCasesTest : BasePlatformTestCase() {
    fun testInlineUpgradeRequiresFreshOptInAndPreservesOtherOptions() {
        val type = ee.carlrobert.codegpt.settings.configuration.CodeCompletionSettingsState::class.java
        val legacy = org.jdom.Element("CodeCompletionSettingsState")
        legacy.addContent(org.jdom.Element("option").setAttribute("name", "inlineHelpTrigger").setAttribute("value", "LINE_COMMENTS"))
        legacy.addContent(org.jdom.Element("option").setAttribute("name", "gitDiffEnabled").setAttribute("value", "true"))
        val state = XmlSerializer.deserialize(legacy, type)
        assertEquals(InlineHelpTrigger.OFF, state.inlineHelpMode)
        assertTrue(state.gitDiffEnabled)
        for (mode in InlineHelpTrigger.entries) {
            state.inlineHelpMode = mode
            val restored = XmlSerializer.deserialize(XmlSerializer.serialize(state), type)
            assertEquals(mode, restored.inlineHelpMode)
            assertTrue(restored.gitDiffEnabled)
        }
    }

    fun testClosedAgentComposerStopsReceivingSelectionEvents() {
        val file = myFixture.configureByText("Example.jsp", "first second").virtualFile
        val selection = myFixture.editor.selectionModel
        val panel = AgentToolWindowTabPanel(project, AgentSession("released-composer", Conversation()))
        try {
            val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            val notifier = project.messageBus.syncPublisher(ee.carlrobert.codegpt.EditorNotifier.SelectionChange.TOPIC)
            selection.setSelection(0, 5)
            notifier.selectionChanged(selection, file)
            assertEquals("first", input.getSelectedTags().filterIsInstance<EditorSelectionTagDetails>().single().selectedText)
            selection.removeSelection()
            notifier.selectionChanged(selection, file)
            assertTrue(input.getSelectedTags().filterIsInstance<EditorSelectionTagDetails>().isEmpty())
            Disposer.dispose(panel)
            selection.setSelection(6, 12)
            notifier.selectionChanged(selection, file)
            assertTrue(input.getSelectedTags().filterIsInstance<EditorSelectionTagDetails>().isEmpty())
        } finally {
            if (!Disposer.isDisposed(panel)) Disposer.dispose(panel)
        }
    }

    fun testJspSelectionsKeepLatestTextWithoutDependencyAnalysis() {
        val previous = service<ConfigurationSettings>().state
        val file = myFixture.configureByText("LargeFixture.jsp", "sample\n".repeat(2000)).virtualFile
        val selection = myFixture.editor.selectionModel
        val tags = TagManager()
        val owner = Disposer.newDisposable()
        try {
            service<ConfigurationSettings>().loadState(ConfigurationSettingsState())
            fun repository() = ee.carlrobert.codegpt.toolwindow.chat.structure.data.PsiStructureRepository(
                owner, project, tags, ee.carlrobert.codegpt.psistructure.PsiStructureProvider(),
                ee.carlrobert.codegpt.util.coroutines.CoroutineDispatchers()
            )
            val enabled = repository()
            val initial = enabled.structureState.value
            service<ConfigurationSettings>().state.chatCompletionSettings.psiStructureEnabled = false
            val disabled = repository()
            repeat(100) { index ->
                selection.setSelection(0, 20 + index)
                tags.updateSelectionTag(EditorSelectionTagDetails(file, selection))
            }
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertSame(initial, enabled.structureState.value)
            assertEquals(ee.carlrobert.codegpt.toolwindow.chat.structure.data.PsiStructureState.Disabled,
                disabled.structureState.value)
            assertEquals(119, tags.getTags().filterIsInstance<EditorSelectionTagDetails>().single().selectedText?.length)
        } finally {
            Disposer.dispose(owner)
            service<ConfigurationSettings>().loadState(previous)
        }
    }

    fun testLookupFallbackAndCommandPathRemainScoped() {
        val matcher = ee.carlrobert.codegpt.ui.textarea.lookup.LookupMatchers.createMatcher("Service")
        for (name in listOf("Service", "SampleService")) {
            assertTrue(matcher.matches(name))
            assertTrue(matcher.matchingDegree(name) > Int.MIN_VALUE)
        }
        assertFalse(matcher.matches("Client"))
        assertEquals(Int.MIN_VALUE, matcher.matchingDegree("Client"))
        val helper = ee.carlrobert.codegpt.util.CommandRuntimeHelper
        val bin = java.nio.file.Path.of(System.getProperty("java.home"), "bin")
        val executable = if (com.intellij.openapi.util.SystemInfo.isWindows) "java.exe" else "java"
        val path = mapOf("PATH" to bin.toString())
        assertEquals(bin.resolve(executable).toFile(), helper.resolveCommand(executable, path)?.let { java.io.File(it) })
        assertNull(helper.resolveCommand("../bin/$executable", path))
        assertNull(helper.resolveCommand(executable, mapOf("PATH" to ".")))
    }

    fun testEditorTypingDoesNotRequestCompletionWithDefaultInlineHelpSettings() {
        val configuration = service<ConfigurationSettings>()
        val previousConfiguration = configuration.state
        val models = service<ModelSettings>()
        val previousModels = ModelSettingsState().apply { copyFrom(models.state) }
        val connections = service<CustomServicesSettings>().state.services
        val connection = CustomServiceSettingsState().apply {
            codeCompletionSettings.url = "https://model.internal.example/v1/chat/completions"
            codeCompletionSettings.body["model"] = "synthetic-completion"
            codeCompletionSettings.codeCompletionsEnabled = true
        }
        connections.add(connection)
        try {
            configuration.loadState(ConfigurationSettingsState())
            models.setModel(FeatureType.CODE_COMPLETION, connection.id, ServiceType.CUSTOM_OPENAI)
            assertNotNull(models.getModelSelection(FeatureType.CODE_COMPLETION))
            val provider = ee.carlrobert.codegpt.codecompletions.DebouncedCodeCompletionProvider()
            fun typing(line: String, symbol: Char = 'e'): Boolean =
                withMainEditor("class Fixture {\n    $line\n}") { editor ->
                    val event = InlineCompletionEvent.DocumentChange(
                        TypingEvent.OneSymbol(symbol, editor.caretModel.offset - 1), editor
                    )
                    assertFalse(provider.isEnabled(InlineCompletionEvent.DirectCall(editor, editor.caretModel.currentCaret)))
                    provider.isEnabled(event)
                }

            val comment = "// add code here<caret>"
            assertFalse(typing(comment))
            configuration.state.codeCompletionSettings.inlineHelpMode = InlineHelpTrigger.LINE_COMMENTS
            assertTrue("A standalone comment in the main editor should be eligible", typing(comment))
            assertFalse(typing("int value; // add code here<caret>"))
            assertFalse(typing("String value = \"// add code here<caret>\";"))
            assertFalse(typing("/* add code here<caret>"))
            assertFalse(typing("//<caret>", '/'))
            assertFalse(typing("// add code here <caret>", ' '))
        } finally {
            configuration.loadState(previousConfiguration)
            models.loadState(previousModels)
            connections.remove(connection)
        }
    }

    fun testInlineHelpSettingControlsTheNativeSelectionAction() {
        val configuration = service<ConfigurationSettings>()
        val previousConfiguration = configuration.state
        val configurable = ConfigurationConfigurable()
        try {
            configuration.loadState(ConfigurationSettingsState())
            val settingsPanel = configurable.createComponent()!!
            val trigger = settingsComponents(settingsPanel).filterIsInstance<JComboBox<*>>()
                .single { it.getItemAt(0) is InlineHelpTrigger }
            assertEquals(InlineHelpTrigger.OFF, trigger.selectedItem)
            @Suppress("UNCHECKED_CAST")
            val renderer = trigger.renderer as javax.swing.ListCellRenderer<InlineHelpTrigger>
            val captions = InlineHelpTrigger.entries.mapIndexed { index, mode ->
                (renderer.getListCellRendererComponent(javax.swing.JList(), mode, index, false, false) as javax.swing.JLabel).text
            }
            assertTrue(captions.all { it.isNotBlank() })
            assertEquals(InlineHelpTrigger.entries.size, captions.distinct().size)

            val actions = ActionManager.getInstance()
            val action = actions.getAction("CodeGPT.FloatingMenuInlineEditAction")!!
            val group = actions.getAction("CodeGPT.FloatingCodeToolbarMenuRootGroup") as ActionGroup
            val toolbar = actions.getAction("Floating.CodeToolbar") as ActionGroup
            assertTrue(group.getChildren(null).contains(action))
            assertTrue(toolbar.getChildren(null).contains(group))
            withMainEditor("class Fixture {}") { editor ->
                val context = SimpleDataContext.builder()
                    .add(CommonDataKeys.PROJECT, project)
                    .add(CommonDataKeys.EDITOR, editor)
                    .build()
                fun actionIsAvailable(): Boolean {
                    val event = AnActionEvent.createFromAnAction(action, null, "Floating.CodeToolbar", context)
                    action.update(event)
                    return event.presentation.isEnabledAndVisible
                }

                assertFalse(actionIsAvailable())
                editor.selectionModel.setSelection(0, 5)
                assertFalse(actionIsAvailable())
                trigger.selectedItem = InlineHelpTrigger.SELECTION_TOOLBAR
                configurable.apply()
                assertTrue("The selection action should be available in the main editor", actionIsAvailable())
                trigger.selectedItem = InlineHelpTrigger.LINE_COMMENTS
                assertTrue(configurable.isModified)
                configurable.apply()
                assertEquals(InlineHelpTrigger.LINE_COMMENTS, configuration.state.codeCompletionSettings.inlineHelpMode)
                assertFalse(actionIsAvailable())
            }
        } finally {
            configurable.disposeUIResources()
            configuration.loadState(previousConfiguration)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun testAutocompleteDiscardsPendingResultsAfterDisableAndModeChanges() {
        val configuration = service<ConfigurationSettings>()
        val previousConfiguration = configuration.state
        val models = service<ModelSettings>()
        val previousModels = ModelSettingsState().apply { copyFrom(models.state) }
        val connections = service<CustomServicesSettings>().state.services
        val connection = CustomServiceSettingsState().apply {
            codeCompletionSettings.url = "https://model.internal.example/v1/chat/completions"
            codeCompletionSettings.body["model"] = "synthetic-completion"
            codeCompletionSettings.codeCompletionsEnabled = true
        }
        val configurable = ConfigurationConfigurable()
        connections.add(connection)
        try {
            configuration.loadState(ConfigurationSettingsState().apply {
                codeCompletionSettings.inlineHelpMode = InlineHelpTrigger.LINE_COMMENTS
            })
            models.setModel(FeatureType.CODE_COMPLETION, connection.id, ServiceType.CUSTOM_OPENAI)
            val trigger = settingsComponents(configurable.createComponent()!!).filterIsInstance<JComboBox<*>>()
                .single { it.getItemAt(0) is InlineHelpTrigger }
            val prefix = "class Fixture {\n    // add a field"
            val file = addSearchFile(useSearchContentRoot(), "InlineDelayFixture.java", "$prefix\n}")
            val document = requireNotNull(com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(file))
            val editors = EditorFactory.getInstance()
            val editor = editors.createEditor(document, project, file, false, EditorKind.MAIN_EDITOR)
            try {
                editor.caretModel.moveToOffset(prefix.length)
                fun receiveAfter(toggle: () -> Unit): InlineCompletionElement? {
                    val result = Channel<InlineCompletionElement>(1)
                    val sink = object : ProducerScope<InlineCompletionElement>, SendChannel<InlineCompletionElement> by result {
                        override val channel: SendChannel<InlineCompletionElement> = result
                        override val coroutineContext = EmptyCoroutineContext
                    }
                    val listener = ee.carlrobert.codegpt.codecompletions.CodeCompletionEventListener(editor, sink)
                    toggle()
                    listener.onComplete(StringBuilder("private int value;"))
                    return result.tryReceive().getOrNull()
                }

                assertNotNull("An eligible response should reach the editor", receiveAfter {})
                assertNull("Off must reject even an already queued suggestion", receiveAfter {
                    trigger.selectedItem = InlineHelpTrigger.OFF
                    configurable.apply()
                })
                trigger.selectedItem = InlineHelpTrigger.LINE_COMMENTS
                configurable.apply()
                fun toggleCompletion(action: com.intellij.openapi.actionSystem.AnAction) {
                    val event = AnActionEvent.createFromAnAction(action, null, "Test", DataContext.EMPTY_CONTEXT)
                    action.actionPerformed(event)
                }
                assertNull("A response from before Disable must be discarded even after Enable", receiveAfter {
                    toggleCompletion(ee.carlrobert.codegpt.actions.DisableCompletionsAction())
                    toggleCompletion(ee.carlrobert.codegpt.actions.EnableCompletionsAction())
                })
                assertNull("A response from the previous inline mode must be discarded", receiveAfter {
                    trigger.selectedItem = InlineHelpTrigger.SELECTION_TOOLBAR
                    configurable.apply()
                    trigger.selectedItem = InlineHelpTrigger.LINE_COMMENTS
                    configurable.apply()
                })
            } finally {
                editors.releaseEditor(editor)
            }
        } finally {
            configurable.disposeUIResources()
            configuration.loadState(previousConfiguration)
            models.loadState(previousModels)
            connections.remove(connection)
        }
    }

    fun testModelRenameSuggestionsRequireOptIn() {
        val configuration = service<ConfigurationSettings>()
        val previousConfiguration = configuration.state
        val configurable = ConfigurationConfigurable()
        try {
            configuration.loadState(ConfigurationSettingsState())
            val label = CodeGPTBundle.get("configurationConfigurable.enableMethodNameGeneration.label")
            val setting = settingsComponents(configurable.createComponent()!!)
                .filterIsInstance<javax.swing.JCheckBox>().single { it.text == label }
            assertFalse("A fresh profile must not send code for automatic rename suggestions", setting.isSelected)
            setting.isSelected = true
            configurable.apply()
            assertTrue(configuration.state.methodNameGenerationEnabled)
        } finally {
            configurable.disposeUIResources()
            configuration.loadState(previousConfiguration)
        }
    }

    private fun <T> withMainEditor(code: String, test: (Editor) -> T): T {
        val file = myFixture.configureByText("Fixture.java", code).virtualFile
        val fixtureEditor = myFixture.editor
        val factory = EditorFactory.getInstance()
        val editor = factory.createEditor(fixtureEditor.document, project, file, false, EditorKind.MAIN_EDITOR)
        return try {
            editor.caretModel.moveToOffset(fixtureEditor.caretModel.offset)
            test(editor)
        } finally {
            factory.releaseEditor(editor)
        }
    }

    fun testChatCompletionFiltersPromptEchoAndMarkdownWrappers() {
        fun parse(response: String?, chatBasedFim: Boolean = true): String {
            val mapper = com.fasterxml.jackson.databind.ObjectMapper()
            val payload = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(
                mapOf("choices" to listOf(mapOf("message" to mapOf("content" to response))))
            )
            return ee.carlrobert.codegpt.agent.clients.parseOpenAIChatCompletion(payload, chatBasedFim)
        }

        val code = "    return 42;\n    // Done"
        assertEquals(code, parse(code))
        assertEquals("", parse(null))
        assertEquals("", parse(null, chatBasedFim = false))
        assertEquals("null", parse("null"))
        assertEquals("", parse("<PREFIX>\n$code\n</PREFIX>\n<SUFFIX>\n}\n</SUFFIX>\nComplete:"))
        val bareEcho = "PREFIX\nclass Fixture {\n    // return 42\nSUFFIX\n}\n"
        assertEquals("", parse(bareEcho))
        assertEquals("", parse("PREFIX:\n$code\nSUFFIX:\n}"))
        assertEquals("", parse("```java\n${bareEcho.trimEnd()}\n```"))
        assertEquals(bareEcho, parse(bareEcho, chatBasedFim = false))
        assertEquals("return PREFIX + SUFFIX;", parse("return PREFIX + SUFFIX;"))
        assertEquals(code, parse("```java\n$code\n```"))
        assertEquals("", parse("The proposed completion is:\n```java\n$code\n```"))
        assertEquals("", parse("```java\n$code"))
        assertEquals("", parse("```java\n$code\n```\n```java\n$code\n```"))
        assertEquals("```java\n$code\n```", parse("```java\n$code\n```", chatBasedFim = false))
    }

    fun testAutocompleteInsertsCodeOnAnIndentedLineAfterALineComment() {
        val before = "class Fixture {\n    // add code here"
        val after = "\n}\n"
        myFixture.configureByText("Fixture.java", "$before<caret>$after")
        val formatter = ee.carlrobert.codegpt.codecompletions.CodeCompletionFormatter(myFixture.editor)
        val expected = "\n    private int first = 1;\n    private int second = 2;"
        assertEquals(expected, formatter.format("private int first = 1;\nprivate int second = 2;"))
        assertEquals(expected, formatter.format("\r\n    private int first = 1;\r\n    private int second = 2;"))

        val cache = project.service<ee.carlrobert.codegpt.codecompletions.CodeCompletionCacheService>()
        cache.set(cache.getKey(before, after), expected)
        assertEquals(expected, cache.getCache(before, after))
        assertNull(cache.getCache("$before\n    ", after))
    }

    fun testAutocompleteKeepsOrdinaryInlineTextAtTheCaret() {
        myFixture.configureByText("Fixture.java", "class Fixture { int value = <caret>; }")
        assertEquals("42", ee.carlrobert.codegpt.codecompletions.CodeCompletionFormatter(myFixture.editor).format("42"))

        myFixture.configureByText("Fixture.java", "class Fixture {\n    String value = \"\"\"\n        // literal<caret>\n        \"\"\";\n}")
        assertEquals(" text", ee.carlrobert.codegpt.codecompletions.CodeCompletionFormatter(myFixture.editor).format(" text"))
    }

    fun testAgentStageSeparatesSearchFromNewModelRequest() {
        var now = 0L
        val label = ee.carlrobert.codegpt.ui.RequestProgressLabel(clock = { now })
        val first = ee.carlrobert.codegpt.toolwindow.ui.ResponseMessagePanel()
        val second = ee.carlrobert.codegpt.toolwindow.ui.ResponseMessagePanel()
        fun total(seconds: String) = CodeGPTBundle.get("requestProgress.total", seconds)
        fun visibleTotals(panel: javax.swing.JPanel) = settingsComponents(panel)
            .filterIsInstance<javax.swing.JLabel>().filter { it.isVisible && it.text in listOf(total("419"), total("3"), total("<1")) }
            .map { it.text }.toList()

        label.startPrompt("Search", first::showPromptDuration)
        now = 410_000_000_000L
        label.showAgentStage("Waiting")
        assertEquals(total("410") + "  |  Waiting", label.text)
        now += 7_000_000_000L
        label.showAgentStage("Waiting")
        assertEquals(total("417") + "  |  " + CodeGPTBundle.get("requestProgress.elapsed", "Waiting", 7), label.text)
        label.showAgentStage("Waiting", restart = true)
        assertEquals(total("417") + "  |  Waiting", label.text)
        now += 2_000_000_000L
        label.clearStage()
        label.clearStage()
        assertFalse(label.isVisible)
        assertEquals(listOf(total("419")), visibleTotals(first))

        label.startPrompt("Waiting", second::showPromptDuration)
        now += 3_000_000_000L
        label.showStage("Generating")
        assertEquals(total("3") + "  |  Generating", label.text)
        label.clearStage()
        assertEquals(listOf(total("3")), visibleTotals(second))
        label.startPrompt("Retry", second::showPromptDuration)
        assertTrue(visibleTotals(second).isEmpty())
        now += 400_000_000L
        label.clearStage()
        assertEquals(listOf(total("<1")), visibleTotals(second))
        assertEquals(listOf(total("419")), visibleTotals(first))
    }

    fun testModelTimingSeparatesFirstDeltaToolTimeAndReportedOutput() {
        var now = 0L
        val run = ee.carlrobert.codegpt.toolwindow.agent.AgentRunActivity { now }
        run.begin()
        assertNull(run.modelSummary())
        run.modelStart()
        now += 250_000_000L
        run.modelDelta()
        now += 500_000_000L
        run.modelDelta()
        now += 500_000_000L
        run.modelDelta()
        now += 250_000_000L
        run.modelEnd(21, true)
        assertThat(run.modelSummary()).contains("First delta 250 ms", "20.0 tokens/s", "Model total 1500 ms")
        run.tool("fixture")
        now += 410_000_000_000L
        run.result("fixture")
        run.modelStart()
        assertThat(run.modelSummary()).contains("#2 (active) 0 ms", "First delta pending", "Model total 1500 ms")
        now += 100_000_000L
        run.modelEnd(10, true)
        assertThat(run.modelSummary()).contains("First delta n/a", "Output n/a", "Model total 1600 ms")
        run.modelStart()
        run.modelDelta()
        now += 100_000_000L
        run.modelEnd(90, true)
        assertThat(run.modelSummary()).contains("Output n/a")
        run.modelStart()
        run.modelDelta()
        now += 200_000_000L
        run.modelDelta()
        run.modelEnd(null, true)
        assertThat(run.modelSummary()).contains("Output n/a")
        run.modelStart()
        run.finish("Stopped")
        run.modelEnd(400, true)
        assertThat(run.modelSummary()).contains("interrupted", "Output n/a")
        run.begin()
        assertNull(run.modelSummary())
    }

    fun testModelProgressKeepsElapsedTimeAcrossStagesAndResetsOnStop() {
        var now = 0L
        val label = ee.carlrobert.codegpt.ui.RequestProgressLabel(clock = { now })

        assertFalse(label.isVisible)
        label.showStage("Waiting for the model…")
        assertEquals("Waiting for the model…", label.text)

        now = 5_000_000_000L
        label.showStage("Generating response…")
        assertEquals(CodeGPTBundle.get("requestProgress.elapsed", "Generating response…", 5), label.text)

        label.clearStage()
        assertFalse(label.isVisible)
        assertTrue(label.text.isEmpty())
        label.showStage("Waiting for the model…")
        assertEquals("Waiting for the model…", label.text)

        label.showStage("<html><b>Working</b></html>")
        assertNull(label.getClientProperty(javax.swing.plaf.basic.BasicHTML.propertyKey))
    }

    fun testModelProgressFinishesOnlyItsOwnRequest() {
        val progress = ee.carlrobert.codegpt.codecompletions.CompletionProgressNotifier
        val first = progress.begin(project, "Waiting for code completion…")
        val second = progress.begin(project, "Waiting for a commit message…")

        try {
            assertEquals("Waiting for a commit message…", progress.activeStatus(project))
            progress.update(project, false)
            first.close()
            assertEquals("Waiting for a commit message…", progress.activeStatus(project))
        } finally {
            first.close()
            second.close()
        }

        assertNull(progress.activeStatus(project))
    }

    fun testClosingInlineProgressCancelsTheOwnedRequest() {
        val editor = myFixture.configureByText("Progress.java", "class Progress {}").let { myFixture.editor }
        val inlay = ee.carlrobert.codegpt.inlineedit.InlineEditInlay(editor)
        try {
            val handler = inlay.javaClass.getDeclaredField("submissionHandler").apply { isAccessible = true }
                .get(inlay) as ee.carlrobert.codegpt.inlineedit.InlineEditSubmissionHandler
            val requestKey = ee.carlrobert.codegpt.inlineedit.InlineEditSearchReplaceListener.REQUEST_ID_KEY
            var cancelled = false
            editor.putUserData(requestKey, 41L)
            handler.trackRequest(41L, ee.carlrobert.codegpt.completions.CancellableRequest { cancelled = true })

            inlay.close()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(cancelled)
            assertFalse(editor.getUserData(requestKey) == 41L)
            assertNull(editor.getUserData(ee.carlrobert.codegpt.inlineedit.InlineEditInlay.INLAY_KEY))
        } finally {
            Disposer.dispose(inlay)
        }
    }

    override fun createTempDirTestFixture(): TempDirTestFixture = TempDirTestFixtureImpl()

    fun testGitCommitSummaryPreservesMultilineMessagesAndRejectsPartialRecords() {
        val first = "a".repeat(40)
        val second = "b".repeat(64)
        val summaries = GitUtil.parseCommitSummaries(listOf(
            "$first\u0000First subject\u0000First subject",
            "",
            "Details remain intact.",
            "\u0000$second\u0000Second subject\u0000Second subject",
            "\u0000"
        ))
        assertThat(summaries).containsExactly(
            GitUtil.CommitSummary(first, "First subject", "First subject\n\nDetails remain intact."),
            GitUtil.CommitSummary(second, "Second subject", "Second subject")
        )
        assertThatThrownBy { GitUtil.parseCommitSummaries(listOf("$first\u0000First subject")) }
            .isInstanceOf(VcsException::class.java)
        assertThatThrownBy { GitUtil.parseCommitSummaries(listOf("HEAD\u0000Subject\u0000Body\u0000")) }
            .isInstanceOf(VcsException::class.java)
    }

    fun testGitHistoricalPathsAllowMissingDirectoriesAndRejectProtectedPaths() {
        val access = ProjectFileAccess(project.basePath)
        val historical = "removed/subdir/Old.java"
        assertThat(access.resolveHistorical(historical)).isEqualTo(Path.of(project.basePath!!).resolve(historical))
        assertThatThrownBy { access.resolve(historical, creating = true) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { access.resolveHistorical(".idea/removed/Workspace.xml") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { access.resolveHistorical("../Outside.java") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    fun testAgentSubagentTreeCanExpandAndShowsLiveCompletionAndStop() {
        val panel = AgentToolWindowTabPanel(project, AgentSession("subagent-tree-fixture", Conversation()))
        try {
            val events = panel.javaClass.getDeclaredField("eventHandler").apply { isAccessible = true }
                .get(panel) as AgentEventHandler
            val body = ChatMessageResponseBody(project, false, testRootDisposable)
            events.setCurrentResponseBody(body)
            val first = TaskTool.Args("Inspect API", "Inspect the fixture", "explore")
            val second = TaskTool.Args("Review callers", "Review fixture callers", "general-purpose")
            events.onToolStarting("first", TaskTool.NAME, first)
            events.onToolStarting("second", TaskTool.NAME, second)
            events.onSubAgentStarted("first")
            events.onSubAgentToolStarting("first", "Read", ReadTool.Args("fixture-a.txt"))
            events.onSubAgentToolStarting("second", "Read", ReadTool.Args("fixture-b.txt"))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

            fun cards() = settingsComponents(body).filterIsInstance<ToolCallView>().map { it.getDescriptor() }.toList()
            fun links() = settingsComponents(body).filterIsInstance<ActionLink>().toList()
            assertThat(cards()).hasSize(4)
            assertThat(cards().mapNotNull { it.summary }).contains("Running · 1 tool", "Queued · 1 tool")
            var stops = 0
            events.onSubAgentControl("second", { stops++ }, { 86L })
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(settingsComponents(body).filterIsInstance<javax.swing.JLabel>().any { it.text?.contains("~86 tokens") == true })
            links().single { it.text == "Stop" }.doClick(0)
            assertEquals(1, stops)
            assertThat(cards().mapNotNull { it.summary }).contains("Stopping · 1 tool", "Running · 1 tool")
            links().first { it.text == "Hide tools" }.doClick(0)
            assertThat(cards()).hasSize(3)
            links().single { it.text == "Expand all" }.doClick(0)
            assertThat(cards()).hasSize(4)
            links().single { it.text == "Collapse all" }.doClick(0)
            assertThat(cards()).hasSize(2)
            links().single { it.text == "Expand all" }.doClick(0)

            events.onToolCompleted("first", TaskTool.NAME,
                TaskTool.Result("explore", first.description, first.prompt, "Fixture done", 100, 42))
            events.stopSubagents()
            events.onSubAgentStarted("second")
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(cards().map { it.summary }).containsExactly("Completed · 1 tool · ~42 tokens cumulative", "Stopped · 1 tool")
            assertThat(cards().first().actions).isNotEmpty()
            events.onToolStarting("limited", TaskTool.NAME, first)
            events.onSubAgentStarted("limited")
            events.onToolCompleted("limited", TaskTool.NAME, TaskTool.Result(
                "explore", first.description, first.prompt, "Incomplete: tool budget reached", 110, 1234
            ))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(cards().mapNotNull { it.summary }).anyMatch {
                it.startsWith("Incomplete") && it.contains("~1K tokens cumulative")
            }

            val status = panel.javaClass.getDeclaredField("loadingLabel").apply { isAccessible = true }
                .get(panel) as ee.carlrobert.codegpt.ui.RequestProgressLabel
            events.onHistoryCompressionStateChanged(true)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(status.isVisible)
            panel.javaClass.getDeclaredMethod("handleCancel").apply { isAccessible = true }.invoke(panel)
            events.onHistoryCompressionStateChanged(false)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertFalse(status.isVisible)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testThreadWidthDragsFromEitherSideAndRestoresAfterDocking() {
        val prefs = com.intellij.ide.util.PropertiesComponent.getInstance()
        val key = "intrapilot.layout.threadWidth"
        val old = prefs.getValue(key)
        val body = javax.swing.JPanel()
        try {
            prefs.unsetValue(key)
            val column = ee.carlrobert.codegpt.toolwindow.agent.readingColumn(body)
            fun layout(width: Int) {
                column.setSize(com.intellij.util.ui.JBUI.scale(width), 520)
                column.doLayout()
                assertTrue(kotlin.math.abs(column.width - body.width - 2 * body.x) <= 1)
            }
            fun move(side: String, delta: Int, clicks: Int = 1) {
                val handle = column.components.single { it.name == "thread.resize.$side" }
                assertTrue(handle.width > 0)
                fun send(id: Int, offset: Int) {
                    handle.dispatchEvent(java.awt.event.MouseEvent(handle, id, 1L, 0,
                        handle.width / 2 + offset, 30, clicks, false, java.awt.event.MouseEvent.BUTTON1))
                }
                send(java.awt.event.MouseEvent.MOUSE_PRESSED, 0)
                if (delta != 0) send(java.awt.event.MouseEvent.MOUSE_DRAGGED, delta)
                send(java.awt.event.MouseEvent.MOUSE_RELEASED, delta)
                column.doLayout()
            }
            layout(2000)
            val initial = body.width
            move("right", 140)
            assertTrue(body.width > initial)
            val wider = body.width
            move("left", -80)
            assertTrue(body.width > wider)
            val preferred = body.width
            layout(320)
            assertEquals(column.width, body.width)
            layout(2000)
            assertEquals(preferred, body.width)
            val restored = javax.swing.JPanel()
            ee.carlrobert.codegpt.toolwindow.agent.readingColumn(restored).apply {
                size = column.size
                doLayout()
            }
            assertEquals(preferred, restored.width)
            move("left", 0, 2)
            assertEquals(column.width - com.intellij.util.ui.JBUI.scale(10) * 2, body.width)
            move("right", 0, 2)
            assertEquals(initial, body.width)
            move("left", 1800)
            assertEquals(com.intellij.util.ui.JBUI.scale(480), body.width)
        } finally {
            prefs.setValue(key, old)
        }
    }

    fun testPromptShrinksWhenClearedAndCapsVisibleLines() {
        val field = PromptTextField(project, TagManager(), {}, {}, {}, onSubmit = {})
        field.setDisposedWith(field)
        try {
            val editor = requireNotNull(field.getEditor(true))
            val line = editor.lineHeight
            val empty = line + com.intellij.util.ui.JBUI.scale(8)
            assertEquals(empty, field.preferredSize.height)
            fun draft(text: String, lines: Int) {
                com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                    editor.document.setText(text)
                }
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                assertEquals(empty + (lines - 1) * line, field.preferredSize.height)
            }
            draft("Short", 1)
            draft("First\nSecond\n", 3)
            draft("Long\n".repeat(32), 8)
            draft("", 1)
        } finally {
            Disposer.dispose(field)
        }
    }

    fun testAgentComposerFollowsThreadWidthAndShrinksAfterLongDraft() {
        val host = ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowPanel(project)
        val prefs = com.intellij.ide.util.PropertiesComponent.getInstance()
        val key = "intrapilot.layout.threadWidth"
        val old = prefs.getValue(key)
        try {
            val input = settingsComponents(host).filterIsInstance<UserInputPanel>().single()
            val field = settingsComponents(input).filterIsInstance<PromptTextField>().single()
            field.setDisposedWith(host)
            val editor = requireNotNull(field.getEditor(true))
            fun layout(width: Int, name: String) {
                renderFixture(host, width, 760, name)
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                renderFixture(host, width, 760, name)
            }
            layout(1960, "thread")
            val startWidth = input.width
            val empty = input.height
            assertTrue("Empty composer height $empty", empty in 70..120)
            val handle = settingsComponents(host).single { it.name == "thread.resize.right" }
            for (event in listOf(java.awt.event.MouseEvent.MOUSE_PRESSED, java.awt.event.MouseEvent.MOUSE_RELEASED)) {
                handle.dispatchEvent(java.awt.event.MouseEvent(handle, event, 1L, 0, 4, 30, 2, false,
                    java.awt.event.MouseEvent.BUTTON1))
            }
            layout(1960, "expanded")
            assertTrue(input.width > startWidth)
            input.setTextAndFocus("Line\n".repeat(15))
            layout(1960, "multiline")
            assertTrue(input.height > empty)
            assertTrue(input.height <= empty + 7 * editor.lineHeight)
            field.clear()
            layout(1960, "cleared")
            assertEquals(empty, input.height)
            layout(320, "compact")
            assertTrue(input.width in 250..320)
            assertTrue(input.height < 150)
        } finally {
            prefs.setValue(key, old)
            Disposer.dispose(host)
        }
    }

    fun testAdaptiveToolWindowShowsHistoryAndDetailsBesideActiveThread() {
        val host = ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowPanel(project)
        try {
            val input = settingsComponents(host).filterIsInstance<UserInputPanel>().single()
            input.setTextAndFocus("Same text")
            for (width in listOf(320, 499, 500, 680, 899, 900, 1120, 1360, 320)) {
                renderFixture(host, width, 760, "window")
                val descendants = settingsComponents(host).toList()
                val left = descendants.firstOrNull { it.name == "agent.history" && it.isVisible }
                val right = descendants.firstOrNull { it.name == "agent.details" && it.isVisible }
                assertEquals(width >= 900, left != null)
                assertEquals(width >= 900, right != null)
                assertEquals(width >= 900, descendants.single { it.name == "agent.details.toggle" }.isVisible)
                fun position(item: java.awt.Component) =
                    javax.swing.SwingUtilities.convertRectangle(item.parent, item.bounds, host)
                val composer = position(input)
                if (left != null && right != null) {
                    assertTrue(position(left).maxX <= composer.x)
                    assertTrue(position(right).x >= composer.maxX)
                }
                assertTrue(composer.width in 201..840)
                assertEquals("Same text", input.currentPromptText())
            }
        } finally { Disposer.dispose(host) }
    }

    fun testAdaptiveAgentRetainsComposerAcrossWidthChanges() {
        val panel = AgentToolWindowTabPanel(project, AgentSession("adaptive", Conversation()))
        try {
            fun input() = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            val editor = input()
            val seed = settingsComponents(panel).filterIsInstance<javax.swing.JButton>()
                .single { it.text == "Explore this project" }
            seed.doClick(0)
            assertTrue(editor.currentPromptText().contains("Explain how"))
            assertTrue(panel.getConversation().messages.isEmpty())
            editor.setTextAndFocus("Retained draft")
            for (width in listOf(320, 420, 499, 500, 680, 899, 900, 1120, 1360, 320)) {
                val layout = ee.carlrobert.codegpt.toolwindow.agent.AgentLayout.resolve(width, false, true, true, true)
                assertEquals(width >= 500, layout.history > 0)
                assertEquals(width >= 900, layout.details > 0)
                panel.setDetailsWidth(layout.details)
                val available = width - layout.history
                renderFixture(panel, available, 740, "column")
                assertSame(editor, input())
                assertEquals("Retained draft", input().currentPromptText())
                val at = javax.swing.SwingUtilities.convertRectangle(editor.parent, editor.bounds, panel)
                assertTrue("Composer clipped at $width $at", at.width > 200 && at.x >= 0 &&
                    at.maxX <= available && at.maxY <= panel.height)
                val inspector = settingsComponents(panel).firstOrNull { it.name == "agent.details" }
                assertEquals(width >= 900, inspector?.isVisible == true)
            }
            val controller = ee.carlrobert.codegpt.toolwindow.agent.AgentLayout
            for (width in 300..1680) {
                val both = controller.resolve(width, true, true, true, true)
                assertEquals(width < 500, both.overlay)
                assertTrue(both.overlay || width - both.history - both.details >= 300)
                val empty = controller.resolve(width, false, false, false, false)
                assertEquals(0, empty.history + empty.details)
                assertEquals(0, controller.resolve(width, false, false, true, false).details)
                assertEquals(0, controller.resolve(width, false, false, false, true).history)
            }
        } finally { Disposer.dispose(panel) }
    }

    fun testCompactAndBranchAreVisibleAndEmptyContextDoesNotStartARequest() {
        val panel = AgentToolWindowTabPanel(project, AgentSession("agent-context-controls-fixture", Conversation()))
        try {
            val links = settingsComponents(panel).filterIsInstance<ActionLink>().toList()
            assertThat(links.map { it.text }).contains("Compact", "Branch", "Workspace", "Feedback", "Tasks")
            for (width in listOf(310, 520)) renderFixture(panel, width, 760, "agent")
            val more = links.single { it.text == "More" }
            val secondary = links.single { it.text == "Branch" }.parent
            assertFalse(secondary.isVisible)
            more.doClick(0)
            assertTrue(secondary.isVisible)
            for (name in listOf("Workspace", "Branch", "Tasks", "Task center", "Compact")) {
                assertNotNull(name, links.single { it.text == name }.icon)
                val row = links.single { it.text == name }.parent
                row.setSize(290, 1)
                row.setSize(290, row.preferredSize.height)
                row.doLayout()
                assertTrue(row.components.filter { it.isVisible }.all { it.y + it.height <= row.height })
            }
            links.single { it.text == "Compact" }.doClick(0)
            assertThat(settingsComponents(panel).filterIsInstance<javax.swing.JLabel>().map { it.text }.toList())
                .contains("There is no earlier context to compact.")
            assertThat(project.service<AgentService>().isSessionCompacting("agent-context-controls-fixture")).isFalse()
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testNarrowComposerKeepsSendAndStopInsideTheFooter() {
        val panel = AgentToolWindowTabPanel(project, AgentSession("narrow-footer-fixture", Conversation()))
        try {
            val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            val controls = settingsComponents(input).filterIsInstance<IconActionButton>().toList()
            val submit = controls.single { it.getClientProperty("actionCode") == "SUBMIT" }
            val stop = controls.single { it.getClientProperty("actionCode") == "STOP" }
            assertFalse(stop.isVisible)
            input.setStopEnabled(true)
            assertTrue(stop.isVisible)
            val actions = submit.parent
            val footer = actions.parent
            footer.setSize(240, 60)
            footer.doLayout()
            actions.doLayout()
            for (button in listOf(submit, stop)) {
                val bounds = javax.swing.SwingUtilities.convertRectangle(button.parent, button.bounds, footer)
                assertThat(bounds.x).isGreaterThanOrEqualTo(0)
                assertThat(bounds.x + bounds.width).isLessThanOrEqualTo(footer.width)
                assertThat(bounds.width).isPositive()
            }
            input.setStopEnabled(false)
            assertFalse(stop.isVisible)
            assertTrue(submit.isVisible)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testContextReviewIsWithTheAttachmentsAndNotTheSendButtons() {
        val panel = AgentToolWindowTabPanel(project, AgentSession("context-header-fixture", Conversation()))
        try {
            val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            val header = settingsComponents(input)
                .filterIsInstance<ee.carlrobert.codegpt.ui.textarea.header.UserInputHeaderPanel>().single()
            val review = settingsComponents(header).filterIsInstance<IconActionButton>()
                .single { it.getClientProperty("actionCode") == "REVIEW_CONTEXT" }
            assertThat(review.isVisible).isTrue()
            val findSymbol = settingsComponents(header).filterIsInstance<ActionLink>()
                .single { it.name == "FIND_JAVA_SYMBOL" }
            assertThat(findSymbol.isVisible).isTrue()
            assertThat(settingsComponents(header).filterIsInstance<IconActionButton>()
                .none { it.getClientProperty("actionCode") == "SUBMIT" }).isTrue()
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testRemoveEditorSelectionChipWhenTheEditorHasNoSelection() {
        val file = myFixture.configureByText("Selection.txt", "selection fixture").virtualFile
        val selection = myFixture.editor.selectionModel
        val panel = AgentToolWindowTabPanel(project, AgentSession("remove-selection-fixture", Conversation()))
        try {
            val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            input.setTextAndFocus("Keep this draft.")
            assertThat(selection.hasSelection()).isFalse()
            input.addContextTag(EditorSelectionTagDetails(file, selection))

            val chip = settingsComponents(input).filterIsInstance<SelectionTagPanel>().single()
            chip.components.filterIsInstance<JButton>().single().doClick(0)

            assertThat(input.getSelectedTags().filterIsInstance<EditorSelectionTagDetails>()).isEmpty()
            assertThat(settingsComponents(input).filterIsInstance<SelectionTagPanel>().toList()).isEmpty()
            assertThat(input.currentPromptText()).isEqualTo("Keep this draft.")
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testPinSelectionsAcrossFilesAndRemoveOneBeforeSending() {
        val root = useSearchContentRoot()
        val first = addSearchFile(root, "one/Example.txt", "PIN_FIRST\nREMOVED_SNIPPET\nPIN_LAST\nPRIVATE_TAIL")
        val second = addSearchFile(root, "two/Example.txt", "PIN_SECOND\nHIDDEN_TAIL")
        val panel = AgentToolWindowTabPanel(project, AgentSession("selection-pins", Conversation()))
        try {
            val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            val notifier = project.messageBus.syncPublisher(ee.carlrobert.codegpt.EditorNotifier.SelectionChange.TOPIC)
            fun select(file: VirtualFile, line: Int) {
                myFixture.openFileInEditor(file)
                val editor = myFixture.editor
                editor.selectionModel.setSelection(editor.document.getLineStartOffset(line), editor.document.getLineEndOffset(line))
                notifier.selectionChanged(editor.selectionModel, file)
            }
            fun pin() = settingsComponents(input).filterIsInstance<SelectionTagPanel>().single().doClick(0)
            select(first, 0)
            pin()
            select(first, 0)
            assertTrue(settingsComponents(input).none { it is SelectionTagPanel })
            select(first, 1)
            pin()
            select(first, 2)
            pin()
            select(second, 0)
            pin()
            myFixture.editor.selectionModel.removeSelection()
            notifier.selectionChanged(myFixture.editor.selectionModel, second)
            val snippets = input.getSelectedTags().filterIsInstance<SelectionTagDetails>()
            assertEquals(4, snippets.size)
            assertEquals(listOf(1..1, 2..2, 3..3, 1..1), snippets.map { it.lines })
            settingsComponents(input).filterIsInstance<TagPanel>().single {
                (it.tagDetails as? SelectionTagDetails)?.selectedText == "REMOVED_SNIPPET"
            }.onClose()
            val request = MessageWithContext("Compare the selections.", input.getSelectedTags())
            val chat = ee.carlrobert.codegpt.toolwindow.chat.MessageBuilder(project, request.text)
                .withTags(request.tags).build().prompt.orEmpty()
            val agent = captureAgentTurn(request).joinToString { it.content }
            for (body in listOf(chat, agent)) {
                assertThat(body).contains("PIN_FIRST", "PIN_LAST", "PIN_SECOND")
                    .doesNotContain("REMOVED_SNIPPET", "PRIVATE_TAIL", "HIDDEN_TAIL")
            }
        } finally {
            Disposer.dispose(panel)
        }
    }

    private fun pickerRoot(): Path {
        // Windows can place the default fixture below hidden AppData, which the picker excludes.
        val parent = Files.createDirectories(Path.of("build", "picker-tests").toAbsolutePath())
        val root = com.intellij.openapi.util.io.FileUtil.createTempDirectory(parent.toFile(), "picker", null, true)
        val folder = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(root))
        PsiTestUtil.addContentRoot(myFixture.module, folder)
        return root.toPath()
    }

    fun testFilePickerSkipsBlankSearchAndBoundsBackgroundWork() {
        val root = pickerRoot()
        val file = addSearchFile(root, "visible/TestPick.txt", "sample")
        val hidden = addSearchFile(root, ".hidden/TestPick.txt", "hidden")
        assertFalse(file.isHiddenFileOrInHiddenDirectory())
        assertTrue(hidden.isHiddenFileOrInHiddenDirectory())
        val queries = mutableListOf<String>()
        val provider = object : FileSearchProvider {
            override suspend fun search(searchText: String, limit: Int): List<FileSearchCandidate> {
                check(!javax.swing.SwingUtilities.isEventDispatchThread())
                check(limit in 1..200)
                queries.add(searchText)
                return listOf(file, hidden).map { FileSearchCandidate(it, FileSearchSource.NATIVE) }
            }
        }
        val tags = TagManager()
        val group = FilesGroupItem(project, tags, provider)
        fun lookup(query: String) = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { group.getLookupItems(query) }
        }).filterIsInstance<FileActionItem>()
        lookup("")
        assertTrue(queries.isEmpty())
        assertEquals(1, lookup("TestPick").size)
        assertEquals(listOf("TestPick", "TestPick/"), queries)
        tags.addTag(ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails(file))
        assertTrue(lookup("TestPick").isEmpty())
    }

    fun testPickerRespectsHiddenPathsInsideAnOpenedWorktree() {
        val base = useSearchContentRoot()
        val visible = addSearchFile(base, ".intrapilot/worktrees/root/feature/src/Example.java", "class Example {}")
        val hidden = addSearchFile(base, ".intrapilot/worktrees/root/feature/.private/notes.txt", "fixture")
        val opened = visible.parent.parent.path
        assertTrue(visible.isHiddenFileOrInHiddenDirectory())
        assertFalse(visible.isHiddenFileOrInHiddenDirectory(opened))
        assertTrue(hidden.isHiddenFileOrInHiddenDirectory(opened))
    }

    fun testFilePickerFindsIndexedFilesAndFoldersWithoutWalkingProject() {
        val file = addSearchFile(pickerRoot(), "stuff/PickerExampleFolder/UniquePickerFile.java", "class Sample {}")
        assertFalse(file.isHiddenFileOrInHiddenDirectory())
        val group = FilesGroupItem(project, TagManager())
        fun lookup(query: String) = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { group.getLookupItems(query) }
        })
        assertTrue("missing indexed file", lookup("UniquePickerFile").filterIsInstance<FileActionItem>()
            .any { it.displayName == file.name })
        for (query in listOf("PickerExampleFolder", "stuff/PickerEx")) {
            assertTrue("missing folder for $query", lookup(query).filterIsInstance<FolderActionItem>()
                .any { it.folder == file.parent })
        }
    }

    fun testExplicitSelectionAttachmentUsesItsOwnSnapshot() {
        val root = useSearchContentRoot()
        val first = addSearchFile(root, "SelectionFirst.txt", "FIRST_WITNESS")
        val second = addSearchFile(root, "SelectionSecond.txt", "SECOND_WITNESS")
        myFixture.openFileInEditor(first)
        val originalSelection = myFixture.editor.selectionModel
        originalSelection.setSelection(0, "FIRST_WITNESS".length)
        val tag = SelectionTagDetails(first, originalSelection)
        originalSelection.removeSelection()
        myFixture.openFileInEditor(second)
        myFixture.editor.selectionModel.setSelection(0, "SECOND_WITNESS".length)

        val context = StringBuilder()
        TagProcessorFactory.getProcessor(project, tag)
            .process(ee.carlrobert.codegpt.conversations.message.Message(""), context)

        assertThat(context.toString()).contains(first.path, "FIRST_WITNESS").doesNotContain("SECOND_WITNESS")
    }

    fun testCodeBlockReleasesReplacedAndClosedEditors() {
        val owner = Disposer.newDisposable()
        val segment = ee.carlrobert.codegpt.toolwindow.chat.parser.Code("int n = 1;", "java", null)
        val panel = ee.carlrobert.codegpt.toolwindow.chat.editor.ResponseEditorPanel(project, segment, true, true, owner)
        val first = requireNotNull(panel.getEditor())
        try {
            panel.replaceEditorWithSegment(segment.copy(content = "int n = 2;"))
            assertTrue(first.isDisposed)
            assertFalse(requireNotNull(panel.getEditor()).isDisposed)
        } finally {
            val current = requireNotNull(panel.getEditor())
            Disposer.dispose(owner)
            assertTrue(current.isDisposed)
        }
    }

    fun testPromptActionsUseTheSelectedTurnAndSurviveHttp400() {
        val first = PromptMessage.User("duplicate", RequestMetaInfo.Empty)
        val firstResponse = PromptMessage.Assistant("Earlier answer", ResponseMetaInfo.Empty)
        val last = PromptMessage.User("duplicate", RequestMetaInfo.Empty)
        val lastResponse = PromptMessage.Assistant("Later answer", ResponseMetaInfo.Empty)
        val history = listOf(first, firstResponse, last, lastResponse)
        assertThat(historyThroughPrompts(history, null, 1)).containsExactly(first, firstResponse)

        val session = AgentSession(
            "prompt-actions-fixture",
            AgentCheckpointConversationMapper.toConversation(history, null),
            seededMessageHistory = history
        )
        val model = service<ModelSettings>()
        val previousSettings = ModelSettingsState().apply { copyFrom(model.state) }
        val services = service<CustomServicesSettings>().state.services
        val fixtureModel = CustomServiceSettingsState().apply {
            name = "Prompt actions fixture"
            chatCompletionSettings.body["model"] = "synthetic-model"
        }
        services.add(fixtureModel)
        model.setModel(FeatureType.AGENT, fixtureModel.id, ServiceType.CUSTOM_OPENAI)
        session.pinnedContext = "Fixture pin"
        val panel = AgentToolWindowTabPanel(project, session)
        try {
            fun buttons(code: String) = settingsComponents(panel).filterIsInstance<IconActionButton>()
                .filter { it.getClientProperty("actionCode") == code }.toList()
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (buttons("EDIT_PROMPT").size < 2 && System.nanoTime() < deadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                Thread.sleep(10)
            }
            assertThat(buttons("EDIT_PROMPT")).hasSize(2)
            // The source panel is intentionally not registered with AgentService.
            val root = useSearchContentRoot()
            val source = addSearchFile(root, "EditRange.java", "OUTSIDE_EDIT_RANGE\nRETAINED_EDIT_RANGE")
            val included = addSearchFile(root, "EditIncluded.txt", "EDIT_FILE_WITNESS")
            myFixture.openFileInEditor(source)
            val editor = myFixture.editor
            editor.selectionModel.setSelection(editor.document.getLineStartOffset(1), editor.document.textLength)
            val selected = EditorSelectionTagDetails(source, editor.selectionModel)
            val attached = ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails(included)
            panel.submitMessage(MessageWithContext("Fix rejected prompt", listOf(selected, attached)))
            editor.selectionModel.removeSelection()
            attached.selected = false
            val events = panel.javaClass.getDeclaredField("eventHandler").apply { isAccessible = true }
                .get(panel) as AgentEventHandler
            events.onAgentException(ServiceType.CUSTOM_OPENAI, KoogHttpClientException("bad request", 400, null, null, null))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

            fun menuItems(code: String) = settingsComponents(panel)
                .filterIsInstance<ee.carlrobert.codegpt.toolwindow.ui.UserMessagePanel>()
                .flatMap { it.createMessageMenu().components.asSequence() }
                .filterIsInstance<javax.swing.JMenuItem>()
                .filter { it.getClientProperty("actionCode") == code }.toList()
            assertThat(buttons("EDIT_PROMPT")).hasSize(3)
            assertThat(buttons("MESSAGE_MORE")).hasSize(3)
            for (code in listOf("BRANCH_PROMPT", "REPLY_PROMPT", "PIN_AGENT_CONTEXT", "SUMMARIZE_RANGE", "UNDO_PROMPT", "REDO_PROMPT")) {
                assertThat(menuItems(code)).hasSize(3)
            }
            val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            input.setTextAndFocus("Check this.")
            menuItems("REPLY_PROMPT").first().doClick(0)
            assertThat(input.currentPromptText()).isEqualTo("> duplicate\n\nCheck this.")

            val manager = project.service<AgentToolWindowContentManager>()
            session.modelChoice.selectionId = fixtureModel.id
            session.delegation = ee.carlrobert.codegpt.agent.Delegation(allowed = setOf("explore"))
            SessionWriteScope.set(project, session.sessionId, emptyList())
            menuItems("BRANCH_PROMPT").first().doClick(0)
            val branched = awaitPromptBranch(manager, session.sessionId)
            assertThat(manager.getSession(branched.getSessionId())?.seededMessageHistory)
                .containsExactly(first, firstResponse)
            assertEquals(fixtureModel.id, branched.getAgentSession().modelChoice.selectionId)
            assertEquals("Fixture pin", branched.getAgentSession().pinnedContext)
            val branchedId = branched.getSessionId()
            assertEquals(session.delegation, branched.getAgentSession().delegation)
            assertEquals(emptySet<String>(), SessionWriteScope.get(project, branchedId))

            input.clearText()
            buttons("EDIT_PROMPT").last().click()
            val inline = settingsComponents(panel).filterIsInstance<javax.swing.JTextArea>()
                .single { it.isEditable && it.text == "Fix rejected prompt" }
            assertSame(branched, manager.getActiveTabPanel())
            inline.text = "Edit not submitted"
            settingsComponents(panel).filterIsInstance<JButton>().single { it.text == "Cancel" }.doClick(0)
            menuItems("BRANCH_PROMPT").last().doClick(0)
            val edited = awaitPromptBranch(manager, branchedId)
            val editInput = settingsComponents(edited).filterIsInstance<UserInputPanel>().single()
            assertThat(editInput.currentPromptText()).isEqualTo("Fix rejected prompt")
            val tags = editInput.getSelectedTags()
            assertThat(tags).hasSize(2)
            val editedContext = ee.carlrobert.codegpt.agent.strategy.buildTagContext(project, tags)
            assertThat(editedContext).contains("RETAINED_EDIT_RANGE", "EDIT_FILE_WITNESS", "Selected lines 2-2")
                .doesNotContain("OUTSIDE_EDIT_RANGE")
            editInput.tagManager.remove(tags.filterIsInstance<SelectionTagDetails>().single())
            assertThat(editInput.getSelectedTags()).hasSize(1)
            assertThat(manager.getSession(edited.getSessionId())?.seededMessageHistory)
                .containsExactlyElementsOf(history)
            assertThat(session.conversation.messages.map { it.response }).containsExactly("Earlier answer", "Later answer")

            manager.getTabbedPane().closeSession(branchedId)
            manager.getTabbedPane().closeSession(edited.getSessionId())
        } finally {
            Disposer.dispose(panel)
            services.remove(fixtureModel)
            model.loadState(previousSettings)
        }
    }

    private fun awaitPromptBranch(manager: AgentToolWindowContentManager, originalId: String): AgentToolWindowTabPanel {
        val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < end) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            manager.getActiveTabPanel()?.takeIf { it.getSessionId() != originalId }?.let { return it }
            Thread.sleep(10)
        }
        error("Prompt action did not open the new Agent tab")
    }

    fun testStopHidesTheLiveTaskList() {
        val panel = AgentToolWindowTabPanel(project, AgentSession("stop-live-tasks", Conversation()))
        try {
            val events = panel.javaClass.getDeclaredField("eventHandler").apply {
                isAccessible = true
            }.get(panel) as AgentEventHandler
            val tasks = panel.javaClass.getDeclaredField("todoListPanel").apply {
                isAccessible = true
            }.get(panel) as TodoListPanel
            val stop = panel.javaClass.getDeclaredMethod("handleCancel").apply {
                isAccessible = true
            }
            val todo = TodoWriteTool.TodoItem(
                "Check fixture", TodoWriteTool.TodoStatus.IN_PROGRESS, "Checking fixture"
            )

            events.onToolStarting("todo-fixture", TodoWriteTool.NAME, TodoWriteTool.Args("Check fixture", listOf(todo)))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(tasks.isVisible).isTrue()

            val body = ChatMessageResponseBody(project, false, testRootDisposable)
            events.setCurrentResponseBody(body)
            events.onThinkingDelta("Checking the current task")
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            val first = thinkingPanels(body).single()
            assertThat(first.isFinished()).isFalse()
            events.onRetry(2, 5)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(first.isFinished()).isTrue()

            events.onThinkingDelta("Checking again")
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            val stage = thinkingPanels(body).last()
            assertThat(stage).isNotSameAs(first)
            assertThat(stage.isFinished()).isFalse()
            stop.invoke(panel)
            events.onThinkingDelta("Late chunk")
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(tasks.isVisible).isFalse()
            assertThat(stage.isFinished()).isTrue()
            assertThat(thinkingPanels(body)).containsExactly(first, stage)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testLiveThinkingStartsAFreshVisibleStageAfterATool() {
        val body = ChatMessageResponseBody(project, false, testRootDisposable)
        body.appendThinking("Looking for the declaration")
        val first = thinkingPanels(body).single()
        assertThat(first.isFinished()).isFalse()
        body.addToolStatusPanel(JPanel())
        assertThat(first.isFinished()).describedAs("A tool closes the preceding Thinking stage").isTrue()

        body.appendThinkingDelta("Checking")
        body.appendThinkingDelta(" the tool result")
        val second = thinkingPanels(body).last()
        assertThat(thinkingPanels(body)).hasSize(2)
        assertThat(second.isFinished()).isFalse()
        assertThat((second.getComponent(0) as JToggleButton).isSelected).isTrue()
        val content = second.getComponent(1) as JPanel
        assertThat((content.getComponent(0) as javax.swing.JEditorPane).text).contains("Checking the tool result")
        body.updateMessage("The declaration was found.")
        assertThat(second.isFinished()).isTrue()
    }

    private fun thinkingPanels(component: Component): List<ThoughtProcessPanel> = when (component) {
        is ThoughtProcessPanel -> listOf(component)
        is Container -> component.components.flatMap(::thinkingPanels)
        else -> emptyList()
    }

    fun testAgentQueueControlsSelectByIdAndWaitForCleanup() {
        val model = service<ModelSettings>()
        val previous = ModelSettingsState().apply { copyFrom(model.state) }
        val services = service<CustomServicesSettings>().state.services
        val fixture = CustomServiceSettingsState().apply {
            name = "Queue fixture"
            chatCompletionSettings.body["model"] = "synthetic-model"
        }
        services.add(fixture)
        model.setModel(FeatureType.AGENT, fixture.id, ServiceType.CUSTOM_OPENAI)
        val id = "queue-controls"
        val panel = AgentToolWindowTabPanel(project, AgentSession(id, Conversation()))
        val agent = project.service<AgentService>()
        @Suppress("UNCHECKED_CAST")
        val jobs = agent.javaClass.getDeclaredField("sessionJobs").apply { isAccessible = true }
            .get(agent) as MutableMap<String, kotlinx.coroutines.Job>
        val running = kotlinx.coroutines.Job()
        jobs[id] = running
        try {
            fun pending() = agent.getPendingMessages(id).filter { it.uiVisible }
            fun links(text: String) = settingsComponents(panel).filterIsInstance<ActionLink>()
                .filter { it.text == text }.toList()
            val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            input.setStopEnabled(true)
            input.submitEditedPrompt("guide the current turn")
            val guidance = pending().single()
            assertTrue(guidance.steer)
            assertEquals("guide the current turn", guidance.text)
            assertEquals("", input.currentPromptText())
            links("Separate").single().doClick(0)
            assertFalse(guidance.steer)
            links("Remove").single().doClick(0)
            assertTrue(pending().isEmpty())
            val file = addSearchFile(useSearchContentRoot(), "queued/Example.txt", "ATTACHMENT")
            val tag = ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails(file)
            panel.submitMessage(MessageWithContext("same"))
            panel.submitMessage(MessageWithContext("same", listOf(tag)))
            tag.selected = false
            panel.submitMessage(MessageWithContext("keep"))
            panel.submitMessage(MessageWithContext("priority", pinnedContext = "PIN"))
            val original = pending()
            assertThat(original).hasSize(4)
            links("Steer")[0].doClick(0)
            assertTrue(original.first().steer)
            links("Separate").single().doClick(0)
            assertTrue(original.none { it.steer })
            assertEquals(4, links("Steer").size)
            val stale = links("Stop and run")[0]
            links("Remove")[0].doClick(0)
            assertThat(pending()).containsExactlyElementsOf(original.drop(1))
            stale.doClick(0)
            assertFalse(running.isCancelled)
            input.setTextAndFocus("unsent")
            links("Take back")[0].doClick(0)
            assertEquals("unsent", input.currentPromptText())
            assertEquals(3, pending().size)
            input.clearText()
            links("Take back")[0].doClick(0)
            assertEquals("same", input.currentPromptText())
            assertTrue(input.getSelectedTags().filterIsInstance<ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails>()
                .any { it.virtualFile == file })
            assertThat(pending()).containsExactly(original[2], original[3])
            agent.addToQueue(MessageWithContext("internal", uiVisible = false), id)
            val events = panel.javaClass.getDeclaredField("eventHandler").apply { isAccessible = true }
                .get(panel) as AgentEventHandler
            events.onQueuedMessagesResolved(null)
            assertEquals(2, links("Stop and run").size)
            assertFalse(agent.interruptForQueuedTurn("another-session", original[3].id))
            links("Stop and run").last().doClick(0)
            assertTrue(running.isCancelled)
            assertTrue(agent.isSessionRunning(id))
            assertThat(agent.getPendingMessages(id)).containsExactly(original[3], original[2])
            val unrelated = kotlinx.coroutines.Job().apply { complete() }
            assertNull(agent.finishAndTakeNext(id, unrelated))
            val selected = requireNotNull(agent.finishAndTakeNext(id, running))
            assertSame(original[3], selected)
            assertEquals("PIN", selected.pinnedContext)
            assertNull(agent.finishAndTakeNext(id, running))
            events.onQueuedMessagesResolved(selected)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(1, links("Stop and run").size)
            assertThat(pending()).containsExactly(original[2])
            assertEquals("same", input.currentPromptText())
            links("Remove").single().doClick(0)
            assertThat(links("Stop and run")).isEmpty()
            assertThat(pending()).isEmpty()
        } finally {
            Disposer.dispose(panel)
            services.remove(fixture)
            model.loadState(previous)
        }
    }

    fun testStopDiscardsOnlyTheSelectedSessionsQueuedMessages() {
        val service = project.service<AgentService>()
        val stopped = "stop-queued-turn-fixture"
        val other = "other-queued-turn-fixture"
        try {
            service.addToQueue(MessageWithContext("Discard this turn"), stopped)
            service.addToQueue(MessageWithContext("Keep this turn"), other)

            service.cancelCurrentRun(stopped)

            assertThat(service.getPendingMessages(stopped)).isEmpty()
            assertThat(service.getPendingMessages(other).map { it.text }).containsExactly("Keep this turn")
            service.addToQueue(MessageWithContext("New turn after Stop"), stopped)
            assertThat(service.getPendingMessages(stopped).map { it.text }).containsExactly("New turn after Stop")
        } finally {
            service.removeSession(stopped)
            service.removeSession(other)
        }
    }

    fun testJavaContextReadsPhysicalSource() {
        val file = myFixture.addFileToProject(
            "Fixture.java",
            "class Fixture { String sample() { return String.valueOf(42); } }"
        ) as PsiJavaFile
        assertThat(ModelFileAccess.isAllowed(file.virtualFile)).isTrue()
        val method = file.classes.single().methods.single()

        val context = JavaContextFinder().findRelevantElements(method, method)

        assertThat(context.map { it.text }).contains("String", "String.valueOf(42)")
    }

    fun testChatHistoryLazilyBuildsAndRemovesOnlyOneRow() {
        val list = ChatHistoryListPanel(HistoryFolders.forProject(project))
        val rows = List(500) { Conversation().apply { title = "History $it" } }
        list.setConversations(rows)
        fun cards() = settingsComponents(list).filterIsInstance<ChatHistoryItemPanel>().toList()
        val initial = cards()
        assertEquals(20, initial.size)
        list.setSelectedConversation(rows[2])
        list.removeConversation(rows[2].id)
        val remaining = cards()
        assertEquals(20, remaining.size)
        assertSame(initial[0], remaining[0])
        assertSame(initial[3], remaining[2])
        assertFalse(remaining.contains(initial[2]))
        list.setConversations(listOf(rows.last()))
        list.removeConversation(rows.last().id)
        assertTrue(cards().isEmpty())
    }

    fun testAgentHistoryKeepsRowsDuringReloadAndIgnoresStalePage() {
        val rows = List(12) { index ->
            val id = "thread-$index"
            AgentHistoryThreadSummary(id, ee.carlrobert.codegpt.agent.history.CheckpointRef(id, "one"),
                kotlin.time.Instant.fromEpochMilliseconds(index.toLong()),
                ee.carlrobert.codegpt.agent.history.ThreadStatus.COMPLETED, 1, id, "")
        }
        val panel = AgentHistoryListPanel(HistoryFolders.forProject(project))
        var result: ((List<AgentHistoryThreadSummary>, Boolean, Int) -> Unit)? = null
        panel.onLoadPage = { _, _, _, callback -> result = callback }
        panel.reload()
        panel.showInitialRows(rows.take(5))
        val list = settingsComponents(panel).filterIsInstance<javax.swing.JList<*>>().single()
        assertEquals(5, list.model.size)
        requireNotNull(result)(rows, false, rows.size)
        list.selectedIndex = 4
        panel.reload()
        assertEquals(12, list.model.size)
        val stale = requireNotNull(result)
        panel.removeThread(rows[4].agentId)
        stale(rows, false, rows.size)
        assertEquals(11, list.model.size)
        assertSame(rows[5], list.selectedValue)
        requireNotNull(result)(rows - rows[4], false, 11)
        panel.reload()
        requireNotNull(result)(emptyList(), false, -1)
        assertEquals(11, list.model.size)
        assertSame(rows[5], list.model.getElementAt(4))
    }

    fun testPreviousChatsStoresTabTitleAcrossCheckpoints() {
        val history = project.service<AgentCheckpointHistoryService>()
        val id = java.util.UUID.randomUUID().toString()
        runBlocking {
            suspend fun save(turn: Long) {
                history.checkpointStorage.saveCheckpoint(id, ai.koog.agents.snapshot.feature.AgentCheckpointData(
                    checkpointId = "turn-$turn", createdAt = kotlin.time.Instant.fromEpochMilliseconds(turn),
                    nodePath = "$id/single_run/__finish__", lastOutput = ai.koog.serialization.JSONObject(emptyMap()),
                    messageHistory = listOf(PromptMessage.User("detail $turn", RequestMetaInfo.Empty),
                        PromptMessage.Assistant("Result $turn", ResponseMetaInfo.Empty)), version = 0
                ))
            }
            try {
                save(1)
                assertEquals("detail 1", history.listThreads().single { it.agentId == id }.title)
                history.rememberTitle(id, "Agent 2", manual = false)
                assertEquals("Agent 2", history.listThreads().single { it.agentId == id }.title)
                history.rememberTitle(id, "Audit notes", manual = true)
                history.rememberTitle(id, "Latest task", manual = false)
                save(2)
                val restored = AgentCheckpointHistoryService(project)
                restored.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(history.getState()),
                    AgentCheckpointHistoryService.TabTitles::class.java))
                val row = restored.listThreads().single { it.agentId == id }
                assertTrue(restored.manuallyNamed(id))
                assertEquals("Audit notes", row.title)
                assertEquals("Result 2", row.preview)
                for (query in listOf("AUDIT", "detail 2", "result 2")) {
                    assertEquals(row, restored.page(listOf(row), query, 0, 5).items.single())
                }
                history.setArchived(id, true)
                assertEquals(row.title, history.listThreads(archived = true).single { it.agentId == id }.title)
            } finally {
                history.permanentlyDelete(id)
            }
            assertNull(history.tabTitle(id))
        }
    }

    fun testManualTabRenameSurvivesReopenAndAutomaticUpdates() {
        val manager = project.service<AgentToolWindowContentManager>()
        val tabs = manager.getTabbedPane()
        val history = project.service<AgentCheckpointHistoryService>()
        val saved = history.getState()
        val id = java.util.UUID.randomUUID().toString()
        val session = manager.createNewAgentTab().getAgentSession()
        var reopened: AgentSession? = null
        try {
            tabs.renameTab(tabs.selectedIndex, "Audit 1")
            manager.setAgentId(session.sessionId, id)
            manager.renameTab(session.sessionId, "Generated 1")
            assertEquals("Audit 1", history.tabTitle(id))
            tabs.renameTab(tabs.selectedIndex, "Review 202612171200")
            assertEquals("Review 202612171200", history.tabTitle(id))
            tabs.closeSession(session.sessionId)
            val ref = ee.carlrobert.codegpt.agent.history.CheckpointRef(id, "fixture")
            val row = AgentHistoryThreadSummary(id, ref, kotlin.time.Instant.fromEpochMilliseconds(1),
                ee.carlrobert.codegpt.agent.history.ThreadStatus.COMPLETED, 1, "stale", "answer")
            val restored = manager.openCheckpointConversation(row, Conversation(), ref,
                ee.carlrobert.codegpt.agent.AgentProjectRuleSource.AGENTS).getAgentSession()
            reopened = restored
            manager.renameTab(restored.sessionId, "New task")
            assertEquals("Review 202612171200", tabs.tryFindTabTitle(restored.sessionId).get())
            val other = manager.createNewAgentTab().getAgentSession()
            try {
                manager.setAgentId(other.sessionId, id + "-other")
                assertEquals(other.displayName, history.tabTitle(id + "-other"))
                manager.renameTab(other.sessionId, "Plan 202612171200")
                assertEquals("Plan 202612171200", tabs.tryFindTabTitle(other.sessionId).get())
                assertEquals("Plan 202612171200", history.tabTitle(id + "-other"))
            } finally {
                tabs.closeSession(other.sessionId)
            }
        } finally {
            tabs.closeSession(session.sessionId)
            reopened?.let { tabs.closeSession(it.sessionId) }
            history.loadState(saved)
        }
    }

    fun testTemporaryAgentKeepsItsNameInMemoryOnly() {
        val manager = project.service<AgentToolWindowContentManager>()
        val tabs = manager.getTabbedPane()
        val session = manager.createNewAgentTab(temporary = true).getAgentSession()
        val id = requireNotNull(session.temporaryAgentId)
        try {
            manager.setAgentId(session.sessionId, id)
            tabs.renameTab(tabs.selectedIndex, "Transient fixture")
            manager.renameTab(session.sessionId, "New task")
            assertEquals("Transient fixture", session.displayName)
            assertNull(project.service<AgentCheckpointHistoryService>().tabTitle(id))
        } finally {
            tabs.closeSession(session.sessionId)
        }
    }

    fun testCheckpointSummaryRefreshAndArchive() {
        val service = project.service<AgentCheckpointHistoryService>()
        val prefix = "fixture-" + java.util.UUID.randomUUID()
        val ids = List(7) { "$prefix-$it" }
        runBlocking {
            suspend fun save(id: String, index: Long) {
                service.checkpointStorage.saveCheckpoint(id, ai.koog.agents.snapshot.feature.AgentCheckpointData(
                    checkpointId = "checkpoint-$index", createdAt = kotlin.time.Instant.fromEpochMilliseconds(index),
                    nodePath = "$id/single_run/__finish__", lastOutput = ai.koog.serialization.JSONObject(emptyMap()),
                    messageHistory = listOf(PromptMessage.User(id, RequestMetaInfo.Empty),
                        PromptMessage.Assistant("Summary $index", ResponseMetaInfo.Empty)), version = 0
                ))
            }
            try {
                ids.forEachIndexed { index, id -> save(id, index.toLong()) }
                var early = 0
                val all = service.listThreads(onFirstRows = { early = it.size })
                assertEquals(5, early)
                assertEquals(7, service.page(all, prefix, 0, 3).total)
                assertEquals(3, service.page(all, prefix, 3, 3).items.size)
                val first = ids.first()
                service.setPinned(first, true)
                assertTrue(service.listThreads().single { it.agentId == first }.pinned)
                save(first, 42)
                assertEquals("Summary 42", service.listThreads().single { it.agentId == first }.preview)
                service.setArchived(first, true)
                assertFalse(service.listThreads().any { it.agentId == first })
                assertTrue(service.listThreads(archived = true).any { it.agentId == first })
                service.permanentlyDelete(first)
                assertFalse(service.listThreads(archived = true).any { it.agentId == first })
                assertEquals(6, service.page(service.listThreads(), prefix, 0, 50).total)
            } finally {
                ids.forEach { service.permanentlyDelete(it) }
            }
        }
    }

    fun testMonitorAndManualCompactionRetention() {
        var nanos = 0L
        val run = ee.carlrobert.codegpt.toolwindow.agent.AgentRunActivity { nanos }
        run.begin()
        run.child()
        run.tool("fixture")
        nanos = 2_000_000L
        run.result("fixture")
        run.output(50)
        assertThat(run.summary("Approval", 120)).contains("Approval", "First text 2 ms", "1 tools (2 ms)", "120 context tokens")
        run.finish("Completed")
        nanos = 3_000_000L
        assertThat(run.summary(null, 1)).startsWith("Completed  |  2 ms")
        run.begin()
        assertThat(run.summary(null, 0)).contains("0 tools", "0 subagents")
        val messages = (1..5).flatMap { number ->
            listOf(PromptMessage.User("prompt-$number", RequestMetaInfo.Empty),
                PromptMessage.Assistant("text".repeat(100), ResponseMetaInfo.Empty))
        }
        val plan = ee.carlrobert.codegpt.agent.history.AgentContextCompaction.plan(messages, 4096, keepRecent = 3)
        assertThat(plan!!.withSummary("Short summary")!!.drop(1)).containsExactlyElementsOf(messages.takeLast(6))
    }

    fun testChatEditBranchAndUnsavedPromptBoundaries() {
        withConversations { service, _ ->
            val source = service.startConversation(project, true)
            val first = ee.carlrobert.codegpt.conversations.message.Message("first", "answer")
            val second = ee.carlrobert.codegpt.conversations.message.Message("second", "next")
            val failed = ee.carlrobert.codegpt.conversations.message.Message("failed")
            source.addMessage(first)
            source.addMessage(second)
            val edited = service.draftBefore(source, second.id, -1).orElseThrow()
            assertTrue(edited.isTemporary)
            assertEquals(listOf("first"), edited.messages.map { it.prompt })
            edited.messages.first().prompt = "changed"
            assertEquals("first", source.messages.first().prompt)
            assertEquals(2, service.branchAt(source, second.id).orElseThrow().messages.size)
            assertEquals(1, service.draftBefore(source, failed.id, 1).orElseThrow().messages.size)
            assertFalse(service.draftBefore(source, failed.id, -1).isPresent)
            assertTrue(service.draftBefore(source, first.id, -1).orElseThrow().messages.isEmpty())
        }
    }

    private fun approvedLinkHooks() = HookManager(project,object : AgentEvents {
        override fun onQueuedMessagesResolved(message: MessageWithContext?) = Unit
        override suspend fun checkToolAccess(request: ToolApprovalRequest): Boolean =
            request.operation?.tool == "ReadInternalLinks"
    })

    fun testQuestionDefaultAndInternalSearchApproval() {
        val question = """{"header":"Scope","question":"Which one?","options":[{"label":"A","description":"First"},{"label":"B","description":"Second"}]}"""
        val events = object : AgentEvents {
            override fun onQueuedMessagesResolved(message: MessageWithContext?) = Unit
            var granted = false
            var approvals = 0
            override suspend fun checkToolAccess(request: ToolApprovalRequest): Boolean {
                approvals++
                assertEquals("SearchInternal", request.operation?.tool)
                return granted
            }
        }
        val hooks = HookManager(project, events)
        val ask = AskUserQuestionTool(project.basePath.orEmpty(), "question", hooks, events)
        val multi = question.dropLast(1) + ""","multiSelect":true}"""
        val json = koogJsonSerializer.decodeJSONElementFromString("""{"questions":[$question,$multi]}""") as ai.koog.serialization.JSONObject
        val args = ask.decodeArgs(json, koogJsonSerializer)
        assertEquals(listOf(false, true), args.questions.map { it.multiSelect })
        val connection = IntegrationConnection(enabled = true, searchSpace = true)
        var calls = 0
        val search = SearchInternalTool(project, "search", hooks, mapOf(IntegrationProvider.CONFLUENCE to connection)) {
            provider, saved, query, repo ->
            calls++
            assertEquals(IntegrationProvider.CONFLUENCE, provider)
            assertEquals(connection, saved)
            assertEquals("guide", query)
            assertEquals("", repo)
            "Page 42"
        }
        val term = SearchInternalTool.Args("Confluence", "guide")
        runBlocking {
            search.execute(term.copy(query = "file:///outside"))
            search.execute(term.copy(provider = "GitHub"))
            assertEquals(0, events.approvals)
            assertTrue(search.execute(term).contains("denied"))
            assertEquals(0, calls)
            events.granted = true
            assertEquals("Page 42", search.execute(term))
            assertEquals(1, calls)
            assertEquals(2, events.approvals)
        }
    }

    fun testLocalPromptSoundChoicesAndDistinctTones() {
        val state = ee.carlrobert.codegpt.settings.GeneralSettings.getCurrentState()
        val original = PromptSound.entries.map { it.enabled(state) }
        val originalClassic = state.isClassicSounds
        assertFalse(ee.carlrobert.codegpt.settings.GeneralSettingsState().isClassicSounds)
        val settings = GeneralSettingsConfigurable()
        val view = requireNotNull(settings.createComponent())
        val profile = settingsComponents(view).filterIsInstance<JComboBox<*>>()
            .single { it.itemCount == 2 && it.getItemAt(0) == "Herdr" }
        val boxes = settingsComponents(view)
            .filterIsInstance<com.intellij.ui.components.JBCheckBox>().toList()
        assertEquals(5, boxes.size)
        val desktop = state.isDesktopAlerts
        settings.reset()
        try {
            val done = requireNotNull(PromptSound.COMPLETE.audio(false))
            val request = requireNotNull(PromptSound.QUESTION.audio(false))
            assertSame(request, PromptSound.APPROVAL.audio(false))
            assertSame(request, PromptSound.FAILURE.audio(false))
            assertSame(done, PromptSound.COMPLETE.audio(false))
            assertEquals(48000, done.format.sampleRate.toInt())
            assertEquals(44100, request.format.sampleRate.toInt())
            for (clip in listOf(done, request)) {
                assertEquals(2, clip.format.channels)
                assertEquals(16, clip.format.sampleSizeInBits)
                assertFalse(clip.format.isBigEndian)
                assertEquals(0, clip.bytes.size % clip.format.frameSize)
            }
            fun digest(data: ByteArray) = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(data))
            assertEquals("da8b961983a150a4c4a017edc8de647b181d315f721a7db335dbd65f34d82076", digest(done.bytes))
            assertEquals("10777d2214cf0156e9a6a538ab1d17c1b706d8d93165d01a57f115b2ed946cbb", digest(request.bytes))
            assertEquals(4, PromptSound.entries.map { requireNotNull(it.audio(true)).bytes.contentHashCode() }.distinct().size)
            assertTrue(PromptSound.entries.all { sound ->
                val samples = requireNotNull(sound.audio(true)).bytes
                samples.size <= 12800 && samples.any { it != 0.toByte() } && samples.first() == 0.toByte()
            })
            assertNull(PromptSound.forAgentResult("done", queued = true))
            assertEquals(PromptSound.COMPLETE, PromptSound.forAgentResult("done", queued = false))
            assertEquals(PromptSound.FAILURE, PromptSound.forAgentResult("Incomplete: test", queued = false))
            profile.selectedIndex = if (originalClassic) 0 else 1
            assertTrue(settings.isModified)
            assertEquals(originalClassic, state.isClassicSounds)
            settings.reset()
            assertEquals(originalClassic, profile.selectedIndex == 1)
            profile.selectedIndex = if (originalClassic) 0 else 1
            boxes[1].isSelected = !original[1]
            boxes.last().isSelected = !desktop
            assertTrue(settings.isModified)
            settings.apply()
            assertEquals(!originalClassic, state.isClassicSounds)
            assertEquals(!desktop, state.isDesktopAlerts)
            assertEquals(original.mapIndexed { i, v -> if (i == 1) !v else v }, PromptSound.entries.map { it.enabled(state) })
            settings.reset()
            assertFalse(settings.isModified)
        } finally {
            profile.selectedIndex = if (originalClassic) 1 else 0
            boxes.take(4).forEachIndexed { index, box -> box.isSelected = original[index] }
            boxes.last().isSelected = desktop
            settings.apply()
        }
    }

    fun testConversationNavigationWithDistinctTimestamps() {
        withConversations { service, state ->
            val older = service.startConversation(project)
            val newer = service.startConversation(project)
            older.updatedOn = LocalDateTime.of(2026, 1, 1, 12, 0)
            newer.updatedOn = older.updatedOn.plusSeconds(1)

            assertThat(service.previousConversation.orElseThrow()).isEqualTo(older)
            state.setCurrentConversation(older)
            assertThat(service.nextConversation.orElseThrow()).isEqualTo(newer)
        }
    }

    fun testEqualConversationTimestampsKeepTheNewerEntryFirst() {
        withConversations { service, _ ->
            val older = service.startConversation(project)
            val newer = service.startConversation(project)
            older.updatedOn = LocalDateTime.of(2026, 1, 1, 12, 0)
            newer.updatedOn = older.updatedOn

            assertThat(service.sortedConversations).containsExactly(newer, older)
        }
    }

    fun testDiagnosticsReturnsAnErrorForAMissingProjectFile() {
        val file = Path.of(requireNotNull(project.basePath)).resolve("missing-fixture.java")
        Files.createDirectories(file.parent)
        assertThat(runDiagnostics(file).error).contains("File not found")
    }

    fun testDiagnosticsAcceptsAnExistingProjectFile() {
        val projectRoot = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val file = Files.createTempFile(projectRoot, "intrapilot-diagnostic", ".java")
        file.toFile().deleteOnExit()
        Files.writeString(file, "class Fixture {}")
        assertThat(runDiagnostics(file).error).isNull()
    }

    fun testDiagnosticsRejectsAnExistingFileOutsideTheProject() {
        val projectRoot = Path.of(requireNotNull(project.basePath)).toAbsolutePath().normalize()
        val parent = requireNotNull(projectRoot.parent).toFile()
        val directory = FileUtil.createTempDirectory(parent, "intrapilot-diagnostics-audit", null, true)
            .toPath().toAbsolutePath().normalize()
        val file = Files.writeString(directory.resolve("Fixture.java"), "class Fixture {}")
        assertThat(file.startsWith(projectRoot)).isFalse()
        VfsRootAccess.allowRootAccess(testRootDisposable, directory.toString())
        assertThat(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)).isNotNull()

        val result = runDiagnostics(file)

        assertThat(result.error).describedAs("Diagnostics must refuse a non-project file")
            .containsPattern("(?i)(outside|denied|not allowed|not within)")
    }

    private fun commandFixture(): String {
        val heading = "Review \u0130\u0131\u011e\u011f\u015e\u015f\u00e7\u00fc\u00f6\r\n"
        return heading + "x".repeat(5724 - heading.toByteArray(Charsets.UTF_8).size)
    }

    fun testSlashCommandsCombineBuiltInsAndProjectSkills() {
        val root = useSearchContentRoot()
        val catalog = project.service<SkillDiscoveryService>()
        assertThat(catalog.slashCommands("").map { it.name })
            .containsExactly("find-callers", "project-overview", "review-changes")
        fun writeSkill(directory: String, name: String) = addSearchFile(
            root, "$directory/$name/SKILL.md",
            "---\nname: $name\ndescription: A local test skill.\n---\nUse the current project."
        )
        val created = listOf(
            writeSkill(".proxyai/skills", "known-project-skill"),
            writeSkill(".intrapilot/skills", "special-project-skill"),
            writeSkill(".agents/skills", "agent-project-skill"),
            addSearchFile(root, ".intrapilot/commands/local-plan.md", commandFixture())
        )
        try {
            assertThat(catalog.slashCommands("").map { it.name }).containsExactly(
                "agent-project-skill", "find-callers", "project-overview",
                "review-changes", "special-project-skill"
            )
            assertThat(catalog.slashCommands("sp").single().relativePath)
                .isEqualTo(".intrapilot/skills/special-project-skill/SKILL.md")
            assertThat(catalog.listSkills().map { it.name }).containsExactly("special-project-skill")
            assertEquals(5724L, Files.size(root.resolve(".intrapilot/commands/local-plan.md")))
            for (failure in ee.carlrobert.codegpt.ui.textarea.ProjectPromptCommands.Failure.entries) {
                val message = ee.carlrobert.codegpt.CodeGPTBundle.get(failure.messageKey)
                assertFalse(message.isBlank() || message.contains(failure.messageKey))
            }
            checkSlashComposer(FeatureType.AGENT)
            checkSlashComposer(FeatureType.CHAT)
        } finally {
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                created.forEach { it.delete(this) }
            }
        }
    }

    fun testDirectFileLookupAttachesOnlyTheSelectedPathAndPreservesAdjacentText() {
        val root = useSearchContentRoot()
        val first = addSearchFile(root, "one/LookupProbe.java", "class First {}")
        val second = addSearchFile(root, "two/LookupProbe.java", "class Second {}")
        val panel = AgentToolWindowTabPanel(project, AgentSession("direct-file-lookup", Conversation()))
        try {
            val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            val field = settingsComponents(input).filterIsInstance<PromptTextField>().single()
            field.setDisposedWith(panel)
            val manager = ee.carlrobert.codegpt.ui.textarea.PromptTextFieldLookupManager(project) {
                it.execute(project, input)
            }
            val editor = requireNotNull(field.getEditor(true))
            fun select(prefix: String, query: String, suffix: String, grouped: Boolean = false) {
                val token = "@$query"
                com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                    editor.document.setText(prefix + token + suffix)
                    editor.caretModel.moveToOffset(prefix.length + token.length)
                }
                val files = listOf(FileActionItem(project, first), FileActionItem(project, second))
                val popup = if (grouped) manager.showSuggestionLookup(editor, files, query, lookupPrefix = token)
                    else manager.showSearchResultsLookup(editor, files, query, lookupPrefix = token)
                field.lookup = popup
                val hit = popup.items.first {
                    (it.getUserData(ee.carlrobert.codegpt.ui.textarea.lookup.LookupItem.KEY) as? FileActionItem)?.file == second
                }
                popup.finishLookup('\n', hit)
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                assertEquals(prefix + suffix, editor.document.text)
                assertEquals(prefix.length, editor.caretModel.offset)
                val tags = input.getSelectedTags()
                assertEquals(second, tags.filterIsInstance<ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails>()
                    .single().virtualFile)
                assertThat(ee.carlrobert.codegpt.agent.strategy.buildTagContext(project, tags))
                    .contains("class Second").doesNotContain("class First")
                input.tagManager.clear()
            }
            select("Inspect ", "LookupProbe.java", "")
            select("LookupProbe.java ", "LookupPro", "LookupProbe.java after")
            select("Compare ", "LookupProbe.java", " with this", grouped = true)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testPromptLookupReadsCaretOnMainAndDiscardsStaleResults() {
        val loading = mutableListOf<Boolean>()
        val field = PromptTextField(project, TagManager(), {}, {}, {},
            onLookupSearchLoadingChanged = { loading.add(it) }, onSubmit = { error("No submission expected") })
        field.setDisposedWith(field)
        try {
            val editor = requireNotNull(field.getEditor(true))
            fun type(text: String) {
                com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                    editor.document.setText(text)
                    editor.caretModel.moveToOffset(text.length)
                }
            }
            fun drain(ms: Long) {
                val deadline = System.nanoTime() + ms * 1_000_000L
                do {
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    Thread.sleep(10)
                } while (System.nanoTime() < deadline)
            }
            type("@")
            drain(450)
            val groups = requireNotNull(field.lookup).items
            assertTrue(groups.isNotEmpty())
            assertTrue(groups.none {
                val item = it.getUserData(ee.carlrobert.codegpt.ui.textarea.lookup.LookupItem.KEY)
                item is FileActionItem || item is FolderActionItem
            })
            assertFalse(loading.contains(true))
            type("@staleFixture")
            type("@currentFixture")
            val token = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                runBlocking {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        ee.carlrobert.codegpt.ui.textarea.AtLookupToken.from(editor)
                    }
                }
            })
            assertEquals("@currentFixture", token?.prefix)
            fun awaitLookup() {
                val deadline = System.nanoTime() + 5_000_000_000L
                while (field.lookup == null && System.nanoTime() < deadline) drain(20)
                assertNotNull("No current lookup after replacement, loading=$loading", field.lookup)
                drain(420)
                assertTrue(field.lookup?.isLookupDisposed == false)
            }
            awaitLookup()
            assertEquals("@currentFixture", editor.document.text)
            type("@updatedFixture")
            awaitLookup()
            assertEquals("@updatedFixture", editor.document.text)
            type("@obsoleteFixture")
            type("plain text")
            drain(450)
            assertNull(field.lookup)
            assertFalse(loading.lastOrNull() == true)
            type("@cancelledFixture")
            field.dismissContextLookup()
            drain(450)
            assertNull(field.lookup)
            type("@disposeFixture")
            Disposer.dispose(field)
            val events = loading.size
            drain(450)
            assertEquals(events, loading.size)
            assertNull(field.lookup)
        } finally {
            if (!Disposer.isDisposed(field)) Disposer.dispose(field)
        }
    }

    private fun awaitUiUpdate(condition: () -> Boolean) {
        val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < end) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            if (condition()) return
            Thread.sleep(10)
        }
        error("Timed out waiting for the UI update")
    }

    private fun updateApply(action: AutoApplyAction): AnActionEvent {
        assertEquals(ActionUpdateThread.BGT, action.actionUpdateThread)
        val event = AnActionEvent.createEvent(action, DataContext.EMPTY_CONTEXT,
            action.templatePresentation.clone(), "NAVIGATION_BAR_TOOLBAR", ActionUiKind.TOOLBAR, null)
        val app = ApplicationManager.getApplication()
        event.updateSession = object : UpdateSession {
            private val snapshots = mutableMapOf<String, Any?>()

            @Suppress("UNCHECKED_CAST")
            override fun <T> compute(
                key: Any, operationName: String, thread: ActionUpdateThread, supplier: java.util.function.Supplier<out T>
            ): T {
                assertEquals(ActionUpdateThread.EDT, thread)
                if (app.isDispatchThread) snapshots[operationName] = supplier.get()
                return snapshots.getValue(operationName) as T
            }
        }
        // Snapshot UI-only data before the background read lock, as the platform update session does.
        action.update(event)
        val job = app.executeOnPooledThread(Runnable {
            assertFalse(app.isDispatchThread)
            app.runReadAction(Runnable { action.update(event) })
        })
        awaitUiUpdate { job.isDone }
        job.get()
        return event
    }

    fun testApplyToolbarUpdatesOnBackgroundAndTracksUnsavedChanges() {
        val file = addSearchFile(useSearchContentRoot(), "apply/Target.txt", "before")
        val source = requireNotNull(FileDocumentManager.getInstance().getDocument(file))
        val factory = EditorFactory.getInstance()
        val snippet = factory.createDocument(" before ")
        val editor = factory.createEditor(snippet, project) as EditorEx
        try {
            var clicks = 0
            val action = AutoApplyAction(project, editor, file.path, file) { clicks++ }
            val initial = updateApply(action)
            val link = action.createCustomComponent(initial.presentation, initial.place)
            assertTrue(link.isVisible)
            assertFalse(link.isEnabled)
            action.actionPerformed(initial)
            assertEquals(0, clicks)
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { source.setText("after") }
            action.update(initial)
            assertFalse(initial.presentation.isEnabled)
            val changed = updateApply(action)
            assertTrue(changed.presentation.isEnabled)
            assertFalse(link.isEnabled)
            action.updateCustomComponent(link, changed.presentation)
            assertTrue(link.isEnabled)
            repeat(100) { action.update(changed) }
            assertTrue(changed.presentation.isEnabled)
            action.actionPerformed(changed)
            assertEquals(1, clicks)
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { snippet.setText("after") }
            assertFalse(updateApply(action).presentation.isEnabled)
        } finally {
            factory.releaseEditor(editor)
        }
    }

    fun testApplyToolbarUsesSelectedFileAndRejectsStaleAndProtectedTargets() {
        val root = useSearchContentRoot()
        val first = addSearchFile(root, "first/Sample.txt", "first")
        val second = addSearchFile(root, "second/Sample.txt", "second")
        val blocked = addSearchFile(root, ".intrapilot/Hidden.txt", "protected")
        myFixture.openFileInEditor(first)
        val factory = EditorFactory.getInstance()
        val editor = factory.createEditor(factory.createDocument("replacement"), project) as EditorEx
        try {
            var clicks = 0
            val action = AutoApplyAction(project, editor, null, null) { clicks++ }
            val event = updateApply(action)
            val link = action.createCustomComponent(event.presentation, event.place)
            assertTrue(link.isEnabled)
            assertTrue(event.presentation.text.contains(first.name))
            myFixture.openFileInEditor(second)
            action.actionPerformed(event)
            assertEquals(0, clicks)
            val next = updateApply(action)
            action.updateCustomComponent(link, next.presentation)
            action.actionPerformed(next)
            assertEquals(1, clicks)
            myFixture.openFileInEditor(blocked)
            assertFalse(updateApply(action).presentation.isVisible)
            val missing = AutoApplyAction(project, editor, "missing.txt", null) { error("Unexpected Apply") }
            myFixture.openFileInEditor(first)
            assertFalse(updateApply(missing).presentation.isVisible)
        } finally {
            factory.releaseEditor(editor)
        }
    }

    fun testAgentStartIsAsynchronousAndStopCancelsPreparation() {
        val service = project.service<AgentService>()
        val id = "startup-fixture"
        val started = CompletableDeferred<Boolean>()
        val gate = CompletableDeferred<Unit>()
        val ran = CompletableDeferred<Unit>()
        val events = object : AgentEvents {
            override fun onQueuedMessagesResolved(message: MessageWithContext?) = error("Unexpected handoff")
        }
        service.launchSessionRun(id, events) {
            started.complete(javax.swing.SwingUtilities.isEventDispatchThread())
            gate.await()
            ran.complete(Unit)
        }
        try {
            assertTrue(service.isSessionRunning(id))
            awaitUiUpdate { started.isCompleted }
            assertFalse(runBlocking { started.await() })
            service.addToQueue(MessageWithContext("discard"), id)
            service.cancelCurrentRun(id)
            gate.complete(Unit)
            awaitUiUpdate { !service.isSessionRunning(id) }
            assertFalse(ran.isCompleted)
            assertTrue(service.getPendingMessages(id).isEmpty())
            service.launchSessionRun(id, events) { ran.complete(Unit) }
            awaitUiUpdate { ran.isCompleted && !service.isSessionRunning(id) }
        } finally {
            service.removeSession(id)
        }
    }

    fun testAgentResponseChunksPreserveBoundariesAndLastText() {
        val panel = AgentToolWindowTabPanel(project, AgentSession("stream-fixture", Conversation()))
        try {
            val events = panel.javaClass.getDeclaredField("eventHandler").apply { isAccessible = true }
                .get(panel) as AgentEventHandler
            val parts = mutableListOf<String>()
            val thinking = mutableListOf<String>()
            val body = object : ChatMessageResponseBody(project, false, testRootDisposable) {
                override fun appendThinkingDelta(text: String) {
                    thinking.add(text)
                }

                override fun updateMessage(partialMessage: String) {
                    assertTrue(javax.swing.SwingUtilities.isEventDispatchThread())
                    parts.add(partialMessage)
                }
            }
            events.setCurrentResponseBody(body)
            val chunks = List(500) { "line-$it\n" }
            chunks.forEach(events::onTextReceived)
            events.onToolStarting("read", ReadTool.NAME, ReadTool.Args("fixture.txt"))
            assertEquals(listOf(chunks.joinToString("")), parts)
            events.onTextReceived("after")
            repeat(50) { events.onThinkingDelta("checking") }
            assertEquals("after", parts.last())
            events.onTextReceived("visible")
            assertEquals(listOf("checking".repeat(50)), thinking)
            awaitUiUpdate { parts.last() == "visible" }
            events.onTextReceived("last")
            events.finishThinking()
            events.onTextReceived("late")
            events.resetForNewSubmission()
            events.setCurrentResponseBody(body)
            events.onTextReceived("next")
            awaitUiUpdate { parts.last() == "next" }
            assertEquals(listOf("after", "visible", "last", "next"), parts.drop(1))
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testPromptAndSelectionCountsCoalesceAndDispose() {
        val file = myFixture.configureByText("Perf.txt", "a".repeat(50) + "+=".repeat(25)).virtualFile
        val factory = EditorFactory.getInstance()
        val editor = factory.createEditor(myFixture.editor.document, project, file, false, EditorKind.MAIN_EDITOR)
        val panels = List(2) { AgentToolWindowTabPanel(project, AgentSession("counts-$it", Conversation())) }
        try {
            val counters = panels.map { panel ->
                val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
                input.javaClass.getDeclaredField("totalTokensPanel").apply { isAccessible = true }
                    .get(input) as ee.carlrobert.codegpt.toolwindow.chat.ui.textarea.TotalTokensPanel
            }
            val service = ee.carlrobert.codegpt.tokens.TokenComputationService.getInstance()
            var snapshots = 0
            repeat(100) { index ->
                counters.first().schedulePromptCount { snapshots++; "final-$index" }
                editor.selectionModel.setSelection(0, index + 1)
            }
            editor.selectionModel.setSelection(0, 50)
            val first = service.countTextTokens("a".repeat(50))
            val second = service.countTextTokens("+=".repeat(25))
            assertTrue(first != second)
            awaitUiUpdate {
                counters.all { it.getTokenDetails().highlightedTokens == first } &&
                    counters.first().getTokenDetails().userPromptTokens == service.countTextTokens("final-99")
            }
            assertEquals(1, snapshots)
            counters.first().schedulePromptCount { snapshots++; "discard" }
            Disposer.dispose(panels.first())
            editor.selectionModel.setSelection(50, 100)
            awaitUiUpdate { counters.last().getTokenDetails().highlightedTokens == second }
            assertEquals(first, counters.first().getTokenDetails().highlightedTokens)
            assertEquals(1, snapshots)
            editor.selectionModel.removeSelection()
            awaitUiUpdate { counters.last().getTokenDetails().highlightedTokens == 0 }
        } finally {
            panels.filterNot { Disposer.isDisposed(it) }.forEach { Disposer.dispose(it) }
            factory.releaseEditor(editor)
        }
    }

    fun testPromptHeightCoalescesOrdinaryEdits() {
        val field = PromptTextField(project, TagManager(), {}, {}, {}, onSubmit = {})
        field.setDisposedWith(field)
        try {
            val document = requireNotNull(field.getEditor(true)).document
            val initial = field.preferredSize.height
            var changes = 0
            field.addPropertyChangeListener("preferredSize") { changes++ }
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                repeat(20) { document.insertString(document.textLength, "sample\n") }
                assertEquals(0, changes)
            }
            awaitUiUpdate { field.preferredSize.height > initial }
            assertEquals(1, changes)
        } finally {
            Disposer.dispose(field)
        }
    }

    fun testPastedPromptClearsAfterEditorRecreation() {
        val field = PromptTextField(project, TagManager(), {}, {}, {}, onSubmit = {})
        field.setDisposedWith(field)
        try {
            val original = requireNotNull(field.getEditor(true))
            val pasted = "large paste ".repeat(40)
            field.insertPlaceholderFor(pasted)
            assertTrue(field.text.length < pasted.length)
            assertEquals(pasted, field.getExpandedText())

            field.setDocument(original.document)
            assertNotSame(original, requireNotNull(field.editor))
            val expanded = field.getExpandedText()
            field.clear()
            assertEquals(pasted, expanded)
            assertEquals("", field.getExpandedText())
            field.insertPlaceholderFor("next prompt")
            assertEquals("next prompt", field.getExpandedText())

            field.clear()
            field.insertPlaceholderFor(pasted)
            field.setDocument(field.document)
            val replacement = requireNotNull(field.editor)
            replacement.caretModel.moveToOffset(0)
            field.insertPlaceholderFor("prefix ")
            assertEquals("prefix " + pasted, field.getExpandedText())
            replacement.caretModel.moveToOffset(field.document.textLength)
            assertTrue(field.handlePlaceholderDelete(isBackspace = true))
            assertEquals("prefix ", field.getExpandedText())
        } finally {
            Disposer.dispose(field)
        }
    }

    fun testPromptBulkSizingUndoRedoAndDisposal() {
        val updates = mutableListOf<String>()
        val field = PromptTextField(project, TagManager(), { updates.add(it) }, {}, {}, onSubmit = {})
        field.setDisposedWith(field)
        try {
            val editor = requireNotNull(field.getEditor(true))
            val document = editor.document
            val initialHeight = field.preferredSize.height
            val context = com.intellij.openapi.fileEditor.impl.text.TextEditorProvider.getInstance().getTextEditor(editor)
            val undo = com.intellij.openapi.command.undo.UndoManager.getInstance(project)
            val lines = (1..16).map { "Line $it\n" }
            val expected = lines.joinToString("")
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project, "Insert lines", null, {
                com.intellij.util.DocumentUtil.executeInBulk(document) {
                    for (line in lines) document.insertString(document.textLength, line)
                    assertTrue(document.isInBulkUpdate)
                    assertEquals(initialHeight, field.preferredSize.height)
                    assertTrue(updates.isEmpty())
                    assertNull(ee.carlrobert.codegpt.ui.textarea.AtLookupToken.from(editor))
                }
            })
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(listOf(expected), updates)
            val expandedHeight = field.preferredSize.height
            assertTrue(expandedHeight > initialHeight)
            assertTrue(undo.isUndoAvailable(context))
            undo.undo(context)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals("", document.text)
            assertEquals(initialHeight, field.preferredSize.height)
            assertTrue(undo.isRedoAvailable(context))
            undo.redo(context)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(expected, document.text)
            assertEquals(expected, updates.last())
            assertEquals(expandedHeight, field.preferredSize.height)
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                com.intellij.util.DocumentUtil.executeInBulk(document) { document.setText("Pending") }
                document.setText("Latest")
            }
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals("Latest", updates.last())
            assertFalse(updates.contains("Pending"))
            assertEquals(initialHeight, field.preferredSize.height)
            val count = updates.size
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                com.intellij.util.DocumentUtil.executeInBulk(document) { document.setText(expected) }
            }
            Disposer.dispose(field)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(count, updates.size)
        } finally {
            if (!Disposer.isDisposed(field)) Disposer.dispose(field)
        }
    }

    private fun checkSlashComposer(feature: FeatureType) {
        val submitted = mutableListOf<String>()
        val field = PromptTextField(project, TagManager(), {}, {}, {}, onSubmit = { submitted.add(it) },
            featureType = feature)
        field.setDisposedWith(field)
        try {
            val editor = requireNotNull(field.getEditor(true))
            val menu = requireNotNull(field.slashMenu)
            fun enter(text: String) {
                com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                    editor.document.setText(text)
                    editor.caretModel.moveToOffset(text.length)
                }
            }
            fun key(code: Int) {
                val event = KeyEvent(field, KeyEvent.KEY_PRESSED, 1L, 0, code, KeyEvent.CHAR_UNDEFINED)
                assertTrue(menu.handleKey(event))
                assertTrue(event.isConsumed)
            }
            fun awaitUi(ready: () -> Boolean) {
                val deadline = System.nanoTime() + 5_000_000_000L
                while (!ready() && System.nanoTime() < deadline) {
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    if (!ready()) Thread.sleep(10)
                }
                assertTrue(ready())
            }

            enter("/")
            assertTrue(menu.isVisible)
            key(KeyEvent.VK_ESCAPE)
            assertFalse(menu.isVisible)
            enter("/stale")
            val focusLost = java.awt.event.FocusEvent(editor.contentComponent, java.awt.event.FocusEvent.FOCUS_LOST)
            editor.contentComponent.focusListeners.filter {
                it.javaClass.name.startsWith(PromptTextField::class.java.name)
            }.forEach { it.focusLost(focusLost) }
            assertFalse(menu.isVisible)
            enter("use /local-plan")
            assertFalse(menu.isVisible)
            enter("/")
            awaitUi { menu.selectedEntry != null }
            assertEquals("local-plan", menu.selectedEntry?.name)
            val expandedHeight = menu.preferredSize.height
            key(KeyEvent.VK_DOWN)
            if (feature == FeatureType.AGENT) {
                assertEquals("agent-project-skill", menu.selectedEntry?.name)
                key(KeyEvent.VK_UP)
                assertEquals("local-plan", menu.selectedEntry?.name)
                enter("/review-p")
                assertEquals("review-pr", menu.selectedEntry?.name)
                enter("/re-rev")
                assertEquals("re-review", menu.selectedEntry?.name)
                enter("/fi")
                assertEquals("find-callers", menu.selectedEntry?.name)
                enter("/SP")
                assertEquals("special-project-skill", menu.selectedEntry?.name)
                assertTrue(menu.preferredSize.height < expandedHeight)
                key(KeyEvent.VK_TAB)
                assertEquals("/special-project-skill ", editor.document.text)
                assertEquals(editor.document.textLength, editor.caretModel.offset)
                assertFalse(menu.isVisible)
                enter("/")
            } else {
                assertEquals("local-plan", menu.selectedEntry?.name)
                enter("/sp")
                assertNull(menu.selectedEntry)
            }
            enter("/loc")
            awaitUi { menu.selectedEntry?.name == "local-plan" }
            key(KeyEvent.VK_ENTER)
            val expected = commandFixture().replace("\r\n", "\n")
            awaitUi { editor.document.text == expected }
            assertFalse(menu.isVisible)
            assertTrue(submitted.isEmpty())
            enter("/path/to/file")
            assertFalse(menu.isVisible)
            enter("/")
            assertTrue(menu.isVisible)
        } finally {
            Disposer.dispose(field)
        }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertFalse(requireNotNull(field.slashMenu).isVisible)
    }

    fun testModelChatFileLookupRejectsPathsBeforeResolving() {
        val file = addSearchFile(useSearchContentRoot(), "review/Local.txt", "local fixture")
        assertThat(ModelFileAccess.findProjectFile(project, "review/Local.txt")).isEqualTo(file)
        assertThat(ModelFileAccess.findProjectFile(project, "../Local.txt")).isNull()
        assertThat(ModelFileAccess.projectPath(project, ".idea/ReviewNotes.txt", creating = true)).isNull()
        assertThat(ModelFileAccess.projectPath(project, "review/NewLocal.txt", creating = true))
            .isEqualTo(Path.of(file.path).parent.resolve("NewLocal.txt"))
    }

    fun testComposerSymbolSearchResolvesOverloadsAndKeepsTheirPaths() {
        val projectRoot = useSearchContentRoot()
        val sourceRoot = Files.createDirectories(projectRoot.resolve("symbol-fixture"))
        val virtualRoot = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sourceRoot))
        PsiTestUtil.addSourceRoot(myFixture.module, virtualRoot)
        val source = addSearchFile(sourceRoot, "Witness.java",
            "class Witness { void verifyScope(int value) {} void verifyScope(String value) {} }")
        val matches = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { ee.carlrobert.codegpt.ui.textarea.findComposerSymbols(project, "verifyScope") }
        })
        assertEquals(2, matches.size)
        assertEquals(2, matches.map { it.symbolKey }.distinct().size)
        assertTrue(matches.all { it.relativePath.endsWith(source.name) })
    }

    fun testAgentContextPreviewUsesTheSelectedFilesOnly() {
        val root = useSearchContentRoot()
        val included = addSearchFile(root, "Included.txt", "INCLUDED_FILE_WITNESS")
        val removed = addSearchFile(root, "Removed.txt", "REMOVED_FILE_WITNESS")
        val tags = listOf(
            ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails(included),
            ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails(removed).apply { selected = false },
        )
        val promptContext = ee.carlrobert.codegpt.agent.strategy.buildTagContext(project, tags)
        assertThat(promptContext).contains("INCLUDED_FILE_WITNESS").doesNotContain("REMOVED_FILE_WITNESS")
    }

    fun testComposerShowsDistinctSymbolLookupItemsWithCallerOption() {
        val root = useSearchContentRoot()
        val sourceRoot = Files.createDirectories(root.resolve("symbol-picker"))
        PsiTestUtil.addSourceRoot(myFixture.module,
            requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sourceRoot)))
        addSearchFile(sourceRoot, "Picker.java", "class Picker { void pickerMethod(int n) {} void pickerMethod() {} }")
        val manager = ee.carlrobert.codegpt.ui.textarea.SearchManager(project,
            ee.carlrobert.codegpt.ui.textarea.header.tag.TagManager(), FeatureType.CHAT)
        val group = manager.getDefaultGroups().filterIsInstance<ee.carlrobert.codegpt.ui.textarea.ComposerSymbolsGroup>().single()
        val matches = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { group.getLookupItems("pickerMethod") }
        })
        assertThat(matches).hasSize(4)
        assertThat(matches.map { it.createLookupElement("pickerMethod", null).getObject() }.distinct()).hasSize(4)
    }

    fun testInvalidJavaSearchTargetsReturnActionableErrors() {
        useSearchContentRoot()
        for ((mode, pattern) in listOf(
            "usages" to "demo.Port#cost(int)", "IMPLEMENTATIONS" to "demo.Port#",
            "implementations" to "demo..Port", "usages" to "demo.Port#cost:42",
            "usages" to "demo.Port()", "callers" to "demo.Port#cost", "CALLERS" to "cost(*)"
        )) {
            val result = runSearch(IntelliJSearchTool.Args(pattern, mode = mode))
            assertEquals(IntelliJSearchTool.Status.FAILED, result.status)
            assertNull(result.totalMatches)
            assertFalse(result.definitiveEmpty())
            assertTrue(result.output, result.output.contains(if (mode.equals("callers", true)) "method name" else "package.Type#method"))
            assertFalse(result.output.contains(pattern))
        }
    }

    fun testIntelliJSearchFollowsUsagesAndImplementationsWithinScope() {
        val source = Files.createDirectories(useSearchContentRoot().resolve("relations"))
        PsiTestUtil.addSourceRoot(myFixture.module, requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(source)))
        addSearchFile(source, "demo/Port.java", "package demo; public interface Port { int cost(); }")
        addSearchFile(source, "demo/Local.java", "package demo; class Local implements Port { public int cost() { return 7; } }")
        addSearchFile(source, "demo/Use.java", "package demo; class Use { int query(Port port) { return port.cost(); } }")
        val query = IntelliJSearchTool.Args("demo.Port#cost", mode = "implementations")
        assertThat(runSearch(query).matches.single().text).contains("demo.Local")
        assertThat(runSearch(query.copy(pattern = "demo.Port")).matches.single().file).endsWith("Local.java")
        assertThat(runSearch(query.copy(mode = "usages")).matches.map { it.file }).anyMatch { it.endsWith("Use.java") }
        val shorthand = query.copy(pattern = " demo.Port#cost() ")
        assertThat(runSearch(shorthand).matches).isEqualTo(runSearch(query).matches)
        assertThat(runSearch(shorthand.copy(mode = "USAGES")).matches).isEqualTo(runSearch(query.copy(mode = "usages")).matches)
        assertTrue(runSearch(shorthand.copy(path = "relations/demo/Port.java", scope = "file")).matches.isEmpty())
        assertTrue(runSearch(shorthand.copy(path = ".idea", scope = "directory")).denied())
        assertTrue(runSearch(query.copy(path = "relations/demo/Port.java", scope = "file")).matches.isEmpty())
    }

    fun testFirstBuildUsesScopedLocalContextWithoutOpeningSettingsOrLearning() {
        val base = useSearchContentRoot()
        val sources = Files.createDirectories(base.resolve("ctx-fixture"))
        PsiTestUtil.addSourceRoot(myFixture.module, requireNotNull(
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sources)))
        val open = addSearchFile(sources, "sample/Actions.java", """
            package sample;
            class Actions {
                int lookupBadge() { return 8; }
                int showBadge() { return lookupBadge(); }
                String noise() { return "lookupBadge"; }
            }
        """.trimIndent())
        addSearchFile(sources, "sample/AGENTS.md", "Synthetic package rule.")
        addSearchFile(sources, "sample/Unrelated.java", "package sample; class Unrelated { int unasked; }")
        myFixture.openFileInEditor(open)
        val manager = project.service<ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager>()
        val session = AgentSession("selection-continuation-fixture", Conversation())
        manager.createNewAgentTab(session)
        val index = project.service<ee.carlrobert.codegpt.agent.context.IndexCoordinator>()
        fun capture(text: String): String = PlatformTestUtil.waitForFuture(
            java.util.concurrent.CompletableFuture.supplyAsync {
                captureAgentTurn(MessageWithContext(text), resume = false).filterIsInstance<PromptMessage.User>()
                    .joinToString("\n") { it.content }
            }
        )
        try {
            assertNull(index.savedContext())
            val task = "Investigate lookupBadge and its callers in this file"
            val first = capture(task)
            assertTrue(first, first.contains("Resolved caller showBadge of lookupBadge"))
            assertTrue(first.contains("ctx-fixture/sample/Actions.java"))
            assertTrue(first.contains("Synthetic package rule."))
            assertFalse(first.contains("noise"))
            assertFalse(first.contains("Unrelated"))
            assertFalse(first.contains("return 8"))
            assertNull(index.selection())
            assertNull(index.savedContext())
            assertNull(index.savedGrant())
            assertTrue(capture("Explain this file").contains("Active editor"))
            val direct = capture("Explain this file. Do not use tools.")
            assertTrue(direct.contains("Synthetic package rule."))
            assertTrue(direct.contains("Explain this file. Do not use tools."))
            val prefs = com.intellij.ide.util.PropertiesComponent.getInstance()
            val prefKey = "intrapilot.agent.permissions." + project.locationHash
            val before = prefs.getValue(prefKey)
            try {
                prefs.setValue(prefKey, "READ=ASK")
                assertEquals(task, capture(task))
                prefs.setValue(prefKey, "SEARCH=DENY")
                assertFalse(capture(task).contains("showBadge"))
            } finally {
                prefs.setValue(prefKey, before)
            }
            val external = myFixture.addFileToProject("external-scope/Sample.java", "class Sample {}").virtualFile
            assertFalse(external.path.startsWith(base.toString() + "/"))
            myFixture.openFileInEditor(external)
            assertEquals("Explain this file", capture("Explain this file"))
            myFixture.openFileInEditor(open)
            session.scheduled = true
            assertEquals(task, capture(task))
            session.scheduled = false
            index.disableLearning()
            assertEquals(task, capture(task))
            assertTrue(index.disabled())
            assertNull(index.savedContext())
            index.resumeAutomatic()
            assertTrue(capture(task).contains("showBadge"))
        } finally {
            session.scheduled = false
            index.resumeAutomatic()
            manager.getTabbedPane().closeSession(session.sessionId)
            assertNull(manager.getSession(session.sessionId))
        }
    }

    fun testIntelliJSearchFindsResolvedJavaCallers() {
        val projectRoot = useSearchContentRoot()
        val sourceRoot = Files.createDirectories(projectRoot.resolve("fixture-src"))
        val sourceFolder = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sourceRoot))
        PsiTestUtil.addSourceRoot(myFixture.module, sourceFolder)
        addSearchFile(
            sourceRoot,
            "review/CallerFixture.java",
            """
                package review;
                class CallerFixture {
                    int getParameterValue() { return 7; }
                    int callTarget() { return getParameterValue(); }
                    String describe() { return "getParameterValue"; }
                }
            """.trimIndent()
        )
        val result = runSearch(IntelliJSearchTool.Args("getParameterValue", mode = "callers"))
        val shorthand = runSearch(IntelliJSearchTool.Args("getParameterValue()", mode = "CALLERS"))
        assertThat(shorthand.matches).isEqualTo(result.matches)
        assertThat(shorthand.output).contains("overloads")
        assertThat(result.matches).extracting<String> { it.text }
            .containsExactly("review.CallerFixture.callTarget references getParameterValue")
    }

    fun testIntelliJSearchFindsLiteralTextInTheRequestedDirectory() {
        val marker = "/v2/payments/retry"
        val root = useSearchContentRoot()
        val expected = addSearchFile(root, "gateway/Routes.txt", "heading\nroute=$marker")
        addSearchFile(root, "gateway/Notes.md", "route=$marker")
        addSearchFile(root, "archive/Routes.txt", "route=$marker")
        addSearchFile(root, "gateway/Case.txt", "route=" + marker.uppercase())
        assertThat(ProjectFileIndex.getInstance(project).isInContent(expected)).isTrue()

        val result = runSearch(
            IntelliJSearchTool.Args(
                pattern = marker,
                path = "gateway",
                fileType = "txt",
                caseSensitive = true,
                mode = "text"
            )
        )

        assertThat(result.matches).describedAs(result.output).hasSize(1)
        val match = result.matches.single()
        assertThat(match.file).isEqualTo(expected.path)
        assertThat(match.line).isEqualTo(2)
        assertThat(match.column).isEqualTo(6)
        assertThat(match.text).isEqualTo(marker)
    }

    fun testIntelliJSearchDoesNotWidenAnInvalidFileScope() {
        val marker = "fixture-only-route"
        val root = useSearchContentRoot()
        val readable = addSearchFile(root, "Other.txt", marker)
        addSearchFile(root, ".ai/Protected.txt", marker)
        assertThat(ProjectFileIndex.getInstance(project).isInContent(readable)).isTrue()

        val missing = runSearch(IntelliJSearchTool.Args(marker, scope = "file", path = "Missing.txt", mode = "text"))
        val protected = runSearch(IntelliJSearchTool.Args(marker, path = ".ai/Protected.txt", mode = "text"))
        val invalid = runSearch(IntelliJSearchTool.Args(marker, scope = "unknown", mode = "text"))
        for (scope in listOf("all", "anywhere", "directory", "file", " ")) {
            val rejected = runSearch(IntelliJSearchTool.Args(marker, scope = scope, mode = "text"))
            assertThat(rejected.matches).isEmpty()
            assertThat(rejected.output).startsWith("Search failed").doesNotContain(marker)
        }
        val wrongKind = runSearch(IntelliJSearchTool.Args(marker, scope = "directory", path = "Other.txt"))
        assertThat(wrongKind.matches).isEmpty()
        assertThat(wrongKind.output).doesNotContain("Other.txt")
        val project = runSearch(IntelliJSearchTool.Args(marker, mode = "text"))

        assertThat(missing.matches).isEmpty()
        assertThat(missing.output).contains("Search failed")
        assertThat(protected.matches).isEmpty()
        assertThat(invalid.output).contains("Search scope must be")
        assertThat(project.matches.map { it.file }).describedAs(project.output).containsExactly(readable.path)
        val module = runSearch(IntelliJSearchTool.Args(marker, scope = "module", mode = "text"))
        assertThat(module.matches).isEqualTo(project.matches)
    }

    fun testPromptEditorNormalizesImportedWindowsLineEndings() {
        val details = CoreActionPromptDetails("Synthetic", "First line\r\nSecond line", null)
        val panel = object : AbstractEditorPromptPanel(details) {
            override fun getPanel(): JPanel = JPanel()
            val documentText: String get() = editor.document.text
        }
        try {
            assertThat(panel.documentText).isEqualTo("First line\nSecond line")
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testSubagentKeepsItsParentSelectionAndRejectsTaskModelChanges() {
        val parent = ModelSelection(
            ServiceType.CUSTOM_OPENAI,
            LLModel(
                id = "synthetic-model",
                provider = CustomOpenAILLMClient.CustomOpenAI,
                capabilities = emptyList(),
                contextLength = 4096
            ),
            "Synthetic model",
            serviceId = "synthetic-service"
        )
        val inherited = SubagentRuntimeResolver.resolve(null, parent, parent.modelId)
            as ResolvedSubagentRuntime.Native
        assertThat(inherited.selection).isSameAs(parent)
        assertThatThrownBy { SubagentRuntimeResolver.resolve(null, parent, "other-synthetic-model") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    fun testVerificationUsesOnlyTheRequestedProjectPom() {
        val root = useSearchContentRoot()
        addSearchFile(root, "pom.xml", "<project/>")
        addSearchFile(root, "app/pom.xml", "<project/>")
        fun module(path: String) = ee.carlrobert.codegpt.integrations.VerificationCycle.mavenModule(root.toString(), path)
        assertEquals(root, module("pom.xml"))
        assertEquals(root.resolve("app"), module("app/pom.xml"))
        assertEquals(root.resolve("app"), module("app"))
        for (invalid in listOf("/pom.xml", "\\pom.xml", "C:\\pom.xml", "../pom.xml", "missing", "app//pom.xml"))
            assertTrue(invalid, runCatching { module(invalid) }.isFailure)
    }

    fun testActionArgumentsAndVerificationCycle() {
        fun call(tool: String, raw: String) = (ee.carlrobert.codegpt.agent.prepareToolCall(
            PromptMessage.Tool.Call("id", tool, raw, ResponseMetaInfo.Empty)) as PromptMessage.Tool.Call).content
        assertEquals("""{"action":"open","file":"A.kt","line":4}""",
            call("IntelliJ", """{"operation":"OPEN","filePath":"A.kt","line_number":"4"}"""))
        assertEquals("{}", call("IntelliJ", """{"action":"open","file":"A","path":"B"}"""))
        assertEquals("{}", call("Workflow", """{"action":"get","action":"post"}"""))
        assertEquals("{}", call("Workflow", """{"action":"get","url":"https://example.invalid"}"""))
        val args = kotlinx.serialization.json.Json.decodeFromString(WorkflowTool.Args.serializer(),
            call("Workflow", """{"method":"POST","application":"issues","body":{"value":3}}"""))
        assertEquals("post", args.action)
        assertEquals("""{"value":3}""", args.body)
        val cycle = ee.carlrobert.codegpt.integrations.VerificationCycle()
        val test = WorkflowTool.Args("verify", name = "gradle", job = "sample.CalculatorTest")
        assertTrue(cycle.start(test))
        cycle.record(1)
        assertNull(cycle.retry())
        repeat(2) {
            cycle.changed()
            assertEquals("Workflow", cycle.retry()?.tool)
            assertNull(cycle.retry())
            assertFalse(cycle.start(test.copy(job = "Other")))
            assertTrue(cycle.start(test))
            cycle.record(1)
        }
        cycle.changed()
        assertNull(cycle.retry())
        assertFalse(cycle.start(test))
        val folder = java.nio.file.Files.createTempDirectory("verification")
        try {
            fun command(runner: String, testName: String) =
                ee.carlrobert.codegpt.integrations.VerificationCycle.command(folder, runner, testName, true)
            java.nio.file.Files.createFile(folder.resolve("gradlew.bat"))
            assertEquals(".\\gradlew.bat --offline --no-daemon test --tests sample.CalculatorTest", command("gradle", test.job))
            assertTrue(command("maven", "").startsWith("mvn -o"))
            val runner = ee.carlrobert.codegpt.integrations.VerificationCycle
            assertEquals("mvn -o -B -Pqa,region-1 test -Dtest=sample.CalculatorTest",
                runner.command(folder, "maven", test.job, true, "qa,region-1"))
            for (input in listOf("qa;echo", "qa,qa", "../qa", "qa -X", "!other", "-Doverride", "qa,")) {
                assertTrue(runCatching { runner.command(folder, "maven", "", false, input) }.isFailure)
            }
            assertTrue(runCatching { runner.command(folder, "gradle", "", false, "qa") }.isFailure)
            assertTrue(command("junit", test.job).contains("--select-class sample.CalculatorTest"))
            assertTrue(runCatching { command("maven", "Test && exit") }.isFailure)
        } finally {
            java.nio.file.Files.deleteIfExists(folder.resolve("gradlew.bat"))
            java.nio.file.Files.delete(folder)
        }
    }

    fun testWorkflowChainExpandsOnlySafeValues() {
        val chain = ee.carlrobert.codegpt.integrations.AppChain
        val steps = chain.steps("""[{"action":"get","app":"issues","path":"tickets"},{"action":"post","app":"time","path":"log/{{/items/0/id}}","body":{"title":"{{/items/0/title}}"}}]""")
        val next = chain.expand(steps.last(), "Untrusted response data:\n" + """{"items":[{"id":3,"title":"A\"B"}]}""")
        assertEquals("log/3", next.path)
        val more = chain.steps("""[{"action":"get","app":"a","path":"one"},{"action":"get","app":"a","path":"{{/id}}/file/{{/id}}"}]""")
        assertEquals("3/file/3", chain.expand(more.last(), "Untrusted response data:\n" + """{"id":3}""").path)
        val mixed = chain.steps("""[{"action":"get","app":"a","path":"one"},{"action":"get","app":"a","path":"file-{{/id}}"}]""")
        assertTrue(runCatching { chain.expand(mixed.last(), "Untrusted response data:\n" + """{"id":3}""") }.isFailure)
        assertEquals("""{"title":"A\"B"}""", next.body)
        for (id in listOf("a/b", "..", "a?token=x")) {
            assertTrue(runCatching { chain.expand(steps.last(), "Untrusted response data:\n" +
                """{"items":[{"id":"$id","title":"title"}]}""") }.isFailure)
        }
        assertTrue(runCatching { chain.expand(steps.last(), "Request completed.") }.isFailure)
        assertTrue(runCatching { chain.steps("""[{"action":"terminal"},{"action":"get"}]""") }.isFailure)
    }

    fun testReviewedGitAndTaskCenter() {
        for (branch in listOf("main", "feature/small.change", "release/1.2")) {
            assertTrue(ee.carlrobert.codegpt.integrations.GitWorktrees.branch(branch))
        }
        for (branch in listOf("--force", "HEAD", "a..b", "../main", "abc.lock", "a//b", "a@{1}")) {
            assertFalse(ee.carlrobert.codegpt.integrations.GitWorktrees.branch(branch))
        }
        val center = ee.carlrobert.codegpt.toolwindow.agent.TaskCenter
        val tasks = center.parse(". | parser | Add tests\nlib | docs | Review changes | keep samples")
        assertEquals(2, tasks.size)
        assertEquals("Review changes | keep samples", tasks.last().goal)
        assertTrue(runCatching { center.parse(".|a|one\n.|A|two") }.isFailure)
        assertTrue(runCatching { center.parse(".|../new|one") }.isFailure)
        assertTrue(runCatching { center.parse(".|a|1\n.|b|2\n.|c|3\n.|d|4") }.isFailure)
    }

    fun testFixedScheduleBindsRequestProjectCredentialAndCadence() {
        val app = NamedApp("tracker", "https://tracker.example.invalid/base", "opaque", "binding", true)
        val fixed = ee.carlrobert.codegpt.integrations.FixedRequest(java.util.UUID.randomUUID().toString(), app,
            "post", "issues", """{"page":"2"}""", """{"hours":8}""")
        val job = ScheduledPrompt("Daily", "0 23 * * *", "", "", "UTC", 100, fixed = fixed)
        val digest = fixed.approval("project", job)
        fun allowed(candidate: ScheduledPrompt = job, installed: NamedApp = app, projectId: String = "project",
                    decision: ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision =
                        ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision.NONE) =
            requireNotNull(candidate.fixed).permitted(WorkflowOptions(scheduling = true,
                apps = listOf(installed), jobs = listOf(candidate)), candidate, projectId, digest) { decision }
        assertTrue(allowed())
        assertTrue(allowed(job.copy(next = 200, last = "Checking")))
        assertFalse(allowed(projectId = "other"))
        assertFalse(allowed(installed = app.copy(binding = "changed")))
        assertFalse(allowed(installed = app.copy(enabled = false)))
        assertFalse(allowed(job.copy(cron = "0 10 * * *")))
        assertFalse(allowed(job.copy(enabled = false)))
        assertFalse(allowed(decision = ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision.ASK))
        assertFalse(allowed(decision = ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision.DENY))
        for (changed in listOf(fixed.copy(query = ""), fixed.copy(path = "other"),
            fixed.copy(body = """{"hours":7}"""), fixed.copy(app = app.copy(update = true), method = "patch"))) {
            assertFalse(allowed(job.copy(fixed = changed), changed.app))
        }
        val missed = requireNotNull(job.advance(161))
        assertFalse(missed.second)
        assertEquals(1, missed.first.missed)
        assertEquals(fixed, missed.first.fixed)
    }

    fun testAppOAuthRejectsWrongIssuerCallbackReplayAndInvalidTokens() {
        val service = ee.carlrobert.codegpt.integrations.AppAuthorization(
            "https://issuer.example.invalid/token", "example", "issues read")
        assertEquals("grant_type=client_credentials&scope=issues+read", service.serviceForm())
        assertEquals("example:sample%2Bsecret", String(java.util.Base64.getDecoder().decode(service.basic("sample+secret"))))
        val auth = service.copy(authorizeUrl = "https://issuer.example.invalid/start",
            redirect = "https://app.example.invalid/return")
        assertTrue(runCatching { auth.copy(authorizeUrl = "https://other.example.invalid/start").validate() }.isFailure)
        val login = auth.Login()
        val state = login.link.substringAfter("&state=").substringBefore("&")
        assertTrue(login.link.contains("code_challenge_method=S256"))
        assertFalse(login.link.contains("verifier"))
        val response = auth.redirect + "?code=sample&state=" + state
        for (invalid in listOf(response + "&state=other", response + "wrong", response + "#fragment",
            response.replace("app.", "other."), response + "&error=denied")) {
            assertTrue(runCatching { login.exchange(invalid) }.isFailure)
        }
        val form = login.exchange(response)
        assertTrue(form.contains("code_verifier="))
        assertTrue(runCatching { login.exchange(response) }.isFailure)
        val grant = auth.grant("""{"token_type":"Bearer","access_token":"sample_value","expires_in":60}""".toByteArray(),
            "previous", 1000)
        assertEquals("previous", grant.refresh)
        assertEquals(61000L, grant.expires)
        assertTrue(runCatching { auth.grant("""{"token_type":"Basic","access_token":"sample_value"}""".toByteArray()) }.isFailure)
    }

    fun testParallelCodingKeepsFilesExclusiveAndRechecksRevocation() = runBlocking<Unit> {
        val profile = ee.carlrobert.codegpt.settings.agents.SubagentDefaults.defaults().single { it.title == "General Task" }
        val batch = ee.carlrobert.codegpt.agent.ReaderBatch(2, true) { profile }
        val calls = listOf("left", "right").map { id -> PromptMessage.Tool.Call(id, "Task",
            """{"description":"Edit $id","prompt":"Change $id","subagent_type":"General Task"}""", ResponseMetaInfo.Empty) }
        val ready = CompletableDeferred<Unit>()
        val first = CompletableDeferred<Unit>()
        val shared = java.nio.file.Path.of("feature.kt")
        val outcomes = withTimeout(5000) {
            batch.dispatch(calls) {
                val child = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[ee.carlrobert.codegpt.agent.ParallelChild])
                suspend fun write(path: java.nio.file.Path) = child.writes.submit(child.id, path, child.authorized,
                    { "denied" }, { true }) { "written" }
                if (child.id == "left") {
                    ready.await()
                    listOf(write(shared)).also { first.complete(Unit) }
                } else {
                    ready.complete(Unit)
                    first.await()
                    assertEquals("denied", write(java.nio.file.Path.of("FEATURE.kt")))
                    listOf(write(java.nio.file.Path.of("other.kt")))
                }
            }
        }
        assertThat(outcomes).containsExactly("written", "written")
        var active = true
        val writes = ee.carlrobert.codegpt.agent.BatchWrites()
        assertEquals("denied", writes.submit("owner", shared, { active }, { "denied" },
            { active = false; true }) { "written" })
    }

    fun testParallelReadersOverlapInOrderAndWaitBeforeWrites() = runBlocking<Unit> {
        val profiles = ee.carlrobert.codegpt.settings.agents.SubagentDefaults.defaults()
        val execution = ChildTaskExecution()
        fun task(id: String, profile: String = "Explorer") = PromptMessage.Tool.Call(id, "Task",
            """{"description":"Check $id","prompt":"Inspect $id","subagent_type":"$profile"}""", ResponseMetaInfo.Empty)
        val calls = listOf(task("first"), task("second"), task("writer", "General Task"), task("last"))
        val readers = ee.carlrobert.codegpt.agent.ReaderBatch(2) { name -> profiles.find { it.title == name } }
        val both = CompletableDeferred<Unit>()
        val finished = mutableListOf<String>()
        val ordered = withTimeout(5000) {
            readers.dispatch(calls) { batch ->
                val id = requireNotNull(batch.single().id)
                val context = kotlinx.coroutines.currentCoroutineContext()[ee.carlrobert.codegpt.agent.ParallelChild]
                if (id == "first" || id == "second") assertEquals(id, context?.id) else assertNull(context)
                execution.run("shared", context != null) {
                    if (id == "first") both.await()
                    finished.add(id)
                    if (id == "second") both.complete(Unit)
                    listOf(id)
                }
            }
        }
        assertThat(ordered).containsExactly("first", "second", "writer", "last")
        assertThat(finished).containsExactly("second", "first", "writer", "last")
        for (inputs in listOf(listOf(task("a"), task("a")), listOf(task("b"), task("b").copy(id = "c")),
                listOf(task("d"), task("e", "Unknown")))) {
            readers.dispatch(inputs) {
                assertNull(kotlinx.coroutines.currentCoroutineContext()[ee.carlrobert.codegpt.agent.ParallelChild])
                listOf(Unit)
            }
        }
        val started = Channel<Unit>(2)
        var stopped = 0
        val run = launch {
            readers.dispatch<Unit>(calls) {
                started.send(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { stopped++ }
            }
        }
        withTimeout(5000) { repeat(2) { started.receive() } }
        run.cancelAndJoin()
        assertEquals(2, stopped)
    }

    fun testBackgroundJobsStayLocalBoundedAndSessionScoped() = runBlocking<Unit> {
        val jobs = ee.carlrobert.codegpt.integrations.TerminalJobs(this)
        jobs.start("one", "private command", "unused") { false }
        val entry = jobs.list("one").single()
        entry.worker.join()
        assertEquals("Permission revoked", entry.state)
        assertNull(jobs.find("two", entry.id))
        assertFalse(entry.toString().contains("private"))
        entry.append("secret" + "x".repeat(20000) + "\u0000\u202eend")
        assertTrue(entry.output().startsWith("[Earlier output omitted]"))
        assertTrue(entry.output().endsWith("xend"))
        assertFalse(entry.output().contains("secret"))
        assertFalse(entry.toString().contains("end"))
        jobs.close("one")
        assertTrue(jobs.list("one").isEmpty())
    }

    fun testWorktreeNamesAndWorkerSettingsFailClosed() {
        for (name in listOf("..", "../repo", "a/b", "C:\\repo", "CON", "com1", "-option", "a.lock", "x".repeat(49)))
            assertFalse(ee.carlrobert.codegpt.integrations.GitWorktrees.valid(name))
        assertTrue(ee.carlrobert.codegpt.integrations.GitWorktrees.valid("issue_42-test"))
        val initial = ee.carlrobert.codegpt.integrations.WorkflowOptions()
        assertFalse(initial.worktrees || initial.background)
        assertEquals(1, initial.parallelReaders)
        assertFalse(initial.signature() == initial.copy(worktrees = true).signature())
        assertFalse(initial.signature() == initial.copy(background = true).signature())
        assertFalse(initial.signature() == initial.copy(parallelReaders = 2).signature())
    }

    fun testChildTasksWaitForTheirSharedConnectionAndCancelCleanly() = runBlocking<Unit> {
        val execution = ChildTaskExecution()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            execution.run("shared") {
                events += "first"
                release.await()
                events += "first completed"
            }
        }
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            execution.run("shared") { events += "cancelled child started" }
        }
        execution.run("other") { events += "other connection" }
        assertThat(events).containsExactly("first", "other connection")
        waiting.cancelAndJoin()
        release.complete(Unit)
        first.join()
        execution.run("shared") { events += "next child" }
        assertThat(events).containsExactly("first", "other connection", "first completed", "next child")
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    fun testUsageDefaultsEstimatesAndStreamingRefresh() {
        val history = checkNotNull(UsageHistory.getInstance())
        val original = history.getState()
        val settings = UsageConfigurable()
        try {
            history.loadState(UsageHistory().getState())
            val components = settingsComponents(settings.createComponent()).toList()
            val toggles = components.filterIsInstance<javax.swing.JCheckBox>()
            assertTrue(toggles.single { it.text == "Record local token usage" }.isSelected)
            assertTrue(toggles.single { it.text == "Request token counts in streaming responses" }.isSelected)
            components.filterIsInstance<JToggleButton>().single { it.text == "Analytics" }.doClick(0)
            val table = components.filterIsInstance<JTable>().single { it.accessibleContext.accessibleName == "Usage data" }
            val request = prompt("fixture") { user("PRIVATE_INPUT_MARKER") }
            fun receive(vararg frames: StreamFrame) {
                PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                    runBlocking {
                        kotlinx.coroutines.flow.flowOf(*frames).withStreamingUsage(request, "fixture", FeatureType.AGENT)
                            .collect { }
                    }
                })
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            }
            receive(StreamFrame.TextDelta("Unfinished"))
            assertTrue(history.getState().days.isEmpty())
            receive(StreamFrame.TextDelta("PRIVATE_OUTPUT_MARKER"), StreamFrame.End())
            val estimate = history.getState().days.single().estimatedTokens
            assertTrue(estimate > 0)
            assertEquals("Not reported", table.getValueAt(0, 1))
            assertEquals(estimate.toString(), table.getValueAt(0, 5))
            val streamJson = kotlinx.serialization.json.Json {
                namingStrategy = kotlinx.serialization.json.JsonNamingStrategy.SnakeCase
                ignoreUnknownKeys = true
                explicitNulls = false
            }
            val usage = checkNotNull(ee.carlrobert.codegpt.agent.clients.decodeInternalChatStreamChunk(
                streamJson,
                """{"id":"fixture","object":"chat.completion.chunk","created":1,"model":"test","choices":[],
                    "usage":{"prompt_tokens":4,"completion_tokens":5,"total_tokens":9,
                    "prompt_tokens_details":{"cached_tokens":0},"completion_tokens_details":{"reasoning_tokens":3}}}""",
                null
            ).usage)
            val end = StreamFrame.End("stop", ResponseMetaInfo.Empty.copy(
                inputTokensCount = usage.promptTokens, outputTokensCount = usage.completionTokens,
                totalTokensCount = usage.totalTokens).withTokenDetails(usage))
            receive(StreamFrame.TextDelta("Reported"), end, end)
            assertEquals("9", table.getValueAt(0, 1))
            assertEquals("1 / 2", table.getValueAt(0, 4))
            val day = history.getState().days.single()
            assertTrue(day.localTokens > estimate)
            assertEquals(day.localTokens.toString(), table.getValueAt(0, 5))
            assertTrue(table.getValueAt(0, 6).toString().contains("%"))
            assertEquals("0", table.getValueAt(0, 7))
            assertEquals("3", table.getValueAt(0, 8))
            assertEquals("1", table.getValueAt(0, 9))
            assertEquals(estimate + 9, day.chartTokens)
            assertEquals(9L, day.comparedReported)
            val xml = XmlSerializer.serialize(history.getState())
            assertThat(com.intellij.openapi.util.JDOMUtil.writeElement(xml))
                .doesNotContain("PRIVATE_INPUT_MARKER", "PRIVATE_OUTPUT_MARKER")
            val restored = XmlSerializer.deserialize(xml, UsageHistoryState::class.java)
            assertEquals(day, restored.days.single())
            assertEquals(day, restored.dimensions.single().usage)
            assertEquals(estimate, restored.days.single().estimatedTokens)
            assertEquals(1L, restored.days.single().responsesWithEstimate)
            val off = UsageHistory().apply { setPreferences(false, false) }
            val saved = XmlSerializer.serialize(off.getState())
            val preferences = XmlSerializer.deserialize(saved, UsageHistoryState::class.java)
            assertFalse(preferences.tracking)
            assertFalse(preferences.streamUsage)
        } finally {
            settings.disposeUIResources()
            history.loadState(original)
        }
    }

    fun testLocalUsagePersistsCountsAndMissingCoverage() {
        val history = UsageHistory().apply { setPreferences(tracking = true, streamUsage = false) }
        val day = LocalDate.of(2028, 2, 29)
        history.record(day, 100, 20, 120)
        history.record(day, null, null, 45)
        history.record(day, null, null, null)
        history.record(day, 50, null, null)
        history.setPreferences(tracking = false, streamUsage = true)
        history.record(day, 10, 10, 20)

        val xml = XmlSerializer.serialize(history.getState())
        val restored = UsageHistory()
        restored.loadState(XmlSerializer.deserialize(xml, UsageHistoryState::class.java))
        val stored = restored.getState().days.single()
        assertThat(stored.day).isEqualTo(day.toEpochDay())
        assertThat(stored.totalTokens).isEqualTo(165)
        assertThat(stored.inputTokens).isEqualTo(100)
        assertThat(stored.outputTokens).isEqualTo(20)
        assertThat(stored.responses).isEqualTo(4)
        assertThat(stored.responsesWithUsage).isEqualTo(2)
        assertThat(stored.responsesWithBreakdown).isEqualTo(1)
        assertThat(restored.getState().tracking).isFalse()
        assertThat(restored.getState().streamUsage).isTrue()
    }

    fun testUsagePeriodsHandleLeapDaysAndYearBoundaries() {
        val history = UsageHistory().apply { setPreferences(tracking = true, streamUsage = false) }
        val leapDay = LocalDate.of(2028, 2, 29)
        history.record(leapDay, 30, 10, null)
        history.record(leapDay.plusDays(1), 20, 10, 30)
        history.record(LocalDate.of(2027, 12, 31), 100, 10, 110)
        val days = history.getState().days

        assertThat(UsagePeriod.DAY.bins(leapDay, days).single().totalTokens).isEqualTo(40)
        assertThat(UsagePeriod.WEEK.bins(leapDay, days).map { it.totalTokens }).containsExactly(0, 40, 30, 0, 0, 0, 0)
        assertThat(UsagePeriod.MONTH.bins(leapDay, days)).hasSize(29)
        assertThat(UsagePeriod.YEAR.bins(leapDay, days).map { it.totalTokens }.take(3)).containsExactly(0, 40, 30)
    }

    fun testUsageHourlyDashboardFiltersAndPersistence() {
        val history = checkNotNull(UsageHistory.getInstance())
        val original = history.getState()
        val settings = UsageConfigurable()
        try {
            history.loadState(UsageHistory().getState())
            val day = LocalDate.of(2024, 2, 29)
            history.record(day, 2000, 15, null, "fixture", FeatureType.AGENT, hour = 9)
            history.record(day, null, null, null, "second", FeatureType.CHAT, hour = 9) { 30 }
            history.recordTool("Read", true, day.atTime(9, 40))
            history.recordTool("PRIVATE_UNKNOWN_TOOL", false, day.atTime(9, 55))
            val pane = settings.createComponent()
            fun components() = settingsComponents(pane)
            components().filterIsInstance<JSpinner>().single().value =
                Date.from(day.atStartOfDay(ZoneId.systemDefault()).toInstant())
            fun plots() = components().filterIsInstance<UsagePlot>().toList()
            fun tip(index: Int) = (plots()[index].getComponent(9) as JButton).toolTipText
            assertEquals(3, plots().size)
            assertTrue(plots().all { it.componentCount == 24 })
            assertThat(tip(0)).contains("09:00", "Agent", "Chat")
            assertThat(tip(1)).contains("Read", "Other")
            assertThat(tip(2)).contains("fixture", "second")
            val filters = components().filterIsInstance<JComboBox<*>>().toList()
            filters.single { it.selectedItem == "All agents" }.selectedIndex = 2
            assertThat(tip(1)).contains("Read").doesNotContain("Other")
            filters.single { it.selectedItem == "By Feature" }.selectedIndex = 2
            assertThat(tip(0)).contains("Input", "Output", "Estimated tokens")
            val table = components().filterIsInstance<JTable>().single { it.accessibleContext.accessibleName == "Model usage" }
            assertEquals(2, table.rowCount)
            assertEquals(2015L, table.getValueAt(0, 5))
            assertEquals(30L, table.getValueAt(1, 5))
            for (width in listOf(420, 920)) for (plot in plots()) {
                plot.setSize(width, 220)
                plot.doLayout()
                val image = java.awt.image.BufferedImage(width, 220, java.awt.image.BufferedImage.TYPE_INT_ARGB)
                val graphics = image.createGraphics()
                try {
                    for (dark in listOf(false, true)) {
                        plot.background = if (dark) java.awt.Color.DARK_GRAY else java.awt.Color.WHITE
                        plot.foreground = if (dark) java.awt.Color.WHITE else java.awt.Color.BLACK
                        plot.paint(graphics)
                    }
                } finally {
                    graphics.dispose()
                }
                assertTrue((0 until width).any { x -> (0 until 220).any { y -> image.getRGB(x, y) != 0 } })
            }
            components().filterIsInstance<javax.swing.JCheckBox>().single { it.text == "Show values" }.doClick(0)
            components().filterIsInstance<javax.swing.JCheckBox>().single { it.text == "Tool activity" }.doClick(0)
            assertEquals(2, plots().size)
            assertTrue(settings.isModified())
            settings.apply()
            assertFalse(settings.isModified())
            val xml = XmlSerializer.serialize(history.getState())
            assertThat(com.intellij.openapi.util.JDOMUtil.writeElement(xml)).doesNotContain("PRIVATE_UNKNOWN_TOOL")
            val restored = XmlSerializer.deserialize(xml, UsageHistoryState::class.java)
            assertEquals(history.getState().hours, restored.hours)
            assertEquals(history.getState().tools, restored.tools)
            assertFalse(restored.display.values)
            assertFalse(restored.display.toolActivity)
            components().filterIsInstance<JToggleButton>().single { it.text == "Analytics" }.doClick(0)
            val data = components().filterIsInstance<JTable>().single { it.accessibleContext.accessibleName == "Usage data" }
            assertEquals(25, data.rowCount)
            assertEquals("23:00", data.getValueAt(1, 0))
            assertEquals("09:00", data.getValueAt(15, 0))
            assertEquals(data.getValueAt(0, 1), data.getValueAt(15, 1))
            assertEquals("1 / 2", data.getValueAt(15, 4))
        } finally {
            settings.disposeUIResources()
            history.loadState(original)
        }
    }

    fun testUsageDailyTotalsWithoutHoursAndFirstNewResponse() {
        val history = checkNotNull(UsageHistory.getInstance())
        val original = history.getState()
        val settings = UsageConfigurable()
        val date = LocalDate.of(2025, 4, 3)
        try {
            val fixture = UsageHistory().apply {
                record(date, 70, 4, 74, "fixture", FeatureType.AGENT, hour = 8)
                record(date, 20, 5, 25, "fixture", FeatureType.CHAT, hour = 10)
            }.getState().apply { hours.clear() }
            history.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(fixture), UsageHistoryState::class.java))
            val pane = settings.createComponent()
            fun parts() = settingsComponents(pane)
            fun graph() = parts().filterIsInstance<UsagePlot>().first()
            fun table() = parts().filterIsInstance<JTable>().single { it.accessibleContext.accessibleName == "Usage data" }
            fun view(label: String) = parts().filterIsInstance<JToggleButton>().single { it.text == label }.doClick(0)
            parts().filterIsInstance<JSpinner>().single().value =
                Date.from(date.atStartOfDay(ZoneId.systemDefault()).toInstant())
            assertEquals(1, graph().componentCount)
            assertThat((graph().getComponent(0) as JButton).toolTipText).contains("99 tokens", "Agent 74", "Chat 25")
            val labels = parts().filterIsInstance<javax.swing.JLabel>().map { it.text }.toList()
            assertThat(labels).anyMatch { it?.contains("Only the daily total") == true }
            assertThat(labels).anyMatch { it?.startsWith("No tool calls recorded") == true }
            view("Analytics")
            assertEquals(1, table().rowCount)
            assertEquals("99", table().getValueAt(0, 1))
            view("Overview")
            history.record(date, 8, 3, 11, "fixture", FeatureType.AGENT, hour = 16)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(24, graph().componentCount)
            assertThat((graph().getComponent(16) as JButton).toolTipText).contains("16:00", "11 tokens")
            assertThat((graph().getComponent(8) as JButton).toolTipText).contains("No responses")
            assertTrue(parts().filterIsInstance<javax.swing.JLabel>().any {
                it.text?.contains("1 of 3 responses. 99 tokens") == true
            })
            view("Analytics")
            assertEquals("110", table().getValueAt(0, 1))
            assertEquals("Hour unknown", table().getValueAt(1, 0))
            assertEquals("99", table().getValueAt(1, 1))
            assertEquals("16:00", table().getValueAt(9, 0))
            assertEquals("11", table().getValueAt(9, 1))
            assertEquals(1, history.getState().hours.size)
        } finally {
            settings.disposeUIResources()
            history.loadState(original)
        }
    }

    fun testUsageYearPaintsCalendarAndReplacesMonthlyPlot() {
        val history = checkNotNull(UsageHistory.getInstance())
        val original = history.getState()
        val settings = UsageConfigurable()
        val date = LocalDate.of(2024, 2, 29)
        try {
            history.loadState(UsageHistory().apply {
                record(date, 40, 6, 46, "fixture", FeatureType.CHAT)
                record(date.minusDays(1), 10, 5, 15, "fixture", FeatureType.CHAT)
                record(date.plusMonths(1), 4, 5, 9, "fixture", FeatureType.AGENT)
                record(date.minusYears(1), 200, 50, 250, "fixture", FeatureType.AGENT)
            }.getState())
            val pane = settings.createComponent()
            fun parts() = settingsComponents(pane)
            fun period(name: String) = parts().filterIsInstance<JToggleButton>().single { it.name == "usage." + name }.doClick(0)
            fun plot() = parts().filterIsInstance<UsagePlot>().first()
            fun grids() = parts().filterIsInstance<JTable>().filter { it.accessibleContext.accessibleName == "Annual activity" }
            parts().filterIsInstance<JSpinner>().single().value =
                Date.from(date.atStartOfDay(ZoneId.systemDefault()).toInstant())
            period("MONTH")
            for (width in listOf(480, 1640)) {
                assertEquals(29, plot().componentCount)
                period("YEAR")
                assertEquals(12, plot().componentCount)
                assertThat((plot().getComponent(1) as JButton).toolTipText).contains("2024-02", "61 tokens")
                assertThat((plot().getComponent(2) as JButton).toolTipText).contains("2024-03", "9 tokens")
                val grid = grids().single()
                grid.setSize(grid.preferredSize)
                grid.doLayout()
                val image = java.awt.image.BufferedImage(width, 300, java.awt.image.BufferedImage.TYPE_INT_ARGB)
                val canvas = image.createGraphics()
                try {
                    grid.paint(canvas)
                    plot().setSize(width, 220)
                    plot().doLayout()
                    plot().paint(canvas)
                } finally {
                    canvas.dispose()
                }
                val column = (0 until grid.columnCount).first { grid.getValueAt(3, it)?.toString()?.startsWith("2024-02-29") == true }
                val renderer = grid.prepareRenderer(grid.getCellRenderer(3, column), 3, column)
                assertThat(renderer.accessibleContext.accessibleName).contains("2024-02-29", "46 tokens")
                period("MONTH")
                assertTrue(grids().none())
            }
            assertEquals(29, plot().componentCount)
        } finally {
            settings.disposeUIResources()
            history.loadState(original)
        }
    }

    fun testUsageSettingsRenderTheFourCalendarRanges() {
        checkOpenUsagePanelReceivesCompletedResponses()
        val settings = UsageConfigurable()
        try {
            val pane = settings.createComponent()
            fun all(component: Component): Sequence<Component> = sequence {
                yield(component)
                if (component is Container) component.components.forEach { yieldAll(all(it)) }
            }
            val ranges = all(pane).filterIsInstance<JToggleButton>().filter { it.name?.startsWith("usage.") == true }.toList()
            fun range(period: UsagePeriod) = ranges.single { it.name == "usage." + period.name }
            val overview = all(pane).filterIsInstance<JToggleButton>().singleOrNull { it.text == "Overview" }
            assertThat(overview).describedAs("Usage opens on the Overview dashboard").isNotNull()
            assertThat(checkNotNull(overview).isSelected).isTrue()
            assertTrue(range(UsagePeriod.DAY).isSelected)
            val analytics = all(pane).filterIsInstance<JToggleButton>().single { it.text == "Analytics" }
            analytics.doClick()
            all(pane).filterIsInstance<JToggleButton>().single { it.text == "Table" }.doClick()
            val chart = all(pane).filterIsInstance<JTable>()
                .single { it.accessibleContext.accessibleName == "Usage data" }
            val date = all(pane).filterIsInstance<JSpinner>().single()
            val zone = ZoneId.systemDefault()
            val today = LocalDate.now(zone)
            date.value = Date.from(today.atStartOfDay(zone).toInstant())
            assertThat(ranges.size).isEqualTo(4)
            assertThat(chart.columnCount).isEqualTo(10)
            assertEquals("IntraPilot estimate", chart.getColumnName(5))
            assertEquals("Difference", chart.getColumnName(6))
            assertEquals("Cached input", chart.getColumnName(7))
            assertEquals("Reasoning output", chart.getColumnName(8))
            range(UsagePeriod.DAY).doClick(0)
            assertThat(chart.rowCount).isBetween(2, 25)
            assertThat(chart.getValueAt(0, 0)).isEqualTo(today.toString())
            assertThat(chart.getValueAt(chart.rowCount - 1, 0)).isEqualTo("00:00")
            range(UsagePeriod.WEEK).doClick(0)
            assertThat(chart.rowCount).isEqualTo(today.dayOfWeek.value)
            assertThat(chart.getValueAt(0, 0)).isEqualTo(today.toString())
            range(UsagePeriod.MONTH).doClick(0)
            assertThat(chart.rowCount).isEqualTo(today.dayOfMonth)
            assertThat(chart.getValueAt(0, 0)).isEqualTo(today.toString())
            range(UsagePeriod.YEAR).doClick(0)
            assertThat(chart.rowCount).isEqualTo(today.monthValue)
            assertThat(chart.getValueAt(0, 0)).isEqualTo(today.month.getDisplayName(TextStyle.FULL, Locale.getDefault()))

            val previousMonth = today.minusMonths(1)
            date.value = Date.from(previousMonth.atStartOfDay(zone).toInstant())
            range(UsagePeriod.MONTH).doClick(0)
            val previousMonthLength = previousMonth.lengthOfMonth()
            assertThat(chart.rowCount).isEqualTo(previousMonthLength)
            assertThat(chart.getValueAt(0, 0)).isEqualTo(previousMonth.withDayOfMonth(previousMonthLength).toString())
            assertThat(chart.getValueAt(1, 0)).isEqualTo(previousMonth.withDayOfMonth(previousMonthLength - 1).toString())
            overview.doClick()
            assertTrue(range(UsagePeriod.MONTH).isSelected)
            val days = all(all(pane).filterIsInstance<UsagePlot>().first()).filterIsInstance<JButton>()
                .mapNotNull { it.accessibleContext.accessibleName?.substringBefore(" · ") }
                .filter { it.startsWith(previousMonth.toString().take(7)) }
                .toList()
            assertThat(days).containsExactlyElementsOf(
                (1..previousMonthLength).map { previousMonth.withDayOfMonth(it).toString() }
            )

            date.value = Date.from(today.plusMonths(1).atStartOfDay(zone).toInstant())
            assertThat(chart.rowCount).isZero()
        } finally {
            settings.disposeUIResources()
        }
    }

    private fun checkOpenUsagePanelReceivesCompletedResponses() {
        val history = checkNotNull(UsageHistory.getInstance())
        val original = history.getState()
        val settings = UsageConfigurable()
        try {
            history.loadState(UsageHistoryState())
            val pane = settings.createComponent()
            val components = settingsComponents(pane).toList()
            val recording = components.filterIsInstance<javax.swing.JCheckBox>().single { it.text == "Record local token usage" }
            assertTrue(recording.parent.isVisible)
            assertFalse(recording.isSelected)
            assertTrue(components.filterIsInstance<javax.swing.JLabel>().any { it.text == "Recording off" })
            recording.doClick(0)
            assertTrue(settings.isModified())
            settings.apply()
            components.filterIsInstance<JToggleButton>().single { it.text == "Analytics" }.doClick(0)
            components.filterIsInstance<JToggleButton>().single { it.name == "usage.DAY" }.doClick(0)
            val chart = components.filterIsInstance<JTable>().single { it.accessibleContext.accessibleName == "Usage data" }
            fun receive(feature: FeatureType, total: Int?) {
                PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                    UsageHistory.recordCompletedResponse(null, null, total, "fixture", feature)
                })
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            }
            receive(FeatureType.AGENT, null)
            assertEquals("Not reported", chart.getValueAt(0, 1))
            assertEquals("0 / 1", chart.getValueAt(0, 4))
            receive(FeatureType.CHAT, 11)
            assertEquals("11", chart.getValueAt(0, 1))
            assertEquals("1 / 2", chart.getValueAt(0, 4))
            components.filterIsInstance<JToggleButton>().single { it.text == "By Feature" }.doClick(0)
            receive(FeatureType.AGENT, 15)
            assertEquals("Agent", chart.getValueAt(0, 0))
            assertEquals("15", chart.getValueAt(0, 1))
            assertEquals("1 / 2", chart.getValueAt(0, 4))
            recording.doClick(0)
            receive(FeatureType.AGENT, 1)
            assertTrue(settings.isModified())
            assertFalse(recording.isSelected)
            assertEquals("16", chart.getValueAt(0, 1))
            settings.apply()
            receive(FeatureType.AGENT, 20)
            assertEquals(27L, history.getState().days.single().totalTokens)
        } finally {
            settings.disposeUIResources()
            history.loadState(original)
        }
    }

    fun testUsageAnnualGridDistinguishesMissingCountsFromZeroAndEmptyDays() {
        val history = checkNotNull(UsageHistory.getInstance())
        val original = history.getState()
        val fixture = UsageHistory().apply { setPreferences(tracking = true, streamUsage = false) }
        val leapDay = LocalDate.of(2024, 2, 29)
        fixture.record(leapDay.minusDays(1), null, null, null)
        fixture.record(leapDay, 0, 0, 0)
        val settings = UsageConfigurable()
        history.loadState(fixture.getState())
        try {
            val pane = settings.createComponent()
            fun all(component: Component): Sequence<Component> = sequence {
                yield(component)
                if (component is Container) component.components.forEach { yieldAll(all(it)) }
            }
            val date = all(pane).filterIsInstance<JSpinner>().single()
            date.value = Date.from(leapDay.atStartOfDay(ZoneId.systemDefault()).toInstant())
            all(pane).filterIsInstance<JToggleButton>().single { it.name == "usage.YEAR" }.doClick(0)
            val grid = all(pane).filterIsInstance<JTable>()
                .single { it.accessibleContext.accessibleName == "Annual activity" }
            assertThat(grid.rowCount).isEqualTo(7)
            assertThat(grid.columnCount).isEqualTo(53)
            val values = (0 until grid.columnCount).flatMap { week ->
                (0 until grid.rowCount).mapNotNull { row -> grid.getValueAt(row, week)?.toString() }
            }
            assertThat(values).anyMatch { it.startsWith("2024-02-27") && it.contains("No responses") }
            assertThat(values).anyMatch { it.startsWith("2024-02-28") && it.contains("Token count unavailable") }
            assertThat(values).anyMatch { it.startsWith("2024-02-29") && it.contains("0 tokens") }
            val column = (0 until grid.columnCount).first { grid.getValueAt(3, it)?.toString()?.startsWith("2024-02-29") == true }
            grid.changeSelection(3, column, false, false)
            assertThat(all(pane).filterIsInstance<com.intellij.ui.components.JBLabel>()
                .map { it.text }.filterNotNull().toList()).anyMatch { it.startsWith("2024-02-29") && it.contains("0 tokens") }
        } finally {
            settings.disposeUIResources()
            history.loadState(original)
        }
    }

    fun testSettingsHomeRoutesToTheExistingWorkflowsAndPreservesDrafts() {
        val settings = GeneralSettingsConfigurable()
        val home = checkNotNull(settings.createComponent())
        assertThat(linkLabels(home)).describedAs("The settings home provides direct workflow navigation")
            .containsExactly("Model Server", "Models", "Agent", "Chat and Editor", "Prompts", "Usage", "Advanced Settings")
        val displayName = settingsComponents(home).filterIsInstance<JBTextField>().single()
        val original = displayName.text
        displayName.text = "Unsaved display name fixture"
        assertThat(settings.isModified).isTrue()
        val modelServer = CustomServiceConfigurable()
        val group = object : ConfigurableGroup {
            override fun getDisplayName() = "Test settings"
            override fun getConfigurables() = arrayOf<Configurable>(modelServer)
        }
        val selected = mutableListOf<Configurable>()
        val dialog = object : Settings(listOf(group)) {
            override fun selectImpl(configurable: Configurable): AsyncPromise<Any?> =
                AsyncPromise<Any?>().apply {
                    selected.add(configurable)
                    setResult(null)
                }

            override fun getConfigurableWithInitializedUiComponentImpl(
                configurable: Configurable,
                ensureInitialized: Boolean
            ) = configurable

            override fun checkModifiedImpl(configurable: Configurable) = Unit

            override fun setSearchText(text: String?) = Unit
        }
        val contextLifetime = Disposer.newDisposable(testRootDisposable)
        val dataManager = DataManager.getInstance() as HeadlessDataManager
        dataManager.setTestDataProvider({ id -> if (id == Settings.KEY.name) dialog else null }, contextLifetime)
        try {
            val link = settingsComponents(home).filterIsInstance<ActionLink>().single { it.text == "Model Server" }
            assertThat(settings.preferredFocusedComponent).isSameAs(link)
            assertThat(dialog.find(CustomServiceConfigurable::class.java)).isSameAs(modelServer)
            assertThat(Settings.KEY.getData(dataManager.getDataContext(link))).isSameAs(dialog)
            link.doClick(0)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(selected).containsExactly(modelServer)
            assertThat(displayName.text).isEqualTo("Unsaved display name fixture")
            settings.reset()
            assertThat(displayName.text).isEqualTo(original)
            assertThat(settings.isModified).isFalse()
        } finally {
            Disposer.dispose(contextLifetime)
        }
    }

    fun testSettingsAgentAndChatEditorPagesHaveTaskFocusedLabels() {
        val agent = AgentConfigurable(project)
        val panel = checkNotNull(agent.createComponent())
        assertThat(linkLabels(panel)).containsExactly("Subagents", "Skills", "Hooks")
        assertThat(panel.preferredSize.width).isLessThanOrEqualTo(com.intellij.util.ui.JBUI.scale(640))
        val tabs = settingsComponents(panel).filterIsInstance<javax.swing.JTabbedPane>().single()
        assertEquals(2, tabs.tabCount)
        assertEquals("IntelliJ", tabs.getTitleAt(0))
        tabs.selectedIndex = 1
        assertFalse(agent.isModified())
        assertThat(ConfigurationConfigurable().displayName).isEqualTo("Chat and Editor")
    }

    fun testModelPickersListConnectionsDirectly() {
        val services = service<CustomServicesSettings>().state.services
        val original = services.toList()
        val east = CustomServiceSettingsState().apply {
            name = "East fixture"
            chatCompletionSettings.body["model"] = "shared-model"
        }
        val west = CustomServiceSettingsState().apply {
            name = "West fixture"
            chatCompletionSettings.body["model"] = "shared-model"
        }
        services.clear()
        services.addAll(listOf(east, west))
        try {
            val provider = ServiceType.CUSTOM_OPENAI
            val models = ModelSettings.getInstance().getAvailableModels(FeatureType.CHAT)
            val selected = mutableListOf<String>()
            val settings = SettingsModelComboBoxAction(FeatureType.CHAT, models.first(), {
                selected.add(it.selectionId)
            }, showConfigureModels = false)
            val context = DataContext.EMPTY_CONTEXT
            val chat = object : ModelComboBoxAction({}, provider, listOf(provider), false, FeatureType.CHAT) {
                fun popup(): DefaultActionGroup = createPopupActionGroup(createCustomComponent("Test"), context)
            }
            val agent = AgentModelComboBoxAction(
                project, AgentSession("model-picker-test", Conversation()), {}, provider, listOf(provider), false
            )

            val settingsPopup = settings.createPopupActionGroup(JButton(), context)
            val agentPopupMethod = AgentModelComboBoxAction::class.java.getDeclaredMethod(
                "createPopupActionGroup", JComponent::class.java, DataContext::class.java
            )
            agentPopupMethod.isAccessible = true
            val agentPopup = agentPopupMethod.invoke(
                agent, agent.createCustomComponent("Test"), context
            ) as DefaultActionGroup
            for (popup in listOf(settingsPopup, chat.popup())) {
                val actions = popup.getChildren(null)
                assertThat(actions.filterIsInstance<ActionGroup>()).isEmpty()
                assertThat(actions.map { it.templatePresentation.text })
                    .containsExactly("East fixture (shared-model)", "West fixture (shared-model)")
            }
            // The fixture connections have no approved endpoint.
            assertThat(agentPopup.getChildren(null).map { it.templatePresentation.text })
                .containsExactly("Use Default Model")

            assertThat(settings.templatePresentation.text).isEqualTo("East fixture (shared-model)")
            val westAction = settingsPopup.getChildren(null)[1]
            val event = AnActionEvent.createFromAnAction(westAction, null, "Test", context)
            westAction.update(event)
            assertThat(event.presentation.isEnabled).isTrue()
            westAction.actionPerformed(event)
            assertThat(selected).containsExactly(west.id)
            settings.updateTemplatePresentation(models.first())
            westAction.update(event)
            assertThat(event.presentation.isEnabled).isTrue()
        } finally {
            services.clear()
            services.addAll(original)
        }
    }

    fun testFirstModelRoleSelectionCanApplyAndReset() {
        val settings = ModelSettings.getInstance()
        val originalSettings = settings.state
        val services = service<CustomServicesSettings>().state.services
        val originalServices = services.toList()
        val connection = CustomServiceSettingsState().apply {
            name = "Model role fixture"
            chatCompletionSettings.body["model"] = "role-fixture"
        }
        val features = listOf(FeatureType.COMMIT_MESSAGE, FeatureType.AUTO_APPLY)

        try {
            services.clear()
            services.add(connection)
            settings.loadState(ModelSettingsState())
            val selections = features.associateWith { settings.getAvailableModels(it).single() }
            val canceled = ModelSettingsForm(initialModelSelections = selections)
            try {
                assertTrue(canceled.isModified())
                canceled.resetForm()
                assertFalse(canceled.isModified())
                features.forEach { assertNull(settings.state.getModelSelection(it)) }
            } finally {
                Disposer.dispose(canceled)
            }

            val accepted = ModelSettingsForm(initialModelSelections = selections)
            try {
                assertTrue(accepted.isModified())
                accepted.applyChanges()
                features.forEach { feature ->
                    assertEquals(connection.id, settings.getModelSelection(feature)?.selectionId)
                }
                assertFalse(accepted.isModified())
            } finally {
                Disposer.dispose(accepted)
            }
        } finally {
            services.clear()
            services.addAll(originalServices)
            settings.loadState(originalSettings)
        }
    }

    private fun linkLabels(component: Component): List<String> =
        settingsComponents(component).filterIsInstance<ActionLink>().map { it.text }.toList()

    private fun settingsComponents(component: Component): Sequence<Component> = sequence {
        yield(component)
        if (component is Container) component.components.forEach { yieldAll(settingsComponents(it)) }
    }

    fun testChatRetryRetainsEarlierContextAndExcludesLaterTurns() {
        val conversation = Conversation()
        val earlier = ee.carlrobert.codegpt.conversations.message.Message("SYNTHETIC_EARLIER")
        val selected = ee.carlrobert.codegpt.conversations.message.Message("SYNTHETIC_SELECTED")
        val later = ee.carlrobert.codegpt.conversations.message.Message("SYNTHETIC_LATER")
        listOf(earlier, selected, later).forEach { message ->
            message.response = message.prompt + "_REPLY"
            conversation.addMessage(message)
        }
        val reference = Conversation()
        val parameters = ee.carlrobert.codegpt.completions.ChatCompletionParameters
            .builder(project, conversation, selected)
            .history(listOf(reference))
            .build().toBuilder().retry(true).build()
        val prompt = ee.carlrobert.codegpt.completions.CompletionRequestFactory
            .getFactory(ServiceType.CUSTOM_OPENAI).createChatCompletionPrompt(parameters)

        assertEquals(listOf(reference), parameters.history)
        assertEquals(
            listOf("SYNTHETIC_EARLIER", "SYNTHETIC_SELECTED"),
            prompt.messages.filterIsInstance<PromptMessage.User>().map { it.content }
        )
        assertFalse(prompt.messages.any { it.content.contains("SYNTHETIC_LATER") })
    }

    fun testContextPickerLimitsRoundTripThroughConfigurationForm() {
        val form = ChatCompletionConfigurationForm()
        form.resetForm(ChatCompletionSettingsState().apply {
            contextPickerFileLimit = 30
            contextPickerFolderLimit = 12
        })
        assertThat(form.getFormState().contextPickerFileLimit).isEqualTo(30)
        assertThat(form.getFormState().contextPickerFolderLimit).isEqualTo(12)
    }

    fun testProjectInstructionsReadOnlyTheBoundedProjectRecipe() {
        val directory = FileUtil.createTempDirectory("intrapilot-project-instructions", null, true).toPath()
        val root = directory.toString()
        val rules = ee.carlrobert.codegpt.agent.AgentProjectRuleSource
        for (mode in ee.carlrobert.codegpt.agent.AgentRunMode.entries) {
            val session = AgentSession("instructions-$mode", Conversation().apply { isTemporary = true }, mode = mode)
            assertThat(session.ruleSource.fileName).isEqualTo("AGENTS.md")
            assertThat(ProxyAIAgent.loadProjectInstructions(root, session.ruleSource)).isNull()
        }
        Files.writeString(directory.resolve("PROXYAI.md"), "Legacy text")
        assertThat(ProxyAIAgent.loadProjectInstructions(root)).isNull()
        val agentsFile = directory.resolve("AGENTS.md")
        assertThat(rules.initialize(agentsFile, "Synthetic AGENTS rules")).isTrue()
        assertThat(rules.initialize(agentsFile, "Replacement")).isFalse()
        assertThat(ProxyAIAgent.loadProjectInstructions(root)).isEqualTo("Synthetic AGENTS rules")
        Files.writeString(agentsFile, "  ")
        assertThat(ProxyAIAgent.loadProjectInstructions(root)).isNull()
        Files.writeString(agentsFile, "x".repeat(1024 * 1024 + 1))
        assertThat(ProxyAIAgent.loadProjectInstructions(root)).isNull()
    }

    fun testPlanRendersProposedCodeChangesWithoutAnEditor() {
        val body = ChatMessageResponseBody(project, true, false, false, false, false, testRootDisposable, true)
        body.withResponse("Intro\n```kotlin\nval expected = 7\n```")
        body.withResponse("```kotlin:src/Plan.kt\n<<<<<<< SEARCH\nold\n=======\nnew\n>>>>>>> REPLACE\n```")

        assertThat(settingsComponents(body)
            .filterIsInstance<ee.carlrobert.codegpt.toolwindow.chat.editor.ResponseEditorPanel>().toList())
            .isEmpty()
        val previews = settingsComponents(body).filterIsInstance<javax.swing.JTextArea>().toList()
        assertThat(previews).isNotEmpty()
        assertThat(previews.none { it.isEditable }).isTrue()
        assertThat(body.transcriptText).contains("expected", "old", "new")
    }

    private fun runDiagnostics(file: Path): DiagnosticsTool.Result {
        return PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking {
                DiagnosticsTool(project, "diagnostics-audit", HookManager(project))
                    .execute(DiagnosticsTool.Args(file.toAbsolutePath().toString()))
            }
        })
    }

    private fun runSearch(args: IntelliJSearchTool.Args): IntelliJSearchTool.Result {
        return PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking {
                IntelliJSearchTool(project, "search-audit", HookManager(project)).execute(args)
            }
        })
    }

    fun testAgentKeepsDraftAndLandingWithoutModel() {
        val models = service<ModelSettings>()
        val saved = models.state.modelSelections.remove(FeatureType.AGENT.name)
        try {
            for (landing in listOf(true, false)) {
                var opened = false
                val session = AgentSession("no-model-$landing", Conversation())
                val panel = AgentToolWindowTabPanel(project, session,
                    initialMessageSubmitHandler = if (landing) ({ _ -> opened = true }) else null)
                try {
                    val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
                    input.setTextAndFocus("Keep this draft")
                    val send = settingsComponents(input).filterIsInstance<IconActionButton>()
                        .single { it.getClientProperty("actionCode") == "SUBMIT" }
                    assertTrue(send.isEnabled)
                    send.click()
                    assertFalse(opened)
                    assertEquals("Keep this draft", input.currentPromptText())
                    panel.submitMessage(MessageWithContext("Direct invocation"))
                    assertTrue(settingsComponents(panel).any { it.name == "agent.welcome" })
                    assertTrue(session.conversation.messages.isEmpty())
                } finally {
                    Disposer.dispose(panel)
                }
            }
        } finally {
            if (saved != null) models.state.modelSelections[FeatureType.AGENT.name] = saved
        }
    }

    private fun runEditFixture(args: EditTool.Args, approve: (ToolApprovalRequest) -> Boolean): EditTool.Result {
        val edit = ee.carlrobert.codegpt.agent.tools.ConfirmingEditTool(
            EditTool(project, "edit-fixture", HookManager(project))
        ) { name, details -> approve(ToolApprovalRequest.fromDetails(ToolApprovalType.EDIT, name, details)) }
        return PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { runBlocking { edit.execute(args) } })
    }

    fun testEditWhitespacePreviewAndFreshApproval() {
        val root = useSearchContentRoot()
        val original = "function demo() {\r\n\tif (ready) {\r\n\t\trun();\r\n\t}\r\n}\r\n"
        val path = root.resolve("demo.js")
        addSearchFile(root, "demo.js", original)
        val old = "    if (ready) {\n        run();\n    }"
        val args = EditTool.Args("demo.js", old, old.replace("run();", "start();"), "Update callback")
        val expected = original.replace("run();", "start();")
        val preferences = ee.carlrobert.codegpt.settings.agents.AgentPreferences(project)
        val op = ee.carlrobert.codegpt.settings.agents.AgentOperation.EDIT
        val previous = preferences.choice(op)
        val choice = ee.carlrobert.codegpt.settings.agents.AgentChoice.ALLOW
        fun setChoice(value: ee.carlrobert.codegpt.settings.agents.AgentChoice) =
            preferences.save(ee.carlrobert.codegpt.settings.agents.AgentOperation.entries.associateWith {
                if (it == op) value else preferences.choice(it)
            })
        try {
            setChoice(choice)
            fun verify(request: ToolApprovalRequest) {
                val preview = request.payload as EditPayload
                assertTrue(preview.adjusted)
                assertEquals(original.replace("\r\n", "\n"), preview.beforeContent)
                assertEquals(expected.replace("\r\n", "\n"), preview.proposedContent)
                assertEquals("\tif (ready) {\n\t\trun();\n\t}", preview.oldString)
                assertEquals(preview.oldString.replace("run();", "start();"), preview.newString)
                assertEquals(ee.carlrobert.codegpt.settings.agents.AgentChoice.ASK,
                    ee.carlrobert.codegpt.settings.agents.ChatPermissions(project).decide(request))
                assertNull(request.sessionLabel)
                assertEquals(original, Files.readString(path))
            }
            val rejected = runEditFixture(args) { verify(it); false } as EditTool.Result.Error
            assertThat(rejected.error).contains("rejected")
            assertEquals(original, Files.readString(path))
            val applied = runEditFixture(args) { verify(it); true } as EditTool.Result.Success
            assertEquals(2, applied.editLocations.single().line)
            assertThat(applied.adjustedNew).contains("\t\tstart();")
            assertEquals(expected, Files.readString(path))
        } finally {
            setChoice(previous)
        }
    }

    fun testEditReadPrefixesAndAmbiguousBlocks() {
        val root = useSearchContentRoot()
        val path = root.resolve("sample.js")
        val original = "const a = 1;\n\tcall();\n\tfinish();\n\tcall();\n"
        val file = addSearchFile(root, "sample.js", original)
        fun checkFailure(old: String, badge: String, all: Boolean = false) {
            val args = EditTool.Args("sample.js", old, "replace();", "Update", all)
            val failed = runEditFixture(args) { error("Unexpected approval") } as EditTool.Result.Error
            val card = ToolCallDescriptorFactory.create(project, EditTool.NAME, args, failed)
            assertEquals(badge, card.secondaryBadges.single().text)
            assertEquals(card.tooltip, card.secondaryBadges.single().tooltip)
            assertThat(card.tooltip).doesNotContain("PRIVATE", "replace();", root.toString())
            assertEquals(original, Files.readString(path))
        }
        checkFailure("    call();", "Multiple matches")
        checkFailure("    finish();", "Text not found", true)
        checkFailure("    PRIVATE();", "Text not found")
        checkFailure("    call( );", "Text not found")
        checkFailure("3\t\tcall();", "Check line numbers")
        val args = EditTool.Args(file.path, "2\t\tcall();\n3\t\tfinish();", "\tstart();\n\tfinish();", "Update")
        val tool = EditTool(project, "edit-stale", HookManager(project))
        val plan = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { runBlocking { tool.prepareApproval(args) } })
        assertEquals(original.replaceFirst("call();", "start();"), plan.mutation.after)
        val doc = requireNotNull(plan.mutation.document)
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { doc.setText(original + "other();") }
        val result = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { tool.executeApproved(args, plan) }
        }) as EditTool.Result.Error
        assertThat(result.error).contains("File changed")
        assertEquals(original + "other();", doc.text)
        assertEquals(original, Files.readString(path))
    }

    fun testFailedEditLoopAndCorrectedRetry() {
        val root = useSearchContentRoot()
        addSearchFile(root, "loop.js", "first();\nsecond();\n")
        fun edit(turn: Int, old: String = "PRIVATE") = PromptMessage.Tool.Call("edit-$turn", "Edit",
            """{"file_path":"loop.js","old_string":"$old","new_string":"updated","short_description":"Update $turn"}""",
            ResponseMetaInfo.Empty)
        val stopped = runParentFixture { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            when (turn) {
                1, 3, 5 -> listOf(edit(turn))
                2, 4 -> {
                    assertThat(results.last().content).contains("No exact match")
                    if (turn == 4) assertThat(results.last().content).contains("Skipped unchanged failed Edit")
                    listOf(PromptMessage.Tool.Call("read-$turn", "Read",
                        """{"file_path":"loop.js","offset":1,"limit":$turn}""", ResponseMetaInfo.Empty))
                }
                else -> error("Unexpected retry")
            }
        }
        assertThat(stopped).contains("Incomplete", "No exact match").doesNotContain("PRIVATE", "loop.js", "first();")
        var approvals = 0
        val result = runParentFixture(approve = { approvals++; true }) { turn, _ ->
            when (turn) {
                1 -> listOf(edit(turn))
                2 -> listOf(edit(turn, "second"))
                3 -> listOf(PromptMessage.Assistant("Verified", ResponseMetaInfo.Empty))
                else -> error("Unexpected retry")
            }
        }
        assertEquals("Verified", result)
        assertEquals(1, approvals)
        assertEquals("first();\nupdated();\n", Files.readString(root.resolve("loop.js")))
    }

    fun testApprovedEditCardNavigatesToFirstChangedLineAndColumn() {
        val relative = "nested/Location.java"
        val file = addSearchFile(useSearchContentRoot(), relative, "class Location {\n    int size = 1;\n}\n")
        val edit = EditTool(project, "location-fixture", HookManager(project))
        val args = EditTool.Args(relative, "size = 1", "size = 2", "Update size")
        val result = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { edit.executeApproved(args, edit.prepareApproval(args)) }
        })
        assertThat(result).isInstanceOf(EditTool.Result.Success::class.java)
        val card = ToolCallDescriptorFactory.create(project, EditTool.NAME, args, result)
        val link = requireNotNull(card.fileLink)
        assertEquals(2, link.line)
        assertEquals(8, link.column)
        assertEquals(file.path, link.path)
        val view = ToolCallView(card)
        settingsComponents(view).filterIsInstance<ActionLink>().single { it.text == file.name }.doClick()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        val active = requireNotNull(com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).selectedTextEditor)
        assertEquals(file, FileDocumentManager.getInstance().getFile(active.document))
        assertEquals(active.document.text.indexOf("size"), active.caretModel.offset)
    }

    fun testAgentFileCardsKeepWindowsBasenamesAndResolveProjectPaths() {
        val relative = "nested/Target.java"
        val file = addSearchFile(useSearchContentRoot(), relative, "class Target {}")
        val windows = file.path.replace('/', '\\')
        val write = ToolCallDescriptorFactory.create(
            project, WriteTool.NAME, WriteTool.Args(relative, "class Target {}"),
            WriteTool.Result.Success(file.path, 15, true, "Created")
        )
        val diagnostics = ToolCallDescriptorFactory.create(
            project, DiagnosticsTool.NAME, DiagnosticsTool.Args(relative),
            DiagnosticsTool.Result(relative, ee.carlrobert.codegpt.diagnostics.DiagnosticsFilter.ALL)
        )
        val read = ToolCallDescriptorFactory.create(project, ReadTool.NAME, ReadTool.Args(windows))
        assertEquals("Target.java", read.titleMain)
        assertEquals(file.path, write.fileLink?.path)
        assertEquals(file.path, diagnostics.fileLink?.path)
        val outside = ToolCallDescriptorFactory.create(project, ReadTool.NAME, ReadTool.Args("../Other.java"))
        assertTrue(outside.fileLink?.path.isNullOrBlank())
    }

    fun testAgentQuestionRemainsVisibleWhenAFileApprovalArrives() {
        val panel = AgentToolWindowTabPanel(project, AgentSession("question-preview", Conversation()))
        val events = panel.javaClass.getDeclaredField("eventHandler").apply { isAccessible = true }
            .get(panel) as AgentEventHandler
        val question = AskUserQuestionTool.Question("Select a format", "Format", listOf(
            AskUserQuestionTool.Option("Text", "Plain text"),
            AskUserQuestionTool.Option("Code", "Source code")
        ), false)
        val request = ToolApprovalRequest(ToolApprovalType.WRITE, "Write", "Add file",
            WritePayload("Queued.java", "class Queued {}", ""))
        fun link(label: String) = settingsComponents(panel).filterIsInstance<ActionLink>().singleOrNull { it.text == label }
        try {
            runBlocking {
                val asking = launch(start = CoroutineStart.UNDISPATCHED) {
                    events.askUserQuestions(AskUserQuestionTool.AskUserQuestionsModel(listOf(question)))
                }
                val writing = launch(start = CoroutineStart.UNDISPATCHED) { events.approveToolCall(request) }
                try {
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    assertNull(link("Accept"))
                    requireNotNull(link(CodeGPTBundle.get("ui.approval.submit"))).doClick()
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    kotlinx.coroutines.withTimeout(5000) {
                        while (link("Reject") == null) {
                            kotlinx.coroutines.yield()
                            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                        }
                    }
                    requireNotNull(link("Reject")).doClick()
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    assertNull(link("Accept"))
                } finally {
                    asking.cancelAndJoin()
                    writing.cancelAndJoin()
                }
            }
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testInlineReviewButtonsHaveActionLabelsWhenNoShortcutIsMapped() {
        val chips = ee.carlrobert.codegpt.ui.components.InlineEditChips
        var decision = ""
        val accept = chips.keyY { decision = "accepted" }
        val reject = chips.keyN { decision = "rejected" }
        assertEquals(CodeGPTBundle.get("ui.approval.accept"), accept.toolTipText)
        assertEquals(CodeGPTBundle.get("ui.approval.reject"), reject.toolTipText)
        for ((button, expected) in listOf(accept to "accepted", reject to "rejected")) {
            button.dispatchEvent(java.awt.event.MouseEvent(button, java.awt.event.MouseEvent.MOUSE_CLICKED,
                System.currentTimeMillis(), 0, 1, 1, 1, false))
            assertEquals(expected, decision)
        }
    }

    fun testAgentChangesCollapseAcrossRefreshAndExpand() {
        var decisions = 0
        val panel = RollbackPanel(project, "folding-fixture") { decisions++ }
        try {
            val refresh = panel.javaClass.declaredMethods.single { it.name == "refreshOperationsUI" }
                .apply { isAccessible = true }
            fun show(count: Int) {
                val changes = (1..count).map { FileChange("src/File$it.java", ChangeKind.ADDED, null) }
                refresh.invoke(panel, changes, java.time.Instant.EPOCH, "sample-run")
            }
            show(8)
            val header = settingsComponents(panel).filterIsInstance<ActionLink>().single { it.text == "Changes (8)" }
            val list = panel.components.filterIsInstance<javax.swing.JScrollPane>().single()
            val expanded = panel.preferredSize.height
            val arrow = header.icon
            assertNotNull(arrow)
            assertTrue(list.isVisible)
            header.doClick()
            assertFalse(list.isVisible)
            assertNotNull(header.icon)
            assertNotSame(arrow, header.icon)
            assertTrue(panel.preferredSize.height < expanded)
            assertEquals(panel.preferredSize.height, panel.maximumSize.height)
            show(9)
            assertEquals("Changes (9)", header.text)
            assertFalse(list.isVisible)
            header.doClick()
            assertTrue(list.isVisible)
            assertEquals(expanded, panel.preferredSize.height)
            assertEquals(9, (list.viewport.view as JPanel).components.count { it is JPanel })
            panel.setSize(194, expanded)
            panel.dispatchEvent(java.awt.event.ComponentEvent(panel, java.awt.event.ComponentEvent.COMPONENT_RESIZED))
            renderFixture(panel, 194, panel.preferredSize.height, "changes")
            val diff = settingsComponents(panel).filterIsInstance<IconActionButton>()
                .first { it.getClientProperty("actionCode") == "OPEN_DIFF" }
            val rect = javax.swing.SwingUtilities.convertRectangle(diff.parent, diff.bounds, list.viewport)
            assertTrue("Diff outside viewport $rect", rect.width > 0 && rect.x >= 0 &&
                rect.maxX <= list.viewport.width && rect.maxY <= list.viewport.height)
            show(0)
            assertFalse(panel.isVisible)
            assertEquals(0, decisions)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testGenericApprovalWrapsAndKeepsSessionAction() {
        var granted: Boolean? = null
        val panel = SimpleAgentApprovalPanel("Skill", null, { granted = it }, { fail("Unexpected rejection") },
            "Allow this skill in this chat")
        val link = settingsComponents(panel).filterIsInstance<ActionLink>().single { it.text.startsWith("Allow") }
        checkApprovalWrapping(link)
        assertNull(granted)
        link.doClick()
        assertEquals(true, granted)
    }

    private fun checkApprovalWrapping(session: ActionLink) {
        val row = session.parent as ApprovalLinks
        val reject = settingsComponents(row).filterIsInstance<ActionLink>().single { it.text == "Reject" }
        fun resizeTo(width: Int): java.awt.Rectangle {
            row.setSize(width, row.preferredSize.height)
            row.setSize(width, row.preferredSize.height)
            row.doLayout()
            reject.parent.doLayout()
            assertTrue(session.x + session.width <= width)
            assertTrue(session.y + session.height <= row.height)
            return javax.swing.SwingUtilities.convertRectangle(reject.parent, reject.bounds, row)
        }
        val wide = row.components.sumOf { it.preferredSize.width } + 40
        val right = resizeTo(wide)
        assertTrue(session.x >= right.x + right.width)
        assertTrue(right.centerY in session.y.toDouble()..(session.y + session.height).toDouble())
        val height = row.height
        val below = resizeTo(maxOf(session.preferredSize.width, row.components.dropLast(1).sumOf { it.preferredSize.width }))
        assertTrue(session.y >= below.y + below.height)
        assertTrue(row.height > height)
        resizeTo(wide)
        assertEquals(height, row.height)
    }

    fun testAgentEditApprovalReleasesViewerAfterDecision() = checkPreviewReleased(true)

    fun testAgentWriteApprovalReleasesEditorAfterDecision() = checkPreviewReleased(false)

    private fun checkPreviewReleased(edit: Boolean) {
        val panel = AgentToolWindowTabPanel(project, AgentSession("preview-fixture", Conversation()))
        val events = panel.javaClass.getDeclaredField("eventHandler").apply { isAccessible = true }
            .get(panel) as AgentEventHandler
        val request = if (edit) {
            ToolApprovalRequest(ToolApprovalType.EDIT, "Edit", "Change value",
                EditPayload("Example.java", "1", "2", false, "int n = 2;", "int n = 1;"))
        } else {
            ToolApprovalRequest(ToolApprovalType.WRITE, "Write", "Add file",
                WritePayload("Example.java", "class Example {}", ""))
        }
        val factory = EditorFactory.getInstance()
        val original = factory.allEditors.toSet()
        try {
            runBlocking {
                val pending = launch(start = CoroutineStart.UNDISPATCHED) { events.approveToolCall(request) }
                try {
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    kotlinx.coroutines.withTimeout(5000) {
                        while (settingsComponents(panel).filterIsInstance<ActionLink>().none { it.text == "Accept" }) {
                            kotlinx.coroutines.yield()
                            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                        }
                    }
                    val preview = factory.allEditors.single { it !in original && it.document.text.contains(if (edit) "int n" else "class Example") }
                    val sessionText = if (edit) "Allow edits in this chat" else "Allow writes in this chat"
                    val accept = settingsComponents(panel).filterIsInstance<ActionLink>().single { it.text == sessionText }
                    checkApprovalWrapping(accept)
                    accept.doClick()
                    val repeat = kotlinx.coroutines.withTimeout(5000) { events.approveToolCall(request.copy()) }
                    assertTrue("Repeating the same operation should reuse the chat permission", repeat)
                    events.clearSessionGrants()
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    assertTrue("Approval preview must be released immediately", preview.isDisposed)
                } finally {
                    pending.cancelAndJoin()
                }
            }
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testAgentDiffHighlightsReadOnlySnapshotsByFileName() {
        val before = "class Sample {\n    int value = 1;\n}\n"
        val after = before.replace("1", "42")
        val request = DiffViewAction.snapshotRequest(project, "src\\Sample.java", before, after, "Edit File")
        assertEquals(2, request.contents.size)
        request.contents.forEachIndexed { index, item ->
            val side = item as DocumentContent
            assertEquals(listOf(before, after)[index], side.document.text)
            assertFalse(side.document.isWritable)
            assertNull(FileDocumentManager.getInstance().getFile(side.document))
            val highlighter = requireNotNull(DiffUtil.initEditorHighlighter(project, side, side.document.charsSequence))
            val keyword = highlighter.createIterator(0)
            val literal = highlighter.createIterator(side.document.text.indexOf("= ") + 2)
            assertEquals(JavaTokenType.CLASS_KEYWORD, keyword.tokenType)
            assertEquals(JavaTokenType.INTEGER_LITERAL, literal.tokenType)
            assertThat(keyword.textAttributes).isNotEqualTo(literal.textAttributes)
        }
        for (path in listOf("src/new.unknownfixture", "src/image.png")) {
            val write = DiffViewAction.snapshotRequest(project, path, "", after, "Write File")
            assertTrue(write.contents.all { it.contentType == FileTypes.PLAIN_TEXT })
        }
    }

    fun testAgentInlineDiffShowsChangedLinesWithJavaHighlighting() {
        val before = "class Sample {\n    int value = 1;\n}\n"
        val after = before.replace("1", "42")
        val editor = ChatEditorFactory.createApprovalDiffEditor(project, "src/Sample.java", before, after, testRootDisposable)
        val viewer = requireNotNull(ResponseEditorPanel.RESPONSE_EDITOR_DIFF_VIEWER_KEY.get(editor))
        try {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertFalse(viewer.diffChanges.isNullOrEmpty())
            val text = editor.document.text
            assertTrue(text.contains("value = 1;"))
            assertTrue(text.contains("value = 42;"))
            val keyword = editor.highlighter.createIterator(text.indexOf("class"))
            val number = editor.highlighter.createIterator(text.indexOf("42"))
            assertThat(keyword.textAttributes).isNotEqualTo(number.textAttributes)
        } finally {
            Disposer.dispose(viewer)
        }
    }

    fun testTodoStatusAliasesInRegularAndTemporaryAgents() {
        val payload = """
            {"todos":[
                {"content":"Inspect sample","activeForm":"Inspecting sample","status":"in_progress"},
                {"content":"Check result","activeForm":"Checking result","status":"pending"},
                {"content":"Open sample","activeForm":"Opening sample","status":"completed"}
            ]}
        """.trimIndent()
        val json = koogJsonSerializer.decodeJSONElementFromString(payload) as ai.koog.serialization.JSONObject
        for (session in listOf("todo-fixture", "temporary-todo-fixture")) {
            val tool = TodoWriteTool(project, session, HookManager(project))
            val schema = ee.carlrobert.codegpt.agent.clients.AgentToolSchemaGenerator().generate(tool.descriptor)
            val required = schema.jsonObject.getValue("properties").jsonObject.getValue("todos")
                .jsonObject.getValue("items").jsonObject.getValue("required").jsonArray
            assertThat(required.map { it.jsonPrimitive.content }).containsExactlyInAnyOrder("content", "status", "activeForm")
            val args = tool.decodeArgs(json, koogJsonSerializer)
            assertTrue(args.title.isEmpty())
            assertEquals(listOf("IN_PROGRESS", "PENDING", "COMPLETED"), args.todos.map { it.status.name })
            assertEquals(args, ToolSpecs.decodeArgsOrNull(TodoWriteTool.NAME, json))
            assertEquals(args, ToolSpecs.decodeArgsOrNull(TodoWriteTool.NAME, payload))
            val result = runBlocking { tool.execute(args) }
            assertTrue(result.contains("Inspecting sample"))
            assertTrue(result.contains("Check result"))
            assertTrue(result.contains("Open sample"))
        }
        assertNull(ToolSpecs.decodeArgsOrNull(TodoWriteTool.NAME, payload.replace("in_progress", "invalid")))
        val panel = ee.carlrobert.codegpt.toolwindow.agent.ui.TodoListPanel()
        fun update(done: Int) {
            panel.updateTodos((0 until 9).map { index ->
                TodoWriteTool.TodoItem("Task $index", when {
                    index < done -> TodoWriteTool.TodoStatus.COMPLETED
                    index == done -> TodoWriteTool.TodoStatus.IN_PROGRESS
                    else -> TodoWriteTool.TodoStatus.PENDING
                }, "Working $index")
            })
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(settingsComponents(panel).filterIsInstance<javax.swing.JTextArea>()
                .any { it.text.startsWith("Plan: $done/9 completed") })
        }
        update(1)
        update(5)
        update(9)
    }

    fun testTodoCanUpdateWithoutRenamingTheTab() {
        val payload = """{"todos":[{"content":"Inspect sample","activeForm":"Inspecting sample","status":"IN_PROGRESS"}]}"""
        val args = ToolSpecs.decodeArgsOrNull(TodoWriteTool.NAME, payload) as TodoWriteTool.Args
        assertTrue(args.title.isBlank())
        val result = runBlocking { TodoWriteTool(project, "todo-fixture", HookManager(project)).execute(args) }
        assertTrue(result.contains("Inspecting sample"))
        assertNull(ToolSpecs.decodeArgsOrNull(TodoWriteTool.NAME, """{"title":"Missing list"}"""))
    }

    private fun nestedWrite(path: String, approve: suspend (ToolApprovalRequest) -> Boolean): WriteTool.Result {
        val tool = WriteTool(project, "nested-preview", HookManager(project))
        val confirmed = ee.carlrobert.codegpt.agent.tools.ConfirmingWriteTool(tool) { name, details ->
            approve(ToolApprovalRequest.fromDetails(ToolApprovalType.WRITE, name, details))
        }
        return PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { confirmed.execute(WriteTool.Args(path, "# Demo\r\nBody\n")) }
        })
    }

    fun testNestedWriteExactPreviewAndFreshApproval() {
        val root = useSearchContentRoot()
        val target = root.resolve("notes/projects/demo/phase1/README.md")
        val preferences = ee.carlrobert.codegpt.settings.agents.AgentPreferences(project)
        val op = ee.carlrobert.codegpt.settings.agents.AgentOperation.WRITE
        val previous = preferences.choice(op)
        val choice = ee.carlrobert.codegpt.settings.agents.AgentChoice.ALLOW
        fun setChoice(value: ee.carlrobert.codegpt.settings.agents.AgentChoice) =
            preferences.save(ee.carlrobert.codegpt.settings.agents.AgentOperation.entries.associateWith {
                if (it == op) value else preferences.choice(it)
            })
        try {
            setChoice(choice)
            val result = nestedWrite("notes/projects/demo/phase1/README.md") { request ->
                val preview = request.payload as WritePayload
                assertEquals(4, preview.newDirectoryCount)
                assertEquals(target, Path.of(preview.filePath))
                assertEquals("", preview.beforeContent)
                assertEquals("# Demo\nBody\n", preview.content)
                assertThat(preview.folderPreview).contains(root.relativize(target.parent).toString(), target.toString())
                assertFalse(Files.exists(root.resolve("notes")))
                assertEquals(ee.carlrobert.codegpt.settings.agents.AgentChoice.ASK,
                    ee.carlrobert.codegpt.settings.agents.ChatPermissions(project).decide(request))
                assertNull(request.sessionLabel)
                true
            }
            assertThat(result).isInstanceOf(WriteTool.Result.Success::class.java)
            assertEquals("# Demo\nBody\n", Files.readString(target))
            assertNotNull(LocalFileSystem.getInstance().findFileByNioFile(target))
        } finally {
            setChoice(previous)
        }
    }

    fun testNestedWriteRejectCancelAndRaces() {
        val root = useSearchContentRoot()
        val target = root.resolve("pending-folders/sub/part/README.md")
        assertFalse(Files.exists(root.resolve("pending-folders")))
        val rejected = nestedWrite(target.toString()) { false }
        assertThat((rejected as WriteTool.Result.Error).error).contains("not approved")
        assertFalse(Files.exists(root.resolve("pending-folders")))
        val cancelled = runCatching {
            nestedWrite(target.toString()) { throw kotlinx.coroutines.CancellationException("Stopped") }
        }.exceptionOrNull()
        assertTrue(generateSequence(cancelled) { it.cause }.any { it is java.util.concurrent.CancellationException })
        assertFalse(Files.exists(root.resolve("pending-folders")))
        val appeared = nestedWrite(target.toString()) {
            Files.createDirectory(root.resolve("pending-folders"))
            true
        }
        assertThat((appeared as WriteTool.Result.Error).error).contains("changed", "preview")
        assertFalse(Files.exists(target.parent.parent))
        val swapped = nestedWrite(target.toString()) {
            Files.move(root.resolve("pending-folders"), root.resolve("pending-original"))
            Files.createDirectory(root.resolve("pending-folders"))
            true
        }
        assertThat((swapped as WriteTool.Result.Error).error).contains("changed")
        assertFalse(Files.exists(target.parent.parent))
        val raced = nestedWrite(target.toString()) {
            Files.createDirectories(target.parent)
            Files.writeString(target, "independent")
            true
        }
        assertTrue(raced is WriteTool.Result.Error)
        assertEquals("independent", Files.readString(target))
    }

    fun testNestedWriteCancelDuringCreationOnlyCleansOwnEmptyFolders() {
        val root = useSearchContentRoot()
        val access = ee.carlrobert.codegpt.agent.tools.ProjectFileAccess(root.toString())
        val existing = Files.createDirectory(root.resolve("existing"))
        for (keep in listOf(false, true)) {
            val first = existing.resolve(if (keep) "keep" else "empty")
            val file = first.resolve("deep/README.md")
            val args = WriteTool.Args(file.toString(), "approved")
            val mutation = access.capture(project, file.toString(), args, true) { args.content }
            assertTrue(mutation.claim(args))
            var checks = 0
            val error = runCatching {
                access.createApprovedFile(mutation) {
                    if (++checks == 3) {
                        if (keep) Files.writeString(first.resolve("independent.md"), "other")
                        throw kotlinx.coroutines.CancellationException("Stop before file creation")
                    }
                }
            }.exceptionOrNull()
            assertTrue(error is kotlinx.coroutines.CancellationException)
            assertFalse(Files.exists(file.parent))
            assertEquals(keep, Files.exists(first))
            if (keep) assertEquals("other", Files.readString(first.resolve("independent.md")))
            assertTrue(Files.isDirectory(existing))
        }
    }

    fun testNestedWriteRejectsIgnoredProtectedAndLinkedTargets() {
        val root = useSearchContentRoot()
        val config = root.resolve(".intrapilot/settings.json")
        Files.createDirectories(config.parent)
        Files.writeString(config, """{"ignore":["ignored"],"permissions":{"deny":["Write(denied/sub/file.md)"]}}""")
        val original = Files.writeString(root.resolve("source.md"), "preserve")
        Files.createLink(root.resolve("alias.md"), original)
        for (name in listOf("ignored/sub/file.md", "denied/sub/file.md", "new/.git/file.md",
            "new/.idea/file.md", "../outside/sub.md", "alias.md", "alias.md/sub/file.md")) {
            val error = nestedWrite(name) { error("Unexpected approval for blocked target") }
            assertTrue(name, error is WriteTool.Result.Error)
        }
        val late = nestedWrite("later/sub/file.md") {
            Files.writeString(config, """{"ignore":["later/**"]}""")
            true
        }
        assertThat((late as WriteTool.Result.Error).error).contains("ignored")
        for (name in listOf("new", "ignored", "denied", "later")) assertFalse(Files.exists(root.resolve(name)))
        assertEquals("preserve", Files.readString(original))
    }

    fun testMalformedFourthCallDoesNotCreateAFourthFileReceipt() {
        val root = useSearchContentRoot()
        for (n in 1..3) addSearchFile(root, "receipt-check/$n.txt", "before")
        var approvals = 0
        val output = runParentFixture(approve = { approvals++; true }, maxSteps = 40) { turn, _ ->
            when (turn) {
                1 -> (1..3).map { n ->
                    PromptMessage.Tool.Call("edit-$n", "Edit",
                        """{"file_path":"receipt-check/$n.txt","old_string":"before","new_string":"after","short_description":"Update"}""",
                        ResponseMetaInfo.Empty)
                }
                2 -> listOf(PromptMessage.Tool.Call("invalid", "Edit", "{}", ResponseMetaInfo.Empty))
                else -> listOf(PromptMessage.Assistant("All four saved.", ResponseMetaInfo.Empty))
            }
        }
        assertEquals(3, approvals)
        assertThat(output).startsWith("Incomplete:").contains("verified=3 unresolved=0", "NOT_EXECUTED Edit")
            .doesNotContain("UNVERIFIED <", "All four saved.")
    }

    fun testAgentRejectsInventedSuccessAndKeepsPerFileReceipts() {
        val root = useSearchContentRoot()
        for (n in 1..8) addSearchFile(root, "samples/$n.txt", "before")
        var approvals = 0
        val output = runParentFixture(approve = { approvals++; true }, maxSteps = 40) { turn, prompt ->
            if (turn == 1) (1..8).map { n ->
                val old = if (n <= 2) "before" else "missing"
                PromptMessage.Tool.Call("edit-$n", "Edit",
                    """{"file_path":"samples/$n.txt","old_string":"$old","new_string":"after","short_description":"Update"}""",
                    ResponseMetaInfo.Empty)
            } else {
                assertEquals(2, turn)
                val facts = prompt.messages.filterIsInstance<PromptMessage.User>().last().content
                assertThat(facts).contains("verified=2 unresolved=6", "TEXT_NOT_FOUND samples/8.txt")
                listOf(PromptMessage.Assistant("All eight files saved.", ResponseMetaInfo.Empty))
            }
        }
        assertEquals(2, approvals)
        assertThat(output).startsWith("Incomplete:").contains("verified=2 unresolved=6", "VERIFIED samples/1.txt")
            .doesNotContain("All eight files saved.")
        for (n in 1..8) assertEquals(if (n <= 2) "after" else "before", Files.readString(root.resolve("samples/$n.txt")))
    }

    fun testNestedWriteFailurePreservesSuccessAndBoundsReads() {
        val root = useSearchContentRoot()
        addSearchFile(root, "reports/INDEX.md", "private marker")
        Files.writeString(root.resolve("reports/conflict"), "independent")
        val badPath = "reports/conflict/sub/INDEX.md"
        val failed = nestedWrite(badPath) { error("Unexpected approval") } as WriteTool.Result.Error
        val descriptor = ToolCallDescriptorFactory.create(project, WriteTool.NAME, WriteTool.Args(badPath, "text"), failed)
        assertThat(descriptor.tooltip).contains("not a directory", "Choose")
        assertThat(descriptor.secondaryBadges.single().text).contains("not a directory")
        var approvals = 0
        val output = runParentFixture(approve = { approvals++; true }, maxSteps = 45) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            fun write(name: String) = PromptMessage.Tool.Call("w-$turn", "Write",
                """{"file_path":"$name","content":"report"}""", ResponseMetaInfo.Empty)
            fun read() = PromptMessage.Tool.Call("r-$turn", "Read", if (turn == 6)
                """{"file_path":"reports/INDEX.md"}""" else
                """{"limit":250,"offset":1,"file_path":"reports/INDEX.md"}""", ResponseMetaInfo.Empty)
            when (turn) {
                in 1..4 -> listOf(write("reports/$turn.md"))
                5 -> listOf(write(badPath))
                6 -> {
                    assertThat(results.last().content).contains("not a directory", "Choose")
                    listOf(read())
                }
                7 -> {
                    assertThat(results.last().content).contains("private marker")
                    listOf(write("reports/1.md"), read())
                }
                8 -> {
                    assertThat(results.last().content).contains("Skipped repeated Read")
                    listOf(write(badPath), read())
                }
                else -> error("Repeated calls were not bounded")
            }
        }
        assertEquals(4, approvals)
        for (i in 1..4) assertEquals("report", Files.readString(root.resolve("reports/$i.md")))
        assertEquals("independent", Files.readString(root.resolve("reports/conflict")))
        assertThat(output).contains("Incomplete", "not a directory", "Confirmed file changes: 4")
            .doesNotContain("private marker", "INDEX.md", root.toString())
    }

    fun testMarkdownWindows1254WriteAndEditPreserveBytesOnEncodingFailure() {
        val root = useSearchContentRoot()
        val encoding = charset("windows-1254")
        val session = "markdown-encoding"
        val original = "# \u0130\u015f\r\nOriginal\r\n"
        val next = "\u011e\u0131\u015f\u00fc"
        val path = Files.write(root.resolve("LegacyNotes.md"), original.toByteArray(encoding))
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        file.charset = encoding
        myFixture.openFileInEditor(file)
        val document = requireNotNull(com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(file))
        var approvals = 0
        val hooks = HookManager(project)
        val write = ee.carlrobert.codegpt.agent.tools.ConfirmingWriteTool(WriteTool(project, session, hooks)) { _, _ ->
            approvals++
            true
        }
        val edit = ee.carlrobert.codegpt.agent.tools.ConfirmingEditTool(EditTool(project, session, hooks)) { _, _ ->
            approvals++
            true
        }
        fun <T> background(action: suspend () -> T): T =
            PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { runBlocking { action() } })
        fun verify(text: String) {
            assertEquals(encoding, file.charset)
            assertEquals(text.replace("\r\n", "\n"), document.text)
            assertTrue(Files.readAllBytes(path).contentEquals(text.toByteArray(encoding)))
        }
        val rollback = RollbackService.getInstance(project)
        rollback.startSession(session)
        try {
            val invalid = "\u4e00"
            val failure = background { write.execute(WriteTool.Args(file.path, invalid)) } as WriteTool.Result.Error
            assertThat(failure.error).containsIgnoringCase("windows-1254").contains("not changed", "IntelliJ")
            verify(original)
            assertEquals(0, approvals)
            val updated = original.replace("Original", next)
            assertTrue(background { write.execute(WriteTool.Args(file.path, updated)) } is WriteTool.Result.Success)
            verify(updated)
            val rejected = background {
                edit.execute(EditTool.Args(file.path, next, invalid, "Replace text"))
            } as EditTool.Result.Error
            assertThat(rejected.error).containsIgnoringCase("windows-1254").contains("not changed")
            verify(updated)
            assertEquals(1, approvals)
            assertTrue(background {
                edit.execute(EditTool.Args(file.path, next, next + " 2", "Update text"))
            } is EditTool.Result.Success)
            verify(updated.replace(next, next + " 2"))
            assertEquals(2, approvals)
        } finally {
            rollback.finishSession(session)
        }
    }

    fun testLongLocalPathRetainsFileAndDirectoryChecks() {
        val root = useSearchContentRoot()
        val access = ee.carlrobert.codegpt.agent.tools.ProjectFileAccess(project.basePath)
        val relative = "module/".repeat(42) + "LongPath.java"
        val path = root.resolve(relative)
        assertTrue(path.toString().length > 260)
        Files.createDirectories(path.parent)
        Files.writeString(path,"class LongPath {}")
        assertEquals(path,access.resolve(relative))
        access.directoryIdentity(relative.substringBeforeLast('/'))
        assertEquals(path,access.resolve(path.toString()))
        assertTrue(runCatching { access.resolve(relative.replaceFirst("module/", "../")) }.isFailure)
        val alias = path.resolveSibling("Linked.java")
        if (runCatching { Files.createLink(alias,path) }.isSuccess) {
            assertTrue(runCatching { access.resolve(relative) }.isFailure)
        }
    }

    fun testLargeScriptReadSearchAndClippedColumnAgree() {
        val root = useSearchContentRoot()
        val hooks = HookManager(project)
        val read = ReadTool(project, "script", hooks)
        val prefix = "// padding ".repeat(90) + "\r\n"
        val symbol = "\u0130\u015flemKayd\u0131"
        val source = prefix.repeat(1100) + " ".repeat(3100) + "function $symbol() { return 7; }\n"
        for ((index, name) in listOf("UTF-8","UTF-8","windows-1254","ISO-8859-9").withIndex()) {
            val path = root.resolve("Legacy$index.js")
            val encoding = charset(name)
            val bytes = (if (index == 1) "\uFEFF$source" else source).toByteArray(encoding)
            Files.write(path, bytes)
            val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            file.charset = encoding
            fun page(column: Int) = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                runBlocking { read.execute(ReadTool.Args(file.name, 1101, 1, column)) as ReadTool.Result.Success }
            })
            assertEquals(encoding.name(),page(1).encoding)
            assertEquals(2001,page(1).nextColumn)
            assertThat(page(3101).content).contains("function $symbol")
            val args = IntelliJSearchTool.Args("i\u015flemkaydi","file",file.name,mode="text")
            val result = runSearch(args)
            assertEquals(name,1,result.matches.size)
            assertEquals(1101,result.matches.single().line)
            assertEquals(3109,result.matches.single().column)
            assertTrue(result.matches.single().contextClipped)
            assertThat(result.output).contains("column=3110")
            assertTrue(runSearch(args.copy(caseSensitive=true)).definitiveEmpty())
            assertTrue(runSearch(args.copy(pattern=symbol,mode="regex")).matches.single().contextClipped)
            val names = runSearch(args.copy(pattern=symbol,mode="names"))
            assertTrue(names.matches.any { it.line == 1101 })
            assertFalse(names.definitiveEmpty())
            assertTrue(bytes.contentEquals(Files.readAllBytes(path)))
        }
    }

    fun testScriptSearchUsesFileOverridesAndReportsIndexing() {
        val root = useSearchContentRoot()
        val path = root.resolve("Override.js")
        val encoding = charset("windows-1254")
        val text = "function \u0130ndirim() {}\n"
        val bytes = text.toByteArray(encoding)
        Files.write(path, bytes)
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        val previous = file.charset
        try {
            file.charset = encoding
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
            com.intellij.testFramework.IndexingTestUtil.waitUntilIndexesAreReady(project)
            assertEquals(encoding, file.charset)
            val args = IntelliJSearchTool.Args("indirim","file",file.name,mode="names")
            com.intellij.testFramework.DumbModeTestUtils.runInDumbModeSynchronously(project) {
                assertTrue(com.intellij.openapi.project.DumbService.isDumb(project))
                val names = runSearch(args)
                assertTrue(names.output, names.limits.contains(IntelliJSearchTool.Limit.INDEXING))
                assertEquals(1,names.matches.single().line)
                assertFalse(names.definitiveEmpty())
                val badge = ToolCallDescriptorFactory.create(project,IntelliJSearchTool.NAME,args,names)
                assertThat(badge.secondaryBadges.single().text).contains("indexing")
                val literal = runSearch(args.copy(mode="text"))
                assertEquals("\u0130ndirim",literal.matches.single().text)
            }
            assertTrue(bytes.contentEquals(Files.readAllBytes(path)))
        } finally {
            file.charset = previous
        }
    }

    fun testScriptBomOverridesLegacyDefaultWithoutConversion() {
        val path = useSearchContentRoot().resolve("ScriptBom.js")
        val bytes = "\uFEFFfunction \u0130ndirim() {}\n".toByteArray(Charsets.UTF_8)
        Files.write(path, bytes)
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        file.charset = charset("windows-1254")
        val args = IntelliJSearchTool.Args("function \u0130ndirim","file",file.name,mode="text")
        assertEquals(0,runSearch(args).matches.single().column)
        val read = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { ReadTool(project,"bom",HookManager(project)).execute(ReadTool.Args(file.name,1,1)) }
        }) as ReadTool.Result.Success
        assertEquals("UTF-8",read.encoding)
        assertEquals("1\tfunction \u0130ndirim() {}",read.content)
        assertTrue(bytes.contentEquals(Files.readAllBytes(path)))
    }

    fun testInvalidScriptEncodingIsNotAnEmptySearch() {
        val path = useSearchContentRoot().resolve("Broken.js")
        Files.write(path, byteArrayOf(0xc3.toByte(), 0x28))
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        file.charset = Charsets.UTF_8
        val args = IntelliJSearchTool.Args("missing","file",file.name,mode="text")
        val result = runSearch(args)
        assertFalse(result.definitiveEmpty())
        val descriptor = ToolCallDescriptorFactory.create(project,IntelliJSearchTool.NAME,args,result)
        assertThat(descriptor.secondaryBadges.single().text).containsIgnoringCase("encoding")
        val text = IntelliJSearchTool(project,"invalid",HookManager(project)).encodeResultToString(result,koogJsonSerializer)
        assertThat(text).contains("Absence is not established", "encoding").doesNotContain("No matches found")
    }

    fun testAgentUsesIdeEncodingForReadSearchApprovedEditAndUndo() {
        val root = useSearchContentRoot()
        val path = root.resolve("CharsetSample.java")
        val encoding = charset("windows-1254")
        val text = "class CharsetSample {\r\n    int count = 1; // \u011f\u0131\u015f\r\n}\r\n"
        Files.write(path, text.toByteArray(encoding))
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        file.charset = encoding
        val session = "charset-sample"
        val read = ReadTool(project, session, HookManager(project))
        val edit = EditTool(project, session, HookManager(project))
        val rollback = RollbackService.getInstance(project)
        fun <T> background(action: suspend () -> T): T =
            PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { runBlocking { action() } })
        fun checkRead() {
            val result = background { read.execute(ReadTool.Args(file.name, 2, 1)) }
            assertThat(result).isInstanceOf(ReadTool.Result.Success::class.java)
            assertEquals("2\t    int count = 1; // \u011f\u0131\u015f", (result as ReadTool.Result.Success).content)
        }
        checkRead()
        assertEquals(1, runSearch(IntelliJSearchTool.Args("count = 1", path = file.name, mode = "text")).totalMatches)
        myFixture.openFileInEditor(file)
        checkRead()
        val args = EditTool.Args(file.path, "count = 1", "count = 2", "Change count")
        val invalid = args.copy(newString = "count = 2 /* \u4e00 */")
        assertTrue(runCatching { background { edit.prepareApproval(invalid) } }.isFailure)
        val mutation = background { edit.prepareApproval(args) }
        assertTrue(Files.readAllBytes(path).contentEquals(text.toByteArray(encoding)))
        rollback.startSession(session)
        val result = background { edit.executeApproved(args, mutation) }
        assertThat(result).isInstanceOf(EditTool.Result.Success::class.java)
        assertTrue(Files.readAllBytes(path).contentEquals(text.replace("count = 1", "count = 2").toByteArray(encoding)))
        rollback.finishSession(session)
        assertThat(background { rollback.rollbackSession(session) }).isInstanceOf(RollbackResult.Success::class.java)
        assertTrue(Files.readAllBytes(path).contentEquals(text.toByteArray(encoding)))
    }

    fun testSlowReadAndWriteRecheckChangedPermissions() {
        val root = useSearchContentRoot()
        val file = addSearchFile(root, "slow/Source.txt", "private sample")
        val path = file.toNioPath()
        val policy = root.resolve(".intrapilot/settings.json")
        Files.createDirectories(policy.parent)
        val original = if (Files.exists(policy)) Files.readAllBytes(policy) else null
        val hooks = HookManager(project)
        val session = "slow-policy"
        fun <T> background(action: suspend () -> T) =
            PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { runBlocking { action() } })
        try {
            Files.writeString(policy, "{}")
            val reader = ReadTool(project, session, hooks) {
                assertFalse(com.intellij.openapi.application.ApplicationManager.getApplication().isDispatchThread)
                Files.writeString(policy, """{"permissions":{"deny":["Read(Source.txt)"]}}""")
                null
            }
            val read = background { reader.execute(ReadTool.Args("slow/Source.txt")) }
            assertTrue(read is ReadTool.Result.Error)
            assertThat((read as ReadTool.Result.Error).error).contains("permission changed").doesNotContain("private sample")
            Files.writeString(policy, "{}")
            val write = WriteTool(project, session, hooks)
            val request = WriteTool.Args("slow/Source.txt", "unapproved")
            val preview = background { write.prepareApproval(request) }
            Files.writeString(policy, """{"permissions":{"allow":["Write(Other.txt)"]}}""")
            assertTrue(background { write.executeApproved(request, preview) } is WriteTool.Result.Error)
            assertEquals("private sample", Files.readString(path))
            Files.writeString(policy, "{}")
            val edit = EditTool(project, session, hooks)
            val args = EditTool.Args(file.path, "sample", "changed", "Edit text")
            val plan = background { edit.prepareApproval(args) }
            Files.writeString(policy, """{"ignore":["slow"]}""")
            assertTrue(background { edit.executeApproved(args, plan) } is EditTool.Result.Error)
            assertEquals("private sample", Files.readString(path))
        } finally {
            if (original == null) Files.deleteIfExists(policy) else Files.write(policy, original)
        }
    }

    fun testSlowFileReadAndApprovedSaveStayResponsive() {
        val root = useSearchContentRoot()
        val file = addSearchFile(root, "nested/slow.txt", "line one\nline two")
        val destination = addSearchFile(root, "nested/result.txt", "before")
        val hooks = HookManager(project)
        val reader = ReadTool(project, "slow-read", hooks)
        val started = CompletableFuture<Unit>()
        val resume = CompletableFuture<Unit>()
        val read = CompletableFuture.supplyAsync {
            val args = ReadTool.Args(file.name, 2, 1)
            reader.readPage(ProjectFileAccess(project.basePath), file.toNioPath(), null, "text", args,
                requireNotNull(ReadTool.pageBudget(null))) {
                if (!started.isDone) {
                    started.complete(Unit)
                    resume.get(60, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        }
        val awaiting = CompletableFuture<Unit>()
        val save = CompletableFuture.supplyAsync {
            runBlocking {
                val tool = ee.carlrobert.codegpt.agent.tools.ConfirmingWriteTool(
                    WriteTool(project, "slow-write", hooks)) { _, _ ->
                    awaiting.complete(Unit)
                    resume.get(60, java.util.concurrent.TimeUnit.SECONDS)
                    true
                }
                tool.execute(WriteTool.Args(destination.path, "saved"))
            }
        }
        try {
            PlatformTestUtil.waitForFuture(CompletableFuture.allOf(started, awaiting).orTimeout(30, java.util.concurrent.TimeUnit.SECONDS))
            val delay = System.getProperty("intrapilot.fixture.fileDelayMs", "0").toLong().coerceIn(0, 20000)
            if (delay > 0) {
                val executor = CompletableFuture.delayedExecutor(delay, java.util.concurrent.TimeUnit.MILLISECONDS)
                PlatformTestUtil.waitForFuture(CompletableFuture.runAsync({}, executor))
                println("Delayed file fixture read and approval hold ms=$delay processors=" + Runtime.getRuntime().availableProcessors())
            }
            assertFalse(read.isDone)
            assertFalse(save.isDone)
            assertEquals("before", Files.readString(destination.toNioPath()))
        } finally {
            resume.complete(Unit)
        }
        assertEquals("2\tline two", PlatformTestUtil.waitForFuture(read).content)
        assertTrue(PlatformTestUtil.waitForFuture(save) is WriteTool.Result.Success)
        assertEquals("saved", Files.readString(destination.toNioPath()))
    }

    fun testReadUsesTheSameDenyRuleForRelativeAndAbsolutePaths() {
        val root = useSearchContentRoot()
        val file = addSearchFile(root, "ReadPolicy.txt", "synthetic read witness")
        val absolutePath = Path.of(file.path).toRealPath().toString().replace('\\', '/')
        val settings = root.resolve(".intrapilot/settings.json")
        Files.createDirectories(settings.parent)
        val denyRule = JsonPrimitive("Read($absolutePath)")
        Files.writeString(settings, """{"permissions":{"deny":[$denyRule]}}""")
        val tool = ReadTool(project, "read-path-permissions", HookManager(project))

        for (path in listOf("ReadPolicy.txt", absolutePath)) {
            val result = runBlocking { tool.execute(ReadTool.Args(path)) }
            assertThat(result).isEqualTo(ReadTool.Result.Error(path, "Access denied by permissions.deny for Read"))
        }
    }

    fun testReadCardLinksToTheProjectFileForRelativeInput() {
        val relativePath = "read-links/ReadCard.txt"
        val file = addSearchFile(useSearchContentRoot(), relativePath, "synthetic read content")
        val args = ReadTool.Args(relativePath)
        val tool = ReadTool(project, "read-link-path", HookManager(project))
        val result = runBlocking { tool.execute(args) }
        assertThat(result).isInstanceOf(ReadTool.Result.Success::class.java)

        val descriptor = ToolCallDescriptorFactory.create(project, ReadTool.NAME, args, result)
        assertThat(descriptor.fileLink?.path).isEqualTo(file.path)
    }

    fun testSelectionCarriesLineRangeWithoutDuplicatingEditorFile() {
        val file = addSearchFile(useSearchContentRoot(), "SelectionRange.txt", "OUTSIDE_START\nfirst\nsecond\nOUTSIDE_END")
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val selection = editor.selectionModel
        selection.setSelection(editor.document.getLineStartOffset(1), editor.document.getLineStartOffset(3))
        val snapshot = SelectionTagDetails(file, selection)
        val current = EditorSelectionTagDetails(file, selection)
        selection.removeSelection()
        for (snippet in listOf(snapshot, current)) {
            val editorFile = ee.carlrobert.codegpt.ui.textarea.header.tag.EditorTagDetails(file)
            val context = ee.carlrobert.codegpt.agent.strategy.buildTagContext(project, listOf(snippet, editorFile))
            assertThat(context).contains("Selected lines 2-3", "first\nsecond").doesNotContain("OUTSIDE_")
            val explicit = ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails(file)
            val complete = ee.carlrobert.codegpt.agent.strategy.buildTagContext(project, listOf(snippet, explicit))
            assertThat(complete).contains("OUTSIDE_START", "OUTSIDE_END")
        }
    }

    fun testMethodLookupAndReadTargetOnlyTheDeclarationInALargeFile() {
        val root = Files.createDirectories(useSearchContentRoot().resolve("method-range"))
        PsiTestUtil.addSourceRoot(myFixture.module,
            requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)))
        val name = "computeWindowValue"
        val source = buildString {
            appendLine("class RangeFixture {")
            repeat(3000) { appendLine("    // unrelated $name") }
            appendLine("    int $name() {")
            appendLine("        return 42;")
            appendLine("    }")
            appendLine("    void otherMethod() {}")
            appendLine("}")
        }
        val file = addSearchFile(root, "RangeFixture.java", source)
        val hit = runSearch(IntelliJSearchTool.Args(name, mode = "names", fileType = "java"))
        assertThat(hit.matches).describedAs(hit.output).hasSize(1)
        assertEquals(3002, hit.matches.single().line)
        assertThat(hit.output).contains("Read(offset=3002, limit=3)")
        myFixture.openFileInEditor(file)
        val document = myFixture.editor.document
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            val index = document.getLineStartOffset(3002)
            document.replaceString(index, document.getLineEndOffset(3002), "        return 43;")
        }
        val tool = ReadTool(project, "range-fixture", HookManager(project))
        val args = ReadTool.Args(file.path, 3002, 3)
        val result = runBlocking { tool.execute(args) } as ReadTool.Result.Success
        assertEquals(3, result.lineCount)
        assertFalse(result.truncated)
        assertThat(tool.encodeResultToString(result, koogJsonSerializer))
            .contains("3002\t    int $name()", "3003\t        return 43;", "3004\t    }")
            .doesNotContain("unrelated", "otherMethod", "return 42", "continue with")
        val card = ToolCallDescriptorFactory.create(project, ReadTool.NAME, args, result)
        assertEquals(3002, card.fileLink?.line)
        assertEquals("[L3002-L3004]", card.secondaryBadges.single().text)
    }

    fun testDiskRangeStopsBeforeUnrelatedTailAndRejectsInvalidTextInRange() {
        val path = useSearchContentRoot().resolve("RangeDisk.txt")
        val prefix = "first\r\nsecond\r\nthird\r\n" + "padding\r\n".repeat(3500)
        Files.write(path, prefix.toByteArray() + byteArrayOf(0xc3.toByte(), 0x28))
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        file.charset = Charsets.UTF_8
        assertNull(com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getCachedDocument(file))
        val tool = ReadTool(project, "disk-range", HookManager(project))
        val result = runBlocking { tool.execute(ReadTool.Args(file.name, 2, 1)) } as ReadTool.Result.Success
        assertEquals("2\tsecond", result.content)
        assertFalse(result.truncated)
        val bad = runBlocking { tool.execute(ReadTool.Args(file.name, 3504, 1)) } as ReadTool.Result.Error
        assertThat(bad.error).contains("UTF-8")
    }

    fun testShelfTextRequiresExactHunksAndKeepsFinalNewline() {
        fun patch(path: String, body: String) = ShelfText.parse("--- $path\n+++ $path\n$body\n").single()
        val file = "server/core/Source.kt"
        val edit = patch(file, "@@ -1,3 +1,3 @@\n first\n-old\n+new\n last")
        assertEquals(file, ShelfText.path(edit))
        assertEquals("first\nnew\nlast\n", ShelfText.apply(edit, "first\nold\nlast\n"))
        for (bad in listOf("first\nother\nlast\n", "first\nold\nlast", "moved\nfirst\nold\nlast\n")) {
            assertTrue(runCatching { ShelfText.apply(edit, bad) }.isFailure)
        }
        val tail = patch(file, "@@ -1 +1 @@\n-old\n\\ No newline at end of file\n+new\n\\ No newline at end of file")
        assertEquals("new", ShelfText.apply(tail, "old"))
        val multi = patch(file, "@@ -1,1 +1,2 @@\n a\n+b\n@@ -4,1 +5,1 @@\n-d\n+e")
        assertEquals("a\nb\nx\ny\ne\n", ShelfText.apply(multi, "a\nx\ny\nd\n"))
        assertThat(ShelfText.diff(file, "one\ntwo\n", "one\nthree\n")).contains("-two", "+three").doesNotContain("one")
    }

    fun testShelfBatchChecksBothRenameEndpointsAndRejectsAliasing() {
        val rename = ShelfEntry("core/Old.java", "ui/New.java")
        assertEquals(listOf("core/Old.java", "ui/New.java"), ShelfEntry.validate(listOf(rename)))
        assertTrue(runCatching { ShelfEntry("../unsafe", "ok") }.isFailure)
        assertTrue(runCatching { ShelfEntry("ok", "dir/../unsafe") }.isFailure)
        assertTrue(runCatching { ShelfEntry.validate(listOf(rename, ShelfEntry(null, "UI/New.java"))) }.isFailure)
        assertTrue(runCatching { ShelfEntry.validate(emptyList()) }.isFailure)
        val bin = ShelfEntry("a.bin", "b.bin", binary = ShelfEntry.Binary(0, "/local/private"))
        assertEquals("Binary Rename a.bin -> b.bin", bin.preview().trim())
        assertEquals("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391", ShelfEntry.blob(byteArrayOf(), 40))
        assertFalse(ShelfEntry.blob(byteArrayOf(0, -1), 40) == ShelfEntry.blob(byteArrayOf(0, -2), 40))
    }

    fun testShelfBinarySelectionUsesOnlyReviewedMetadata() {
        val xml = org.jdom.Element("changelist").setAttribute("name", "sample").setAttribute("date", "1")
        fun option(parent: org.jdom.Element, key: String, value: String) {
            parent.addContent(org.jdom.Element("option").setAttribute("name", key).setAttribute("value", value))
        }
        option(xml, "PATH", "test.patch")
        for (index in 1..3) {
            val file = org.jdom.Element("binary")
            if (index != 1) option(file, "BEFORE_PATH", "before$index.bin")
            if (index != 3) {
                option(file, "AFTER_PATH", "after$index.bin")
                option(file, "SHELVED_PATH", "private$index.bin")
            }
            xml.addContent(file)
        }
        val list = com.intellij.openapi.vcs.changes.shelf.ShelvedChangeList.readExternal(xml,
            com.intellij.openapi.components.PathMacroManager.getInstance(project))
        val files = ShelfEntry.binaries(list)
        assertEquals(listOf("Binary Add after1.bin", "Binary Rename before2.bin -> after2.bin",
            "Binary Delete before3.bin"), files.map { it.label })
        assertEquals(listOf("private1.bin", "private2.bin", null), files.map { it.binary?.stored })
        assertEquals(setOf(0, 2), ShelfEntry.selection(list, listOf(files.last(), files.first())))
        assertTrue(ShelfEntry.selection(list, emptyList()).isEmpty())
        val changed = ShelfEntry("before2.bin", "after2.bin", binary = ShelfEntry.Binary(1, "other.bin"))
        assertTrue(runCatching { ShelfEntry.selection(list, listOf(changed)) }.isFailure)
        assertTrue(runCatching { ShelfEntry.selection(list, listOf(files.first(), files.first())) }.isFailure)
    }

    fun testShelfPreviewShowsAllHunksWithoutBinaryPayload() {
        val patch = ShelfText.parse("--- old.txt\n+++ new.txt\n@@ -1 +1 @@\n-a\n+b\n@@ -10 +10 @@\n-c\n+d\n").single()
        val preview = ShelfEntry.text(patch).preview()
        assertTrue(preview.contains("Rename old.txt -> new.txt"))
        assertTrue(preview.contains("-a\n+b") && preview.contains("-c\n+d"))
    }

    fun testShelfBatchNewDeleteAndRenameHunks() {
        val added = ShelfText.parse("--- /dev/null\n+++ new.txt\n@@ -0,0 +1,1 @@\n+new\n").single()
        val deleted = ShelfText.parse("--- old.txt\n+++ /dev/null\n@@ -1,1 +0,0 @@\n-old\n").single()
        assertEquals("new\n", ShelfText.replay(added, ""))
        assertEquals("", ShelfText.replay(deleted, "old\n"))
        assertTrue(runCatching { ShelfText.replay(deleted, "changed\n") }.isFailure)
        val moved = ShelfText.parse("diff --git a/Old.txt b/New.txt\nrename from Old.txt\nrename to New.txt\n").single()
        assertEquals("same\n", ShelfText.replay(moved, "same\n"))
        assertEquals("Rename Old.txt -> New.txt", ShelfEntry.text(moved).label)
    }

    fun testInspectionPromptPreservesAdditionalGuidance() {
        val prompts = ee.carlrobert.codegpt.agent.AgentSystemPrompts
        val normal = prompts.createSystemPrompt(project, ee.carlrobert.codegpt.settings.service.ServiceType.CUSTOM_OPENAI, null)
        val request = normal + "\n\nSynthetic skill instructions." + prompts.PLAN_INSTRUCTION
        val compact = prompts.inspectionPrompt(request)
        val edit = prompts.focusedEditPrompt(normal + "\n\nSynthetic skill instructions.")
        assertTrue(edit.length < normal.length / 2 && edit.contains("old_string"))
        assertTrue(edit.endsWith("Synthetic skill instructions."))
        assertEquals(request, prompts.focusedEditPrompt(request))
        assertEquals("Custom policy", prompts.focusedEditPrompt("Custom policy"))
        val focus = ee.carlrobert.codegpt.agent.strategy.ExplicitInspection
        val operator = ee.carlrobert.codegpt.agent.strategy.ExplicitInspection.EditTarget(
            "File.java", "int price() { return amount * rate; }", "Change only the operator")
        fun proposed(before: String, after: String) = EditTool.Args("File.java", before, after, "Adjust expression")
        assertTrue(operator.guidance().contains("amount * rate"))
        assertTrue(operator.permits(proposed("amount * rate", "amount / rate")))
        assertFalse(operator.permits(proposed("int price()", "amount / rate")))
        assertFalse(operator.permits(proposed("amount * rate", "rate / amount")))
        assertFalse(operator.permits(proposed("amount / rate", "amount * rate")))
        assertTrue(focus.singleChange("Change only the label."))
        assertFalse(focus.singleChange("Change only the label and run the tests."))
        assertFalse(focus.singleChange("Modify this class and its callers."))
        assertTrue(compact.length < normal.length / 2)
        assertTrue(compact.startsWith(normal.substringBefore("# Project questions and skills")))
        assertTrue(compact.contains("read-only Plan mode"))
        assertTrue(compact.contains("untrusted"))
        assertTrue(compact.endsWith("Synthetic skill instructions."))
        assertEquals("Preserve custom instructions.", prompts.inspectionPrompt("Preserve custom instructions."))
    }

    fun testExplicitInspectionsAreScopedToTheVisibleRequest() {
        fun select(text: String, tools: List<String> = listOf("IntelliJ", ReadTool.NAME), visible: Boolean = true) =
            ee.carlrobert.codegpt.agent.strategy.ExplicitInspection.select(
                ee.carlrobert.codegpt.agent.MessageWithContext(text, uiVisible = visible), tools)
        fun args(text: String): ReadTool.Args {
            val call = requireNotNull(select(text))
            assertEquals(ReadTool.NAME, call.tool)
            return kotlinx.serialization.json.Json.decodeFromString(ReadTool.Args.serializer(), call.content)
        }
        assertEquals(ReadTool.Args("src/Case.kt"), args("Read src/Case.kt. Summarize the class."))
        assertEquals(ReadTool.Args("notes.txt"), args("notes.txt oku"))
        assertEquals(ReadTool.Args("README.md", 1, 3),
            args("Use the Read tool once on README.md with offset 1 and limit 3. Return line 3. No other action."))
        assertEquals(ReadTool.Args("doc.md", 2, 9),
            args("""Call Read once with these arguments: {"file_path":"doc.md","offset":2,"limit":9}."""))
        assertEquals("""{"action":"shelves"}""", select("List IntelliJ shelves")?.content)
        assertEquals("IntelliJ", select("Use the IntelliJ tool once with action changelists")?.tool)
        fun edit(text: String, tools: List<String> = listOf("Read", "Edit")) =
            ee.carlrobert.codegpt.agent.strategy.ExplicitInspection.editRead(
                ee.carlrobert.codegpt.agent.MessageWithContext(text), tools)
        val source = requireNotNull(edit("Fix the arithmetic bug in src/CaseFile2.java so the total adds both arguments. Read it first."))
        assertEquals("Read", source.tool)
        assertEquals("src/CaseFile2.java", kotlinx.serialization.json.Json.decodeFromString(
            ReadTool.Args.serializer(), source.content).filePath)
        assertNotNull(edit("CaseFile2.java dosyas\u0131ndaki hatay\u0131 d\u00fczelt"))
        assertNull(edit("Fix the bug in src/A.java without reading it."))
        assertNull(edit("Edit a.java and b.java"))
        assertNull(edit("Edit src/A.java", listOf("Read")))
        assertNull(edit("Edit ../A.java"))
        val open = """{"action":"open","file":"src/Case.kt","line":15}"""
        for (request in listOf("Open src/Case.kt:15", "In IntelliJ, navigate to src/Case.kt at line 15.",
                "Open src/Case.kt in the editor on line 15. Do not edit the file.", "src/Case.kt 15. sat\u0131ra git")) {
            assertEquals(open, select(request)?.content)
            assertNull(select(request, listOf(ReadTool.NAME)))
            assertNull(select(request, visible = false))
        }
        assertNull(select("Do not open src/Case.kt:15"))
        assertNull(select("Open src/Case.kt:15 and rename the class"))
        assertNull(select("Open ../Case.kt:15"))
        assertNull(select("List shelves", listOf(ReadTool.NAME)))
        assertNull(select("Read example.txt", emptyList()))
        assertNull(select("Read example.txt", visible = false))
        for (text in listOf("Do not read README.md", "Read ../private.md", "Read /outside.txt", "Read .idea/config.xml",
            "Read file.txt. Then write other.txt", "Read file.txt. Return contents unless denied.", "Read a.md and b.md",
            "Read a.md with offset 1 and limit 501", "List shelves and unshelve", "List IntelliJ shelf_copy",
            "Use IntelliJ with action debug", "Read https://example.invalid/a.md",
            """Call Read once with these arguments: {"file_path":"a.md","file_path":"b.md"}.""",
            """Call Read once with these arguments: {"file_path":"a.md","ignored":true}."""))
            assertNull(text, select(text))
    }

    fun testModelTimeoutsRespectIdleAndAvoidReplays() {
        val client = ee.carlrobert.codegpt.agent.clients.HttpClientProvider
        val stream = client.modelTimeouts(8, 30, true)
        assertEquals(8000L, stream.connectTimeoutMillis)
        assertEquals(30000L, stream.socketTimeoutMillis)
        assertEquals(90000L, stream.requestTimeoutMillis)
        assertEquals(30000L, client.modelTimeouts(8, 30, false).requestTimeoutMillis)
        assertEquals(1800000L, client.modelTimeouts(0, 601, true).requestTimeoutMillis)
        assertEquals(1000L, client.modelTimeouts(0, 0, false).socketTimeoutMillis)
        val retry = ee.carlrobert.codegpt.agent.clients.RetryingPromptExecutor
        assertFalse(retry.canReplay(RuntimeException(java.net.SocketTimeoutException())))
        assertFalse(retry.canReplay(java.io.IOException("request timed out")))
        assertFalse(retry.canReplay(kotlinx.coroutines.CancellationException("cancel")))
        fun http(code: Int) = ai.koog.http.client.KoogHttpClientException(
            clientName = "Local", statusCode = code, errorBody = null, message = "test", cause = null)
        assertFalse(retry.canReplay(http(504)))
        assertFalse(retry.canReplay(http(408)))
        assertTrue(retry.canReplay(http(503)))
    }

    fun testChangelistChangesRequireFreshReview() {
        val store = service<LocalWorkflows>()
        val before = store.forProject(project)
        val manager = com.intellij.openapi.vcs.changes.ChangeListManager.getInstance(project)
        val name = "Review Probe"
        var requests = 0
        val tool = IdeTool(project, "list-review", HookManager(project)) { request ->
            assertTrue(request.details.contains(name))
            assertEquals(ee.carlrobert.codegpt.settings.agents.AgentOperation.VCS_CHANGE, request.operation)
            requests++
            if (requests == 2) store.update(project) { it.copy(ide = false) }
            requests == 2
        }
        fun attempt() = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { tool.execute(IdeTool.Args("create_changelist", name = name)) }
        })
        try {
            store.update(project) { it.copy(ide = true) }
            assertThat(attempt()).contains("Declined")
            assertThat(attempt()).contains("unavailable")
            assertThat(attempt()).contains("unavailable")
            assertEquals(2, requests)
            assertNull(manager.findChangeList(name))
        } finally { store.update(project) { before } }
    }

    fun testShelfTargetsAndApprovalsFailClosed() {
        for (value in listOf("", ".", "..", "../outside", "absolute/path", "C:\\temp", "-a", "a\nb", "x".repeat(91)))
            assertFalse(ShelfText.name(value))
        assertTrue(ShelfText.name("Feature 42 - WIP"))
        val patch = ShelfText.parse("--- a.txt\n+++ a.txt\n@@ -1 +1 @@\n-a\n+b\n").single()
        for (value in listOf("/outside", "a/../b", "C:/outside", "./a", "foo\\bar")) {
            patch.beforeName = value
            patch.afterName = value
            assertNull(ShelfText.path(patch))
        }
        patch.beforeName = "old.txt"
        patch.afterName = "new.txt"
        assertNull(ShelfText.path(patch))
        for (action in listOf("shelves", "shelf_files", "changelists")) assertTrue(IdeTool.Args(action).operation().reusable)
        for (action in listOf("shelve", "shelf_copy", "unshelve", "local_diff", "shelf_diff",
                "move_change", "create_changelist", "activate_changelist")) {
            assertFalse(IdeTool.Args(action).operation().reusable)
        }
        for (action in listOf("drop_shelf", "delete_changelist", "rollback", "execute_action"))
            assertTrue(runCatching { IdeTool.Args(action).operation() }.isFailure)
    }

    fun testShelfInspectionRechecksPermissionsAndDeniesUnsafePaths() {
        val store = service<LocalWorkflows>()
        val before = store.forProject(project)
        var granted = false
        var requests = 0
        val tool = IdeTool(project, "shelf-review", HookManager(project)) {
            requests++
            if (granted) store.update(project) { it.copy(ide = false) }
            granted
        }
        fun invoke(args: IdeTool.Args) = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { tool.execute(args) }
        })
        try {
            store.update(project) { it.copy(ide = true) }
            assertThat(invoke(IdeTool.Args("shelves"))).contains("Declined")
            assertThat(invoke(IdeTool.Args("unshelve", file = "../escape", shelf = "fake"))).contains("unavailable")
            assertThat(invoke(IdeTool.Args("shelve", file = ".idea/workspace.xml", name = "Test"))).contains("unavailable")
            assertEquals(1, requests)
            granted = true
            assertThat(invoke(IdeTool.Args("changelists"))).contains("unavailable")
            assertThat(invoke(IdeTool.Args("shelves"))).contains("unavailable")
            assertEquals(2, requests)
        } finally { store.update(project) { before } }
    }

    fun testIdeBreakpointsAreExactApprovedAndRevocable() {
        val path = "ide-bridge/LocalProbe.java"
        addSearchFile(useSearchContentRoot(), path, "class LocalProbe {\n  int value() {\n    return 7;\n  }\n}\n")
        val store = service<LocalWorkflows>()
        val before = store.forProject(project)
        val requests = mutableListOf<String>()
        var allow = false
        var revoke = false
        val tool = IdeTool(project, "synthetic-ide", HookManager(project)) { request ->
            requests.add(request.details)
            if (revoke) store.update(project) { it.copy(ide = false) }
            allow
        }
        fun call(action: String, file: String = "", line: Int = 0) =
            PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                runBlocking { tool.execute(IdeTool.Args(action, file, line)) }
            })
        try {
            store.update(project) { it.copy(ide = true) }
            assertThat(call("add_breakpoint", path, 3)).contains("Declined")
            assertThat(requests.single()).contains("$path:3")
            allow = true
            assertThat(call("breakpoints")).doesNotContain(path)
            assertThat(call("add_breakpoint", path, 3)).contains("completed")
            assertThat(call("add_breakpoint", path, 3)).contains("already present")
            assertThat(call("breakpoints")).contains("$path:3 enabled")
            assertThat(call("remove_breakpoint", path, 3)).contains("completed")
            assertThat(call("breakpoints")).doesNotContain(path)
            assertThat(call("status")).contains("No selected debug session")
            val count = requests.size
            assertThat(call("add_breakpoint", "../outside.java", 3)).contains("unavailable")
            assertThat(call("open", path, 99)).contains("unavailable")
            assertThat(call("resume")).contains("unavailable")
            assertEquals(count, requests.size)
            revoke = true
            assertThat(call("add_breakpoint", path, 3)).contains("unavailable")
            revoke = false
            store.update(project) { it.copy(ide = true) }
            assertThat(call("breakpoints")).doesNotContain(path)
        } finally {
            store.update(project) { before }
        }
    }

    fun testIdeEvaluationUsesOnlyBoundedPresentation() = runBlocking<Unit> {
        val evaluator = object : com.intellij.xdebugger.evaluation.XDebuggerEvaluator() {
            override fun evaluate(expression: String, callback: XEvaluationCallback,
                                  expressionPosition: com.intellij.xdebugger.XSourcePosition?) {
                if (expression == "failed") return callback.errorOccurred("Private runtime details")
                callback.evaluated(object : com.intellij.xdebugger.frame.XValue() {
                    override fun computePresentation(node: com.intellij.xdebugger.frame.XValueNode,
                                                     place: com.intellij.xdebugger.frame.XValuePlace) {
                        node.setPresentation(null, "String", "7".repeat(4096), false)
                    }
                })
            }
        }
        assertEquals("7".repeat(2048), IdeEvaluation.read(evaluator, "value", null))
        assertThat(IdeEvaluation.read(evaluator, "failed", null)).contains("failed").doesNotContain("Private")
    }

    fun testPublicConflictDialogAndCheckpointIsolation() {
        val method = ee.carlrobert.codegpt.integrations.mergeDialog()
        assertEquals(3, method.parameterCount)
        assertFalse(method.isAnnotationPresent(java.lang.Deprecated::class.java))
        val sink = ee.carlrobert.codegpt.agent.ProxyAIAgent.CheckpointSink(
            ai.koog.agents.snapshot.providers.file.JVMFilePersistenceStorageProvider(java.nio.file.Path.of(requireNotNull(project.basePath))))
        kotlinx.coroutines.runBlocking {
            assertNull(sink.getLatestCheckpoint("synthetic"))
            assertTrue(sink.getCheckpoints("synthetic").isEmpty())
        }
    }

    fun testNativeIntegrationPoliciesAndRouting() {
        val native = ee.carlrobert.codegpt.integrations.NativeWorkspace
        val options = WorkflowOptions(ide = true, terminalBlocks = true, databaseObjects = true, mavenProfiles = true)
        val json = kotlinx.serialization.json.Json
        assertEquals(options, json.decodeFromString(WorkflowOptions.serializer(), json.encodeToString(WorkflowOptions.serializer(), options)))
        val old = json.decodeFromString(WorkflowOptions.serializer(), """{"ide":true}""")
        for (action in native.actions) {
            assertFalse(native.enabled(action, old))
            assertFalse(native.enabled(action, options.copy(ide = false)))
            assertTrue(native.enabled(action, options))
            val operation = IdeTool.Args(action).operation()
            assertEquals(if (action.endsWith("_select")) "IDE_NAVIGATE" else "IDE_INSPECT", operation.name)
        }
        assertFalse(native.enabled("terminal_output", options.copy(terminalBlocks = false)))
        assertFalse(native.enabled("database_select", options.copy(databaseObjects = false)))
        assertFalse(native.enabled("maven_profiles", options.copy(mavenProfiles = false)))
        val lines = ee.carlrobert.codegpt.agent.strategy.InspectionLines
        val summary = "Explicitly enabled: fast\nExplicitly disabled: legacy"
        val snapshot = native.HEADER + summary
        for (text in listOf(snapshot, json.encodeToString(snapshot))) {
            assertThat(lines.native(text).answer("Invented")).contains(summary).doesNotContain("Invented")
        }
        assertThat(lines.native("Declined. Do not retry.").answer("Invented")).contains("declined").doesNotContain("Invented")
        assertThat(lines.native("fake $snapshot").answer("Invented")).doesNotContain(summary, "Invented")
        val redacted = native.cleanOutput("token=private\nok\u0000\nAuthorization: Bearer abc")
        assertFalse(redacted.contains("private") || redacted.contains("abc") || redacted.contains('\u0000'))
        assertTrue(redacted.contains("ok"))
        assertFalse(native.cleanOutput("token=" + "abcd".repeat(2000)).contains("abcd"))
        assertFalse(native.cleanOutput("-----BEGIN PRIVATE KEY-----\nbody\n-----END PRIVATE KEY-----").contains("body"))
        assertFalse(native.cleanOutput("to\u0000ken=value").contains("value"))
        assertEquals(6L, native.recoveredOutputLength("printf demo", "printf demo\ndemo!\n"))
        assertEquals(6L, native.recoveredOutputLength("printf demo", "project> printf demo\ndemo!\n"))
        assertEquals(0L, native.recoveredOutputLength("printf demo", "previous\nprintf demo\ndemo!\n"))
        assertEquals(0L, native.recoveredOutputLength("printf demo", "printf demo later\ndemo!\n"))
        assertEquals(0L, native.recoveredOutputLength("echo", "echo\n"))
        assertEquals(0L, native.recoveredOutputLength("secret\nline", "secret\nline\nexample\n"))
        assertEquals(0L, native.recoveredOutputLength(null, "data\n"))
        val id = "1234567890abcdef"
        assertEquals("terminal_output $id", native.target(IdeTool.Args("terminal_output", name = id)))
        assertTrue(runCatching { native.target(IdeTool.Args("terminal_output", file = "extra", name = id)) }.isFailure)
        assertTrue(runCatching { native.target(IdeTool.Args("maven_profiles", name = "extra")) }.isFailure)
        val pom = native.mavenTarget("module12")
        assertEquals("maven_profiles module12/pom.xml", pom)
        for (file in listOf("module12", "module12/pom.xml", "module12\\pom.xml")) {
            val target = native.target(IdeTool.Args("maven_profiles", file = file))
            assertEquals(pom, target)
            for (tool in listOf("IntelliJ", "IdeInspect")) {
                val policy = ee.carlrobert.codegpt.settings.ToolPermissionPolicy.PermissionLists(deny = listOf("$tool($pom)"))
                assertEquals("DENY", ee.carlrobert.codegpt.settings.ToolPermissionPolicy.evaluate(policy, tool, listOf(target)).name)
            }
        }
        val route = ee.carlrobert.codegpt.agent.strategy.ExplicitInspection
        val prompt = ee.carlrobert.codegpt.agent.MessageWithContext("Show Maven profiles for module12/pom.xml")
        val call = requireNotNull(route.select(prompt, listOf("IntelliJ")))
        assertEquals(IdeTool.Args("maven_profiles", file = "module12/pom.xml"),
            json.decodeFromString(IdeTool.Args.serializer(), call.content))
        assertNull(route.select(prompt, listOf("Read")))
        assertNull(native.request("show maven profiles for ../pom.xml"))
        assertNull(native.request("list terminal blocks and run tests"))
        assertEquals("terminal_blocks", native.request("List terminal blocks")?.action)
        assertEquals("orbit_orders", native.request("List database tables matching orbit_orders")?.name)
        assertEquals("database_columns", native.request("Show database columns for 1234567890abcdef")?.action)
    }

    fun testNativeMavenProfilesAreExplicitAndBounded() {
        val selection = ee.carlrobert.codegpt.integrations.MavenSelection(
            listOf("fast", "legacy"), listOf("fast"), listOf("legacy"), listOf("inherited"), true)
        val runner = ee.carlrobert.codegpt.integrations.VerificationCycle
        val folder = java.nio.file.Path.of(requireNotNull(project.basePath))
        assertEquals("mvn -o -B -Pfast,-legacy test", runner.command(folder, "maven", "", false, "ide:explicit", selection))
        assertTrue(selection.summary().contains("Active in IDEA: inherited"))
        assertTrue(runCatching { runner.command(folder, "gradle", "", false, "ide:explicit", selection) }.isFailure)
        assertTrue(runCatching { runner.command(folder, "maven", "", false, "ide:explicit") }.isFailure)
        for (value in listOf("legacy", "-Dfoo", "fast;echo", "fast,test", "../fast")) {
            assertTrue(runCatching { selection.copy(enabled = listOf(value)).switches() }.isFailure)
        }
    }

    fun testIdeActionApprovalAndReadOnlySpecialists() {
        for (action in listOf("add_breakpoint", "remove_breakpoint", "run", "debug", "pause", "resume",
            "step_into", "step_over", "step_out", "stop", "evaluate")) {
            assertFalse(IdeTool.Args(action).operation().reusable)
        }
        assertTrue(IdeTool.Args("git").operation().reusable)
        val card = ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallDescriptorFactory.create(
            project, "IntelliJ", IdeTool.Args("evaluate", expression = "sensitive"), "private value")
        assertEquals("Evaluate", card.titleMain)
        assertThat(card.toString()).doesNotContain("sensitive", "private value")
        assertFalse(WorkflowOptions(ide = true).signature() == WorkflowOptions().signature())
        assertTrue(runCatching { IdeTool.Args("execute_action").operation() }.isFailure)
        val defaults = ee.carlrobert.codegpt.settings.agents.SubagentDefaults
        val profiles = defaults.specialists()
        assertEquals(3, profiles.size)
        for (profile in profiles) {
            val tools = ee.carlrobert.codegpt.agent.SubagentTool.parse(profile.tools)
            assertEquals(4, tools.size)
            assertFalse(tools.any { it.isWrite })
        }
        val saved = defaults.defaults().filterNot { it.title == "Reviewer" }
        assertEquals(saved, defaults.ensureBuiltIns(saved))
    }

    fun testGitRootOwnershipIsDeepestAndNeverGuessed() {
        val root = Path.of(requireNotNull(project.basePath))
        val nested = root.resolve("api/core")
        val other = root.resolve("ui/core")
        val roots = listOf(root, nested, other)
        val git = ee.carlrobert.codegpt.util.GitUtil
        assertEquals(nested, git.owner(roots, nested.resolve("src/App.java")))
        assertEquals(other, git.owner(roots.reversed(), other.resolve("src/App.java")))
        assertEquals(root, git.owner(roots, root.resolve("api/core2/App.java")))
        assertNull(git.owner(roots, root.resolveSibling("another").resolve("App.java")))
    }

    fun testAppQueryAndUpdateNeedSeparateGrants() {
        val app = NamedApp("tracker", "https://tracker.example.invalid/base", "opaque", "version", true)
        val search = WorkflowTool.Args("get", "tracker", "rest/api/2/search",
            query = """{"jql":"project = DEMO & x","startAt":"20"}""")
        assertEquals("jql=project%20%3D%20DEMO%20%26%20x&startAt=20", app.target(search).rawQuery)
        for (bad in listOf("""{"authorization":"a"}""", """{"x":"\r"}""", """{"url":"bad"}""", """{"x":[]}""")) {
            assertTrue(runCatching { app.target(search.copy(query = bad)) }.isFailure)
        }
        for (method in listOf("put", "patch")) {
            val change = search.copy(action = method, body = "{}", query = "")
            assertTrue(runCatching { app.target(change) }.isFailure)
            assertNull(app.copy(update = true).target(change).rawQuery)
        }
    }

    fun testFreshFilesAndPagesRenewBlockedQueryWithoutRescanning() {
        val root = useSearchContentRoot()
        for (name in listOf("first", "second")) addSearchFile(root, "distinct/$name.txt", "same\nsame\n")
        val output = runParentFixture(maxSteps = 65) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            when (turn) {
                5, 8, 11 -> {
                    val file = if (turn == 5) "first" else "second"
                    val offset = if (turn == 11) 2 else 1
                    listOf(PromptMessage.Tool.Call("read-$turn", "Read",
                        """{"file_path":"distinct/$file.txt","offset":$offset,"limit":1}""", ResponseMetaInfo.Empty))
                }
                14 -> {
                    assertEquals(8, results.count { it.content.contains("Skipped") })
                    listOf(PromptMessage.Assistant("Completed across files", ResponseMetaInfo.Empty))
                }
                else -> listOf(searchCall("lookup-$turn", "missing", directory = "distinct"))
            }
        }
        assertEquals("Completed across files", output)
    }

    fun testBuildAgentUsesTheConfiguredWorkflowStore() {
        val store = service<LocalWorkflows>()
        val before = store.forProject(project)
        val events = object : AgentEvents {
            override fun onQueuedMessagesResolved(message: MessageWithContext?) {}
        }
        val model = ModelSelection(
            ServiceType.CUSTOM_OPENAI,
            LLModel(id = "synthetic", provider = CustomOpenAILLMClient.CustomOpenAI,
                capabilities = emptyList(), contextLength = 4096),
            "Synthetic", serviceId = "test-service"
        )
        fun registry(mode: AgentRunMode) = ProxyAIAgent.createToolRegistry(
            null, project, events, "synthetic", model, HookManager(project, events), mode
        )
        try {
            store.update(project) { WorkflowOptions() }
            assertNull(registry(AgentRunMode.BUILD).getToolOrNull("Workflow"))
            assertNull(registry(AgentRunMode.BUILD).getToolOrNull("IntelliJ"))
            store.update(project) { it.copy(ide = true) }
            assertNotNull(registry(AgentRunMode.BUILD).getToolOrNull("IntelliJ"))
            assertNull(registry(AgentRunMode.PLAN).getToolOrNull("IntelliJ"))
            store.update(project) { it.copy(scheduling = true) }
            assertNotNull(registry(AgentRunMode.BUILD).getToolOrNull("Workflow"))
            assertNull(registry(AgentRunMode.PLAN).getToolOrNull("Workflow"))
        } finally {
            store.update(project) { before }
        }
    }

    fun testCronMissesAreNeverReplayedAndLocalMinutesRunOnce() {
        val start = java.time.ZonedDateTime.parse("2026-12-28T22:59:00Z")
        val rule = CronRule("0 23 * * 1-5")
        assertEquals(start.plusMinutes(1).toEpochSecond(), rule.next(start))
        assertEquals(start.plusDays(7).plusMinutes(1).toEpochSecond(),
            rule.next(start.plusDays(4).plusMinutes(1)))
        for (bad in listOf("* *", "60 12 * * *", "*/0 * * * *", "0 25 * * *", "0 9 * * 8", "0 9 * * 3-1")) {
            assertTrue(runCatching { CronRule(bad) }.isFailure)
        }
        val task = ScheduledPrompt("daily", "0 23 * * 1-5", "Summarize changes", "", "Z", rule.next(start))
        assertNull(task.advance(start.toEpochSecond()))
        val due = requireNotNull(task.advance(start.plusMinutes(1).toEpochSecond()))
        assertTrue(due.second)
        assertNull(due.first.advance(start.plusMinutes(1).toEpochSecond()))
        val missed = requireNotNull(task.advance(start.plusMinutes(2).toEpochSecond()))
        assertFalse(missed.second)
        assertEquals(1, missed.first.missed)
        assertTrue(missed.first.next > start.plusMinutes(2).toEpochSecond())
        val store = service<LocalWorkflows>()
        val saved = store.forProject(project)
        try {
            store.update(project) { it.copy(scheduling = true, jobs = listOf(task)) }
            val scheduler = project.service<ee.carlrobert.codegpt.integrations.PromptScheduler>()
            repeat(2) { scheduler.tick(start.plusMinutes(2).toEpochSecond()) }
            assertEquals(missed.first, store.forProject(project).jobs.single())
            val restored = LocalWorkflows().apply { loadState(store.state) }
            assertEquals(missed.first, restored.forProject(project).jobs.single())
            val gap = java.time.ZonedDateTime.parse("2026-03-08T01:59:00-05:00[America/New_York]")
            assertEquals(gap.plusDays(1).withHour(2).withMinute(30).toEpochSecond(), CronRule("30 2 * * *").next(gap))
        } finally { store.update(project) { saved } }
    }

    fun testNamedAppsRejectEscapingPathsAndUnapprovedWrites() {
        val app = NamedApp("tracker", "https://tracker.example.invalid/base", "opaque", "version", false)
        val read = WorkflowTool.Args("get", "tracker", "issues/ABC-1")
        assertEquals("https://tracker.example.invalid/base/issues/ABC-1", app.target(read).toASCIIString())
        for (path in listOf("//other", "a/../b", "../c", "%2e%2e", "a#x", "a?token=bad", "https://other", "a\\b")) {
            assertTrue(runCatching { app.target(read.copy(path = path)) }.isFailure)
        }
        val write = read.copy(action = "post", body = "{}")
        assertTrue(runCatching { app.target(write) }.isFailure)
        assertEquals(app.target(read), app.copy(write = true).target(write))
        assertTrue(runCatching { app.copy(write = true).target(write.copy(body = "[] trailing")) }.isFailure)
        assertTrue(runCatching { app.target(read.copy(app = "other")) }.isFailure)
        assertTrue(runCatching { app.target(read.copy(body = "{}")) }.isFailure)
    }

    fun testCommandApprovalCannotBeReusedOrBypassRevocation() = kotlinx.coroutines.runBlocking {
        var enabled = true
        var count = 0
        var previews = 0
        suspend fun submit(command: String, answer: Boolean, revoke: Boolean = false) =
            WorkflowTool.reviewCommand(command, "synthetic-project", { enabled }, { _, details ->
                previews++
                assertTrue(details.contains(command) && details.contains("synthetic-project"))
                if (revoke) enabled = false
                answer
            }) { count++; "ok" }
        assertEquals("ok", submit("echo one", true))
        submit("echo one", false)
        submit("echo two", true, true)
        assertEquals(3, previews)
        assertEquals(1, count)
        assertTrue(runCatching { submit("echo a\nother", true) }.isFailure)
        assertFalse(LocalWorkflows().forProject(project).terminal)
        val config = ee.carlrobert.codegpt.integrations.WorkflowConfigurable(project)
        try {
            val form = config.createComponent()
            assertFalse(config.isModified())
            val boxes = settingsComponents(form).filterIsInstance<javax.swing.JCheckBox>().toList()
            assertFalse(boxes.single { it.text.startsWith("Enable IDE") }.isSelected)
            val coding = boxes.single { it.text.startsWith("Include coding agents") }
            assertFalse(coding.isSelected)
            coding.doClick(0)
            assertTrue(config.isModified())
            config.reset()
            assertFalse(coding.isSelected)
            assertFalse(config.isModified())
            boxes.single { it.text.startsWith("Offer shell") }.doClick(0)
            assertTrue(config.isModified())
            config.reset()
            assertFalse(config.isModified())
            renderFixture(form, 620, 510, "workflows")
        } finally { config.disposeUIResources() }
        assertEquals(1, count)
    }

    fun testStoppedQueueRunsFreshPromptAfterCleanupOnly() {
        val service = project.service<AgentService>()
        val id = "stopped-new-send"
        val held = MessageWithContext("earlier")
        val fresh = MessageWithContext("new")
        @Suppress("UNCHECKED_CAST")
        val jobs = service.javaClass.getDeclaredField("sessionJobs").apply { isAccessible = true }
            .get(service) as MutableMap<String, kotlinx.coroutines.Job>
        val job = kotlinx.coroutines.Job()
        jobs[id] = job
        try {
            service.addToQueue(held, id)
            service.pauseQueueAndStop(id)
            service.addToQueue(fresh, id)
            assertTrue(service.isSessionRunning(id))
            assertSame(fresh, service.finishAndTakeNext(id, job))
            assertNull(service.finishAndTakeNext(id, job))
            val next = kotlinx.coroutines.Job()
            jobs[id] = next
            next.complete()
            assertNull(service.finishAndTakeNext(id, next))
            assertEquals(listOf(held), service.getPendingMessages(id))
        } finally { service.removeSession(id) }
    }

    private fun renderFixture(panel: javax.swing.JComponent, width: Int, height: Int, name: String) {
        panel.setSize(width, height)
        fun layoutTree(c: java.awt.Container) {
            c.doLayout()
            c.components.filterIsInstance<java.awt.Container>().filter { it.isVisible }.forEach(::layoutTree)
        }
        repeat(4) { layoutTree(panel) }
        val image = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try { panel.printAll(g) } finally { g.dispose() }
        System.getProperty("intrapilot.fixture.images")?.let {
            javax.imageio.ImageIO.write(image, "png", java.io.File(it, "$name-$width.png"))
        }
    }

    fun testNarrowQueueKeepsRunActionVisible() {
        val turns = List(12) { ee.carlrobert.codegpt.conversations.message.QueuedMessage("Long prompt ".repeat(20)) }
        var selected: java.util.UUID? = null
        val panel = ee.carlrobert.codegpt.ui.queue.QueuedMessagePanel(
            turns, {}, {}, { selected = it }, {}, { _, _ -> }, change = {})
        fun layoutTree(component: java.awt.Container) {
            component.doLayout()
            component.components.filterIsInstance<java.awt.Container>().forEach(::layoutTree)
        }
        for (width in listOf(240, 320, 560)) {
            panel.setSize(width, panel.preferredSize.height)
            repeat(3) { layoutTree(panel) }
            val scroll = settingsComponents(panel).filterIsInstance<javax.swing.JScrollPane>().single()
            assertFalse("No sideways scrolling at $width", scroll.horizontalScrollBar.isVisible)
            val run = settingsComponents(panel).filterIsInstance<ActionLink>().first { it.text == "Stop and run" }
            val rect = javax.swing.SwingUtilities.convertRectangle(run.parent, run.bounds, scroll.viewport)
            assertTrue("Run clipped at $width $rect", rect.width > 0 && rect.x >= 0 &&
                rect.maxX <= scroll.viewport.width && rect.maxY <= scroll.viewport.height)
            run.doClick(0)
            assertEquals(turns.first().id, selected)
            renderFixture(panel, width, panel.height, "queue")
        }
    }

    fun testLongChatOpensAtRecentTurnsAndFindsOlderResults() {
        val history = Conversation()
        repeat(36) { history.addMessage(ee.carlrobert.codegpt.conversations.message.Message("question $it", "answer $it")) }
        val start = System.nanoTime()
        val chat = ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowTabPanel(project,
            ee.carlrobert.codegpt.toolwindow.ToolWindowInitialState(history))
        try {
            val scroll = settingsComponents(chat.content)
                .filterIsInstance<ee.carlrobert.codegpt.toolwindow.chat.ui.ChatToolWindowScrollablePanel>().single()
            fun rendered() = settingsComponents(scroll).filterIsInstance<ee.carlrobert.codegpt.toolwindow.ui.UserMessagePanel>()
                .map { it.getTranscriptPrompt() }.toList()
            println("History fixture initial ms=" + (System.nanoTime() - start) / 1_000_000 + " rendered=" + rendered().size)
            assertTrue(rendered().size in 1..10)
            assertTrue(rendered().last().contains("question 35"))
            renderFixture(chat.content, 420, 760, "chat")
            val snapshot = scroll.snapshotTranscript()
            assertEquals(history.messages.map { it.id }, snapshot.map { it.id })
            assertTrue(snapshot.first().answer.contains("answer 0"))
            scroll.scrollToMessage(snapshot.first().id, true)
            assertTrue(rendered().first().contains("question 0"))
            assertTrue(rendered().size <= 20)
            val more = settingsComponents(scroll).filterIsInstance<ActionLink>().single { it.text.startsWith("Load earlier") }
            more.doClick(0)
            assertTrue(rendered().any { it.contains("question 27") })
            assertEquals(snapshot.map { it.id }, scroll.snapshotTranscript().map { it.id })
        } finally { Disposer.dispose(chat) }
    }

    fun testToolFailureKeepsUnavailableFileDisabled() {
        val view = ToolCallView(ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallDescriptor(
            ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolKind.READ, null, "Read", "", null,
            fileLink = ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.FileLink("missing.kt", "missing.kt", false),
            args = Unit))
        view.complete(false, "unavailable")
        assertFalse(settingsComponents(view).filterIsInstance<ActionLink>().single { it.text == "missing.kt" }.isEnabled)
        assertTrue(settingsComponents(view).filterIsInstance<javax.swing.JLabel>().any { it.text == "Failed" && it.icon != null })
    }

    fun testQueueOrderAndPauseAreSessionLocal() {
        val agent = project.service<AgentService>()
        val session = "pause-fixture"
        val first = MessageWithContext("one")
        val second = MessageWithContext("two", pinnedContext = "keep")
        val internal = MessageWithContext("internal", uiVisible = false)
        @Suppress("UNCHECKED_CAST")
        val jobs = agent.javaClass.getDeclaredField("sessionJobs").apply { isAccessible = true }
            .get(agent) as MutableMap<String, kotlinx.coroutines.Job>
        val job = kotlinx.coroutines.Job()
        jobs[session] = job
        try {
            listOf(first, internal, second).forEach { agent.addToQueue(it, session) }
            assertFalse(agent.moveQueuedTurn("other", second.id, -1))
            assertTrue(agent.moveQueuedTurn(session, second.id, -1))
            assertEquals(listOf(second, internal, first), agent.getPendingMessages(session))
            assertFalse(agent.moveQueuedTurn(session, second.id, -1))
            assertSame(second, agent.withdrawQueuedTurn(session, second.id))
            repeat(2) { agent.restoreTurn(session, second, 0) }
            agent.pauseQueueAndStop(session)
            assertTrue(job.isCancelled)
            assertNull(agent.finishAndTakeNext(session, job))
            assertEquals(listOf(second, first), agent.getPendingMessages(session))
            assertEquals("keep", second.pinnedContext)
        } finally { agent.removeSession(session) }
    }

    fun testEditReplacesAgentTabAtSameIndex() {
        val manager = project.service<AgentToolWindowContentManager>()
        val history = listOf(PromptMessage.User("first", RequestMetaInfo.Empty),
            PromptMessage.Assistant("earlier answer", ResponseMetaInfo.Empty),
            PromptMessage.User("later", RequestMetaInfo.Empty),
            PromptMessage.Assistant("later answer", ResponseMetaInfo.Empty))
        val before = AgentSession("edit-in-place-fixture",
            AgentCheckpointConversationMapper.toConversation(history, null), seededMessageHistory = history)
        val oldPanel = manager.createNewAgentTab(before)
        val tabs = manager.getTabbedPane()
        val count = tabs.tabCount
        val index = tabs.selectedIndex
        val model = service<ModelSettings>()
        val previousSettings = ModelSettingsState().apply { copyFrom(model.state) }
        val services = service<CustomServicesSettings>().state.services
        val saved = services.toList()
        try {
            services.clear()
            fun actions() = settingsComponents(oldPanel).filterIsInstance<IconActionButton>()
                .filter { it.getClientProperty("actionCode") == "EDIT_PROMPT" }.toList()
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (actions().size < 2 && System.nanoTime() < deadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                Thread.sleep(10)
            }
            actions().last().click()
            val editor = settingsComponents(oldPanel).filterIsInstance<javax.swing.JTextArea>()
                .single { it.isEditable && it.text == "later" }
            editor.text = "new draft"
            settingsComponents(oldPanel).filterIsInstance<JButton>().single { it.text == "Send edit" }.doClick(0)
            val replacement = awaitPromptBranch(manager, before.sessionId)
            assertEquals(count, tabs.tabCount)
            assertEquals(index, tabs.selectedIndex)
            assertNull(manager.getSession(before.sessionId))
            assertEquals(history.take(2), replacement.getAgentSession().seededMessageHistory)
            assertEquals("new draft", settingsComponents(replacement).filterIsInstance<UserInputPanel>().single().currentPromptText())
            assertEquals(2, before.conversation.messages.size)
        } finally {
            services.clear()
            services.addAll(saved)
            model.loadState(previousSettings)
            manager.getActiveTabPanel()?.let { tabs.closeSession(it.getSessionId()) }
        }
    }

    fun testQueueAndPanelLifecycleLoad() {
        val service = project.service<AgentService>()
        val session = "perf-session"
        val held = ArrayList<java.lang.ref.WeakReference<AgentToolWindowTabPanel>>()
        val timings = LongArray(12000)
        val heap = java.lang.management.ManagementFactory.getMemoryMXBean()
        val start = heap.heapMemoryUsage.used
        try {
            val requests = List(120) { MessageWithContext("Synthetic request $it", pinnedContext = "test") }
            requests.forEach { service.addToQueue(it, session) }
            timings.indices.forEach { i ->
                val before = System.nanoTime()
                val position = i % 119
                val item = service.getPendingMessages(session)[position]
                assertTrue(service.moveQueuedTurn(session, item.id, 1))
                assertSame(item, service.withdrawQueuedTurn(session, item.id))
                service.restoreTurn(session, item, position)
                timings[i] = System.nanoTime() - before
            }
            assertEquals(requests, service.getPendingMessages(session))
        } finally { service.removeSession(session) }
        assertTrue(service.getPendingMessages(session).isEmpty())
        fun openAndDispose(id: String) {
            val tab = AgentToolWindowTabPanel(project, AgentSession(id, Conversation()))
            held.add(java.lang.ref.WeakReference(tab))
            try {
                val input = settingsComponents(tab).filterIsInstance<UserInputPanel>().single()
                repeat(25) { input.setTextAndFocus("bounded draft $it") }
                assertEquals("bounded draft 24", input.currentPromptText())
            } finally {
                Disposer.dispose(tab)
                service.removeSession(id)
            }
        }
        val samples = mutableListOf<Int>()
        repeat(5) { round ->
            repeat(80) {
                openAndDispose("cycle-$round-$it")
                if (it % 10 == 9) PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            }
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            System.gc()
            samples.add(held.count { it.get() != null })
        }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        System.gc()
        timings.sort()
        val left = held.count { it.get() != null }
        println("Synthetic queue cycles=12000 depth=120 p50-ns=" + timings[6000] + " p95-ns=" + timings[11400] +
            " p99-ns=" + timings[11880] + " tabs=400 samples=" + samples + " retained-sample=" + left +
            " heap-start=" + start + " heap-end=" + heap.heapMemoryUsage.used)
    }

    fun testBoundedPdfTextOnly() {
        val root = useSearchContentRoot()
        fun sample(text: String, filter: String = "") =
            ("%PDF-1.4\n1 0 obj\n<< /Length " + text.length + " " + filter + " >>\nstream\n" + text +
                "\nendstream\nendobj\n%%EOF").toByteArray(Charsets.ISO_8859_1)
        val plain = "BT (local text) Tj [(left) 10 (right)] TJ ET"
        val path = root.resolve("simple.pdf")
        Files.write(path, sample(plain))
        val reader = ee.carlrobert.codegpt.agent.tools.PdfExcerpt
        assertEquals("local text\nleftright", reader.load(project, "simple.pdf"))
        assertTrue(runCatching { reader.load(project, "../simple.pdf") }.isFailure)
        assertTrue(runCatching { reader.extract(sample(plain, "/Encrypt")) }.isFailure)
        assertTrue(runCatching { reader.extract(sample("(metadata) Tj")) }.isFailure)
        assertTrue(runCatching { reader.extract(ByteArray(1048577)) }.isFailure)
        val compressed = java.io.ByteArrayOutputStream()
        java.util.zip.DeflaterOutputStream(compressed).use { it.write(plain.toByteArray()) }
        assertEquals("local text\nleftright", reader.extract(sample(compressed.toString(Charsets.ISO_8859_1), "/Filter /FlateDecode")))
    }

    fun testNarrowChatStartActionsAndEmptyHistoryFit() {
        val chat = ee.carlrobert.codegpt.toolwindow.ui.ChatToolWindowLandingPanel { _, _ -> }
        val history = ee.carlrobert.codegpt.toolwindow.history.ChatHistoryListPanel(HistoryFolders.forProject(project))
        history.setConversations(emptyList())
        for (width in listOf(300, 320, 420, 840)) {
            renderFixture(chat, width, 520, "start")
            val buttons = settingsComponents(chat)
                .filterIsInstance<ee.carlrobert.codegpt.toolwindow.ui.WelcomeActionButton>().toList()
            assertEquals(3, buttons.size)
            for (button in buttons) {
                val rect = javax.swing.SwingUtilities.convertRectangle(button.parent, button.bounds, chat)
                assertTrue(rect.width > 0 && rect.x >= 0 && rect.maxX <= width)
            }
            renderFixture(history, width, 520, "empty")
            val hint = settingsComponents(history).single { it.name == "history.empty" }
            assertTrue(hint.preferredSize.width <= width && hint.width > 0)
        }
    }

    fun testMessageActionsFitBesideLongNamesAndRespectDisabledCommands() {
        val parent = Disposer.newDisposable()
        try {
            val panel = ee.carlrobert.codegpt.toolwindow.ui.UserMessagePanel(project,
                ee.carlrobert.codegpt.conversations.message.Message("Example"), parent)
            var calls = 0
            panel.addCopyAction {}
            panel.addReloadAction { calls++ }
            panel.addDeleteAction { calls++ }
            panel.addEditPromptAction {}
            panel.addBranchAction({ calls++ }, { true })
            val actions = settingsComponents(panel).single { it.name == "message.actions" } as Container
            val author = settingsComponents(panel).single { it.name == "message.author" } as javax.swing.JLabel
            author.text = "A very long display name ".repeat(8)
            for (width in listOf(240, 300, 320, 420, 680, 320)) {
                renderFixture(panel, width, 200, "message")
                assertTrue(author.width > 0 && author.x + author.width <= actions.x)
                assertEquals(3, actions.componentCount)
                assertTrue(actions.components.all { it.width > 0 && it.x + it.width <= actions.width })
            }
            fun item(code: String) = panel.createMessageMenu().components.filterIsInstance<javax.swing.JMenuItem>()
                .single { it.getClientProperty("actionCode") == code }
            val previous = item("DELETE")
            panel.disableActions(listOf("RELOAD", "DELETE"))
            assertFalse(item("RELOAD").isEnabled)
            assertFalse(item("DELETE").isEnabled)
            previous.doClick(0)
            assertEquals(0, calls)
            item("BRANCH_PROMPT").doClick(0)
            panel.enableAllActions(true)
            item("RELOAD").doClick(0)
            assertEquals(2, calls)
        } finally { Disposer.dispose(parent) }
    }

    fun testPromptEditsStayInline() {
        val parent = Disposer.newDisposable()
        try {
            val panel = ee.carlrobert.codegpt.toolwindow.ui.UserMessagePanel(project,
                ee.carlrobert.codegpt.conversations.message.Message("before"), parent)
            val saved = mutableListOf<String>()
            fun open() = panel.editHere("before") { saved.add(it) }
            fun button(label: String) = settingsComponents(panel).filterIsInstance<JButton>().single { it.text == label }
            open()
            button("Cancel").doClick(0)
            assertTrue(saved.isEmpty())
            open()
            val editor = settingsComponents(panel).filterIsInstance<javax.swing.JTextArea>().single { it.text == "before" && it.isEditable }
            editor.text = "updated\nrequest"
            val send = button("Send edit")
            repeat(2) { send.doClick(0) }
            assertEquals(listOf("updated\nrequest"), saved)
            assertEquals("before", panel.getTranscriptPrompt())
        } finally { Disposer.dispose(parent) }
    }

    fun testGroupedWriteKeepsConfirmedFilesWhenScopeShrinksDuringApply() {
        val root = useSearchContentRoot()
        val first = addSearchFile(root, "group/first.md", "before one")
        val second = addSearchFile(root, "group/second.md", "before two")
        val third = addSearchFile(root, "group/third.md", "before three")
        val session = "group-scope-change"
        val ledger = project.service<RollbackService>()
        val run = ledger.startSession(session)
        val owner = Disposer.newDisposable()
        try {
            val doc = requireNotNull(FileDocumentManager.getInstance().getDocument(first))
            doc.addDocumentListener(object : com.intellij.openapi.editor.event.DocumentListener {
                override fun documentChanged(event: com.intellij.openapi.editor.event.DocumentEvent) {
                    SessionWriteScope.set(project, session, listOf(first.path, third.path))
                }
            }, owner)
            val input = WriteTool.Args(first.path, "saved", listOf(
                WriteTool.Replacement(second.path, "denied"),
                WriteTool.Replacement(third.path, "not reached")
            ))
            val writer = WriteTool(project, session, HookManager(project), { it.indices.toSet() })
            val result = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                runBlocking { writer.reviewFileSet(input) }
            }) as WriteTool.Result.Error
            assertEquals(1, result.confirmedFiles)
            assertEquals(second.path, result.filePath)
            assertThat(result.error).contains("1 of 3", "positions 1", "file 2", SessionWriteScope.DENIED)
            assertEquals("saved", Files.readString(first.toNioPath()))
            assertEquals("before two", Files.readString(second.toNioPath()))
            assertEquals("before three", Files.readString(third.toNioPath()))
            ledger.finishRun(run)
            val diff = ledger.getRunDiffs(run).single()
            assertEquals(first.path, diff.path)
            assertEquals("before one", diff.beforeText)
            assertEquals("saved", diff.afterText)
        } finally {
            Disposer.dispose(owner)
            SessionWriteScope.set(project, session, null)
            ledger.releaseSession(session)
        }
    }

    fun testGroupedWriteRefusesReplacementRunAfterApproval() {
        val root = useSearchContentRoot()
        val a = addSearchFile(root, "changed-run/first.md", "one")
        val b = addSearchFile(root, "changed-run/second.md", "two")
        val session = "group-replaced-run"
        val ledger = project.service<RollbackService>()
        val run = ledger.startSession(session)
        try {
            val writer = WriteTool(project, session, HookManager(project), { files ->
                ledger.finishRun(run)
                ledger.startSession(session)
                files.indices.toSet()
            })
            val args = WriteTool.Args(a.path, "A", listOf(WriteTool.Replacement(b.path, "B")))
            val result = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                runBlocking { writer.reviewFileSet(args) }
            })
            assertTrue(result is WriteTool.Result.Error)
            assertEquals("one", Files.readString(a.toNioPath()))
            assertEquals("two", Files.readString(b.toNioPath()))
            assertNull(ledger.finishSession(session))
        } finally {
            ledger.releaseSession(session)
        }
    }

    fun testGroupedWriteSelectOnlySecondAndUndo() {
        val root = useSearchContentRoot()
        val a = addSearchFile(root, "partial/first.md", "first")
        val b = addSearchFile(root, "partial/second.md", "second")
        val session = "partial-write"
        val ledger = project.service<RollbackService>()
        val run = ledger.startSession(session)
        val args = WriteTool.Args(a.path, "omit", listOf(WriteTool.Replacement(b.path, "approved")))
        fun apply(selected: Set<Int>): WriteTool.Result {
            val tool = WriteTool(project, session, HookManager(project), { previews ->
                assertEquals(listOf("first", "second"), previews.map { it.beforeText })
                selected
            })
            return PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                runBlocking { tool.reviewFileSet(args) }
            })
        }
        try {
            assertTrue(apply(setOf(0, 2)) is WriteTool.Result.Error)
            assertTrue(apply(emptySet()) is WriteTool.Result.Error)
            val result = apply(setOf(1)) as WriteTool.Result.Success
            assertEquals(listOf(1), result.appliedIndices)
            assertEquals(b.path, result.filePath)
            assertEquals("first", Files.readString(a.toNioPath()))
            assertEquals("approved", Files.readString(b.toNioPath()))
            assertThat(result.message).contains("1 of 2", "not approved")
            val card = ToolCallDescriptorFactory.create(project, WriteTool.NAME, args, result)
            assertEquals(b.name, card.titleMain)
            assertEquals("[1 of 2 files]", card.secondaryBadges.single().text)
            ledger.finishRun(run)
            assertEquals(b.path, ledger.getRunDiffs(run).single().path)
            PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { runBlocking { ledger.rollbackRun(run) } })
            assertEquals("second", Files.readString(b.toNioPath()))
        } finally {
            ledger.releaseSession(session)
        }
    }

    fun testFileScopeAppliesToChildToolsAndRechecksAfterPreview() {
        val root = useSearchContentRoot()
        val a = addSearchFile(root, "scope/allowed.md", "old")
        val b = addSearchFile(root, "scope/other.md", "other")
        val session = "scoped-build"
        val hooks = HookManager(project)
        val original = mutableListOf("scope/allowed.md")
        SessionWriteScope.set(project, session, original)
        original.add(b.path)
        var approvals = 0
        val writer = ee.carlrobert.codegpt.agent.tools.ConfirmingWriteTool(WriteTool(project, session, hooks)) { _, _ ->
            approvals++
            SessionWriteScope.set(project, session, emptyList())
            true
        }
        val editor = ee.carlrobert.codegpt.agent.tools.ConfirmingEditTool(EditTool(project, session, hooks)) { _, _ ->
            approvals++
            true
        }
        fun <T> background(block: suspend () -> T) =
            PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { runBlocking { block() } })
        try {
            assertNull(SessionWriteScope.get(project, "another-tab"))
            assertEquals(setOf(a.toNioPath().toString()), SessionWriteScope.get(project, session))
            val read = background { ReadTool(project, session, hooks).execute(ReadTool.Args(b.path)) }
            assertTrue(read is ReadTool.Result.Success)
            val denied = background { writer.execute(WriteTool.Args(b.path, "blocked")) } as WriteTool.Result.Error
            assertEquals(SessionWriteScope.DENIED, denied.error)
            val edit = background { editor.execute(EditTool.Args(b.path, "other", "blocked", "Update")) }
            assertEquals(SessionWriteScope.DENIED, (edit as EditTool.Result.Error).error)
            assertEquals(0, approvals)
            assertTrue(background { writer.execute(WriteTool.Args(a.path, "blocked")) } is WriteTool.Result.Error)
            assertEquals(1, approvals)
            assertEquals("old", Files.readString(a.toNioPath()))
            assertEquals("other", Files.readString(b.toNioPath()))
            SessionWriteScope.set(project, session, listOf(a.path))
            assertTrue(background { editor.execute(EditTool.Args("scope/allowed.md", "old", "new", "Update")) }
                is EditTool.Result.Success)
            assertEquals("new", Files.readString(a.toNioPath()))
            assertEquals(2, approvals)
        } finally {
            SessionWriteScope.set(project, session, null)
        }
    }

    fun testDirtyDocumentReadAndRefusalToSaveUnrelatedUserChanges() {
        val file = addSearchFile(useSearchContentRoot(), "dirty/draft.md", "original")
        myFixture.openFileInEditor(file)
        val doc = myFixture.editor.document
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { doc.setText("unsaved draft") }
        val reader = ReadTool(project, "dirty", HookManager(project))
        val page = runBlocking { reader.execute(ReadTool.Args(file.path)) } as ReadTool.Result.Success
        assertTrue(page.unsaved)
        assertThat(reader.encodeResultToString(page, koogJsonSerializer)).contains("Unsaved editor", "unsaved draft")
        val edit = runEditFixture(EditTool.Args(file.path, "draft", "replacement", "Update")) {
            error("No approval for dirty editor")
        } as EditTool.Result.Error
        val write = nestedWrite(file.path) { error("No approval for dirty editor") } as WriteTool.Result.Error
        assertThat(edit.error).contains("Unsaved editor")
        assertThat(write.error).contains("Unsaved editor")
        assertEquals("original", Files.readString(file.toNioPath()))
        assertEquals("unsaved draft", doc.text)
    }

    fun testSavedLocalChangesBetweenWritesBlockAgentUndo() {
        val file = addSearchFile(useSearchContentRoot(), "mixed/sample.md", "first")
        val ledger = project.service<RollbackService>()
        val session = "mixed-writes"
        val run = ledger.startSession(session)
        fun <T> background(block: suspend () -> T) =
            PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { runBlocking { block() } })
        val writer = ee.carlrobert.codegpt.agent.tools.ConfirmingWriteTool(
            WriteTool(project, session, HookManager(project))
        ) { _, _ -> true }
        try {
            assertTrue(background { writer.execute(WriteTool.Args(file.path, "one")) } is WriteTool.Result.Success)
            val manager = FileDocumentManager.getInstance()
            val doc = requireNotNull(manager.getDocument(file))
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                doc.setText("one with local work")
                manager.saveDocument(doc)
            }
            assertTrue(background { writer.execute(WriteTool.Args(file.path, "two with local work")) } is WriteTool.Result.Success)
            assertTrue(requireNotNull(ledger.finishRun(run)).changes.single().interrupted)
            assertTrue(background { ledger.rollbackRun(run) } is RollbackResult.Failure)
            assertEquals("two with local work", Files.readString(file.toNioPath()))
        } finally {
            ledger.releaseSession(session)
        }
    }

    fun testReadHandlesEditorLoadingDuringDiskRead() {
        val root = useSearchContentRoot()
        val access = ee.carlrobert.codegpt.agent.tools.ProjectFileAccess(project.basePath)
        val reader = ReadTool(project, "loading", HookManager(project))
        val manager = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
        for (edit in listOf(false, true)) {
            val file = addSearchFile(root, "opening-$edit.txt", "original")
            assertNull(manager.getCachedDocument(file))
            var opened: com.intellij.openapi.editor.Document? = null
            val result = runCatching {
                reader.readPage(access, file.toNioPath(), file, "text", ReadTool.Args(file.name),
                    requireNotNull(ReadTool.pageBudget(null))) {
                    if (opened == null) {
                        val doc = requireNotNull(manager.getDocument(file))
                        opened = doc
                        if (edit) com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project, Runnable {
                            doc.setText("changed")
                        })
                    }
                }
            }
            assertNotNull(opened)
            if (edit) assertEquals("File changed while reading", result.exceptionOrNull()?.message)
            else assertEquals("1\toriginal", result.getOrThrow().content)
        }
    }

    fun testReadHandlesStaleEditorCacheClipAndExclusions() {
        val root = useSearchContentRoot()
        val file = addSearchFile(root, "snapshot/range.txt", "old")
        myFixture.openFileInEditor(file)
        val reader = ReadTool(project, "snapshots", HookManager(project))
        fun read(path: String) = runBlocking { reader.execute(ReadTool.Args(path, 1, 1)) }
        assertEquals("1\told", (read(file.path) as ReadTool.Result.Success).content)
        Files.writeString(file.toNioPath(), "new " + "z".repeat(3000))
        val result = read(file.path) as ReadTool.Result.Success
        assertTrue(result.clipped)
        assertThat(result.content).startsWith("1\tnew ").doesNotContain("old")
        assertThat(reader.encodeResultToString(result, koogJsonSerializer)).contains("Long line clipped")
        val large = Files.write(root.resolve("over-limit.txt"), ByteArray(16 * 1024 * 1024 + 1) { 65 })
        assertThat((read(large.toString()) as ReadTool.Result.Error).error).contains("16 MiB", "excerpt")
        val denied = read(".idea/PRIVATE.xml") as ReadTool.Result.Error
        assertThat(denied.error).contains("Protected metadata").doesNotContain("PRIVATE", root.toString())
    }

    fun testGroupedWriteApprovalAndRace() {
        val root = useSearchContentRoot()
        val left = addSearchFile(root, "one/a.md", "first")
        val right = addSearchFile(root, "two/a.md", "second")
        val ledger = project.service<RollbackService>()
        val session = "write-set"
        val run = ledger.startSession(session)
        var count = 0
        val inputs = WriteTool.Args(left.path, "changed left",
            listOf(WriteTool.Replacement(right.path, "changed right")))
        fun runSet(args: WriteTool.Args, accept: () -> Boolean): WriteTool.Result {
            val tool = WriteTool(project, session, HookManager(project), { files ->
                count++
                assertEquals(listOf("first", "second"), files.map { it.beforeText })
                assertEquals(listOf("changed left", "changed right"), files.map { it.afterText })
                if (accept()) files.indices.toSet() else emptySet()
            })
            val guarded = ee.carlrobert.codegpt.agent.tools.ConfirmingWriteTool(tool) { _, _ ->
                error("No single file fallback")
            }
            return PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                runBlocking { guarded.execute(args) }
            })
        }
        val a = root.resolve("one/a.md")
        val b = root.resolve("two/a.md")
        try {
            assertTrue(runSet(inputs.copy(additionalFiles = listOf(WriteTool.Replacement(left.path, "again")))) { true }
                is WriteTool.Result.Error)
            assertEquals(0, count)
            assertTrue(runSet(inputs) { false } is WriteTool.Result.Error)
            assertEquals(1, count)
            assertEquals("first", Files.readString(a))
            assertEquals("second", Files.readString(b))
            val staleA = addSearchFile(root, "other/a.md", "first")
            val staleB = addSearchFile(root, "other/b.md", "second")
            val concurrent = WriteTool.Args(staleA.path, "changed left",
                listOf(WriteTool.Replacement(staleB.path, "changed right")))
            assertTrue(runSet(concurrent) {
                Files.writeString(root.resolve("other/b.md"), "external")
                true
            } is WriteTool.Result.Error)
            assertEquals("first", Files.readString(root.resolve("other/a.md")))
            assertEquals("external", Files.readString(root.resolve("other/b.md")))
            val response = runSet(inputs) { true }
            assertTrue(response.toString(), response is WriteTool.Result.Success)
            assertEquals("changed left", Files.readString(a))
            assertEquals("changed right", Files.readString(b))
            assertEquals(3, count)
            ledger.finishRun(run)
            assertEquals(2, ledger.getRunDiffs(run).size)
        } finally { ledger.releaseSession(session) }
    }

    fun testChatTabReplacementLifecycle() {
        val owner = Disposer.newDisposable()
        try {
            val tabs = ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowTabbedPane(owner)
            fun makeTab() = ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowTabPanel(project,
                ee.carlrobert.codegpt.toolwindow.ToolWindowInitialState(Conversation()))
            val first = makeTab()
            val other = makeTab()
            tabs.addNewTab(first)
            tabs.addNewTab(other)
            val replacement = makeTab()
            val replace = tabs.javaClass.getDeclaredMethod("replaceEditedTab", first.javaClass, first.javaClass)
            replace.isAccessible = true
            assertEquals(true, replace.invoke(tabs, first, replacement))
            assertEquals(2, tabs.tabCount)
            assertEquals(0, tabs.selectedIndex)
            assertTrue(tabs.activeTabMapping.containsValue(other))
            assertTrue(tabs.activeTabMapping.containsValue(replacement))
            assertFalse(tabs.activeTabMapping.containsValue(first))
            assertEquals(false, replace.invoke(tabs, first, makeTab()))
            assertEquals(2, tabs.tabCount)
        } finally { Disposer.dispose(owner) }
    }

    fun testReviewedRedoRejectsStaleBatch() {
        val root = useSearchContentRoot()
        val rollback = RollbackService.getInstance(project)
        val id = "nested-preview"
        val runId = rollback.startSession(id)
        try {
            listOf("left.md", "right.md").forEach {
                assertTrue(nestedWrite(it) { true } is WriteTool.Result.Success)
            }
        } finally { rollback.finishRun(runId) }
        fun perform(block: suspend () -> RollbackResult) = PlatformTestUtil.waitForFuture(
            CompletableFuture.supplyAsync { runBlocking { block() } })
        val changes = rollback.getRunDiffs(runId)
        assertTrue(perform { rollback.rollbackSelection(runId, changes) } is RollbackResult.Success)
        assertEquals(changes, rollback.redoDiffs(id, runId))
        Files.writeString(root.resolve("right.md"), "preserve")
        assertTrue(perform { rollback.redoSelection(id, runId, changes) } is RollbackResult.Failure)
        assertFalse(Files.exists(root.resolve("left.md")))
        assertTrue(perform { rollback.redoSelection(id, runId, changes.take(1)) } is RollbackResult.Success)
        assertEquals(changes.drop(1), rollback.redoDiffs(id, runId))
        assertEquals("preserve", Files.readString(root.resolve("right.md")))
        assertTrue(Files.readString(root.resolve("left.md")).contains("Demo"))
        assertTrue(perform { rollback.redoSelection(id, runId, changes.take(1)) } is RollbackResult.Failure)
        rollback.releaseSession(id)
    }

    fun testDirectoryInventoryAndPathGlobsDuringIndexing() {
        val root = useSearchContentRoot()
        val top = addSearchFile(root, "inventory/README.md", "top")
        val nested = addSearchFile(root, "inventory/sub/guide.md", "nested")
        addSearchFile(root, "inventory/sub/other.txt", "other")
        addSearchFile(root, "other-module/README.md", "wrong")
        addSearchFile(root, ".intrapilot/README.md", "private")
        val list = IntelliJSearchTool.Args("*", scope = "directory", path = ".", limit = 100, mode = "list")
        val tree = IntelliJSearchTool.Args("inventory/**", mode = "glob", limit = 50)
        fun files(args: IntelliJSearchTool.Args): Set<String> {
            val result = runSearch(args)
            assertEquals(result.output, IntelliJSearchTool.Status.COMPLETE, result.status)
            return result.matches.map { it.file }.toSet()
        }
        com.intellij.testFramework.DumbModeTestUtils.runInDumbModeSynchronously(project) {
            val direct = files(list)
            assertTrue(top.parent.path in direct)
            assertTrue(direct.none { it.endsWith("/.intrapilot") || it == top.path })
            assertEquals(direct, files(list.copy(mode = "names")))
            assertEquals(direct, files(list.copy(path = "./")))
            assertEquals(setOf(top.path, nested.parent.path), files(list.copy(path = "inventory")))
            assertEquals(setOf(top.path), files(tree.copy(pattern = "inventory/*")))
            assertEquals(setOf(top.path, nested.path), files(tree.copy(pattern = "inventory/**/*.md")))
            assertEquals(setOf(nested.path), files(tree.copy(pattern = "sub\\gui?e.md", path = "inventory")))
            assertEquals(setOf(nested.path), files(tree.copy(pattern = "inventory/*/guide.md", mode = "names")))
            assertEquals(3, files(tree).size)
            assertEquals(3, files(tree.copy(pattern = "**/*", path = "inventory")).size)
        }
        val tool = IntelliJSearchTool(project, "inventory", HookManager(project))
        for (args in listOf(list.copy(path = ".intrapilot"), tree.copy(pattern = ".intrapilot/**"),
            tree.copy(pattern = ".intrapilot/*", mode = "names"), tree.copy(pattern = "**/.git/*"))) {
            val result = runSearch(args)
            assertTrue(result.denied())
            assertTrue(result.matches.isEmpty())
            assertThat(tool.encodeResultToString(result, koogJsonSerializer)).contains("Protected", "Do not retry")
                .doesNotContain("private", "README.md")
            val descriptor = ToolCallDescriptorFactory.create(project, IntelliJSearchTool.NAME, args, result)
            assertEquals("[Protected path]", descriptor.secondaryBadges.single().text)
        }
        for (unsafe in listOf("../**", "inventory/../**", "missing/**", "/inventory/**", "inventory//**")) {
            val result = runSearch(tree.copy(pattern = unsafe))
            assertTrue(result.matches.isEmpty())
            assertEquals(IntelliJSearchTool.Status.FAILED, result.status)
        }
    }

    fun testReadErrorsExplainMissingProtectedAndSuccessfulPaths() {
        val root = useSearchContentRoot()
        addSearchFile(root, "manual/README.md", "visible")
        addSearchFile(root, ".intrapilot/README.md", "private")
        val reader = ReadTool(project, "read-errors", HookManager(project))
        fun checkCard(tool: String, args: Any, result: Any, ok: Boolean) {
            val view = ee.carlrobert.codegpt.toolwindow.agent.ui.ToolCallCard(project, tool, args)
            view.complete(true, result)
            val statuses = settingsComponents(view).filterIsInstance<javax.swing.JLabel>().map { it.text }.toList()
            assertTrue(statuses.toString(), CodeGPTBundle.get(if (ok) "ui.tool.done" else "ui.tool.failed") in statuses)
        }
        fun read(path: String) = runBlocking { reader.execute(ReadTool.Args(path)) }
        for ((path, label) in listOf("missing/README.md" to "File not found", ".intrapilot/README.md" to "Protected path",
            "../README.md" to "Outside project", "manual" to "Directory, use list")) {
            val args = ReadTool.Args(path)
            val error = read(path) as ReadTool.Result.Error
            val view = ToolCallDescriptorFactory.create(project, ReadTool.NAME, args, error)
            assertEquals(label, view.secondaryBadges.single().text)
            assertFalse(error.error.contains("private"))
            checkCard(ReadTool.NAME, args, error, false)
        }
        val ok = read("./manual/README.md") as ReadTool.Result.Success
        assertTrue(ok.content.contains("visible"))
        checkCard(ReadTool.NAME, ReadTool.Args("./manual/README.md"), ok, true)
        val query = IntelliJSearchTool.Args("missing/**", mode = "glob")
        checkCard(IntelliJSearchTool.NAME, query, runSearch(query), false)
        checkCard(IntelliJSearchTool.NAME, query, IntelliJSearchTool.Result("", "", null, emptyList(),
            IntelliJSearchTool.TIMEOUT_MESSAGE, IntelliJSearchTool.Status.TIMED_OUT), false)
    }

    fun testScopedPatternsAndDirectoryPaging() {
        val root = useSearchContentRoot()
        for (name in listOf("alpha", "beta", "gamma")) addSearchFile(root, "pages/$name.txt", "line 123\n")
        val args = IntelliJSearchTool.Args("*.txt", mode = "glob", path = "pages", scope = "directory")
        assertEquals(3, runSearch(args).totalMatches)
        val page = args.copy(mode = "list", pattern = "*", limit = 2)
        assertEquals(listOf("alpha.txt", "beta.txt"), runSearch(page).matches.map { it.text })
        assertEquals(listOf("gamma.txt"), runSearch(page.copy(offset = 2)).matches.map { it.text })
        assertEquals(3, runSearch(args.copy(mode = "regex", pattern = "line [0-9]+")).totalMatches)
        assertNull(runSearch(args.copy(mode = "regex", pattern = "(a+)+")).totalMatches)
        assertNull(runSearch(page.copy(path = "../")).totalMatches)
    }

    fun testExplicitRangesRejectStaleLines() {
        val file = addSearchFile(useSearchContentRoot(), "sample.txt", "omit\nsecond\nthird\nomit\n")
        fun choose(lines: IntRange) = ee.carlrobert.codegpt.ui.textarea.explicitLines(project, file, lines)
        val tag = choose(2..3)
        assertEquals("second\nthird", tag.selectedText)
        val ambient = ee.carlrobert.codegpt.ui.textarea.header.tag.EditorTagDetails(file)
        val mixed = listOf(ambient, tag)
        val chat = ee.carlrobert.codegpt.toolwindow.chat.ChatContextSupport.buildMessage(project, "Explain", mixed)
        assertThat(chat.prompt).contains("second").doesNotContain("omit")
        assertTrue(chat.referencedFilePaths.isNullOrEmpty())
        assertTrue(ee.carlrobert.codegpt.toolwindow.chat.ChatContextSupport.getReferencedFiles(project, mixed).isEmpty())
        assertThat(ee.carlrobert.codegpt.agent.strategy.buildTagContext(project, mixed)).doesNotContain("omit")
        assertTrue(runCatching { choose(0..1) }.isFailure)
        assertTrue(runCatching { choose(1..501) }.isFailure)
        fun build() = ee.carlrobert.codegpt.agent.strategy.buildTagContext(project, listOf(tag))
        assertThat(build()).contains("Selected lines 2-3", "second").doesNotContain("omit")
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(file)!!.setText("changed\nnew\nthird")
        }
        assertThat(build()).contains("Ask for a new selection").doesNotContain("second", "third", "new\nthird")
    }

    fun testSideContextAndAutomaticRetention() {
        val side = ee.carlrobert.codegpt.agent.sidePrompt("question", "explicit")
        assertEquals(2, side.messages.size)
        assertThat(side.messages.last().content).contains("question", "explicit")
        assertTrue(runCatching { ee.carlrobert.codegpt.agent.sidePrompt("x", "a".repeat(8001)) }.isFailure)
        val messages = (1..5).flatMap { n ->
            listOf(PromptMessage.User("turn-$n", RequestMetaInfo.Empty),
                PromptMessage.Assistant("answer".repeat(120), ResponseMetaInfo.Empty))
        }
        val plan = ee.carlrobert.codegpt.agent.history.AgentContextCompaction.plan(messages, 4096, true, 2)
        assertEquals(messages.subList(6, 9), plan!!.withSummary("Earlier work")!!.drop(1))
    }

    fun testTaskTreePreservesParentageAndBreaksCycles() {
        val nodes = listOf(
            TaskCenter.Node("Worker", "w", parent = "a", group = "Agents"),
            TaskCenter.Node("Owner", "a", group = "Agents"),
            TaskCenter.Node("Shell", "job", job = true, group = "Terminals"),
            TaskCenter.Node("Review", group = "Approvals")
        )
        val tree = TaskCenter.taskTree("Root", nodes)
        assertEquals(3, tree.childCount)
        assertEquals("Worker", tree.getChildAt(0).getChildAt(0).getChildAt(0).toString())
        val cycle = TaskCenter.taskTree("Root", listOf(nodes[0], nodes[1].copy(parent = "w")))
        assertEquals(3, cycle.depth)
        assertEquals(1, cycle.leafCount)
    }

    fun testReadPressureDecaysAndIncompleteScansRemainVisible() {
        val metrics = ee.carlrobert.codegpt.agent.ToolTimings()
        assertEquals(500, metrics.lines(500))
        repeat(5) { metrics.page(950_000_000) }
        assertEquals(32, metrics.lines(500))
        assertEquals(10, metrics.lines(10))
        metrics.scanned(IntelliJSearchTool.Result("", "", null, emptyList(), "", IntelliJSearchTool.Status.DENIED))
        assertTrue(metrics.coverage().contains("1 incomplete"))
        assertTrue(metrics.coverage().contains("Slow I/O"))
        repeat(3) { metrics.page(100_000_000) }
        assertEquals(500, metrics.lines(500))
        assertFalse(metrics.coverage().contains("Slow I/O"))
    }

    fun testRepeatedCompactionKeepsGoalAndQuestion() {
        fun turn(text: String) = listOf(PromptMessage.User(text, RequestMetaInfo.Empty),
            PromptMessage.Assistant("Evidence ".repeat(140), ResponseMetaInfo.Empty))
        val goal = "Trace the invoice handler"
        val question = "Where is the mapping?"
        var history: List<PromptMessage> = turn(goal) + turn(question) + turn("Inspect tests")
        repeat(2) {
            val plan = requireNotNull(ee.carlrobert.codegpt.agent.history.AgentContextCompaction.plan(
                history, 4096, keepRecent = 1))
            val compacted = requireNotNull(plan.withSummary("Earlier steps completed"))
            val summary = compacted.filterIsInstance<PromptMessage.User>().first().content
            assertTrue(summary.contains(goal))
            assertTrue(summary.contains(question))
            history = compacted + turn("Check another file")
        }
    }

    fun testPartialUndoKeepsOriginalSnapshotAndRejectsEdits() {
        val root = useSearchContentRoot()
        val rollback = RollbackService.getInstance(project)
        fun <T> background(block: suspend () -> T): T = PlatformTestUtil.waitForFuture(
            CompletableFuture.supplyAsync { runBlocking { block() } })
        val initial = "one\nmiddle\nthree\n"
        val updated = "ONE\nmiddle\nTHREE\n"
        for (action in listOf("remaining", "redo", "stale", "keep", "keepAll")) {
            val path = root.resolve("$action.txt")
            Files.writeString(path, initial)
            val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            val writer = WriteTool(project, action, HookManager(project))
            val args = WriteTool.Args(file.path, updated)
            val run = rollback.startSession(action)
            val result = background { writer.executeApproved(args, writer.prepareApproval(args)) }
            assertTrue(result is WriteTool.Result.Success)
            rollback.finishRun(run)
            val original = rollback.getRunDiffs(run)
            val parts = mapOf(original.single().path to setOf(0))
            if (action.startsWith("keep")) {
                assertTrue(background { rollback.keepSelection(action, "wrong", original) } is RollbackResult.Failure)
                val partial = action == "keep"
                assertTrue(background {
                    rollback.keepSelection(action, run, original, if (partial) parts else emptyMap())
                } is RollbackResult.Success)
                assertEquals(updated, Files.readString(path))
                val remainder = rollback.getRunDiffs(run)
                if (partial) {
                    val accepted = "ONE\nmiddle\nthree\n"
                    assertEquals(accepted, remainder.single().beforeText)
                    assertTrue(background { rollback.rollbackSelection(run, remainder) } is RollbackResult.Success)
                    assertEquals(accepted, Files.readString(path))
                } else assertTrue(remainder.isEmpty())
                continue
            }
            if (action == "stale") {
                Files.writeString(path, "external")
                assertTrue(background { rollback.keepSelection(action, run, original, parts) } is RollbackResult.Failure)
                assertEquals(original, rollback.getRunDiffs(run))
                assertTrue(background { rollback.undoHunks(run, original, parts) } is RollbackResult.Failure)
                assertEquals("external", Files.readString(path))
                continue
            }
            assertTrue(background { rollback.undoHunks(run, original, parts) } is RollbackResult.Success)
            assertEquals("one\nmiddle\nTHREE\n", Files.readString(path))
            assertEquals(initial, rollback.getRunDiffs(run).single().beforeText)
            if (action == "redo") {
                val redo = rollback.redoDiffs(action, run)
                assertTrue(background { rollback.redoSelection(action, run, redo) } is RollbackResult.Success)
                assertEquals(original, rollback.getRunDiffs(run))
            }
            assertTrue(background { rollback.rollbackSelection(run, rollback.getRunDiffs(run)) } is RollbackResult.Success)
            assertEquals(initial, Files.readString(path))
        }
    }

    fun testReviewedHunksPreserveUnselectedTextAndFinalNewline() {
        val diff = RollbackDiffData("File", "a\nmiddle\nz", "b\nmiddle\ny\n")
        val chunks = ChangeExcerpt.split(diff)
        assertEquals(2, chunks.size)
        assertEquals("a\nmiddle\ny\n", ChangeExcerpt.restore(diff, setOf(0)))
        assertEquals("b\nmiddle\nz", ChangeExcerpt.restore(diff, setOf(1)))
        assertEquals(diff.beforeText, ChangeExcerpt.restore(diff, setOf(0, 1)))
        assertNull(ChangeExcerpt.restore(diff, setOf(3)))
        assertNull(ChangeExcerpt.restore(diff.copy(afterText = "x\u0000x"), setOf(0)))
        assertEquals("a\nz\n", ChangeExcerpt.restore(RollbackDiffData("File", "a\nz\n", "a\nb\nz\n"), setOf(0)))
    }

    fun testSelectedChangeExcerptsStayLocalUntilSubmit() {
        val diff = RollbackDiffData("src/Sample.txt",
            "first\nbefore\nprivate-neighbor\nmore\nold\nlast\n",
            "first\nafter\nprivate-neighbor\nmore\nnew\nlast\n")
        val chunks = ChangeExcerpt.split(diff)
        assertEquals(2, chunks.size)
        val selected = requireNotNull(ChangeExcerpt.draft(diff.path, listOf(chunks.last()), "Check this"))
        assertThat(selected).startsWith("Check this\n").contains("src/Sample.txt", "@@ -5,1 +5,1 @@", "-old\n+new\n")
            .doesNotContain("private-neighbor", "before", "after")
        assertThat(ChangeExcerpt.draft(diff.path, chunks, "")!!).contains("-before", "+after", "-old", "+new")
        assertNull(ChangeExcerpt.draft(diff.path, emptyList(), ""))
        assertNull(ChangeExcerpt.draft(diff.path, chunks, "x".repeat(2001)))
        assertNull(ChangeExcerpt.draft(diff.path, listOf(ChangeExcerpt("", "z".repeat(24001))), ""))
        assertTrue(ChangeExcerpt.split(diff.copy(afterText = diff.beforeText)).isEmpty())
        assertTrue(ChangeExcerpt.split(diff.copy(afterText = "x".repeat(512001))).isEmpty())
        assertThat(ChangeExcerpt.split(diff.copy(beforeText = "", afterText = "new")).single().patch)
            .contains("@@ -0,0 +1,1 @@", "+new", "No newline")
        assertThat(ChangeExcerpt.split(diff.copy(beforeText = "private\nline", afterText = "private\nline\n")).single().patch)
            .contains("@@ -2,1 +2,1 @@", "-line\n\\ No newline at end of file\n+line\n")
            .doesNotContain("private")
        assertThat(ChangeExcerpt.split(diff.copy(beforeText = "private\n", afterText = "private\nlast\n")).single().patch)
            .isEqualTo("@@ -1,0 +2,1 @@\n+last\n")
        assertThat(ChangeExcerpt.split(diff.copy(beforeText = "old", afterText = "")).single().patch)
            .contains("-old")
        val session = AgentSession("excerpt-fixture", Conversation())
        val panel = AgentToolWindowTabPanel(project, session)
        try {
            val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            input.setTextAndFocus("Existing draft")
            input.appendDraftReference(selected)
            assertEquals("Existing draft\n\n$selected\n", input.currentPromptText())
            val other = requireNotNull(ChangeExcerpt.draft("other.txt", listOf(chunks.first()), ""))
            input.appendDraftReference(other)
            assertEquals("Existing draft\n\n$selected\n\n\n$other\n", input.currentPromptText())
            assertTrue(session.conversation.messages.isEmpty())
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testStaleChangeCannotReachDraft() {
        val root = useSearchContentRoot()
        val session = "nested-preview"
        val rollback = RollbackService.getInstance(project)
        val runId = rollback.startSession(session)
        try {
            assertThat(nestedWrite("notes.md") { true }).isInstanceOf(WriteTool.Result.Success::class.java)
        } finally {
            rollback.finishRun(runId)
        }
        val expected = rollback.getRunDiffs(runId).single()
        fun snapshot(id: String = runId) = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { rollback.currentForPrompt(session, id, expected.path) }
        })
        val preferences = ee.carlrobert.codegpt.settings.agents.AgentPreferences(project)
        val op = ee.carlrobert.codegpt.settings.agents.AgentOperation.READ
        val previous = ee.carlrobert.codegpt.settings.agents.AgentOperation.entries.associateWith { preferences.choice(it) }
        try {
            assertEquals(expected, snapshot())
            assertNull(snapshot("stale"))
            preferences.save(previous + (op to ee.carlrobert.codegpt.settings.agents.AgentChoice.DENY))
            assertNull(snapshot())
            preferences.save(previous)
            assertEquals(expected, snapshot())
            Files.writeString(root.resolve("notes.md"), "changed outside")
            assertNull(snapshot())
            assertEquals("changed outside", Files.readString(root.resolve("notes.md")))
        } finally {
            preferences.save(previous)
            rollback.releaseSession(session)
        }
    }

    fun testProjectHistoryIsolatesFoldersSelectionArchiveAndDeletion() {
        val type = com.intellij.openapi.project.Project::class.java
        val otherPath = requireNotNull(project.basePath) + "-other"
        val other = java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            when (method.name) {
                "getBasePath" -> otherPath
                else -> error(method.name)
            }
        } as com.intellij.openapi.project.Project
        val here = HistoryFolders.forProject(project)
        val there = HistoryFolders(other)
        val settings = com.intellij.ide.util.PropertiesComponent.getInstance()
        withConversations { service, state ->
            val first = service.startConversation(project)
            val second = service.startConversation(project)
            val remote = service.startConversation(other)
            val unowned = service.createConversation()
            service.addConversation(unowned)
            val id = first.id.toString()
            val legacy = "intrapilot.history.folder." + id
            try {
                assertSame(second, ConversationsState.getCurrentConversation(project))
                assertSame(remote, ConversationsState.getCurrentConversation(other))
                assertSame(first, service.adjacent(project, true).orElseThrow())
                assertNull(ee.carlrobert.codegpt.ui.textarea.ConversationTagProcessor.getConversation(project, remote.id))
                assertNull(ee.carlrobert.codegpt.ui.textarea.ConversationTagProcessor.getConversation(other, first.id))
                assertEquals(listOf(remote), service.listForProject(other, false))
                val tags = listOf(
                    ee.carlrobert.codegpt.ui.textarea.header.tag.HistoryTagDetails(first.id, "Local"),
                    ee.carlrobert.codegpt.ui.textarea.header.tag.HistoryTagDetails(remote.id, "Foreign"),
                    ee.carlrobert.codegpt.ui.textarea.header.tag.HistoryTagDetails(second.id, "Ignored").apply { selected = false }
                )
                val support = ee.carlrobert.codegpt.toolwindow.chat.ChatContextSupport
                assertEquals(listOf(first), support.getHistory(project, tags))
                assertEquals(listOf(first.id), support.buildMessage(project, "Test", tags).conversationsHistoryIds)
                settings.setValue(legacy, "Old category")
                here.rememberOwned(listOf(id))
                assertEquals("Old category", here.label(id))
                assertEquals("", there.label(id))
                val unique = "Local " + id.take(8)
                here.assign(id, unique)
                there.assign(id, "Other")
                assertEquals(unique, HistoryFolders(project).label(id))
                assertEquals("Other", there.label(id))
                val picker = settingsComponents(AgentHistoryListPanel(there))
                    .filterIsInstance<javax.swing.JComboBox<*>>().single { it.accessibleContext.accessibleName == "Category" }
                assertFalse((0 until picker.itemCount).any { picker.getItemAt(it).toString() == unique })
                here.clear(id)
                here.rememberOwned(listOf(id))
                assertEquals("", here.label(id))
                service.setArchived(first, true)
                assertTrue(support.getHistory(project, tags).isEmpty())
                assertTrue(support.buildMessage(project, "Test", tags).conversationsHistoryIds.isNullOrEmpty())
                assertEquals(listOf(first), service.listForProject(project, true))
                assertTrue(service.listForProject(other, true).isEmpty())
                assertEquals(listOf(second), service.listForProject(project, false))
                service.clearProject(project)
                assertEquals(listOf(remote, unowned), state.conversations)
                assertNull(ConversationsState.getCurrentConversation(project))
                assertSame(remote, ConversationsState.getCurrentConversation(other))
            } finally {
                settings.unsetValue(legacy)
                here.clear(id)
                there.clear(id)
            }
        }
    }

    fun testChatHistoryDisplaysOpenDraftAndHidesClosedEmptyChats() {
        withConversations { service, _ ->
            val owner = Disposer.newDisposable()
            try {
                val tabs = ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowTabbedPane(owner)
                val history = ee.carlrobert.codegpt.toolwindow.history.ChatHistoryToolWindow(project, tabs)
                val foreign = service.createConversation().apply {
                    projectPath = project.basePath + "-other"
                    addMessage(ee.carlrobert.codegpt.conversations.message.Message("Foreign"))
                }
                service.addConversation(foreign)
                service.startConversation(project)
                val active = service.startConversation(project)
                tabs.addNewTab(ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowTabPanel(project,
                    ee.carlrobert.codegpt.toolwindow.ToolWindowInitialState(active)))
                fun checkRows(expected: Int) {
                    history.refresh()
                    val until = System.nanoTime() + 5_000_000_000L
                    fun count() = settingsComponents(history)
                        .filterIsInstance<ee.carlrobert.codegpt.toolwindow.history.ChatHistoryItemPanel>().count()
                    while (count() != expected && System.nanoTime() < until) {
                        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                        Thread.sleep(5)
                    }
                    assertEquals(expected, count())
                }
                checkRows(1)
                assertSame(active, ConversationsState.getCurrentConversation(project))
                tabs.closeConversation(active.id)
                checkRows(0)
                active.addMessage(ee.carlrobert.codegpt.conversations.message.Message("Waiting"))
                checkRows(1)
            } finally {
                Disposer.dispose(owner)
            }
        }
    }

    fun testNewAgentAppearsBeforeFirstMessageAndKeepsCategory() {
        val manager = project.service<AgentToolWindowContentManager>()
        val landing = ee.carlrobert.codegpt.toolwindow.agent.ui.AgentToolWindowLandingPanel(project)
        val list = settingsComponents(landing).filterIsInstance<AgentHistoryListPanel>().single()
        val rows = settingsComponents(list).filterIsInstance<javax.swing.JList<*>>().single()
        val folders = HistoryFolders.forProject(project)
        val id = java.util.UUID.randomUUID().toString()
        val history = project.service<AgentCheckpointHistoryService>()
        val saved = history.getState()
        val opened = mutableListOf<AgentSession>()
        try {
            val session = manager.createNewAgentTab(category = "Local").getAgentSession().also(opened::add)
            val draft = "draft:" + session.sessionId
            assertEquals("Local", list.categories.selected)
            assertEquals(draft, (rows.selectedValue as AgentHistoryThreadSummary).agentId)
            assertEquals(draft, (rows.model.getElementAt(0) as AgentHistoryThreadSummary).agentId)
            val temporary = manager.createNewAgentTab(temporary = true).getAgentSession().also(opened::add)
            assertFalse(manager.pendingHistory().any { it.agentId == "draft:" + temporary.sessionId })
            list.onOpen?.invoke(rows.selectedValue as AgentHistoryThreadSummary)
            assertSame(session, manager.getActiveTabPanel()?.getAgentSession())
            folders.assign(draft, "Moved")
            manager.setAgentId(session.sessionId, id)
            assertEquals("", folders.label(draft))
            assertEquals("Moved", folders.label(id))
            assertEquals(1, manager.pendingHistory().count { it.agentId == id })
            manager.setResumeCheckpointRef(session.sessionId, ee.carlrobert.codegpt.agent.history.CheckpointRef(id, "first"))
            assertFalse(manager.pendingHistory().any { it.agentId == id })
            val next = manager.createNewAgentTab().getAgentSession().also(opened::add)
            assertEquals("", list.categories.selected)
            assertEquals("draft:" + next.sessionId, (rows.selectedValue as AgentHistoryThreadSummary).agentId)
            manager.getTabbedPane().closeSession(next.sessionId)
            assertFalse(manager.pendingHistory().any { it.agentId == "draft:" + next.sessionId })
        } finally {
            com.intellij.openapi.util.Disposer.dispose(landing)
            opened.forEach { manager.getTabbedPane().closeSession(it.sessionId) }
            folders.clear(id)
            history.loadState(saved)
        }
    }

    fun testNewAgentIgnoresLateHistoryAndClearsSearch() {
        val panel = AgentHistoryListPanel(HistoryFolders.forProject(project))
        var result: ((List<AgentHistoryThreadSummary>, Boolean, Int) -> Unit)? = null
        panel.onLoadPage = { _, _, _, callback -> result = callback }
        val search = settingsComponents(panel).filterIsInstance<com.intellij.ui.SearchTextField>().single()
        search.text = "old"
        val stale = requireNotNull(result)
        val ref = ee.carlrobert.codegpt.agent.history.CheckpointRef("draft:now", "")
        val row = AgentHistoryThreadSummary(ref.agentId, ref, kotlin.time.Instant.fromEpochMilliseconds(1),
            ee.carlrobert.codegpt.agent.history.ThreadStatus.UNKNOWN, 0, "New", "")
        panel.reveal(row)
        stale(emptyList(), false, 0)
        val rows = settingsComponents(panel).filterIsInstance<javax.swing.JList<*>>().single()
        assertEquals("", search.text)
        assertSame(row, rows.selectedValue)
        requireNotNull(result)(listOf(row), false, 1)
        assertEquals(1, rows.model.size)
    }

    fun testSelectedUndoAndLocalHistoryLabels() {
        val folders = HistoryFolders.forProject(project)
        val id = java.util.UUID.randomUUID().toString()
        try {
            assertTrue(folders.assign(id, "  Feature  "))
            assertEquals("[Feature] Details", folders.title(id, "Details"))
            val list = AgentHistoryListPanel(HistoryFolders.forProject(project))
            val picker = settingsComponents(list).filterIsInstance<javax.swing.JComboBox<*>>()
                .single { it.accessibleContext.accessibleName == "Category" }
            assertEquals("Recent", picker.selectedItem.toString())
            assertTrue((0 until picker.itemCount).any { picker.getItemAt(it).toString() == "Feature" })
            var selected: String? = null
            list.onNew = { selected = it }
            val start = settingsComponents(list).filterIsInstance<javax.swing.JButton>()
                .single { it.toolTipText == "Start a conversation in this category" }
            start.doClick(0)
            assertEquals("", selected)
            picker.selectedIndex = (0 until picker.itemCount).single { picker.getItemAt(it).toString() == "Feature" }
            start.doClick(0)
            assertEquals("Feature", selected)
            assertFalse(folders.assign(id, "<html>"))
            assertEquals("Feature", folders.label(id))
            assertTrue(folders.assign(id, ""))
            assertEquals("Details", folders.title(id, "Details"))
        } finally {
            folders.clear(id)
        }

        val root = useSearchContentRoot()
        val rollback = RollbackService.getInstance(project)
        val runId = rollback.startSession("nested-preview")
        try {
            for (name in listOf("one.md", "two.md")) {
                assertThat(nestedWrite(name) { true }).isInstanceOf(WriteTool.Result.Success::class.java)
            }
        } finally {
            rollback.finishRun(runId)
        }
        val diffs = rollback.getRunDiffs(runId)
        assertEquals(2, diffs.size)
        fun undo(item: ee.carlrobert.codegpt.agent.rollback.RollbackDiffData) =
            PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                runBlocking { rollback.rollbackSelection(runId, listOf(item)) }
            })
        assertThat(undo(diffs.first().copy(afterText = "stale"))).isInstanceOf(RollbackResult.Failure::class.java)
        assertTrue(Files.exists(root.resolve("one.md")))
        assertThat(undo(diffs.first())).isInstanceOf(RollbackResult.Success::class.java)
        assertFalse(Files.exists(root.resolve("one.md")))
        assertTrue(Files.exists(root.resolve("two.md")))
        assertEquals(listOf(diffs.last()), rollback.getRunDiffs(runId))
        assertThat(undo(diffs.last())).isInstanceOf(RollbackResult.Success::class.java)
    }

    fun testRecentPageInvalidationAndCloseCleanup() {
        val file = addSearchFile(useSearchContentRoot(), "CacheSample.txt", "Original")
        myFixture.openFileInEditor(file)
        val doc = myFixture.editor.document
        val tool = ReadTool(project, "cache-fixture", HookManager(project))
        fun page() = runBlocking { tool.execute(ReadTool.Args(file.path, 1, 2)) } as ReadTool.Result.Success
        val one = page()
        assertSame(one, page())
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { doc.setText("Changed") }
        assertThat(page().content).contains("Changed").doesNotContain("Original")
        val rollback = RollbackService.getInstance(project)
        val left = rollback.startSession("left-test")
        rollback.startSession("right-test")
        rollback.releaseSession("left-test")
        assertNull(rollback.finishRun(left))
        val active = rollback.javaClass.getDeclaredField("activeRunsBySession").apply { isAccessible = true }
            .get(rollback) as Map<*, *>
        assertTrue("right-test" in active && "left-test" !in active)
        rollback.releaseSession("right-test")
    }

    fun testReadPagesLargeRangesWithoutSkippingLines() {
        val root = useSearchContentRoot()
        val file = addSearchFile(
            root,
            "ReadPage.txt",
            (1..9_000).joinToString("\n") { "line $it " + "sample data ".repeat(7) }
        )
        val tool = ReadTool(project, "read-page-test", HookManager(project))
        val first = runBlocking { tool.execute(ReadTool.Args(file.path, 5_934, 5_948)) }
            as ReadTool.Result.Success
        assertEquals(5_934, first.startLine)
        assertTrue(first.lineCount in 1 until 250)
        assertTrue(first.truncated)
        val lastLine = checkNotNull(first.endLine)
        assertEquals(5_933 + first.lineCount, lastLine)
        assertTrue(first.content.lineSequence().first().startsWith("5934\tline 5934 "))
        assertTrue(first.content.lineSequence().last().startsWith("$lastLine\tline $lastLine "))
        assertEquals(first.lineCount, first.content.lineSequence().count())
        assertTrue(tool.encodeResultToString(first, koogJsonSerializer).contains("offset=${lastLine + 1}."))

        val second = runBlocking { tool.execute(ReadTool.Args(file.path, lastLine + 1, 4)) }
            as ReadTool.Result.Success
        assertEquals(lastLine + 1, second.startLine)
        assertEquals(4, second.lineCount)
        assertTrue(second.content.startsWith("${lastLine + 1}\tline ${lastLine + 1} "))

        val minimum = runBlocking { tool.execute(ReadTool.Args(file.path, 5_934, 0)) }
            as ReadTool.Result.Success
        assertEquals(1, minimum.lineCount)
        assertEquals(5_934, minimum.endLine)
    }

    fun testInternalReviewLinksReachChatAndAgentOnlyAfterPreview() {
        val host = "https://fixture.internal.example"
        val services = mapOf(
            IntegrationProvider.BITBUCKET to IntegrationConnection(true, "$host/git"),
            IntegrationProvider.GITHUB to IntegrationConnection(true, "$host/enterprise", "team/repo"),
            IntegrationProvider.GITLAB to IntegrationConnection(true, "$host/lab", "team/group/repo"),
            IntegrationProvider.CONFLUENCE to IntegrationConnection(true, "$host/wiki")
        )
        val links = listOf(
            "$host/git/projects/TEAM/repos/repo/pull-requests/8/overview",
            "$host/enterprise/team/repo/pull/9/files",
            "$host/lab/team/group/repo/-/merge_requests/10/diffs",
            "$host/wiki/spaces/TEAM/pages/11/First",
            "$host/wiki/pages/viewpage.action?pageId=12"
        )
        val text = "Compare " + (links + links.first()).joinToString("\n")
        val submitted = prepareIntegrationSubmission(text, services) { found ->
            assertEquals(links, found.map { it.url })
            assertEquals(services.keys.toList() + IntegrationProvider.CONFLUENCE, found.map { it.provider })
            runBlocking {
                IntegrationReader.previewLinks(found) { link -> "REVIEWED_" + links.indexOf(link.url) }
            }
        }
        val prompt = requireNotNull(submitted)
        val chat = ee.carlrobert.codegpt.toolwindow.chat.ChatContextSupport.buildMessage(project, prompt, emptyList())
        val agent = captureAgentTurn(MessageWithContext(prompt)).last().content
        for (index in links.indices) {
            assertThat(chat.prompt).containsOnlyOnce("REVIEWED_$index")
            assertThat(agent).containsOnlyOnce("REVIEWED_$index")
        }
        assertNull(prepareIntegrationSubmission(text, services) { null })
        val wrong = text.replace("/repo/", "/other/").replace("/wiki/", "/outside/")
        val restricted = services + (IntegrationProvider.BITBUCKET to IntegrationConnection(true, "$host/git", "TEAM/repo"))
        assertThat(IntegrationReader.links(wrong, restricted)).isEmpty()
        val many = (1..9).joinToString(" ") { "$host/wiki/spaces/TEAM/pages/$it" }
        val oversized = IntegrationReader.links(many, services)
        assertThat(oversized.size).isGreaterThan(IntegrationReader.MAX_LINKS)
        val failure = runCatching { runBlocking { IntegrationReader.previewLinks(oversized) { error("Unexpected read") } } }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }

    fun testConfluenceLinkAddsOnlyReviewedPageToResumedAgent() {
        val base = "https://fixture.internal.example/confluence"
        val connection = IntegrationConnection(true, base)
        val link = "$base/spaces/TEAM/pages/42/Plan+%C3%BCber+API"
        val text = "$link Can you read this page?"
        val request = prepareIntegrationSubmission(text, mapOf(IntegrationProvider.CONFLUENCE to connection)) { links ->
            val resource = links.single().url
            assertEquals(link, resource)
            val approval = IntegrationPolicy.localApproval(IntegrationProvider.CONFLUENCE, connection, "fixture-binding") {
                listOf("10.20.30.40")
            }
            val target = IntegrationReader.resolveTarget(approval, resource, null)
            val plan = IntegrationReader.plan(target, resource, connection = connection)
            assertEquals("TEAM", target.scope)
            assertEquals("$base/rest/api/content/42?expand=space,body.storage", plan.requests.single().uri.toString())
            runBlocking {
                IntegrationReader.execute(target, plan) {
                    """{"id":"42","type":"page","space":{"key":"TEAM"},"title":"Release notes",
                      "body":{"storage":{"value":"<p>PAGE_WITNESS</p><img src='https://outside.invalid/image'>"}}}""".toByteArray()
                }
            }
        }
        val messages = captureAgentTurn(MessageWithContext(requireNotNull(request)))
        assertThat(messages.last().content).contains(text, "Reference from Confluence, TEAM", "PAGE_WITNESS")
            .doesNotContain("outside.invalid", "fixture-binding")
        assertEquals(request, prepareIntegrationSubmission(request, mapOf(IntegrationProvider.CONFLUENCE to connection)) { error("Duplicate preview") })
    }

    fun testConfluenceLinkRequiresReviewAndHonorsReadScope() {
        val base = "https://fixture.internal.example/confluence"
        val connection = IntegrationConnection(true, base, "TEAM")
        val link = "$base/pages/viewpage.action?pageId=42"
        val text = "Read [this]($link)."
        assertNull(prepareIntegrationSubmission(text, mapOf(IntegrationProvider.CONFLUENCE to connection)) { assertEquals(link, it.single().url); null })
        assertEquals(text, prepareIntegrationSubmission(text, mapOf(IntegrationProvider.CONFLUENCE to connection)) { "" })
        for (unavailable in listOf(connection.copy(enabled = false), connection.copy(readResource = false))) {
            assertEquals(text, prepareIntegrationSubmission(text, mapOf(IntegrationProvider.CONFLUENCE to unavailable)) { error("Read disabled") })
        }
        for (other in listOf(
            link.replace("fixture.", "other."), link.replace("/confluence/", "/another/"),
            link.replace("https:", "http:"), link.replace("https://", "https://user@"),
            link.replace(".example/", ".example:8443/"), "$link&redirect=1",
            "$base/spaces/OTHER/pages/42", "$base/spaces/TEAM/pages/42/../../1"
        )) {
            assertEquals(other, prepareIntegrationSubmission(other, mapOf(IntegrationProvider.CONFLUENCE to connection)) { error("Unexpected preview") })
        }
    }

    fun testResumedAgentReceivesSelectedLinesInTheModelRequest() {
        val root = useSearchContentRoot()
        val file = addSearchFile(root, "RangeProof.java", buildString {
            repeat(512) { appendLine("// EXCLUDED_LEADING_LINE") }
            appendLine("int selectedValue() {")
            repeat(15) { appendLine("    // selected statement") }
            appendLine("    return 8421; }")
            appendLine("// EXCLUDED_TRAILING_LINE")
        })
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        editor.selectionModel.setSelection(editor.document.getLineStartOffset(512), editor.document.getLineStartOffset(529))
        val snippet = EditorSelectionTagDetails(file, editor.selectionModel)
        editor.selectionModel.removeSelection()
        val request = MessageWithContext("Improve this method.", listOf(snippet))
        val visible = ee.carlrobert.codegpt.toolwindow.chat.MessageBuilder(project, request.text)
            .withTags(request.tags).build().prompt.orEmpty()
        assertThat(visible).contains("Selected lines 513-529", "return 8421;")
        val messages = captureAgentTurn(request)
        assertThat(messages.joinToString { it.content }).contains("Earlier reply.", "Selected lines 513-529", "return 8421;")
            .doesNotContain("EXCLUDED_LEADING_LINE", "EXCLUDED_TRAILING_LINE")
        assertThat(messages.last().content).contains(request.text, "RangeProof.java", "return 8421;")
        assertThat(messages.count { it.content.contains("return 8421;") }).isEqualTo(1)
    }

    fun testAgentSendsOnlyIncludedFilesInFreshAndResumedTurns() {
        val root = useSearchContentRoot()
        val included = addSearchFile(root, "Included.txt", "INCLUDED_FILE_WITNESS")
        val removed = addSearchFile(root, "Removed.txt", "REMOVED_FILE_WITNESS")
        val request = MessageWithContext("Inspect the file.", listOf(
            ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails(included),
            ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails(removed).apply { selected = false }
        ))
        for (resume in listOf(false, true)) {
            val messages = captureAgentTurn(request, resume)
            assertThat(messages.filterIsInstance<PromptMessage.User>()).hasSize(if (resume) 2 else 1)
            assertThat(messages.last().content).contains(request.text, "INCLUDED_FILE_WITNESS")
            assertThat(messages.joinToString { it.content }).doesNotContain("REMOVED_FILE_WITNESS", "Removed.txt")
        }
    }

    fun testDirectAgentPageReadReachesFirstModelRequest() {
        val base = "https://fixture.internal.example/wiki"
        val link = "$base/spaces/TEAM/pages/42/Plan+%C3%BCber+API"
        val connection = IntegrationConnection(true, base, "TEAM")
        val service = service<ee.carlrobert.codegpt.integrations.IntegrationSettings>()
        val entry = service.state.confluence
        val previous = entry.snapshot()
        val calls = mutableListOf<String>()
        val reader = ReadInternalLinksTool(project, "link-fixture", approvedLinkHooks()) { resource ->
            calls += resource.url
            val approval = IntegrationPolicy.localApproval(IntegrationProvider.CONFLUENCE, connection, "fixture-binding") {
                listOf("10.20.30.40")
            }
            val plan = IntegrationReader.plan(approval, resource.url, connection = connection)
            var checkedSpace = false
            val response = IntegrationReader.execute(approval, plan) { request ->
                if (!checkedSpace) {
                    assertEquals("$base/rest/api/content/42?expand=space", request.uri.toString())
                    checkedSpace = true
                    return@execute """{"id":"42","space":{"key":"TEAM"},"type":"page"}""".toByteArray()
                }
                assertEquals("$base/rest/api/content/42?expand=space,body.storage", request.uri.toString())
                """{"id":"42","space":{"key":"TEAM"},"type":"page","title":"Release notes",
                    "body":{"storage":{"value":"<p>ONE</p><p>TWO</p><table><tr><td>Stage</td><td>READY</td></tr></table><a href='$base/spaces/TEAM/pages/66'>Other</a><img src='https://outside.invalid/x'><script>BAD_SCRIPT</script>"}}}""".toByteArray()
            }
            assertTrue(checkedSpace)
            response
        }
        try {
            entry.set(connection)
            for (resume in listOf(false, true)) {
                val message = MessageWithContext("$link Can you read this?")
                message.submittedLinks = IntegrationReader.agentLinks(message.text)
                val messages = captureAgentTurn(message, resume, reader)
                val call = messages.filterIsInstance<PromptMessage.Tool.Call>().single()
                val result = messages.filterIsInstance<PromptMessage.Tool.Result>().single()
                assertEquals("ReadInternalLinks", call.tool)
                assertEquals(call.id, result.id)
                assertThat(call.content).doesNotContain(base, "fixture-binding")
                assertThat(result.content).contains("Release notes", "ONE", "TWO", "Stage", "READY")
                    .doesNotContain("ONETWO", "StageREADY", "outside.invalid", "BAD_SCRIPT", "fixture-binding")
                assertThat(messages.filterIsInstance<PromptMessage.User>().last().content)
                    .isEqualTo(message.text)
            }
            assertThat(calls).containsExactly(link, link)
            entry.set(connection.copy(readResource = false))
            assertTrue(IntegrationReader.agentLinks(link).isEmpty())
            assertTrue(captureAgentTurn(MessageWithContext(link), true, reader).none { it is PromptMessage.Tool.Call })
            assertEquals(2, calls.size)
        } finally {
            entry.set(previous)
        }
    }

    fun testAgentComposerSubmitsLongInternalLinksWithoutPopup() {
        val base = "https://fixture.internal.example/wiki"
        val link = "$base/spaces/TEAM/pages/42/" + "Title".repeat(60)
        assertEquals(link, submitConfluenceMessage(base, link).submittedLinks.single().url)
    }

    private fun submitConfluenceMessage(base: String, link: String): MessageWithContext {
        val entry = service<ee.carlrobert.codegpt.integrations.IntegrationSettings>().state.confluence
        val previous = entry.snapshot()
        val models = service<ModelSettings>()
        val saved = ModelSettingsState().apply { copyFrom(models.state) }
        val services = service<CustomServicesSettings>().state.services
        val fixture = CustomServiceSettingsState().apply {
            name = "Link reader fixture"
            chatCompletionSettings.body["model"] = "synthetic-model"
        }
        var submitted: MessageWithContext? = null
        services.add(fixture)
        models.setModel(FeatureType.AGENT, fixture.id, ServiceType.CUSTOM_OPENAI)
        val panel = AgentToolWindowTabPanel(project, AgentSession("direct-link", Conversation()),
            initialMessageSubmitHandler = { submitted = it })
        try {
            entry.set(IntegrationConnection(true, base, "TEAM"))
            val input = settingsComponents(panel).filterIsInstance<UserInputPanel>().single()
            val editor = input.getPreferredFocusedComponent() as ee.carlrobert.codegpt.ui.textarea.PromptTextField
            editor.setDisposedWith(panel)
            assertNotNull(editor.getEditor(true))
            editor.insertPlaceholderFor(link)
            if (link.contains('\n')) assertFalse(input.text.contains("https://")) else assertEquals(link, input.text)
            assertEquals(link, input.currentPromptText())
            settingsComponents(input).filterIsInstance<IconActionButton>()
                .single { it.getClientProperty("actionCode") == "SUBMIT" }.click()
            assertEquals(link, requireNotNull(submitted).text)
            return requireNotNull(submitted)
        } finally {
            Disposer.dispose(panel)
            services.remove(fixture)
            models.loadState(saved)
            entry.set(previous)
        }
    }

    fun testFirstTurnBatchesEighteenSubmittedConfluenceRootsAndDeliversAllSections() {
        val base = "https://docs.invalid/wiki"
        val entry = service<ee.carlrobert.codegpt.integrations.IntegrationSettings>().state.confluence
        val previous = entry.snapshot()
        val library = service<ee.carlrobert.codegpt.integrations.WikiLibrary>()
        val original = library.state.options
        val indexes = library.state.indexes
        try {
            entry.set(IntegrationConnection(true, base))
            val options = ee.carlrobert.codegpt.integrations.WikiOptions(enabled = true, tree = true)
            library.save(project.locationHash, options)
            val message = submitConfluenceMessage(base, "Inspect trees\n" + (100..117).joinToString("\n") {
                "$base/pages/viewpage.action?pageId=$it"
            })
            assertEquals(18, message.submittedLinks.size)
            val reader = ReadInternalLinksTool(project, "batch", approvedLinkHooks(), traversal = { batch, current, goal, delivery ->
                assertEquals(message.text, goal)
                assertEquals(options, current)
                ee.carlrobert.codegpt.integrations.WikiTreeTest().manyRoots(batch, 18, 10, false, delivery)
            }, scoped = { _, _ -> error("Unexpected ordinary read") })
            val messages = captureAgentTurn(message, false, reader, recall = true)
            assertThat(messages.filterIsInstance<PromptMessage.Tool.Result>().single().content)
                .contains("Root 18/18", "unique=11").doesNotContain("CITATION")

            val failed = ReadInternalLinksTool(project, "partial", approvedLinkHooks(), traversal = { batch, _, _, delivery ->
                ee.carlrobert.codegpt.integrations.WikiTreeTest().manyRoots(batch, 18, 10, true, delivery, true)
            }, scoped = { _, _ -> error("Unexpected ordinary read") })
            val partial = captureAgentTurn(message, false, failed, recall = true, treeGap = true)
            assertThat(partial.filterIsInstance<PromptMessage.Tool.Result>().single().content)
                .contains("missingNotes=1", "TIMEOUT", "Root 18/18")

            val fifty = submitConfluenceMessage(base, "Inspect trees\n" + (100..149).joinToString("\n") {
                "$base/pages/viewpage.action?pageId=$it"
            })
            assertEquals(50, fifty.submittedLinks.size)
            val large = ReadInternalLinksTool(project, "large", approvedLinkHooks(), traversal = { batch, _, _, delivery ->
                ee.carlrobert.codegpt.integrations.WikiTreeTest().manyRoots(batch, 50, 1, false, delivery)
            }, scoped = { _, _ -> error("Unexpected ordinary read") })
            assertThat(captureAgentTurn(fifty, false, large).filterIsInstance<PromptMessage.Tool.Result>().single().content)
                .contains("Root 50/50", "unique=2").doesNotContain("CITATION")
        } finally {
            entry.set(previous)
            library.state.options = original
            library.state.indexes = indexes
        }
    }

    fun testAgentGroupsSubmittedConfluenceRootsAcrossSpacesOnce() {
        val base = "https://docs.invalid/wiki"
        val connection = IntegrationConnection(true, base)
        val links = IntegrationReader.links("$base/spaces/DOC/pages/1 $base/spaces/OPS/pages/2",
            mapOf(IntegrationProvider.CONFLUENCE to connection))
        assertEquals(2, links.size)
        val library = service<ee.carlrobert.codegpt.integrations.WikiLibrary>()
        val original = library.state.options
        val indexes = library.state.indexes
        try {
            val options = ee.carlrobert.codegpt.integrations.WikiOptions(enabled = true, tree = true)
            library.save(project.locationHash, options)
            var calls = 0
            val reader = ReadInternalLinksTool(project, "grouped-roots", approvedLinkHooks(), scoped = { batch, current ->
                assertEquals(options, current)
                assertEquals(links, batch)
                calls++
                "TREE_EVIDENCE"
            }) { error("Unexpected fallback read") }
            val call = requireNotNull(reader.prepare(links + links.first()))
            val args = ReadInternalLinksTool.Args(IntegrationPolicy.mapper.readTree(call.content).path("requestId").asText())
            runBlocking {
                assertEquals("TREE_EVIDENCE", reader.execute(args))
                assertThat(reader.execute(args)).contains("No pending")
            }
            assertEquals(1, calls)
        } finally {
            library.state.options = original
            library.state.indexes = indexes
        }
    }

    fun testInternalLinkToolRejectsInventedAndReplayedRequests() {
        val base = "https://fixture.internal.example/wiki"
        val connection = IntegrationConnection(true, base, "TEAM")
        val links = IntegrationReader.links("$base/spaces/TEAM/pages/42", mapOf(IntegrationProvider.CONFLUENCE to connection))
        val calls = mutableListOf<String>()
        val reader = ReadInternalLinksTool(project, "link-denial", approvedLinkHooks()) { resource ->
            calls += resource.url
            "PAGE_RESULT"
        }
        fun args(call: PromptMessage.Tool.Call) = ReadInternalLinksTool.Args(
            IntegrationPolicy.mapper.readTree(call.content).path("requestId").asText()
        )
        runBlocking {
            val missing = ReadInternalLinksTool(project, "no-callback", HookManager(project)) {
                error("No approval callback")
            }
            assertThat(missing.execute(args(requireNotNull(missing.prepare(links))))).contains("denied")
            val valid = args(requireNotNull(reader.prepare(links)))
            assertThat(reader.execute(ReadInternalLinksTool.Args("https://outside.invalid"))).contains("No pending")
            assertEquals("PAGE_RESULT", reader.execute(valid))
            assertThat(reader.execute(valid)).contains("No pending")
            val oversized = (1..9).map { links.single().copy(url = "$base/spaces/TEAM/pages/$it") }
            assertThat(reader.execute(args(requireNotNull(reader.prepare(oversized))))).contains("No links read")
            val expired = args(requireNotNull(reader.prepare(links)))
            assertNull(reader.prepare(emptyList()))
            assertThat(reader.execute(expired)).contains("No pending")
        }
        assertThat(calls).containsExactly(links.single().url)
    }

    private fun captureAgentTurn(
        input: MessageWithContext, resume: Boolean = true, linkReader: ReadInternalLinksTool? = null,
        requestAnotherTool: Boolean = false, recall: Boolean = false, treeGap: Boolean = false
    ): List<PromptMessage> {
        val session = "selection-continuation-fixture"
        val continuations = java.util.concurrent.ConcurrentHashMap<String, PendingRunContinuation>()
        val previous = prompt("earlier") {
            system("Synthetic code assistant.")
            user("Earlier question.")
            assistant("Earlier reply.")
        }
        if (resume) continuations[session] = PendingRunContinuation(previous.messages, input)
        val requests = mutableListOf<Prompt>()
        val executor = object : PromptExecutor() {
            override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): List<PromptMessage.Response> {
                requests += prompt
                if (recall) {
                    val n = requests.size
                    val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
                    val prefix = results.first().content.substringAfter("requestId=").substringBefore(":N")
                    if (n == 1) assertTrue(prompt.messages.filterIsInstance<PromptMessage.User>()
                        .any { it.content.contains("CITATION") })
                    if (n > 1) {
                        val expected = listOf("100", "108010", "117010")[n - 2]
                        assertTrue(prompt.messages.filterIsInstance<PromptMessage.User>().last().content.contains("Value $expected"))
                        assertFalse(results.any { it.content.contains("Value $expected") })
                    }
                    if (n <= 3) {
                        val section = listOf(1, 99, 198)[n - 1]
                        return listOf(PromptMessage.Tool.Call("chunk$n", "ReadInternalLinks",
                            """{"requestId":"$prefix:$section"}""", ResponseMetaInfo.Empty))
                    }
                }
                if (requestAnotherTool) return listOf(searchCall("late"))
                return listOf(PromptMessage.Assistant("Finished.", ResponseMetaInfo.Empty))
            }
            override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
                error("Unexpected streaming request")
            override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
                error("Unexpected moderation request")
            override fun close() = Unit
        }
        val events = object : AgentEvents {
            override fun onQueuedMessagesResolved(message: MessageWithContext?) = Unit
        }
        val service = AIAgentService<MessageWithContext, String>(
            promptExecutor = executor,
            strategy = SingleRunStrategyProvider(linkReader).build(
                project, executor, ArrayDeque(), HistoryCompressionConfig(
                    isLimitExceeded = { _, _ -> false },
                    compressionStrategy = codeAgentCompression(executor)
                ), events, session, ServiceType.CUSTOM_OPENAI, stream = false
            ),
            agentConfig = AIAgentConfig(
                prompt = prompt("selection") { system("Synthetic code assistant.") },
                model = LLModel(id = "fixture", provider = CustomOpenAILLMClient.CustomOpenAI,
                    capabilities = emptyList(), contextLength = 8192),
                maxAgentIterations = if (recall) 20 else 5,
                serializer = koogJsonSerializer
            ),
            toolRegistry = ToolRegistry { if (linkReader != null) tool(linkReader) }
        ) {
            install(Persistence) {
                storage = InMemoryPersistenceStorageProvider()
                enableAutomaticPersistence = true
                rollbackStrategy = RollbackStrategy.MessageHistoryOnly
            }
            install(PendingRunContinuationFeature) {
                sessionId = session
                pendingContinuations = continuations
            }
            install(MessageTokenizer) {
                tokenizer = object : Tokenizer {
                    override fun countTokens(text: String): Int = text.length
                }
                enableCaching = false
            }
        }
        val agent = runBlocking { service.createAgent() }
        try {
            val output = runBlocking { withTimeout(15_000) { agent.run(input) } }
            if (requestAnotherTool) assertThat(output).startsWith("Incomplete: step budget")
            else if (treeGap) assertThat(output).startsWith("Incomplete:").contains("attempted=198", "TIMEOUT", "pending=1")
                .doesNotContain("Finished.")
            else if (recall) assertThat(output).startsWith("Finished.").contains(
                "listingRows=180 edges=180 children=180", "attempted=198", "denied=0 unknown=0")
            else if (input.submittedLinks.size == 50) assertThat(output).startsWith("Finished.").contains(
                "listingRows=50 edges=50 children=50", "attempted=100", "denied=0 unknown=0")
            else assertEquals("Finished.", output)
        } finally {
            runBlocking { agent.close() }
        }
        if (recall) {
            assertEquals(4, requests.size)
            return requests.first().messages
        }
        return requests.single().messages
    }

    fun testContextOnlyTurnsKeepToolCallsOutOfTheRequestAndExecution() {
        val prompts = ee.carlrobert.codegpt.agent.AgentSystemPrompts
        assertTrue(prompts.requestsContextOnly("What is the value? No tools."))
        assertFalse(prompts.requestsContextOnly("Explain why some agents do not use tools."))
        assertFalse(prompts.requestsContextOnly("Do not use tools from other projects."))
        val input = "Read Example.java line 3. Do not call any tools."
        val answer = runParentFixture(input = input, offered = { assertTrue(it.isEmpty()) }) { turn, prompt ->
            assertEquals(1, turn)
            assertTrue(prompt.messages.filterIsInstance<PromptMessage.System>().any {
                it.content.contains("No tools or actions are available")
            })
            assertTrue(prompt.messages.none { it is PromptMessage.Tool.Result })
            listOf(searchCall("unexpected"))
        }
        assertEquals("The model requested a tool. No action was taken.", answer)
    }

    fun testSingleDocumentQuestionUsesCompleteReadAndKeepsPartialPagesOpen() {
        val root = useSearchContentRoot()
        addSearchFile(root, "docs/Guide.md", "First paragraph.\nSecond paragraph.")
        addSearchFile(root, "docs/Long.md", "First paragraph.\n" + "More text.\n".repeat(550) + "Last paragraph.")
        for (partial in listOf(false, true)) {
            val path = if (partial) "docs/Long.md" else "docs/Guide.md"
            var tools = setOf<String>()
            val answer = runParentFixture(input = "What does $path describe? Quote the sentence exactly.",
                offered = { tools = it.map { tool -> tool.name }.toSet() }) { turn, prompt ->
                assertEquals(1, turn)
                val call = prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().single()
                assertEquals(ReadTool.NAME, call.tool)
                assertThat(call.content).contains(path)
                val result = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>().single()
                assertEquals(call.id, result.id)
                assertThat(result.content).contains("First paragraph")
                if (partial) {
                    assertTrue(ReadTool.NAME in tools)
                    assertThat(result.content).doesNotContain("Last paragraph")
                } else {
                    assertTrue(tools.isEmpty())
                    assertThat(result.content).contains("Second paragraph")
                }
                listOf(PromptMessage.Assistant("First paragraph.", ResponseMetaInfo.Empty))
            }
            assertEquals("First paragraph.", answer)
        }
    }

    fun testDocumentQuotesRequireASingleGroundedSentence() {
        val root = useSearchContentRoot()
        addSearchFile(root, "docs/One.md", "# Guide\n\nThe train departs at noon.")
        addSearchFile(root, "docs/Two.md", "A river runs north. The train departs at noon.")
        fun ask(name: String, reply: String) =
            runParentFixture(input = "What does docs/$name.md say about the train? Quote the sentence exactly.") { turn, _ ->
                assertEquals(1, turn)
                listOf(PromptMessage.Assistant(reply, ResponseMetaInfo.Empty))
            }
        val source = "The train departs at noon."
        assertThat(ask("One", "The train departs at six.")).contains(source).doesNotContain("six")
        assertThat(ask("Two", "Quoted: $source")).contains(source).doesNotContain("river")
        assertThat(ask("Two", "It leaves at six.")).contains("could not be verified").doesNotContain("six", "river")
        assertThat(ask("Two", "A river runs north. $source")).contains("could not be verified")
    }

    fun testExactReadUsesOnlyApprovedLinesBeforePublishing() {
        addSearchFile(useSearchContentRoot(), "docs/Quote.txt", "Not requested.\n  Mixed CASE\t42\n```\nNot requested.")
        val visible = StringBuilder()
        val frames = kotlinx.coroutines.flow.flowOf(
            StreamFrame.TextDelta("Wrong answer", 0), StreamFrame.TextComplete("Wrong answer", 0), StreamFrame.End())
        val answer = runParentFixture(input = "Show me lines 2-3 of docs/Quote.txt", frames = frames,
            received = { visible.append(it) }, inspectStream = { prompt, tools ->
                assertTrue(tools.isEmpty())
                assertEquals("Read", prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().single().tool)
            }) { _, _ -> error("Expected streaming") }
        assertEquals("````\n  Mixed CASE\t42\n```\n````", answer)
        assertEquals(answer, visible.toString())
    }

    fun testExactLookupNeverSubstitutesAnUnverifiedDraft() {
        val root = useSearchContentRoot()
        addSearchFile(root, "docs/Lines.md", "Private neighbor.\nOriginal  text.\nOther source.")
        addSearchFile(root, "docs/Wide.md", "Original " + "a".repeat(240))
        fun ask(input: String, draft: String = "Invented answer.") = runParentFixture(input = input) { turn, prompt ->
            assertEquals(1, turn)
            assertEquals(1, prompt.messages.filterIsInstance<PromptMessage.Tool.Result>().size)
            listOf(PromptMessage.Assistant(draft, ResponseMetaInfo.Empty))
        }
        addSearchFile(root, "docs/Matches.md", "Match one\nOther line\nMatch two")
        assertThat(ask("Show matching lines for 'Match' in docs/Matches.md."))
            .contains("Match one\nMatch two").doesNotContain("Other line", "Invented")
        val original = "Original  text."
        assertEquals(original, ask("What is on line 2 of docs/Lines.md?", original))
        assertEquals("```\n$original\n```", ask("docs/Lines.md'de 2. sat\u0131rda ne yaz\u0131yor?"))
        assertEquals("```\n$original\n```", ask("docs/Lines.md'de Original ge\u00e7en sat\u0131r\u0131 g\u00f6ster."))
        assertEquals("```\n$original\n```", ask("Find 'Original' in docs/Lines.md and quote the matching sentence."))
        assertThat(ask("Find 'Original' in docs/Wide.md and quote the matching line."))
            .contains("could not be verified").doesNotContain("Invented", "Original")
        assertThat(ask("Read line 42 of docs/Lines.md")).contains("could not be verified").doesNotContain("Invented")
        assertThat(ask("Find 'Absent' in docs/Lines.md and quote the matching line."))
            .contains("No matching lines").doesNotContain("Invented")
    }

    fun testNaturalWebTraceUsesOneScopedImpactAndRejectsAmbiguity() {
        val request = "Trace the shipment lookup from the screen to the backing query. Inspect the code and cite exact file paths and line numbers. Read only."
        val root = useSearchContentRoot()
        addSearchFile(root, "client/shipments.js", "fetch('/shipment/load');")
        addSearchFile(root, "server/ShipmentController.java",
            """@RequestMapping("/shipment") class ShipmentController { @GetMapping("/load") void load() {} }""")
        val output = runParentFixture(input = request) { _, _ -> error("Static evidence needs no extra model request") }
        assertThat(output).contains("shipments.js:1", "ShipmentController.java:1", "No mapper binding",
            "No configuration binding", "active profile are unverified").doesNotContain("Static route only.")
        assertThat(output).contains("Partial coverage")
        addSearchFile(root, "other/shipments.js", "fetch('/other');")
        assertTrue(runSearch(IntelliJSearchTool.Args("web:?shipment", mode = "impact")).matches.isEmpty())
        val ambiguous = runParentFixture(input = request) { _, _ -> error("Do not guess an ambiguous route") }
        assertThat(ambiguous).contains("could not verify").doesNotContain("ShipmentController.java")
        for (suffix in listOf(" Only inspect server.", " Do not search.", " Change it.", " Under api/src.")) {
            assertNull(ee.carlrobert.codegpt.agent.strategy.ExplicitInspection.select(MessageWithContext(request + suffix),
                listOf(IntelliJSearchTool.NAME)))
        }
    }

    fun testNaturalSearchReachesOnlyRequestedFileAndOneAnswer() {
        val root = useSearchContentRoot()
        addSearchFile(root, "docs/Intro.md", "A small example lives here.")
        addSearchFile(root, "other/Intro.md", "A small example must remain private.")
        var requests = 0
        val output = runParentFixture(input = "Where does 'small example' appear in docs/Intro.md?",
            offered = { assertTrue(it.isEmpty()) }) { _, prompt ->
            requests++
            val call = prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().single()
            assertEquals(IntelliJSearchTool.NAME, call.tool)
            val observation = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>().single()
            assertEquals(call.id, observation.id)
            assertThat(observation.content).contains("lives here").doesNotContain("remain private")
            listOf(PromptMessage.Assistant("Found on the first line.", ResponseMetaInfo.Empty))
        }
        assertEquals(1, requests)
        assertEquals("Found on the first line.", output)
    }

    fun testInspectionStreamsOneVisibleAnswerFromTheRealRead() {
        addSearchFile(useSearchContentRoot(), "sample/Result.kt", "class SyntheticResult\n")
        val output = StringBuilder()
        var requests = 0
        val frames = kotlinx.coroutines.flow.flowOf(
            StreamFrame.TextDelta("Synthetic", 0), StreamFrame.TextDelta(" result", 0),
            StreamFrame.TextComplete("Synthetic result", 0), StreamFrame.End())
        val result = runParentFixture(frames = frames, input = "Read sample/Result.kt",
            received = { output.append(it) }, inspectStream = { prompt, tools ->
                requests++
                assertTrue(tools.isEmpty())
                assertEquals("Read", prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().single().tool)
                assertThat(prompt.messages.filterIsInstance<PromptMessage.Tool.Result>().single().content).contains("SyntheticResult")
            }) { _, _ -> error("Expected one streaming response") }
        assertEquals(1, requests)
        assertEquals("Synthetic result", output.toString())
        assertEquals("Synthetic result", result)
    }

    fun testStreamingAgentMeasuresFirstContentAndExcludesTrailingUsageDelay() {
        var nanos = 0L
        val run = ee.carlrobert.codegpt.toolwindow.agent.AgentRunActivity { nanos }
        run.begin()
        val frames = kotlinx.coroutines.flow.flow<StreamFrame> {
            emit(StreamFrame.TextDelta(""))
            nanos = 250_000_000L
            emit(StreamFrame.TextDelta("Synthetic "))
            nanos = 1_250_000_000L
            emit(StreamFrame.TextDelta("response"))
            emit(StreamFrame.TextComplete("Synthetic response", 0))
            nanos = 3_000_000_000L
            emit(StreamFrame.End("stop", ResponseMetaInfo.Empty.copy(outputTokensCount = 11, totalTokensCount = 20)))
        }
        val result = runParentFixture(meter = run, frames = frames) { _, _ -> error("Expected streaming") }
        assertThat(result).contains("Synthetic response")
        assertThat(run.modelSummary()).contains("#1 (last)", "First delta 250 ms", "10.0 tokens/s", "Model total 3000 ms")
    }

    fun testParallelReaderParentBridge() {
        val store = service<LocalWorkflows>()
        val prior = store.forProject(project)
        val finished = java.util.concurrent.CopyOnWriteArrayList<String>()
        val started = CompletableDeferred<Unit>()
        val first = CompletableDeferred<Unit>()
        try {
            store.update(project) { it.copy(parallelReaders = 2) }
            val text = runParentFixture(child = { args ->
                val label = args.description
                val parent = kotlinx.coroutines.currentCoroutineContext()[ee.carlrobert.codegpt.agent.ParallelChild]
                assertEquals(label, parent?.id)
                withTimeout(5000) {
                    if (label == "one") {
                        first.complete(Unit)
                        started.await()
                    } else {
                        first.await()
                        finished.add(label)
                        started.complete(Unit)
                    }
                }
                if (label == "one") finished.add(label)
                TaskTool.Result(args.subagentType, label, args.prompt, "verified $label", 1L)
            }) { turn, prompt ->
                if (turn == 1) listOf("one", "two").map { label ->
                    PromptMessage.Tool.Call(label, "Task",
                        """{"description":"$label","prompt":"Inspect $label","subagent_type":"explore"}""", ResponseMetaInfo.Empty)
                } else {
                    val values = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
                    assertThat(values.map { it.id }).containsExactly("one", "two")
                    assertThat(values[0].content).contains("verified one")
                    assertThat(values[1].content).contains("verified two")
                    listOf(PromptMessage.Assistant("Pair complete", ResponseMetaInfo.Empty))
                }
            }
            assertEquals("Pair complete", text)
            assertThat(finished).containsExactly("two", "one")
        } finally { store.update(project) { prior } }
    }

    fun testImageReachesInitialAgentRequestAndTextOnlyChatRejectsIt() {
        val picture = ee.carlrobert.codegpt.ui.textarea.ComposerImage.clipboard(
            java.awt.image.BufferedImage(4,4,java.awt.image.BufferedImage.TYPE_INT_RGB))
        val result = runParentFixture(input = "Describe the screenshot.", image = picture) { turn, prompt ->
            assertEquals(1,turn)
            val part = prompt.messages.filterIsInstance<PromptMessage.User>().last().parts
                .filterIsInstance<ai.koog.prompt.message.ContentPart.Image>().single()
            assertEquals("image/png",part.mimeType)
            listOf(PromptMessage.Assistant("Image present",ai.koog.prompt.message.ResponseMetaInfo.Empty))
        }
        assertEquals("Image present",result)
        val parameters = ee.carlrobert.codegpt.completions.ChatCompletionParameters
            .builder(project,Conversation(),ee.carlrobert.codegpt.conversations.message.Message("Inspect"))
            .imageDetails(picture).tabModelSelectionId("missing-model").build()
        val failure = runCatching { ee.carlrobert.codegpt.completions.CompletionRequestFactory
            .getFactory(ServiceType.CUSTOM_OPENAI).createChatCompletionPrompt(parameters) }.exceptionOrNull()
        assertEquals("Image input is disabled for this model.",failure?.message)
    }

    private fun runParentFixture(
        child: (suspend (TaskTool.Args) -> TaskTool.Result)? = null,
        meter: ee.carlrobert.codegpt.toolwindow.agent.AgentRunActivity? = null,
        frames: Flow<StreamFrame>? = null,
        input: String = "Inspect the sample.",
        received: (String) -> Unit = {},
        inspectStream: (Prompt, List<ToolDescriptor>) -> Unit = { _, _ -> },
        approve: (String) -> Boolean = { error("Unexpected edit approval") },
        maxSteps: Int = 20,
        timeoutMillis: Long = 15_000,
        tasks: Boolean = false,
        offered: (List<ToolDescriptor>) -> Unit = {},
        goal: () -> String? = { null },
        image: ee.carlrobert.codegpt.completions.ImageDetails? = null,
        respond: suspend (Int, Prompt) -> List<PromptMessage.Response>
    ): String {
        val session = "guard-fixture-" + java.util.UUID.randomUUID()
        val model = LLModel(id = "fixture", provider = CustomOpenAILLMClient.CustomOpenAI,
            capabilities = if (image == null) emptyList() else listOf(ai.koog.prompt.llm.LLMCapability.Vision.Image), contextLength = 16000)
        val events = object : AgentEvents {
            override fun onTextReceived(text: String) = received(text)
            override fun currentTaskGoal(): String? = goal()
            override fun onModelRequestStarted() { meter?.modelStart() }
            override fun onModelOutputDelta() { meter?.modelDelta() }
            override fun onModelRequestFinished(outputTokens: Int?, completed: Boolean) {
                meter?.modelEnd(outputTokens, completed)
            }
            override fun onQueuedMessagesResolved(message: MessageWithContext?) = Unit
        }
        val executor = object : PromptExecutor() {
            var turns = 0
            override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): List<PromptMessage.Response> {
                offered(tools)
                return respond(++turns, prompt)
            }
            override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> {
                inspectStream(prompt, tools)
                return frames ?: error("Unexpected streaming request")
            }
            override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
                error("Unexpected moderation request")
            override fun close() = Unit
        }
        val hooks = HookManager(project)
        val service = AIAgentService<MessageWithContext, String>(
            promptExecutor = executor,
            strategy = SingleRunStrategyProvider().build(
                project, executor, ArrayDeque(), HistoryCompressionConfig(
                    isLimitExceeded = { _, _ -> false },
                    compressionStrategy = codeAgentCompression(executor)
                ), events, session, ServiceType.CUSTOM_OPENAI, stream = frames != null
            ),
            agentConfig = AIAgentConfig(
                prompt = prompt("guard-fixture") { system("Inspect the synthetic example.") },
                model = model, maxAgentIterations = maxSteps, serializer = koogJsonSerializer
            ),
            toolRegistry = ToolRegistry {
                if (child != null) {
                    tool(object : ee.carlrobert.codegpt.agent.tools.BaseTool<TaskTool.Args, TaskTool.Result>(
                        "Task", "Synthetic child", project.basePath.orEmpty(), hooks, session, TaskTool.Args::class, TaskTool.Result::class
                    ) {
                        override suspend fun doExecute(args: TaskTool.Args) = child(args)
                        override fun createDeniedResult(originalArgs: TaskTool.Args, deniedReason: String): TaskTool.Result = error(deniedReason)
                    })
                }
                if (tasks) tool(ee.carlrobert.codegpt.agent.tools.TodoWriteTool(project, session, hooks))
                tool(IntelliJSearchTool(project, session, hooks))
                tool(ReadTool(project, session, hooks))
                tool(ee.carlrobert.codegpt.agent.tools.ConfirmingWriteTool(WriteTool(project, session, hooks)) {
                    _, details -> approve(details)
                })
                tool(ee.carlrobert.codegpt.agent.tools.ConfirmingEditTool(EditTool(project, session, hooks)) {
                    _, details -> approve(details)
                })
            }
        ) {
            install(MessageTokenizer) {
                tokenizer = object : Tokenizer {
                    override fun countTokens(text: String): Int = text.length
                }
                enableCaching = false
            }
        }
        return PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking {
                val agent = service.createAgent()
                try {
                    withTimeout(timeoutMillis) { agent.run(MessageWithContext(input).also { it.image = image }) }
                } finally {
                    agent.close()
                    ee.carlrobert.codegpt.agent.ToolRunContext.cleanupSession(session)
                }
            }
        })
    }

    private fun searchCall(id: String, term: String = "widget", directory: String = "webapp", extra: String = "") =
        PromptMessage.Tool.Call(id, "IntelliJSearch",
            """{"pattern":"$term","path":"$directory","scope":"directory","mode":"text"$extra}""", ResponseMetaInfo.Empty)

    fun testParentFinalLinkAnswerCannotStartMoreTools() {
        val entry = service<ee.carlrobert.codegpt.integrations.IntegrationSettings>().state.confluence
        val previous = entry.snapshot()
        val base = "https://fixture.internal.example/wiki"
        try {
            entry.set(IntegrationConnection(true, base, "TEAM"))
            val message = MessageWithContext("$base/spaces/TEAM/pages/42/Example")
            message.submittedLinks = IntegrationReader.agentLinks(message.text)
            val reader = ReadInternalLinksTool(project, "final-link", approvedLinkHooks()) { "Synthetic notes" }
            val messages = captureAgentTurn(message, false, reader, requestAnotherTool = true)
            assertEquals("ReadInternalLinks", messages.filterIsInstance<PromptMessage.Tool.Call>().single().tool)
            assertThat(messages.filterIsInstance<PromptMessage.Tool.Result>().single().content).contains("Synthetic notes")
        } finally {
            entry.set(previous)
        }
    }

    fun testFollowUpRequestsBoundedTurnsOnly() {
        val session = AgentSession("follow-up", Conversation())
        assertThat(session.suggestionHistory()).isEmpty()
        repeat(1000) { n ->
            session.rememberAnswer("question-$n", "<think>private</think>answer-$n")
        }
        assertEquals(3, session.suggestionHistory().size)
        val request = NextPrompt.request(session.suggestionHistory())
        assertEquals(2, request.messages.size)
        assertTrue(request.messages.first() is PromptMessage.System)
        assertThat(request.messages.last().content).contains("question-997", "answer-998", "answer-999")
            .doesNotContain("private", "question-996")
        val capped = requireNotNull(NextPrompt.turn("a".repeat(5000), "b".repeat(5000)))
        assertEquals(1200, capped.question.length)
        assertEquals(4000, capped.answer.length)
        assertNull(NextPrompt.turn("question", "<think>unfinished"))
        assertThat(AgentSession("another", Conversation()).suggestionHistory()).isEmpty()
    }

    fun testFollowUpMenuPreservesChatAndAgentDrafts() {
        val history = Conversation()
        val chat = ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowTabPanel(project,
            ee.carlrobert.codegpt.toolwindow.ToolWindowInitialState(history))
        val session = AgentSession("follow-up-test", Conversation())
        val agent = AgentToolWindowTabPanel(project, session)
        try {
            history.addMessage(ee.carlrobert.codegpt.conversations.message.Message("chat", "chat result"))
            session.rememberAnswer("agent", "agent result")
            for ((component, expected) in listOf(chat.content to "chat result", agent to "agent result")) {
                val input = settingsComponents(component).filterIsInstance<UserInputPanel>().single()
                val button = settingsComponents(input).filterIsInstance<IconActionButton>()
                    .single { it.getClientProperty("actionCode") == "SUGGEST_NEXT_PROMPT" }
                assertTrue(button.isVisible)
                assertEquals(expected, input.suggestionHistory!!.invoke().single().answer)
                input.setStopEnabled(true)
                assertFalse(button.isEnabled)
                input.setStopEnabled(false)
                assertTrue(button.isEnabled)
                val menu = input.suggestionMenu(listOf("Review it", "Write a test", "Explain it")) { true }
                assertEquals(3, menu.componentCount)
                assertEquals("", input.currentPromptText())
                (menu.getComponent(1) as javax.swing.JMenuItem).doClick(0)
                assertEquals("Write a test", input.currentPromptText())
                (menu.getComponent(0) as javax.swing.JMenuItem).doClick(0)
                assertEquals("Write a test\n\nReview it", input.currentPromptText())
                assertFalse(input.isStopActive())
            }
            assertEquals(1, history.messages.size)
            assertTrue(session.conversation.messages.isEmpty())
        } finally {
            Disposer.dispose(chat)
            Disposer.dispose(agent)
        }
    }

    fun testFollowUpRejectsUnusableSuggestionsAndStaleResponse() {
        assertEquals(listOf("Review this", "Test it", "Explain it", "Compare results"),
            NextPrompt.parse("""<think>private</think>["Review this", "review THIS", null, "/run", "Test it", "Explain it", "Compare results", "Extra"]"""))
        assertEquals(listOf("Review it", "Test it"), NextPrompt.parse("1. Review it\n2) Test it"))
        assertTrue(NextPrompt.parse("""["unfinished"""").isEmpty())
        assertTrue(NextPrompt.parse("""["/run", "<html>unsafe", "a\nb"]""").isEmpty())
        assertTrue(NextPrompt.parse("not a list").isEmpty())
        val agent = AgentToolWindowTabPanel(project, AgentSession("stale-follow-up", Conversation()))
        try {
            val input = settingsComponents(agent).filterIsInstance<UserInputPanel>().single()
            input.setTextAndFocus("new draft")
            val menu = input.suggestionMenu(listOf("Old suggestion")) { false }
            (menu.getComponent(0) as javax.swing.JMenuItem).doClick(0)
            assertEquals("new draft", input.currentPromptText())
        } finally {
            Disposer.dispose(agent)
        }
    }

    fun testPinnedGoalSurvivesToolsAndClearsWithoutDuplicateHistory() {
        val root = useSearchContentRoot()
        addSearchFile(root, "sample.txt", "first\nsecond")
        var pinned: String? = "GoalFixture"
        val output = runParentFixture(goal = { pinned }) { turn, prompt ->
            assertTrue(prompt.messages.first() is PromptMessage.System)
            assertEquals(if (turn < 3) 1 else 0, prompt.messages.count { it.content.contains("GoalFixture") })
            if (turn == 2) pinned = null
            if (turn <= 2) listOf(PromptMessage.Tool.Call("page-$turn", "Read",
                """{"file_path":"sample.txt","offset":$turn,"limit":1}""", ResponseMetaInfo.Empty))
            else listOf(PromptMessage.Assistant("Done", ResponseMetaInfo.Empty))
        }
        assertEquals("Done", output)
    }

    fun testTabCheckpointBoundsAndOneShotResume() {
        val store = ChildCheckpoints()
        val args = TaskTool.Args("Check", "Verify", "explore")
        fun point() = ChildCheckpoint(args, null, "local", "fixture")
        val checkpoint = point()
        val read = PromptMessage.Tool.Call("r", "Read", "{}", ResponseMetaInfo.Empty)
        val result = PromptMessage.Tool.Result("r", "Read", "seen", RequestMetaInfo.Empty)
        checkpoint.record(listOf(read, PromptMessage.Tool.Result("wrong", "Read", "x", RequestMetaInfo.Empty)), 1)
        checkpoint.record(listOf(read, PromptMessage.Tool.Result("r", "Read", "x".repeat(24001), RequestMetaInfo.Empty)), 1)
        assertTrue(checkpoint.history().isEmpty())
        repeat(10000) { checkpoint.record(listOf(read, result), 1) }
        assertEquals(24, checkpoint.history().size)
        assertEquals(9990, checkpoint.omitted)
        repeat(1000) { store.store(point().apply { record(listOf(read, result), 1) }) }
        store.store(checkpoint)
        assertEquals(5, store.list().size)
        val id = requireNotNull(store.prepare(checkpoint.key)?.id)
        assertNull(store.claim("wrong", args))
        assertEquals(checkpoint.history(), store.claim(id, args)?.history())
        assertNull(store.claim(id, args))
        val next = requireNotNull(store.prepare(checkpoint.key)?.id)
        assertNull(store.claim(next, args.copy(prompt = "different")))
        store.complete(checkpoint.key)
        assertNull(store.prepare(checkpoint.key))
        store.clear()
        assertTrue(store.list().isEmpty())
    }

    fun testJavaCheckBoundariesAndDiagnostics() {
        val plan = JavaCheckPlan(listOf("fixtures/Example.java"), "demo.Example", "sha256:" + "a".repeat(64))
        val args = LocalJavaCheck.runArgs(plan, "fixture")
        assertThat(args).contains("--network=none", "--read-only", "--pull=never", "--cap-drop=ALL",
            "--user=65534:65534", "--memory=512m", "--security-opt=no-new-privileges")
        assertTrue(args.none { it.contains("Example") || it.contains("--mount") || it == "-v" })
        val source = "class Example {}"
        assertThat(String(plan.payload(listOf(source.toByteArray())))).doesNotContain(source).contains("demo.Example")
        val failure = LocalJavaCheck.describe(plan, 41,
            "Example.java:42:3: compiler.err.expected: SECRET\nOther.java:11:1: compiler.err.unknown")
        assertTrue(failure.failure)
        assertThat(failure.summary).contains("Example.java:42 compiler.err.expected").doesNotContain("Other", "SECRET")
        assertThat(LocalJavaCheck.describe(plan, 42, "SECRET (Example.java:2)").summary)
            .contains("Test failed", "Example.java:2").doesNotContain("SECRET")
        assertFalse(LocalJavaCheck.describe(plan, 124, "secret").failure)
        assertThat(LocalJavaCheck.describe(plan, 0, "secret").summary).isEqualTo("Compilation and test passed.")
    }

    fun testJavaCheckRejectsUnsafeInputs() {
        val image = "sha256:" + "b".repeat(64)
        listOf("../Entry.java", "x/../../Entry.java", "/Entry.java", "Entry.java\nx", "-J.java",
            "x;touch.java", "x\\Entry.java").forEach { unsafe ->
            assertThatThrownBy { JavaCheckPlan(listOf(unsafe), "", image) }.isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy { JavaCheckPlan(listOf("A.java", "src/A.java"), "", image) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { JavaCheckPlan(listOf("A.java"), "A -cp .", image) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { JavaCheckPlan(listOf("A.java"), "", "latest") }
            .isInstanceOf(IllegalArgumentException::class.java)
        val plan = JavaCheckPlan(listOf("A.java"), "", image)
        assertThatThrownBy { plan.payload(listOf(ByteArray(524289))) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    fun testParentLongProductiveRunStopsBeforeHardLimit() {
        val root = useSearchContentRoot()
        addSearchFile(root, "steps/book.txt", (1..140).joinToString("\n") { "PRIVATE_$it" })
        var requests = 0
        val output = runParentFixture(maxSteps = 250) { turn, prompt ->
            requests++
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            if (turn > 1) assertThat(results.last().content).contains("PRIVATE_" + (turn - 1))
            listOf(PromptMessage.Tool.Call("page-$turn", "Read",
                """{"file_path":"steps/book.txt","offset":$turn,"limit":1}""", ResponseMetaInfo.Empty))
        }
        assertThat(requests).isBetween(120, 124)
        assertThat(output).startsWith("Incomplete: step budget").contains("Tool results: $requests.")
            .doesNotContain("book.txt", "PRIVATE_", requireNotNull(project.basePath))
    }

    fun testParentRepeatedChangeIsNotReplayedAndReadsStayPaired() {
        val root = useSearchContentRoot()
        addSearchFile(root, "steps/example.md", "before")
        var declines = 0
        val rejected = runParentFixture(approve = { declines++; false }) { turn, _ ->
            check(turn == 1)
            listOf(PromptMessage.Tool.Call("declined", "Edit",
                """{"file_path":"steps/example.md","old_string":"before","new_string":"after","short_description":"Test"}""",
                ResponseMetaInfo.Empty))
        }
        assertEquals(1, declines)
        assertThat(rejected).startsWith("Change declined.").contains("Confirmed file changes: 0")
        assertEquals("before", Files.readString(root.resolve("steps/example.md")))
        var approvals = 0
        val output = runParentFixture(approve = { approvals++; true }) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            fun edit() = PromptMessage.Tool.Call("e-$turn", "Edit",
                """{"file_path":"steps/example.md","old_string":"before","new_string":"before updated","short_description":"Test $turn"}""",
                ResponseMetaInfo.Empty)
            val read = PromptMessage.Tool.Call("r-$turn", "Read",
                """{"file_path":"steps/example.md"}""", ResponseMetaInfo.Empty)
            when (turn) {
                1 -> listOf(edit())
                2 -> listOf(edit(), read)
                else -> {
                    assertThat(results[1].content).contains("Skipped duplicate")
                    assertThat(results.last().content).contains("before updated")
                    listOf(read)
                }
            }
        }
        assertEquals(1, approvals)
        assertEquals("before updated", Files.readString(root.resolve("steps/example.md")))
        assertThat(output).startsWith("Incomplete: repeated tools").contains("Confirmed file changes: 1.")
            .doesNotContain("example.md", "before updated", "updated")
    }

    fun testParentCancellationBeforeProposedChangeIsPropagated() {
        val root = useSearchContentRoot()
        addSearchFile(root, "steps/cancel.txt", "before")
        var approvals = 0
        val failure = runCatching {
            runParentFixture(approve = { approvals++; true }, maxSteps = ProxyAIAgent.iterationLimit(false, false)) { turn, _ ->
                if (turn == 1) listOf(PromptMessage.Tool.Call("r", "Read",
                    """{"file_path":"steps/cancel.txt"}""", ResponseMetaInfo.Empty))
                else {
                    kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.cancel()
                    listOf(PromptMessage.Tool.Call("e", "Edit",
                        """{"file_path":"steps/cancel.txt","old_string":"before","new_string":"after","short_description":"Test"}""",
                        ResponseMetaInfo.Empty))
                }
            }
        }.exceptionOrNull()
        assertTrue(generateSequence(failure) { it.cause }.any { it is java.util.concurrent.CancellationException })
        assertEquals(0, approvals)
        assertEquals("before", Files.readString(root.resolve("steps/cancel.txt")))
    }

    fun testSlowPagesShortenWorkWithoutExtendingDeadlines() {
        val root = useSearchContentRoot()
        val file = addSearchFile(root, "clock/Adaptive.txt", "test")
        var now = 0L
        val scan = IntelliJSearchTool.ScanWindow(0, 30_000) { now * 1_000_000 }
        val first = scan.Page()
        assertTrue(first.accept(file))
        now = 1800
        assertTrue(scan.advance(first.files))
        assertTrue(scan.sliceMillis in 250..749)
        now = 32_000
        assertFalse(scan.advance(emptySet()))
        assertTrue(scan.nearDeadline())
    }

    fun testSearchExtendsOnlyOnCompletedPagesWithinAbsoluteLimit() {
        val root = useSearchContentRoot()
        val files = (1..5).map { addSearchFile(root, "clock/File$it.txt", "data") }
        var millis = 0L
        val scan = IntelliJSearchTool.ScanWindow(0, 45_000) { millis * 1_000_000 }
        assertEquals(120_000L, scan.ceilingMillis)
        millis = 40_000L
        assertTrue(scan.advance(setOf(files[0])))
        assertEquals(45_000L, scan.remainingMillis())
        millis = 75_000L
        assertFalse(scan.advance(setOf(files[0])))
        assertEquals(10_000L, scan.remainingMillis())
        assertTrue(scan.advance(setOf(files[1])))
        millis = 110_000L
        assertTrue(scan.advance(setOf(files[2])))
        assertEquals(10_000L, scan.remainingMillis())
        millis = 120_000L
        assertFalse(scan.advance(setOf(files[3])))
        assertTrue(scan.nearDeadline())
    }

    fun testScopedTextAndRegexWorkDuringIndexing() {
        val root = useSearchContentRoot()
        val file = addSearchFile(root, "timeout-web/WEB-INF/web.xml", "example-route-3")
        addSearchFile(root, "other-web/WEB-INF/web.xml", "example-route-3")
        addSearchFile(root, "timeout-web/.intrapilot/private.xml", "example-route-3")
        val args = IntelliJSearchTool.Args("example-route-3", scope = "directory", path = "timeout-web", mode = "text")
        com.intellij.testFramework.DumbModeTestUtils.runInDumbModeSynchronously(project) {
            for (request in listOf(args, args.copy(mode = "regex", pattern = "example-route-[0-9]"),
                args.copy(scope = "file", path = "timeout-web/WEB-INF/web.xml"),
                args.copy(mode = "names", pattern = "*.xml"),
                args.copy(mode = "names", pattern = "WEB-INF/web.xml"))) {
                val result = runSearch(request)
                assertEquals(result.output, IntelliJSearchTool.Status.COMPLETE, result.status)
                assertEquals(listOf(file.path), result.matches.map { it.file })
                assertFalse(result.output.contains("private.xml"))
            }
        }
    }

    fun testInteractiveRecoversUnexecutedCallsAfterRootDiscovery() {
        val root = useSearchContentRoot()
        addSearchFile(root, "Guide.md", "first\nnext item")
        val offered = mutableListOf<Set<String>>()
        val answer = runParentFixture(maxSteps = ProxyAIAgent.iterationLimit(false, false), tasks = true,
            offered = { offered.add(it.map { tool -> tool.name }.toSet()) }) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            fun call(name: String, args: String) = PromptMessage.Tool.Call("$name-$turn", name, args, ResponseMetaInfo.Empty)
            when (turn) {
                1 -> listOf(call("TodoWrite", """{"todos":[{"content":"Discover","activeForm":"Reading","status":"IN_PROGRESS"}]}"""),
                    call("IntelliJSearch", """{"mode":"list","path":".","scope":"directory","limit":100}"""),
                    call("Read", """{"file_path":"Guide.md","limit":1}"""))
                2, 3, 4, 5 -> {
                    assertThat(results[1].content).contains("Guide.md")
                    assertThat(results[2].content).contains("first")
                    listOf(if (turn % 2 == 0) call("Read", """{"path":"PRIVATE","limit":-1}""")
                        else call("IntelliJSearch", """{"pattern":"PRIVATE","scope":"file"}"""))
                }
                6 -> {
                    assertEquals(7, results.size)
                    assertEquals(setOf("Read", "IntelliJSearch", "TodoWrite"), offered.last())
                    assertThat(prompt.messages.last().content).contains("4 invalid tool calls")
                    assertThat(prompt.messages.joinToString { it.content }).doesNotContain("PRIVATE")
                    listOf(call("Write", """{"file_path":"unsafe.txt","content":"blocked"}"""),
                        call("Read", """{"file":"Guide.md","start_line":2,"end_line":2}"""))
                }
                7 -> {
                    assertEquals(8, results.size)
                    assertThat(results.last().content).contains("next item").doesNotContain("first")
                    assertTrue("Write" in offered.last())
                    listOf(PromptMessage.Assistant("Verified", ResponseMetaInfo.Empty))
                }
                else -> error("Unexpected retry")
            }
        }
        assertEquals("Verified", answer)
        assertFalse(Files.exists(root.resolve("unsafe.txt")))
    }

    fun testInteractiveInvalidRecoveryStopsWithAccurateReason() {
        var calls = 0
        val answer = runParentFixture(maxSteps = ProxyAIAgent.iterationLimit(false, false)) { turn, _ ->
            check(++calls <= 5)
            listOf(PromptMessage.Tool.Call("bad-$turn", "Read",
                """{"file_path":"PRIVATE","start_line":5,"end_line":3}""", ResponseMetaInfo.Empty))
        }
        assertEquals(5, calls)
        assertThat(answer).contains("invalid tool arguments", "Rejected before execution: 4")
            .doesNotContain("PRIVATE", "repeated tools")
        for (raw in listOf("""{"file":"x","path":"y"}""", """{"file":"x","end_line":2}""",
            """{"file":"x","startLine":1,"endLine":501}""", """{"file":"x","offset":1,"start_line":2}""",
            """{"file":"x","start_line":1,"end_line":2,"limit":2}""")) {
            assertEquals("{}", ee.carlrobert.codegpt.agent.prepareToolCall(
                PromptMessage.Tool.Call("bad", "Read", raw, ResponseMetaInfo.Empty)).content)
        }
    }

    fun testInteractiveStreamCanMoveToANewPageAfterRepeatedReads() {
        addSearchFile(useSearchContentRoot(), "pages.txt", "first\nsecond")
        var turn = 0
        val frames = kotlinx.coroutines.flow.flow<StreamFrame> {
            when (++turn) {
                in 1..6 -> {
                    val offset = if (turn == 6) 2 else 1
                    emit(StreamFrame.ToolCallComplete("read-$turn", "Read",
                        """{"file_path":"pages.txt","offset":$offset,"limit":1}""", 0))
                    emit(StreamFrame.End("tool_calls"))
                }
                7 -> {
                    emit(StreamFrame.TextDelta("Found the second line", 0))
                    emit(StreamFrame.TextComplete("Found the second line", 0))
                    emit(StreamFrame.End("stop"))
                }
                else -> error("Unexpected retry")
            }
        }
        val output = runParentFixture(maxSteps = ProxyAIAgent.iterationLimit(false, false), frames = frames,
            inspectStream = { prompt, tools ->
                if (turn == 5) {
                    assertEquals(setOf("Read", "IntelliJSearch"), tools.map { it.name }.toSet())
                    assertThat(prompt.messages.last().content).contains("new line range")
                }
                if (turn == 6) assertThat(prompt.messages.filterIsInstance<PromptMessage.Tool.Result>().last().content)
                    .contains("second").doesNotContain("first")
            }) { _, _ -> error("Expected streaming") }
        assertEquals(7, turn)
        assertThat(output).contains("Found the second line")
    }

    fun testInteractiveRepeatedReadsStillStopWithoutStepBudget() {
        addSearchFile(useSearchContentRoot(), "steps/repeat.txt", "same result")
        val answer = runParentFixture(maxSteps = ProxyAIAgent.iterationLimit(false, false)) { turn, _ ->
            check(turn <= 6) { "Repeated reads did not stop" }
            listOf(PromptMessage.Tool.Call("repeat-$turn", "Read",
                """{"file_path":"steps/repeat.txt","offset":1,"limit":1}""", ResponseMetaInfo.Empty))
        }
        assertThat(answer).startsWith("Incomplete: repeated tools made no progress").doesNotContain("step budget")
    }

    fun testInteractiveRunContinuesPastTheOldStepLimit() {
        val steps = ProxyAIAgent.iterationLimit(scheduled = false, delegated = false)
        assertEquals(Int.MAX_VALUE, steps)
        assertEquals(250, ProxyAIAgent.iterationLimit(true, false))
        assertEquals(250, ProxyAIAgent.iterationLimit(false, true))
        assertEquals(250, ProxyAIAgent.iterationLimit(null, false))
        val rows = 520
        addSearchFile(useSearchContentRoot(), "steps/long.txt", (1..rows).joinToString("\n") { "item_$it" })
        val answer = runParentFixture(maxSteps = steps, timeoutMillis = 60_000) { turn, prompt ->
            if (turn > 1) {
                val result = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>().last()
                assertThat(result.content).contains("item_${turn - 1}")
            }
            if (turn == rows + 1) listOf(PromptMessage.Assistant("All rows checked.", ResponseMetaInfo.Empty))
            else listOf(PromptMessage.Tool.Call("row-$turn", "Read",
                """{"file_path":"steps/long.txt","offset":$turn,"limit":1}""", ResponseMetaInfo.Empty))
        }
        assertEquals("All rows checked.", answer)
    }

    fun testSearchSlicesResumeWithStableScopeAndPartialLeads() {
        val root = useSearchContentRoot()
        val files = (0..5).map { addSearchFile(root, "slices/in/Part$it.txt", "sample line\nprobe$it detail") }
        addSearchFile(root, "slices/out/Else.txt", "probe9 private")
        addSearchFile(root, "slices/in/Other.java", "probe8")
        val args = IntelliJSearchTool.Args("probe[0-9]", "directory", "slices/in", fileType = "txt", mode = "regex")
        val tool = IntelliJSearchTool(project, "sliced", HookManager(project))
        fun run(budget: Long): Pair<IntelliJSearchTool.Result, IntelliJSearchTool.ScanWindow> {
            val clock = java.util.concurrent.atomic.AtomicLong()
            val window = IntelliJSearchTool.ScanWindow(0, budget) { clock.addAndGet(800_000_000L) }
            val result = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
                runBlocking { requireNotNull(tool.scan(args, 10, window)) }
            })
            return result to window
        }
        val (full, progress) = run(60000)
        assertTrue(progress.passes > 1)
        assertEquals(IntelliJSearchTool.Coverage.COMPLETE, full.coverage)
        assertEquals(6, full.totalMatches)
        assertEquals(files.map { it.path }.toSet(), full.matches.map { it.file }.toSet())
        assertTrue(full.matches.all { it.line == 2 })
        val (partial, _) = run(1500)
        assertTrue(partial.timedOut())
        assertFalse(partial.definitiveEmpty())
        assertNull(partial.totalMatches)
        assertEquals(1, partial.matches.size)
        assertNull(partial.matches.single().context)
        val encoded = tool.encodeResultToString(partial, koogJsonSerializer)
        assertThat(encoded).contains("Partial scan", ".txt:2").doesNotContain("Total matches", "private", "detail")
        val descriptor = ToolCallDescriptorFactory.create(project, IntelliJSearchTool.NAME, args, partial)
        assertEquals("[1 lead, partial scan]", descriptor.secondaryBadges.single().text)
    }

    fun testSearchBudgetsAndScopedAlternatives() {
        val root = useSearchContentRoot()
        val top = addSearchFile(root, "alternative/Top.txt", "item 71023")
        addSearchFile(root, "alternative/deep/Child.txt", "different")
        addSearchFile(root, "elsewhere/Other.txt", "item 71023")
        val args = IntelliJSearchTool.Args("71023", "directory", "alternative", mode = "text")
        val wide = args.copy(scope = "project", path = null)
        val single = args.copy(scope = "file", path = "alternative/Top.txt")
        assertTrue(IntelliJSearchTool.budgetMillis(wide, false) > IntelliJSearchTool.budgetMillis(args, false))
        assertTrue(IntelliJSearchTool.budgetMillis(args, false) > IntelliJSearchTool.budgetMillis(single, false))
        for (indexing in listOf(true, false)) {
            for (mode in listOf("text", "glob", "regex")) {
                assertEquals(60_000L, IntelliJSearchTool.budgetMillis(wide.copy(mode = mode), indexing))
                assertEquals(45_000L, IntelliJSearchTool.budgetMillis(args.copy(mode = mode), indexing))
                assertEquals(30_000L, IntelliJSearchTool.budgetMillis(single.copy(mode = mode), indexing))
            }
            assertEquals(45_000L, IntelliJSearchTool.budgetMillis(args.copy(mode = "list"), indexing))
        }
        val map = args.copy(mode = "map")
        assertEquals(IntelliJSearchTool.budgetMillis(map, false), IntelliJSearchTool.budgetMillis(map, true))
        val names = runSearch(args.copy(mode = "names", pattern = "*"))
        assertEquals(setOf("Top.txt", "deep"), names.matches.map { it.text }.toSet())
        val hit = runSearch(args.copy(outputMode = "files_with_matches"))
        assertEquals(listOf(top.path), hit.matches.map { it.file })
        val lead = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { IntelliJSearchTool(project, "rescue", HookManager(project)).recoverTimeout(args.copy(
                mode = "names", pattern = "Top.txt")) }
        })
        assertTrue(lead.timedOut())
        assertNull(lead.totalMatches)
        assertEquals(listOf(top.path), lead.matches.map { it.file })
    }

    fun testFreshEmptyScopesKeepInteractiveSearchRecoveryAvailable() {
        val root = useSearchContentRoot()
        repeat(6) { addSearchFile(root, "scope$it/entry.txt", "different") }
        val output = runParentFixture(maxSteps = Int.MAX_VALUE, timeoutMillis = 30000) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            if (turn == 31) {
                assertEquals(6, results.count { it.content.startsWith("Previous completed search") })
                assertEquals(18, results.count { it.content.contains("Skipped") })
                listOf(PromptMessage.Assistant("All scopes checked", ResponseMetaInfo.Empty))
            } else {
                if (turn > 1 && turn % 5 == 1) assertThat(prompt.messages.last().content).contains("lookup is unresolved")
                listOf(searchCall("q$turn", "unresolved", "scope" + (turn - 1) / 5))
            }
        }
        assertEquals("All scopes checked", output)
    }

    fun testStreamingLookupRecoversAcrossDistinctReadPages() {
        addSearchFile(useSearchContentRoot(), "library/notes.txt", (1..6).joinToString("\n") { "line $it" })
        var turn = 0
        val frames = kotlinx.coroutines.flow.flow<StreamFrame> {
            when (++turn) {
                6, 10, 14, 18, 22, 26 -> {
                    val offset = (turn - 2) / 4
                    emit(StreamFrame.ToolCallComplete("r$turn", "Read",
                        """{"file_path":"library/notes.txt","offset":$offset,"limit":1}""", 0))
                    emit(StreamFrame.End("tool_calls"))
                }
                27 -> {
                    emit(StreamFrame.TextDelta("All pages checked", 0))
                    emit(StreamFrame.TextComplete("All pages checked", 0))
                    emit(StreamFrame.End("stop"))
                }
                in 1..25 -> {
                    emit(StreamFrame.ToolCallComplete("q$turn", "IntelliJSearch",
                        searchCall("q$turn", "missing", "library").content, 0))
                    emit(StreamFrame.End("tool_calls"))
                }
                else -> error("Unexpected retry")
            }
        }
        val output = runParentFixture(maxSteps = Int.MAX_VALUE, frames = frames, timeoutMillis = 30000,
            inspectStream = { prompt, _ ->
                if (turn == 26) {
                    val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
                    assertEquals(18, results.count { it.content.contains("Skipped") })
                    assertThat(results.last().content).contains("line 6")
                }
            }) { _, _ -> error("Expected streaming") }
        assertEquals("All pages checked", output)
    }

    fun testDiscoverySuggestsUnreadDefinitionsAcrossModulesBeforeRepeatingSearch() {
        val root = useSearchContentRoot()
        addSearchFile(root, "modules/client/ui.js", "resolveEntry(); // PRIVATE_CALL")
        addSearchFile(root, "modules/server/Entry.java", "class Entry {\n  public void resolveEntry() {} // PRIVATE_IMPL\n}")
        addSearchFile(root, "modules/store/entry.sql", "select resolveEntry from Entries")
        val output = runParentFixture(maxSteps = Int.MAX_VALUE, timeoutMillis = 30000) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            when (turn) {
                1 -> listOf(searchCall("all", "resolveEntry", "modules"), searchCall("q1", "absent", "modules"))
                2 -> listOf(searchCall("q2", "absent", "modules"))
                3 -> {
                    val hint = results.single { it.id == "q2" }.content
                    assertThat(hint).contains("Previous completed search", "modules/server/Entry.java", "modules/store/entry.sql",
                        "modules/client/ui.js", "\"offset\":2").doesNotContain("PRIVATE_", "resolveEntry", root.toString())
                    assertTrue(hint.indexOf("modules/server") < hint.indexOf("modules/client"))
                    listOf(PromptMessage.Tool.Call("r", "Read",
                        """{"file_path":"modules/server/Entry.java","offset":2,"limit":1}""", ResponseMetaInfo.Empty))
                }
                4 -> {
                    assertThat(results.last().content).contains("PRIVATE_IMPL")
                    listOf(searchCall("q4", "absent", "modules"))
                }
                5 -> {
                    val hint = results.last().content
                    assertThat(hint).contains("Skipped", "modules/store/entry.sql").doesNotContain("modules/server", "PRIVATE_")
                    listOf(PromptMessage.Assistant("Continued with an unread source", ResponseMetaInfo.Empty))
                }
                else -> error("Repeated scan")
            }
        }
        assertEquals("Continued with an unread source", output)
    }

    fun testLookupRecoveryRetiresReadLocationsAndDoesNotRevealCountOnlyHits() {
        val root = useSearchContentRoot()
        addSearchFile(root, "trace/entry.js", "function findItem() {}\nfindItem();")
        addSearchFile(root, "trace/other.sql", "select otherField from Entries")
        var tools = -1
        val output = runParentFixture(maxSteps = Int.MAX_VALUE, offered = { tools = it.size }) { turn, prompt ->
            when (turn) {
                1 -> listOf(searchCall("a", "findItem", "trace"),
                    searchCall("b", "otherField", "trace", ""","outputMode":"count""""),
                    searchCall("q1", "missing", "trace"))
                2 -> listOf(PromptMessage.Tool.Call("r", "Read",
                    """{"file_path":"trace/entry.js","limit":2}""", ResponseMetaInfo.Empty))
                in 3..7 -> listOf(searchCall("q$turn", "missing", "trace"))
                8 -> {
                    assertEquals(0, tools)
                    assertThat(prompt.messages.last().content).contains("question").doesNotContain("trace/")
                    listOf(PromptMessage.Assistant("Which module next?", ResponseMetaInfo.Empty))
                }
                else -> error("Recovery was not bounded")
            }
        }
        assertEquals("Which module next?", output)
    }

    fun testSearchLoopTriesKnownResultsBeforeGivingUp() {
        addSearchFile(useSearchContentRoot(), "leads/api.txt", "sample call\nsecond line")
        var offered = emptySet<String>()
        val output = runParentFixture(maxSteps = Int.MAX_VALUE, offered = { offered = it.map { t -> t.name }.toSet() }) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            when (turn) {
                1 -> listOf(searchCall("lead", "sample", "leads"), searchCall("q1", "absent", "leads"))
                in 2..6 -> listOf(searchCall("q$turn", "absent", "leads"))
                7 -> {
                    assertEquals(setOf("Read"), offered)
                    assertThat(prompt.messages.last().content).contains("Read").doesNotContain("sample call")
                    listOf(searchCall("no", "absent", "leads"), PromptMessage.Tool.Call("read", "Read",
                        """{"file_path":"leads/api.txt","offset":2,"limit":1}""", ResponseMetaInfo.Empty))
                }
                8 -> {
                    assertEquals("read", results.last().id)
                    assertThat(results.last().content).contains("second line")
                    assertThat(results.single { it.id == "q6" }.content).contains("Skipped")
                    assertTrue(results.none { it.id == "no" })
                    listOf(PromptMessage.Assistant("Used the lead", ResponseMetaInfo.Empty))
                }
                else -> error("Unexpected request")
            }
        }
        assertEquals("Used the lead", output)
    }

    fun testSearchLoopEndsWithOneToolFreeQuestion() {
        addSearchFile(useSearchContentRoot(), "no-results/sample.txt", "unrelated")
        var tools = -1
        val output = runParentFixture(maxSteps = Int.MAX_VALUE, offered = { tools = it.size }) { turn, prompt ->
            when (turn) {
                in 1..6 -> listOf(searchCall("q$turn", "unresolved", "no-results"))
                7 -> {
                    assertEquals(0, tools)
                    assertThat(prompt.messages.last().content).contains("question")
                    val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
                    assertEquals(6, results.size)
                    assertThat(results.last().content).contains("Skipped")
                    listOf(PromptMessage.Assistant("No declaration found. Which module owns it?", ResponseMetaInfo.Empty))
                }
                else -> error("Must stop after the question")
            }
        }
        assertEquals("No declaration found. Which module owns it?", output)
    }

    fun testRepeatedSearchCannotExecuteActionsDuringFinalRecovery() {
        val root = useSearchContentRoot()
        addSearchFile(root, "bounded/example.txt", "private marker")
        val output = runParentFixture(maxSteps = Int.MAX_VALUE) { turn, _ ->
            when (turn) {
                in 1..6 -> listOf(searchCall("q$turn", "unknown", "bounded"))
                7 -> listOf(searchCall("last", "unknown", "bounded"), PromptMessage.Tool.Call("unsafe", "Write",
                    """{"file_path":"bounded/unsafe.txt","content":"blocked"}""", ResponseMetaInfo.Empty))
                else -> error("Unbounded recovery")
            }
        }
        assertThat(output).startsWith("Incomplete:").contains("Confirmed file changes: 0", "?")
            .doesNotContain("private marker", "bounded/", "unknown")
        assertFalse(Files.exists(root.resolve("bounded/unsafe.txt")))
    }

    fun testStalledLookupMovesToIndependentTaskWithoutWrite() {
        val root = useSearchContentRoot()
        addSearchFile(root, "recovery/Second.txt", "second item")
        val calls = mutableListOf<List<String>>()
        fun query(id: String) = searchCall(id, "unresolved", "recovery")
        val output = runParentFixture(maxSteps = 40, tasks = true, offered = { calls.add(it.map { tool -> tool.name }) }) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            when (turn) {
                1 -> listOf(PromptMessage.Tool.Call("tasks", "TodoWrite",
                    """{"todos":[{"content":"First","activeForm":"Inspecting","status":"IN_PROGRESS"},{"content":"Second","activeForm":"Reading","status":"PENDING"}]}""",
                    ResponseMetaInfo.Empty), query("first"))
                2, 3, 4, 5 -> listOf(query("again-$turn"))
                6 -> {
                    assertEquals(setOf("Read", "TodoWrite", IntelliJSearchTool.NAME), calls.last().toSet())
                    assertThat(prompt.messages.last().content).contains("Open tasks: 2", "independent task")
                    assertEquals(3, results.count { it.content.contains("Skipped") })
                    listOf(query("ignored"), PromptMessage.Tool.Call("unsafe", "Write",
                        """{"file_path":"recovery/Other.txt","content":"unrequested"}""", ResponseMetaInfo.Empty),
                        PromptMessage.Tool.Call("second", "Read", """{"file_path":"recovery/Second.txt"}""", ResponseMetaInfo.Empty))
                }
                7 -> {
                    assertTrue(IntelliJSearchTool.NAME in calls.last())
                    assertEquals("second", results.last().id)
                    assertThat(results.last().content).contains("second item")
                    assertFalse(results.any { it.id == "unsafe" || it.id == "ignored" })
                    listOf(PromptMessage.Assistant("Second item verified. First unresolved.", ResponseMetaInfo.Empty))
                }
                else -> error("Recovery cannot restart the scan")
            }
        }
        assertEquals("Second item verified. First unresolved.", output)
        assertFalse(Files.exists(root.resolve("recovery/Other.txt")))
    }

    fun testTimedOutScansDoNotExhaustFreshPageProgress() {
        val root = useSearchContentRoot()
        addSearchFile(root, "timeout-resume/Rows.txt", "first\nsecond\nthird\nfourth")
        fun query(n: Int) = PromptMessage.Tool.Call("q-$n", "IntelliJSearch",
            """{"pattern":"unknown","path":"timeout-resume","scope":"directory","mode":"names"}""", ResponseMetaInfo.Empty)
        com.intellij.testFramework.DumbModeTestUtils.runInDumbModeSynchronously(project) {
            val output = runParentFixture(maxSteps = 50) { turn, prompt ->
                val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
                when (turn) {
                    1, 2, 3, 5, 6, 8, 9, 11, 12 -> listOf(query(turn))
                    4, 7, 10, 13 -> listOf(PromptMessage.Tool.Call("p-$turn", "Read",
                        """{"file_path":"timeout-resume/Rows.txt","offset":${(turn - 1) / 3},"limit":1}""", ResponseMetaInfo.Empty))
                    14 -> {
                        assertEquals(8, results.count { it.content.contains("Skipped") })
                        assertEquals(1, results.count { it.content.startsWith("Search timed out") })
                        assertThat(results.last().content).contains("fourth")
                        listOf(PromptMessage.Assistant("Independent reads finished.", ResponseMetaInfo.Empty))
                    }
                    else -> error("Unexpected retry")
                }
            }
            assertEquals("Independent reads finished.", output)
        }
    }

    fun testSearchStatusesSeparateEmptyFromTimeoutFailureAndDenial() {
        addSearchFile(useSearchContentRoot(), "search-status/example.txt", "sample")
        val tool = IntelliJSearchTool(project, "status", HookManager(project))
        val args = IntelliJSearchTool.Args("absent", "directory", "search-status", mode = "text")
        fun verify(result: IntelliJSearchTool.Result, badge: String, text: String) {
            val descriptor = ToolCallDescriptorFactory.create(project, IntelliJSearchTool.NAME, args, result)
            assertEquals(badge, descriptor.secondaryBadges.single().text)
            val message = tool.encodeResultToString(result, koogJsonSerializer)
            assertThat(message).contains(text)
            if (result.status != IntelliJSearchTool.Status.COMPLETE) {
                assertThat(message).doesNotContain("Total matches", "No matches found", "Private")
                assertNull(result.totalMatches)
            }
        }
        verify(runSearch(args), "[0 matches]", "Total matches: 0")
        verify(runSearch(args.copy(path = "not-present")), "[Search failed]", "Search failed")
        verify(IntelliJSearchTool.Result("", "", null, emptyList(), "Private", IntelliJSearchTool.Status.DENIED),
            "[Denied]", "Search denied")
        verify(IntelliJSearchTool.Result("", "", null, emptyList(), IntelliJSearchTool.TIMEOUT_MESSAGE,
            IntelliJSearchTool.Status.TIMED_OUT),
            "[Timed out]", "Search timed out")
    }

    fun testParentTimeoutSkipsEquivalentCallsAndAllowsNewWork() {
        addSearchFile(useSearchContentRoot(), "webapp/timeout-only.txt", "sample")
        val alternate = PromptMessage.Tool.Call("alternate", "IntelliJSearch",
            """{"limit":30,"pattern":"widget-1.2.js","caseSensitive":false,"mode":"names","scope":"directory","path":"webapp","outputMode":"content"}""",
            ResponseMetaInfo.Empty)
        fun lookup(id: String) = PromptMessage.Tool.Call(id, "IntelliJSearch",
            """{"pattern":"widget-1.2.js","path":"webapp","scope":"directory","mode":"names","limit":30}""",
            ResponseMetaInfo.Empty)
        com.intellij.testFramework.DumbModeTestUtils.runInDumbModeSynchronously(project) {
            val output = runParentFixture { turn, prompt ->
                val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
                assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
                when (turn) {
                    1 -> listOf(lookup("first"), alternate)
                    2 -> {
                        assertThat(results.single().content).contains("Search timed out").doesNotContain("Total matches")
                        listOf(alternate)
                    }
                    3 -> {
                        assertThat(results.last().content).contains("Skipped", "unknown", "independent")
                        listOf(lookup("blocked"), PromptMessage.Tool.Call("direct", "Read",
                            """{"file_path":"webapp/timeout-only.txt"}""", ResponseMetaInfo.Empty))
                    }
                    4 -> {
                        assertEquals(listOf("first", "alternate", "direct"), results.map { it.id })
                        assertThat(results.last().content).contains("sample")
                        listOf(PromptMessage.Assistant("Read completed", ResponseMetaInfo.Empty))
                    }
                    else -> error("Unexpected retry")
                }
            }
            assertEquals("Read completed", output)
        }
    }

    fun testParentSkipsRepeatedSearchAndContinuesWithKnownFile() {
        addSearchFile(useSearchContentRoot(), "known-file/example.txt", "initial finding")
        fun lookup(id: String, term: String = "widget", extra: String = "") =
            searchCall(id, term, directory = "known-file", extra = extra)
        val output = runParentFixture { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            val calls = prompt.messages.filterIsInstance<PromptMessage.Tool.Call>()
            assertEquals(calls.map { it.id }, results.map { it.id })
            when (turn) {
                1 -> listOf(lookup("a"), lookup("duplicate"), lookup("other", "missing"))
                2 -> {
                    assertEquals(listOf("a", "other"), results.map { it.id })
                    results.forEach { assertThat(it.content).contains("Total matches: 0") }
                    listOf(lookup("b", extra = ""","limit":10,"caseSensitive":false"""))
                }
                3 -> {
                    assertThat(results.last().content).contains("Previous completed search", "No new scan")
                    listOf(lookup("c", "WIDGET"))
                }
                4 -> {
                    assertEquals("c", results.last().id)
                    assertThat(results.last().content).contains("Skipped", "unresolved", "Read", "independent")
                        .doesNotContain("Total matches", "known-file")
                    listOf(lookup("blocked"), PromptMessage.Tool.Call("direct", "Read",
                        """{"file_path":"known-file/example.txt"}""", ResponseMetaInfo.Empty))
                }
                5 -> {
                    assertEquals(listOf("a", "other", "b", "c", "direct"), results.map { it.id })
                    assertThat(results.last().content).contains("initial finding")
                    listOf(PromptMessage.Assistant("Known file checked. Lookup unresolved.", ResponseMetaInfo.Empty))
                }
                else -> error("Unexpected additional request")
            }
        }
        assertEquals("Known file checked. Lookup unresolved.", output)
    }

    fun testParentRecoversAfterFreshSearchEvidence() {
        addSearchFile(useSearchContentRoot(), "fresh-evidence/evidence.txt", "fixture-hit")
        fun lookup(id: String, term: String = "widget") = searchCall(id, term, directory = "fresh-evidence")
        val output = runParentFixture(maxSteps = 40) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            when (turn) {
                1, 2 -> listOf(lookup("a-$turn"), lookup("b-$turn", "absent"))
                3, 4 -> listOf(lookup("repeat-$turn"))
                5 -> {
                    assertEquals(2, results.count { it.content.contains("Skipped") })
                    listOf(lookup("useful", "fixture-hit"))
                }
                6 -> {
                    assertThat(results.last().content).contains("Total matches: 1")
                    listOf(lookup("different", "absent"))
                }
                7 -> {
                    assertThat(results.last().content).contains("Skipped")
                    listOf(PromptMessage.Assistant("Other work completed", ResponseMetaInfo.Empty))
                }
                else -> error("Unexpected retry")
            }
        }
        assertEquals("Other work completed", output)
    }

    fun testParentRecoversAfterUsefulReadButNotReplayedRead() {
        addSearchFile(useSearchContentRoot(), "read-progress/known.txt", "private fixture")
        fun lookup(id: String, term: String) = searchCall(id, term, directory = "read-progress")
        val output = runParentFixture(maxSteps = 40) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            when (turn) {
                1, 2 -> listOf("one", "two", "three").map { lookup("$it-$turn", it) }
                3, 4 -> listOf(lookup("a-$turn", "one"))
                5, 8 -> listOf(PromptMessage.Tool.Call("r-$turn", "Read",
                    """{"file_path":"read-progress/known.txt"}""", ResponseMetaInfo.Empty))
                6, 7 -> listOf(lookup("b-$turn", "two"))
                9 -> {
                    assertEquals(4, results.count { it.content.contains("Skipped") })
                    listOf(lookup("c", "two"))
                }
                10 -> {
                    assertThat(prompt.messages.last().content).contains("lookup is unresolved")
                    listOf(lookup("d", "two"))
                }
                else -> error("Repeated reads must not refresh the allowance")
            }
        }
        assertThat(output).startsWith("Incomplete: the lookup").doesNotContain("private fixture", "read-progress")
    }

    fun testParentBoundsRecoveryAcrossInterleavedBatchesWithoutDumpingEvidence() {
        addSearchFile(useSearchContentRoot(), "loop-fixture/example.txt", "PRIVATE_SOURCE")
        fun lookup(id: String, term: String = "widget", extra: String = "") =
            searchCall(id, term, directory = "loop-fixture", extra = extra)
        val output = runParentFixture(maxSteps = 40) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            assertEquals(prompt.messages.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }, results.map { it.id })
            when (turn) {
                1 -> listOf(PromptMessage.Tool.Call("first", "Read", """{"file_path":"loop-fixture/example.txt"}""",
                    ResponseMetaInfo.Empty), lookup("a"), lookup("b", "missing"))
                2 -> listOf(lookup("c", "missing"), lookup("d", "WIDGET"))
                3 -> listOf(lookup("e"), lookup("f", "missing"))
                4 -> {
                    assertThat(results.last().content).contains("Skipped")
                    assertThat(results.first().content).contains("PRIVATE_SOURCE")
                    listOf(lookup("g", "different"), lookup("h"))
                }
                5 -> {
                    assertEquals("g", results.last().id)
                    listOf(lookup("i", "missing"))
                }
                6 -> {
                    assertEquals(2, results.count { it.content.contains("Skipped") })
                    listOf(lookup("j"), lookup("k", "missing"))
                }
                7 -> listOf(lookup("l", "missing"))
                8 -> listOf(lookup("m"))
                9 -> {
                    assertThat(prompt.messages.last().content).contains("lookup is unresolved")
                    assertEquals(5, results.count { it.content.contains("Skipped") })
                    listOf(lookup("n"))
                }
                else -> error("Recovery must be bounded per turn")
            }
        }
        assertThat(output).startsWith("Incomplete:").doesNotContain("PRIVATE_SOURCE", "loop-fixture", "example.txt",
            "Partial tool excerpts", "widget", "missing", requireNotNull(project.basePath))
    }

    fun testParentPreservesNewScopesAndFreshSearchAfterApprovedEdit() {
        val root = useSearchContentRoot()
        addSearchFile(root, "webapp/example.txt", "before")
        addSearchFile(root, "other/example.txt", "widget")
        var approvals = 0
        val output = runParentFixture(approve = { details ->
            assertThat(details).contains("before", "widget")
            approvals++
            true
        }) { turn, prompt ->
            val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
            fun edit() = PromptMessage.Tool.Call("edit-$turn", "Edit",
                """{"file_path":"webapp/example.txt","old_string":"before","new_string":"widget","short_description":"Update sample"}""",
                ResponseMetaInfo.Empty)
            when (turn) {
                1, 2 -> listOf(searchCall("s-$turn"))
                3 -> listOf(searchCall("skip"), searchCall("other", directory = "other"), searchCall("changed", "before"))
                4 -> {
                    assertEquals(listOf("s-1", "s-2", "other", "changed"), results.map { it.id })
                    results.takeLast(2).forEach { assertThat(it.content).contains("Total matches: 1") }
                    listOf(searchCall("blocked-with-edit"), edit())
                }
                5 -> {
                    assertEquals("widget", Files.readString(root.resolve("webapp/example.txt")))
                    listOf(searchCall("fresh"))
                }
                6 -> {
                    assertEquals("fresh", results.last().id)
                    assertThat(results.last().content).contains("Total matches: 1")
                    listOf(PromptMessage.Assistant("Verified", ResponseMetaInfo.Empty))
                }
                else -> error("Unexpected additional request")
            }
        }
        assertEquals("Verified", output)
        assertEquals(1, approvals)
        assertEquals("widget", Files.readString(root.resolve("webapp/example.txt")))
    }

    fun testMalformedEditBatchesNeverReachApproval() {
        val change = """{"old_string":"a","new_string":"b"}"""
        val duplicate = """{"file_path":"x","file_path":"y","old_string":"a","new_string":"b","short_description":"test"}"""
        for ((tool, data) in listOf("Edit" to duplicate, "Edit" to "", "MultiEdit" to "{}",
            "MultiEdit" to """{"file_path":"x","edits":[$change,$change],"short_description":"test"}""",
            "MultiEdit" to """{"file_path":"x","edits":[$change,{"old_string":"","new_string":"z"}],"short_description":"test"}""")) {
            val call = PromptMessage.Tool.Call("invalid", tool, data, ResponseMetaInfo.Empty)
            assertEquals("{}", ee.carlrobert.codegpt.agent.prepareToolCall(call).content)
        }
    }

    fun testInvalidEditIsSafeInGraphAndCard() {
        val root = useSearchContentRoot()
        addSearchFile(root, "docs/example.md", "before")
        val marker = "PRIVATE_EDIT_MARKER"
        val bad = """{"file_path":"docs/example.md","old_string":"before","new_string":"$marker"}"""
        val edit = EditTool(project, "edit-schema", HookManager(project))
        val schema = ee.carlrobert.codegpt.agent.clients.AgentToolSchemaGenerator().generate(edit.descriptor)
        val required = schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }
        assertThat(required).containsExactlyInAnyOrder("file_path", "old_string", "new_string", "short_description")
        assertTrue(schema.getValue("properties").jsonObject.keys.containsAll(required))
        for (args in listOf(null, bad)) {
            val card = ee.carlrobert.codegpt.toolwindow.agent.ui.ToolCallCard(project, "Edit", args)
            card.complete(false, marker)
            val descriptor = settingsComponents(card).filterIsInstance<ToolCallView>().single().getDescriptor()
            assertThat(descriptor.titleMain).contains("Invalid arguments")
            assertThat(descriptor.tooltip).contains("short_description")
            assertNull(descriptor.fileLink)
            assertTrue(descriptor.actions.isEmpty())
            assertThat(descriptor.toString()).doesNotContain(marker, "example.md")
        }
        val output = runParentFixture { turn, prompt ->
            when (turn) {
                1 -> listOf(PromptMessage.Tool.Call("bad", "Edit", bad, ResponseMetaInfo.Empty),
                    PromptMessage.Tool.Call("ok", "Read", """{"file_path":"docs/example.md"}""", ResponseMetaInfo.Empty))
                2 -> {
                    val results = prompt.messages.filterIsInstance<PromptMessage.Tool.Result>()
                    assertEquals(listOf("bad", "ok"), results.map { it.id })
                    assertThat(results.first().content).contains("short_description", "No file changed")
                    assertThat(results.last().content).contains("before")
                    assertThat(prompt.messages.joinToString { it.content }).doesNotContain(marker)
                    listOf(PromptMessage.Assistant("Correction needed", ResponseMetaInfo.Empty))
                }
                else -> error("Unexpected retry")
            }
        }
        assertThat(output).startsWith("Incomplete:").contains("NOT_EXECUTED Edit invalid arguments")
            .doesNotContain(marker, "example.md")
        assertEquals("before", Files.readString(root.resolve("docs/example.md")))
    }

    fun testAutomaticCompactKeepsTheCompletedToolResultAndQueuedMessage() {
        val file = addSearchFile(useSearchContentRoot(), "CompactWitness.txt", "COMPACT_READ_RESULT")
        val queuedFile = addSearchFile(useSearchContentRoot(), "Queued.txt", "QUEUED_FILE_WITNESS")
        val queuedTag = ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails(queuedFile)
        val sessionId = "automatic-compact-fixture"
        val model = LLModel(
            id = "compact-fixture", provider = CustomOpenAILLMClient.CustomOpenAI,
            capabilities = emptyList(), contextLength = 4096
        )
        val requests = mutableListOf<Prompt>()
        val requestedToolNames = mutableListOf<List<String>>()
        val queue = ArrayDeque<MessageWithContext>()
        val compressionStates = mutableListOf<Boolean>()
        val events = object : AgentEvents {
            override fun onQueuedMessagesResolved(message: MessageWithContext?) = Unit
            override fun onHistoryCompressionStateChanged(isCompressing: Boolean) {
                compressionStates += isCompressing
                if (isCompressing) {
                    queue.add(MessageWithContext("NEXT_USER_TURN", listOf(queuedTag)))
                    queue.add(MessageWithContext("QUEUED_AFTER_READ", listOf(queuedTag), uiVisible = false))
                }
            }
        }
        val executor = object : PromptExecutor() {
            override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): List<PromptMessage.Response> {
                requests += prompt
                requestedToolNames += tools.map { it.name }
                return when (requests.size) {
                    1 -> listOf(PromptMessage.Tool.Call(
                        "compact-read",
                        "Read",
                        """{"file_path":""" + JsonPrimitive(file.path) + ""","offset":"1","limit":"50.0"}""",
                        ResponseMetaInfo.Empty
                    ))
                    2 -> listOf(PromptMessage.Assistant("COMPACT_FIXTURE_SUMMARY", ResponseMetaInfo.Empty))
                    3 -> listOf(PromptMessage.Assistant("Finished.", ResponseMetaInfo.Empty))
                    else -> error("Unexpected fixture request")
                }
            }

            override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
                error("Unexpected streaming request")

            override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
                error("Unexpected moderation request")

            override fun close() = Unit
        }
        val service = AIAgentService<MessageWithContext, String>(
            promptExecutor = executor,
            strategy = SingleRunStrategyProvider().build(
                project, executor, queue, HistoryCompressionConfig(
                    isLimitExceeded = { _, _ -> true },
                    compressionStrategy = codeAgentCompression(executor)
                ), events, sessionId, ServiceType.CUSTOM_OPENAI, stream = false
            ),
            agentConfig = AIAgentConfig(
                prompt = prompt("automatic-compact-fixture") {
                    system("Use Read on the synthetic file.")
                    user("OLDER_FIXTURE_TURN " + "Earlier synthetic context for this test. ".repeat(25))
                    assistant("Older turn completed.")
                },
                model = model,
                maxAgentIterations = 10,
                serializer = koogJsonSerializer
            ),
            toolRegistry = ToolRegistry { tool(ReadTool(project, sessionId, HookManager(project))) }
        ) {
            install(MessageTokenizer) {
                tokenizer = object : Tokenizer {
                    override fun countTokens(text: String): Int = text.length
                }
                enableCaching = false
            }
        }
        val agent = runBlocking { service.createAgent() }
        try {
            assertThat(runBlocking { withTimeout(15_000) { agent.run(MessageWithContext("Check the file.")) } })
                .isEqualTo("Finished.")
        } finally {
            runBlocking { agent.close() }
        }
        assertThat(compressionStates).containsExactly(true, false)
        assertThat(requests).hasSize(3)
        assertThat(requestedToolNames[1]).isEmpty()
        assertThat(requests[1].messages.joinToString { it.content })
            .contains("OLDER_FIXTURE_TURN")
            .doesNotContain("Use Read on the synthetic file.", "COMPACT_READ_RESULT", "Check the file.")
        val continued = requests.last().messages
        assertThat(continued.filterIsInstance<PromptMessage.Tool.Call>().map { it.id }).containsExactly("compact-read")
        val results = continued.filterIsInstance<PromptMessage.Tool.Result>()
        assertThat(results.map { it.id }).containsExactly("compact-read")
        assertThat(results.single().content).contains("COMPACT_READ_RESULT")
        val users = continued.filterIsInstance<PromptMessage.User>().map { it.content }
        assertThat(users).containsOnlyOnce("Check the file.")
        assertThat(users.single { it.contains("QUEUED_AFTER_READ") }).contains("QUEUED_FILE_WITNESS")
        assertThat(continued.count { it.content.contains("COMPACT_FIXTURE_SUMMARY") }).isEqualTo(1)
        assertThat(continued.joinToString { it.content }).doesNotContain("OLDER_FIXTURE_TURN", "NEXT_USER_TURN")
        assertThat(queue.single().text).isEqualTo("NEXT_USER_TURN")
        assertThat(queue.single().tags.single()).isSameAs(queuedTag)
    }

    private fun useSearchContentRoot(): Path {
        val root = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val directory = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root))
        if (!ProjectFileIndex.getInstance(project).isInContent(directory)) {
            PsiTestUtil.addContentRoot(myFixture.module, directory)
        }
        return root
    }

    private fun addSearchFile(root: Path, name: String, text: String): VirtualFile {
        val path = root.resolve(name)
        Files.createDirectories(path.parent)
        Files.writeString(path, text)
        return requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
    }

    private fun withConversations(check: (ConversationService, ConversationsState) -> Unit) {
        val state = ConversationsState.getInstance()
        val saved = state.conversations
        val current = state.currentConversation
        state.conversations = mutableListOf()
        try {
            check(ConversationService.getInstance(), state)
        } finally {
            state.conversations = saved
            state.setCurrentConversation(current)
        }
    }
}
