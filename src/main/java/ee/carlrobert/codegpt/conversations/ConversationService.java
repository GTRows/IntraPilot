// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.conversations;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import ee.carlrobert.codegpt.completions.ChatToolCall;
import ee.carlrobert.codegpt.completions.ChatCompletionParameters;
import ee.carlrobert.codegpt.conversations.message.Message;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@Service
public final class ConversationService {

  private static final Logger LOG = Logger.getInstance(ConversationService.class);

  private final ConversationsState conversationState = ConversationsState.getInstance();

  private ConversationService() {
  }

  public static ConversationService getInstance() {
    return ApplicationManager.getApplication().getService(ConversationService.class);
  }

  public synchronized List<Conversation> getSortedConversations() {
    return listConversations(false);
  }

  public synchronized List<Conversation> getArchivedConversations() {
    return listConversations(true);
  }

  private List<Conversation> listConversations(boolean archived) {
    return conversationState.conversations.reversed().stream()
        .filter(item -> item.isArchived() == archived)
        .sorted(Comparator.comparing(Conversation::isPinned).reversed()
            .thenComparing(Conversation::getUpdatedOn, Comparator.reverseOrder()))
        .toList();
  }

  public synchronized List<Conversation> listForProject(@NotNull Project project, boolean archived) {
    var path = project.getBasePath();
    if (path == null) return List.of();
    return conversationState.conversations.reversed().stream()
        .filter(item -> path.equals(item.getProjectPath()) && !item.isTemporary() && item.isArchived() == archived)
        .sorted(Comparator.comparing(Conversation::isPinned).reversed()
            .thenComparing(Conversation::getUpdatedOn, Comparator.reverseOrder()))
        .toList();
  }

  public synchronized @Nullable Conversation findForProject(@NotNull Project project, @NotNull UUID id) {
    var path = project.getBasePath();
    if (path == null) return null;
    return conversationState.conversations.stream()
        .filter(item -> id.equals(item.getId()) && path.equals(item.getProjectPath())
            && !item.isArchived() && !item.isTemporary())
        .findFirst().orElse(null);
  }

  public synchronized void clearProject(@NotNull Project project) {
    var path = project.getBasePath();
    if (path == null) return;
    var folders = ee.carlrobert.codegpt.toolwindow.history.HistoryFolders.forProject(project);
    conversationState.conversations.removeIf(item -> {
      if (!path.equals(item.getProjectPath())) return false;
      conversationState.rememberDeletion(item.getId());
      folders.clear(item.getId().toString());
      clearCurrentIfMatches(item.getId());
      return true;
    });
  }

  public Conversation createConversation() {
    var conversation = new Conversation();
    conversation.setId(UUID.randomUUID());
    conversation.setCreatedOn(LocalDateTime.now());
    conversation.setUpdatedOn(LocalDateTime.now());
    return conversation;
  }

  public synchronized void addConversation(Conversation conversation) {
    if (!conversation.isTemporary() && !conversationState.wasDeleted(conversation.getId())) {
      conversationState.conversations.add(conversation);
    }
  }

  public void saveMessage(String response, ChatCompletionParameters callParameters) {
    var conversation = callParameters.getConversation();
    var message = callParameters.getMessage();
    var conversationMessages = conversation.getMessages();
    if (callParameters.getRetry() && !conversationMessages.isEmpty()) {
      var messageToBeSaved = conversationMessages.stream()
          .filter(item -> item.getId().equals(message.getId()))
          .findFirst().orElseThrow();
      messageToBeSaved.setResponse(response);
      saveConversation(conversation);
      return;
    }

    message.setResponse(response);
    conversation.addMessage(message);
    saveConversation(conversation);
  }

  public void saveMessage(@NotNull Conversation conversation, @NotNull Message message) {
    conversation.setUpdatedOn(LocalDateTime.now());
    conversation.addMessage(message);
    saveConversation(conversation);
  }

  public void saveAssistantMessageWithToolCalls(@NotNull Conversation conversation, @NotNull Message message, List<ChatToolCall> toolCalls) {
    if (toolCalls != null && !toolCalls.isEmpty()) {
      for (ChatToolCall toolCall : toolCalls) {
        message.addToolCall(toolCall);
      }
    }
    conversation.setUpdatedOn(LocalDateTime.now());
    saveConversation(conversation);
  }

  public void saveAssistantMessageWithToolCalls(ChatCompletionParameters callParameters, List<ChatToolCall> toolCalls) {
    saveAssistantMessageWithToolCalls(callParameters.getConversation(), callParameters.getMessage(), toolCalls);
  }

  public void saveToolExecutionResults(@NotNull Conversation conversation, @NotNull Message message, Map<String, String> toolExecutionResults) {
    if (toolExecutionResults != null && !toolExecutionResults.isEmpty()) {
      toolExecutionResults.forEach(message::addToolCallResult);
    }
    saveConversation(conversation);
  }

  public synchronized void saveConversation(Conversation conversation) {
    if (conversation.isTemporary() || conversationState.wasDeleted(conversation.getId())) {
      return;
    }
    conversation.setUpdatedOn(LocalDateTime.now());
    var conversations = conversationState.conversations;
    conversations.removeIf(c -> c.getId().equals(conversation.getId()));
    conversations.add(conversation);
    conversationState.setCurrentConversation(conversation);
  }

  public Conversation startConversation(Project project) {
    return startConversation(project, false);
  }

  public synchronized Conversation startConversation(Project project, boolean temporary) {
    var conversation = createConversation();
    conversation.setProjectPath(project != null ? project.getBasePath() : null);
    conversation.setTemporary(temporary);
    conversationState.setCurrentConversation(conversation);
    addConversation(conversation);
    return conversation;
  }

  public synchronized Optional<Conversation> draftBefore(
      Conversation source, UUID messageId, int submittedAfter) {
    var messages = source.getMessages();
    int end = submittedAfter;
    for (int index = 0; index < messages.size(); index++) {
      if (messageId.equals(messages.get(index).getId())) {
        end = index;
        break;
      }
    }
    if (end < 0 || end > messages.size()) {
      return Optional.empty();
    }
    var draft = createConversation();
    draft.setProjectPath(source.getProjectPath());
    draft.setTemporary(source.isTemporary());
    draft.setMessages(messages.subList(0, end).stream().map(Message::copyForBranch).toList());
    return Optional.of(draft);
  }

  public synchronized Optional<Conversation> branchAt(Conversation source, UUID messageId) {
    var messages = source.getMessages();
    for (int index = 0; index < messages.size(); index++) {
      if (!messageId.equals(messages.get(index).getId())) {
        continue;
      }
      var branch = createConversation();
      branch.setProjectPath(source.getProjectPath());
      branch.setTemporary(source.isTemporary());
      branch.setMessages(messages.subList(0, index + 1).stream()
          .map(Message::copyForBranch)
          .toList());
      saveConversation(branch);
      return Optional.of(branch);
    }
    return Optional.empty();
  }

  public synchronized void setPinned(Conversation conversation, boolean pinned) {
    conversationState.conversations.stream()
        .filter(item -> item.getId().equals(conversation.getId()))
        .findFirst()
        .ifPresent(item -> item.setPinned(pinned));
  }

  public synchronized void setArchived(Conversation conversation, boolean archived) {
    conversationState.conversations.stream()
        .filter(item -> item.getId().equals(conversation.getId()))
        .findFirst()
        .ifPresent(item -> item.setArchived(archived));
    if (archived) {
      clearCurrentIfMatches(conversation.getId());
    }
  }

  public synchronized void clearAll() {
    conversationState.conversations.forEach(conversation -> conversationState.rememberDeletion(conversation.getId()));
    conversationState.conversations.clear();
    conversationState.setCurrentConversation(null);
  }

  public synchronized void deleteConversation(Conversation conversation) {
    var id = conversation.getId();
    conversationState.rememberDeletion(id);
    conversationState.conversations.removeIf(item -> item.getId().equals(id));
    clearCurrentIfMatches(id);
  }

  private void clearCurrentIfMatches(UUID id) {
    var current = ConversationsState.getCurrentConversation();
    if (current != null && id.equals(current.getId())) {
      conversationState.setCurrentConversation(null);
    }
  }

  public synchronized void deleteSelectedConversation() {
    var nextConversation = getPreviousConversation();
    if (nextConversation.isEmpty()) {
      nextConversation = getNextConversation();
    }

    var currentConversation = ConversationsState.getCurrentConversation();
    if (currentConversation != null) {
      deleteConversation(currentConversation);
      nextConversation.ifPresent(conversationState::setCurrentConversation);
    } else {
      throw new RuntimeException("Tried to delete a conversation that hasn't been set");
    }
  }

  public void discardTokenLimits(Conversation conversation) {
    conversation.discardTokenLimits();
    saveConversation(conversation);
  }

  public Optional<Conversation> getPreviousConversation() {
    return tryGetNextOrPreviousConversation(true);
  }

  public Optional<Conversation> getNextConversation() {
    return tryGetNextOrPreviousConversation(false);
  }

  private Optional<Conversation> tryGetNextOrPreviousConversation(boolean isPrevious) {
    return adjacent(ConversationsState.getCurrentConversation(), getSortedConversations(), isPrevious);
  }

  public Optional<Conversation> adjacent(Project project, boolean previous) {
    return adjacent(ConversationsState.getCurrentConversation(project), listForProject(project, false), previous);
  }

  private Optional<Conversation> adjacent(Conversation currentConversation,
      List<Conversation> sortedConversations, boolean isPrevious) {
    if (currentConversation != null) {
      for (int i = 0; i < sortedConversations.size(); i++) {
        var conversation = sortedConversations.get(i);
        if (conversation != null && conversation.getId().equals(currentConversation.getId())) {
          // higher index indicates older conversation
          var previousIndex = isPrevious ? i + 1 : i - 1;
          if (isPrevious ? previousIndex < sortedConversations.size() : previousIndex != -1) {
            return Optional.of(sortedConversations.get(previousIndex));
          }
        }
      }
    }
    return Optional.empty();
  }
}
