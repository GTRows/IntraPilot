// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.conversations

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.conversations.message.Message
import ee.carlrobert.codegpt.toolwindow.history.ArchivedConversationsConfigurable
import com.intellij.ui.components.JBList
import com.intellij.util.ui.UIUtil
import org.assertj.core.api.Assertions.assertThat

class ConversationsStateTest : BasePlatformTestCase() {

  override fun setUp() {
    super.setUp()
    ConversationService.getInstance().clearAll()
  }

  override fun tearDown() {
    try {
      ConversationService.getInstance().clearAll()
    } finally {
      super.tearDown()
    }
  }

  fun testStartNewDefaultConversation() {
    val conversation = ConversationService.getInstance().startConversation(project)

    assertThat(conversation).isEqualTo(ConversationsState.getCurrentConversation())
  }

  fun testSaveConversation() {
    val service = ConversationService.getInstance()
    val conversation = service.createConversation()
    service.addConversation(conversation)
    val message = Message("TEST_PROMPT")
    message.response = "TEST_RESPONSE"
    conversation.addMessage(message)

    service.saveConversation(conversation)

    val currentConversation = ConversationsState.getCurrentConversation()
    assertThat(currentConversation).isNotNull()
    assertThat(currentConversation!!.messages)
      .flatExtracting("prompt", "response")
      .containsExactly("TEST_PROMPT", "TEST_RESPONSE")
  }

  fun testSaveConversationPreservesAttachedFiles() {
    val service = ConversationService.getInstance()
    val conversation = service.createConversation()
    conversation.attachedFiles = listOf(
      ConversationAttachedFile("/tmp/First.kt", true),
      ConversationAttachedFile("/tmp/Folder", false),
    )

    service.addConversation(conversation)
    service.saveConversation(conversation)

    assertThat(ConversationsState.getCurrentConversation()!!.attachedFiles)
      .containsExactly(
        ConversationAttachedFile("/tmp/First.kt", true),
        ConversationAttachedFile("/tmp/Folder", false),
      )
  }

  fun testGetPreviousConversation() {
    val service = ConversationService.getInstance()
    val firstConversation = service.startConversation(project)
    service.startConversation(project)

    val previousConversation = service.previousConversation

    assertThat(previousConversation.isPresent).isTrue()
    assertThat(previousConversation.get()).isEqualTo(firstConversation)
  }

  fun testGetNextConversation() {
    val service = ConversationService.getInstance()
    val firstConversation = service.startConversation(project)
    val secondConversation = service.startConversation(project)
    ConversationsState.getInstance().setCurrentConversation(firstConversation)

    val nextConversation = service.nextConversation

    assertThat(nextConversation.isPresent).isTrue()
    assertThat(nextConversation.get()).isEqualTo(secondConversation)
  }

  fun testTemporaryAndBranchedChatStayOutOfHistory() {
    val service = ConversationService.getInstance()
    val regular = service.startConversation(project)
    val temporary = service.startConversation(project, true)
    val first = Message("SYNTHETIC_FIRST", "SYNTHETIC_REPLY").apply {
      referencedFilePaths = listOf("synthetic.txt")
    }
    val later = Message("SYNTHETIC_LATER")
    service.saveMessage(temporary, first)
    service.saveMessage(temporary, later)
    val branch = service.branchAt(temporary, first.id).orElseThrow()

    assertThat(ConversationsState.getCurrentConversation()).isSameAs(regular)
    assertThat(service.sortedConversations.map { it.id }).doesNotContain(temporary.id, branch.id)
    assertThat(temporary.messages).extracting("prompt").containsExactly("SYNTHETIC_FIRST", "SYNTHETIC_LATER")
    assertThat(branch.messages).extracting("prompt").containsExactly("SYNTHETIC_FIRST")
    assertThat(branch.messages[0]).isNotSameAs(first)
    assertThat(branch.messages[0].response).isEqualTo("SYNTHETIC_REPLY")
    assertThat(branch.messages[0].referencedFilePaths).containsExactly("synthetic.txt")
    assertThat(branch.messages[0].id).isNotEqualTo(first.id)
    assertThat(branch.isTemporary).isTrue()
  }

  fun testArchivedChatIsVisibleWhenSettingsPageOpens() {
    val service = ConversationService.getInstance()
    val chat = service.startConversation(project)
    service.saveMessage(chat, Message("SYNTHETIC_ARCHIVE_SETTINGS"))
    service.setArchived(chat, true)
    val settings = ArchivedConversationsConfigurable(project)

    try {
      val list = requireNotNull(UIUtil.findComponentOfType(settings.createComponent(), JBList::class.java))
      assertThat(list.model.size).isEqualTo(1)
      assertThat(list.model.getElementAt(0).toString()).contains("SYNTHETIC_ARCHIVE_SETTINGS")
    } finally {
      settings.disposeUIResources()
    }
  }

  fun testPinAndArchiveAndRestoreOneChat() {
    val service = ConversationService.getInstance()
    val older = service.startConversation(project)
    val newer = service.startConversation(project)
    service.setPinned(older, true)
    assertThat(service.sortedConversations.first()).isSameAs(older)

    service.setArchived(older, true)
    assertThat(service.sortedConversations.map { it.id }).doesNotContain(older.id)
    assertThat(service.archivedConversations).contains(older)
    assertThat(ConversationsState.getCurrentConversation()).isSameAs(newer)

    service.setArchived(older, false)
    assertThat(service.archivedConversations).doesNotContain(older)
    assertThat(service.sortedConversations.first()).isSameAs(older)
  }

  fun testHistoryDeletionClearsTheCurrentConversation() {
    val service = ConversationService.getInstance()
    val conversation = service.startConversation(project)
    service.saveMessage(conversation, Message("SYNTHETIC_HISTORY_DELETE"))

    service.deleteConversation(conversation)
    service.saveConversation(conversation)
    ConversationsState.getInstance().setCurrentConversation(conversation)

    assertThat(service.sortedConversations.map { it.id }).doesNotContain(conversation.id)
    assertThat(ConversationsState.getCurrentConversation()).isNull()
  }

  fun testDeleteSelectedConversation() {
    val service = ConversationService.getInstance()
    val firstConversation = service.startConversation(project)
    service.startConversation(project)

    service.deleteSelectedConversation()

    assertThat(ConversationsState.getCurrentConversation()).isEqualTo(firstConversation)
    assertThat(service.sortedConversations.size).isEqualTo(1)
    assertThat(service.sortedConversations)
      .extracting("id")
      .containsExactly(firstConversation.id)
  }

  fun testClearAllConversations() {
    val service = ConversationService.getInstance()
    service.startConversation(project)
    service.startConversation(project)

    service.clearAll()

    assertThat(ConversationsState.getCurrentConversation()).isNull()
    assertThat(service.sortedConversations.size).isEqualTo(0)
  }
}
