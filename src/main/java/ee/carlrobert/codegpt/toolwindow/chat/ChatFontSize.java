package ee.carlrobert.codegpt.toolwindow.chat;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.ex.EditorSettingsExternalizable;
import com.intellij.openapi.util.SystemInfo;
import com.intellij.ui.ComponentUtil;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.messages.Topic;
import com.intellij.util.ui.JBUI;
import ee.carlrobert.codegpt.settings.GeneralSettings;
import ee.carlrobert.codegpt.toolwindow.chat.ui.SmartScroller;
import java.awt.Font;
import java.awt.event.InputEvent;
import java.awt.event.MouseWheelEvent;
import javax.swing.JComponent;
import javax.swing.JScrollPane;
import javax.swing.JTextPane;

public final class ChatFontSize {

  static final Topic<Runnable> CHANGED = Topic.create("IntraPilot Chat font size", Runnable.class);
  private static final Object BASE_FONT = new Object();

  private ChatFontSize() {
  }

  static JScrollPane createScrollPane(JComponent transcript) {
    var scrollPane = new JBScrollPane(transcript) {
      @Override
      protected void processMouseWheelEvent(MouseWheelEvent event) {
        int zoomModifier = SystemInfo.isMac ? InputEvent.META_DOWN_MASK : InputEvent.CTRL_DOWN_MASK;
        if (event.getModifiersEx() == zoomModifier
            && EditorSettingsExternalizable.getInstance().isWheelFontChangeEnabled()) {
          adjust(Integer.compare(0, event.getWheelRotation()));
          event.consume();
          return;
        }
        super.processMouseWheelEvent(event);
      }
    };
    scrollPane.setBorder(JBUI.Borders.empty());
    scrollPane.setViewportBorder(JBUI.Borders.empty());
    new SmartScroller(scrollPane);
    return scrollPane;
  }

  private static void adjust(int delta) {
    var state = GeneralSettings.getCurrentState();
    int previous = state.getChatFontSizeOffset();
    state.setChatFontSizeOffset(previous + delta);
    if (state.getChatFontSizeOffset() != previous) {
      ApplicationManager.getApplication().getMessageBus().syncPublisher(CHANGED).run();
    }
  }

  public static void enableFor(JTextPane pane) {
    pane.putClientProperty(BASE_FONT, pane.getFont());
    apply(pane);
  }

  static void refresh(JComponent chatPanel) {
    ComponentUtil.findComponentsOfType(chatPanel, JTextPane.class).forEach(ChatFontSize::apply);
  }

  private static void apply(JTextPane pane) {
    if (pane.getClientProperty(BASE_FONT) instanceof Font baseFont) {
      int offset = GeneralSettings.getCurrentState().getChatFontSizeOffset();
      pane.setFont(offset == 0
          ? baseFont
          : baseFont.deriveFont(Math.max(8f, baseFont.getSize2D() + offset)));
    }
  }
}
