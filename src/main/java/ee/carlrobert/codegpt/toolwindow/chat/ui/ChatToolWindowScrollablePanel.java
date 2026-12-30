// Modified by the IntraPilot contributors.
package ee.carlrobert.codegpt.toolwindow.chat.ui;

import com.intellij.openapi.roots.ui.componentsList.components.ScrollablePanel;
import com.intellij.openapi.roots.ui.componentsList.layout.VerticalStackLayout;
import ee.carlrobert.codegpt.toolwindow.history.TranscriptTurn;
import ee.carlrobert.codegpt.toolwindow.ui.ResponseMessagePanel;
import ee.carlrobert.codegpt.toolwindow.ui.UserMessagePanel;
import com.intellij.ui.components.ActionLink;
import ee.carlrobert.codegpt.CodeGPTBundle;
import ee.carlrobert.codegpt.conversations.message.Message;
import java.util.function.BiConsumer;
import java.awt.Component;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;

public class ChatToolWindowScrollablePanel extends ScrollablePanel {

  private final Map<UUID, JPanel> visibleMessagePanels = new LinkedHashMap<>();
  private static final int PAGE_SIZE = 8;
  private final Map<UUID, Message> deferred = new LinkedHashMap<>();
  private boolean landingViewVisible;

  private final class DeferredPage extends ActionLink {
    private final List<Message> messages;
    private final BiConsumer<JPanel, Message> render;

    DeferredPage(List<Message> messages, BiConsumer<JPanel, Message> render) {
      super();
      setText(CodeGPTBundle.get("ui.history.earlier", messages.size()));
      this.messages = messages;
      this.render = render;
      setIcon(ee.carlrobert.codegpt.ui.PilotIcon.HISTORY);
      addActionListener(event -> reveal(messages.size() - 1));
    }

    void reveal(int target) {
      int index = ChatToolWindowScrollablePanel.this.getComponentZOrder(this);
      if (index < 0) return;
      ChatToolWindowScrollablePanel.this.remove(this);
      int end = Math.min(messages.size(), target + PAGE_SIZE);
      int start = Math.max(0, end - PAGE_SIZE);
      if (start > 0) ChatToolWindowScrollablePanel.this.add(new DeferredPage(messages.subList(0, start), render), index++);
      for (int i = start; i < end; i++) {
        var message = messages.get(i);
        var wrapper = createWrapper(message.getId(), index++);
        deferred.remove(message.getId());
        render.accept(wrapper, message);
      }
      if (end < messages.size()) ChatToolWindowScrollablePanel.this.add(new DeferredPage(messages.subList(end, messages.size()), render), index);
      ChatToolWindowScrollablePanel.this.update();
    }
  }

  public void restoreMessages(List<Message> messages, BiConsumer<JPanel, Message> render) {
    clearAll();
    int first = Math.max(0, messages.size() - PAGE_SIZE);
    if (first > 0) {
      var earlier = List.copyOf(messages.subList(0, first));
      for (var message : earlier) {
        deferred.put(message.getId(), message);
        visibleMessagePanels.put(message.getId(), null);
      }
      add(new DeferredPage(earlier, render));
    }
    for (int i = first; i < messages.size(); i++) {
      var message = messages.get(i);
      render.accept(addMessage(message.getId()), message);
    }
    update();
    SwingUtilities.invokeLater(this::scrollToBottom);
  }

  public ChatToolWindowScrollablePanel() {
    super(new VerticalStackLayout());
  }

  public void displayLandingView(JComponent landingView) {
    clearAll();
    add(landingView);
    landingViewVisible = true;
  }

  public ResponseMessagePanel getResponseMessagePanel(UUID messageId) {
    return (ResponseMessagePanel) Arrays.stream(visibleMessagePanels.get(messageId).getComponents())
        .filter(ResponseMessagePanel.class::isInstance)
        .findFirst().orElseThrow();
  }

  public JPanel addMessage(UUID messageId) {
    if (landingViewVisible) {
      clearAll();
    }
    return createWrapper(messageId, -1);
  }

  private JPanel createWrapper(UUID messageId, int index) {
    var messageWrapper = new JPanel();
    messageWrapper.setLayout(new BoxLayout(messageWrapper, BoxLayout.PAGE_AXIS));
    add(messageWrapper, index);
    visibleMessagePanels.put(messageId, messageWrapper);
    return messageWrapper;
  }

  public void removeMessage(UUID messageId) {
    remove(visibleMessagePanels.get(messageId));
    update();
    visibleMessagePanels.remove(messageId);
  }

  public void clearLandingViewIfVisible() {
    if (landingViewVisible) {
      clearAll();
    }
  }

  public void clearAll() {
    deferred.clear();
    visibleMessagePanels.clear();
    landingViewVisible = false;
    removeAll();
    update();
  }

  public void scrollToBottom() {
    scrollRectToVisible(new Rectangle(0, getHeight(), 1, 1));
  }

  public List<TranscriptTurn> snapshotTranscript() {
    var turns = new ArrayList<TranscriptTurn>();
    visibleMessagePanels.forEach((id, turn) -> {
      if (turn == null) {
        var message = deferred.get(id);
        turns.add(new TranscriptTurn(id, java.util.Objects.toString(message.getPrompt(), ""),
            java.util.Objects.toString(message.getResponse(), "")));
        return;
      }
      var prompt = "";
      var answer = "";
      for (var component : turn.getComponents()) {
        if (component instanceof UserMessagePanel user) {
          prompt = user.getTranscriptPrompt();
        } else if (component instanceof ResponseMessagePanel response
            && response.getResponseComponent() != null) {
          answer = response.getResponseComponent().getTranscriptText();
        }
      }
      turns.add(new TranscriptTurn(id, prompt, answer));
    });
    return List.copyOf(turns);
  }

  public void scrollToMessage(UUID id, boolean response) {
    var message = deferred.get(id);
    if (message != null) {
      for (var component : getComponents()) {
        if (component instanceof DeferredPage page) {
          int target = page.messages.indexOf(message);
          if (target >= 0) {
            page.reveal(target);
            SwingUtilities.invokeLater(() -> scrollToMessage(id, response));
            return;
          }
        }
      }
    }
    var turn = visibleMessagePanels.get(id);
    if (turn == null) {
      return;
    }
    Component target = Arrays.stream(turn.getComponents())
        .filter(response ? ResponseMessagePanel.class::isInstance : UserMessagePanel.class::isInstance)
        .findFirst().orElse(turn);
    var bounds = SwingUtilities.convertRectangle(target.getParent(), target.getBounds(), this);
    scrollRectToVisible(new Rectangle(0, bounds.y, 1, getVisibleRect().height));
  }

  public void update() {
    repaint();
    revalidate();
  }

  public JPanel getLastComponent() {
    var comp = getComponents()[getComponentCount() - 1];
    if (comp instanceof JPanel panel) {
      return panel;
    }
    return null;
  }
}
