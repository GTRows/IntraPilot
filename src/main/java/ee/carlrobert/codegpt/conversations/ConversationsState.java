// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.conversations;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.RoamingType;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.util.xmlb.XmlSerializerUtil;
import com.intellij.util.xmlb.annotations.OptionTag;
import ee.carlrobert.codegpt.conversations.converter.ConversationConverter;
import ee.carlrobert.codegpt.conversations.converter.ConversationListConverter;
import ee.carlrobert.codegpt.conversations.converter.ConversationsConverter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@State(
    name = "ee.carlrobert.codegpt.state.conversations.ConversationsState",
    storages = @Storage(value = "ChatGPTConversations_170.xml", roamingType = RoamingType.DISABLED))
public class ConversationsState implements PersistentStateComponent<ConversationsState> {

  @Deprecated
  @OptionTag(converter = ConversationsConverter.class)
  public ConversationsContainer conversationsContainer = new ConversationsContainer();

  @OptionTag(converter = ConversationConverter.class)
  public Conversation currentConversation;

  @OptionTag(converter = ConversationListConverter.class)
  public List<Conversation> conversations = new ArrayList<>();

  public boolean discardAllTokenLimits;

  private final Set<UUID> deletedConversationIds = ConcurrentHashMap.newKeySet();

  public static ConversationsState getInstance() {
    return ApplicationManager.getApplication().getService(ConversationsState.class);
  }

  @Nullable
  @Override
  public ConversationsState getState() {
    return this;
  }

  @Override
  public void loadState(@NotNull ConversationsState state) {
    XmlSerializerUtil.copyBean(state, this);

    if (this.conversations == null) {
      this.conversations = new ArrayList<>();
    }

    conversationsContainer.getConversationsMapping().values().stream()
        .flatMap(Collection::stream)
        .sorted(Comparator.comparing(Conversation::getUpdatedOn).reversed())
        .filter(legacy -> conversations.stream().noneMatch(item -> item.getId().equals(legacy.getId())))
        .forEachOrdered(conversations::add);
    conversationsContainer = new ConversationsContainer();

    if (currentConversation != null) {
      var currentId = currentConversation.getId();
      currentConversation = conversations.stream()
          .filter(item -> currentId.equals(item.getId()) && !item.isArchived())
          .findFirst()
          .orElse(null);
    }
  }

  public void discardAllTokenLimits() {
    this.discardAllTokenLimits = true;
  }

  public void setCurrentConversation(@Nullable Conversation conversation) {
    if (conversation == null || (!conversation.isTemporary() && !conversation.isArchived()
        && !wasDeleted(conversation.getId()))) {
      this.currentConversation = conversation;
    }
  }

  boolean wasDeleted(UUID id) {
    return deletedConversationIds.contains(id);
  }

  void rememberDeletion(UUID id) {
    deletedConversationIds.add(id);
  }

  public static @Nullable Conversation getCurrentConversation() {
    return getInstance().currentConversation;
  }
}
