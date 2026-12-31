package ee.carlrobert.codegpt.toolwindow.history

import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.openapi.components.service
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.agent.history.AgentCheckpointHistoryService
import ee.carlrobert.codegpt.conversations.ConversationService
import ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowContentManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import ee.carlrobert.codegpt.util.coroutines.EdtDispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.ListSelectionModel

class ArchivedConversationsConfigurable(private val project: Project) : Configurable {
    private var scope: CoroutineScope? = null

    override fun getDisplayName() = CodeGPTBundle.get("ui.history.archivedConversations")

    override fun createComponent(): JComponent {
        val uiScope = CoroutineScope(SupervisorJob() + EdtDispatchers.Current)
        scope = uiScope
        val chats = ConversationService.getInstance()
        val agents = project.basePath?.let { project.service<AgentCheckpointHistoryService>() }
        val model = DefaultListModel<Entry>()
        val list = JBList(model).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            emptyText.setText(CodeGPTBundle.get("ui.history.noArchivedConversations"))
        }
        val restore = JButton(CodeGPTBundle.get("ui.history.restore"))
        val delete = JButton(CodeGPTBundle.get("ui.history.deletePermanently"))
        val refresh = JButton(CodeGPTBundle.get("conversation.refreshAction.title"))
        var loadJob: Job? = null

        fun load() {
            val chatEntries = chats.listForProject(project, true).map { chat ->
                val title = chat.title?.takeIf(String::isNotBlank)
                    ?: chat.messages.firstOrNull()?.prompt?.take(80)
                    ?: CodeGPTBundle.get("ui.history.untitled")
                Entry(
                    CodeGPTBundle.get("ui.history.chatEntry", title),
                    restore = { chats.setArchived(chat, false) },
                    delete = {
                        HistoryFolders.forProject(project).clear(chat.id.toString())
                        chats.deleteConversation(chat)
                        ChatToolWindowContentManager.closeConversationInOpenProjects(chat.id)
                    }
                )
            }
            loadJob?.cancel()
            model.clear()
            model.addAll(chatEntries)
            loadJob = uiScope.launch {
                val agentEntries = try {
                    agents?.listThreads(archived = true).orEmpty().map { agent ->
                        Entry(
                            CodeGPTBundle.get("ui.history.agentEntry", agent.title),
                            restore = { checkNotNull(agents).setArchived(agent.agentId, false) },
                            delete = { checkNotNull(agents).permanentlyDelete(agent.agentId) }
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Messages.showErrorDialog(project, CodeGPTBundle.get("ui.history.archivedAgentConversationsCouldNotBeLoaded"), displayName)
                    emptyList()
                }
                model.addAll(agentEntries)
            }
        }

        fun applyChange(operation: suspend () -> Unit) {
            list.isEnabled = false
            restore.isEnabled = false
            delete.isEnabled = false
            refresh.isEnabled = false
            uiScope.launch {
                try {
                    operation()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Messages.showErrorDialog(project, CodeGPTBundle.get("ui.history.theConversationCouldNotBeUpdated"), displayName)
                } finally {
                    list.isEnabled = true
                    refresh.isEnabled = true
                }
                load()
            }
        }

        restore.isEnabled = false
        delete.isEnabled = false
        list.addListSelectionListener {
            restore.isEnabled = list.selectedValue != null && list.isEnabled
            delete.isEnabled = restore.isEnabled
        }
        restore.addActionListener { list.selectedValue?.let { applyChange(it.restore) } }
        delete.addActionListener {
            val entry = list.selectedValue ?: return@addActionListener
            if (Messages.showYesNoDialog(
                    project, CodeGPTBundle.get("ui.history.permanentlyDeleteTheSelectedConversation"), displayName, Messages.getWarningIcon()
                ) == Messages.YES
            ) applyChange(entry.delete)
        }
        refresh.addActionListener { load() }
        load()
        return BorderLayoutPanel(JBUI.scale(8), JBUI.scale(8))
            .addToCenter(JBScrollPane(list))
            .addToBottom(JBUI.Panels.simplePanel().addToLeft(
                javax.swing.JPanel().apply {
                    add(restore)
                    add(delete)
                    add(refresh)
                }
            ))
    }

    override fun isModified() = false

    override fun apply() = Unit

    override fun disposeUIResources() {
        scope?.cancel()
        scope = null
    }

    private data class Entry(
        val title: String,
        val restore: suspend () -> Unit,
        val delete: suspend () -> Unit,
    ) {
        override fun toString() = title
    }
}
