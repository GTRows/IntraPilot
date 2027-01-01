// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.chat.ui;

import static ee.carlrobert.codegpt.util.MarkdownUtil.convertMdToHtml;
import static java.lang.String.format;
import static javax.swing.event.HyperlinkEvent.EventType.ACTIVATED;

import com.intellij.icons.AllIcons;
import com.intellij.icons.AllIcons.General;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionPlaces;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.options.ShowSettingsUtil;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.VerticalFlowLayout;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.PopupHandler;
import com.intellij.ui.components.JBLabel;
import com.intellij.util.ui.JBUI;
import ee.carlrobert.codegpt.CodeGPTBundle;
import ee.carlrobert.codegpt.Icons;
import ee.carlrobert.codegpt.actions.ActionType;
import ee.carlrobert.codegpt.events.AnalysisCompletedEventDetails;
import ee.carlrobert.codegpt.events.AnalysisFailedEventDetails;
import ee.carlrobert.codegpt.events.CodeGPTEvent;
import ee.carlrobert.codegpt.events.EventDetails;
import ee.carlrobert.codegpt.events.WebSearchEventDetails;
import ee.carlrobert.codegpt.settings.GeneralSettingsConfigurable;
import ee.carlrobert.codegpt.settings.service.FeatureType;
import ee.carlrobert.codegpt.settings.models.ModelSettings;
import ee.carlrobert.codegpt.settings.service.ServiceType;
import ee.carlrobert.codegpt.toolwindow.chat.ChatFontSize;
import ee.carlrobert.codegpt.toolwindow.chat.editor.ResponseEditorPanel;
import ee.carlrobert.codegpt.toolwindow.chat.editor.actions.CopyAction;
import ee.carlrobert.codegpt.toolwindow.chat.editor.header.DefaultHeaderPanel;
import ee.carlrobert.codegpt.toolwindow.chat.editor.header.DiffHeaderPanel;
import ee.carlrobert.codegpt.toolwindow.chat.parser.Code;
import ee.carlrobert.codegpt.toolwindow.chat.parser.CodeEnd;
import ee.carlrobert.codegpt.toolwindow.chat.parser.CompleteMessageParser;
import ee.carlrobert.codegpt.toolwindow.chat.parser.ReplaceWaiting;
import ee.carlrobert.codegpt.toolwindow.chat.parser.SearchReplace;
import ee.carlrobert.codegpt.toolwindow.chat.parser.SearchWaiting;
import ee.carlrobert.codegpt.toolwindow.chat.parser.Segment;
import ee.carlrobert.codegpt.toolwindow.chat.parser.SseMessageParser;
import ee.carlrobert.codegpt.toolwindow.chat.parser.Text;
import ee.carlrobert.codegpt.toolwindow.chat.parser.Thinking;
import ee.carlrobert.codegpt.toolwindow.ui.ResponseBodyProgressPanel;
import ee.carlrobert.codegpt.ui.ThoughtProcessPanel;
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess;
import ee.carlrobert.codegpt.ui.UIUtil;
import ee.carlrobert.codegpt.ui.hover.PsiLinkHoverPreview;
import ee.carlrobert.codegpt.util.EditorUtil;
import java.awt.BorderLayout;
import java.util.Locale;
import javax.swing.DefaultListModel;
import javax.swing.JComponent;
import javax.swing.JEditorPane;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.JTextPane;
import javax.swing.event.HyperlinkListener;
import javax.swing.text.BadLocationException;
import javax.swing.text.JTextComponent;
import kotlin.jvm.Synchronized;
import org.jetbrains.annotations.NotNull;

public class ChatMessageResponseBody extends JPanel {

  private static final Logger LOG = Logger.getInstance(ChatMessageResponseBody.class);
  private static final int MAX_LIVE_THINKING_LENGTH = 12_000;

  private final Project project;
  private final Disposable parentDisposable;
  private final SseMessageParser streamOutputParser;
  private final boolean readOnly;
  private final boolean textOnlyCode;
  private final boolean compact;
  private boolean useChatFontSize;
  private final ResponseBodyProgressPanel progressPanel = new ResponseBodyProgressPanel();
  private final JPanel contentPanel =
      new JPanel(new VerticalFlowLayout(VerticalFlowLayout.TOP, 0, 4, true, false));
  private final StringBuilder accumulatedThinking = new StringBuilder();

  private ResponseEditorPanel currentlyProcessedEditorPanel;
  private MermaidResponsePanel currentlyProcessedMermaidPanel;
  private JEditorPane currentlyProcessedTextPane;
  private JTextArea readOnlyCodePane;
  private ThoughtProcessPanel activeThinkingPanel;

  public ChatMessageResponseBody(Project project, boolean compact, Disposable parentDisposable) {
    this(project, false, compact, false, false, false, parentDisposable);
  }

  public ChatMessageResponseBody(
      Project project,
      boolean readOnly,
      boolean compact,
      boolean webSearchIncluded,
      boolean withProgress,
      boolean withLoading,
      Disposable parentDisposable) {
    this(project, readOnly, compact, webSearchIncluded, withProgress, withLoading, parentDisposable,
        false);
  }

  public ChatMessageResponseBody(
      Project project,
      boolean readOnly,
      boolean compact,
      boolean webSearchIncluded,
      boolean withProgress,
      boolean withLoading,
      Disposable parentDisposable,
      boolean textOnlyCode) {
    this.project = project;
    this.parentDisposable = parentDisposable;
    this.streamOutputParser = new SseMessageParser();
    this.readOnly = readOnly;
    this.textOnlyCode = textOnlyCode;
    this.compact = compact;

    setLayout(new BorderLayout());
    setOpaque(false);

    contentPanel.setOpaque(false);
    add(contentPanel, BorderLayout.CENTER);

    if (withProgress) contentPanel.add(progressPanel);

  }

  public ChatMessageResponseBody withResponse(@NotNull String response) {
    try {
      var parser = new CompleteMessageParser();
      var segments = parser.parse(response);
      if (parser.getExtractedThought() != null && !parser.getExtractedThought().isBlank()) {
        processThinkingOutput(parser.getExtractedThought());
      }
      for (var item : segments) {
        processResponse(item, false);
        currentlyProcessedTextPane = null;
        currentlyProcessedEditorPanel = null;
        currentlyProcessedMermaidPanel = null;
        readOnlyCodePane = null;
      }
      finishCurrentThinking();
    } catch (Exception e) {
      LOG.error("Something went wrong while processing input", e);
    }
    return this;
  }

  public ChatMessageResponseBody withChatFontSize() {
    useChatFontSize = true;
    return this;
  }

  public String getTranscriptText() {
    var text = new StringBuilder();
    for (var component : contentPanel.getComponents()) {
      if (component instanceof JTextComponent pane) {
        var document = pane.getDocument();
        try {
          text.append(document.getText(0, document.getLength())).append('\n');
        } catch (BadLocationException error) {
          LOG.debug("Response text changed while creating the search snapshot", error);
        }
      } else if (component instanceof ResponseEditorPanel code && code.getEditor() != null) {
        text.append(code.getEditor().getDocument().getCharsSequence()).append('\n');
      }
    }
    return text.toString();
  }

  public void addToolStatusPanel(JComponent component) {
    finishCurrentThinking();
    finishCurrentStreamingSection();
    streamOutputParser.startNewVisualSection();
    contentPanel.add(component);
    contentPanel.revalidate();
    contentPanel.repaint();
  }

  public void updateMessage(String partialMessage) {
    if (partialMessage.isEmpty()) {
      return;
    }

    var parsedResponse = streamOutputParser.parse(partialMessage);
    for (Segment item : parsedResponse) {
      processResponse(item, true);
    }
  }

  public void appendThinking(String text) {
    if (text.isEmpty()) {
      return;
    }
    appendThinkingDelta(accumulatedThinking.length() == 0 ? text : "\n" + text);
  }

  public void appendThinkingDelta(String text) {
    int length = Math.min(text.length(), MAX_LIVE_THINKING_LENGTH - accumulatedThinking.length());
    if (length <= 0) {
      return;
    }
    if (length < text.length() && Character.isHighSurrogate(text.charAt(length - 1))) {
      length--;
    }
    if (length == 0) {
      return;
    }
    accumulatedThinking.append(text, 0, length);
    processThinkingOutput(accumulatedThinking.toString());
    revalidate();
    repaint();
  }

  public void displayMissingCredential() {
    String message = "API key not provided. Open <a href=\"#\">Settings</a> to set one.";
    displayErrorMessage(message, e -> {
      if (e.getEventType() == ACTIVATED) {
        ShowSettingsUtil.getInstance()
            .showSettingsDialog(project, GeneralSettingsConfigurable.class);
      }
    });
  }

  public void displayForbidden() {
    String message = "Access forbidden. Invalid credentials or model access not granted.";
    displayErrorMessage(message, e -> {
      if (e.getEventType() == ACTIVATED) {
        ShowSettingsUtil.getInstance()
            .showSettingsDialog(project, GeneralSettingsConfigurable.class);
      }
    });
  }

  public void displayQuotaExceeded() {
    displayError("The configured internal server declined this request.");
  }




  public void displayError(String message) {
    displayErrorMessage(message, null);
  }

  public void handleCodeGPTEvent(CodeGPTEvent codegptEvent) {
    ApplicationManager.getApplication().invokeLater(() -> {
      var event = codegptEvent.getEvent();
      switch (event.getType()) {
        case PROCESS_CONTEXT -> progressPanel.updateProgressDetails(event.getDetails());
        default -> {
        }
      }
    });
  }

  public void hideCaret() {
    if (currentlyProcessedTextPane != null) {
      currentlyProcessedTextPane.getCaret().setVisible(false);
    }
  }

  public void finishThinking() {
    var application = ApplicationManager.getApplication();
    if (application.isDispatchThread()) {
      finishCurrentThinking();
    } else {
      application.invokeLater(this::finishCurrentThinking);
    }
  }

  public void clear() {
    contentPanel.removeAll();
    readOnlyCodePane = null;
    streamOutputParser.clear();
    activeThinkingPanel = null;
    accumulatedThinking.setLength(0);

    // Reset for the next incoming message
    prepareProcessingText(true);
    currentlyProcessedTextPane.setText(
        "<html><p style=\"margin-top: 4px; margin-bottom: 8px;\">&#8205;</p></html>");

    repaint();
    revalidate();
  }

  private void displayErrorMessage(String message, HyperlinkListener hyperlinkListener) {
    ApplicationManager.getApplication().invokeLater(() -> {

      String formattedMessage = format(
          "<html><p style=\"margin-top: 4px; margin-bottom: 8px;\">%s</p></html>", message);

      if (currentlyProcessedTextPane == null) {
        currentlyProcessedTextPane = createTextPane(formattedMessage, false);
        contentPanel.add(currentlyProcessedTextPane);
      }

      currentlyProcessedTextPane.setVisible(true);
      currentlyProcessedTextPane.setText(formattedMessage);

      if (hyperlinkListener != null) {
        for (HyperlinkListener listener : currentlyProcessedTextPane.getHyperlinkListeners()) {
          currentlyProcessedTextPane.removeHyperlinkListener(listener);
        }
        currentlyProcessedTextPane.addHyperlinkListener(hyperlinkListener);
      }

      hideCaret();

      revalidate();
      repaint();
    });
  }

  private void processThinkingOutput(String thoughtProcess) {
    progressPanel.setVisible(false);

    if (activeThinkingPanel == null) {
      activeThinkingPanel = new ThoughtProcessPanel();
      contentPanel.add(activeThinkingPanel);
    }
    activeThinkingPanel.updateText(thoughtProcess);
  }

  private void finishCurrentThinking() {
    if (activeThinkingPanel != null) {
      activeThinkingPanel.setFinished();
      activeThinkingPanel = null;
    }
    accumulatedThinking.setLength(0);
  }

  private void processResponse(Segment item, boolean caretVisible) {
    if (item instanceof Thinking) {
      processThinkingOutput(item.getContent());
      return;
    }

    finishCurrentThinking();

    if (item instanceof CodeEnd) {
      if (currentlyProcessedEditorPanel != null) {
        handleHeaderOnCompletion(currentlyProcessedEditorPanel);
      }
      currentlyProcessedEditorPanel = null;
      currentlyProcessedMermaidPanel = null;
      readOnlyCodePane = null;
      return;
    }

    if (textOnlyCode && (item instanceof Code || item instanceof SearchWaiting
        || item instanceof ReplaceWaiting || item instanceof SearchReplace)) {
      processReadOnlyCode(item);
      return;
    }

    if (item instanceof SearchReplace searchReplace) {
      if (currentlyProcessedEditorPanel == null) {
        prepareProcessingCode(searchReplace);
      }
      if (currentlyProcessedEditorPanel != null) {
        currentlyProcessedEditorPanel.handleSearchReplace(searchReplace);
        handleHeaderOnCompletion(currentlyProcessedEditorPanel);
        return;
      }
    }

    if (item instanceof ReplaceWaiting replaceWaiting) {
      if (currentlyProcessedEditorPanel != null) {
        currentlyProcessedEditorPanel.handleReplace(replaceWaiting);
        return;
      }
    }

    if (item instanceof Code || item instanceof SearchWaiting) {
      processCode(item);
      return;
    }

    if (item instanceof Text) {
      processText(item.getContent(), caretVisible);
    }
  }

  private void processReadOnlyCode(Segment item) {
    if (readOnlyCodePane == null) {
      hideCaret();
      currentlyProcessedTextPane = null;
      readOnlyCodePane = new JTextArea();
      readOnlyCodePane.setEditable(false);
      readOnlyCodePane.setLineWrap(true);
      readOnlyCodePane.setOpaque(false);
      contentPanel.add(readOnlyCodePane);
    }
    if (item instanceof SearchReplace replacement) {
      readOnlyCodePane.setText(readOnlyPatch(replacement.getSearch(), replacement.getReplace()));
      readOnlyCodePane = null;
    } else if (item instanceof ReplaceWaiting replacement) {
      readOnlyCodePane.setText(readOnlyPatch(replacement.getSearch(), replacement.getReplace()));
    } else {
      readOnlyCodePane.setText(item.getContent());
    }
    contentPanel.revalidate();
  }

  private static String readOnlyPatch(String search, String replacement) {
    return "<<<<<<< SEARCH\n" + search + "\n=======\n" + replacement + "\n>>>>>>> REPLACE";
  }

  private void finishCurrentStreamingSection() {
    currentlyProcessedTextPane = null;
    currentlyProcessedEditorPanel = null;
    currentlyProcessedMermaidPanel = null;
    readOnlyCodePane = null;
  }

  private void processCode(Segment item) {
    if (isMermaidCode(item)) {
      processMermaid(item.getContent());
      return;
    }

    var content = item.getContent();
    if (currentlyProcessedEditorPanel == null) {
      prepareProcessingCode(item);
      return;
    }

    var editor = currentlyProcessedEditorPanel.getEditor();
    if (item instanceof Code && editor != null) {
      EditorUtil.updateEditorDocument(editor, content);
    }
  }

  private void processText(String markdownText, boolean caretVisible) {
    if (markdownText == null || markdownText.isEmpty()) {
      return;
    }

    var html = convertMdToHtml(markdownText);
    if (currentlyProcessedTextPane == null) {
      prepareProcessingText(caretVisible);
    }
    currentlyProcessedTextPane.setText(html);
  }

  @Synchronized
  private void prepareProcessingText(boolean caretVisible) {
    currentlyProcessedEditorPanel = null;
    currentlyProcessedMermaidPanel = null;
    currentlyProcessedTextPane = createTextPane("", caretVisible);
    contentPanel.add(currentlyProcessedTextPane);
    contentPanel.revalidate();
    contentPanel.repaint();
  }

  @Synchronized
  private void prepareProcessingCode(Segment item) {
    hideCaret();
    currentlyProcessedTextPane = null;
    currentlyProcessedMermaidPanel = null;
    currentlyProcessedEditorPanel =
        new ResponseEditorPanel(project, item, readOnly, compact, parentDisposable);
    contentPanel.add(currentlyProcessedEditorPanel);
    contentPanel.revalidate();
    contentPanel.repaint();
  }

  @Synchronized
  private void prepareProcessingMermaid() {
    hideCaret();
    currentlyProcessedTextPane = null;
    currentlyProcessedEditorPanel = null;
    currentlyProcessedMermaidPanel = new MermaidResponsePanel();
    Disposer.register(parentDisposable, currentlyProcessedMermaidPanel);
    contentPanel.add(currentlyProcessedMermaidPanel);
    contentPanel.revalidate();
    contentPanel.repaint();
  }

  private void processMermaid(String source) {
    if (currentlyProcessedMermaidPanel == null) {
      prepareProcessingMermaid();
    }
    if (currentlyProcessedMermaidPanel != null) {
      currentlyProcessedMermaidPanel.render(source);
    }
  }

  private boolean isMermaidCode(Segment item) {
    if (!MermaidResponsePanel.isSupported()) {
      return false;
    }
    if (!(item instanceof Code code)) {
      return false;
    }
    var language = code.getLanguage();
    if (language == null) {
      return false;
    }
    var normalized = language.trim().toLowerCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      return false;
    }
    var primaryToken = normalized.split("\\s+", 2)[0];
    return primaryToken.startsWith("mermaid");
  }

  private void handleHeaderOnCompletion(ResponseEditorPanel editorPanel) {
    var editor = editorPanel.getEditor();
    if (editor != null) {
      var header = editor.getPermanentHeaderComponent();
      if (header instanceof DiffHeaderPanel diffHeaderPanel) {
        diffHeaderPanel.handleDone();
      } else if (header instanceof DefaultHeaderPanel defaultHeaderPanel) {
        defaultHeaderPanel.handleDone();
      }
    }
  }

  private void showWebDocsProgress() {
    progressPanel.updateProgressContainer(
        CodeGPTBundle.get("chatMessageResponseBody.webDocs.startProgress.label"),
        null
    );
  }

  private void completeWebDocsProgress(EventDetails eventDetails) {
    if (eventDetails instanceof AnalysisCompletedEventDetails defaultEventDetails) {
      progressPanel.updateProgressContainer(
          defaultEventDetails.getDescription(),
          Icons.GreenCheckmark);
    }
  }

  private void failWebDocsProgress(EventDetails eventDetails) {
    if (eventDetails instanceof AnalysisFailedEventDetails failedEventDetails) {
      progressPanel.updateProgressContainer(failedEventDetails.getError(), General.Error);
    }
  }

  private JTextPane createTextPane(String text, boolean caretVisible) {
    var textPane = UIUtil.createTextPane(text, false, event -> {
      if (!ACTIVATED.equals(event.getEventType())) {
        return;
      }
      if (ee.carlrobert.codegpt.integrations.WikiService.open(project, event.getDescription())) {
        return;
      }
      VirtualFile file = ModelFileAccess.findProjectFile(project, event.getDescription());
      if (file != null) {
        new com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file).navigate(true);
        return;
      }

      UIUtil.handleHyperlinkClicked(event);
    });
    if (useChatFontSize) {
      ChatFontSize.enableFor(textPane);
    }
    if (caretVisible) {
      textPane.getCaret().setVisible(true);
      textPane.setCaretPosition(textPane.getDocument().getLength());
    }
    textPane.setBorder(JBUI.Borders.empty());

    installPopupMenu(textPane);

    PsiLinkHoverPreview.install(project, textPane);

    return textPane;
  }

  private void installPopupMenu(JTextPane textPane) {
    PopupHandler.installPopupMenu(textPane, new DefaultActionGroup(
        new AnAction(
            CodeGPTBundle.get("shared.copy"),
            CodeGPTBundle.get("shared.copyToClipboard"),
            AllIcons.Actions.Copy) {

          @Override
          public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.EDT;
          }

          @Override
          public void actionPerformed(@NotNull AnActionEvent event) {
            textPane.copy();
            CopyAction.showCopyBalloon(event);
          }

          @Override
          public void update(@NotNull AnActionEvent e) {
            e.getPresentation().setEnabled(textPane.getSelectedText() != null);
          }
        }
    ), ActionPlaces.EDITOR_POPUP);
  }

}
